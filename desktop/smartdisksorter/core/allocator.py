"""Disk allocation: "largest files on the largest disks"."""

from __future__ import annotations

import math
from dataclasses import dataclass, field


@dataclass
class DiskCapacity:
    key: str
    total: int
    free: int
    reserve: int

    @property
    def usable(self) -> int:
        return max(0, self.total - self.reserve)


@dataclass
class AllocUnit:
    key: str
    size: int
    current_disk: str
    bytes_by_disk: dict[str, int] = field(default_factory=dict)


@dataclass
class AllocationResult:
    assignment: dict[str, str]
    bands: dict[str, tuple[int, int]]
    warnings: list[str] = field(default_factory=list)
    unplaceable: list[str] = field(default_factory=list)


INFINITY = 1 << 62


def compute_bands(sizes: list[int], disks: list[DiskCapacity]) -> dict[str, tuple[int, int]]:
    if not disks:
        return {}
    if len(disks) == 1:
        return {disks[0].key: (0, INFINITY)}
    ordered = sorted((s for s in sizes if s > 0), reverse=True)
    total_bytes = sum(ordered)
    total_cap = sum(d.usable for d in disks) or 1
    bands: dict[str, tuple[int, int]] = {}
    upper = INFINITY
    cumulative = 0
    index = 0
    target = 0.0
    for d_index, disk in enumerate(disks):
        if d_index == len(disks) - 1:
            bands[disk.key] = (0, upper)
            break
        target += total_bytes * disk.usable / total_cap
        while index < len(ordered) and cumulative < target:
            cumulative += ordered[index]
            index += 1
        if index == 0:
            lower = upper
        elif index >= len(ordered):
            lower = max(1, ordered[-1] // 2)
        elif ordered[index - 1] == ordered[index]:
            lower = ordered[index] + 1
        else:
            lower = max(ordered[index] + 1, int(math.sqrt(ordered[index - 1] * ordered[index])))
        lower = min(lower, upper)
        bands[disk.key] = (lower, upper)
        upper = lower
    return bands


def _in_band(size: int, band: tuple[int, int], tolerance: float = 0.0) -> bool:
    lo, hi = band
    lo_t = lo / (1 + tolerance) if tolerance else lo
    hi_t = hi * (1 + tolerance) if tolerance and hi < INFINITY else hi
    return lo_t <= size < hi_t


def allocate(
    units: list[AllocUnit],
    disks: list[DiskCapacity],
    band_sizes: list[int],
    hysteresis: float = 0.25,
) -> AllocationResult:
    disks = sorted(disks, key=lambda d: d.total, reverse=True)
    bands = compute_bands(band_sizes, disks)
    rank = {d.key: i for i, d in enumerate(disks)}
    by_key = {d.key: d for d in disks}

    capacity: dict[str, int] = {d.key: d.free - d.reserve for d in disks}
    for unit in units:
        parts = unit.bytes_by_disk or {unit.current_disk: unit.size}
        for disk_key, nbytes in parts.items():
            if disk_key in capacity:
                capacity[disk_key] += nbytes

    result = AllocationResult(assignment={}, bands=bands)
    for unit in sorted(units, key=lambda u: u.size, reverse=True):
        preferred: str | None = None
        if unit.current_disk in bands and _in_band(unit.size, bands[unit.current_disk], hysteresis):
            preferred = unit.current_disk
        else:
            for disk in disks:
                if _in_band(unit.size, bands[disk.key]):
                    preferred = disk.key
                    break
        if preferred is None:
            preferred = disks[0].key
        candidates = sorted(by_key, key=lambda k: (abs(rank[k] - rank[preferred]), rank[k]))
        chosen = next((k for k in candidates if capacity[k] >= unit.size), None)
        if chosen is None:
            chosen = unit.current_disk if unit.current_disk in by_key else preferred
            result.unplaceable.append(unit.key)
        elif chosen != preferred:
            result.warnings.append(f"{unit.key}: preferred disk full, using {chosen} instead")
        result.assignment[unit.key] = chosen
        capacity[chosen] -= unit.size
    return result
