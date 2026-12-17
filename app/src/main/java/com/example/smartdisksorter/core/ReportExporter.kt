package com.example.smartdisksorter.core

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object ReportExporter {

    private fun formatBand(lo: Long, hi: Long): String = when {
        hi >= Allocator.INFINITY && lo == 0L -> "all sizes"
        hi >= Allocator.INFINITY -> ">= ${CoreUtils.humanSize(lo)}"
        lo == 0L -> "< ${CoreUtils.humanSize(hi)}"
        lo >= hi -> "(no files)"
        else -> "${CoreUtils.humanSize(lo)} - ${CoreUtils.humanSize(hi)}"
    }

    fun formatBandPublic(lo: Long, hi: Long): String = formatBand(lo, hi)

    fun planSummary(plan: Plan, maxLines: Int = 15): String {
        val lines = mutableListOf<String>()
        val whenStr = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(plan.createdAtMs))
        lines.add(String.format(Locale.US, "DRY RUN REPORT  (%s, %.1fs)", whenStr, plan.durationS))
        if (plan.cancelled) {
            lines.add("!! The dry run was cancelled - nothing can be executed.")
            return lines.joinToString("\n")
        }
        lines.add("=".repeat(72))

        val counts = plan.actions.groupingBy { it.action }.eachCount()
        val crossBytes = plan.actionsOf(ActionType.MOVE_CROSS_DISK).sumOf { it.size }
        val dupBytes = plan.actionsOf(ActionType.DUPLICATE).sumOf { it.size }

        lines.add(String.format(Locale.US, "Moves to another disk : %8d   (%s)", counts[ActionType.MOVE_CROSS_DISK] ?: 0, CoreUtils.humanSize(crossBytes)))
        lines.add(String.format(Locale.US, "Reorganize on same disk: %7d", counts[ActionType.MOVE_SAME_DISK] ?: 0))
        lines.add(String.format(Locale.US, "Already in place       : %7d", counts[ActionType.IN_PLACE] ?: 0))
        lines.add(String.format(Locale.US, "Duplicates -> ToDelete : %7d   (%s)", counts[ActionType.DUPLICATE] ?: 0, CoreUtils.humanSize(dupBytes)))
        lines.add(String.format(Locale.US, "Skipped                : %7d", plan.skipped.size))
        lines.add(String.format(Locale.US, "Conflicts              : %7d", plan.conflicts.size))
        lines.add(String.format(Locale.US, "Warnings               : %7d", plan.warnings.size))
        lines.add("")
        lines.add("SPACE PER DISK")
        lines.add("-".repeat(72))
        lines.add(String.format(Locale.US, "%-22s%-22s%10s%9s%9s%11s", "Disk", "Size band", "Free now", "In", "Out", "Free after"))

        for (disk in plan.disks) {
            val proj = plan.projections.getValue(disk.key)
            val bandPair = plan.bands[disk.key] ?: (0L to Allocator.INFINITY)
            val band = formatBand(bandPair.first, bandPair.second)
            lines.add(
                String.format(
                    Locale.US,
                    "%-22s%-22s%10s%9s%9s%11s",
                    disk.name.take(21),
                    band.take(21),
                    CoreUtils.humanSize(disk.free),
                    CoreUtils.humanSize(proj.bytesIn),
                    CoreUtils.humanSize(proj.bytesOut),
                    CoreUtils.humanSize(proj.freeAfter)
                )
            )
        }
        plan.staging?.let {
            lines.add("Staging disk: ${it.name} (${CoreUtils.humanSize(it.free)} free)")
        }

        val categories = plan.actions.filter { it.action != ActionType.DUPLICATE }
            .groupingBy { it.category }.eachCount()
            .entries.sortedByDescending { it.value }
        if (categories.isNotEmpty()) {
            lines.add("")
            lines.add("CATEGORIES")
            lines.add("-".repeat(72))
            for ((cat, n) in categories) {
                lines.add(String.format(Locale.US, "  %-24s%8d", cat, n))
            }
        }

        val folders = plan.actions.filter { it.action == ActionType.MOVE_CROSS_DISK || it.action == ActionType.MOVE_SAME_DISK }
            .groupingBy { "${it.dstDiskName}:${it.dstRel.substringBeforeLast('/', "")}" }.eachCount()
            .entries.sortedByDescending { it.value }
        if (folders.isNotEmpty()) {
            lines.add("")
            lines.add("PROPOSED FOLDERS (top)")
            lines.add("-".repeat(72))
            for ((folder, n) in folders.take(maxLines)) {
                lines.add(String.format(Locale.US, "  %6d  %s", n, folder))
            }
        }

        val skipReasons = plan.skipped.groupingBy { it.reason }.eachCount()
            .entries.sortedByDescending { it.value }
        if (skipReasons.isNotEmpty()) {
            lines.add("")
            lines.add("SKIPPED")
            lines.add("-".repeat(72))
            for ((reason, n) in skipReasons) {
                lines.add(String.format(Locale.US, "  %8d  %s", n, reason))
            }
        }

        if (plan.policyChanged.isNotEmpty()) {
            lines.add("")
            lines.add("Sorting rules changed since the last run on: ${plan.policyChanged.joinToString(", ")} - already placed files were re-evaluated.")
        }

        for ((title, entries) in listOf("CONFLICTS" to plan.conflicts, "WARNINGS" to plan.warnings)) {
            if (entries.isNotEmpty()) {
                lines.add("")
                lines.add(title)
                lines.add("-".repeat(72))
                for (e in entries.take(maxLines)) lines.add("  - $e")
                if (entries.size > maxLines) {
                    lines.add("  ... and ${entries.size - maxLines} more (see Issues tab / export)")
                }
            }
        }
        return lines.joinToString("\n")
    }

    fun executionSummary(result: ExecutionResult): String {
        val lines = mutableListOf(
            String.format(Locale.US, "EXECUTION %s  (%.1fs)", if (result.cancelled) "CANCELLED" else "COMPLETE", result.durationS),
            "=".repeat(72),
            "Moves completed          : ${result.done}",
            "Inventory updated in place: ${result.markedInPlace}",
            "Data moved across disks  : ${CoreUtils.humanSize(result.bytesMoved)}",
            "Skipped (changed)        : ${result.skippedChanged.size}",
            "Needs reconciliation     : ${result.reconciliationNeeded.size}",
            "Failed                   : ${result.failed.size}"
        )
        if (result.reconciliationNeeded.isNotEmpty()) {
            lines.add("")
            lines.add("NEEDS RECONCILIATION (VERIFIED DESTINATION COPIES PRESERVED)")
            lines.add("-".repeat(72))
            for (rec in result.reconciliationNeeded.take(50)) {
                lines.add("  - $rec")
            }
        }
        if (result.failed.isNotEmpty()) {
            lines.add("")
            lines.add("FAILURES")
            lines.add("-".repeat(72))
            for ((src, err) in result.failed.take(50)) {
                lines.add("  - $src: $err")
            }
        }
        if (result.leftOnStaging.isNotEmpty()) {
            lines.add("")
            lines.add("FILES LEFT ON STAGING DISK (safe, move manually)")
            lines.add("-".repeat(72))
            for (p in result.leftOnStaging) {
                lines.add("  - $p")
            }
        }
        return lines.joinToString("\n")
    }

    private fun csvEscape(value: String): String {
        return if (value.contains(',') || value.contains('"') || value.contains('\n')) {
            "\"" + value.replace("\"", "\"\"") + "\""
        } else {
            value
        }
    }

    fun exportCsv(plan: Plan): String {
        val sb = StringBuilder()
        sb.appendLine("action,size_bytes,category,source_disk,source_path,target_disk,target_path,reason,renamed,hash,ref_sha256")
        for (a in plan.actions) {
            sb.appendLine(
                listOf(
                    a.action.value,
                    a.size.toString(),
                    a.category,
                    a.srcDiskName,
                    a.srcRel,
                    a.dstDiskName,
                    a.dstRel,
                    a.reason,
                    a.renamedDueToConflict.toString(),
                    a.item.hash.orEmpty(),
                    a.item.refSha256.orEmpty()
                ).joinToString(",") { csvEscape(it) }
            )
        }
        for (s in plan.skipped) {
            sb.appendLine(
                listOf(
                    "skipped",
                    s.size.toString(),
                    "",
                    s.diskName,
                    s.relPath,
                    "",
                    "",
                    s.reason,
                    "",
                    "",
                    ""
                ).joinToString(",") { csvEscape(it) }
            )
        }
        return sb.toString()
    }

    fun exportJson(plan: Plan): String {
        val root = buildJsonObject {
            put("created_at", plan.createdAtMs / 1000.0)
            put("disks", buildJsonArray {
                for (d in plan.disks) {
                    val band = plan.bands[d.key]
                    add(buildJsonObject {
                        put("name", d.name)
                        put("mount", d.key)
                        put("total", d.total)
                        put("free", d.free)
                        put("capacity_unknown", d.capacityUnknown)
                        if (band != null) {
                            put("band", buildJsonArray {
                                add(JsonPrimitive(band.first))
                                add(JsonPrimitive(band.second))
                            })
                        }
                    })
                }
            })
            put("staging", plan.staging?.key)
            put("actions", buildJsonArray {
                for (a in plan.actions) {
                    add(buildJsonObject {
                        put("action", a.action.value)
                        put("size", a.size)
                        put("category", a.category)
                        put("src", "${a.srcDiskName}/${a.srcRel}")
                        put("dst", "${a.dstDiskName}/${a.dstRel}")
                        put("reason", a.reason)
                        put("renamed", a.renamedDueToConflict)
                        put("ref_sha256", a.item.refSha256)
                    })
                }
            })
            put("skipped", buildJsonArray {
                for (s in plan.skipped) {
                    add(buildJsonObject {
                        put("path", "${s.diskName}/${s.relPath}")
                        put("reason", s.reason)
                    })
                }
            })
            put("conflicts", JsonArray(plan.conflicts.map { JsonPrimitive(it) }))
            put("warnings", JsonArray(plan.warnings.map { JsonPrimitive(it) }))
        }
        val pretty = Json { prettyPrint = true }
        return pretty.encodeToString(JsonObject.serializer(), root)
    }
}
