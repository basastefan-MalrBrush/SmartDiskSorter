"""Executes a reviewed :class:`Plan`.

Guarantees
----------
* **Never overwrites.** Every destination is re-checked right before the
  move; if something appeared there in the meantime a numbered name is used.
* **Verified cross-disk moves.** Copy to a hidden temporary name on the
  target, ``fsync``, re-read and hash the copy, compare with the hash from
  the dry run, atomically rename into place, and only then delete the
  source. Any mismatch aborts that single move and leaves the source intact.
* **Stale plan protection.** If a source changed after the dry run (size or
  mtime), it is skipped.
* **Space-aware ordering.** Same-disk renames first (free), then cross-disk
  moves in an order that frees space before it is needed. If moves block
  each other (disk A -> B and B -> A, both full), a staging disk is used as
  a temporary parking place.
* **Crash consistency.** The inventory is updated after every single move,
  and every action is journaled in the ``history`` table.
"""

from __future__ import annotations

import logging
import os
import shutil
import stat
import time
import uuid
from collections import defaultdict
from pathlib import Path

from ..config import ANALYZER_VERSION, META_DIR_NAME, POLICY_VERSION, Settings
from ..models import ActionType, ExecutionResult, ItemKind, Plan, PlannedAction, RecordStatus
from ..utils import CancelToken, OperationCancelled, ProgressCallback, human_size, numbered_name
from .hashing import CHUNK, hash_bundle, hash_file, new_hasher
from .scanner import bundle_stats
from .store import MetadataStore

log = logging.getLogger(__name__)

PARTIAL_PREFIX = ".sds-partial-"
_JUNK = {".DS_Store", "Thumbs.db", ".localized", "desktop.ini"}


class SourceChanged(Exception):
    """The source was modified after the dry run."""


class VerificationFailed(Exception):
    """The copy does not match the source."""


