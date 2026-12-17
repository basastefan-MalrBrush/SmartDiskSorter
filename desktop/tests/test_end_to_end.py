"""End-to-end integration tests: dry run, execution, dedup, sidecars, staging, and incremental skips."""

from __future__ import annotations

import shutil
import tempfile
import unittest
from pathlib import Path

from smartdisksorter.cli import main as cli_main
from smartdisksorter.config import META_DIR_NAME, Settings
from smartdisksorter.core.disks import disk_info_for_path
from smartdisksorter.core.executor import Executor
from smartdisksorter.core.planner import Planner
from smartdisksorter.models import ActionType


class EndToEndTests(unittest.TestCase):
    def setUp(self) -> None:
        self.root = Path(tempfile.mkdtemp(prefix="sds_e2e_"))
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

    def test_dry_run_execute_duplicates_sidecars_and_incremental_skip(self) -> None:
        # Files on Disk A (small) & Disk B (large)
        photo = self.disk_a_dir / "vacation" / "2024-07-01_beach.jpg"
        photo.parent.mkdir(parents=True)
        photo_bytes = b"\xff\xd8\xff\xe0" + b"J" * 200
        photo.write_bytes(photo_bytes)

        sidecar = self.disk_a_dir / "vacation" / "2024-07-01_beach.xmp"
        sidecar.write_text("<x:xmpmeta/>", encoding="utf-8")

        # Exact duplicate of photo on Disk B
        dup = self.disk_b_dir / "copy_beach.jpg"
        dup.write_bytes(photo_bytes)

        # Large video file on Disk A that should move to large Disk B
        video = self.disk_a_dir / "raw_clip.mp4"
        video.write_bytes(b"\x00\x00\x00\x18ftypmp42" + b"\x01" * 100_000)

        disk_a = self._make_disk(self.disk_a_dir, "DiskA", total=10 * 1024**3, free=5 * 1024**3)
        disk_b = self._make_disk(self.disk_b_dir, "DiskB", total=100 * 1024**3, free=80 * 1024**3)
        staging = self._make_disk(self.staging_dir, "Staging", total=50 * 1024**3, free=45 * 1024**3)

        settings = Settings(reserve_min_bytes=1024, exec_margin_bytes=1024, backup_to_staging=True)
        plan = Planner(settings).plan([disk_a, disk_b], staging=staging, refresh_usage=False)

        self.assertFalse(plan.cancelled)
        self.assertTrue(plan.has_work)
        dup_actions = plan.actions_of(ActionType.DUPLICATE)
        self.assertEqual(len(dup_actions), 1)
        self.assertTrue(dup_actions[0].dst_rel.startswith("_ToDelete/Duplicates/"))

        res = Executor(settings).execute(plan)
        self.assertEqual(res.failed, [])
        self.assertGreaterEqual(res.done, 3)

        # Metadata folder & policy version created
        self.assertTrue((self.disk_a_dir / META_DIR_NAME / "inventory.db").is_file())
        self.assertTrue((self.disk_b_dir / META_DIR_NAME / "policy_version.txt").is_file())

        # Large video moved to large disk B inside SmartSorted/
        moved_videos = list((self.disk_b_dir / "SmartSorted").rglob("raw_clip.mp4"))
        self.assertEqual(len(moved_videos), 1)
        self.assertFalse(video.exists())

        # Sidecar stayed next to moved photo
        moved_photos = list((self.disk_a_dir / "SmartSorted").rglob("2024-07-01_beach.jpg"))
        moved_xmps = list((self.disk_a_dir / "SmartSorted").rglob("2024-07-01_beach.xmp"))
        self.assertEqual(len(moved_photos), 1)
        self.assertEqual(len(moved_xmps), 1)

        # Backup copy saved to staging
        self.assertTrue(any((self.staging_dir / "SmartSorted-Backup").rglob("raw_clip.mp4")))

        # Second dry run should skip unchanged placed files
        plan2 = Planner(settings).plan([disk_a, disk_b], staging=staging, refresh_usage=False)
        skipped_reasons = [s.reason for s in plan2.skipped]
        self.assertTrue(any("already processed (unchanged)" in r for r in skipped_reasons))

    def test_cli_analyze_and_execute_on_folders(self) -> None:
        (self.disk_a_dir / "notes.txt").write_text("Meeting agenda: review roadmap and quarterly goals.", encoding="utf-8")
        export_path = self.root / "report.json"
        rc = cli_main(["analyze", str(self.disk_a_dir), str(self.disk_b_dir), "--export", str(export_path)])
        self.assertEqual(rc, 0)
        self.assertTrue(export_path.is_file())


if __name__ == "__main__":
    unittest.main()
