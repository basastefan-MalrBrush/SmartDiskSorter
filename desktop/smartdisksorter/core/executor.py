"""Executes a reviewed :class:`Plan` using a recoverable multi-step SHA-256 transaction state machine."""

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
from ..models import ActionType, ExecutionResult, ItemKind, Plan, PlannedAction, RecordStatus, TxState
from ..utils import CancelToken, OperationCancelled, ProgressCallback, human_size, numbered_name
from .hashing import CHUNK, compute_sha256, is_sha256_digest, new_hasher
from .scanner import bundle_stats
from .store import MetadataStore

log = logging.getLogger(__name__)

PARTIAL_PREFIX = ".sds-partial-"
_JUNK = {".DS_Store", "Thumbs.db", ".localized", "desktop.ini"}


def _disk_label(mount: Path) -> str:
    return mount.name or str(mount).rstrip("\\/")


class SourceChanged(Exception):
    pass


class VerificationFailed(Exception):
    pass


class ReconciliationRequired(Exception):
    pass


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
            "Execution finished: %d done, %d failed, %d changed, %d reconciliation, %s moved across disks",
            result.done, len(result.failed), len(result.skipped_changed),
            len(result.reconciliation_needed), human_size(result.bytes_moved),
        )
        return result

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
        src = f"{_disk_label(action.src_disk)}:{action.src_rel}"
        try:
            func(action, result)
        except OperationCancelled:
            raise
        except SourceChanged as exc:
            result.skipped_changed.append(src)
            log.warning("Skipped (changed since dry run): %s - %s", src, exc)
            self._journal(action, "skipped", str(exc))
        except ReconciliationRequired as exc:
            msg = str(exc)
            result.reconciliation_needed.append(f"{src}: {msg}")
            result.failed.append((src, msg))
            log.error("Needs reconciliation: %s -> %s: %s", src, action.dst_rel, msg)
            self._journal(action, "reconciliation_required", msg)
        except (OSError, VerificationFailed, RuntimeError) as exc:
            result.failed.append((src, str(exc)))
            log.error("Failed: %s -> %s: %s", src, action.dst_rel, exc)
            self._journal(action, "failed", str(exc))

    def _journal(self, action: PlannedAction, outcome: str, detail: str = "") -> None:
        store = self._stores.get(str(action.src_disk))
        if store is not None:
            store.journal(
                action.action.value, action.src_rel,
                f"{_disk_label(action.dst_disk)}:{action.dst_rel}",
                action.item.ref_sha256 or action.item.hash,
                action.size, outcome, detail,
            )

    def _tx(
        self,
        tx_id: str,
        action: PlannedAction,
        state: TxState,
        dst_rel: str,
        detail: str = "",
    ) -> None:
        for disk_key in {str(action.src_disk), str(action.dst_disk)}:
            store = self._stores.get(disk_key)
            if store is not None:
                store.record_tx(
                    tx_id=tx_id,
                    run_id=self._run_id,
                    action=action.action.value,
                    src_disk=str(action.src_disk),
                    src_rel=action.src_rel,
                    dst_disk=str(action.dst_disk),
                    dst_rel=dst_rel,
                    item_kind=action.item.kind.value,
                    ref_sha256=action.item.ref_sha256,
                    state=state,
                    detail=detail,
                )

    @staticmethod
    def _require_ref_sha256(action: PlannedAction) -> str:
        ref = action.item.ref_sha256
        if is_sha256_digest(ref):
            return ref  # type: ignore[return-value]
        if is_sha256_digest(action.item.hash):
            action.item.ref_sha256 = action.item.hash
            return action.item.hash  # type: ignore[return-value]
        raise VerificationFailed("missing approved dry-run SHA-256 reference digest")

    def _verify_metadata_unchanged(self, action: PlannedAction, path: Path | None = None) -> None:
        path = path or action.item.abs_path
        item = action.item
        try:
            st = path.lstat()
        except FileNotFoundError as exc:
            raise SourceChanged("source no longer exists") from exc
        if item.kind is ItemKind.BUNDLE:
            if not stat.S_ISDIR(st.st_mode):
                raise SourceChanged("bundle is no longer a folder")
            size, _files, newest = bundle_stats(path, self.cancel)
            if size != item.size or newest != item.mtime_ns:
                raise SourceChanged("bundle content changed")
        elif st.st_size != item.size or st.st_mtime_ns != item.mtime_ns:
            raise SourceChanged("size or modification time changed")

    def _verify_source_matches_reference(self, action: PlannedAction, path: Path | None = None) -> str:
        """Verify both metadata AND live SHA-256 of source match the approved dry-run digest."""
        target = path or action.item.abs_path
        expected_ref = self._require_ref_sha256(action)
        self._verify_metadata_unchanged(action, target)
        try:
            actual_sha256 = compute_sha256(target, action.item.kind, self.cancel)
        except FileNotFoundError as exc:
            raise SourceChanged("source disappeared during revalidation") from exc
        if actual_sha256 != expected_ref:
            raise SourceChanged("source SHA-256 content differs from approved dry-run reference")
        return expected_ref

    @staticmethod
    def _free_dest(dst: Path) -> Path:
        if not os.path.lexists(dst):
            return dst
        n = 2
        while True:
            candidate = dst.with_name(numbered_name(dst.name, n))
            if not os.path.lexists(candidate):
                return candidate
            n += 1

    def _record_placed(
        self,
        action: PlannedAction,
        final: Path,
        status: RecordStatus,
        delete_source_record: bool = True,
    ) -> None:
        item = action.item
        if delete_source_record:
            src_store = self._stores.get(str(action.src_disk))
            if src_store is not None and (final != item.abs_path):
                src_store.delete(item.rel_path)
        dst_store = self._stores.get(str(action.dst_disk))
        if dst_store is None:
            return
        if item.kind is ItemKind.BUNDLE:
            size, _f, mtime_ns = bundle_stats(final, self.cancel)
        else:
            st = final.lstat()
            size, mtime_ns = st.st_size, st.st_mtime_ns
        analysis = item.analysis.to_json_dict() if item.analysis else None
        if analysis is not None:
            analysis["analyzer_version"] = ANALYZER_VERSION
        dst_rel = final.relative_to(action.dst_disk).as_posix()
        dst_store.upsert(
            dst_rel,
            kind=item.kind.value, size=size, mtime_ns=mtime_ns,
            hash=item.hash or item.ref_sha256, ref_sha256=item.ref_sha256,
            mime=item.analysis.mime if item.analysis else None, category=action.category,
            target_rel=action.dst_rel, status=status, policy_version=POLICY_VERSION,
            analysis=analysis,
        )

    def _mark_in_place(self, action: PlannedAction, result: ExecutionResult) -> None:
        self._verify_metadata_unchanged(action)
        self._record_placed(action, action.item.abs_path, RecordStatus.PLACED)
        result.marked_in_place += 1

    def _local_move(self, action: PlannedAction, result: ExecutionResult) -> None:
        self._verify_source_matches_reference(action)
        src = action.item.abs_path
        dst = action.dst_abs
        dst.parent.mkdir(parents=True, exist_ok=True)
        if os.path.lexists(dst) and not os.path.samefile(src, dst):
            dst = self._free_dest(dst)
        os.rename(src, dst)
        self._touched_dirs.add(src.parent)
        status = RecordStatus.DUPLICATE if action.action is ActionType.DUPLICATE else RecordStatus.PLACED
        self._record_placed(action, dst, status)
        self._journal(action, "done", str(dst.relative_to(action.dst_disk)))
        result.done += 1
        log.info("%s: %s -> %s", action.action.label, action.src_rel, dst.relative_to(action.dst_disk))

    def _has_space(self, mount: Path, size: int) -> bool:
        try:
            return shutil.disk_usage(mount).free - self.settings.exec_margin_bytes >= size
        except OSError:
            return False

    def _run_cross(self, actions: list[PlannedAction], plan: Plan, result: ExecutionResult) -> None:
        pending = sorted(actions, key=lambda a: a.size, reverse=True)
        parked: dict[int, Path] = {}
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
                    except (OSError, VerificationFailed, SourceChanged, ReconciliationRequired) as exc:
                        log.error("Could not park %s on staging: %s", victim.src_rel, exc)
            for action in pending:
                where = parked.get(id(action))
                if where is not None:
                    result.left_on_staging.append(str(where))
                result.failed.append((f"{_disk_label(action.src_disk)}:{action.src_rel}",
                                      f"not enough free space on {_disk_label(action.dst_disk)}"
                                      + (f" (file is safe on staging: {where})" if where else "")))
            break

    def _cross_move(self, action: PlannedAction, result: ExecutionResult, src_override: Path | None) -> None:
        item = action.item
        src = src_override or item.abs_path
        expected_ref = self._require_ref_sha256(action)
        tx_id = uuid.uuid4().hex

        if src_override is None:
            self._verify_source_matches_reference(action, src)
            if not os.access(src.parent, os.W_OK):
                raise OSError(f"no permission to remove source from {src.parent}")
        else:
            actual_parked = compute_sha256(src, item.kind, self.cancel)
            if actual_parked != expected_ref:
                raise VerificationFailed("staged copy SHA-256 differs from approved reference")

        dst = action.dst_abs
        dst.parent.mkdir(parents=True, exist_ok=True)
        self._tx(tx_id, action, TxState.COPY_STARTED, action.dst_rel)

        tmp = self._copy(src, dst.parent, item.kind, expected_ref)
        try:
            final = self._free_dest(dst)
            os.rename(tmp, final)
        except BaseException:
            self._remove_if_exists(tmp)
            raise

        final_rel = final.relative_to(action.dst_disk).as_posix()
        self._tx(tx_id, action, TxState.DESTINATION_VERIFIED, final_rel, "SHA-256 verified")

        if self.settings.backup_to_staging and src_override is None:
            try:
                self._backup(action, src, expected_ref)
            except BaseException:
                # Only remove newly created destination if the original source is still intact
                if self._source_intact(src, item.kind, expected_ref):
                    self._remove_if_exists(final)
                else:
                    self._record_placed(action, final, RecordStatus.PLACED, delete_source_record=False)
                    self._tx(tx_id, action, TxState.NEEDS_RECONCILIATION, final_rel,
                             "backup failed and source could not be confirmed intact; verified destination preserved")
                    raise ReconciliationRequired(
                        f"backup failed and source unverified; verified destination preserved at {final_rel}"
                    )
                raise

        try:
            if src_override is None:
                self._verify_source_matches_reference(action, src)
            else:
                if compute_sha256(src, item.kind, self.cancel) != expected_ref:
                    raise SourceChanged("staged source SHA-256 changed before delete")
        except SourceChanged:
            if os.path.lexists(src) and self._source_still_on_disk(src, item.kind):
                self._remove_if_exists(final)
                self._tx(tx_id, action, TxState.INVENTORY_COMMITTED, final_rel, "aborted: source changed, kept source")
                raise
            # Source vanished concurrently; keep the verified destination as the last good copy!
            self._record_placed(action, final, RecordStatus.PLACED, delete_source_record=False)
            self._tx(tx_id, action, TxState.NEEDS_RECONCILIATION, final_rel,
                     "source disappeared before delete; verified destination preserved")
            raise ReconciliationRequired(
                f"source disappeared before deletion; verified destination preserved at {final_rel}"
            )

        self._tx(tx_id, action, TxState.SOURCE_REVALIDATED, final_rel)
        self._tx(tx_id, action, TxState.SOURCE_DELETE_STARTED, final_rel)

        try:
            self._remove(src)
        except OSError as exc:
            # NEVER delete the verified destination copy once source deletion was attempted!
            self._record_placed(action, final, RecordStatus.PLACED, delete_source_record=False)
            if os.path.lexists(src):
                state_detail = f"BOTH_COPIES_RETAINED (verified destination at {final_rel}; source cleanup failed: {exc})"
            else:
                state_detail = f"PARTIAL_SOURCE_DELETE (verified destination at {final_rel}; cleanup error: {exc})"
            self._tx(tx_id, action, TxState.NEEDS_RECONCILIATION, final_rel, state_detail)
            raise ReconciliationRequired(state_detail) from exc

        self._tx(tx_id, action, TxState.SOURCE_DELETE_COMPLETED, final_rel)
        if src_override is None:
            self._touched_dirs.add(src.parent)
        self._record_placed(action, final, RecordStatus.PLACED, delete_source_record=True)
        self._journal(action, "done", final_rel)
        self._tx(tx_id, action, TxState.INVENTORY_COMMITTED, final_rel)
        result.done += 1
        result.bytes_moved += item.size
        log.info("Moved %s:%s -> %s:%s (%s)", _disk_label(action.src_disk), action.src_rel,
                 _disk_label(action.dst_disk), final_rel, human_size(item.size))

    def _source_intact(self, src: Path, kind: ItemKind, expected_ref: str) -> bool:
        try:
            return os.path.lexists(src) and compute_sha256(src, kind, self.cancel) == expected_ref
        except (OSError, OperationCancelled):
            return False

    @staticmethod
    def _source_still_on_disk(src: Path, kind: ItemKind) -> bool:
        if not os.path.lexists(src):
            return False
        if kind is ItemKind.BUNDLE:
            return src.is_dir()
        return src.is_file()

    def _park(self, action: PlannedAction) -> Path:
        expected_ref = self._require_ref_sha256(action)
        tx_id = uuid.uuid4().hex
        src = action.item.abs_path
        self._verify_source_matches_reference(action, src)
        plan_staging = self._staging_root(action)
        plan_staging.mkdir(parents=True, exist_ok=True)
        self._tx(tx_id, action, TxState.COPY_STARTED, f"staging:{action.item.name}")
        tmp = self._copy(src, plan_staging, action.item.kind, expected_ref)
        target = self._free_dest(plan_staging / action.item.name)
        try:
            os.rename(tmp, target)
        except BaseException:
            self._remove_if_exists(tmp)
            raise
        self._tx(tx_id, action, TxState.DESTINATION_VERIFIED, f"staging:{target.name}")
        try:
            self._verify_source_matches_reference(action, src)
        except SourceChanged:
            if os.path.lexists(src):
                self._remove_if_exists(target)
                self._tx(tx_id, action, TxState.INVENTORY_COMMITTED, str(target), "park aborted: source changed")
                raise
            self._tx(tx_id, action, TxState.NEEDS_RECONCILIATION, str(target),
                     "source disappeared before park delete; staged copy preserved")
            raise ReconciliationRequired(f"source disappeared; staged copy preserved at {target}")
        self._tx(tx_id, action, TxState.SOURCE_REVALIDATED, str(target))
        self._tx(tx_id, action, TxState.SOURCE_DELETE_STARTED, str(target))
        try:
            self._remove(src)
        except OSError as exc:
            self._tx(tx_id, action, TxState.NEEDS_RECONCILIATION, str(target),
                     f"BOTH_COPIES_RETAINED (staged at {target}; source remove failed: {exc})")
            raise ReconciliationRequired(
                f"staged copy preserved at {target}; source deletion failed: {exc}"
            ) from exc
        self._tx(tx_id, action, TxState.SOURCE_DELETE_COMPLETED, str(target))
        self._touched_dirs.add(src.parent)
        src_store = self._stores.get(str(action.src_disk))
        if src_store is not None:
            src_store.delete(action.src_rel)
            src_store.journal("park", action.src_rel, str(target), expected_ref, action.size, "done")
        self._tx(tx_id, action, TxState.INVENTORY_COMMITTED, str(target))
        log.info("Parked %s on staging at %s", action.src_rel, target)
        return target

    def _staging_root(self, action: PlannedAction) -> Path:
        staging = self._plan.staging if self._plan else None
        if staging is None:
            raise RuntimeError("no staging disk configured")
        return (staging.mount / ".sds-staging" / self._run_id / _disk_label(action.src_disk).replace(":", "")
                / Path(action.src_rel).parent)

    def _backup(self, action: PlannedAction, src: Path, expected_ref: str) -> None:
        staging = self._plan.staging if self._plan else None
        if staging is None:
            raise RuntimeError("backup requested but no staging disk selected")
        if not self._has_space(staging.mount, action.size):
            raise OSError("not enough space on the staging disk for the backup copy")
        root = (staging.mount / f"{self.settings.library_root}-Backup" / self._run_id
                / _disk_label(action.src_disk).replace(":", "") / Path(action.src_rel).parent)
        root.mkdir(parents=True, exist_ok=True)
        tmp = self._copy(src, root, action.item.kind, expected_ref)
        os.rename(tmp, self._free_dest(root / src.name))

    def _copy(self, src: Path, dst_dir: Path, kind: ItemKind, expected_ref: str) -> Path:
        tmp = dst_dir / f"{PARTIAL_PREFIX}{uuid.uuid4().hex[:8]}-{src.name}"[:255]
        try:
            if kind is ItemKind.BUNDLE:
                self._copy_tree(src, tmp)
                actual = compute_sha256(tmp, ItemKind.BUNDLE, self.cancel)
                if actual != expected_ref:
                    raise VerificationFailed("bundle destination SHA-256 does not match approved dry-run reference")
            else:
                self._copy_file(src, tmp, expected_ref)
        except BaseException:
            self._remove_if_exists(tmp)
            raise
        return tmp

    def _copy_file(self, src: Path, dst: Path, expected_ref: str | None) -> None:
        name, hasher = new_hasher("sha256")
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
        stream_sha256 = f"{name}:{hasher.hexdigest()}"
        if expected_ref is not None and stream_sha256 != expected_ref:
            raise SourceChanged("source SHA-256 differs from approved dry-run reference")
        dest_sha256 = compute_sha256(dst, ItemKind.FILE, self.cancel)
        if expected_ref is not None and dest_sha256 != expected_ref:
            raise VerificationFailed("destination SHA-256 does not match approved dry-run reference")
        if dest_sha256 != stream_sha256:
            raise VerificationFailed("copy verification failed (written file digest mismatch)")
        self._copy_stat(src, dst)

    def _copy_tree(self, src: Path, dst: Path) -> None:
        dst.mkdir()
        dirs: list[tuple[Path, Path]] = [(src, dst)]
        for dirpath, dirnames, filenames in os.walk(src, followlinks=False):
            rel = Path(dirpath).relative_to(src)
            target_dir = dst / rel
            kept: list[str] = []
            for dname in dirnames:
                s = Path(dirpath) / dname
                d = target_dir / dname
                if s.is_symlink():
                    os.symlink(os.readlink(s), d)
                else:
                    d.mkdir()
                    dirs.append((s, d))
                    kept.append(dname)
            dirnames[:] = kept
            for fname in filenames:
                s = Path(dirpath) / fname
                d = target_dir / fname
                if s.is_symlink():
                    os.symlink(os.readlink(s), d)
                elif s.is_file():
                    self._copy_file(s, d, None)
        for s, d in reversed(dirs):
            self._copy_stat(s, d)

    @staticmethod
    def _copy_stat(src: Path, dst: Path) -> None:
        try:
            shutil.copystat(src, dst, follow_symlinks=False)
        except OSError:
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

    @classmethod
    def _remove_if_exists(cls, path: Path) -> None:
        try:
            cls._remove(path)
        except OSError:
            pass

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
