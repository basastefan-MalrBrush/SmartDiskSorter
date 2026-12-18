"""Dry run: scan -> incremental filter -> analyze -> dedupe -> classify -> allocate -> plan."""

from __future__ import annotations

import logging
import os
import time
from collections import defaultdict
from pathlib import Path

from ..analysis.analyzer import FileAnalyzer
from ..analysis.classifier import Classifier, resolve_category
from ..analysis.filetypes import SIDECAR_EXTENSIONS
from ..config import ANALYZER_VERSION, POLICY_VERSION, Settings
from ..models import (
    ActionType,
    DiskInfo,
    DiskProjection,
    FileAnalysis,
    ItemKind,
    Plan,
    PlannedAction,
    RecordStatus,
    ScannedItem,
    SkippedEntry,
)
from ..utils import (
    CancelToken,
    OperationCancelled,
    ProgressCallback,
    casefold_path,
    human_size,
    numbered_name,
    safe_filename,
    split_name,
)
from . import disks as disks_mod
from .allocator import AllocUnit, DiskCapacity, allocate
from .hashing import compute_sha256, default_algo, hash_bundle, hash_file, is_sha256_digest
from .scanner import Scanner
from .store import FileRecord, MetadataStore
from .structure import FolderRequest, choose_folders

log = logging.getLogger(__name__)

_STRICT_SIDECARS = {"xmp", "aae", "thm", "lrv", "lrf", "dop", "pp3", "cos", "on1"}
_SIDECAR_PRIMARY_CATEGORIES = {"Photo", "Video", "Audio", "Music"}
_LIBRARY_WORDS = {
    "projects", "screenshots", "undated", "unsorted", "recordings", "snippets", "catalogs",
    "screen recordings", "subtitles", "packages", "bundles", "disk images", "installers",
    "software", "libraries", "applications", "photo", "video", "audio", "music", "documents",
    "books", "archives", "code", "design", "3d", "fonts", "data", "other", "spreadsheets",
    "presentations", "pdf", "word", "text", "duplicates",
}


def _ext(name: str) -> str:
    return name.rsplit(".", 1)[-1].lower() if "." in name else ""


def _disk_label(mount: Path) -> str:
    return mount.name or str(mount).rstrip("\\/")


