"""Cross-platform file system walker (macOS, Windows, Linux)."""

from __future__ import annotations

import logging
import os
import stat
import sys
from collections.abc import Iterator
from pathlib import Path

from ..analysis.filetypes import BUNDLE_SUFFIXES, CODE_MARKERS, PROJECT_FILE_MARKERS
from ..config import META_DIR_NAME, Settings
from ..models import ItemKind, ScannedItem, SkippedEntry
from ..utils import CancelToken, OperationCancelled, ProgressCallback

log = logging.getLogger(__name__)

SYSTEM_NAMES = {
    META_DIR_NAME, ".Spotlight-V100", ".fseventsd", ".Trashes", ".TemporaryItems",
    ".DocumentRevisions-V100", ".PKInstallSandboxManager", ".PKInstallSandboxManager-SystemSoftware",
    "$RECYCLE.BIN", "$Recycle.Bin", "System Volume Information", "Recovery", "$WinREAgent",
    "Config.Msi", "pagefile.sys", "hiberfil.sys", "swapfile.sys", "DumpStack.log.tmp",
    ".DS_Store", ".localized", ".VolumeIcon.icns",
    ".apdisk", "Backups.backupdb", ".MobileBackups", ".HFS+ Private Directory Data\r",
    "Icon\r", ".com.apple.timemachine.donotpresent", "lost+found", ".Trash", ".sds-staging",
}
PROJECT_SUBDIR_HINTS = {
    "premiere", "premiere pro", "resolve", "davinci", "davinci resolve", "final cut",
    "after effects", "ae", "pr", "project", "project files", "projects", "edit", "edits",
    "ableton", "lightroom", "catalog", "session", "sessions",
}
_LOCK_FLAGS = getattr(stat, "UF_IMMUTABLE", 0) | getattr(stat, "SF_IMMUTABLE", 0)
_WIN_HIDDEN_SYS = getattr(stat, "FILE_ATTRIBUTE_SYSTEM", 0)
_PARTIAL_PREFIX = ".sds-partial-"


def _project_marker_in(names: list[str]) -> str | None:
    for name in names:
        if name in CODE_MARKERS or name.endswith(".xcodeproj"):
            return "code-project"
        ext = name.rsplit(".", 1)[-1].lower() if "." in name else ""
        if ext in PROJECT_FILE_MARKERS and not name.startswith("._"):
            return PROJECT_FILE_MARKERS[ext]
    return None


class Scanner:
    def __init__(
        self,
        settings: Settings,
        progress: ProgressCallback | None = None,
        cancel: CancelToken | None = None,
    ) -> None:
        self.settings = settings
        self.progress = progress
        self.cancel = cancel or CancelToken()
        self._count = 0

    def scan(self, mount: Path) -> Iterator[ScannedItem | SkippedEntry]:
        mount = Path(mount)
        top_level_skip = {self.settings.todelete_root}
        stack: list[str] = [""]
        while stack:
            rel_dir = stack.pop()
            abs_dir = mount / rel_dir if rel_dir else mount
            try:
                with os.scandir(abs_dir) as it:
                    entries = sorted(it, key=lambda e: e.name)
            except PermissionError:
                yield SkippedEntry(mount, rel_dir or ".", "permission denied")
                continue
            except OSError as exc:
                yield SkippedEntry(mount, rel_dir or ".", f"cannot read folder: {exc.strerror or exc}")
                continue

            for entry in entries:
                if self.cancel.cancelled:
                    raise OperationCancelled()
                name = entry.name
                rel = f"{rel_dir}/{name}" if rel_dir else name
                if name in SYSTEM_NAMES or name.startswith(("._", _PARTIAL_PREFIX)):
                    continue
                if not rel_dir and name in top_level_skip:
                    continue
                if self.settings.skip_hidden and name.startswith("."):
                    continue
                self._tick(mount, rel)
                try:
                    st = entry.stat(follow_symlinks=False)
                except OSError as exc:
                    yield SkippedEntry(mount, rel, f"cannot stat: {exc.strerror or exc}")
                    continue

                if stat.S_ISLNK(st.st_mode):
                    yield SkippedEntry(mount, rel, "symbolic link (never moved)")
                    continue
                if sys.platform == "win32" and _WIN_HIDDEN_SYS:
                    attrs = getattr(st, "st_file_attributes", 0)
                    if attrs & _WIN_HIDDEN_SYS:
                        continue
                if stat.S_ISDIR(st.st_mode):
                    bundle_type = self._bundle_type(abs_dir / name, name, is_root_child=not rel_dir)
                    if bundle_type:
                        yield self._make_bundle(mount, rel, bundle_type)
                    else:
                        stack.append(rel)
                    continue
                if not stat.S_ISREG(st.st_mode):
                    continue
                if _LOCK_FLAGS and getattr(st, "st_flags", 0) & _LOCK_FLAGS:
                    yield SkippedEntry(mount, rel, "locked file (chflags uchg)", st.st_size)
                    continue
                yield ScannedItem(
                    disk=mount,
                    rel_path=rel,
                    kind=ItemKind.FILE,
                    size=st.st_size,
                    mtime_ns=st.st_mtime_ns,
                    birthtime=getattr(st, "st_birthtime", None),
                )

    def _tick(self, mount: Path, rel: str) -> None:
        self._count += 1
        if self.progress and self._count % 250 == 0:
            self.progress(None, f"Scanning {mount.name or mount}: {self._count:,} entries... {rel[-60:]}")

    def _bundle_type(self, path: Path, name: str, is_root_child: bool) -> str | None:
        lower = name.lower()
        for suffix, btype in BUNDLE_SUFFIXES.items():
            if lower.endswith(suffix) and len(lower) > len(suffix):
                return btype
        if is_root_child and name == self.settings.library_root:
            return None
        try:
            names = os.listdir(path)
        except OSError:
            return None
        marker = _project_marker_in(names)
        if marker:
            return marker
        for child in names:
            if child.lower() in PROJECT_SUBDIR_HINTS:
                try:
                    child_path = path / child
                    if child_path.is_dir() and not child_path.is_symlink():
                        sub_marker = _project_marker_in(os.listdir(child_path))
                        if sub_marker and sub_marker != "code-project":
                            return sub_marker
                except OSError:
                    continue
        return None

    def _make_bundle(self, mount: Path, rel: str, bundle_type: str) -> ScannedItem:
        size, files, newest = bundle_stats(mount / rel, self.cancel)
        return ScannedItem(
            disk=mount, rel_path=rel, kind=ItemKind.BUNDLE, size=size, mtime_ns=newest,
            file_count=files, bundle_type=bundle_type,
        )


def bundle_stats(root: Path, cancel: CancelToken | None = None) -> tuple[int, int, int]:
    total = files = 0
    try:
        newest = root.lstat().st_mtime_ns
    except OSError:
        newest = 0
    for dirpath, dirnames, filenames in os.walk(root, followlinks=False):
        if cancel is not None and cancel.cancelled:
            raise OperationCancelled()
        for fname in filenames + dirnames:
            try:
                st = os.lstat(os.path.join(dirpath, fname))
            except OSError:
                continue
            newest = max(newest, st.st_mtime_ns)
            if stat.S_ISREG(st.st_mode):
                total += st.st_size
                files += 1
    return total, files, newest
