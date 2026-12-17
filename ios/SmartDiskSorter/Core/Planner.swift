import Foundation

/// Orchestrates non-destructive Dry Run planning across selected iOS volumes.
final class Planner {
    private let settings: SorterSettings
    private let analyzer: FileAnalyzer

    init(settings: SorterSettings) {
        self.settings = settings
        let generic: Set<String> = [
            "projects", "screenshots", "undated", "unsorted", "recordings", "snippets",
            "photo", "video", "audio", "documents", "archives", "code", "design", "3d",
            "fonts", "data", "other", "duplicates",
            settings.libraryRoot.lowercased(), settings.toDeleteRoot.lowercased(),
        ]
        self.analyzer = FileAnalyzer(settings: settings, extraGeneric: generic)
    }

    func plan(
        disks inputDisks: [DiskVolume],
        staging: DiskVolume?,
        cancel: CancelToken,
        progress: @escaping (Double?, String) -> Void
    ) throws -> SortingPlan {
        let started = Date()
        let disks = inputDisks.filter { staging == nil || $0.id != staging?.id }
        guard !disks.isEmpty else {
            throw NSError(domain: "SmartDiskSorter", code: 400, userInfo: [NSLocalizedDescriptionKey: "Select at least one disk to sort."])
        }
        var plan = SortingPlan(disks: disks, staging: staging)
        for d in disks {
            plan.projections[d.id] = DiskProjection(disk: d)
            if d.capacityUnknown {
                plan.warnings.append("\(d.name): exact storage capacity unavailable via Files provider; cross-disk free-space allocation may be limited.")
            }
            if let warn = d.capabilityWarning, !warn.isEmpty {
                plan.warnings.append("\(d.name): \(warn)")
            }
        }

        do {
            var items: [ScannedItem] = []
            var placedHashes: [String: (String, String)] = [:]
            var placedSizes: [Int64] = []
            var perDisk: [(DiskVolume, [ScannedItem], [String: InventoryRecord], Bool)] = []

            for disk in disks {
                progress(nil, "Scanning \(disk.name)...")
                let store = try MetadataStore(diskRoot: disk.rootURL, createIfMissing: true)
                _ = store.diskId()
                let storedPolicy = store.readPolicyVersion()
                let policyChanged = storedPolicy != nil && storedPolicy != SortingConstants.policyVersion
                if policyChanged {
                    plan.policyChangedDisks.append(disk.name)
                }
                let records = store.allRecords()
                for tx in store.listOpenTransactions() {
                    plan.warnings.append(
                        "\(disk.name): unresolved transaction (\(tx.state)) for '\(tx.srcRel)' -> '\(tx.dstRel)'. Inspect both locations before re-running."
                    )
                }
                var toAnalyze: [ScannedItem] = []

                try DiskScanner.scan(disk: disk, settings: settings, cancel: cancel, onItem: { item in
                    if let rec = records[item.relPath],
                       rec.size == item.size,
                       rec.mtimeNs == item.mtimeNs,
                       rec.kind == item.kind.rawValue {
                        item.previousStatus = rec.status
                        if rec.status == RecordStatus.placed.rawValue && !policyChanged && !settings.verifyHashes {
                            plan.skipped.append(SkippedEntry(
                                diskName: disk.name, relPath: item.relPath,
                                reason: "already processed (unchanged)", size: item.size
                            ))
                            if let h = rec.hash {
                                placedHashes[h] = placedHashes[h] ?? (disk.name, item.relPath)
                            }
                            placedSizes.append(item.size)
                            return
                        }
                    }
                    toAnalyze.append(item)
                }, onSkipped: { skipped in
                    plan.skipped.append(skipped)
                })
                if let syncErr = store.closeAndSync() {
                    plan.warnings.append("\(disk.name): \(syncErr)")
                }
                perDisk.append((disk, toAnalyze, records, policyChanged))
            }

            let totalBytes = max(1, perDisk.flatMap(\.1).reduce(0) { $0 + $1.size })
            var doneBytes: Int64 = 0
            for (disk, found, records, _) in perDisk {
                let store = try MetadataStore(diskRoot: disk.rootURL, createIfMissing: true)
                for item in found {
                    if cancel.isCancelled { throw CancellationError.cancelled }
                    progress(min(0.92, Double(doneBytes) / Double(totalBytes)), "Analyzing \(disk.name): \(item.name)")
                    doneBytes += item.size

                    let rec = records[item.relPath]
                    do {
                        let cachedShaOk = !settings.verifyHashes &&
                            item.previousStatus != nil &&
                            Hashing.isSha256Digest(rec?.hash)
                        if cachedShaOk, let cachedHash = rec?.hash {
                            item.hash = cachedHash
                            item.refSha256 = Hashing.isSha256Digest(rec?.refSha256) ? rec?.refSha256 : cachedHash
                            item.fromCache = true
                        } else {
                            let digest = try Hashing.computeSha256(item.absURL, kind: item.kind, cancel: cancel)
                            item.hash = digest
                            item.refSha256 = digest
                        }
                    } catch is CancellationError {
                        throw CancellationError.cancelled
                    } catch {
                        plan.skipped.append(SkippedEntry(diskName: disk.name, relPath: item.relPath, reason: error.localizedDescription, size: item.size))
                        continue
                    }

                    if settings.verifyHashes,
                       let rec,
                       rec.status == RecordStatus.placed.rawValue,
                       rec.hash == item.hash,
                       rec.policyVersion == SortingConstants.policyVersion {
                        plan.skipped.append(SkippedEntry(
                            diskName: disk.name, relPath: item.relPath,
                            reason: "already processed (hash verified)", size: item.size
                        ))
                        if let h = item.hash { placedHashes[h] = placedHashes[h] ?? (disk.name, item.relPath) }
                        placedSizes.append(item.size)
                        continue
                    }

                    let analysis = analyzer.analyze(item: item)
                    item.analysis = analysis
                    let st = item.previousStatus.flatMap(RecordStatus.init(rawValue:)) ?? .analyzed
                    store.upsert(
                        relPath: item.relPath, kind: item.kind, size: item.size, mtimeNs: item.mtimeNs,
                        hash: item.hash, refSha256: item.refSha256, mime: analysis.mime,
                        category: rec?.category, targetRel: rec?.targetRel,
                        status: st, policyVersion: rec?.policyVersion, analysis: analysis
                    )
                    if analysis.typeMismatch {
                        plan.warnings.append("\(disk.name):\(item.relPath) has extension '.\(analysis.extensionName)' but content is \(analysis.detectedType)")
                    }
                    items.append(item)
                }
                if let syncErr = store.closeAndSync() {
                    plan.warnings.append("\(disk.name): \(syncErr)")
                }
            }

            linkSidecars(items: &items, plan: &plan)
            let duplicates = findDuplicates(items: items, placed: placedHashes, disks: disks)
            for item in items where item.sidecarOf == nil {
                item.classification = Classifier.classify(item: item)
            }
            for item in items where item.sidecarOf != nil {
                item.classification = item.sidecarOf?.classification
            }

            let targets = allocateTargets(items: items, duplicates: duplicates, placedSizes: placedSizes, disks: disks, plan: &plan)
            buildActions(items: items, duplicates: duplicates, targets: targets, disks: disks, plan: &plan)
        } catch is CancellationError {
            plan.cancelled = true
            plan.actions.removeAll()
        }

        plan.durationSeconds = Date().timeIntervalSince(started)
        progress(1.0, plan.cancelled ? "Dry run cancelled" : "Dry run complete")
        return plan
    }