class Planner:
    def __init__(
        self,
        settings: Settings,
        progress: ProgressCallback | None = None,
        cancel: CancelToken | None = None,
    ) -> None:
        self.settings = settings
        self.progress = progress or (lambda _f, _m: None)
        self.cancel = cancel or CancelToken()
        generic = _LIBRARY_WORDS | {settings.library_root.lower(), settings.todelete_root.lower()}
        self.analyzer = FileAnalyzer(settings, extra_generic=generic)
        self.classifier = Classifier(settings)
        self.hash_algo = default_algo()

    def plan(
        self, disks: list[DiskInfo], staging: DiskInfo | None = None, refresh_usage: bool = True
    ) -> Plan:
        started = time.time()
        disks = [d for d in disks if not staging or d.key != staging.key]
        if refresh_usage:
            disks = [disks_mod.refresh(d) for d in disks]
        if not disks:
            raise ValueError("Select at least one disk to sort.")
        plan = Plan(disks=disks, staging=staging)
        plan.projections = {d.key: DiskProjection(d) for d in disks}
        try:
            items, placed_hashes, placed_sizes = self._collect(plan)
            self._link_sidecars(items, plan)
            duplicates = self._find_duplicates(items, placed_hashes)
            self._classify(items)
            targets = self._allocate(items, duplicates, placed_sizes, plan)
            self._build_actions(items, duplicates, targets, plan)
            self._ensure_transfer_sha256(plan)
        except OperationCancelled:
            plan.cancelled = True
            plan.actions.clear()
            log.info("Dry run cancelled by user")
        plan.duration_s = time.time() - started
        self.progress(1.0, "Dry run cancelled" if plan.cancelled else "Dry run complete")
        return plan

    def _collect(
        self, plan: Plan
    ) -> tuple[list[ScannedItem], dict[str, tuple[Path, str]], list[int]]:
        items: list[ScannedItem] = []
        placed_hashes: dict[str, tuple[Path, str]] = {}
        placed_sizes: list[int] = []
        scanner = Scanner(self.settings, self.progress, self.cancel)

        per_disk: list[tuple[DiskInfo, list[ScannedItem], dict[str, FileRecord], bool]] = []
        for disk in plan.disks:
            self.progress(None, f"Scanning {disk.name}...")
            with MetadataStore(disk.mount) as store:
                store.disk_id()
                stored_policy = store.read_policy_version()
                policy_changed = stored_policy is not None and stored_policy != POLICY_VERSION
                if policy_changed:
                    plan.policy_changed.append(disk.name)
                open_txs = store.list_open_transactions()
                if open_txs:
                    plan.warnings.append(
                        f"{disk.name}: {len(open_txs)} unfinished or reconciliation-pending "
                        "transfer(s) recorded from an earlier run - inspect Inventory/Log"
                    )
                records = store.all_records()
            found: list[ScannedItem] = []
            seen: set[str] = set()
            for entry in scanner.scan(disk.mount):
                if isinstance(entry, SkippedEntry):
                    plan.skipped.append(entry)
                    continue
                seen.add(entry.rel_path)
                rec = records.get(entry.rel_path)
                unchanged = (
                    rec is not None and rec.size == entry.size
                    and rec.mtime_ns == entry.mtime_ns and rec.kind == entry.kind.value
                )
                if unchanged and rec is not None:
                    entry.previous_status = rec.status
                    if (
                        rec.status == RecordStatus.PLACED.value
                        and not policy_changed
                        and not self.settings.verify_hashes
                    ):
                        plan.skipped.append(SkippedEntry(disk.mount, entry.rel_path,
                                                         "already processed (unchanged)", entry.size))
                        if rec.hash:
                            placed_hashes.setdefault(rec.hash, (disk.mount, entry.rel_path))
                        placed_sizes.append(entry.size)
                        continue
                found.append(entry)
            per_disk.append((disk, found, records, bool(policy_changed)))
            self._purge_stale(disk, records, seen)

        total_bytes = sum(i.size for _d, found, _r, _p in per_disk for i in found) or 1
        done_bytes = 0
        for disk, found, records, _policy_changed in per_disk:
            with MetadataStore(disk.mount) as store:
                for item in found:
                    if self.cancel.cancelled:
                        raise OperationCancelled()
                    self.progress(min(0.95, done_bytes / total_bytes),
                                  f"Analyzing {disk.name}: {item.rel_path[-70:]}")
                    done_bytes += item.size
                    rec = records.get(item.rel_path)
                    try:
                        ok = self._hash_and_analyze(item, rec)
                    except OperationCancelled:
                        raise
                    except PermissionError:
                        plan.skipped.append(SkippedEntry(disk.mount, item.rel_path, "permission denied", item.size))
                        continue
                    except OSError as exc:
                        plan.skipped.append(SkippedEntry(disk.mount, item.rel_path,
                                                         f"cannot read: {exc.strerror or exc}", item.size))
                        continue
                    if not ok:
                        plan.skipped.append(SkippedEntry(disk.mount, item.rel_path,
                                                         "already processed (hash verified)", item.size))
                        if item.hash:
                            placed_hashes.setdefault(item.hash, (disk.mount, item.rel_path))
                        placed_sizes.append(item.size)
                        continue
                    status = RecordStatus(item.previous_status) if item.previous_status else RecordStatus.ANALYZED
                    if not item.from_cache:
                        self._save_analysis(store, item, status, rec if item.previous_status else None)
                    items.append(item)
                    if item.analysis and item.analysis.type_mismatch:
                        plan.warnings.append(
                            f"{disk.name}:{item.rel_path} - extension '.{item.analysis.extension}' "
                            f"but content is {item.analysis.detected_type}; sorted by real type"
                        )
        return items, placed_hashes, placed_sizes

    def _hash_and_analyze(self, item: ScannedItem, rec: FileRecord | None) -> bool:
        unchanged = item.previous_status is not None and rec is not None
        hash_ok = bool(
            unchanged and rec.hash  # type: ignore[union-attr]
            and rec.hash.split(":")[0].removeprefix("bundle-") == self.hash_algo  # type: ignore[union-attr]
        )
        cached = rec.analysis if (unchanged and rec is not None) else None
        analysis_ok = bool(hash_ok and cached and cached.get("analyzer_version") == ANALYZER_VERSION)

        if hash_ok and not self.settings.verify_hashes:
            item.hash = rec.hash  # type: ignore[union-attr]
            if rec.ref_sha256 and is_sha256_digest(rec.ref_sha256):
                item.ref_sha256 = rec.ref_sha256
        else:
            if item.kind is ItemKind.BUNDLE:
                item.hash = hash_bundle(item.abs_path, self.hash_algo, self.cancel)
            else:
                item.hash = hash_file(item.abs_path, self.hash_algo, self.cancel)
            if self.settings.verify_hashes and unchanged and rec is not None and rec.hash != item.hash:
                analysis_ok = False
            if (
                self.settings.verify_hashes and unchanged and rec is not None
                and rec.status == RecordStatus.PLACED.value and rec.hash == item.hash
                and rec.policy_version == POLICY_VERSION
            ):
                return False

        if is_sha256_digest(item.hash):
            item.ref_sha256 = item.hash

        if analysis_ok:
            item.analysis = FileAnalysis.from_json_dict(cached)  # type: ignore[arg-type]
            item.from_cache = True
        else:
            item.analysis = self.analyzer.analyze(item)
        return True

    def _save_analysis(
        self, store: MetadataStore, item: ScannedItem, status: RecordStatus, previous: FileRecord | None
    ) -> None:
        assert item.analysis is not None
        data = item.analysis.to_json_dict()
        data["analyzer_version"] = ANALYZER_VERSION
        store.upsert(
            item.rel_path, kind=item.kind.value, size=item.size, mtime_ns=item.mtime_ns,
            hash=item.hash, ref_sha256=item.ref_sha256, mime=item.analysis.mime,
            category=previous.category if previous else None,
            target_rel=previous.target_rel if previous else None,
            status=status, policy_version=previous.policy_version if previous else None, analysis=data,
        )

    def _ensure_transfer_sha256(self, plan: Plan) -> None:
        """Compute canonical SHA-256 reference digests for every item scheduled for movement."""
        moving = [
            a for a in plan.actions
            if a.action in (ActionType.MOVE_CROSS_DISK, ActionType.MOVE_SAME_DISK, ActionType.DUPLICATE)
        ]
        if not moving:
            return
        by_disk: dict[Path, list[PlannedAction]] = defaultdict(list)
        for act in moving:
            by_disk[act.src_disk].append(act)

        dropped: set[int] = set()
        for disk_mount, actions in by_disk.items():
            need_write = False
            with MetadataStore(disk_mount) as store:
                for act in actions:
                    if self.cancel.cancelled:
                        raise OperationCancelled()
                    item = act.item
                    if is_sha256_digest(item.ref_sha256):
                        continue
                    if is_sha256_digest(item.hash):
                        item.ref_sha256 = item.hash
                        continue
                    try:
                        item.ref_sha256 = compute_sha256(item.abs_path, item.kind, self.cancel)
                    except OperationCancelled:
                        raise
                    except OSError as exc:
                        dropped.add(id(act))
                        plan.warnings.append(
                            f"{_disk_label(item.disk)}:{item.rel_path} - excluded from execution: "
                            f"cannot compute SHA-256 reference ({exc.strerror or exc})"
                        )
                        continue
                    rec = store.get(item.rel_path)
                    if rec is not None:
                        store.upsert(
                            item.rel_path,
                            kind=rec.kind, size=rec.size, mtime_ns=rec.mtime_ns,
                            hash=rec.hash, ref_sha256=item.ref_sha256, mime=rec.mime,
                            category=rec.category, target_rel=rec.target_rel,
                            status=RecordStatus(rec.status), policy_version=rec.policy_version,
                            analysis=rec.analysis,
                        )
                        need_write = True
                if need_write:
                    store.commit()
        if dropped:
            plan.actions = [a for a in plan.actions if id(a) not in dropped]

    def _purge_stale(self, disk: DiskInfo, records: dict[str, FileRecord], seen: set[str]) -> None:
        stale = [rel for rel in records if rel not in seen and not os.path.lexists(disk.mount / rel)]
        if not stale:
            return
        with MetadataStore(disk.mount) as store:
            for rel in stale:
                store.delete(rel)
        log.info("%s: removed %d stale inventory records", disk.name, len(stale))

    def _link_sidecars(self, items: list[ScannedItem], plan: Plan) -> None:
        index: dict[tuple[str, str, str], ScannedItem] = {}
        for item in items:
            if item.kind is not ItemKind.FILE or _ext(item.name) in _STRICT_SIDECARS:
                continue
            if item.analysis is None:
                continue
            if resolve_category(item.analysis) not in _SIDECAR_PRIMARY_CATEGORIES:
                continue
            parent = item.rel_path.rsplit("/", 1)[0] if "/" in item.rel_path else ""
            stem, _ = split_name(item.name)
            index.setdefault((str(item.disk), parent, item.name.lower()), item)
            index.setdefault((str(item.disk), parent, stem.lower()), item)

        orphans: list[ScannedItem] = []
        for item in items:
            ext = _ext(item.name)
            if item.kind is not ItemKind.FILE or ext not in SIDECAR_EXTENSIONS:
                continue
            parent = item.rel_path.rsplit("/", 1)[0] if "/" in item.rel_path else ""
            base = item.name[: -(len(ext) + 1)]
            primary = index.get((str(item.disk), parent, base.lower()))
            if primary is not None and primary is not item:
                item.sidecar_of = primary
            elif ext in _STRICT_SIDECARS:
                orphans.append(item)
        for orphan in orphans:
            items.remove(orphan)
            plan.skipped.append(SkippedEntry(orphan.disk, orphan.rel_path,
                                             "sidecar without its media file - left in place", orphan.size))

    def _find_duplicates(
        self, items: list[ScannedItem], placed: dict[str, tuple[Path, str]]
    ) -> dict[str, str]:
        groups: dict[str, list[ScannedItem]] = defaultdict(list)
        for item in items:
            if item.hash and item.size > 0 and item.sidecar_of is None:
                groups[item.hash].append(item)
        lib = self.settings.library_root + "/"
        duplicates: dict[str, str] = {}
        for digest, group in groups.items():
            if digest in placed:
                disk, rel = placed[digest]
                # A stale or platform-specific inventory record can point at
                # a digest that is also present in the current scan. Keep one
                # current representative instead of marking every current
                # copy as a duplicate; this is safer than over-deleting.
                keep = group[0] if group else None
                originals = f"{_disk_label(Path(disk))}:{rel}"
            else:
                if len(group) < 2:
                    continue
                group.sort(key=lambda i: (not i.rel_path.startswith(lib), i.mtime_ns, len(i.rel_path), i.uid))
                keep = group[0]
                originals = f"{_disk_label(keep.disk)}:{keep.rel_path}"
            for item in group:
                if item is not keep:
                    duplicates[item.uid] = originals
        for item in items:
            if item.sidecar_of is not None and item.sidecar_of.uid in duplicates:
                duplicates[item.uid] = duplicates[item.sidecar_of.uid]
        return duplicates

    def _classify(self, items: list[ScannedItem]) -> None:
        for item in items:
            if item.sidecar_of is None:
                item.classification = self.classifier.classify(item)
        for item in items:
            if item.sidecar_of is not None:
                item.classification = item.sidecar_of.classification

    def _allocate(
        self,
        items: list[ScannedItem],
        duplicates: dict[str, str],
        placed_sizes: list[int],
        plan: Plan,
    ) -> dict[str, Path]:
        self.progress(0.96, "Allocating disks...")
        mounts = {d.key: d.mount for d in plan.disks}
        capacities = [
            DiskCapacity(d.key, d.total, d.free, self.settings.reserve_for(d.total)) for d in plan.disks
        ]
        primaries = [i for i in items if i.sidecar_of is None and i.uid not in duplicates]
        sidecars: dict[str, list[ScannedItem]] = defaultdict(list)
        for item in items:
            if item.sidecar_of is not None and item.uid not in duplicates:
                sidecars[item.sidecar_of.uid].append(item)

        def full_size(item: ScannedItem) -> int:
            return item.size + sum(s.size for s in sidecars[item.uid])

        movable_on: dict[str, int] = defaultdict(int)
        for item in primaries:
            movable_on[str(item.disk)] += full_size(item)
        max_room = max(c.free - c.reserve + movable_on[c.key] for c in capacities)

        groups: dict[str, list[ScannedItem]] = defaultdict(list)
        for item in primaries:
            key = item.uid
            project = item.analysis.project if item.analysis else None
            if (
                self.settings.keep_projects_together and project and item.kind is ItemKind.FILE
                and item.classification is not None
            ):
                key = f"project::{item.classification.category}::{project}"
            groups[key].append(item)

        units: list[AllocUnit] = []
        members: dict[str, list[ScannedItem]] = {}
        for key, group in groups.items():
            size = sum(full_size(i) for i in group)
            if len(group) > 1 and size > max_room:
                plan.warnings.append(
                    f"Project '{key.split('::')[-1]}' ({human_size(size)}) is larger than any disk's free "
                    "room - its files are allocated individually"
                )
                subgroups = [[i] for i in group]
            else:
                subgroups = [group]
            for sub in subgroups:
                ukey = key if len(sub) == len(group) else sub[0].uid
                by_disk: dict[str, int] = defaultdict(int)
                for i in sub:
                    by_disk[str(i.disk)] += full_size(i)
                current = max(by_disk, key=by_disk.__getitem__)
                units.append(AllocUnit(ukey, sum(by_disk.values()), current, dict(by_disk)))
                members[ukey] = sub

        result = allocate(
            units, capacities, [u.size for u in units] + placed_sizes, self.settings.hysteresis
        )
        plan.bands = result.bands
        unplaceable = set(result.unplaceable)
        for key in unplaceable:
            plan.conflicts.append(
                f"Not enough free space anywhere for {key.split('::')[-1]} - left on its current disk"
            )

        targets: dict[str, Path] = {}
        for ukey, group in members.items():
            for item in group:
                if ukey in unplaceable:
                    targets[item.uid] = item.disk
                else:
                    targets[item.uid] = mounts[result.assignment[ukey]]
        return targets

    def _build_actions(
        self,
        items: list[ScannedItem],
        duplicates: dict[str, str],
        targets: dict[str, Path],
        plan: Plan,
    ) -> None:
        self.progress(0.98, "Designing folder structure...")
        lib = self.settings.library_root
        primaries = [i for i in items if i.sidecar_of is None and i.uid not in duplicates]
        sidecars: dict[str, list[ScannedItem]] = defaultdict(list)
        for item in items:
            if item.sidecar_of is not None:
                sidecars[item.sidecar_of.uid].append(item)

        requests = [
            FolderRequest(
                uid=i.uid,
                disk=str(targets[i.uid]),
                candidates=list(i.classification.candidates) if i.classification else ["Other"],
                split_key=i.classification.split_key if i.classification else None,
                weight=1 + len(sidecars[i.uid]),
            )
            for i in primaries
        ]

        def folder_exists(disk: str, folder: str) -> bool:
            return os.path.isdir(Path(disk) / lib / folder)

        def existing_count(disk: str, folder: str) -> int:
            try:
                return len(os.listdir(Path(disk) / lib / folder))
            except OSError:
                return 0

        folders = choose_folders(
            requests, folder_exists, self.settings.min_folder_items,
            self.settings.max_folder_items, existing_count,
        )

        reserved: dict[str, set[str]] = defaultdict(set)
        projections = plan.projections

        def claim(disk: Path, rel: str, own_rel: str | None) -> tuple[str, bool]:
            parent, _, name = rel.rpartition("/")
            candidate = rel
            n = 1
            while True:
                key = casefold_path(candidate)
                own = own_rel is not None and key == casefold_path(own_rel)
                if own or (key not in reserved[str(disk)] and not os.path.lexists(disk / candidate)):
                    reserved[str(disk)].add(key)
                    return candidate, n > 1
                n += 1
                candidate = f"{parent}/{numbered_name(name, n)}" if parent else numbered_name(name, n)

        for item in sorted(primaries, key=lambda i: (str(i.disk), i.rel_path)):
            assert item.classification is not None
            dst_disk = targets[item.uid]
            folder = self._sticky_folder(item, dst_disk, folders[item.uid])
            dst_rel = f"{lib}/{folder}/{safe_filename(item.name)}"
            same_disk = dst_disk == item.disk
            if same_disk and casefold_path(dst_rel) == casefold_path(item.rel_path):
                dst_rel = item.rel_path
                reserved[str(dst_disk)].add(casefold_path(dst_rel))
                action_type = ActionType.IN_PLACE
                renamed = False
            else:
                dst_rel, renamed = claim(dst_disk, dst_rel, item.rel_path if same_disk else None)
                action_type = ActionType.MOVE_SAME_DISK if same_disk else ActionType.MOVE_CROSS_DISK
                if renamed:
                    plan.conflicts.append(
                        f"Name clash at {_disk_label(dst_disk)}:{dst_rel.rsplit('/', 1)[0]} - "
                        f"'{item.name}' will be saved as '{dst_rel.rsplit('/', 1)[-1]}'"
                    )
            self._add(plan, PlannedAction(
                action_type, item, dst_disk, dst_rel, item.classification.category,
                item.classification.reason, renamed_due_to_conflict=renamed,
            ), projections)
            for side in sidecars[item.uid]:
                side_rel = self._sidecar_target(item, side, dst_rel)
                if action_type is ActionType.IN_PLACE and side.disk == dst_disk and \
                        casefold_path(side_rel) == casefold_path(side.rel_path):
                    reserved[str(dst_disk)].add(casefold_path(side_rel))
                    s_type, s_renamed = ActionType.IN_PLACE, False
                    side_rel = side.rel_path
                else:
                    same = side.disk == dst_disk
                    side_rel, s_renamed = claim(dst_disk, side_rel, side.rel_path if same else None)
                    s_type = ActionType.MOVE_SAME_DISK if same else ActionType.MOVE_CROSS_DISK
                self._add(plan, PlannedAction(
                    s_type, side, dst_disk, side_rel, item.classification.category,
                    f"sidecar of {item.name}", renamed_due_to_conflict=s_renamed,
                ), projections)

        todelete = f"{self.settings.todelete_root}/Duplicates"
        for item in sorted((i for i in items if i.uid in duplicates), key=lambda i: i.uid):
            dst_rel, _ = claim(item.disk, f"{todelete}/{item.rel_path}", None)
            category = item.classification.category if item.classification else "Duplicates"
            self._add(plan, PlannedAction(
                ActionType.DUPLICATE, item, item.disk, dst_rel, category,
                f"identical to {duplicates[item.uid]}", duplicate_of=duplicates[item.uid],
            ), projections)

        for proj in projections.values():
            reserve = self.settings.reserve_for(proj.disk.total)
            if proj.bytes_in and proj.free_after < reserve:
                plan.warnings.append(
                    f"{proj.disk.name}: projected free space {human_size(proj.free_after)} "
                    f"is below the reserve of {human_size(reserve)}"
                )

    def _sticky_folder(self, item: ScannedItem, dst_disk: Path, folder: str) -> str:
        lib = self.settings.library_root + "/"
        if dst_disk != item.disk or not item.rel_path.startswith(lib) or item.classification is None:
            return folder
        current = item.rel_path[len(lib):].rsplit("/", 1)[0] if "/" in item.rel_path[len(lib):] else ""
        cands = item.classification.candidates
        split = item.classification.split_key
        valid = set(cands) | ({f"{c}/{split}" for c in cands} if split else set())
        return current if current in valid else folder

    @staticmethod
    def _sidecar_target(primary: ScannedItem, side: ScannedItem, primary_dst: str) -> str:
        folder, _, new_name = primary_dst.rpartition("/")
        ext = _ext(side.name)
        base = side.name[: -(len(ext) + 1)]
        suffix = side.name[len(base):]
        if base.lower() == primary.name.lower():
            return f"{folder}/{new_name}{suffix}"
        new_stem, _ = split_name(new_name)
        return f"{folder}/{new_stem}{suffix}"

    @staticmethod
    def _add(plan: Plan, action: PlannedAction, projections: dict[str, DiskProjection]) -> None:
        plan.actions.append(action)
        if action.action is ActionType.MOVE_CROSS_DISK:
            projections[str(action.src_disk)].bytes_out += action.size
            projections[str(action.dst_disk)].bytes_in += action.size


__all__ = ["Planner"]
