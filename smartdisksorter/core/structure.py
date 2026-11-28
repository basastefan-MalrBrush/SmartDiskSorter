"""Adaptive folder structure.

Given the folder candidates of every item (most specific first) and the disk
each item will live on, choose one folder per item so that

* a specific folder (project, artist/album, ...) is only created when it
  would hold at least ``min_items`` items - otherwise the next more general
  candidate is used (no forest of one-file folders);
* folders that already exist on the target disk are always reused (stable
  across incremental runs);
* folders that would grow beyond ``max_items`` are split by the item's
  ``split_key`` (typically the month, e.g. ``Photo/2024/2024-05``).
"""

from __future__ import annotations

from collections import Counter
from collections.abc import Callable
from dataclasses import dataclass


@dataclass
class FolderRequest:
    uid: str
    disk: str
    candidates: list[str]
    split_key: str | None = None
    #: Number of items represented (sidecars travel with their primary).
    weight: int = 1


def choose_folders(
    requests: list[FolderRequest],
    folder_exists: Callable[[str, str], bool],
    min_items: int = 3,
    max_items: int = 400,
    existing_counts: Callable[[str, str], int] | None = None,
) -> dict[str, str]:
    """Return ``{uid: folder}`` (folder relative to the library root)."""
    support: Counter[tuple[str, str]] = Counter()
    for req in requests:
        for cand in req.candidates:
            support[(req.disk, cand)] += req.weight

    exists_cache: dict[tuple[str, str], bool] = {}

    def exists(disk: str, folder: str) -> bool:
        key = (disk, folder)
        if key not in exists_cache:
            exists_cache[key] = folder_exists(disk, folder)
        return exists_cache[key]

    chosen: dict[str, str] = {}
    for req in requests:
        if not req.candidates:
            chosen[req.uid] = "Other"
            continue
        pick = req.candidates[-1]
        for cand in req.candidates[:-1]:
            if support[(req.disk, cand)] >= min_items or exists(req.disk, cand):
                pick = cand
                break
        chosen[req.uid] = pick

    # Split oversized folders by split key.
    totals: Counter[tuple[str, str]] = Counter()
    for req in requests:
        totals[(req.disk, chosen[req.uid])] += req.weight
    if existing_counts is not None:
        for key in list(totals):
            totals[key] += existing_counts(*key)
    for req in requests:
        folder = chosen[req.uid]
        if req.split_key and totals[(req.disk, folder)] > max_items:
            chosen[req.uid] = f"{folder}/{req.split_key}"
        elif req.split_key and exists(req.disk, f"{folder}/{req.split_key}"):
            # The folder was split in an earlier run - keep doing so.
            chosen[req.uid] = f"{folder}/{req.split_key}"
    return chosen
