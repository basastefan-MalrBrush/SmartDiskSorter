package com.example.smartdisksorter.core

import android.content.Context
import com.example.smartdisksorter.data.InventoryStore
import com.example.smartdisksorter.data.MetadataStore
import com.example.smartdisksorter.storage.PartialDeleteException
import com.example.smartdisksorter.storage.VolumeHandle
import com.example.smartdisksorter.storage.VolumeProvider
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

class SourceChangedException(message: String) : RuntimeException(message)
class VerificationFailedException(message: String) : RuntimeException(message)

class Executor(
    private val context: Context? = null,
    private val detector: VolumeProvider,
    private val settings: Settings,
    private val progress: ProgressCallback? = null,
    private val cancel: CancelToken = CancelToken(),
    private val logger: (String) -> Unit = {},
    private val storeFactory: (VolumeHandle, Boolean) -> InventoryStore = { handle, create ->
        MetadataStore(requireNotNull(context) { "Context is required for MetadataStore" }, handle, create)
    }
) {
    companion object {
        private val JUNK_NAMES = setOf(".DS_Store", "Thumbs.db", ".localized", "desktop.ini", ".nomedia")
    }

    private val stores = linkedMapOf<String, InventoryStore>()
    private val handles = linkedMapOf<String, VolumeHandle>()
    private var stagingHandle: VolumeHandle? = null
    private var bytesTotal = 1L
    private var bytesDone = 0L
    private var lastReportMs = 0L
    private val touchedDirs = linkedSetOf<Pair<String, String>>() // (diskKey, relDir)
    private val runId = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())

    fun execute(plan: Plan): ExecutionResult {
        require(!plan.cancelled) { "Cannot execute a cancelled dry run." }
        if (settings.backupToStaging && plan.staging == null) {
            throw IllegalArgumentException("'Backup to staging' is enabled but no staging disk is selected.")
        }

        val startedMs = System.currentTimeMillis()
        val result = ExecutionResult()
        checkDisks(plan)

        try {
            for (disk in plan.disks) {
                val h = detector.openHandle(disk)
                handles[disk.key] = h
                stores[disk.key] = storeFactory(h, true)
            }
            if (plan.staging != null) {
                stagingHandle = detector.openHandle(plan.staging)
            }

            val cross = plan.actionsOf(ActionType.MOVE_CROSS_DISK)
            bytesTotal = cross.sumOf { it.size }.coerceAtLeast(1L)

            progress?.invoke(0f, "Updating inventory for files already in place...")
            for (action in plan.actionsOf(ActionType.IN_PLACE)) {
                cancel.check()
                runOne(action, result) { markInPlace(action, result) }
            }

            val local = plan.actionsOf(ActionType.DUPLICATE, ActionType.MOVE_SAME_DISK)
            for ((idx, action) in local.withIndex()) {
                cancel.check()
                progress?.invoke(null, "Reorganizing ${idx + 1}/${local.size}: ${action.item.name}")
                runOne(action, result) { localMove(action, result) }
            }

            runCross(cross, plan, result)
        } catch (_: OperationCancelled) {
            result.cancelled = true
            logger("Execution cancelled by user - finished moves are kept, nothing is half-done")
        } finally {
            if (settings.cleanupEmptyDirs) {
                cleanupDirs(plan)
            }
            for (disk in plan.disks) {
                val store = stores[disk.key] ?: continue
                if (!result.cancelled) {
                    store.writePolicyVersion(AppConfig.POLICY_VERSION)
                }
                val syncErr = store.closeAndSync()
                if (syncErr != null) {
                    val msg = "${disk.name}: $syncErr"
                    result.reconciliationNeeded.add(msg)
                    result.failed.add("${disk.name}:.disk-sort-meta" to syncErr)
                    logger("WARNING: $msg")
                }
            }
            stores.clear()
            handles.clear()
        }

        result.durationS = (System.currentTimeMillis() - startedMs) / 1000.0
        progress?.invoke(1f, if (result.cancelled) "Cancelled" else "Sorting complete")
        logger(
            "Execution finished: ${result.done} done, ${result.failed.size} failed, " +
                "${result.skippedChanged.size} changed, ${result.reconciliationNeeded.size} need reconciliation, " +
                "${CoreUtils.humanSize(result.bytesMoved)} moved across disks"
        )
        return result
    }

    private fun checkDisks(plan: Plan) {
        val all = if (plan.staging != null) plan.disks + plan.staging else plan.disks
        for (disk in all) {
            val h = detector.openHandle(disk)
            if (!h.isMounted()) {
                throw IllegalStateException("Disk '${disk.name}' is no longer mounted.")
            }
        }
        for (disk in plan.disks) {
            val h = detector.openHandle(disk)
            if (!h.isDirectory(AppConfig.META_DIR_NAME)) {
                throw IllegalStateException("Disk '${disk.name}' looks different from the dry run (no metadata).")
            }
        }
    }

    private fun runOne(action: PlannedAction, result: ExecutionResult, block: () -> Unit) {
        val src = "${action.item.diskName}:${action.srcRel}"
        try {
            block()
        } catch (e: OperationCancelled) {
            throw e
        } catch (e: SourceChangedException) {
            result.skippedChanged.add(src)
            logger("Skipped (changed since dry run): $src - ${e.message}")
            journal(action, "skipped", e.message.orEmpty())
        } catch (e: Throwable) {
            val msg = e.message ?: e::class.simpleName ?: "error"
            result.failed.add(src to msg)
            logger("Failed: $src -> ${action.dstRel}: $msg")
            journal(action, "failed", msg)
        }
    }

    private fun journal(action: PlannedAction, outcome: String, detail: String = "") {
        stores[action.srcDiskKey]?.journal(
            action = action.action.value,
            src = action.srcRel,
            dst = "${action.dstDiskName}:${action.dstRel}",
            hash = action.item.refSha256 ?: action.item.hash,
            size = action.size,
            result = outcome,
            detail = detail
        )
    }

    private fun recordTxBoth(
        txId: String,
        action: PlannedAction,
        srcDiskKey: String,
        srcRel: String,
        dstDiskKey: String,
        dstRel: String,
        refSha256: String?,
        state: TxState,
        detail: String = ""
    ) {
        val seen = mutableSetOf<InventoryStore>()
        listOfNotNull(stores[srcDiskKey], stores[dstDiskKey]).forEach { st ->
            if (seen.add(st)) {
                st.recordTx(
                    txId = txId,
                    runId = runId,
                    action = action.action.value,
                    srcDiskKey = srcDiskKey,
                    srcRel = srcRel,
                    dstDiskKey = dstDiskKey,
                    dstRel = dstRel,
                    itemKind = action.item.kind.value,
                    refSha256 = refSha256,
                    state = state,
                    detail = detail
                )
            }
        }
    }

    private fun requireRefSha256(action: PlannedAction): String {
        val ref = action.item.refSha256
        if (!Hashing.isSha256Digest(ref)) {
            throw VerificationFailedException("missing approved SHA-256 reference digest from dry run")
        }
        return ref!!
    }

    private fun verifyMetadataUnchanged(action: PlannedAction) {
        val handle = handles.getValue(action.srcDiskKey)
        val item = action.item
        val entry = handle.stat(item.relPath) ?: throw SourceChangedException("source no longer exists")
        if (item.kind == ItemKind.BUNDLE) {
            if (!entry.isDirectory) throw SourceChangedException("bundle is no longer a folder")
            val (size, _, newest) = Scanner.bundleStats(handle, item.relPath, cancel)
            if (size != item.size || newest != item.mtimeNs) {
                throw SourceChangedException("bundle content changed")
            }
        } else if (entry.size != item.size || entry.mtimeNs != item.mtimeNs) {
            throw SourceChangedException("size or modification time changed")
        }
    }

    private fun verifySourceMatchesReference(
        srcHandle: VolumeHandle,
        srcRel: String,
        item: ScannedItem,
        refSha: String,
        checkMetadata: Boolean
    ) {
        if (checkMetadata) {
            val entry = srcHandle.stat(srcRel) ?: throw SourceChangedException("source no longer exists")
            if (item.kind == ItemKind.BUNDLE) {
                if (!entry.isDirectory) throw SourceChangedException("bundle is no longer a folder")
                val (size, _, newest) = Scanner.bundleStats(srcHandle, srcRel, cancel)
                if (size != item.size || newest != item.mtimeNs) {
                    throw SourceChangedException("bundle content changed since dry run")
                }
            } else if (entry.size != item.size || entry.mtimeNs != item.mtimeNs) {
                throw SourceChangedException("size or modification time changed since dry run")
            }
        } else if (!srcHandle.exists(srcRel)) {
            throw SourceChangedException("source no longer exists")
        }
        val liveSha = Hashing.computeSha256(srcHandle, srcRel, item.kind, cancel)
        if (liveSha != refSha) {
            throw SourceChangedException("source SHA-256 no longer matches approved dry-run reference")
        }
    }

    private fun freeDest(handle: VolumeHandle, dstRel: String): String {
        if (!handle.exists(dstRel)) return dstRel
        val parent = dstRel.substringBeforeLast('/', "")
        val name = dstRel.substringAfterLast('/')
        var n = 2
        while (true) {
            val nextName = CoreUtils.numberedName(name, n)
            val candidate = if (parent.isEmpty()) nextName else "$parent/$nextName"
            if (!handle.exists(candidate)) return candidate
            n++
        }
    }

    private fun recordDestinationOnly(action: PlannedAction, finalRel: String, status: RecordStatus, refSha: String?) {
        val item = action.item
        val dstStore = stores[action.dstDiskKey] ?: return
        val dstHandle = handles.getValue(action.dstDiskKey)
        val size: Long
        val mtimeNs: Long
        if (item.kind == ItemKind.BUNDLE) {
            val stats = Scanner.bundleStats(dstHandle, finalRel, cancel)
            size = stats.first
            mtimeNs = stats.third
        } else {
            val st = dstHandle.stat(finalRel)
            size = st?.size ?: item.size
            mtimeNs = st?.mtimeNs ?: item.mtimeNs
        }
        dstStore.upsert(
            relPath = finalRel,
            kind = item.kind.value,
            size = size,
            mtimeNs = mtimeNs,
            hash = item.hash ?: refSha,
            mime = item.analysis?.mime,
            category = action.category,
            targetRel = action.dstRel,
            status = status,
            policyVersion = AppConfig.POLICY_VERSION,
            analysis = item.analysis,
            refSha256 = refSha ?: item.refSha256
        )
    }

    private fun recordPlaced(action: PlannedAction, finalRel: String, status: RecordStatus) {
        val item = action.item
        val srcStore = stores[action.srcDiskKey]
        if (srcStore != null && (action.srcDiskKey != action.dstDiskKey || finalRel != item.relPath)) {
            srcStore.delete(item.relPath)
        }
        recordDestinationOnly(action, finalRel, status, item.refSha256)
    }

    private fun markInPlace(action: PlannedAction, result: ExecutionResult) {
        verifyMetadataUnchanged(action)
        recordPlaced(action, action.item.relPath, RecordStatus.PLACED)
        result.markedInPlace++
    }

    private fun localMove(action: PlannedAction, result: ExecutionResult) {
        val refSha = requireRefSha256(action)
        val handle = handles.getValue(action.srcDiskKey)
        val srcRel = action.srcRel
        verifySourceMatchesReference(handle, srcRel, action.item, refSha, checkMetadata = true)

        var dstRel = action.dstRel
        if (handle.exists(dstRel) && CoreUtils.casefoldPath(srcRel) != CoreUtils.casefoldPath(dstRel)) {
            dstRel = freeDest(handle, dstRel)
        }

        val txId = UUID.randomUUID().toString().take(16)
        recordTxBoth(txId, action, action.srcDiskKey, srcRel, action.dstDiskKey, dstRel, refSha, TxState.SOURCE_REVALIDATED)
        recordTxBoth(txId, action, action.srcDiskKey, srcRel, action.dstDiskKey, dstRel, refSha, TxState.SOURCE_DELETE_STARTED)

        val finalRel = try {
            handle.renameOrMoveSameVolume(srcRel, dstRel)
        } catch (pde: PartialDeleteException) {
            val status = if (action.action == ActionType.DUPLICATE) RecordStatus.DUPLICATE else RecordStatus.PLACED
            recordDestinationOnly(action, pde.verifiedDstRel, status, refSha)
            val detail = "BOTH_COPIES_RETAINED: verified copy at ${action.dstDiskName}:${pde.verifiedDstRel}; source removal failed: ${pde.message}"
            recordTxBoth(txId, action, action.srcDiskKey, srcRel, action.dstDiskKey, pde.verifiedDstRel, refSha, TxState.NEEDS_RECONCILIATION, detail)
            result.reconciliationNeeded.add("${action.item.diskName}:$srcRel -> ${action.dstDiskName}:${pde.verifiedDstRel} ($detail)")
            throw pde
        }

        recordTxBoth(txId, action, action.srcDiskKey, srcRel, action.dstDiskKey, finalRel, refSha, TxState.SOURCE_DELETE_COMPLETED)
        val parent = srcRel.substringBeforeLast('/', "")
        if (parent.isNotEmpty()) touchedDirs.add(action.srcDiskKey to parent)
        val status = if (action.action == ActionType.DUPLICATE) RecordStatus.DUPLICATE else RecordStatus.PLACED
        recordPlaced(action, finalRel, status)
        recordTxBoth(txId, action, action.srcDiskKey, srcRel, action.dstDiskKey, finalRel, refSha, TxState.INVENTORY_COMMITTED)
        journal(action, "done", finalRel)
        result.done++
        logger("${action.action.label}: $srcRel -> $finalRel")
    }

    private fun hasSpace(handle: VolumeHandle, size: Long): Boolean {
        if (handle.disk.capacityUnknown) return false
        return try {
            handle.freeBytes() - settings.execMarginBytes >= size
        } catch (_: Throwable) {
            false
        }
    }

    private fun runCross(actions: List<PlannedAction>, plan: Plan, result: ExecutionResult) {
        val pending = actions.sortedByDescending { it.size }.toMutableList()
        val parked = mutableMapOf<Int, String>() // System.identityHashCode(action) -> stagingRelPath
        val staging = stagingHandle

        while (pending.isNotEmpty()) {
            cancel.check()
            var progressed = false
            val iter = pending.iterator()
            while (iter.hasNext()) {
                cancel.check()
                val action = iter.next()
                val dstHandle = handles.getValue(action.dstDiskKey)
                if (!hasSpace(dstHandle, action.size)) continue
                iter.remove()
                progressed = true
                val parkedRel = parked.remove(System.identityHashCode(action))
                runOne(action, result) { crossMove(action, result, parkedRel) }
            }
            if (progressed || pending.isEmpty()) continue

            // Deadlock breaking via staging disk
            if (staging != null) {
                val blockedTargets = mutableMapOf<String, Int>()
                for (a in pending) {
                    blockedTargets[a.dstDiskKey] = (blockedTargets[a.dstDiskKey] ?: 0) + 1
                }
                val candidates = pending.filter {
                    System.identityHashCode(it) !in parked && hasSpace(staging, it.size)
                }.sortedWith(
                    compareByDescending<PlannedAction> { blockedTargets[it.srcDiskKey] ?: 0 }
                        .thenByDescending { it.size }
                )
                if (candidates.isNotEmpty()) {
                    val victim = candidates.first()
                    try {
                        parked[System.identityHashCode(victim)] = park(victim, staging, result)
                        continue
                    } catch (e: Throwable) {
                        logger("Could not park ${victim.srcRel} on staging: ${e.message}")
                    }
                }
            }

            for (action in pending) {
                val where = parked[System.identityHashCode(action)]
                if (where != null) result.leftOnStaging.add(where)
                val reason = if (handles.getValue(action.dstDiskKey).disk.capacityUnknown) {
                    "capacity unavailable via SAF for ${action.dstDiskName}"
                } else {
                    "not enough free space on ${action.dstDiskName}"
                }
                result.failed.add(
                    "${action.item.diskName}:${action.srcRel}" to
                        (reason + if (where != null) " (file is safe on staging: $where)" else "")
                )
            }
            break
        }
    }

    private fun crossMove(action: PlannedAction, result: ExecutionResult, parkedStagingRel: String?) {
        val refSha = requireRefSha256(action)
        val item = action.item
        val srcHandle = if (parkedStagingRel != null) stagingHandle!! else handles.getValue(action.srcDiskKey)
        val srcRel = parkedStagingRel ?: item.relPath
        val dstHandle = handles.getValue(action.dstDiskKey)
        val activeSrcDiskKey = if (parkedStagingRel != null) "__staging__" else action.srcDiskKey

        verifySourceMatchesReference(
            srcHandle = srcHandle,
            srcRel = srcRel,
            item = item,
            refSha = refSha,
            checkMetadata = (parkedStagingRel == null)
        )

        val txId = UUID.randomUUID().toString().take(16)
        recordTxBoth(txId, action, activeSrcDiskKey, srcRel, action.dstDiskKey, action.dstRel, refSha, TxState.COPY_STARTED)

        val dstParent = action.dstRel.substringBeforeLast('/', "")
        val tmpRel = copyItem(srcHandle, srcRel, dstHandle, dstParent, item.kind, refSha, item.name)
        val finalRel: String
        try {
            val targetRel = freeDest(dstHandle, action.dstRel)
            finalRel = dstHandle.renameOrMoveSameVolume(tmpRel, targetRel)
            if (item.kind == ItemKind.BUNDLE) {
                val postRenameHash = Hashing.hashBundle(dstHandle, finalRel, cancel)
                if (postRenameHash != refSha) {
                    dstHandle.delete(finalRel)
                    throw VerificationFailedException("destination bundle verification failed after promote")
                }
            } else {
                val postRenameHash = Hashing.hashFile(dstHandle, finalRel, cancel)
                if (postRenameHash != refSha) {
                    dstHandle.delete(finalRel)
                    throw VerificationFailedException("destination copy verification failed after promote")
                }
            }
        } catch (e: Throwable) {
            dstHandle.delete(tmpRel)
            throw e
        }

        recordTxBoth(txId, action, activeSrcDiskKey, srcRel, action.dstDiskKey, finalRel, refSha, TxState.DESTINATION_VERIFIED)

        if (settings.backupToStaging && parkedStagingRel == null) {
            try {
                backupToStaging(action, srcHandle, srcRel, refSha)
            } catch (e: Throwable) {
                // Source is untouched here; verify source before removing extra destination copy.
                val srcIntact = try {
                    Hashing.computeSha256(srcHandle, srcRel, item.kind, cancel) == refSha
                } catch (_: Throwable) {
                    false
                }
                if (srcIntact) {
                    dstHandle.delete(finalRel)
                }
                throw e
            }
        }

        try {
            verifySourceMatchesReference(
                srcHandle = srcHandle,
                srcRel = srcRel,
                item = item,
                refSha = refSha,
                checkMetadata = (parkedStagingRel == null)
            )
        } catch (e: SourceChangedException) {
            // Source was modified after dry run; only remove destination copy if source is confirmed present.
            if (srcHandle.exists(srcRel)) {
                dstHandle.delete(finalRel)
            }
            throw e
        }

        recordTxBoth(txId, action, activeSrcDiskKey, srcRel, action.dstDiskKey, finalRel, refSha, TxState.SOURCE_REVALIDATED)
        recordTxBoth(txId, action, activeSrcDiskKey, srcRel, action.dstDiskKey, finalRel, refSha, TxState.SOURCE_DELETE_STARTED)

        // IRREVERSIBLE POINT: Once source deletion starts, NEVER delete the verified destination copy!
        var deleteErr: String? = null
        val deleted = try {
            srcHandle.delete(srcRel)
        } catch (e: Throwable) {
            deleteErr = e.message ?: e::class.simpleName ?: "delete exception"
            false
        }
        if (!deleted) {
            val srcStillThere = try {
                srcHandle.exists(srcRel)
            } catch (_: Throwable) {
                true
            }
            val detail = if (srcStillThere) {
                "BOTH_COPIES_RETAINED: verified copy preserved at ${action.dstDiskName}:$finalRel, " +
                    "source remains at ${action.item.diskName}:$srcRel" +
                    (deleteErr?.let { " ($it)" } ?: "")
            } else {
                "PARTIAL_OR_UNCERTAIN_DELETE: verified copy preserved at ${action.dstDiskName}:$finalRel, " +
                    "source deletion returned error/false" +
                    (deleteErr?.let { " ($it)" } ?: "")
            }
            recordDestinationOnly(action, finalRel, RecordStatus.PLACED, refSha)
            recordTxBoth(txId, action, activeSrcDiskKey, srcRel, action.dstDiskKey, finalRel, refSha, TxState.NEEDS_RECONCILIATION, detail)
            journal(action, "needs_reconciliation", detail)
            val entryMsg = "${action.item.diskName}:$srcRel -> ${action.dstDiskName}:$finalRel ($detail)"
            result.reconciliationNeeded.add(entryMsg)
            result.failed.add("${action.item.diskName}:${action.srcRel}" to detail)
            logger("RECONCILIATION REQUIRED: $entryMsg")
            return
        }

        recordTxBoth(txId, action, activeSrcDiskKey, srcRel, action.dstDiskKey, finalRel, refSha, TxState.SOURCE_DELETE_COMPLETED)

        if (parkedStagingRel == null) {
            val parent = item.relPath.substringBeforeLast('/', "")
            if (parent.isNotEmpty()) touchedDirs.add(action.srcDiskKey to parent)
        }
        recordPlaced(action, finalRel, RecordStatus.PLACED)
        recordTxBoth(txId, action, activeSrcDiskKey, srcRel, action.dstDiskKey, finalRel, refSha, TxState.INVENTORY_COMMITTED)
        journal(action, "done", finalRel)
        result.done++
        result.bytesMoved += item.size
        logger("Moved ${item.diskName}:${action.srcRel} -> ${action.dstDiskName}:$finalRel (${CoreUtils.humanSize(item.size)})")
    }

    private fun park(action: PlannedAction, staging: VolumeHandle, result: ExecutionResult): String {
        val refSha = requireRefSha256(action)
        val srcHandle = handles.getValue(action.srcDiskKey)
        verifySourceMatchesReference(srcHandle, action.srcRel, action.item, refSha, checkMetadata = true)

        val srcParent = action.srcRel.substringBeforeLast('/', "")
        val stagingDir = listOf(".sds-staging", runId, action.item.diskName, srcParent)
            .filter { it.isNotEmpty() }.joinToString("/")
        val txId = UUID.randomUUID().toString().take(16)
        val plannedStagingRel = "$stagingDir/${action.item.name}"
        stores[action.srcDiskKey]?.recordTx(
            txId, runId, "park", action.srcDiskKey, action.srcRel, "__staging__", plannedStagingRel,
            action.item.kind.value, refSha, TxState.COPY_STARTED
        )

        val tmpRel = copyItem(srcHandle, action.srcRel, staging, stagingDir, action.item.kind, refSha, action.item.name)
        val finalRel: String
        try {
            val targetRel = freeDest(staging, plannedStagingRel)
            finalRel = staging.renameOrMoveSameVolume(tmpRel, targetRel)
            val stagedSha = Hashing.computeSha256(staging, finalRel, action.item.kind, cancel)
            if (stagedSha != refSha) {
                staging.delete(finalRel)
                throw VerificationFailedException("staging verification failed (hash mismatch)")
            }
        } catch (e: Throwable) {
            staging.delete(tmpRel)
            throw e
        }

        stores[action.srcDiskKey]?.recordTx(
            txId, runId, "park", action.srcDiskKey, action.srcRel, "__staging__", finalRel,
            action.item.kind.value, refSha, TxState.DESTINATION_VERIFIED
        )

        try {
            verifySourceMatchesReference(srcHandle, action.srcRel, action.item, refSha, checkMetadata = true)
        } catch (e: SourceChangedException) {
            if (srcHandle.exists(action.srcRel)) {
                staging.delete(finalRel)
            }
            throw e
        }

        stores[action.srcDiskKey]?.recordTx(
            txId, runId, "park", action.srcDiskKey, action.srcRel, "__staging__", finalRel,
            action.item.kind.value, refSha, TxState.SOURCE_DELETE_STARTED
        )

        val deleted = try {
            srcHandle.delete(action.srcRel)
        } catch (_: Throwable) {
            false
        }
        if (!deleted) {
            val detail = "BOTH_COPIES_RETAINED: verified staged copy at staging:$finalRel, source remains at ${action.srcRel}"
            stores[action.srcDiskKey]?.recordTx(
                txId, runId, "park", action.srcDiskKey, action.srcRel, "__staging__", finalRel,
                action.item.kind.value, refSha, TxState.NEEDS_RECONCILIATION, detail
            )
            result.reconciliationNeeded.add("${action.item.diskName}:${action.srcRel} -> staging:$finalRel ($detail)")
            throw IllegalStateException(detail)
        }

        if (srcParent.isNotEmpty()) touchedDirs.add(action.srcDiskKey to srcParent)
        stores[action.srcDiskKey]?.let { store ->
            store.delete(action.srcRel)
            store.journal("park", action.srcRel, finalRel, refSha, action.size, "done")
            store.recordTx(
                txId, runId, "park", action.srcDiskKey, action.srcRel, "__staging__", finalRel,
                action.item.kind.value, refSha, TxState.INVENTORY_COMMITTED
            )
        }
        logger("Parked ${action.srcRel} on staging at $finalRel")
        return finalRel
    }

    private fun backupToStaging(action: PlannedAction, srcHandle: VolumeHandle, srcRel: String, refSha: String) {
        val staging = stagingHandle ?: throw IllegalStateException("backup requested but no staging disk selected")
        if (!hasSpace(staging, action.size)) {
            throw IllegalStateException("not enough space on the staging disk for the backup copy")
        }
        val srcParent = action.srcRel.substringBeforeLast('/', "")
        val backupDir = listOf("${settings.libraryRoot}-Backup", runId, action.item.diskName, srcParent)
            .filter { it.isNotEmpty() }.joinToString("/")
        val tmpRel = copyItem(srcHandle, srcRel, staging, backupDir, action.item.kind, refSha, action.item.name)
        val targetRel = freeDest(staging, "$backupDir/${action.item.name}")
        val finalRel = staging.renameOrMoveSameVolume(tmpRel, targetRel)
        val stagedSha = Hashing.computeSha256(staging, finalRel, action.item.kind, cancel)
        if (stagedSha != refSha) {
            staging.delete(finalRel)
            throw VerificationFailedException("backup copy on staging failed SHA-256 verification")
        }
    }

    private fun copyItem(
        srcHandle: VolumeHandle,
        srcRel: String,
        dstHandle: VolumeHandle,
        dstDirRel: String,
        kind: ItemKind,
        expectedHash: String,
        displayName: String
    ): String {
        val tempName = "${Scanner.PARTIAL_PREFIX}${UUID.randomUUID().toString().take(8)}-$displayName".take(180)
        val tmpRel = if (dstDirRel.isEmpty()) tempName else "$dstDirRel/$tempName"
        try {
            if (kind == ItemKind.BUNDLE) {
                val srcBeforeHash = Hashing.hashBundle(srcHandle, srcRel, cancel)
                if (srcBeforeHash != expectedHash) {
                    throw SourceChangedException("bundle content differs from approved dry-run SHA-256 reference")
                }
                copyTree(srcHandle, srcRel, dstHandle, tmpRel)
                val actual = Hashing.hashBundle(dstHandle, tmpRel, cancel)
                if (actual != expectedHash) {
                    throw VerificationFailedException("bundle copy does not match approved SHA-256 reference")
                }
                return tmpRel
            } else {
                return copyFile(srcHandle, srcRel, dstHandle, dstDirRel, tempName, expectedHash)
            }
        } catch (e: Throwable) {
            dstHandle.delete(tmpRel)
            throw e
        }
    }

    private fun copyFile(
        srcHandle: VolumeHandle,
        srcRel: String,
        dstHandle: VolumeHandle,
        dstDirRel: String,
        tempName: String,
        expectedHash: String?
    ): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(Hashing.CHUNK_SIZE)
        val display = srcRel.substringAfterLast('/')
        val createdRel = dstHandle.createTempAndWrite(dstDirRel, tempName) { out ->
            srcHandle.openInputStream(srcRel).use { ins ->
                while (true) {
                    cancel.check()
                    val n = ins.read(buf)
                    if (n <= 0) break
                    digest.update(buf, 0, n)
                    out.write(buf, 0, n)
                    advance(n.toLong(), display)
                }
            }
        }
        val sourceHash = "${Hashing.DEFAULT_ALGO}:${Hashing.toHex(digest.digest())}"
        if (expectedHash != null && sourceHash != expectedHash) {
            throw SourceChangedException("content differs from approved dry-run SHA-256 reference")
        }
        val destHash = Hashing.hashFile(dstHandle, createdRel, cancel)
        if (destHash != (expectedHash ?: sourceHash)) {
            throw VerificationFailedException("copy verification failed (hash mismatch)")
        }
        srcHandle.stat(srcRel)?.let { st ->
            dstHandle.setLastModified(createdRel, st.mtimeNs / 1_000_000L)
        }
        return createdRel
    }

    private fun copyTree(srcHandle: VolumeHandle, srcRel: String, dstHandle: VolumeHandle, dstRel: String) {
        dstHandle.createDirectory(dstRel)
        val stack = ArrayDeque<Pair<String, String>>() // (srcDir, dstDir)
        stack.addLast(srcRel to dstRel)
        while (stack.isNotEmpty()) {
            cancel.check()
            val (sDir, dDir) = stack.removeLast()
            for (child in srcHandle.listChildren(sDir)) {
                if (child.isSymlink) continue
                val childDst = "$dDir/${child.name}"
                if (child.isDirectory) {
                    dstHandle.createDirectory(childDst)
                    stack.addLast(child.relPath to childDst)
                } else {
                    copyFile(srcHandle, child.relPath, dstHandle, dDir, child.name, null)
                }
            }
        }
    }

    private fun advance(bytes: Long, name: String) {
        bytesDone += bytes
        val now = System.currentTimeMillis()
        if (now - lastReportMs > 250L) {
            lastReportMs = now
            val frac = minOf(0.99f, bytesDone.toFloat() / bytesTotal.toFloat())
            progress?.invoke(
                frac,
                "Copying $name (${CoreUtils.humanSize(bytesDone)} / ${CoreUtils.humanSize(bytesTotal)})"
            )
        }
    }

    private fun cleanupDirs(plan: Plan) {
        val protected = setOf("", settings.libraryRoot, settings.todeleteRoot, AppConfig.META_DIR_NAME)
        val sorted = touchedDirs.sortedByDescending { it.second.count { ch -> ch == '/' } }
        for ((diskKey, startDir) in sorted) {
            val handle = handles[diskKey] ?: continue
            var current = startDir
            while (current.isNotEmpty() && current !in protected) {
                try {
                    val entries = handle.listChildren(current)
                    if (entries.any { it.name !in JUNK_NAMES }) break
                    for (junk in entries) {
                        handle.delete(junk.relPath)
                    }
                    if (!handle.deleteEmptyDir(current)) break
                } catch (_: Throwable) {
                    break
                }
                current = current.substringBeforeLast('/', "")
            }
        }
    }
}
