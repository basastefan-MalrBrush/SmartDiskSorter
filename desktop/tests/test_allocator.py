"""Tests for the proportional size-band allocator and hysteresis rules."""

from __future__ import annotations

import unittest

from smartdisksorter.core.allocator import AllocUnit, DiskCapacity, allocate


class AllocatorTests(unittest.TestCase):
    def test_large_files_on_large_disk_small_on_small(self) -> None:
        disks = [
            DiskCapacity("small", total=100, free=95, reserve=5),
            DiskCapacity("large", total=1000, free=950, reserve=50),
        ]
        units = [
            AllocUnit("small_1", size=10, current_disk="large"),
            AllocUnit("small_2", size=20, current_disk="large"),
            AllocUnit("big_1", size=300, current_disk="small"),
            AllocUnit("big_2", size=400, current_disk="small"),
        ]
        res = allocate(units, disks, [u.size for u in units], hysteresis=0.25)
        self.assertEqual(res.assignment["big_1"], "large")
        self.assertEqual(res.assignment["big_2"], "large")
        self.assertEqual(res.assignment["small_1"], "small")
        self.assertEqual(res.assignment["small_2"], "small")
        self.assertEqual(res.unplaceable, [])

    def test_hysteresis_keeps_borderline_file_in_place(self) -> None:
        disks = [
            DiskCapacity("small", total=1000, free=950, reserve=50),
            DiskCapacity("large", total=2000, free=1900, reserve=100),
        ]
        # Sizes sum to 570; large takes 2/3 (~380) -> picks 300+100 (bound ~95), or check [300, 100, 90, 80]:
        # cumulative 300 < 380, cumulative 400 >= 380 -> bound = int(sqrt(100*90)) = 94 -> large=[94, INF), small=[0, 94).
        # A 110-byte file on 'small' is within 25% of 94 (94 * 1.25 = 117.5), so hysteresis keeps it on 'small'.
        sizes = [300, 110, 90, 80]
        units = [
            AllocUnit("big", size=300, current_disk="large"),
            AllocUnit("border", size=110, current_disk="small"),
            AllocUnit("s1", size=90, current_disk="small"),
            AllocUnit("s2", size=80, current_disk="small"),
        ]
        res = allocate(units, disks, sizes, hysteresis=0.25)
        self.assertEqual(res.assignment["border"], "small")

    def test_overflow_reports_unplaceable_when_nowhere_fits(self) -> None:
        disks = [DiskCapacity("tiny", total=100, free=20, reserve=10)]
        units = [AllocUnit("huge", size=50, current_disk="other")]
        res = allocate(units, disks, [50], hysteresis=0.25)
        self.assertIn("huge", res.unplaceable)


if __name__ == "__main__":
    unittest.main()
