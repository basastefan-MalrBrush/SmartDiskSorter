"""Application-wide constants and user-tunable settings."""

from __future__ import annotations

import os
import sys
from dataclasses import asdict, dataclass
from pathlib import Path

APP_NAME = "SmartDiskSorter"
APP_VERSION = "1.0.0"

#: Version of the sorting *policy* (classification + folder rules).
POLICY_VERSION = "2026.1"
#: Version of the analysis pipeline.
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
    """Platform-appropriate log directory for macOS, Windows, and Linux."""
    if sys.platform == "darwin":
        return Path.home() / "Library" / "Logs" / APP_NAME
    if sys.platform == "win32":
        local_app_data = os.environ.get("LOCALAPPDATA")
        base = Path(local_app_data) if local_app_data else Path.home() / "AppData" / "Local"
        return base / APP_NAME / "Logs"
    return Path.home() / ".local" / "state" / APP_NAME.lower()


@dataclass
class Settings:
    """User-tunable behaviour. All values have safe defaults."""

    library_root: str = "SmartSorted"
    todelete_root: str = "_ToDelete"

    reserve_fraction: float = 0.05
    reserve_min_bytes: int = 1 * GiB
    exec_margin_bytes: int = 256 * MiB

    hysteresis: float = 0.25

    min_folder_items: int = 3
    max_folder_items: int = 400

    keep_projects_together: bool = True
    verify_hashes: bool = False
    backup_to_staging: bool = False
    cleanup_empty_dirs: bool = True
    skip_hidden: bool = True

    content_sniff_bytes: int = 96 * KiB
    use_spotlight: bool = True

    def reserve_for(self, total_bytes: int) -> int:
        """Bytes that must stay free on a disk of ``total_bytes``."""
        return max(int(total_bytes * self.reserve_fraction), self.reserve_min_bytes)

    def to_dict(self) -> dict:
        return asdict(self)
