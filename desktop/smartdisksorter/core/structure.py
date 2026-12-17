"""Adaptive folder structure."""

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
    weight: int = 1


def choose_folders(
    requests: list[FolderRequest],
    folder_exists: Callable[[str, str], bool],
    min_items: int = 3,
    max_items: int = 400,
    existing_counts: Callable[[str, str], int] | None = None,
) -> dict[str, str]:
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
            chosen[req.uid] = f"{folder}/{req.split_key}"
    return chosen
