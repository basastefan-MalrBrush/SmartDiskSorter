"""Plain data structures shared between the core, the analysis layer and the GUI.

They intentionally contain no I/O so they are easy to test and to pass between
threads.
"""

from __future__ import annotations

import time
from dataclasses import dataclass, field
from datetime import datetime
from enum import Enum
from pathlib import Path
from typing import Any


class ItemKind(str, Enum):
    """What a sortable unit is."""

    FILE = "file"
    #: A directory that must be moved as one unit (app bundle, git repo,
    #: video-editing project with linked media, Lightroom catalog, ...).
    BUNDLE = "bundle"


class RecordStatus(str, Enum):
    """Lifecycle of an inventory record."""

    ANALYZED = "analyzed"    # hash + analysis cached, not yet sorted
    PLACED = "placed"        # sorted; skipped on future runs while unchanged
    DUPLICATE = "duplicate"  # parked in the ToDelete/Duplicates folder


class ActionType(str, Enum):
    MOVE_CROSS_DISK = "move_cross_disk"
    MOVE_SAME_DISK = "move_same_disk"
    IN_PLACE = "in_place"
    DUPLICATE = "duplicate"

    @property
    def label(self) -> str:
        return {
            ActionType.MOVE_CROSS_DISK: "Move to other disk",
            ActionType.MOVE_SAME_DISK: "Reorganize on disk",
            ActionType.IN_PLACE: "Already in place",
            ActionType.DUPLICATE: "Duplicate -> ToDelete",
        }[self]


@dataclass
class DiskInfo:
    """A mounted volume."""

    mount: Path
    name: str
    total: int
    used: int
    free: int
    fs_type: str = ""
    is_internal: bool = False
    is_removable: bool = False
    is_writable: bool = True
    is_network: bool = False
    is_time_machine: bool = False
    bus: str = ""
    uuid: str = ""

    @property
    def key(self) -> str:
        """Stable key used in dictionaries (the mount path as string)."""
        return str(self.mount)

    @property
    def used_fraction(self) -> float:
        return self.used / self.total if self.total else 0.0

    @property
    def selectable(self) -> bool:
        """Whether the disk can safely take part in sorting."""
        return self.is_writable and not self.is_time_machine and not self.is_network

    @property
    def unselectable_reason(self) -> str:
        if not self.is_writable:
            return "read-only"
        if self.is_time_machine:
            return "Time Machine backup"
        if self.is_network:
            return "network volume"
        return ""


@dataclass
class FileAnalysis:
    """Result of the deep analysis of one item."""

    extension: str
    mime: str
    detected_type: str
    type_mismatch: bool = False
    best_date: datetime | None = None
    date_source: str = "mtime"
    project: str | None = None
    doc_topic: str | None = None
    bundle_type: str | None = None
    metadata: dict[str, Any] = field(default_factory=dict)

    def to_json_dict(self) -> dict[str, Any]:
        return {
            "extension": self.extension,
            "mime": self.mime,
            "detected_type": self.detected_type,
            "type_mismatch": self.type_mismatch,
            "best_date": self.best_date.isoformat() if self.best_date else None,
            "date_source": self.date_source,
            "project": self.project,
            "doc_topic": self.doc_topic,
            "bundle_type": self.bundle_type,
            "metadata": self.metadata,
        }

    @classmethod
    def from_json_dict(cls, data: dict[str, Any]) -> FileAnalysis:
        date = data.get("best_date")
        return cls(
            extension=data.get("extension", ""),
            mime=data.get("mime", "application/octet-stream"),
            detected_type=data.get("detected_type", "unknown"),
            type_mismatch=bool(data.get("type_mismatch", False)),
            best_date=datetime.fromisoformat(date) if date else None,
            date_source=data.get("date_source", "mtime"),
            project=data.get("project"),
            doc_topic=data.get("doc_topic"),
            bundle_type=data.get("bundle_type"),
            metadata=dict(data.get("metadata") or {}),
        )


@dataclass
class Classification:
    """Where an item logically belongs, independent of the disk."""

    category: str
    #: Folder candidates relative to the library root, most specific first.
    #: The structure optimizer picks one of them.
    candidates: list[str]
    #: Optional finer key (e.g. ``"2024-05"``) used to split huge folders.
    split_key: str | None = None
    reason: str = ""


@dataclass
class ScannedItem:
    """A file or bundle found on a disk."""

    disk: Path
    rel_path: str  # POSIX style, relative to the disk mount
    kind: ItemKind
    size: int
    mtime_ns: int
    birthtime: float | None = None
    file_count: int = 1
    #: For bundles: why the directory is atomic (e.g. "code-project").
    bundle_type: str | None = None

    hash: str | None = None
    analysis: FileAnalysis | None = None
    classification: Classification | None = None
    from_cache: bool = False
    #: The primary item if this is a sidecar (e.g. ``IMG_1.xmp``).
    sidecar_of: ScannedItem | None = field(default=None, repr=False)
    #: Previous status in the inventory (if any).
    previous_status: str | None = None

    @property
    def abs_path(self) -> Path:
        return self.disk / self.rel_path

    @property
    def name(self) -> str:
        return self.rel_path.rsplit("/", 1)[-1]

    @property
    def uid(self) -> str:
        return f"{self.disk}::{self.rel_path}"


@dataclass
class SkippedEntry:
    disk: Path
    rel_path: str
    reason: str
    size: int = 0


@dataclass
class PlannedAction:
    action: ActionType
    item: ScannedItem
    dst_disk: Path
    dst_rel: str
    category: str
    reason: str
    renamed_due_to_conflict: bool = False
    duplicate_of: str | None = None

    @property
    def src_disk(self) -> Path:
        return self.item.disk

    @property
    def src_rel(self) -> str:
        return self.item.rel_path

    @property
    def size(self) -> int:
        return self.item.size

    @property
    def dst_abs(self) -> Path:
        return self.dst_disk / self.dst_rel


@dataclass
class DiskProjection:
    disk: DiskInfo
    bytes_in: int = 0
    bytes_out: int = 0

    @property
    def free_after(self) -> int:
        return self.disk.free - self.bytes_in + self.bytes_out

    @property
    def used_after(self) -> int:
        return self.disk.used + self.bytes_in - self.bytes_out


@dataclass
class Plan:
    """Complete, reviewable result of a dry run."""

    disks: list[DiskInfo]
    staging: DiskInfo | None
    actions: list[PlannedAction] = field(default_factory=list)
    skipped: list[SkippedEntry] = field(default_factory=list)
    warnings: list[str] = field(default_factory=list)
    conflicts: list[str] = field(default_factory=list)
    projections: dict[str, DiskProjection] = field(default_factory=dict)
    #: Size band per disk key: (lower inclusive, upper exclusive) in bytes.
    bands: dict[str, tuple[int, int]] = field(default_factory=dict)
    policy_changed: list[str] = field(default_factory=list)
    created_at: float = field(default_factory=time.time)
    duration_s: float = 0.0
    cancelled: bool = False

    def actions_of(self, *types: ActionType) -> list[PlannedAction]:
        return [a for a in self.actions if a.action in types]

    @property
    def has_work(self) -> bool:
        """True if executing the plan would change anything (moves or
        inventory updates for files that are already in place)."""
        return bool(self.actions)


@dataclass
class ExecutionResult:
    done: int = 0
    failed: list[tuple[str, str]] = field(default_factory=list)
    skipped_changed: list[str] = field(default_factory=list)
    bytes_moved: int = 0
    left_on_staging: list[str] = field(default_factory=list)
    marked_in_place: int = 0
    cancelled: bool = False
    duration_s: float = 0.0
