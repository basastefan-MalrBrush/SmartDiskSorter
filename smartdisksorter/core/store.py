"""Per-disk inventory stored in ``<disk>/.disk-sort-meta/inventory.db``.

Keeping the inventory *on the disk itself* means it travels with the disk:
plug it into another Mac and the incremental state is still there.

Schema (``PRAGMA user_version`` = 1)::

    files    - one row per known file / bundle (path is relative to the disk)
    history  - append-only journal of every action performed (enables audits
               and a future "undo")
"""

from __future__ import annotations

import json
import logging
import sqlite3
import time
import uuid
from collections.abc import Iterator
from dataclasses import dataclass
from pathlib import Path
from typing import Any

from ..config import DB_FILE_NAME, DISK_ID_FILE_NAME, META_DIR_NAME, POLICY_FILE_NAME
from ..models import RecordStatus

log = logging.getLogger(__name__)

SCHEMA_VERSION = 1

_SCHEMA = """
CREATE TABLE IF NOT EXISTS files (
    rel_path        TEXT PRIMARY KEY,
    kind            TEXT NOT NULL,
    size            INTEGER NOT NULL,
    mtime_ns        INTEGER NOT NULL,
    hash            TEXT,
    mime            TEXT,
    category        TEXT,
    target_rel      TEXT,
    status          TEXT NOT NULL,
    policy_version  TEXT,
    analysis_json   TEXT,
    last_processed  REAL NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_files_hash ON files(hash);
CREATE INDEX IF NOT EXISTS idx_files_status ON files(status);
CREATE TABLE IF NOT EXISTS history (
    id        INTEGER PRIMARY KEY AUTOINCREMENT,
    ts        REAL NOT NULL,
    action    TEXT NOT NULL,
    src       TEXT,
    dst       TEXT,
    hash      TEXT,
    size      INTEGER,
    result    TEXT NOT NULL,
    detail    TEXT
);
"""


@dataclass
class FileRecord:
    rel_path: str
    kind: str
    size: int
    mtime_ns: int
    hash: str | None
    mime: str | None
    category: str | None
    target_rel: str | None
    status: str
    policy_version: str | None
    analysis_json: str | None
    last_processed: float

    @property
    def analysis(self) -> dict[str, Any] | None:
        if not self.analysis_json:
            return None
        try:
            return json.loads(self.analysis_json)
        except json.JSONDecodeError:
            return None


def meta_dir(mount: Path) -> Path:
    return Path(mount) / META_DIR_NAME


