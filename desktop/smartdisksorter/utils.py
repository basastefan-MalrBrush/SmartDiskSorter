"""Cross-platform helpers (macOS, Windows, Linux)."""

from __future__ import annotations

import os
import re
import subprocess
import sys
import threading
from collections.abc import Callable
from pathlib import Path

ProgressCallback = Callable[[float | None, str], None]

_INVALID_CHARS = re.compile(r'[/:\\\x00-\x1f<>"|?*]')
_WS = re.compile(r"\s+")
_WINDOWS_RESERVED = {
    "CON", "PRN", "AUX", "NUL",
    *(f"COM{i}" for i in range(1, 10)),
    *(f"LPT{i}" for i in range(1, 10)),
}


def human_size(num: float) -> str:
    sign = "-" if num < 0 else ""
    num = abs(float(num))
    for unit in ("B", "KB", "MB", "GB", "TB"):
        if num < 1024 or unit == "TB":
            return f"{sign}{num:.0f} {unit}" if unit == "B" else f"{sign}{num:.1f} {unit}"
        num /= 1024
    return f"{sign}{num:.1f} PB"


def sanitize_component(name: str, max_len: int = 80) -> str:
    """Make ``name`` safe as a single path component on APFS/HFS+/exFAT/NTFS."""
    cleaned = _INVALID_CHARS.sub("_", name)
    cleaned = _WS.sub(" ", cleaned).strip(" .")
    if not cleaned:
        cleaned = "Unnamed"
    cleaned = cleaned[:max_len].rstrip(" .") or "Unnamed"
    if cleaned.upper() in _WINDOWS_RESERVED:
        cleaned = f"_{cleaned}"
    return cleaned


def split_name(name: str) -> tuple[str, str]:
    lower = name.lower()
    for compound in (".tar.gz", ".tar.bz2", ".tar.xz", ".tar.zst"):
        if lower.endswith(compound) and len(name) > len(compound):
            return name[: -len(compound)], name[-len(compound):]
    stem, ext = os.path.splitext(name)
    return stem, ext


def numbered_name(name: str, n: int) -> str:
    stem, ext = split_name(name)
    return f"{stem} ({n}){ext}"


def open_in_file_manager(path: Path) -> None:
    """Reveal a path in Finder (macOS), Explorer (Windows), or default file manager."""
    if sys.platform == "darwin":
        subprocess.run(["open", str(path)], check=False)
    elif sys.platform == "win32":
        os.startfile(str(path))  # type: ignore[attr-defined]
    elif sys.platform.startswith("linux"):
        subprocess.run(["xdg-open", str(path)], check=False)


# Backwards-compatible alias
open_in_finder = open_in_file_manager


class CancelToken:
    def __init__(self) -> None:
        self._event = threading.Event()

    def cancel(self) -> None:
        self._event.set()

    def reset(self) -> None:
        self._event.clear()

    @property
    def cancelled(self) -> bool:
        return self._event.is_set()


class OperationCancelled(Exception):
    """Raised when the user cancels a long-running operation."""


def safe_filename(name: str, max_len: int = 200) -> str:
    stem, ext = split_name(name)
    ext = _INVALID_CHARS.sub("_", ext)[:20]
    stem = sanitize_component(stem, max(1, max_len - len(ext))) if stem.strip(" .") else "Unnamed"
    return f"{stem}{ext}"


def casefold_path(path: str) -> str:
    """Case-insensitive path key (APFS, HFS+, exFAT, NTFS)."""
    return path.casefold()