    private func linkSidecars(items: inout [ScannedItem], plan: inout SortingPlan) {
        var index: [String: ScannedItem] = [:]
        for item in items where item.kind == .file {
            let ext = (item.name as NSString).pathExtension.lowercased()
            if FileTypes.strictSidecars.contains(ext) { continue }
            guard let a = item.analysis else { continue }
            let cat = Classifier.resolveCategory(a)
            guard ["Photo", "Video", "Audio"].contains(cat) else { continue }
            let parent = (item.relPath as NSString).deletingLastPathComponent
            let (stem, _) = PathSanitizer.splitName(item.name)
            index["\(item.diskId)|\(parent)|\(item.name.lowercased())"] = item
            index["\(item.diskId)|\(parent)|\(stem.lowercased())"] = index["\(item.diskId)|\(parent)|\(stem.lowercased())"] ?? item
        }
        var orphans: Set<String> = []
        for item in items where item.kind == .file {
            let ext = (item.name as NSString).pathExtension.lowercased()
            guard FileTypes.sidecarExtensions.contains(ext) else { continue }
            let parent = (item.relPath as NSString).deletingLastPathComponent
            let base = String(item.name.dropLast(ext.count + 1))
            if let primary = index["\(item.diskId)|\(parent)|\(base.lowercased())"], primary !== item {
                item.sidecarOf = primary
            } else if FileTypes.strictSidecars.contains(ext) {
                orphans.insert(item.id)
                let dName = plan.disks.first(where: { $0.id == item.diskId })?.name ?? item.diskId
                plan.skipped.append(SkippedEntry(diskName: dName, relPath: item.relPath, reason: "orphan sidecar left in place", size: item.size))
            }
        }
        items.removeAll { orphans.contains($0.id) }
    }

