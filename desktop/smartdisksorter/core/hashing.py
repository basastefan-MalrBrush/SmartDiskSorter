"""Content hashing (XXH3-64 for fast inventory caching + canonical SHA-256 for transfer verification)."""

from __future__ import annotations

import hashlib
import os
import stat
from pathlib import Path
from typing import Protocol

from ..models import ItemKind
from ..utils import CancelToken, OperationCancelled

try:
    import xxhash  # type: ignore[import-not-found]
except ImportError:
    xxhash = None

CHUNK = 4 * 1024 * 1024


class _Hasher(Protocol):
    def update(self, data: bytes, /) -> None: ...
    def hexdigest(self) -> str: ...


def default_algo() -> str:
    return "xxh3_64" if xxhash is not None else "sha256"


def is_sha256_digest(digest: str | None) -> bool:
    if not digest:
        return False
    return digest.startswith("sha256:") or digest.startswith("bundle-sha256:")


def new_hasher(algo: str | None = None) -> tuple[str, _Hasher]:
    algo = algo or default_algo()
    if algo == "xxh3_64":
        if xxhash is None:
            raise RuntimeError("xxhash is not installed")
        return algo, xxhash.xxh3_64()
    return "sha256", hashlib.sha256()


def hash_file(path: Path, algo: str | None = None, cancel: CancelToken | None = None) -> str:
    name, hasher = new_hasher(algo)
    with open(path, "rb") as fh:
        while True:
            if cancel is not None and cancel.cancelled:
                raise OperationCancelled()
            chunk = fh.read(CHUNK)
            if not chunk:
                break
            hasher.update(chunk)
    return f"{name}:{hasher.hexdigest()}"


def hash_bundle(root: Path, algo: str | None = None, cancel: CancelToken | None = None) -> str:
    """Deterministically hash a bundle directory including subdirs, files, and symlinks."""
    name, hasher = new_hasher(algo)
    entries: list[tuple[str, str, Path]] = []
    for dirpath, dirnames, filenames in os.walk(root, followlinks=False):
        if cancel is not None and cancel.cancelled:
            raise OperationCancelled()
        dp = Path(dirpath)
        kept_dirs: list[str] = []
        for dname in dirnames:
            child = dp / dname
            rel = child.relative_to(root).as_posix()
            try:
                st = child.lstat()
            except OSError:
                continue
            if stat.S_ISLNK(st.st_mode):
                entries.append((rel, "L", child))
            elif stat.S_ISDIR(st.st_mode):
                entries.append((rel, "D", child))
                kept_dirs.append(dname)
        dirnames[:] = kept_dirs
        for fname in filenames:
            child = dp / fname
            rel = child.relative_to(root).as_posix()
            try:
                st = child.lstat()
            except OSError:
                continue
            if stat.S_ISLNK(st.st_mode):
                entries.append((rel, "L", child))
            elif stat.S_ISREG(st.st_mode):
                entries.append((rel, "F", child))

    for rel, kind_code, path in sorted(entries, key=lambda item: (item[0], item[1])):
        rel_bytes = rel.encode("utf-8", "surrogateescape")
        if kind_code == "D":
            hasher.update(b"D\0" + rel_bytes + b"\n")
        elif kind_code == "L":
            target = os.readlink(path).encode("utf-8", "surrogateescape")
            hasher.update(b"L\0" + rel_bytes + b"\0" + target + b"\n")
        else:
            file_digest = hash_file(path, name, cancel).encode("ascii")
            hasher.update(b"F\0" + rel_bytes + b"\0" + file_digest + b"\n")
    return f"bundle-{name}:{hasher.hexdigest()}"


def compute_sha256(path: Path, kind: ItemKind, cancel: CancelToken | None = None) -> str:
    """Compute the canonical SHA-256 digest for a file or bundle."""
    if kind is ItemKind.BUNDLE:
        return hash_bundle(path, "sha256", cancel)
    return hash_file(path, "sha256", cancel)
