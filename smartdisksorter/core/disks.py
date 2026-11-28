"""Detection of mounted volumes.

On macOS every external volume is mounted below ``/Volumes``. We enrich each
mount with ``diskutil info -plist`` (bus protocol, internal/removable flags,
UUID, file system) - no third party dependency needed. On other platforms a
best-effort fallback based on ``/proc/mounts`` is used so the core can be
developed and tested anywhere.
"""

from __future__ import annotations

import logging
import os
import plistlib
import shutil
import subprocess
import sys
from pathlib import Path

from ..models import DiskInfo

log = logging.getLogger(__name__)

_NETWORK_FS = {"smbfs", "afpfs", "nfs", "webdav", "cifs", "nfs4", "fuse.sshfs"}
_TM_MARKERS = ("Backups.backupdb", ".com.apple.timemachine.donotpresent", ".com.apple.TimeMachine.SnapshotHistory")


def _diskutil_info(mount: Path) -> dict:
    """Return the ``diskutil info`` plist for a mount point (macOS only)."""
    try:
        out = subprocess.run(
            ["diskutil", "info", "-plist", str(mount)],
            capture_output=True, timeout=10, check=True,
        ).stdout
        return plistlib.loads(out)
    except (OSError, subprocess.SubprocessError, plistlib.InvalidFileException, ValueError) as exc:
        log.debug("diskutil info failed for %s: %s", mount, exc)
        return {}


def _is_time_machine(mount: Path, info: dict) -> bool:
    if any((mount / marker).exists() for marker in _TM_MARKERS):
        return True
    # APFS Time Machine volumes carry the "Backup" role.
    roles = info.get("APFSVolumeRoles") or info.get("VolumeRoles") or []
    return any("backup" in str(r).lower() for r in roles)


def disk_info_for_path(mount: Path, info: dict | None = None) -> DiskInfo:
    """Build a :class:`DiskInfo` for ``mount`` (any directory works)."""
    mount = Path(mount)
    usage = shutil.disk_usage(mount)
    info = info if info is not None else (_diskutil_info(mount) if sys.platform == "darwin" else {})
    fs_type = str(info.get("FilesystemType") or info.get("FilesystemName") or "")
    bus = str(info.get("BusProtocol") or "")
    internal = bool(info.get("Internal", False))
    removable = bool(info.get("Removable") or info.get("RemovableMedia") or info.get("Ejectable"))
    writable = bool(info.get("WritableVolume", True)) and os.access(mount, os.W_OK)
    return DiskInfo(
        mount=mount,
        name=str(info.get("VolumeName") or mount.name or str(mount)),
        total=usage.total,
        used=usage.used,
        free=usage.free,
        fs_type=fs_type,
        is_internal=internal and not removable,
        is_removable=removable,
        is_writable=writable,
        is_network=fs_type.lower() in _NETWORK_FS,
        is_time_machine=_is_time_machine(mount, info),
        bus=bus,
        uuid=str(info.get("VolumeUUID") or ""),
    )


def _macos_mounts() -> list[tuple[Path, dict]]:
    result: list[tuple[Path, dict]] = []
    volumes = Path("/Volumes")
    try:
        entries = sorted(volumes.iterdir())
    except OSError as exc:
        log.error("Cannot list /Volumes: %s", exc)
        return result
    for entry in entries:
        try:
            # "/Volumes/Macintosh HD" is a symlink to "/" - skip the boot disk.
            if entry.is_symlink() or os.path.realpath(entry) == "/":
                continue
            if not os.path.ismount(entry):
                continue
        except OSError:
            continue
        info = _diskutil_info(entry)
        if str(info.get("BusProtocol", "")).lower() == "disk image":
            continue  # mounted .dmg files are not disks we should sort
        result.append((entry, info))
    return result


def _linux_mounts() -> list[tuple[Path, dict]]:
    result: list[tuple[Path, dict]] = []
    try:
        lines = Path("/proc/mounts").read_text().splitlines()
    except OSError:
        return result
    for line in lines:
        parts = line.split()
        if len(parts) < 3:
            continue
        mount = parts[1].replace("\\040", " ")
        if mount.startswith(("/media/", "/mnt/", "/run/media/")):
            result.append((Path(mount), {"FilesystemType": parts[2], "Removable": True}))
    return result


def list_volumes(include_internal: bool = True) -> list[DiskInfo]:
    """Detect mounted volumes, external disks first."""
    mounts = _macos_mounts() if sys.platform == "darwin" else _linux_mounts()
    disks: list[DiskInfo] = []
    for mount, info in mounts:
        try:
            disk = disk_info_for_path(mount, info)
        except OSError as exc:
            log.warning("Skipping %s: %s", mount, exc)
            continue
        if disk.is_internal and not include_internal:
            continue
        disks.append(disk)
    disks.sort(key=lambda d: (d.is_internal, d.name.lower()))
    return disks


def refresh(disk: DiskInfo) -> DiskInfo:
    """Return a copy of ``disk`` with current usage numbers."""
    usage = shutil.disk_usage(disk.mount)
    disk.total, disk.used, disk.free = usage.total, usage.used, usage.free
    return disk