    private func findDuplicates(
        items: [ScannedItem],
        placed: [String: (String, String)],
        disks: [DiskVolume]
    ) -> [String: String] {
        var groups: [String: [ScannedItem]] = [:]
        for item in items where item.size > 0 && item.sidecarOf == nil {
            if let h = item.hash { groups[h, default: []].append(item) }
        }
        let nameById = Dictionary(uniqueKeysWithValues: disks.map { ($0.id, $0.name) })
        let libPrefix = settings.libraryRoot + "/"
        var duplicates: [String: String] = [:]

        for (digest, var group) in groups {
            if let existing = placed[digest] {
                let label = "\(existing.0):\(existing.1)"
                for item in group { duplicates[item.id] = label }
            } else if group.count >= 2 {
                group.sort { a, b in
                    let aLib = a.relPath.hasPrefix(libPrefix)
                    let bLib = b.relPath.hasPrefix(libPrefix)
                    if aLib != bLib { return aLib }
                    if a.mtimeNs != b.mtimeNs { return a.mtimeNs < b.mtimeNs }
                    return a.id < b.id
                }
                let keep = group[0]
                let label = "\(nameById[keep.diskId] ?? keep.diskId):\(keep.relPath)"
                for item in group.dropFirst() { duplicates[item.id] = label }
            }
        }
        for item in items where item.sidecarOf != nil {
            if let parentId = item.sidecarOf?.id, let dup = duplicates[parentId] {
                duplicates[item.id] = dup
            }
        }
        return duplicates
    }

    private func allocateTargets(
        items: [ScannedItem],
        duplicates: [String: String],
        placedSizes: [Int64],
        disks: [DiskVolume],
        plan: inout SortingPlan
    ) -> [String: String] {
        let capacities = disks.map {
            AllocDiskCapacity(key: $0.id, total: $0.totalBytes, free: $0.freeBytes, reserve: settings.reserveFor(totalBytes: $0.totalBytes))
        }
        let primaries = items.filter { $0.sidecarOf == nil && duplicates[$0.id] == nil }
        var sidecars: [String: [ScannedItem]] = [:]
        for item in items where item.sidecarOf != nil && duplicates[item.id] == nil {
            sidecars[item.sidecarOf!.id, default: []].append(item)
        }
        func fullSize(_ i: ScannedItem) -> Int64 {
            i.size + (sidecars[i.id]?.reduce(0) { $0 + $1.size } ?? 0)
        }

        var groups: [String: [ScannedItem]] = [:]
        for item in primaries {
            var key = item.id
            if settings.keepProjectsTogether, item.kind == .file, let proj = item.analysis?.project, let cls = item.classification {
                key = "project::\(cls.category)::\(proj)"
            }
            groups[key, default: []].append(item)
        }

        var units: [AllocUnit] = []
        var members: [String: [ScannedItem]] = [:]
        for (key, group) in groups {
            var byDisk: [String: Int64] = [:]
            for i in group { byDisk[i.diskId, default: 0] += fullSize(i) }
            let cur = byDisk.max(by: { $0.value < $1.value })?.key ?? group[0].diskId
            units.append(AllocUnit(key: key, size: byDisk.values.reduce(0, +), currentDisk: cur, bytesByDisk: byDisk))
            members[key] = group
        }

        let res = Allocator.allocate(
            units: units,
            disks: capacities,
            bandSizes: units.map(\.size) + placedSizes,
            hysteresis: settings.hysteresis
        )
        plan.bands = res.bands
        let unplaceable = Set(res.unplaceable)
        var targets: [String: String] = [:]
        for (uKey, group) in members {
            for item in group {
                targets[item.id] = unplaceable.contains(uKey) ? item.diskId : (res.assignment[uKey] ?? item.diskId)
            }
        }
        return targets
    }

