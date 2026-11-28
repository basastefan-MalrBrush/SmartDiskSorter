"""Shared fixtures: fake 'disks' are plain temporary directories."""

from __future__ import annotations

import os
import struct
from pathlib import Path

import pytest

from smartdisksorter.config import GiB, Settings
from smartdisksorter.models import DiskInfo


def make_disk(path: Path, total: int, free: int | None = None) -> DiskInfo:
    path.mkdir(parents=True, exist_ok=True)
    free = total // 2 if free is None else free
    return DiskInfo(mount=path, name=path.name, total=total, used=total - free, free=free)


def write_mp4(path: Path, payload: int, created_1904: int = 3786825600) -> None:
    """Minimal valid MP4: ftyp + moov/mvhd + mdat."""
    path.parent.mkdir(parents=True, exist_ok=True)
    ftyp = struct.pack(">I4s", 20, b"ftyp") + b"isom" + b"\0\0\2\0" + b"isom"
    body = b"\0\0\0\0" + struct.pack(">IIII", created_1904, created_1904, 1000, 5000) + b"\0" * 80
    mvhd = struct.pack(">I4s", 8 + len(body), b"mvhd") + body
    moov = struct.pack(">I4s", 8 + len(mvhd), b"moov") + mvhd
    mdat = struct.pack(">I4s", 8 + payload, b"mdat") + os.urandom(payload)
    path.write_bytes(ftyp + moov + mdat)


def write_bytes(path: Path, data: bytes) -> Path:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(data)
    return path


@pytest.fixture
def settings() -> Settings:
    s = Settings()
    s.reserve_min_bytes = 0
    s.reserve_fraction = 0.0
    s.exec_margin_bytes = 0
    s.use_spotlight = False
    return s


@pytest.fixture
def two_disks(tmp_path: Path) -> tuple[DiskInfo, DiskInfo]:
    big = make_disk(tmp_path / "Big", total=4 * GiB)
    small = make_disk(tmp_path / "Small", total=1 * GiB)
    return big, small
