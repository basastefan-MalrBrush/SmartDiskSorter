package com.example.smartdisksorter

import com.example.smartdisksorter.core.ActionType
import com.example.smartdisksorter.core.DiskInfo
import com.example.smartdisksorter.core.Executor
import com.example.smartdisksorter.core.FileAnalysis
import com.example.smartdisksorter.core.Hashing
import com.example.smartdisksorter.core.HistoryEntry
import com.example.smartdisksorter.core.InventoryRecord
import com.example.smartdisksorter.core.ItemKind
import com.example.smartdisksorter.core.Plan
import com.example.smartdisksorter.core.Planner
import com.example.smartdisksorter.core.RecordStatus
import com.example.smartdisksorter.core.Settings
import com.example.smartdisksorter.core.TransactionRecord
import com.example.smartdisksorter.core.TxState
import com.example.smartdisksorter.data.InventoryStore
import com.example.smartdisksorter.storage.FileVolumeHandle
import com.example.smartdisksorter.storage.PartialDeleteException
import com.example.smartdisksorter.storage.VolumeEntry
import com.example.smartdisksorter.storage.VolumeHandle
import com.example.smartdisksorter.storage.VolumeProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.InputStream
import java.io.OutputStream

class DataSafetyAndSafTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class InMemoryStore : InventoryStore {
        val records = linkedMapOf<String, InventoryRecord>()
        val transactions = linkedMapOf<String, TransactionRecord>()
        val history = mutableListOf<HistoryEntry>()
        var policy: String? = null
        var diskUuid: String = "test-disk-uuid"
        var syncErrorToReturn: String? = null

        override fun diskId(): String = diskUuid
        override fun readPolicyVersion(): String? = policy
        override fun writePolicyVersion(version: String) { policy = version }
        override fun get(relPath: String): InventoryRecord? = records[relPath]
        override fun allRecords(): Map<String, InventoryRecord> = records.toMap()
        override fun iterRecords(search: String, limit: Int): List<InventoryRecord> = records.values.toList()
        override fun historyRecords(limit: Int): List<HistoryEntry> = history.toList()
        override fun count(): Int = records.size

        override fun upsert(
            relPath: String,
            kind: String,
            size: Long,
            mtimeNs: Long,
            hash: String?,
            mime: String?,
            category: String?,
            targetRel: String?,
            status: RecordStatus,
            policyVersion: String?,
            analysis: FileAnalysis?,
            refSha256: String?
        ) {
            records[relPath] = InventoryRecord(
                relPath = relPath,
                kind = kind,
                size = size,
                mtimeNs = mtimeNs,
                hash = hash,
                refSha256 = refSha256,
                mime = mime,
                category = category,
                targetRel = targetRel,
                status = status.value,
                policyVersion = policyVersion,
                analysisJson = null,
                lastProcessedSec = 0.0
            )
        }

        override fun delete(relPath: String) {
            records.remove(relPath)
        }

        override fun deletePrefix(relDir: String) {
            val prefix = relDir.trimEnd('/') + "/"
            records.keys.removeIf { it == relDir || it.startsWith(prefix) }
        }

        override fun journal(action: String, src: String?, dst: String?, hash: String?, size: Long?, result: String, detail: String) {
            history.add(HistoryEntry(history.size + 1L, 0.0, action, src, dst, hash, size, result, detail))
        }

        override fun recordTx(
            txId: String,
            runId: String,
            action: String,
            srcDiskKey: String,
            srcRel: String,
            dstDiskKey: String,
            dstRel: String,
            itemKind: String,
            refSha256: String?,
            state: TxState,
            detail: String
        ) {
            transactions[txId] = TransactionRecord(
                txId = txId,
                runId = runId,
                action = action,
                srcDiskKey = srcDiskKey,
                srcRel = srcRel,
                dstDiskKey = dstDiskKey,
                dstRel = dstRel,
                itemKind = itemKind,
                refSha256 = refSha256,
                state = state.value,
                detail = detail,
                updatedAtSec = 0.0
            )
        }

