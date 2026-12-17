package com.example.smartdisksorter.core

import kotlinx.serialization.Serializable

enum class ItemKind(val value: String) {
    FILE("file"),
    BUNDLE("bundle");

    companion object {
        fun fromValue(v: String): ItemKind = entries.firstOrNull { it.value == v } ?: FILE
    }
}

enum class RecordStatus(val value: String) {
    ANALYZED("analyzed"),
    PLACED("placed"),
    DUPLICATE("duplicate");

    companion object {
        fun fromValue(v: String): RecordStatus = entries.firstOrNull { it.value == v } ?: ANALYZED
    }
}

enum class ActionType(val value: String, val label: String) {
    MOVE_CROSS_DISK("move_cross_disk", "Move to other disk"),
    MOVE_SAME_DISK("move_same_disk", "Reorganize on disk"),
    IN_PLACE("in_place", "Already in place"),
    DUPLICATE("duplicate", "Duplicate -> ToDelete");
}

enum class TxState(val value: String) {
    COPY_STARTED("COPY_STARTED"),
    DESTINATION_VERIFIED("DESTINATION_VERIFIED"),
    SOURCE_REVALIDATED("SOURCE_REVALIDATED"),
    SOURCE_DELETE_STARTED("SOURCE_DELETE_STARTED"),
    SOURCE_DELETE_COMPLETED("SOURCE_DELETE_COMPLETED"),
    INVENTORY_COMMITTED("INVENTORY_COMMITTED"),
    NEEDS_RECONCILIATION("NEEDS_RECONCILIATION")
}

data class DiskInfo(
    val key: String,
    val name: String,
    val mountLabel: String,
    val total: Long,
    val used: Long,
    val free: Long,
    val fsType: String = "",
    val isInternal: Boolean = false,
    val isRemovable: Boolean = false,
    val isWritable: Boolean = true,
    val isNetwork: Boolean = false,
    val isTimeMachine: Boolean = false,
    val bus: String = "",
    val uuid: String = "",
    val treeUri: String? = null,
    val filePath: String? = null,
    val needsPermissionGrant: Boolean = false,
    val capacityUnknown: Boolean = false,
    val capabilityWarning: String? = null
) {
    val usedFraction: Float
        get() = if (!capacityUnknown && total > 0L) (used.toDouble() / total.toDouble()).toFloat().coerceIn(0f, 1f) else 0f

    val selectable: Boolean
        get() = isWritable && !isTimeMachine && !isNetwork && !needsPermissionGrant

    val unselectableReason: String
        get() = when {
            needsPermissionGrant -> "Grant folder access"
            !isWritable -> capabilityWarning ?: "read-only"
            isTimeMachine -> "backup volume"
            isNetwork -> "network volume"
            else -> ""
        }
}

@Serializable
data class FileAnalysis(
    val extension: String,
    val mime: String,
    val detectedType: String,
    val typeMismatch: Boolean = false,
    val bestDateEpochMs: Long? = null,
    val dateSource: String = "mtime",
    val project: String? = null,
    val docTopic: String? = null,
    val bundleType: String? = null,
    val metadata: Map<String, String> = emptyMap(),
    val analyzerVersion: Int = AppConfig.ANALYZER_VERSION
)

data class Classification(
    val category: String,
    val candidates: List<String>,
    val splitKey: String? = null,
    val reason: String = ""
)

data class ScannedItem(
    val diskKey: String,
    val diskName: String,
    val relPath: String,
    val kind: ItemKind,
    val size: Long,
    val mtimeNs: Long,
    val birthtimeMs: Long? = null,
    val fileCount: Int = 1,
    val bundleType: String? = null,
    var hash: String? = null,
    var refSha256: String? = null,
    var analysis: FileAnalysis? = null,
    var classification: Classification? = null,
    var fromCache: Boolean = false,
    var sidecarOf: ScannedItem? = null,
    var previousStatus: String? = null
) {
    val name: String
        get() = relPath.substringAfterLast('/')

    val uid: String
        get() = "$diskKey::$relPath"
}

data class SkippedEntry(
    val diskKey: String,
    val diskName: String,
    val relPath: String,
    val reason: String,
    val size: Long = 0L
)

data class PlannedAction(
    val action: ActionType,
    val item: ScannedItem,
    val dstDiskKey: String,
    val dstDiskName: String,
    val dstRel: String,
    val category: String,
    val reason: String,
    val renamedDueToConflict: Boolean = false,
    val duplicateOf: String? = null
) {
    val srcDiskKey: String get() = item.diskKey
    val srcDiskName: String get() = item.diskName
    val srcRel: String get() = item.relPath
    val size: Long get() = item.size
}

data class DiskProjection(
    val disk: DiskInfo,
    var bytesIn: Long = 0L,
    var bytesOut: Long = 0L
) {
    val freeAfter: Long get() = disk.free - bytesIn + bytesOut
    val usedAfter: Long get() = disk.used + bytesIn - bytesOut
}

data class Plan(
    val disks: List<DiskInfo>,
    val staging: DiskInfo?,
    val actions: MutableList<PlannedAction> = mutableListOf(),
    val skipped: MutableList<SkippedEntry> = mutableListOf(),
    val warnings: MutableList<String> = mutableListOf(),
    val conflicts: MutableList<String> = mutableListOf(),
    val projections: MutableMap<String, DiskProjection> = linkedMapOf(),
    val bands: MutableMap<String, Pair<Long, Long>> = linkedMapOf(),
    val policyChanged: MutableList<String> = mutableListOf(),
    val createdAtMs: Long = System.currentTimeMillis(),
    var durationS: Double = 0.0,
    var cancelled: Boolean = false
) {
    fun actionsOf(vararg types: ActionType): List<PlannedAction> {
        val set = types.toSet()
        return actions.filter { it.action in set }
    }

    val hasWork: Boolean
        get() = actions.isNotEmpty()
}

data class ExecutionResult(
    var done: Int = 0,
    val failed: MutableList<Pair<String, String>> = mutableListOf(),
    val skippedChanged: MutableList<String> = mutableListOf(),
    val reconciliationNeeded: MutableList<String> = mutableListOf(),
    var bytesMoved: Long = 0L,
    val leftOnStaging: MutableList<String> = mutableListOf(),
    var markedInPlace: Int = 0,
    var cancelled: Boolean = false,
    var durationS: Double = 0.0
)

data class InventoryRecord(
    val relPath: String,
    val kind: String,
    val size: Long,
    val mtimeNs: Long,
    val hash: String?,
    val refSha256: String? = null,
    val mime: String?,
    val category: String?,
    val targetRel: String?,
    val status: String,
    val policyVersion: String?,
    val analysisJson: String?,
    val lastProcessedSec: Double
)

data class TransactionRecord(
    val txId: String,
    val runId: String,
    val action: String,
    val srcDiskKey: String,
    val srcRel: String,
    val dstDiskKey: String,
    val dstRel: String,
    val itemKind: String,
    val refSha256: String?,
    val state: String,
    val detail: String,
    val updatedAtSec: Double
)

data class HistoryEntry(
    val id: Long,
    val tsSec: Double,
    val action: String,
    val src: String?,
    val dst: String?,
    val hash: String?,
    val size: Long?,
    val result: String,
    val detail: String
)