    private func buildActions(
        items: [ScannedItem],
        duplicates: [String: String],
        targets: [String: String],
        disks: [DiskVolume],
        plan: inout SortingPlan
    ) {
        let diskById = Dictionary(uniqueKeysWithValues: disks.map { ($0.id, $0) })
        let primaries = items.filter { $0.sidecarOf == nil && duplicates[$0.id] == nil }
        var sidecars: [String: [ScannedItem]] = [:]
        for item in items where item.sidecarOf != nil && duplicates[item.id] == nil {
            sidecars[item.sidecarOf!.id, default: []].append(item)
        }

        let requests = primaries.map { i in
            FolderRequest(
                uid: i.id,
                diskId: targets[i.id] ?? i.diskId,
                candidates: i.classification?.candidates ?? ["Other"],
                splitKey: i.classification?.splitKey,
                weight: 1 + (sidecars[i.id]?.count ?? 0)
            )
        }
        let folders = FolderStructure.chooseFolders(
            requests: requests,
            folderExists: { dId, folder in
                guard let root = diskById[dId]?.rootURL else { return false }
                var isDir: ObjCBool = false
                let path = root.appendingPathComponent(settings.libraryRoot).appendingPathComponent(folder).path
                return FileManager.default.fileExists(atPath: path, isDirectory: &isDir) && isDir.boolValue
            },
            minItems: settings.minFolderItems,
            maxItems: settings.maxFolderItems,
            existingCount: { dId, folder in
                guard let root = diskById[dId]?.rootURL else { return 0 }
                let path = root.appendingPathComponent(settings.libraryRoot).appendingPathComponent(folder).path
                return (try? FileManager.default.contentsOfDirectory(atPath: path).count) ?? 0
            }
        )

        var reserved: [String: Set<String>] = [:]
        func claim(disk: DiskVolume, rel: String, ownRel: String?) -> (String, Bool) {
            let ns = rel as NSString
            let parent = ns.deletingLastPathComponent
            let name = ns.lastPathComponent
            var candidate = rel
            var n = 1
            while true {
                let key = candidate.lowercased()
                let isOwn = ownRel?.lowercased() == key
                let exists = FileManager.default.fileExists(atPath: disk.rootURL.appendingPathComponent(candidate).path)
                if isOwn || (!(reserved[disk.id]?.contains(key) ?? false) && !exists) {
                    reserved[disk.id, default: []].insert(key)
                    return (candidate, n > 1)
                }
                n += 1
                let nextName = PathSanitizer.numberedName(name, number: n)
                candidate = parent.isEmpty ? nextName : "\(parent)/\(nextName)"
            }
        }

        func ensureTransferSha256(_ item: ScannedItem) -> Bool {
            if Hashing.isSha256Digest(item.refSha256) { return true }
            if !item.fromCache && Hashing.isSha256Digest(item.hash) {
                item.refSha256 = item.hash
                return true
            }
            do {
                let digest = try Hashing.computeSha256(item.absURL, kind: item.kind, cancel: cancel)
                item.refSha256 = digest
                if item.hash == nil { item.hash = digest }
                return true
            } catch {
                let dName = diskById[item.diskId]?.name ?? item.diskId
                plan.skipped.append(SkippedEntry(
                    diskName: dName,
                    relPath: item.relPath,
                    reason: "could not establish SHA-256 reference: \(error.localizedDescription)",
                    size: item.size
                ))
                plan.warnings.append("\(dName):\(item.relPath) skipped because SHA-256 reference failed: \(error.localizedDescription)")
                return false
            }
        }

        func sidecarTarget(primary: ScannedItem, sidecar: ScannedItem, primaryDstRel: String) -> String {
            let folder = (primaryDstRel as NSString).deletingLastPathComponent
            let (dstStem, _) = PathSanitizer.splitName((primaryDstRel as NSString).lastPathComponent)
            let (priStem, _) = PathSanitizer.splitName(primary.name)
            let sideLower = sidecar.name.lowercased()
            let priNameLower = primary.name.lowercased()
            let priStemLower = priStem.lowercased()
            let newName: String
            if sideLower.hasPrefix(priNameLower) {
                let suffix = String(sidecar.name.dropFirst(primary.name.count))
                newName = PathSanitizer.safeFilename((primaryDstRel as NSString).lastPathComponent + suffix)
            } else if sideLower.hasPrefix(priStemLower) {
                let suffix = String(sidecar.name.dropFirst(priStem.count))
                newName = PathSanitizer.safeFilename(dstStem + suffix)
            } else {
                newName = PathSanitizer.safeFilename(sidecar.name)
            }
            return folder.isEmpty ? newName : "\(folder)/\(newName)"
        }

        for item in primaries.sorted(by: { $0.id < $1.id }) {
            let dstId = targets[item.id] ?? item.diskId
            guard let srcDisk = diskById[item.diskId], let dstDisk = diskById[dstId] else { continue }
            let folder = folders[item.id] ?? "Other"
            let rawRel = "\(settings.libraryRoot)/\(folder)/\(PathSanitizer.safeFilename(item.name))"
            let sameDisk = srcDisk.id == dstDisk.id

            let actionType: ActionType
            let dstRel: String
            let renamed: Bool
            if sameDisk && rawRel.lowercased() == item.relPath.lowercased() {
                dstRel = item.relPath
                reserved[dstDisk.id, default: []].insert(dstRel.lowercased())
                actionType = .inPlace
                renamed = false
                if !Hashing.isSha256Digest(item.refSha256) && Hashing.isSha256Digest(item.hash) {
                    item.refSha256 = item.hash
                }
            } else {
                guard ensureTransferSha256(item) else {
                    for side in sidecars[item.id] ?? [] {
                        plan.skipped.append(SkippedEntry(
                            diskName: diskById[side.diskId]?.name ?? side.diskId,
                            relPath: side.relPath,
                            reason: "primary file could not establish SHA-256 reference",
                            size: side.size
                        ))
                    }
                    continue
                }
                (dstRel, renamed) = claim(disk: dstDisk, rel: rawRel, ownRel: sameDisk ? item.relPath : nil)
                actionType = sameDisk ? .moveSameDisk : .moveCrossDisk
            }
            if renamed {
                plan.conflicts.append("Name clash on \(dstDisk.name): '\(item.name)' -> '\((dstRel as NSString).lastPathComponent)'")
            }

            let action = PlannedAction(
                action: actionType, item: item, srcDiskName: srcDisk.name,
                dstDiskId: dstDisk.id, dstDiskName: dstDisk.name, dstRoot: dstDisk.rootURL,
                dstRel: dstRel, category: item.classification?.category ?? "Other",
                reason: item.classification?.reason ?? "", renamedDueToConflict: renamed, duplicateOf: nil
            )
            addAction(action, to: &plan)

            for side in sidecars[item.id] ?? [] {
                guard let sideDisk = diskById[side.diskId] else { continue }
                let rawSideRel = sidecarTarget(primary: item, sidecar: side, primaryDstRel: dstRel)
                let sideSame = sideDisk.id == dstDisk.id
                let sideType: ActionType
                let sideDstRel: String
                let sideRenamed: Bool
                if actionType == .inPlace && sideSame && rawSideRel.lowercased() == side.relPath.lowercased() {
                    sideDstRel = side.relPath
                    reserved[dstDisk.id, default: []].insert(sideDstRel.lowercased())
                    sideType = .inPlace
                    sideRenamed = false
                } else {
                    guard ensureTransferSha256(side) else { continue }
                    (sideDstRel, sideRenamed) = claim(disk: dstDisk, rel: rawSideRel, ownRel: sideSame ? side.relPath : nil)
                    sideType = sideSame ? .moveSameDisk : .moveCrossDisk
                }
                let sideAction = PlannedAction(
                    action: sideType, item: side, srcDiskName: sideDisk.name,
                    dstDiskId: dstDisk.id, dstDiskName: dstDisk.name, dstRoot: dstDisk.rootURL,
                    dstRel: sideDstRel, category: item.classification?.category ?? "Other",
                    reason: "sidecar of \(item.name)", renamedDueToConflict: sideRenamed, duplicateOf: nil
                )
                addAction(sideAction, to: &plan)
            }
        }

        for item in items where duplicates[item.id] != nil {
            guard ensureTransferSha256(item) else { continue }
            guard let srcDisk = diskById[item.diskId] else { continue }
            let (dstRel, _) = claim(disk: srcDisk, rel: "\(settings.toDeleteRoot)/Duplicates/\(item.relPath)", ownRel: nil)
            let action = PlannedAction(
                action: .duplicate, item: item, srcDiskName: srcDisk.name,
                dstDiskId: srcDisk.id, dstDiskName: srcDisk.name, dstRoot: srcDisk.rootURL,
                dstRel: dstRel, category: item.classification?.category ?? "Duplicates",
                reason: "identical to \(duplicates[item.id]!)", renamedDueToConflict: false, duplicateOf: duplicates[item.id]
            )
            addAction(action, to: &plan)
        }

        for proj in plan.projections.values {
            let reserve = settings.reserveFor(totalBytes: proj.disk.totalBytes)
            if !proj.disk.capacityUnknown && proj.bytesIn > 0 && proj.freeAfter < reserve {
                plan.warnings.append(
                    "\(proj.disk.name): projected free space \(ByteFormatting.human(proj.freeAfter)) is below reserve of \(ByteFormatting.human(reserve))"
                )
            }
        }
    }

    private func addAction(_ action: PlannedAction, to plan: inout SortingPlan) {
        plan.actions.append(action)
        if action.action == .moveCrossDisk {
            plan.projections[action.item.diskId]?.bytesOut += action.item.size
            plan.projections[action.dstDiskId]?.bytesIn += action.item.size
        }
    }
}
