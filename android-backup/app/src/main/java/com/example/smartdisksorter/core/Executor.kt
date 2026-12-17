package com.example.smartdisksorter.core

import android.content.Context
import com.example.smartdisksorter.data.MetadataStore
import com.example.smartdisksorter.storage.DiskDetector
import com.example.smartdisksorter.storage.VolumeHandle
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

class SourceChangedException(message: String) : RuntimeException(message)
class VerificationFailedException(message: String) : RuntimeException(message)

class Executor(
    private val context: Context,
    private val detector: DiskDetector,
    private val settings: Settings,
    private val progress: ProgressCallback? = null,
    private val cancel: CancelToken = CancelToken(),
    private val logger: (String) -> Unit = {}
) {
    companion object {
        private val JUNK_NAMES = setOf(".DS_Store", "Thumbs.db", ".localized", "desktop.ini", ".nomedia")
    }

    private val stores = linkedMapOf<String, MetadataStore>()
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
                stores[disk.key] = MetadataStore(context, h, create = true)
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
                store.close()
            }
            stores.clear()
            handles.clear()
        }

        result.durationS = (System.currentTimeMillis() - startedMs) / 1000.0
        progress?.invoke(1f, if (result.cancelled) "Cancelled" else "Sorting complete")
        logger(
            "Execution finished: ${result.done} done, ${result.failed.size} failed, " +
                "${result.skippedChanged.size} changed, ${CoreUtils.humanSize(result.bytesMoved)} moved across disks"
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
            hash = action.item.hash,
            size = action.size,
            result = outcome,
            detail = detail
        )
    }

    private fun verifyUnchanged(action: PlannedAction) {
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

    private fun recordPlaced(action: PlannedAction, finalRel: String, status: RecordStatus) {
        val item = action.item
        val srcStore = stores[action.srcDiskKey]
        if (srcStore != null && (action.srcDiskKey != action.dstDiskKey || finalRel != item.relPath)) {
            srcStore.delete(item.relPath)
        }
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
            hash = item.hash,
            mime = item.analysis?.mime,
            category = action.category,
            targetRel = action.dstRel,
            status = status,
            policyVersion = AppConfig.POLICY_VERSION,
            analysis = item.analysis
        )
    }

    private fun markInPlace(action: PlannedAction, result: ExecutionResult) {
        verifyUnchanged(action)
        recordPlaced(action, action.item.relPath, RecordStatus.PLACED)
        result.markedInPlace++
    }

    private fun localMove(action: PlannedAction, result: ExecutionResult) {
        verifyUnchanged(action)
        val handle = handles.getValue(action.srcDiskKey)
        val srcRel = action.srcRel
        var dstRel = action.dstRel
        if (handle.exists(dstRel) && CoreUtils.casefoldPath(srcRel) != CoreUtils.casefoldPath(dstRel)) {
            dstRel = freeDest(handle, dstRel)
        }
        val finalRel = handle.renameOrMoveSameVolume(srcRel, dstRel)
        val parent = srcRel.substringBeforeLast('/', "")
        if (parent.isNotEmpty()) touchedDirs.add(action.srcDiskKey to parent)
        val status = if (action.action == ActionType.DUPLICATE) RecordStatus.DUPLICATE else RecordStatus.PLACED
        recordPlaced(action, finalRel, status)
        journal(action, "done", finalRel)
        result.done++
        logger("${action.action.label}: $srcRel -> $finalRel")
    }

    private fun hasSpace(handle: VolumeHandle, size: Long): Boolean {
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
                        parked[System.identityHashCode(victim)] = park(victim, staging)
                        continue
                    } catch (e: Throwable) {
                        logger("Could not park ${victim.srcRel} on staging: ${e.message}")
                    }
                }
            }

            for (action in pending) {
                val where = parked[System.identityHashCode(action)]
                if (where != null) result.leftOnStaging.add(where)
                result.failed.add(
                    "${action.item.diskName}:${action.srcRel}" to
                        ("not enough free space on ${action.dstDiskName}" +
                            if (where != null) " (file is safe on staging: $where)" else "")
                )
            }
            break
        }
    }

    private fun crossMove(action: PlannedAction, result: ExecutionResult, parkedStagingRel: String?) {
        val item = action.item
        val srcHandle = if (parkedStagingRel != null) stagingHandle!! else handles.getValue(action.srcDiskKey)
        val srcRel = parkedStagingRel ?: item.relPath
        val dstHandle = handles.getValue(action.dstDiskKey)

        if (parkedStagingRel == null) {
            verifyUnchanged(action)
        }

        val dstParent = action.dstRel.substringBeforeLast('/', "")
        val tmpRel = copyItem(srcHandle, srcRel, dstHandle, dstParent, item.kind, item.hash, item.name)
        val finalRel: String
        try {
            val targetRel = freeDest(dstHandle, action.dstRel)
            finalRel = dstHandle.renameOrMoveSameVolume(tmpRel, targetRel)
        } catch (e: Throwable) {
            dstHandle.delete(tmpRel)
            throw e
        }

        if (settings.backupToStaging && parkedStagingRel == null) {
            try {
                backupToStaging(action, srcHandle, srcRel)
            } catch (e: Throwable) {
                dstHandle.delete(finalRel)
                throw e
            }
        }

        try {
            if (parkedStagingRel == null) verifyUnchanged(action)
            srcHandle.delete(srcRel)
        } catch (e: SourceChangedException) {
            dstHandle.delete(finalRel)
            throw e
        }

        if (parkedStagingRel == null) {
            val parent = item.relPath.substringBeforeLast('/', "")
            if (parent.isNotEmpty()) touchedDirs.add(action.srcDiskKey to parent)
        }
        recordPlaced(action, finalRel, RecordStatus.PLACED)
        journal(action, "done", finalRel)
        result.done++
        result.bytesMoved += item.size
        logger("Moved ${item.diskName}:${action.srcRel} -> ${action.dstDiskName}:$finalRel (${CoreUtils.humanSize(item.size)})")
    }

    private fun park(action: PlannedAction, staging: VolumeHandle): String {
        verifyUnchanged(action)
        val srcHandle = handles.getValue(action.srcDiskKey)
        val srcParent = action.srcRel.substringBeforeLast('/', "")
        val stagingDir = listOf(".sds-staging", runId, action.item.diskName, srcParent)
            .filter { it.isNotEmpty() }.joinToString("/")
        val tmpRel = copyItem(srcHandle, action.srcRel, staging, stagingDir, action.item.kind, action.item.hash, action.item.name)
        val targetRel = freeDest(staging, "$stagingDir/${action.item.name}")
        val finalRel = staging.renameOrMoveSameVolume(tmpRel, targetRel)
        verifyUnchanged(action)
        srcHandle.delete(action.srcRel)
        if (srcParent.isNotEmpty()) touchedDirs.add(action.srcDiskKey to srcParent)
        stores[action.srcDiskKey]?.let { store ->
            store.delete(action.srcRel)
            store.journal("park", action.srcRel, finalRel, action.item.hash, action.size, "done")
        }
        logger("Parked ${action.srcRel} on staging at $finalRel")
        return finalRel
    }

    private fun backupToStaging(action: PlannedAction, srcHandle: VolumeHandle, srcRel: String) {
        val staging = stagingHandle ?: throw IllegalStateException("backup requested but no staging disk selected")
        if (!hasSpace(staging, action.size)) {
            throw IllegalStateException("not enough space on the staging disk for the backup copy")
        }
        val srcParent = action.srcRel.substringBeforeLast('/', "")
        val backupDir = listOf("${settings.libraryRoot}-Backup", runId, action.item.diskName, srcParent)
            .filter { it.isNotEmpty() }.joinToString("/")
        val tmpRel = copyItem(srcHandle, srcRel, staging, backupDir, action.item.kind, action.item.hash, action.item.name)
        val targetRel = freeDest(staging, "$backupDir/${action.item.name}")
        staging.renameOrMoveSameVolume(tmpRel, targetRel)
    }

    private fun copyItem(
        srcHandle: VolumeHandle,
        srcRel: String,
        dstHandle: VolumeHandle,
        dstDirRel: String,
        kind: ItemKind,
        expectedHash: String?,
        displayName: String
    ): String {
        val tempName = "${Scanner.PARTIAL_PREFIX}${UUID.randomUUID().toString().take(8)}-$displayName".take(180)
        val tmpRel = if (dstDirRel.isEmpty()) tempName else "$dstDirRel/$tempName"
        try {
            if (kind == ItemKind.BUNDLE) {
                copyTree(srcHandle, srcRel, dstHandle, tmpRel)
                if (expectedHash != null) {
                    val actual = Hashing.hashBundle(dstHandle, tmpRel, cancel)
                    if (actual != expectedHash) {
                        throw VerificationFailedException("bundle copy does not match the analyzed source")
                    }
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
            throw SourceChangedException("content differs from the dry run")
        }
        val destHash = Hashing.hashFile(dstHandle, createdRel, cancel)
        if (destHash != sourceHash) {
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