class Executor:
    def __init__(
        self,
        settings: Settings,
        progress: ProgressCallback | None = None,
        cancel: CancelToken | None = None,
    ) -> None:
        self.settings = settings
        self.progress = progress or (lambda _f, _m: None)
        self.cancel = cancel or CancelToken()
        self._stores: dict[str, MetadataStore] = {}
        self._bytes_total = 1
        self._bytes_done = 0
        self._last_report = 0.0
        self._touched_dirs: set[Path] = set()
        self._run_id = time.strftime("%Y%m%d-%H%M%S")
        self._plan: Plan | None = None

    # =================================================================== API
    def execute(self, plan: Plan) -> ExecutionResult:
        if plan.cancelled:
            raise ValueError("Cannot execute a cancelled dry run.")
        started = time.time()
        result = ExecutionResult()
        self._plan = plan
        self._check_disks(plan)
        if self.settings.backup_to_staging and plan.staging is None:
            raise ValueError("'Backup to staging' is enabled but no staging disk is selected.")
        try:
            for disk in plan.disks:
                self._stores[disk.key] = MetadataStore(disk.mount)
            cross = plan.actions_of(ActionType.MOVE_CROSS_DISK)
            self._bytes_total = max(1, sum(a.size for a in cross))

            self.progress(0.0, "Updating inventory for files already in place...")
            for action in plan.actions_of(ActionType.IN_PLACE):
                self._guard()
                self._run_one(action, result, self._mark_in_place)

            local = plan.actions_of(ActionType.DUPLICATE, ActionType.MOVE_SAME_DISK)
            for index, action in enumerate(local, 1):
                self._guard()
                self.progress(None, f"Reorganizing {index:,}/{len(local):,}: {action.item.name}")
                self._run_one(action, result, self._local_move)

            self._run_cross(cross, plan, result)
        except OperationCancelled:
            result.cancelled = True
            log.warning("Execution cancelled by user - finished moves are kept, nothing is half-done")
        finally:
            if self.settings.cleanup_empty_dirs:
                self._cleanup_dirs(plan)
            for disk in plan.disks:
                store = self._stores.get(disk.key)
                if store is None:
                    continue
                if not result.cancelled:
                    store.write_policy_version(POLICY_VERSION)
                store.close()
            self._stores.clear()
        result.duration_s = time.time() - started
        self.progress(1.0, "Cancelled" if result.cancelled else "Sorting complete")
        log.info(
            "Execution finished: %d done, %d failed, %d changed, %s moved across disks",
            result.done, len(result.failed), len(result.skipped_changed), human_size(result.bytes_moved),
        )
        return result

    # ============================================================== helpers
    def _guard(self) -> None:
        if self.cancel.cancelled:
            raise OperationCancelled()

    @staticmethod
    def _check_disks(plan: Plan) -> None:
        for disk in plan.disks + ([plan.staging] if plan.staging else []):
            if not disk.mount.is_dir():
                raise RuntimeError(f"Disk '{disk.name}' is no longer mounted at {disk.mount}.")
        for disk in plan.disks:
            if not (disk.mount / META_DIR_NAME).is_dir():
                raise RuntimeError(f"Disk '{disk.name}' looks different from the dry run (no metadata).")

    def _run_one(self, action: PlannedAction, result: ExecutionResult, func) -> None:  # noqa: ANN001
        src = f"{action.src_disk.name}:{action.src_rel}"
        try:
            func(action, result)
        except OperationCancelled:
            raise
        except SourceChanged as exc:
            result.skipped_changed.append(src)
            log.warning("Skipped (changed since dry run): %s - %s", src, exc)
            self._journal(action, "skipped", str(exc))
        except (OSError, VerificationFailed, RuntimeError) as exc:
            result.failed.append((src, str(exc)))
            log.error("Failed: %s -> %s: %s", src, action.dst_rel, exc)
            self._journal(action, "failed", str(exc))

    def _journal(self, action: PlannedAction, outcome: str, detail: str = "") -> None:
        store = self._stores.get(str(action.src_disk))
        if store is not None:
            store.journal(
                action.action.value, action.src_rel,
                f"{action.dst_disk.name}:{action.dst_rel}", action.item.hash, action.size, outcome, detail,
            )

    def _verify_unchanged(self, action: PlannedAction, path: Path | None = None) -> None:
        path = path or action.item.abs_path
        item = action.item
        try:
            st = path.lstat()
        except FileNotFoundError as exc:
            raise SourceChanged("source no longer exists") from exc
        if item.kind is ItemKind.BUNDLE:
            if not stat.S_ISDIR(st.st_mode):
                raise SourceChanged("bundle is no longer a folder")
            size, _files, newest = bundle_stats(path)
            if size != item.size or newest != item.mtime_ns:
                raise SourceChanged("bundle content changed")
        elif st.st_size != item.size or st.st_mtime_ns != item.mtime_ns:
            raise SourceChanged("size or modification time changed")

    def _verify_content_unchanged(self, action: PlannedAction, path: Path | None = None) -> None:
        """Re-hash the source after copying, immediately before removing it.

        Size and modification time alone are not sufficient: software can
        rewrite a file and restore its mtime, and a bundle can change without
        changing its aggregate size or newest mtime. Never delete the source
        unless its current content still matches the dry-run hash.
        """
        path = path or action.item.abs_path
        expected = action.item.hash
        if not expected:
            raise SourceChanged("planned content hash is missing; refusing to remove source")
        algo = expected.split(":", 1)[0].removeprefix("bundle-")
        try:
            actual = (
                hash_bundle(path, algo, self.cancel)
                if action.item.kind is ItemKind.BUNDLE
                else hash_file(path, algo, self.cancel)
            )
        except OperationCancelled:
            raise
        except OSError as exc:
            raise SourceChanged(f"could not re-verify source content: {exc}") from exc
        if actual != expected:
            raise SourceChanged("source content changed after it was copied")

    @staticmethod
    def _free_dest(dst: Path) -> Path:
        """Return ``dst`` or a numbered variant that does not exist yet."""
        if not os.path.lexists(dst):
            return dst
        n = 2
        while True:
            candidate = dst.with_name(numbered_name(dst.name, n))
            if not os.path.lexists(candidate):
                return candidate
            n += 1

    def _record_placed(self, action: PlannedAction, final: Path, status: RecordStatus) -> None:
        """Move the inventory record from source disk to destination disk."""
        item = action.item
        src_store = self._stores.get(str(action.src_disk))
        if src_store is not None and (final != item.abs_path):
            src_store.delete(item.rel_path)
        dst_store = self._stores.get(str(action.dst_disk))
        if dst_store is None:
            return
        if item.kind is ItemKind.BUNDLE:
            size, _f, mtime_ns = bundle_stats(final)
        else:
            st = final.lstat()
            size, mtime_ns = st.st_size, st.st_mtime_ns
        analysis = item.analysis.to_json_dict() if item.analysis else None
        if analysis is not None:
            analysis["analyzer_version"] = ANALYZER_VERSION
        dst_store.upsert(
            final.relative_to(action.dst_disk).as_posix(),
            kind=item.kind.value, size=size, mtime_ns=mtime_ns, hash=item.hash,
            mime=item.analysis.mime if item.analysis else None, category=action.category,
            target_rel=action.dst_rel, status=status, policy_version=POLICY_VERSION,
            analysis=analysis,
        )

    # =========================================================== in place
    def _mark_in_place(self, action: PlannedAction, result: ExecutionResult) -> None:
        self._verify_unchanged(action)
        self._record_placed(action, action.item.abs_path, RecordStatus.PLACED)
        result.marked_in_place += 1

    # ========================================================== same disk
    def _local_move(self, action: PlannedAction, result: ExecutionResult) -> None:
        self._verify_unchanged(action)
        src = action.item.abs_path
        dst = action.dst_abs
        dst.parent.mkdir(parents=True, exist_ok=True)
        if os.path.lexists(dst) and not os.path.samefile(src, dst):
            dst = self._free_dest(dst)
        os.rename(src, dst)  # atomic on the same volume
        self._touched_dirs.add(src.parent)
        status = RecordStatus.DUPLICATE if action.action is ActionType.DUPLICATE else RecordStatus.PLACED
        self._record_placed(action, dst, status)
        self._journal(action, "done", str(dst.relative_to(action.dst_disk)))
        result.done += 1
        log.info("%s: %s -> %s", action.action.label, action.src_rel, dst.relative_to(action.dst_disk))

    # ========================================================= cross disk
    def _has_space(self, mount: Path, size: int) -> bool:
        try:
            return shutil.disk_usage(mount).free - self.settings.exec_margin_bytes >= size
        except OSError:
            return False

    def _run_cross(self, actions: list[PlannedAction], plan: Plan, result: ExecutionResult) -> None:
        pending = sorted(actions, key=lambda a: a.size, reverse=True)
        parked: dict[int, Path] = {}  # id(action) -> path on staging
        staging = plan.staging
        while pending:
            self._guard()
            progressed = False
            for action in list(pending):
                self._guard()
                if not self._has_space(action.dst_disk, action.size):
                    continue
                pending.remove(action)
                progressed = True
                src_override = parked.pop(id(action), None)
                self._run_one(action, result,
                              lambda a, r, s=src_override: self._cross_move(a, r, s))
            if progressed or not pending:
                continue
            # Deadlock: everything waits for space. Park something on staging.
            if staging is not None:
                blocked_targets = defaultdict(int)
                for a in pending:
                    blocked_targets[str(a.dst_disk)] += 1
                candidates = [
                    a for a in pending
                    if id(a) not in parked and self._has_space(staging.mount, a.size)
                ]
                candidates.sort(key=lambda a: (blocked_targets[str(a.src_disk)], a.size), reverse=True)
                if candidates:
                    victim = candidates[0]
                    try:
                        parked[id(victim)] = self._park(victim)
                        continue
                    except (OSError, VerificationFailed, SourceChanged) as exc:
                        log.error("Could not park %s on staging: %s", victim.src_rel, exc)
            for action in pending:
                where = parked.get(id(action))
                if where is not None:
                    result.left_on_staging.append(str(where))
                result.failed.append((f"{action.src_disk.name}:{action.src_rel}",
                                      f"not enough free space on {action.dst_disk.name}"
                                      + (f" (file is safe on staging: {where})" if where else "")))
            break

    def _cross_move(self, action: PlannedAction, result: ExecutionResult, src_override: Path | None) -> None:
        item = action.item
        src = src_override or item.abs_path
        if src_override is None:
            self._verify_unchanged(action)
            if not os.access(src.parent, os.W_OK):
                raise OSError(f"no permission to remove source from {src.parent}")
        dst = action.dst_abs
        dst.parent.mkdir(parents=True, exist_ok=True)
        tmp = self._copy(src, dst.parent, item.kind, item.hash)
        try:
            final = self._free_dest(dst)
            os.rename(tmp, final)
        except BaseException:
            self._remove(tmp)
            raise
        if self.settings.backup_to_staging and src_override is None:
            try:
                self._backup(action, src)
            except BaseException:
                self._remove(final)  # no backup -> do not touch the source
                raise
        try:
            if src_override is None:
                self._verify_unchanged(action)
            # Verify the exact source path used for this copy (the original disk
            # or a file temporarily parked on the staging disk).
            self._verify_content_unchanged(action, src)
        except (SourceChanged, OperationCancelled):
            self._remove(final)
            raise
        self._remove(src)
        if src_override is None:
            self._touched_dirs.add(src.parent)
        self._record_placed(action, final, RecordStatus.PLACED)
        self._journal(action, "done", str(final.relative_to(action.dst_disk)))
        result.done += 1
        result.bytes_moved += item.size
        log.info("Moved %s:%s -> %s:%s (%s)", action.src_disk.name, action.src_rel,
                 action.dst_disk.name, final.relative_to(action.dst_disk), human_size(item.size))

    def _park(self, action: PlannedAction) -> Path:
        """Move a source to the staging disk to break a space deadlock."""
        assert action.item.hash is not None
        self._verify_unchanged(action)
        plan_staging = self._staging_root(action)
        plan_staging.mkdir(parents=True, exist_ok=True)
        tmp = self._copy(action.item.abs_path, plan_staging, action.item.kind, action.item.hash)
        target = self._free_dest(plan_staging / action.item.name)
        os.rename(tmp, target)
        try:
            self._verify_unchanged(action)
            self._verify_content_unchanged(action)
        except BaseException:
            # The original is still present. Remove the staging copy if the
            # final verification fails or the user cancels the operation.
            self._remove(target)
            raise
        self._remove(action.item.abs_path)
        self._touched_dirs.add(action.item.abs_path.parent)
        src_store = self._stores.get(str(action.src_disk))
        if src_store is not None:
            src_store.delete(action.src_rel)
            src_store.journal("park", action.src_rel, str(target), action.item.hash, action.size, "done")
        log.info("Parked %s on staging at %s", action.src_rel, target)
        return target

    def _staging_root(self, action: PlannedAction) -> Path:
        staging = self._plan.staging if self._plan else None
        if staging is None:
            raise RuntimeError("no staging disk configured")
        return (staging.mount / ".sds-staging" / self._run_id / action.src_disk.name
                / Path(action.src_rel).parent)

    def _backup(self, action: PlannedAction, src: Path) -> None:
        """Keep a verified safety copy on the staging disk before deleting ``src``."""
        staging = self._plan.staging if self._plan else None
        if staging is None:
            raise RuntimeError("backup requested but no staging disk selected")
        if not self._has_space(staging.mount, action.size):
            raise OSError("not enough space on the staging disk for the backup copy")
        root = (staging.mount / f"{self.settings.library_root}-Backup" / self._run_id
                / action.src_disk.name / Path(action.src_rel).parent)
        root.mkdir(parents=True, exist_ok=True)
        tmp = self._copy(src, root, action.item.kind, action.item.hash)
        os.rename(tmp, self._free_dest(root / src.name))

    # ----------------------------------------------------------- copying
    def _copy(self, src: Path, dst_dir: Path, kind: ItemKind, expected: str | None) -> Path:
        """Copy ``src`` into ``dst_dir`` under a temporary name and verify it."""
        tmp = dst_dir / f"{PARTIAL_PREFIX}{uuid.uuid4().hex[:8]}-{src.name}"[:255]
        try:
            if kind is ItemKind.BUNDLE:
                self._copy_tree(src, tmp)
                if expected:
                    algo = expected.split(":")[0].removeprefix("bundle-")
                    actual = hash_bundle(tmp, algo, self.cancel)
                    if actual != expected:
                        raise VerificationFailed("bundle copy does not match the analyzed source")
            else:
                self._copy_file(src, tmp, expected)
        except BaseException:
            self._remove(tmp)
            raise
        return tmp

    def _copy_file(self, src: Path, dst: Path, expected: str | None) -> None:
        algo = expected.split(":")[0] if expected else None
        name, hasher = new_hasher(algo)
        with open(src, "rb") as fin, open(dst, "xb") as fout:
            while True:
                self._guard()
                chunk = fin.read(CHUNK)
                if not chunk:
                    break
                hasher.update(chunk)
                fout.write(chunk)
                self._advance(len(chunk), src.name)
            fout.flush()
            os.fsync(fout.fileno())
        source_hash = f"{name}:{hasher.hexdigest()}"
        if expected and source_hash != expected:
            raise SourceChanged("content differs from the dry run")
        if hash_file(dst, name, self.cancel) != source_hash:
            raise VerificationFailed("copy verification failed (hash mismatch)")
        self._copy_stat(src, dst)

    def _copy_tree(self, src: Path, dst: Path) -> None:
        dst.mkdir()
        dirs: list[tuple[Path, Path]] = [(src, dst)]
        for dirpath, dirnames, filenames in os.walk(src, followlinks=False):
            rel = Path(dirpath).relative_to(src)
            target_dir = dst / rel
            for dname in dirnames:
                s = Path(dirpath) / dname
                d = target_dir / dname
                if s.is_symlink():
                    os.symlink(os.readlink(s), d)
                else:
                    d.mkdir()
                    dirs.append((s, d))
            for fname in filenames:
                s = Path(dirpath) / fname
                d = target_dir / fname
                if s.is_symlink():
                    os.symlink(os.readlink(s), d)
                elif s.is_file():
                    self._copy_file(s, d, None)
            dirnames[:] = [n for n in dirnames if not (Path(dirpath) / n).is_symlink()]
        for s, d in reversed(dirs):  # restore folder times bottom-up
            self._copy_stat(s, d)

    @staticmethod
    def _copy_stat(src: Path, dst: Path) -> None:
        try:
            shutil.copystat(src, dst, follow_symlinks=False)
        except OSError:
            # exFAT / FAT cannot store extended attributes or flags; keep times at least.
            try:
                st = src.lstat()
                os.utime(dst, ns=(st.st_atime_ns, st.st_mtime_ns), follow_symlinks=False)
            except OSError:
                pass

    def _advance(self, nbytes: int, name: str) -> None:
        self._bytes_done += nbytes
        now = time.monotonic()
        if now - self._last_report > 0.25:
            self._last_report = now
            self.progress(min(0.99, self._bytes_done / self._bytes_total),
                          f"Copying {name} ({human_size(self._bytes_done)} / {human_size(self._bytes_total)})")

    @staticmethod
    def _remove(path: Path) -> None:
        if path.is_dir() and not path.is_symlink():
            shutil.rmtree(path)
        elif os.path.lexists(path):
            path.unlink()

    # ----------------------------------------------------------- cleanup
    def _cleanup_dirs(self, plan: Plan) -> None:
        mounts = {d.mount for d in plan.disks}
        protected = set()
        for m in mounts:
            protected |= {m, m / self.settings.library_root, m / self.settings.todelete_root,
                          m / META_DIR_NAME}
        for start in sorted(self._touched_dirs, key=lambda p: len(p.parts), reverse=True):
            current = start
            while current not in protected and any(current.is_relative_to(m) for m in mounts):
                try:
                    entries = os.listdir(current)
                    if any(e not in _JUNK for e in entries):
                        break
                    for junk in entries:
                        (current / junk).unlink()
                    current.rmdir()
                    log.debug("Removed empty folder %s", current)
                except OSError:
                    break
                current = current.parent

