"""Tests for cross-platform disk detection helpers (macOS, Windows, Linux)."""

from __future__ import annotations

import shutil
import tempfile
import unittest
from pathlib import Path
from unittest import mock

from smartdisksorter.core import disks


class DiskDetectionTests(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = Path(tempfile.mkdtemp(prefix="sds_disk_"))

    def tearDown(self) -> None:
        shutil.rmtree(self.tmp, ignore_errors=True)

    def test_disk_info_for_path_with_macos_metadata(self) -> None:
        fake_info = {
            "VolumeName": "T7_Shield",
            "FilesystemType": "apfs",
            "BusProtocol": "USB",
            "Internal": False,
            "RemovableMedia": True,
            "WritableVolume": True,
            "VolumeUUID": "1111-2222",
        }
        info = disks.disk_info_for_path(self.tmp, info=fake_info)
        self.assertEqual(info.name, "T7_Shield")
        self.assertEqual(info.fs_type, "apfs")
        self.assertEqual(info.bus, "USB")
        self.assertTrue(info.is_removable)
        self.assertFalse(info.is_internal)
        self.assertTrue(info.selectable)

    def test_time_machine_volume_is_unselectable(self) -> None:
        (self.tmp / "Backups.backupdb").mkdir()
        info = disks.disk_info_for_path(self.tmp, info={"VolumeName": "TMBackup", "WritableVolume": True})
        self.assertTrue(info.is_time_machine)
        self.assertFalse(info.selectable)
        self.assertEqual(info.unselectable_reason, "Time Machine backup")

    def test_list_volumes_windows_branch_mocked(self) -> None:
        fake_mounts = [
            (
                self.tmp,
                {
                    "VolumeName": "WIN_USB",
                    "FilesystemType": "exFAT",
                    "BusProtocol": "USB",
                    "Internal": False,
                    "Removable": True,
                    "WritableVolume": True,
                    "IsNetwork": False,
                    "VolumeUUID": "ABCD1234",
                },
            )
        ]
        with mock.patch.object(disks.sys, "platform", "win32"), mock.patch.object(
            disks, "_windows_mounts", return_value=fake_mounts
        ):
            vols = disks.list_volumes(include_internal=False)
        self.assertEqual(len(vols), 1)
        self.assertEqual(vols[0].name, "WIN_USB")
        self.assertEqual(vols[0].fs_type, "exFAT")
        self.assertTrue(vols[0].selectable)

    def test_linux_mounts_handles_spaces_readonly_and_filters_virtual_fs(self) -> None:
        ro_mount = "/mnt/My ReadOnly USB"
        ro_escaped = ro_mount.replace(" ", "\\040")
        rw_escaped = "/media/user/My Backup Drive".replace(" ", "\\040")
        sample = "\n".join([
            "proc /proc proc rw,nosuid 0 0",
            "tmpfs /run tmpfs rw,nosuid 0 0",
            "gvfsd-fuse /run/user/1000/gvfs fuse.gvfsd-fuse rw 0 0",
            f"/dev/sdb1 {ro_escaped} ext4 ro,relatime 0 0",
            f"/dev/sdc1 {rw_escaped} exfat rw,nosuid,nodev 0 0",
        ])
        with mock.patch.object(disks, "_linux_block_is_removable", return_value=False):
            parsed = disks._linux_mounts(mounts_text=sample)
        mounts_by_path = {str(p): info for p, info in parsed}
        self.assertEqual(len(mounts_by_path), 2)
        self.assertFalse(mounts_by_path[ro_mount]["WritableVolume"])
        self.assertTrue(mounts_by_path["/media/user/My Backup Drive"]["WritableVolume"])
        self.assertEqual(mounts_by_path["/media/user/My Backup Drive"]["FilesystemType"], "exfat")


if __name__ == "__main__":
    unittest.main()
