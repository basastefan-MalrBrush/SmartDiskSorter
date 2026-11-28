"""Disk allocation: "largest files on the largest disks".

Algorithm
---------
1. **Size bands.** All known sizes (new items *and* files already placed in
   earlier runs, so bands are stable between incremental runs) are sorted
   from large to small. Every disk receives a share of the total bytes that
   is proportional to its usable capacity. Walking down the sorted list and
   cutting whenever a disk's share is full yields size thresholds: the
   largest disk gets the band of the largest files, the smallest disk the
   band of the smallest files.

2. **Hysteresis.** An item that is already on a disk whose band almost fits
   (+/- ``hysteresis``) stays there. This avoids shuffling files around
   because of tiny band shifts.

3. **Capacity.** Units are placed largest first. Capacity is tracked as if
   all movable units were removed and re-added, so the *final* state always
   fits (respecting the per-disk reserve). If the preferred disk is full the
   nearest band is tried; if nothing fits the item stays where it is.

Units may be single files, bundles, or whole projects (several files that
must stay together).
"""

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
    #: Optional per-disk byte breakdown of where the unit's members live.
    bytes_by_disk: dict[str, int] = field(default_factory=dict)


@dataclass
class AllocationResult:
    assignment: dict[str, str]
    bands: dict[str, tuple[int, int]]
    warnings: list[str] = field(default_factory=list)
    unplaceable: list[str] = field(default_factory=list)


INFINITY = 1 << 62


def compute_bands(sizes: list[int], disks: list[DiskCapacity]) -> dict[str, tuple[int, int]]:
    """Return ``{disk_key: (lower_inclusive, upper_exclusive)}``.

    ``disks`` must be ordered largest first. The largest disk's upper bound
    is infinite, the smallest disk's lower bound is 0.
    """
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
        # Put the threshold *between* the last file of this disk and the first
        # file of the next one (geometric mean), so that hysteresis only
        # affects files that are genuinely close to the boundary.
        if index == 0:
            lower = upper
        elif index >= len(ordered):
            lower = max(1, ordered[-1] // 2)
        elif ordered[index - 1] == ordered[index]:
            lower = ordered[index] + 1  # identical sizes must not straddle a boundary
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
    """Assign every unit to a disk key."""
    disks = sorted(disks, key=lambda d: d.total, reverse=True)
    bands = compute_bands(band_sizes, disks)
    rank = {d.key: i for i, d in enumerate(disks)}
    by_key = {d.key: d for d in disks}

    # Capacity if every movable unit were lifted off its disk.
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
            # Nothing has room in the final state - leave it where it is.
            chosen = unit.current_disk if unit.current_disk in by_key else preferred
            result.unplaceable.append(unit.key)
        elif chosen != preferred:
            result.warnings.append(
                f"{unit.key}: preferred disk full, using {chosen} instead"
            )
        result.assignment[unit.key] = chosen
        capacity[chosen] -= unit.size
    return result
