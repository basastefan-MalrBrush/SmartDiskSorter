"""Regression tests for Desktop transaction integrity, SHA-256 reference validation, and crash recovery."""

from __future__ import annotations

import os
import shutil
import stat
import tempfile
import unittest
from pathlib import Path
from unittest import mock

from smartdisksorter.config import META_DIR_NAME, Settings
from smartdisksorter.core.disks import disk_info_for_path
from smartdisksorter.core.executor import Executor
from smartdisksorter.core.hashing import compute_sha256, hash_bundle
from smartdisksorter.core.planner import Planner
from smartdisksorter.core.store import MetadataStore
from smartdisksorter.models import ActionType, ItemKind, PlannedAction, RecordStatus, ScannedItem, TxState


class DataSafetyTests(unittest.TestCase):
    def setUp(self) -> None:
        self.root = Path(tempfile.mkdtemp(prefix="sds_safety_"))
        self.disk_a_dir = self.root / "DiskA"
        self.disk_b_dir = self.root / "DiskB"
        self.staging_dir = self.root / "Staging"
        for d in (self.disk_a_dir, self.disk_b_dir, self.staging_dir):
            d.mkdir()

    def tearDown(self) -> None:
        shutil.rmtree(self.root, ignore_errors=True)

    def _make_disk(self, path: Path, name: str, total: int, free: int):
        d = disk_info_for_path(path, info={"VolumeName": name, "Removable": True, "WritableVolume": True})
        d.total = total
        d.free = free
        d.used = total - free
        return d

    def _make_two_disks(self):
        return (
            self._make_disk(self.disk_a_dir, "DiskA", total=10 * 1024**3, free=5 * 1024**3),
            self._make_disk(self.disk_b_dir, "DiskB", total=100 * 1024**3, free=80 * 1024**3),
        )

    def test_same_size_restored_mtime_source_tampering_aborts_cleanly(self) -> None:
        src = self.disk_a_dir / "big_clip.mp4"
        src.write_bytes(b"\x00\x00\x00\x18ftypmp42" + b"A" * 50_000)
        orig_stat = src.stat()

        disk_a, disk_b = self._make_two_disks()
        settings = Settings(reserve_min_bytes=1024, exec_margin_bytes=1024)
        plan = Planner(settings).plan([disk_a, disk_b], refresh_usage=False)
        cross = [a for a in plan.actions_of(ActionType.MOVE_CROSS_DISK) if a.src_rel == "big_clip.mp4"]
        self.assertEqual(len(cross), 1)
        self.assertTrue((cross[0].item.ref_sha256 or "").startswith("sha256:"))

        # Tamper with file using exact same byte length and restored nanosecond timestamps
        src.write_bytes(b"\x00\x00\x00\x18ftypmp42" + b"B" * 50_000)
        os.utime(src, ns=(orig_stat.st_atime_ns, orig_stat.st_mtime_ns))

        res = Executor(settings).execute(plan)
        self.assertEqual(res.done, 0)
        self.assertEqual(len(res.skipped_changed), 1)
        self.assertTrue(src.exists(), "Modified source file must be preserved")
        self.assertIn(b"B" * 16, src.read_bytes())
        self.assertFalse(list((self.disk_b_dir / "SmartSorted").rglob("big_clip.mp4")))

    def test_bundle_tampering_with_restored_mtime_detected_by_sha256(self) -> None:
        bundle = self.disk_a_dir / "EditProject"
        (bundle / "nested").mkdir(parents=True)
        proj_file = bundle / "project.prproj"
        proj_file.write_bytes(b"PRPROJ-V1")
        asset = bundle / "nested" / "clip.txt"
        asset.write_bytes(b"CONTENT-1111" + b"0" * 4096)
        # Symlink inside bundle
        os.symlink("clip.txt", bundle / "nested" / "link.txt")

        orig_asset_stat = asset.lstat()
        orig_dir_stat = bundle.lstat()

        disk_a, disk_b = self._make_two_disks()
        settings = Settings(reserve_min_bytes=1024, exec_margin_bytes=1024)
        plan = Planner(settings).plan([disk_a, disk_b], refresh_usage=False)
        cross = plan.actions_of(ActionType.MOVE_CROSS_DISK)
        self.assertEqual(len(cross), 1)
        self.assertTrue((cross[0].item.ref_sha256 or "").startswith("bundle-sha256:"))

        # Tamper inside bundle without changing file size or mtime
        asset.write_bytes(b"CONTENT-2222" + b"0" * 4096)
        os.utime(asset, ns=(orig_asset_stat.st_atime_ns, orig_asset_stat.st_mtime_ns))
        os.utime(bundle, ns=(orig_dir_stat.st_atime_ns, orig_dir_stat.st_mtime_ns))

        res = Executor(settings).execute(plan)
        self.assertEqual(res.done, 0)
        self.assertEqual(len(res.skipped_changed), 1)
        self.assertTrue(bundle.is_dir())
        self.assertIn(b"CONTENT-2222", asset.read_bytes())

    def test_deterministic_bundle_hash_includes_symlinks_and_empty_dirs(self) -> None:
        b1 = self.disk_a_dir / "B1.app"
        (b1 / "Contents" / "EmptySubdir").mkdir(parents=True)
        (b1 / "Contents" / "bin.dat").write_bytes(b"abc123")
        os.symlink("bin.dat", b1 / "Contents" / "current")

        b2 = self.disk_a_dir / "B2.app"
        (b2 / "Contents" / "EmptySubdir").mkdir(parents=True)
        (b2 / "Contents" / "bin.dat").write_bytes(b"abc123")
        os.symlink("other.dat", b2 / "Contents" / "current")

        self.assertNotEqual(hash_bundle(b1, "sha256"), hash_bundle(b2, "sha256"))

    def test_destination_hash_mismatch_cleans_partial_and_preserves_source(self) -> None:
        src = self.disk_a_dir / "archive.zip"
        src.write_bytes(b"PK\x03\x04" + b"Z" * 20_000)

        disk_a, disk_b = self._make_two_disks()
        settings = Settings(reserve_min_bytes=1024, exec_margin_bytes=1024)
        plan = Planner(settings).plan([disk_a, disk_b], refresh_usage=False)

        real_compute = compute_sha256

        def fake_compute(path: Path, kind: ItemKind, cancel=None):
            if ".sds-partial-" in str(path):
                return "sha256:bad_dest"
            return real_compute(path, kind, cancel)

        with mock.patch("smartdisksorter.core.executor.compute_sha256", side_effect=fake_compute):
            res = Executor(settings).execute(plan)

        self.assertEqual(res.done, 0)
        self.assertEqual(len(res.failed), 1)
        self.assertIn("does not match", res.failed[0][1].lower())
        self.assertTrue(src.exists(), "Original source must remain intact on copy verification failure")
        partials = list(self.disk_b_dir.rglob(".sds-partial-*"))
        self.assertEqual(partials, [], "Partial destination files must be cleaned up on verification failure")

    def test_source_delete_failure_preserves_verified_destination_and_records_reconciliation(self) -> None:
        src = self.disk_a_dir / "master_video.mp4"
        payload = b"\x00\x00\x00\x18ftypmp42" + b"V" * 40_000
        src.write_bytes(payload)

        disk_a, disk_b = self._make_two_disks()
        settings = Settings(reserve_min_bytes=1024, exec_margin_bytes=1024)
        plan = Planner(settings).plan([disk_a, disk_b], refresh_usage=False)

        real_remove = Executor._remove

        def failing_remove(path: Path) -> None:
            if path == src:
                raise PermissionError("simulated source delete failure")
            real_remove(path)

        with mock.patch.object(Executor, "_remove", side_effect=failing_remove):
            res = Executor(settings).execute(plan)

        self.assertEqual(res.done, 0)
        self.assertEqual(len(res.reconciliation_needed), 1)
        self.assertEqual(len(res.failed), 1)
        # Critical invariant: verified destination copy MUST NOT be destroyed!
        moved = list((self.disk_b_dir / "SmartSorted").rglob("master_video.mp4"))
        self.assertEqual(len(moved), 1, "Verified destination must be retained when source deletion fails")
        self.assertEqual(moved[0].read_bytes(), payload)
        self.assertTrue(src.exists())

        with MetadataStore(self.disk_a_dir, create=False) as store:
            open_txs = store.list_open_transactions()
            self.assertEqual(len(open_txs), 1)
            self.assertEqual(open_txs[0].state, TxState.NEEDS_RECONCILIATION.value)
            self.assertIn("BOTH_COPIES_RETAINED", open_txs[0].detail)

        # Next dry run warns user about unresolved transaction
        plan2 = Planner(settings).plan([disk_a, disk_b], refresh_usage=False)
        self.assertTrue(any("reconciliation-pending" in w for w in plan2.warnings))

    def test_executor_refuses_action_without_approved_sha256_reference(self) -> None:
        src = self.disk_a_dir / "doc.pdf"
        src.write_bytes(b"%PDF-1.4\nhello")
        disk_a, disk_b = self._make_two_disks()
        MetadataStore(self.disk_a_dir).close()
        MetadataStore(self.disk_b_dir).close()

        item = ScannedItem(
            disk=self.disk_a_dir,
            rel_path="doc.pdf",
            kind=ItemKind.FILE,
            size=src.stat().st_size,
            mtime_ns=src.stat().st_mtime_ns,
            hash="xxh3_64:deadbeef",
            ref_sha256=None,
        )
        from smartdisksorter.models import Plan
        plan = Plan(
            disks=[disk_a, disk_b],
            staging=None,
            actions=[PlannedAction(ActionType.MOVE_CROSS_DISK, item, self.disk_b_dir, "SmartSorted/Documents/doc.pdf", "Documents", "test")],
        )
        res = Executor(Settings()).execute(plan)
        self.assertEqual(res.done, 0)
        self.assertEqual(len(res.failed), 1)
        self.assertIn("SHA-256", res.failed[0][1])
        self.assertTrue(src.exists())

    def test_staging_deadlock_break_and_low_space_abort_keeps_source(self) -> None:
        f = self.disk_a_dir / "huge.mp4"
        f.write_bytes(b"\x00\x00\x00\x18ftypmp42" + b"X" * 100_000)

        disk_a, disk_b = self._make_two_disks()
        staging = self._make_disk(self.staging_dir, "Staging", total=20 * 1024**3, free=10_000_000)

        settings = Settings(reserve_min_bytes=1024, exec_margin_bytes=1024, backup_to_staging=True)
        plan = Planner(settings).plan([disk_a, disk_b], staging=staging, refresh_usage=False)
        self.assertEqual(len(plan.actions_of(ActionType.MOVE_CROSS_DISK)), 1)

        with mock.patch.object(Executor, "_has_space", return_value=False):
            res = Executor(settings).execute(plan)

        self.assertEqual(res.done, 0)
        self.assertGreaterEqual(len(res.failed), 1)
        self.assertTrue(f.exists())


if __name__ == "__main__":
    unittest.main()
