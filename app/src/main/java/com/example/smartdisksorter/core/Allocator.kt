package com.example.smartdisksorter.core

import kotlin.math.abs
import kotlin.math.sqrt

data class DiskCapacity(
    val key: String,
    val total: Long,
    val free: Long,
    val reserve: Long
) {
    val usable: Long get() = maxOf(0L, total - reserve)
}

data class AllocUnit(
    val key: String,
    val size: Long,
    val currentDisk: String,
    val bytesByDisk: Map<String, Long> = emptyMap()
)

data class AllocationResult(
    val assignment: Map<String, String>,
    val bands: Map<String, Pair<Long, Long>>,
    val warnings: List<String>,
    val unplaceable: List<String>
)

object Allocator {
    const val INFINITY = 1L shl 62

    fun computeBands(sizes: List<Long>, disks: List<DiskCapacity>): Map<String, Pair<Long, Long>> {
        if (disks.isEmpty()) return emptyMap()
        if (disks.size == 1) return mapOf(disks[0].key to (0L to INFINITY))

        val ordered = sizes.filter { it > 0L }.sortedDescending()
        val totalBytes = ordered.sum()
        val totalCap = disks.sumOf { it.usable }.coerceAtLeast(1L)

        val bands = linkedMapOf<String, Pair<Long, Long>>()
        var upper = INFINITY
        var cumulative = 0L
        var index = 0
        var target = 0.0

        for ((dIndex, disk) in disks.withIndex()) {
            if (dIndex == disks.lastIndex) {
                bands[disk.key] = 0L to upper
                break
            }
            target += totalBytes.toDouble() * disk.usable.toDouble() / totalCap.toDouble()
            while (index < ordered.size && cumulative < target) {
                cumulative += ordered[index]
                index++
            }
            var lower = when {
                index == 0 -> upper
                index >= ordered.size -> maxOf(1L, ordered.last() / 2L)
                ordered[index - 1] == ordered[index] -> ordered[index] + 1L
                else -> {
                    val geo = sqrt(ordered[index - 1].toDouble() * ordered[index].toDouble()).toLong()
                    maxOf(ordered[index] + 1L, geo)
                }
            }
            lower = minOf(lower, upper)
            bands[disk.key] = lower to upper
            upper = lower
        }
        return bands
    }

    private fun inBand(size: Long, band: Pair<Long, Long>, tolerance: Double = 0.0): Boolean {
        val (lo, hi) = band
        val loT = if (tolerance > 0.0) lo.toDouble() / (1.0 + tolerance) else lo.toDouble()
        val hiT = if (tolerance > 0.0 && hi < INFINITY) hi.toDouble() * (1.0 + tolerance) else hi.toDouble()
        return size.toDouble() >= loT && size.toDouble() < hiT
    }

    fun allocate(
        units: List<AllocUnit>,
        inputDisks: List<DiskCapacity>,
        bandSizes: List<Long>,
        hysteresis: Double = 0.25
    ): AllocationResult {
        val disks = inputDisks.sortedByDescending { it.total }
        val bands = computeBands(bandSizes, disks)
        val rank = disks.withIndex().associate { (i, d) -> d.key to i }
        val byKey = disks.associateBy { it.key }

        val capacity = disks.associate { it.key to (it.free - it.reserve) }.toMutableMap()
        for (unit in units) {
            val parts = unit.bytesByDisk.ifEmpty { mapOf(unit.currentDisk to unit.size) }
            for ((diskKey, nbytes) in parts) {
                if (diskKey in capacity) {
                    capacity[diskKey] = capacity.getValue(diskKey) + nbytes
                }
            }
        }

        val assignment = linkedMapOf<String, String>()
        val warnings = mutableListOf<String>()
        val unplaceable = mutableListOf<String>()

        for (unit in units.sortedByDescending { it.size }) {
            var preferred: String? = null
            val currentBand = bands[unit.currentDisk]
            if (currentBand != null && inBand(unit.size, currentBand, hysteresis)) {
                preferred = unit.currentDisk
            } else {
                for (disk in disks) {
                    val b = bands[disk.key] ?: continue
                    if (inBand(unit.size, b)) {
                        preferred = disk.key
                        break
                    }
                }
            }
            if (preferred == null) preferred = disks.first().key

            val prefRank = rank.getValue(preferred)
            val candidates = byKey.keys.sortedWith(
                compareBy<String> { abs(rank.getValue(it) - prefRank) }.thenBy { rank.getValue(it) }
            )
            var chosen = candidates.firstOrNull { (capacity[it] ?: 0L) >= unit.size }
            if (chosen == null) {
                chosen = if (unit.currentDisk in byKey) unit.currentDisk else preferred
                unplaceable.add(unit.key)
            } else if (chosen != preferred) {
                warnings.add("${unit.key}: preferred disk full, using $chosen instead")
            }
            assignment[unit.key] = chosen
            capacity[chosen] = (capacity[chosen] ?: 0L) - unit.size
        }

        return AllocationResult(
            assignment = assignment,
            bands = bands,
            warnings = warnings,
            unplaceable = unplaceable
        )
    }
}
