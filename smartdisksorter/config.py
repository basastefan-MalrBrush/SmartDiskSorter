"""Application-wide constants and user-tunable settings.

Everything that influences *where* files end up lives here, so behaviour can
be audited and changed in one place. Bump ``POLICY_VERSION`` whenever the
classification / folder rules change in a way that should cause already
placed files to be re-evaluated on the next run.
"""

from __future__ import annotations

import sys
from dataclasses import asdict, dataclass
from pathlib import Path

APP_NAME = "SmartDiskSorter"
APP_VERSION = "1.0.0"

#: Version of the sorting *policy* (classification + folder rules).
POLICY_VERSION = "2026.1"
#: Version of the analysis pipeline. Cached analyses with another version
#: are recomputed (the file hash is still reused if size/mtime match).
ANALYZER_VERSION = 1

META_DIR_NAME = ".disk-sort-meta"
DB_FILE_NAME = "inventory.db"
POLICY_FILE_NAME = "policy_version.txt"
DISK_ID_FILE_NAME = "disk_id.txt"

KiB = 1024
MiB = 1024 * KiB
GiB = 1024 * MiB
TiB = 1024 * GiB


def default_log_dir() -> Path:
    """Platform-appropriate log directory."""
    if sys.platform == "darwin":
        return Path.home() / "Library" / "Logs" / APP_NAME
    return Path.home() / ".local" / "state" / APP_NAME.lower()


@dataclass
class Settings:
    """User-tunable behaviour. All values have safe defaults."""

    #: Folder (relative to each disk root) that receives sorted files.
    library_root: str = "SmartSorted"
    #: Folder (relative to each disk root) that receives duplicates.
    todelete_root: str = "_ToDelete"

    #: Free space that must remain on each target disk after the plan.
    reserve_fraction: float = 0.05
    reserve_min_bytes: int = 1 * GiB
    #: Safety margin used by the executor for each individual copy.
    exec_margin_bytes: int = 256 * MiB

    #: Tolerance (+/- fraction) that lets a file stay on its current disk
    #: although it lies slightly outside that disk's size band. Reduces churn.
    hysteresis: float = 0.25

    #: A specific sub folder (e.g. a project folder) is only created when at
    #: least this many items would go into it - otherwise the more general
    #: parent folder is used. Existing folders are always reused.
    min_folder_items: int = 3
    #: Folders that would exceed this many items are split (e.g. by month).
    max_folder_items: int = 400

    #: Keep files that share a detected project on the same disk.
    keep_projects_together: bool = True
    #: Re-hash files even if size + mtime are unchanged (slow, paranoid).
    verify_hashes: bool = False
    #: Copy every file to the staging disk before a cross-disk move deletes
    #: the source (requires a staging disk).
    backup_to_staging: bool = False
    #: Remove folders that became empty because their files were moved.
    cleanup_empty_dirs: bool = True
    #: Ignore hidden files and folders (names starting with ".").
    skip_hidden: bool = True

    #: How many bytes of a document are inspected for content heuristics.
    content_sniff_bytes: int = 96 * KiB
    #: Use macOS Spotlight (``mdls``) as a metadata fallback.
    use_spotlight: bool = True

    def reserve_for(self, total_bytes: int) -> int:
        """Bytes that must stay free on a disk of ``total_bytes``."""
        return max(int(total_bytes * self.reserve_fraction), self.reserve_min_bytes)

    def to_dict(self) -> dict:
        return asdict(self)
