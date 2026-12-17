package com.example.smartdisksorter

import com.example.smartdisksorter.core.AllocUnit
import com.example.smartdisksorter.core.Allocator
import com.example.smartdisksorter.core.DiskCapacity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AllocatorTest {

    @Test
    fun largestFilesGoToLargestDisk() {
        val big = DiskCapacity("big", total = 1000L, free = 1000L, reserve = 50L)
        val small = DiskCapacity("small", total = 200L, free = 200L, reserve = 10L)

        val units = listOf(
            AllocUnit("huge.mov", size = 500L, currentDisk = "small"),
            AllocUnit("tiny1.txt", size = 20L, currentDisk = "big"),
            AllocUnit("tiny2.txt", size = 20L, currentDisk = "big"),
            AllocUnit("tiny3.txt", size = 20L, currentDisk = "big")
        )

        val result = Allocator.allocate(
            units = units,
            inputDisks = listOf(small, big),
            bandSizes = units.map { it.size },
            hysteresis = 0.25
        )

        assertEquals("big", result.assignment["huge.mov"])
        assertEquals("small", result.assignment["tiny1.txt"])
        assertTrue(result.unplaceable.isEmpty())
    }

    @Test
    fun hysteresisKeepsFileNearThresholdOnCurrentDisk() {
        val big = DiskCapacity("big", total = 1000L, free = 500L, reserve = 50L)
        val small = DiskCapacity("small", total = 500L, free = 250L, reserve = 25L)

        val sizes = listOf(300L, 100L, 95L, 40L)
        val units = listOf(
            AllocUnit("a", 300L, "big"),
            AllocUnit("b", 100L, "small"),
            AllocUnit("c", 95L, "small"),
            AllocUnit("d", 40L, "small")
        )
        val result = Allocator.allocate(units, listOf(big, small), sizes, hysteresis = 0.25)
        assertEquals("big", result.assignment["a"])
        assertEquals("small", result.assignment["c"])
    }
}