        override fun listOpenTransactions(): List<TransactionRecord> =
            transactions.values.filter { it.state != TxState.INVENTORY_COMMITTED.value }

        override fun commit() {}
        override fun closeAndSync(): String? = syncErrorToReturn
        override fun close() { closeAndSync() }
    }

    private class DelegatingVolume(
        private val inner: VolumeHandle,
        private val onDelete: ((String, () -> Boolean) -> Boolean)? = null,
        private val onOpenInput: ((String) -> InputStream)? = null,
        private val onWriteCorrupt: ((String, ByteArray) -> ByteArray)? = null,
        private val fakeFreeBytes: Long? = null
    ) : VolumeHandle by inner {
        override fun freeBytes(): Long = fakeFreeBytes ?: inner.freeBytes()

        override fun delete(relPath: String): Boolean {
            return if (onDelete != null) {
                onDelete.invoke(relPath) { inner.delete(relPath) }
            } else {
                inner.delete(relPath)
            }
        }

        override fun openInputStream(relPath: String): InputStream {
            return onOpenInput?.invoke(relPath) ?: inner.openInputStream(relPath)
        }

        override fun createTempAndWrite(dstDirRel: String, tempName: String, writer: (OutputStream) -> Unit): String {
            if (onWriteCorrupt == null) {
                return inner.createTempAndWrite(dstDirRel, tempName, writer)
            }
            val baos = java.io.ByteArrayOutputStream()
            writer(baos)
            val mutated = onWriteCorrupt.invoke(tempName, baos.toByteArray())
            return inner.createTempAndWrite(dstDirRel, tempName) { out -> out.write(mutated) }
        }
    }

    private class MapVolumeProvider(
        private val handles: Map<String, VolumeHandle>,
        private val disks: Map<String, DiskInfo>
    ) : VolumeProvider {
        override fun openHandle(disk: DiskInfo): VolumeHandle = handles.getValue(disk.key)
        override fun refresh(disk: DiskInfo): DiskInfo = disks[disk.key] ?: disk
    }

    private fun makeDisk(key: String, name: String, dir: File, total: Long, free: Long, capacityUnknown: Boolean = false): DiskInfo =
        DiskInfo(
            key = key,
            name = name,
            mountLabel = dir.absolutePath,
            total = total,
            used = (total - free).coerceAtLeast(0L),
            free = free,
            fsType = "EXT4",
            isInternal = false,
            isRemovable = true,
            isWritable = true,
            filePath = dir.absolutePath,
            capacityUnknown = capacityUnknown
        )

    @Test
    fun bundleHashIsDeterministicAcrossContentAndOrder() {
        val dir1 = tempFolder.newFolder("b1")
        val dir2 = tempFolder.newFolder("b2")
        File(dir1, "Proj.xcodeproj/sub").mkdirs()
        File(dir1, "Proj.xcodeproj/project.pbxproj").writeText("pbx-content")
        File(dir1, "Proj.xcodeproj/sub/data.json").writeText("{\"k\":1}")

        File(dir2, "Proj.xcodeproj/sub").mkdirs()
        File(dir2, "Proj.xcodeproj/sub/data.json").writeText("{\"k\":1}")
        File(dir2, "Proj.xcodeproj/project.pbxproj").writeText("pbx-content")

        val d1 = makeDisk("d1", "Disk1", dir1, 1_000_000L, 900_000L)
        val d2 = makeDisk("d2", "Disk2", dir2, 1_000_000L, 900_000L)
        val h1 = Hashing.hashBundle(FileVolumeHandle(d1, dir1), "Proj.xcodeproj")
        val h2 = Hashing.hashBundle(FileVolumeHandle(d2, dir2), "Proj.xcodeproj")
        assertTrue(h1.startsWith("bundle-sha256:"))
        assertEquals(h1, h2)

        File(dir2, "Proj.xcodeproj/sub/data.json").writeText("{\"k\":2}")
        val h3 = Hashing.hashBundle(FileVolumeHandle(d2, dir2), "Proj.xcodeproj")
        assertFalse(h1 == h3)
    }

    @Test
    fun plannerLocksRefSha256AndSurfacesOpenTransactionsAndSafWarnings() {
        val srcDir = tempFolder.newFolder("src_plan")
        val dstDir = tempFolder.newFolder("dst_plan")
        File(srcDir, "huge_photo.jpg").writeBytes(ByteArray(4096) { 0x41 })
        File(dstDir, "note.txt").writeText("tiny")

        val srcDisk = makeDisk("src", "SmallUSB", srcDir, 100_000L, 90_000L, capacityUnknown = true)
            .copy(capabilityWarning = "SAF provider may restrict: move")
        val dstDisk = makeDisk("dst", "BigSSD", dstDir, 10_000_000L, 9_000_000L)

        val srcHandle = FileVolumeHandle(srcDisk, srcDir)
        val dstHandle = FileVolumeHandle(dstDisk, dstDir)
        val stores = mapOf(
            "src" to InMemoryStore().apply {
                transactions["open1"] = TransactionRecord(
                    "open1", "r1", "move_cross_disk", "src", "old.jpg", "dst", "SmartSorted/old.jpg",
                    "file", "sha256:abc", TxState.SOURCE_DELETE_STARTED.value, "interrupted", 1.0
                )
            },
            "dst" to InMemoryStore()
        )
        val provider = MapVolumeProvider(
            handles = mapOf("src" to srcHandle, "dst" to dstHandle),
            disks = mapOf("src" to srcDisk, "dst" to dstDisk)
        )
        val settings = Settings(reserveFraction = 0.01, reserveMinBytes = 0L, execMarginBytes = 0L)
        val planner = Planner(
            detector = provider,
            settings = settings,
            storeFactory = { h, _ -> stores.getValue(h.disk.key) }
        )

        val plan = planner.plan(listOf(srcDisk, dstDisk), staging = null, refreshUsage = false)
        assertTrue(plan.warnings.any { it.contains("exact storage capacity unavailable") })
        assertTrue(plan.warnings.any { it.contains("SAF provider may restrict") })
        assertTrue(plan.warnings.any { it.contains("unresolved transaction (SOURCE_DELETE_STARTED)") })

        val moving = plan.actions.filter { it.action != ActionType.IN_PLACE }
        assertFalse(moving.isEmpty())
        assertTrue(moving.all { Hashing.isSha256Digest(it.item.refSha256) })
    }

    @Test
    fun silentTamperingWithSameSizeAndMtimeAbortsMoveAndPreservesSource() {
        val srcDir = tempFolder.newFolder("src_tamper")
        val dstDir = tempFolder.newFolder("dst_tamper")
        val file = File(srcDir, "movie.mp4")
        val payloadA = ByteArray(100_000) { 0x11 }
        file.writeBytes(payloadA)
        val fixedTime = 1_700_000_000_000L
        file.setLastModified(fixedTime)

        val srcDisk = makeDisk("src", "SmallUSB", srcDir, 1_000_000L, 800_000L)
        val dstDisk = makeDisk("dst", "BigSSD", dstDir, 100_000_000L, 90_000_000L)
        val srcHandle = DelegatingVolume(FileVolumeHandle(srcDisk, srcDir), fakeFreeBytes = 800_000L)
        val dstHandle = DelegatingVolume(FileVolumeHandle(dstDisk, dstDir), fakeFreeBytes = 90_000_000L)

        val stores = mapOf("src" to InMemoryStore(), "dst" to InMemoryStore())
        val provider = MapVolumeProvider(
            handles = mapOf("src" to srcHandle, "dst" to dstHandle),
            disks = mapOf("src" to srcDisk, "dst" to dstDisk)
        )
        val settings = Settings(reserveFraction = 0.01, reserveMinBytes = 0L, execMarginBytes = 0L)
        val planner = Planner(detector = provider, settings = settings) { h, create ->
            if (create) h.createDirectory(com.example.smartdisksorter.core.AppConfig.META_DIR_NAME)
            stores.getValue(h.disk.key)
        }
        val plan = planner.plan(listOf(srcDisk, dstDisk), staging = null, refreshUsage = false)
        assertEquals(1, plan.actionsOf(ActionType.MOVE_CROSS_DISK).size)

        // Mutate content with IDENTICAL size and mtime after dry run
        val payloadB = ByteArray(100_000) { 0x22 }
        file.writeBytes(payloadB)
        file.setLastModified(fixedTime)

        val executor = Executor(detector = provider, settings = settings) { h, create ->
            if (create) h.createDirectory(com.example.smartdisksorter.core.AppConfig.META_DIR_NAME)
            stores.getValue(h.disk.key)
        }
        val res = executor.execute(plan)

        assertEquals(0, res.done)
        assertEquals(1, res.skippedChanged.size)
        assertTrue(file.exists())
        assertEquals(0x22.toByte(), file.readBytes()[0])
        assertEquals(0, File(dstDir, "SmartSorted").walkTopDown().count { it.isFile })
    }

    @Test
    fun destinationCorruptionCleansTempAndNeverDeletesSource() {
        val srcDir = tempFolder.newFolder("src_corrupt")
        val dstDir = tempFolder.newFolder("dst_corrupt")
        val file = File(srcDir, "large_archive.zip")
        file.writeBytes(ByteArray(200_000) { 0x33 })

        val srcDisk = makeDisk("src", "SmallUSB", srcDir, 1_000_000L, 700_000L)
        val dstDisk = makeDisk("dst", "BigSSD", dstDir, 100_000_000L, 90_000_000L)
        val srcHandle = DelegatingVolume(FileVolumeHandle(srcDisk, srcDir), fakeFreeBytes = 700_000L)
        val dstHandle = DelegatingVolume(
            inner = FileVolumeHandle(dstDisk, dstDir),
            fakeFreeBytes = 90_000_000L,
            onWriteCorrupt = { _, bytes ->
                bytes.clone().also { if (it.isNotEmpty()) it[0] = (it[0].toInt() xor 0xFF).toByte() }
            }
        )

        val stores = mapOf("src" to InMemoryStore(), "dst" to InMemoryStore())
        val provider = MapVolumeProvider(
            handles = mapOf("src" to srcHandle, "dst" to dstHandle),
            disks = mapOf("src" to srcDisk, "dst" to dstDisk)
        )
        val settings = Settings(reserveFraction = 0.01, reserveMinBytes = 0L, execMarginBytes = 0L)
        val plan = Planner(detector = provider, settings = settings) { h, create ->
            if (create) h.createDirectory(com.example.smartdisksorter.core.AppConfig.META_DIR_NAME)
            stores.getValue(h.disk.key)
        }
            .plan(listOf(srcDisk, dstDisk), staging = null, refreshUsage = false)
        assertEquals(1, plan.actionsOf(ActionType.MOVE_CROSS_DISK).size)

        val res = Executor(detector = provider, settings = settings) { h, create ->
            if (create) h.createDirectory(com.example.smartdisksorter.core.AppConfig.META_DIR_NAME)
            stores.getValue(h.disk.key)
        }
            .execute(plan)

        assertEquals(0, res.done)
        assertEquals(1, res.failed.size)
        assertTrue(file.exists())
        assertEquals(0x33.toByte(), file.readBytes()[0])
        assertEquals(0, dstDir.walkTopDown().count { it.isFile })
    }

    @Test
    fun sourceDeleteFailurePreservesVerifiedDestinationAndRecordsReconciliation() {
        val srcDir = tempFolder.newFolder("src_del_fail")
        val dstDir = tempFolder.newFolder("dst_del_fail")
        val payload = ByteArray(150_000) { 0x55 }
        val srcFile = File(srcDir, "video.mov")
        srcFile.writeBytes(payload)

        val srcDisk = makeDisk("src", "SmallUSB", srcDir, 1_000_000L, 700_000L)
        val dstDisk = makeDisk("dst", "BigSSD", dstDir, 100_000_000L, 90_000_000L)
        val srcHandle = DelegatingVolume(
            inner = FileVolumeHandle(srcDisk, srcDir),
            fakeFreeBytes = 700_000L,
            onDelete = { rel, defaultDel ->
                if (rel == "video.mov") false else defaultDel()
            }
        )
        val dstHandle = DelegatingVolume(FileVolumeHandle(dstDisk, dstDir), fakeFreeBytes = 90_000_000L)

        val stores = mapOf("src" to InMemoryStore(), "dst" to InMemoryStore())
        val provider = MapVolumeProvider(
            handles = mapOf("src" to srcHandle, "dst" to dstHandle),
            disks = mapOf("src" to srcDisk, "dst" to dstDisk)
        )
        val settings = Settings(reserveFraction = 0.01, reserveMinBytes = 0L, execMarginBytes = 0L)
        val plan = Planner(detector = provider, settings = settings) { h, create ->
            if (create) h.createDirectory(com.example.smartdisksorter.core.AppConfig.META_DIR_NAME)
            stores.getValue(h.disk.key)
        }
            .plan(listOf(srcDisk, dstDisk), staging = null, refreshUsage = false)
        val move = plan.actionsOf(ActionType.MOVE_CROSS_DISK).single()
        val expectedRef = move.item.refSha256
        assertNotNull(expectedRef)

        val res = Executor(detector = provider, settings = settings) { h, create ->
            if (create) h.createDirectory(com.example.smartdisksorter.core.AppConfig.META_DIR_NAME)
            stores.getValue(h.disk.key)
        }
            .execute(plan)

        // Verified destination MUST stay intact even though source deletion failed
        val dstFile = File(dstDir, move.dstRel)
        assertTrue("Verified destination must be preserved", dstFile.exists())
        assertEquals(expectedRef, Hashing.hashFile(dstHandle, move.dstRel))
        assertTrue("Original source still exists", srcFile.exists())
        assertFalse(res.reconciliationNeeded.isEmpty())
        assertTrue(res.reconciliationNeeded.first().contains("BOTH_COPIES_RETAINED"))

        val openTxs = stores.getValue("dst").listOpenTransactions()
        assertEquals(1, openTxs.size)
        assertEquals(TxState.NEEDS_RECONCILIATION.value, openTxs[0].state)
        assertNotNull(stores.getValue("dst").get(move.dstRel))
    }

    @Test
    fun missingRefSha256IsRejectedByExecutor() {
        val srcDir = tempFolder.newFolder("src_noref")
        val dstDir = tempFolder.newFolder("dst_noref")
        File(srcDir, "doc.pdf").writeText("%PDF-1.7 test")

        val srcDisk = makeDisk("src", "SmallUSB", srcDir, 1_000_000L, 900_000L)
        val dstDisk = makeDisk("dst", "BigSSD", dstDir, 100_000_000L, 90_000_000L)
        val srcHandle = DelegatingVolume(FileVolumeHandle(srcDisk, srcDir), fakeFreeBytes = 900_000L)
        val dstHandle = DelegatingVolume(FileVolumeHandle(dstDisk, dstDir), fakeFreeBytes = 90_000_000L)

        val stores = mapOf("src" to InMemoryStore(), "dst" to InMemoryStore())
        val provider = MapVolumeProvider(
            handles = mapOf("src" to srcHandle, "dst" to dstHandle),
            disks = mapOf("src" to srcDisk, "dst" to dstDisk)
        )
        val settings = Settings(reserveFraction = 0.01, reserveMinBytes = 0L, execMarginBytes = 0L)
        val plan = Planner(detector = provider, settings = settings) { h, create ->
            if (create) h.createDirectory(com.example.smartdisksorter.core.AppConfig.META_DIR_NAME)
            stores.getValue(h.disk.key)
        }
            .plan(listOf(srcDisk, dstDisk), staging = null, refreshUsage = false)
        plan.actions.forEach { it.item.refSha256 = null }

        val res = Executor(detector = provider, settings = settings) { h, create ->
            if (create) h.createDirectory(com.example.smartdisksorter.core.AppConfig.META_DIR_NAME)
            stores.getValue(h.disk.key)
        }
            .execute(plan)

        assertTrue(res.failed.any { it.second.contains("SHA-256 reference") })
        assertTrue(File(srcDir, "doc.pdf").exists())
    }

    @Test
    fun capacityUnknownDiskBlocksBlindCrossDiskOverflow() {
        val srcDir = tempFolder.newFolder("src_unk")
        val dstDir = tempFolder.newFolder("dst_unk")
        File(srcDir, "big.bin").writeBytes(ByteArray(50_000) { 0x09 })

        val srcDisk = makeDisk("src", "Source", srcDir, 1_000_000L, 900_000L)
        val dstDisk = makeDisk("dst", "UnknownCapUSB", dstDir, 0L, 0L, capacityUnknown = true)
        val srcHandle = DelegatingVolume(FileVolumeHandle(srcDisk, srcDir), fakeFreeBytes = 900_000L)
        val dstHandle = DelegatingVolume(FileVolumeHandle(dstDisk, dstDir), fakeFreeBytes = 0L)
        val stores = mapOf("src" to InMemoryStore(), "dst" to InMemoryStore())
        val provider = MapVolumeProvider(
            handles = mapOf("src" to srcHandle, "dst" to dstHandle),
            disks = mapOf("src" to srcDisk, "dst" to dstDisk)
        )
        val settings = Settings(reserveFraction = 0.0, reserveMinBytes = 0L, execMarginBytes = 0L)

        // Force a cross-disk action directly onto the capacityUnknown disk
        val item = com.example.smartdisksorter.core.ScannedItem(
            diskKey = "src",
            diskName = "Source",
            relPath = "big.bin",
            kind = ItemKind.FILE,
            size = 50_000L,
            mtimeNs = File(srcDir, "big.bin").lastModified() * 1_000_000L,
            refSha256 = Hashing.hashFile(srcHandle, "big.bin")
        )
        val plan = Plan(
            disks = listOf(srcDisk, dstDisk),
            staging = null,
            actions = mutableListOf(
                com.example.smartdisksorter.core.PlannedAction(
                    ActionType.MOVE_CROSS_DISK, item, "dst", "UnknownCapUSB", "SmartSorted/Other/big.bin", "Other", "test"
                )
            )
        )
        srcHandle.createDirectory(com.example.smartdisksorter.core.AppConfig.META_DIR_NAME)
        dstHandle.createDirectory(com.example.smartdisksorter.core.AppConfig.META_DIR_NAME)
        val res = Executor(detector = provider, settings = settings) { h, _ -> stores.getValue(h.disk.key) }
            .execute(plan)

        assertEquals(0, res.done)
        assertTrue(res.failed.any { it.second.contains("capacity unavailable via SAF") })
        assertTrue(File(srcDir, "big.bin").exists())
    }

    @Test
    fun safMirrorSyncErrorIsSurfaced() {
        val srcDir = tempFolder.newFolder("src_sync")
        File(srcDir, "a.txt").writeText("hello")
        val srcDisk = makeDisk("src", "SafDrive", srcDir, 1_000_000L, 900_000L)
        val srcHandle = FileVolumeHandle(srcDisk, srcDir)
        val store = InMemoryStore().apply {
            syncErrorToReturn = "SAF provider rejected inventory DB mirror write"
        }
        val provider = MapVolumeProvider(
            handles = mapOf("src" to srcHandle),
            disks = mapOf("src" to srcDisk)
        )
        val plan = Planner(detector = provider, settings = Settings()) { _, _ -> store }
            .plan(listOf(srcDisk), staging = null, refreshUsage = false)
        assertTrue(plan.warnings.any { it.contains("SAF provider rejected inventory DB mirror write") })
    }
}
