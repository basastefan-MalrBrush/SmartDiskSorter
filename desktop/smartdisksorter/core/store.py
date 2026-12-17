"""Per-disk SQLite inventory & durable transaction journal in ``<disk>/.disk-sort-meta/inventory.db``."""

from __future__ import annotations

import ctypes
import json
import logging
import sqlite3
import sys
import time
import uuid
from collections.abc import Iterator
from dataclasses import dataclass
from pathlib import Path
from typing import Any

from ..config import DB_FILE_NAME, DISK_ID_FILE_NAME, META_DIR_NAME, POLICY_FILE_NAME
from ..models import RecordStatus, TxState

log = logging.getLogger(__name__)

SCHEMA_VERSION = 2

_SCHEMA = """
CREATE TABLE IF NOT EXISTS files (
    rel_path        TEXT PRIMARY KEY,
    kind            TEXT NOT NULL,
    size            INTEGER NOT NULL,
    mtime_ns        INTEGER NOT NULL,
    hash            TEXT,
    ref_sha256      TEXT,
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
CREATE TABLE IF NOT EXISTS transactions (
    tx_id        TEXT PRIMARY KEY,
    run_id       TEXT NOT NULL,
    action       TEXT NOT NULL,
    src_disk     TEXT NOT NULL,
    src_rel      TEXT NOT NULL,
    dst_disk     TEXT NOT NULL,
    dst_rel      TEXT NOT NULL,
    item_kind    TEXT NOT NULL,
    ref_sha256   TEXT,
    state        TEXT NOT NULL,
    detail       TEXT,
    updated_at   REAL NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_tx_state ON transactions(state);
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
    ref_sha256: str | None = None

    @property
    def analysis(self) -> dict[str, Any] | None:
        if not self.analysis_json:
            return None
        try:
            return json.loads(self.analysis_json)
        except json.JSONDecodeError:
            return None


@dataclass
class TransactionRecord:
    tx_id: str
    run_id: str
    action: str
    src_disk: str
    src_rel: str
    dst_disk: str
    dst_rel: str
    item_kind: str
    ref_sha256: str | None
    state: str
    detail: str
    updated_at: float


def meta_dir(mount: Path) -> Path:
    return Path(mount) / META_DIR_NAME


def _hide_folder(path: Path) -> None:
    """Hide metadata directory from macOS Spotlight and Windows Explorer."""
    marker = path / ".metadata_never_index"
    if not marker.exists():
        try:
            marker.touch()
        except OSError:
            pass
    if sys.platform == "win32":
        try:
            file_attribute_hidden = 0x02
            ctypes.windll.kernel32.SetFileAttributesW(str(path), file_attribute_hidden)  # type: ignore[attr-defined]
        except Exception:
            pass


class MetadataStore:
    """SQLite-backed inventory and crash-recovery transaction journal for one disk."""

    def __init__(self, mount: Path, create: bool = True) -> None:
        self.mount = Path(mount)
        self.dir = meta_dir(self.mount)
        self.db_path = self.dir / DB_FILE_NAME
        if create:
            self.dir.mkdir(exist_ok=True)
            _hide_folder(self.dir)
        elif not self.db_path.exists():
            raise FileNotFoundError(self.db_path)
        self._conn = sqlite3.connect(self.db_path, timeout=30)
        self._conn.row_factory = sqlite3.Row
        self._conn.execute("PRAGMA journal_mode=DELETE")
        self._conn.execute("PRAGMA synchronous=NORMAL")
        self._migrate()
        self._pending = 0

    def _migrate(self) -> None:
        version = self._conn.execute("PRAGMA user_version").fetchone()[0]
        if version > SCHEMA_VERSION:
            raise RuntimeError(
                f"{self.db_path} was created by a newer SmartDiskSorter (schema {version})."
            )
        self._conn.executescript(_SCHEMA)
        cols = {
            row["name"] for row in self._conn.execute("PRAGMA table_info(files)").fetchall()
        }
        if "ref_sha256" not in cols:
            self._conn.execute("ALTER TABLE files ADD COLUMN ref_sha256 TEXT")
        self._conn.execute(f"PRAGMA user_version={SCHEMA_VERSION}")
        self._conn.commit()

    def disk_id(self) -> str:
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

    def upsert(
        self,
        rel_path: str,
        *,
        kind: str,
        size: int,
        mtime_ns: int,
        hash: str | None,
        ref_sha256: str | None = None,
        mime: str | None,
        category: str | None,
        target_rel: str | None,
        status: RecordStatus,
        policy_version: str | None,
        analysis: dict[str, Any] | None,
    ) -> None:
        self._conn.execute(
            """INSERT INTO files (rel_path, kind, size, mtime_ns, hash, ref_sha256, mime, category,
                                  target_rel, status, policy_version, analysis_json, last_processed)
               VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)
               ON CONFLICT(rel_path) DO UPDATE SET
                   kind=excluded.kind, size=excluded.size, mtime_ns=excluded.mtime_ns,
                   hash=excluded.hash, ref_sha256=COALESCE(excluded.ref_sha256, files.ref_sha256),
                   mime=excluded.mime, category=excluded.category,
                   target_rel=excluded.target_rel, status=excluded.status,
                   policy_version=excluded.policy_version,
                   analysis_json=excluded.analysis_json,
                   last_processed=excluded.last_processed""",
            (
                rel_path, kind, size, mtime_ns, hash, ref_sha256, mime, category, target_rel,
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

    def record_tx(
        self,
        tx_id: str,
        run_id: str,
        action: str,
        src_disk: str,
        src_rel: str,
        dst_disk: str,
        dst_rel: str,
        item_kind: str,
        ref_sha256: str | None,
        state: TxState,
        detail: str = "",
    ) -> None:
        """Persist and immediately commit a transaction recovery checkpoint."""
        self._conn.execute(
            """INSERT INTO transactions
               (tx_id, run_id, action, src_disk, src_rel, dst_disk, dst_rel,
                item_kind, ref_sha256, state, detail, updated_at)
               VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
               ON CONFLICT(tx_id) DO UPDATE SET
                   dst_rel=excluded.dst_rel,
                   state=excluded.state,
                   detail=excluded.detail,
                   updated_at=excluded.updated_at""",
            (
                tx_id, run_id, action, src_disk, src_rel, dst_disk, dst_rel,
                item_kind, ref_sha256, state.value, detail, time.time(),
            ),
        )
        self.commit()

    def list_open_transactions(self) -> list[TransactionRecord]:
        rows = self._conn.execute(
            "SELECT * FROM transactions WHERE state != ? ORDER BY updated_at DESC",
            (TxState.INVENTORY_COMMITTED.value,),
        )
        return [
            TransactionRecord(
                tx_id=r["tx_id"],
                run_id=r["run_id"],
                action=r["action"],
                src_disk=r["src_disk"],
                src_rel=r["src_rel"],
                dst_disk=r["dst_disk"],
                dst_rel=r["dst_rel"],
                item_kind=r["item_kind"],
                ref_sha256=r["ref_sha256"],
                state=r["state"],
                detail=r["detail"] or "",
                updated_at=r["updated_at"],
            )
            for r in rows
        ]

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
