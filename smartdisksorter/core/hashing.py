"""Content hashing.

xxHash (XXH3-64) is used when the ``xxhash`` package is installed - it is
roughly 10-20x faster than SHA-256 and the disk becomes the bottleneck. The
algorithm name is stored as a prefix (``"xxh3_64:..."``) so hashes produced by
different algorithms are never compared with each other.
"""

from __future__ import annotations

import hashlib
from pathlib import Path
from typing import Protocol

from ..utils import CancelToken, OperationCancelled

try:  # optional fast hash
    import xxhash  # type: ignore[import-not-found]
except ImportError:  # pragma: no cover - depends on environment
    xxhash = None

CHUNK = 4 * 1024 * 1024


class _Hasher(Protocol):
    def update(self, data: bytes, /) -> None: ...
    def hexdigest(self) -> str: ...


def default_algo() -> str:
    return "xxh3_64" if xxhash is not None else "sha256"


def new_hasher(algo: str | None = None) -> tuple[str, _Hasher]:
    algo = algo or default_algo()
    if algo == "xxh3_64":
        if xxhash is None:
            raise RuntimeError("xxhash is not installed")
        return algo, xxhash.xxh3_64()
    return "sha256", hashlib.sha256()


def hash_file(path: Path, algo: str | None = None, cancel: CancelToken | None = None) -> str:
    """Hash a file's content. Returns ``"<algo>:<hex>"``."""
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
    """Content hash of a directory tree (relative paths + file contents).

    Symlinks are hashed by their target string, never followed.
    """
    name, hasher = new_hasher(algo)
    entries: list[tuple[str, Path, bool]] = []
    for path in root.rglob("*"):
        rel = path.relative_to(root).as_posix()
        if path.is_symlink():
            entries.append((rel, path, True))
        elif path.is_file():
            entries.append((rel, path, False))
    for rel, path, is_link in sorted(entries):
        hasher.update(rel.encode("utf-8", "surrogateescape") + b"\0")
        if is_link:
            hasher.update(b"L" + str(path.readlink()).encode("utf-8", "surrogateescape"))
            continue
        hasher.update(hash_file(path, name, cancel).encode())
    return f"bundle-{name}:{hasher.hexdigest()}"
