"""Project context detection from folder structure and naming patterns.

Idea: the *nearest meaningful* parent folder of a file usually names the
project ("Dance Show 2024/Footage/A001.mov" -> "Dance Show 2024"). Generic
names ("DCIM", "Footage", "Export", years, camera folders such as
"100CANON") are skipped while walking upwards.
"""

from __future__ import annotations

import re

from ..utils import sanitize_component
from .filetypes import GENERIC_FOLDER_NAMES

_YEARISH = re.compile(r"^((19|20)\d{2})([-_. ]?(0[1-9]|1[0-2]))?([-_. ]?(0[1-9]|[12]\d|3[01]))?$")
_MONTHS = (
    "jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec",
    "januar", "februar", "marec", "april", "maj", "junij", "julij", "avgust", "september",
    "oktober", "november", "december",
)
_CAMERA_DIR = re.compile(r"^\d{3}[a-z0-9_]{5}$", re.IGNORECASE)  # 100CANON, 101MSDCF
_CAMERA_CARD = re.compile(r"^(card|cam|camera|a|b|c)[ _-]?\d{0,3}$", re.IGNORECASE)
_ROLL = re.compile(r"^[a-z]?\d{3,4}([_-]?[a-z0-9]{1,6})?$", re.IGNORECASE)  # A001, A001_C002
_VERSION = re.compile(r"^(v|ver|version)[ _-]?\d+$", re.IGNORECASE)


def is_generic_folder(name: str, extra_generic: set[str] | None = None) -> bool:
    """True if a folder name does not describe a project."""
    lower = name.strip().lower()
    if not lower or lower.startswith((".", "_")):
        return True
    if lower in GENERIC_FOLDER_NAMES or (extra_generic and lower in extra_generic):
        return True
    if _YEARISH.match(lower) or lower in _MONTHS:
        return True
    words = re.split(r"[\s_-]+", lower)
    if len(words) == 2 and words[0] in _MONTHS and _YEARISH.match(words[1]):
        return True  # "May 2024"
    if _CAMERA_DIR.match(lower) or _CAMERA_CARD.match(lower) or _ROLL.match(lower) or _VERSION.match(lower):
        return True
    return len(lower) < 2


def detect_project(rel_path: str, extra_generic: set[str] | None = None, max_depth: int = 4) -> str | None:
    """Return a project name for a file path relative to the disk root."""
    parts = rel_path.split("/")[:-1]  # parent folders only
    if not parts:
        return None
    checked = 0
    for index in range(len(parts) - 1, -1, -1):
        name = parts[index]
        if index > 0 and parts[index - 1].lower() in ("users", "home"):
            continue  # a user's home folder name is not a project
        if not is_generic_folder(name, extra_generic):
            return sanitize_component(name)
        checked += 1
        if checked >= max_depth:
            break
    return None
