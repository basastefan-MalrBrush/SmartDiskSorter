package com.example.smartdisksorter.core

import android.content.Context
import com.example.smartdisksorter.analysis.Classifier
import com.example.smartdisksorter.analysis.FileAnalyzer
import com.example.smartdisksorter.analysis.FileTypes
import com.example.smartdisksorter.data.InventoryStore
import com.example.smartdisksorter.data.MetadataStore
import com.example.smartdisksorter.storage.VolumeHandle
import com.example.smartdisksorter.storage.VolumeProvider
import java.util.Locale

class Planner(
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
        private val STRICT_SIDECARS = setOf("xmp", "aae", "thm", "lrv", "lrf", "dop", "pp3", "cos", "on1")
        private val SIDECAR_PRIMARY_CATEGORIES = setOf("Photo", "Video", "Audio", "Music")
        private val LIBRARY_WORDS = setOf(
            "projects", "screenshots", "undated", "unsorted", "recordings", "snippets", "catalogs",
            "screen recordings", "subtitles", "packages", "bundles", "disk images", "installers",
            "software", "libraries", "applications", "photo", "video", "audio", "music", "documents",
            "books", "archives", "code", "design", "3d", "fonts", "data", "other", "spreadsheets",
            "presentations", "pdf", "word", "text", "duplicates"
        )
    }

    private val analyzer = FileAnalyzer(
        settings,
        extraGeneric = LIBRARY_WORDS + setOf(
            settings.libraryRoot.lowercase(Locale.ROOT),
            settings.todeleteRoot.lowercase(Locale.ROOT)
        )
    )
    private val classifier = Classifier(settings)

    fun plan(inputDisks: List<DiskInfo>, staging: DiskInfo?, refreshUsage: Boolean = true): Plan {
        val startedMs = System.currentTimeMillis()
        var disks = inputDisks.filter { staging == null || it.key != staging.key }
        if (refreshUsage) {
            disks = disks.map { detector.refresh(it) }
        }
        require(disks.isNotEmpty()) { "Select at least one disk to sort." }

        val plan = Plan(disks = disks, staging = staging)
        for (d in disks) {
            plan.projections[d.key] = DiskProjection(d)
            if (d.capacityUnknown) {
                plan.warnings.add("${d.name}: exact storage capacity unavailable via SAF; cross-disk free-space allocation may be limited.")
            }
            if (!d.capabilityWarning.isNullOrBlank()) {
                plan.warnings.add("${d.name}: ${d.capabilityWarning}")
            }
        }
        val handles = disks.associate { it.key to detector.openHandle(it) }

        try {
            val (items, placedHashes, placedSizes) = collect(plan, handles)
            linkSidecars(items, plan)
            val duplicates = findDuplicates(items, placedHashes, disks.associateBy { it.key })
            classify(items)
            val targets = allocateDisks(items, duplicates, placedSizes, plan)
            buildActions(items, duplicates, targets, plan, handles)
        } catch (_: OperationCancelled) {
            plan.cancelled = true
            plan.actions.clear()
            logger("Dry run cancelled by user")
        }

        plan.durationS = (System.currentTimeMillis() - startedMs) / 1000.0
        progress?.invoke(1f, if (plan.cancelled) "Dry run cancelled" else "Dry run complete")
        return plan
    }

    private data class CollectResult(
        val items: MutableList<ScannedItem>,
        val placedHashes: Map<String, Pair<String, String>>, // hash -> (diskName, relPath)
        val placedSizes: List<Long>
    )

    private data class DiskFound(
        val disk: DiskInfo,
        val found: List<ScannedItem>,
        val records: Map<String, InventoryRecord>,
        val policyChanged: Boolean
    )

    private fun collect(plan: Plan, handles: Map<String, VolumeHandle>): CollectResult {
        val items = mutableListOf<ScannedItem>()
        val placedHashes = mutableMapOf<String, Pair<String, String>>()
        val placedSizes = mutableListOf<Long>()
        val scanner = Scanner(settings, progress, cancel)

        val perDisk = mutableListOf<DiskFound>()
        for (disk in plan.disks) {
            cancel.check()
            progress?.invoke(null, "Scanning ${disk.name}...")
            val handle = handles.getValue(disk.key)

            val records: Map<String, InventoryRecord>
            val policyChanged: Boolean
            val openTxs: List<TransactionRecord>
            val store = storeFactory(handle, true)
            var syncErr: String? = null
            try {
                store.diskId()
                val storedPolicy = store.readPolicyVersion()
                policyChanged = storedPolicy != null && storedPolicy != AppConfig.POLICY_VERSION
                if (policyChanged) plan.policyChanged.add(disk.name)
                records = store.allRecords()
                openTxs = store.listOpenTransactions()
            } finally {
                syncErr = store.closeAndSync()
            }
            if (syncErr != null) {
                plan.warnings.add("${disk.name}: $syncErr")
            }
            for (tx in openTxs) {
                plan.warnings.add(
                    "${disk.name}: unresolved transaction (${tx.state}) for '${tx.srcRel}' -> '${tx.dstRel}'. " +
                        "Inspect both locations before re-running."
                )
            }

            val found = mutableListOf<ScannedItem>()
            val seen = mutableSetOf<String>()
            for (event in scanner.scan(handle)) {
                cancel.check()
                when (event) {
                    is ScanEvent.Skipped -> plan.skipped.add(event.entry)
                    is ScanEvent.Item -> {
                        val entry = event.item
                        seen.add(entry.relPath)
                        val rec = records[entry.relPath]
                        val unchanged = rec != null &&
                            rec.size == entry.size &&
                            rec.mtimeNs == entry.mtimeNs &&
                            rec.kind == entry.kind.value
                        if (unchanged && rec != null) {
                            entry.previousStatus = rec.status
                            if (rec.status == RecordStatus.PLACED.value &&
                                !policyChanged &&
                                !settings.verifyHashes
                            ) {
                                plan.skipped.add(
                                    SkippedEntry(disk.key, disk.name, entry.relPath, "already processed (unchanged)", entry.size)
                                )
                                rec.hash?.let { h ->
                                    placedHashes.putIfAbsent(h, disk.name to entry.relPath)
                                }
                                placedSizes.add(entry.size)
                                continue
                            }
                        }
                        found.add(entry)
                    }
                }
            }
            perDisk.add(DiskFound(disk, found, records, policyChanged))
            purgeStale(disk, handle, records, seen, plan)
        }

        val totalBytes = perDisk.sumOf { df -> df.found.sumOf { it.size } }.coerceAtLeast(1L)
        var doneBytes = 0L

        for ((disk, found, records, _) in perDisk) {
            val handle = handles.getValue(disk.key)
            val store = storeFactory(handle, true)
            var syncErr: String? = null
            try {
                for (item in found) {
                    cancel.check()
                    val frac = minOf(0.95f, doneBytes.toFloat() / totalBytes.toFloat())
                    progress?.invoke(frac, "Analyzing ${disk.name}: ${item.relPath.takeLast(55)}")
                    doneBytes += item.size
                    val rec = records[item.relPath]
                    val ok = try {
                        hashAndAnalyze(handle, item, rec)
                    } catch (e: OperationCancelled) {
                        throw e
                    } catch (_: SecurityException) {
                        plan.skipped.add(SkippedEntry(disk.key, disk.name, item.relPath, "permission denied", item.size))
                        continue
                    } catch (e: Throwable) {
                        plan.skipped.add(
                            SkippedEntry(disk.key, disk.name, item.relPath, "cannot read: ${e.message ?: "error"}", item.size)
                        )
                        continue
                    }

                    if (!ok) {
                        plan.skipped.add(
                            SkippedEntry(disk.key, disk.name, item.relPath, "already processed (hash verified)", item.size)
                        )
                        item.hash?.let { h -> placedHashes.putIfAbsent(h, disk.name to item.relPath) }
                        placedSizes.add(item.size)
                        continue
                    }

                    val status = item.previousStatus?.let { RecordStatus.fromValue(it) } ?: RecordStatus.ANALYZED
                    if (!item.fromCache) {
                        saveAnalysis(store, item, status, if (item.previousStatus != null) rec else null)
                    }
                    items.add(item)
                    val a = item.analysis
                    if (a != null && a.typeMismatch) {
                        plan.warnings.add(
                            "${disk.name}:${item.relPath} - extension '.${a.extension}' " +
                                "but content is ${a.detectedType}; sorted by real type"
                        )
                    }
                }
            } finally {
                syncErr = store.closeAndSync()
            }
            if (syncErr != null) {
                plan.warnings.add("${disk.name}: $syncErr")
            }
        }
        return CollectResult(items, placedHashes, placedSizes)
    }

    private fun hashAndAnalyze(handle: VolumeHandle, item: ScannedItem, rec: InventoryRecord?): Boolean {
        val unchanged = item.previousStatus != null && rec != null
        val hashOk = unchanged && rec?.hash != null &&
            rec.hash.substringBefore(':').removePrefix("bundle-") == Hashing.DEFAULT_ALGO
        val cached = if (unchanged && rec != null) MetadataStore.decodeAnalysis(rec.analysisJson) else null
        var analysisOk = hashOk && cached != null && cached.analyzerVersion == AppConfig.ANALYZER_VERSION

        if (hashOk && !settings.verifyHashes) {
            item.hash = rec!!.hash
            item.refSha256 = rec.refSha256?.takeIf { Hashing.isSha256Digest(it) }
                ?: rec.hash?.takeIf { Hashing.isSha256Digest(it) }
        } else {
            val digest = Hashing.computeSha256(handle, item.relPath, item.kind, cancel)
            item.hash = digest
            item.refSha256 = digest
            if (settings.verifyHashes && unchanged && rec != null && rec.hash != item.hash) {
                analysisOk = false
            }
            if (settings.verifyHashes && unchanged && rec != null &&
                rec.status == RecordStatus.PLACED.value &&
                rec.hash == item.hash &&
                rec.policyVersion == AppConfig.POLICY_VERSION
            ) {
                return false
            }
        }

        if (analysisOk && cached != null) {
            item.analysis = cached
            item.fromCache = true
        } else {
            item.analysis = analyzer.analyze(handle, item)
        }
        return true
    }

    private fun saveAnalysis(store: InventoryStore, item: ScannedItem, status: RecordStatus, previous: InventoryRecord?) {
        val analysis = item.analysis ?: return
        store.upsert(
            relPath = item.relPath,
            kind = item.kind.value,
            size = item.size,
            mtimeNs = item.mtimeNs,
            hash = item.hash,
            mime = analysis.mime,
            category = previous?.category,
            targetRel = previous?.targetRel,
            status = status,
            policyVersion = previous?.policyVersion,
            analysis = analysis,
            refSha256 = item.refSha256
        )
    }

    private fun purgeStale(
        disk: DiskInfo,
        handle: VolumeHandle,
        records: Map<String, InventoryRecord>,
        seen: Set<String>,
        plan: Plan
    ) {
        val stale = records.keys.filter { it !in seen && !handle.exists(it) }
        if (stale.isEmpty()) return
        val store = storeFactory(handle, true)
        val syncErr = try {
            for (rel in stale) store.delete(rel)
            null
        } finally {
            store.closeAndSync()?.let { plan.warnings.add("${disk.name}: $it") }
        }
        logger("${disk.name}: removed ${stale.size} stale inventory records")
    }

    private fun linkSidecars(items: MutableList<ScannedItem>, plan: Plan) {
        val index = mutableMapOf<Triple<String, String, String>, ScannedItem>()
        for (item in items) {
            val ext = CoreUtils.extensionOf(item.name)
            if (item.kind != ItemKind.FILE || ext in STRICT_SIDECARS) continue
            val analysis = item.analysis ?: continue
            if (Classifier.resolveCategory(analysis) !in SIDECAR_PRIMARY_CATEGORIES) continue
            val parent = item.relPath.substringBeforeLast('/', "")
            val (stem, _) = CoreUtils.splitName(item.name)
            index.putIfAbsent(Triple(item.diskKey, parent, item.name.lowercase(Locale.ROOT)), item)
            index.putIfAbsent(Triple(item.diskKey, parent, stem.lowercase(Locale.ROOT)), item)
        }

        val orphans = mutableListOf<ScannedItem>()
        for (item in items) {
            val ext = CoreUtils.extensionOf(item.name)
            if (item.kind != ItemKind.FILE || ext !in FileTypes.SIDECAR_EXTENSIONS) continue
            val parent = item.relPath.substringBeforeLast('/', "")
            val base = item.name.dropLast(ext.length + 1)
            val primary = index[Triple(item.diskKey, parent, base.lowercase(Locale.ROOT))]
            if (primary != null && primary !== item) {
                item.sidecarOf = primary
            } else if (ext in STRICT_SIDECARS) {
                orphans.add(item)
            }
        }
        for (orphan in orphans) {
            items.remove(orphan)
            plan.skipped.add(
                SkippedEntry(
                    orphan.diskKey,
                    orphan.diskName,
                    orphan.relPath,
                    "sidecar without its media file - left in place",
                    orphan.size
                )
            )
        }
    }

    private fun findDuplicates(
        items: List<ScannedItem>,
        placed: Map<String, Pair<String, String>>,
        diskMap: Map<String, DiskInfo>
    ): Map<String, String> {
        val groups = linkedMapOf<String, MutableList<ScannedItem>>()
        for (item in items) {
            val h = item.hash
            if (h != null && item.size > 0L && item.sidecarOf == null) {
                groups.getOrPut(h) { mutableListOf() }.add(item)
            }
        }
        val lib = "${settings.libraryRoot}/"
        val duplicates = linkedMapOf<String, String>()
        for ((digest, group) in groups) {
            val placedOrigin = placed[digest]
            val keep: ScannedItem?
            val originalDesc: String
            if (placedOrigin != null) {
                keep = null
                originalDesc = "${placedOrigin.first}:${placedOrigin.second}"
            } else {
                if (group.size < 2) continue
                group.sortWith(
                    compareBy<ScannedItem> { !it.relPath.startsWith(lib) }
                        .thenBy { it.mtimeNs }
                        .thenBy { it.relPath.length }
                        .thenBy { it.uid }
                )
                keep = group.first()
                originalDesc = "${keep.diskName}:${keep.relPath}"
            }
            for (item in group) {
                if (item !== keep) {
                    duplicates[item.uid] = originalDesc
                }
            }
        }
        for (item in items) {
            val parent = item.sidecarOf
            if (parent != null && parent.uid in duplicates) {
                duplicates[item.uid] = duplicates.getValue(parent.uid)
            }
        }
        return duplicates
    }

    private fun classify(items: List<ScannedItem>) {
        for (item in items) {
            if (item.sidecarOf == null) {
                item.classification = classifier.classify(item)
            }
        }
        for (item in items) {
            val parent = item.sidecarOf
            if (parent != null) {
                item.classification = parent.classification
            }
        }
    }

    private fun allocateDisks(
        items: List<ScannedItem>,
        duplicates: Map<String, String>,
        placedSizes: List<Long>,
        plan: Plan
    ): Map<String, DiskInfo> {
        progress?.invoke(0.96f, "Allocating disks...")
        val diskByKey = plan.disks.associateBy { it.key }
        val capacities = plan.disks.map { DiskCapacity(it.key, it.total, it.free, settings.reserveFor(it.total)) }
        val primaries = items.filter { it.sidecarOf == null && it.uid !in duplicates }
        val sidecars = items.filter { it.sidecarOf != null && it.uid !in duplicates }
            .groupBy { it.sidecarOf!!.uid }

        fun fullSize(item: ScannedItem): Long =
            item.size + (sidecars[item.uid]?.sumOf { it.size } ?: 0L)

        val movableOn = mutableMapOf<String, Long>()
        for (item in primaries) {
            movableOn[item.diskKey] = (movableOn[item.diskKey] ?: 0L) + fullSize(item)
        }
        val maxRoom = capacities.maxOf { it.free - it.reserve + (movableOn[it.key] ?: 0L) }

        val groups = linkedMapOf<String, MutableList<ScannedItem>>()
        for (item in primaries) {
            val project = item.analysis?.project
            val key = if (settings.keepProjectsTogether && project != null &&
                item.kind == ItemKind.FILE && item.classification != null
            ) {
                "project::${item.classification!!.category}::$project"
            } else {
                item.uid
            }
            groups.getOrPut(key) { mutableListOf() }.add(item)
        }

        val units = mutableListOf<AllocUnit>()
        val members = linkedMapOf<String, List<ScannedItem>>()
        for ((key, group) in groups) {
            val size = group.sumOf { fullSize(it) }
            val subgroups = if (group.size > 1 && size > maxRoom) {
                plan.warnings.add(
                    "Project '${key.substringAfterLast("::")}' (${CoreUtils.humanSize(size)}) is larger than any disk's free " +
                        "room - its files are allocated individually"
                )
                group.map { listOf(it) }
            } else {
                listOf(group)
            }
            for (sub in subgroups) {
                val ukey = if (sub.size == group.size) key else sub[0].uid
                val byDisk = mutableMapOf<String, Long>()
                for (i in sub) {
                    byDisk[i.diskKey] = (byDisk[i.diskKey] ?: 0L) + fullSize(i)
                }
                val current = byDisk.maxByOrNull { it.value }!!.key
                units.add(AllocUnit(ukey, byDisk.values.sum(), current, byDisk))
                members[ukey] = sub
            }
        }

        val result = Allocator.allocate(
            units,
            capacities,
            units.map { it.size } + placedSizes,
            settings.hysteresis
        )
        plan.bands.putAll(result.bands)
        val unplaceable = result.unplaceable.toSet()
        for (key in unplaceable) {
            plan.conflicts.add("Not enough free space anywhere for ${key.substringAfterLast("::")} - left on its current disk")
        }

        val targets = linkedMapOf<String, DiskInfo>()
        for ((ukey, group) in members) {
            for (item in group) {
                targets[item.uid] = if (ukey in unplaceable) {
                    diskByKey.getValue(item.diskKey)
                } else {
                    diskByKey.getValue(result.assignment.getValue(ukey))
                }
            }
        }
        return targets
    }

    private fun buildActions(
        items: List<ScannedItem>,
        duplicates: Map<String, String>,
        targets: Map<String, DiskInfo>,
        plan: Plan,
        handles: Map<String, VolumeHandle>
    ) {
        progress?.invoke(0.98f, "Designing folder structure...")
        val lib = settings.libraryRoot
        val primaries = items.filter { it.sidecarOf == null && it.uid !in duplicates }
        val sidecars = items.filter { it.sidecarOf != null }.groupBy { it.sidecarOf!!.uid }

        val requests = primaries.map { i ->
            FolderRequest(
                uid = i.uid,
                disk = targets.getValue(i.uid).key,
                candidates = i.classification?.candidates ?: listOf("Other"),
                splitKey = i.classification?.splitKey,
                weight = 1 + (sidecars[i.uid]?.size ?: 0)
            )
        }

        val folders = StructureOptimizer.chooseFolders(
            requests = requests,
            folderExists = { diskKey, folder ->
                handles[diskKey]?.isDirectory("$lib/$folder") == true
            },
            minItems = settings.minFolderItems,
            maxItems = settings.maxFolderItems,
            existingCounts = { diskKey, folder ->
                try {
                    handles[diskKey]?.listChildren("$lib/$folder")?.size ?: 0
                } catch (_: Throwable) {
                    0
                }
            }
        )

        val reserved = mutableMapOf<String, MutableSet<String>>()
        fun claim(disk: DiskInfo, rel: String, ownRel: String?): Pair<String, Boolean> {
            val parent = rel.substringBeforeLast('/', "")
            val name = rel.substringAfterLast('/')
            val handle = handles.getValue(disk.key)
            val diskReserved = reserved.getOrPut(disk.key) { mutableSetOf() }
            var candidate = rel
            var n = 1
            while (true) {
                val key = CoreUtils.casefoldPath(candidate)
                val own = ownRel != null && key == CoreUtils.casefoldPath(ownRel)
                if (own || (key !in diskReserved && !handle.exists(candidate))) {
                    diskReserved.add(key)
                    return candidate to (n > 1)
                }
                n++
                val numbered = CoreUtils.numberedName(name, n)
                candidate = if (parent.isNotEmpty()) "$parent/$numbered" else numbered
            }
        }

        fun ensureTransferSha256(item: ScannedItem): Boolean {
            if (Hashing.isSha256Digest(item.refSha256)) return true
            if (!item.fromCache && Hashing.isSha256Digest(item.hash)) {
                item.refSha256 = item.hash
                return true
            }
            val srcHandle = handles[item.diskKey] ?: return false
            return try {
                val digest = Hashing.computeSha256(srcHandle, item.relPath, item.kind, cancel)
                item.refSha256 = digest
                if (item.hash == null) item.hash = digest
                true
            } catch (e: OperationCancelled) {
                throw e
            } catch (e: Throwable) {
                plan.skipped.add(
                    SkippedEntry(
                        item.diskKey,
                        item.diskName,
                        item.relPath,
                        "could not establish SHA-256 reference: ${e.message ?: "error"}",
                        item.size
                    )
                )
                plan.warnings.add("${item.diskName}:${item.relPath} skipped because SHA-256 reference digest failed: ${e.message ?: "error"}")
                false
            }
        }

        val sortedPrimaries = primaries.sortedWith(compareBy<ScannedItem> { it.diskKey }.thenBy { it.relPath })
        for (item in sortedPrimaries) {
            val classification = item.classification!!
            val dstDisk = targets.getValue(item.uid)
            val folder = stickyFolder(item, dstDisk, folders.getValue(item.uid))
            val rawDstRel = "$lib/$folder/${CoreUtils.safeFilename(item.name)}"
            val sameDisk = dstDisk.key == item.diskKey

            val dstRel: String
            val actionType: ActionType
            val renamed: Boolean
            if (sameDisk && CoreUtils.casefoldPath(rawDstRel) == CoreUtils.casefoldPath(item.relPath)) {
                dstRel = item.relPath
                reserved.getOrPut(dstDisk.key) { mutableSetOf() }.add(CoreUtils.casefoldPath(dstRel))
                actionType = ActionType.IN_PLACE
                renamed = false
                if (!Hashing.isSha256Digest(item.refSha256) && Hashing.isSha256Digest(item.hash)) {
                    item.refSha256 = item.hash
                }
            } else {
                if (!ensureTransferSha256(item)) {
                    for (side in sidecars[item.uid].orEmpty()) {
                        plan.skipped.add(
                            SkippedEntry(
                                side.diskKey,
                                side.diskName,
                                side.relPath,
                                "primary file could not establish SHA-256 reference",
                                side.size
                            )
                        )
                    }
                    continue
                }
                val claimed = claim(dstDisk, rawDstRel, if (sameDisk) item.relPath else null)
                dstRel = claimed.first
                renamed = claimed.second
                actionType = if (sameDisk) ActionType.MOVE_SAME_DISK else ActionType.MOVE_CROSS_DISK
                if (renamed) {
                    plan.conflicts.add(
                        "Name clash at ${dstDisk.name}:${dstRel.substringBeforeLast('/')} - " +
                            "'${item.name}' will be saved as '${dstRel.substringAfterLast('/')}'"
                    )
                }
            }

            addAction(
                plan,
                PlannedAction(
                    action = actionType,
                    item = item,
                    dstDiskKey = dstDisk.key,
                    dstDiskName = dstDisk.name,
                    dstRel = dstRel,
                    category = classification.category,
                    reason = classification.reason,
                    renamedDueToConflict = renamed
                )
            )

            for (side in sidecars[item.uid].orEmpty()) {
                val sideRaw = sidecarTarget(item, side, dstRel)
                val sideSame = side.diskKey == dstDisk.key
                val sideDstRel: String
                val sideType: ActionType
                val sideRenamed: Boolean
                if (actionType == ActionType.IN_PLACE && sideSame &&
                    CoreUtils.casefoldPath(sideRaw) == CoreUtils.casefoldPath(side.relPath)
                ) {
                    reserved.getOrPut(dstDisk.key) { mutableSetOf() }.add(CoreUtils.casefoldPath(sideRaw))
                    sideType = ActionType.IN_PLACE
                    sideRenamed = false
                    sideDstRel = side.relPath
                } else {
                    if (!ensureTransferSha256(side)) continue
                    val claimed = claim(dstDisk, sideRaw, if (sideSame) side.relPath else null)
                    sideDstRel = claimed.first
                    sideRenamed = claimed.second
                    sideType = if (sideSame) ActionType.MOVE_SAME_DISK else ActionType.MOVE_CROSS_DISK
                }
                addAction(
                    plan,
                    PlannedAction(
                        action = sideType,
                        item = side,
                        dstDiskKey = dstDisk.key,
                        dstDiskName = dstDisk.name,
                        dstRel = sideDstRel,
                        category = classification.category,
                        reason = "sidecar of ${item.name}",
                        renamedDueToConflict = sideRenamed
                    )
                )
            }
        }

        val todelete = "${settings.todeleteRoot}/Duplicates"
        for (item in items.filter { it.uid in duplicates }.sortedBy { it.uid }) {
            if (!ensureTransferSha256(item)) continue
            val srcDisk = plan.disks.first { it.key == item.diskKey }
            val (dstRel, _) = claim(srcDisk, "$todelete/${item.relPath}", null)
            val category = item.classification?.category ?: "Duplicates"
            val dupOf = duplicates.getValue(item.uid)
            addAction(
                plan,
                PlannedAction(
                    action = ActionType.DUPLICATE,
                    item = item,
                    dstDiskKey = srcDisk.key,
                    dstDiskName = srcDisk.name,
                    dstRel = dstRel,
                    category = category,
                    reason = "identical to $dupOf",
                    duplicateOf = dupOf
                )
            )
        }

        for (proj in plan.projections.values) {
            val reserve = settings.reserveFor(proj.disk.total)
            if (proj.bytesIn > 0L && proj.freeAfter < reserve) {
                plan.warnings.add(
                    "${proj.disk.name}: projected free space ${CoreUtils.humanSize(proj.freeAfter)} " +
                        "is below the reserve of ${CoreUtils.humanSize(reserve)}"
                )
            }
        }
    }

    private fun stickyFolder(item: ScannedItem, dstDisk: DiskInfo, folder: String): String {
        val lib = "${settings.libraryRoot}/"
        val classification = item.classification ?: return folder
        if (dstDisk.key != item.diskKey || !item.relPath.startsWith(lib)) return folder
        val afterLib = item.relPath.removePrefix(lib)
        val current = if ('/' in afterLib) afterLib.substringBeforeLast('/') else ""
        val cands = classification.candidates
        val split = classification.splitKey
        val valid = buildSet {
            addAll(cands)
            if (split != null) {
                for (c in cands) add("$c/$split")
            }
        }
        return if (current in valid) current else folder
    }

    private fun sidecarTarget(primary: ScannedItem, side: ScannedItem, primaryDst: String): String {
        val folder = primaryDst.substringBeforeLast('/', "")
        val newName = primaryDst.substringAfterLast('/')
        val ext = CoreUtils.extensionOf(side.name)
        val base = side.name.dropLast(ext.length + 1)
        val suffix = side.name.substring(base.length)
        return if (base.equals(primary.name, ignoreCase = true)) {
            if (folder.isEmpty()) "$newName$suffix" else "$folder/$newName$suffix"
        } else {
            val (newStem, _) = CoreUtils.splitName(newName)
            if (folder.isEmpty()) "$newStem$suffix" else "$folder/$newStem$suffix"
        }
    }

    private fun addAction(plan: Plan, action: PlannedAction) {
        plan.actions.add(action)
        if (action.action == ActionType.MOVE_CROSS_DISK) {
            plan.projections[action.srcDiskKey]?.let { it.bytesOut += action.size }
            plan.projections[action.dstDiskKey]?.let { it.bytesIn += action.size }
        }
    }
}
