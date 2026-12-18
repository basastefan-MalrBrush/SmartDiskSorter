"""Detection of mounted volumes on macOS (Apple Silicon), Windows, and Linux.

* **macOS**: lists ``/Volumes`` and enriches each mount with ``diskutil info -plist``.
* **Windows**: enumerates logical drives via Win32 ``kernel32`` (``GetLogicalDriveStringsW``,
  ``GetDriveTypeW``, ``GetVolumeInformationW``) without flashing console windows, and enriches
  physical bus type (USB/NVMe/SATA/Thunderbolt) via PowerShell/CIM when available.
* **Linux**: parses ``/proc/self/mounts`` (fallback ``/proc/mounts``) with octal unescaping,
  virtual filesystem filtering, read-only option handling, and ``/sys/block/*/removable`` checks.
"""

from __future__ import annotations

import ctypes
import json
import logging
import os
import plistlib
import re
import shutil
import subprocess
import sys
from pathlib import Path, PurePosixPath

from ..models import DiskInfo

log = logging.getLogger(__name__)

_NETWORK_FS = {"smbfs", "afpfs", "nfs", "webdav", "cifs", "nfs4", "fuse.sshfs", "fuse.rclone"}
_VIRTUAL_LINUX_FS = {
    "proc", "sysfs", "devtmpfs", "devpts", "tmpfs", "cgroup", "cgroup2", "pstore",
    "bpf", "tracefs", "debugfs", "securityfs", "configfs", "fusectl", "hugetlbfs",
    "mqueue", "autofs", "squashfs", "overlay", "rpc_pipefs", "binfmt_misc",
    "efivarfs", "fuse.gvfsd-fuse", "fuse.portal", "nsfs",
}
_TM_MARKERS = (
    "Backups.backupdb",
    ".com.apple.timemachine.donotpresent",
    ".com.apple.TimeMachine.SnapshotHistory",
)

# Win32 GetDriveTypeW constants
_DRIVE_REMOVABLE = 2
_DRIVE_FIXED = 3
_DRIVE_REMOTE = 4
_DRIVE_CDROM = 5
_FILE_READ_ONLY_VOLUME = 0x00080000

_OCTAL_ESCAPE = re.compile(r"\\([0-7]{3})")


def _unescape_mount_field(raw: str) -> str:
    return _OCTAL_ESCAPE.sub(lambda m: chr(int(m.group(1), 8)), raw)


def _diskutil_info(mount: Path) -> dict:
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
    roles = info.get("APFSVolumeRoles") or info.get("VolumeRoles") or []
    return any("backup" in str(r).lower() for r in roles)


def _win32_volume_info(drive_root: str) -> dict:
    """Query Win32 volume metadata via ctypes (zero external dependencies)."""
    kernel32 = ctypes.windll.kernel32  # type: ignore[attr-defined]
    drive_type = kernel32.GetDriveTypeW(drive_root)

    vol_name_buf = ctypes.create_unicode_buffer(261)
    fs_name_buf = ctypes.create_unicode_buffer(261)
    serial = ctypes.c_uint32(0)
    max_comp = ctypes.c_uint32(0)
    flags = ctypes.c_uint32(0)

    ok = kernel32.GetVolumeInformationW(
        drive_root,
        vol_name_buf,
        len(vol_name_buf),
        ctypes.byref(serial),
        ctypes.byref(max_comp),
        ctypes.byref(flags),
        fs_name_buf,
        len(fs_name_buf),
    )

    sys_drive = os.environ.get("SystemDrive", "C:").rstrip("\\/").upper()
    letter = drive_root.rstrip("\\/").upper()
    is_system = letter == sys_drive
    is_removable = drive_type == _DRIVE_REMOVABLE
    is_network = drive_type == _DRIVE_REMOTE
    is_cdrom = drive_type == _DRIVE_CDROM
    readonly_flag = bool(flags.value & _FILE_READ_ONLY_VOLUME) if ok else False

    return {
        "VolumeName": (vol_name_buf.value if ok else "") or f"Drive ({letter})",
        "FilesystemType": fs_name_buf.value if ok else "",
        "VolumeUUID": f"{serial.value:08X}" if ok else "",
        "Internal": is_system or (drive_type == _DRIVE_FIXED and not is_removable),
        "Removable": is_removable,
        "WritableVolume": (not is_cdrom) and (not readonly_flag),
        "IsNetwork": is_network,
        "BusProtocol": "USB" if is_removable else ("Network" if is_network else "Fixed"),
    }


def _windows_bus_map() -> dict[str, tuple[str, bool]]:
    """Best-effort PowerShell CIM lookup: drive letter -> (BusType, is_external)."""
    ps = (
        "Get-Partition | Where-Object {$_.DriveLetter} | ForEach-Object { "
        "$d = Get-Disk -Number $_.DiskNumber -ErrorAction SilentlyContinue; "
        "[PSCustomObject]@{ Letter = [string]$_.DriveLetter; Bus = [string]$d.BusType } "
        "} | ConvertTo-Json -Compress"
    )
    creation_flags = getattr(subprocess, "CREATE_NO_WINDOW", 0)
    try:
        out = subprocess.run(
            ["powershell", "-NoProfile", "-NonInteractive", "-Command", ps],
            capture_output=True, text=True, timeout=5, check=False,
            creationflags=creation_flags,
        ).stdout.strip()
        if not out:
            return {}
        parsed = json.loads(out)
        items = parsed if isinstance(parsed, list) else [parsed]
        result: dict[str, tuple[str, bool]] = {}
        for entry in items:
            letter = str(entry.get("Letter", "")).strip().upper()
            bus = str(entry.get("Bus", "")).strip()
            if letter:
                is_ext = bus.upper() in {"USB", "SD", "MMC", "THUNDERBOLT", "1394"}
                result[f"{letter}:"] = (bus, is_ext)
        return result
    except Exception:
        return {}