class MetadataStore:
    """SQLite-backed inventory for one disk.

    Create one instance per thread (SQLite connections are not shared).
    Writes are batched; call :meth:`commit` or use the store as a context
    manager.
    """

    def __init__(self, mount: Path, create: bool = True) -> None:
        self.mount = Path(mount)
        self.dir = meta_dir(self.mount)
        self.db_path = self.dir / DB_FILE_NAME
        if create:
            self.dir.mkdir(exist_ok=True)
            self._hide_from_spotlight()
        elif not self.db_path.exists():
            raise FileNotFoundError(self.db_path)
        self._conn = sqlite3.connect(self.db_path, timeout=30)
        self._conn.row_factory = sqlite3.Row
        # DELETE journal mode is the most robust choice on removable media
        # that may be unplugged; NORMAL sync is a good speed/safety trade-off.
        self._conn.execute("PRAGMA journal_mode=DELETE")
        self._conn.execute("PRAGMA synchronous=NORMAL")
        self._migrate()
        self._pending = 0

    # ------------------------------------------------------------------ setup
    def _hide_from_spotlight(self) -> None:
        marker = self.dir / ".metadata_never_index"
        if not marker.exists():
            try:
                marker.touch()
            except OSError:
                pass

    def _migrate(self) -> None:
        version = self._conn.execute("PRAGMA user_version").fetchone()[0]
        if version > SCHEMA_VERSION:
            raise RuntimeError(
                f"{self.db_path} was created by a newer SmartDiskSorter (schema {version})."
            )
        self._conn.executescript(_SCHEMA)
        self._conn.execute(f"PRAGMA user_version={SCHEMA_VERSION}")
        self._conn.commit()

    # --------------------------------------------------------------- identity
    def disk_id(self) -> str:
        """Random, persistent identifier of this disk (survives renames)."""
        path = self.dir / DISK_ID_FILE_NAME
        try:
            value = path.read_text().strip()
            if value:
                return value
        except OSError:
            pass
        value = str(uuid.uuid4())
        path.write_text(value + "\n")
        return value

    def read_policy_version(self) -> str | None:
        try:
            return (self.dir / POLICY_FILE_NAME).read_text().strip() or None
        except OSError:
            return None

    def write_policy_version(self, version: str) -> None:
        (self.dir / POLICY_FILE_NAME).write_text(version + "\n")

    # ---------------------------------------------------------------- queries
    def get(self, rel_path: str) -> FileRecord | None:
        row = self._conn.execute("SELECT * FROM files WHERE rel_path=?", (rel_path,)).fetchone()
        return FileRecord(**dict(row)) if row else None

    def all_records(self) -> dict[str, FileRecord]:
        rows = self._conn.execute("SELECT * FROM files")
        return {row["rel_path"]: FileRecord(**dict(row)) for row in rows}

    def iter_records(self, search: str = "", limit: int = 10_000) -> Iterator[FileRecord]:
        sql = "SELECT * FROM files"
        params: tuple[Any, ...] = ()
        if search:
            sql += " WHERE rel_path LIKE ? OR category LIKE ? OR status LIKE ?"
            like = f"%{search}%"
            params = (like, like, like)
        sql += " ORDER BY rel_path LIMIT ?"
        for row in self._conn.execute(sql, (*params, limit)):
            yield FileRecord(**dict(row))

    def count(self) -> int:
        return int(self._conn.execute("SELECT COUNT(*) FROM files").fetchone()[0])

    # ----------------------------------------------------------------- writes
    def upsert(
        self,
        rel_path: str,
        *,
        kind: str,
        size: int,
        mtime_ns: int,
        hash: str | None,
        mime: str | None,
        category: str | None,
        target_rel: str | None,
        status: RecordStatus,
        policy_version: str | None,
        analysis: dict[str, Any] | None,
    ) -> None:
        self._conn.execute(
            """INSERT INTO files (rel_path, kind, size, mtime_ns, hash, mime, category,
                                  target_rel, status, policy_version, analysis_json, last_processed)
               VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
               ON CONFLICT(rel_path) DO UPDATE SET
                   kind=excluded.kind, size=excluded.size, mtime_ns=excluded.mtime_ns,
                   hash=excluded.hash, mime=excluded.mime, category=excluded.category,
                   target_rel=excluded.target_rel, status=excluded.status,
                   policy_version=excluded.policy_version,
                   analysis_json=excluded.analysis_json,
                   last_processed=excluded.last_processed""",
            (
                rel_path, kind, size, mtime_ns, hash, mime, category, target_rel,
                status.value, policy_version,
                json.dumps(analysis, default=str) if analysis is not None else None,
                time.time(),
            ),
        )
        self._tick()

    def delete(self, rel_path: str) -> None:
        self._conn.execute("DELETE FROM files WHERE rel_path=?", (rel_path,))
        self._tick()

    def delete_prefix(self, rel_dir: str) -> None:
        """Delete all records inside a directory (used for moved bundles)."""
        self._conn.execute(
            "DELETE FROM files WHERE rel_path=? OR rel_path LIKE ?",
            (rel_dir, rel_dir.rstrip("/") + "/%"),
        )
        self._tick()

    def journal(
        self, action: str, src: str | None, dst: str | None, hash: str | None,
        size: int | None, result: str, detail: str = "",
    ) -> None:
        self._conn.execute(
            "INSERT INTO history (ts, action, src, dst, hash, size, result, detail) VALUES (?,?,?,?,?,?,?,?)",
            (time.time(), action, src, dst, hash, size, result, detail),
        )
        self._tick()

    def _tick(self) -> None:
        self._pending += 1
        if self._pending >= 500:
            self.commit()

    def commit(self) -> None:
        self._conn.commit()
        self._pending = 0

    def close(self) -> None:
        try:
            self.commit()
        finally:
            self._conn.close()

    def __enter__(self) -> MetadataStore:
        return self

    def __exit__(self, *exc: object) -> None:
        self.close()