def _windows_mounts() -> list[tuple[Path, dict]]:
    kernel32 = ctypes.windll.kernel32  # type: ignore[attr-defined]
    buf_len = kernel32.GetLogicalDriveStringsW(0, None)
    if buf_len <= 0:
        return []
    buf = ctypes.create_unicode_buffer(buf_len)
    kernel32.GetLogicalDriveStringsW(buf_len, buf)
    drives = [d for d in buf.value.split("\x00") if d]
    bus_map = _windows_bus_map()
    result: list[tuple[Path, dict]] = []
    for drv in drives:
        drive_type = kernel32.GetDriveTypeW(drv)
        if drive_type == _DRIVE_CDROM:
            continue
        info = _win32_volume_info(drv)
        letter = drv.rstrip("\\/").upper()
        if letter in bus_map:
            bus, is_ext = bus_map[letter]
            if bus:
                info["BusProtocol"] = bus
            if is_ext:
                info["Removable"] = True
                info["Internal"] = False
        result.append((Path(drv), info))
    return result


def disk_info_for_path(mount: Path, info: dict | None = None) -> DiskInfo:
    """Build a :class:`DiskInfo` for ``mount`` (any directory works)."""
    mount = Path(mount)
    usage = shutil.disk_usage(mount)
    if info is None:
        if sys.platform == "darwin":
            info = _diskutil_info(mount)
        elif sys.platform == "win32" and mount.anchor == str(mount):
            info = _win32_volume_info(str(mount))
        else:
            info = {}
    fs_type = str(info.get("FilesystemType") or info.get("FilesystemName") or "")
    bus = str(info.get("BusProtocol") or "")
    internal = bool(info.get("Internal", False))
    removable = bool(info.get("Removable") or info.get("RemovableMedia") or info.get("Ejectable"))
    writable = bool(info.get("WritableVolume", True)) and os.access(mount, os.W_OK)
    is_net = bool(info.get("IsNetwork", False)) or fs_type.lower() in _NETWORK_FS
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
        is_network=is_net,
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
            if entry.is_symlink() or os.path.realpath(entry) == "/":
                continue
            if not os.path.ismount(entry):
                continue
        except OSError:
            continue
        info = _diskutil_info(entry)
        if str(info.get("BusProtocol", "")).lower() == "disk image":
            continue
        result.append((entry, info))
    return result


def _linux_block_is_removable(device: str) -> bool:
    if not device.startswith("/dev/"):
        return False
    dev_name = Path(device).name
    # Strip trailing partition number (e.g., sdb1 -> sdb, nvme0n1p1 -> nvme0n1)
    base = re.sub(r"p?\d+$", "", dev_name)
    for cand in (dev_name, base):
        rem_file = Path("/sys/block") / cand / "removable"
        try:
            if rem_file.read_text().strip() == "1":
                return True
        except OSError:
            pass
    return False


def _linux_mounts(mounts_text: str | None = None) -> list[tuple[Path, dict]]:
    if mounts_text is None:
        for proc_path in (Path("/proc/self/mounts"), Path("/proc/mounts")):
            try:
                mounts_text = proc_path.read_text(encoding="utf-8", errors="replace")
                break
            except OSError:
                continue
        if mounts_text is None:
            return []

    result: list[tuple[Path, dict]] = []
    seen_mounts: set[str] = set()
    for line in mounts_text.splitlines():
        parts = line.split()
        if len(parts) < 4:
            continue
        device = _unescape_mount_field(parts[0])
        mount_str = _unescape_mount_field(parts[1])
        fs_type = parts[2]
        opts = set(parts[3].split(","))

        if fs_type in _VIRTUAL_LINUX_FS:
            continue
        is_user_media = mount_str.startswith(("/media/", "/mnt/", "/run/media/"))
        is_removable_blk = _linux_block_is_removable(device)
        if not is_user_media and not is_removable_blk and mount_str != "/":
            continue
        if mount_str in seen_mounts:
            continue
        seen_mounts.add(mount_str)

        is_internal = (mount_str == "/" and not is_removable_blk)
        is_net = fs_type.lower() in _NETWORK_FS
        is_rw = "ro" not in opts
        result.append((
            # Linux mount paths use POSIX separators even when this parser is
            # exercised under Windows by the cross-platform test suite. A
            # PurePosixPath is required there because PosixPath cannot be
            # instantiated on Windows.
            (PurePosixPath(mount_str) if os.name == "nt" else Path(mount_str)),
            {
                "FilesystemType": fs_type,
                "Removable": is_user_media or is_removable_blk,
                "Internal": is_internal,
                "WritableVolume": is_rw,
                "IsNetwork": is_net,
                "BusProtocol": "USB" if (is_removable_blk or is_user_media) else "Block",
            },
        ))
    return result


def list_volumes(include_internal: bool = True) -> list[DiskInfo]:
    """Detect mounted volumes, external disks first."""
    if sys.platform == "darwin":
        mounts = _macos_mounts()
    elif sys.platform == "win32":
        mounts = _windows_mounts()
    else:
        mounts = _linux_mounts()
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
    usage = shutil.disk_usage(disk.mount)
    disk.total, disk.used, disk.free = usage.total, usage.used, usage.free
    return disk
