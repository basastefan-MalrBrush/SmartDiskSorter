import Foundation

enum ExecutorError: LocalizedError {
    case sourceChanged(String)
    case verificationFailed(String)
    case partialDelete(dstURL: URL, dstRel: String, underlying: Error)
    case general(String)

    var errorDescription: String? {
        switch self {
        case let .sourceChanged(msg): return msg
        case let .verificationFailed(msg): return msg
        case let .partialDelete(_, _, underlying): return underlying.localizedDescription
        case let .general(msg): return msg
        }
    }
}

struct ExecutorFileOps {
    var createDirectory: (URL) throws -> Void = { url in
        let coordinator = NSFileCoordinator(filePresenter: nil)
        var coordErr: NSError?
        var ioErr: Error?
        coordinator.coordinate(writingItemAt: url, options: .forMerging, error: &coordErr) { dest in
            do {
                try FileManager.default.createDirectory(at: dest, withIntermediateDirectories: true)
            } catch {
                ioErr = error
            }
        }
        if let err = coordErr ?? ioErr { throw err }
    }

    var copyItem: (URL, URL) throws -> Void = { src, dst in
        let coordinator = NSFileCoordinator(filePresenter: nil)
        var coordErr: NSError?
        var ioErr: Error?
        coordinator.coordinate(readingItemAt: src, options: [], writingItemAt: dst, options: .forReplacing, error: &coordErr) { rURL, wURL in
            do {
                let fm = FileManager.default
                if fm.fileExists(atPath: wURL.path) {
                    try fm.removeItem(at: wURL)
                }
                try fm.copyItem(at: rURL, to: wURL)
            } catch {
                ioErr = error
            }
        }
        if let err = coordErr ?? ioErr { throw err }
    }

    var moveItem: (URL, URL) throws -> Void = { src, dst in
        let coordinator = NSFileCoordinator(filePresenter: nil)
        var coordErr: NSError?
        var ioErr: Error?
        coordinator.coordinate(writingItemAt: src, options: .forMoving, writingItemAt: dst, options: .forReplacing, error: &coordErr) { sURL, dURL in
            do {
                try FileManager.default.moveItem(at: sURL, to: dURL)
            } catch {
                ioErr = error
            }
        }
        if let err = coordErr ?? ioErr { throw err }
    }

    var removeItem: (URL) throws -> Void = { url in
        let coordinator = NSFileCoordinator(filePresenter: nil)
        var coordErr: NSError?
        var ioErr: Error?
        coordinator.coordinate(writingItemAt: url, options: .forDeleting, error: &coordErr) { target in
            do {
                try FileManager.default.removeItem(at: target)
            } catch {
                ioErr = error
            }
        }
        if let err = coordErr ?? ioErr { throw err }
    }

    var fileExists: (URL) -> Bool = { url in
        FileManager.default.fileExists(atPath: url.path)
    }

    var availableBytes: (DiskVolume) -> Int64? = { disk in
        if disk.capacityUnknown { return nil }
        let keys: Set<URLResourceKey> = [.volumeAvailableCapacityForImportantUsageKey, .volumeAvailableCapacityKey]
        var vals: URLResourceValues?
        let coordinator = NSFileCoordinator(filePresenter: nil)
        var coordErr: NSError?
        coordinator.coordinate(readingItemAt: disk.rootURL, options: [], error: &coordErr) { url in
            vals = try? url.resourceValues(forKeys: keys)
        }
        if vals == nil {
            vals = try? disk.rootURL.resourceValues(forKeys: keys)
        }
        if let v = vals?.volumeAvailableCapacityForImportantUsage, v > 0 {
            return Int64(v)
        }
        if let v = vals?.volumeAvailableCapacity, v > 0 {
            return Int64(v)
        }
        return disk.freeBytes > 0 ? disk.freeBytes : nil
    }

    static let live = ExecutorFileOps()
}

/// Recoverable, SHA-256 reference-verified Executor for iOS / iPadOS volumes.
final class Executor {
    private static let junkNames: Set<String> = [".DS_Store", "Thumbs.db", ".localized", "desktop.ini", ".nomedia"]

    private let settings: SorterSettings
    private let fileOps: ExecutorFileOps
    private let runId: String

    init(settings: SorterSettings, fileOps: ExecutorFileOps = .live) {
        self.settings = settings
        self.fileOps = fileOps
        let fmt = DateFormatter()
        fmt.locale = Locale(identifier: "en_US_POSIX")
        fmt.dateFormat = "yyyyMMdd-HHmmss"
        self.runId = fmt.string(from: Date())
    }

    func execute(
        plan: SortingPlan,
        cancel: CancelToken,
        progress: @escaping (Double?, String) -> Void
    ) -> ExecutionResult {
        let started = Date()
        var result = ExecutionResult()
        var stores: [String: MetadataStore] = [:]
        var touchedDirs: [(String, URL, String)] = [] // (diskId, rootURL, relDir)
        let diskById = Dictionary(uniqueKeysWithValues: plan.disks.map { ($0.id, $0) })

        if plan.cancelled {
            result.cancelled = true
            result.failed.append(("Execution", "Cannot execute a cancelled dry run."))
            result.durationSeconds = Date().timeIntervalSince(started)
            return result
        }
        if settings.backupToStaging && plan.staging == nil {
            result.failed.append(("Execution", "Backup to staging is enabled but no staging disk is selected."))
            result.durationSeconds = Date().timeIntervalSince(started)
            return result
        }

        defer {
            if settings.cleanupEmptyDirs {
                cleanupDirs(touchedDirs: touchedDirs)
            }
            for disk in plan.disks {
                if let store = stores[disk.id] {
                    if !result.cancelled {
                        store.writePolicyVersion(SortingConstants.policyVersion)
                    }
                    if let syncErr = store.closeAndSync() {
                        let msg = "\(disk.name): \(syncErr)"
                        result.reconciliationNeeded.append(msg)
                        result.failed.append(("\(disk.name):.disk-sort-meta", syncErr))
                    }
                }
            }
        }

        do {
            for disk in plan.disks {
                guard fileOps.fileExists(disk.rootURL) else {
                    throw ExecutorError.general("Disk '\(disk.name)' is no longer accessible.")
                }
                stores[disk.id] = try MetadataStore(diskRoot: disk.rootURL, createIfMissing: true)
            }
            if let staging = plan.staging, !fileOps.fileExists(staging.rootURL) {
                throw ExecutorError.general("Staging disk '\(staging.name)' is no longer accessible.")
            }

            let cross = plan.actions(of: .moveCrossDisk)
            let totalCrossBytes = max(Int64(1), cross.reduce(0) { $0 + $1.item.size })
            var doneCrossBytes: Int64 = 0

            progress(0.0, "Updating unchanged in-place files...")
            for action in plan.actions(of: .inPlace) {
                if cancel.isCancelled { throw CancellationError.cancelled }
                do {
                    try verifyMetadataUnchanged(action)
                    recordPlaced(action: action, finalRel: action.item.relPath, status: .placed, stores: stores)
                    result.markedInPlace += 1
                } catch is CancellationError {
                    throw CancellationError.cancelled
                } catch let ExecutorError.sourceChanged(msg) {
                    let srcLabel = "\(action.srcDiskName):\(action.item.relPath)"
                    result.skippedChanged.append(srcLabel)
                    journal(action: action, stores: stores, outcome: "skipped", detail: msg)
                } catch {
                    let srcLabel = "\(action.srcDiskName):\(action.item.relPath)"
                    result.failed.append((srcLabel, error.localizedDescription))
                    journal(action: action, stores: stores, outcome: "failed", detail: error.localizedDescription)
                }
            }

            let local = plan.actions(of: .duplicate, .moveSameDisk)
            for (idx, action) in local.enumerated() {
                if cancel.isCancelled { throw CancellationError.cancelled }
                progress(nil, "Reorganizing \(idx + 1)/\(local.count): \(action.item.name)")
                do {
                    try executeLocalMove(action: action, stores: stores, cancel: cancel, touchedDirs: &touchedDirs, result: &result)
                    result.done += 1
                } catch is CancellationError {
                    throw CancellationError.cancelled
                } catch let ExecutorError.sourceChanged(msg) {
                    let srcLabel = "\(action.srcDiskName):\(action.item.relPath)"
                    result.skippedChanged.append(srcLabel)
                    journal(action: action, stores: stores, outcome: "skipped", detail: msg)
                } catch {
                    let srcLabel = "\(action.srcDiskName):\(action.item.relPath)"
                    result.failed.append((srcLabel, error.localizedDescription))
                    journal(action: action, stores: stores, outcome: "failed", detail: error.localizedDescription)
                }
            }

            try executeCrossMoves(
                cross: cross,
                diskById: diskById,
                staging: plan.staging,
                stores: stores,
                cancel: cancel,
                totalCrossBytes: totalCrossBytes,
                doneCrossBytes: &doneCrossBytes,
                touchedDirs: &touchedDirs,
                result: &result,
                progress: progress
            )
        } catch is CancellationError {
            result.cancelled = true
        } catch {
            result.failed.append(("Execution", error.localizedDescription))
        }

        result.durationSeconds = Date().timeIntervalSince(started)
        progress(1.0, result.cancelled ? "Cancelled" : "Sorting complete")
        return result
    }

    private func executeLocalMove(
        action: PlannedAction,
        stores: [String: MetadataStore],
        cancel: CancelToken,
        touchedDirs: inout [(String, URL, String)],
        result: inout ExecutionResult
    ) throws {
        let refSha = try requireRefSha256(action)
        try verifySourceMatchesReference(
            srcURL: action.item.absURL,
            kind: action.item.kind,
            item: action.item,
            refSha: refSha,
            checkMetadata: true,
            cancel: cancel
        )

        var dstURL = action.dstURL
        let srcCanon = canonicalPath(action.item.absURL).lowercased()
        let dstCanon = canonicalPath(dstURL).lowercased()
        if fileOps.fileExists(dstURL) && srcCanon != dstCanon {
            dstURL = freeDest(dstURL)
        }
        let dstRel = relativePath(of: dstURL, under: action.dstRoot)
        let txId = String(UUID().uuidString.prefix(16))

        try fileOps.createDirectory(dstURL.deletingLastPathComponent())
        recordTxBoth(
            txId: txId, action: action,
            srcDiskKey: action.item.diskId, srcRel: action.item.relPath,
            dstDiskKey: action.dstDiskId, dstRel: dstRel,
            refSha256: refSha, state: .sourceRevalidated, stores: stores
        )
        recordTxBoth(
            txId: txId, action: action,
            srcDiskKey: action.item.diskId, srcRel: action.item.relPath,
            dstDiskKey: action.dstDiskId, dstRel: dstRel,
            refSha256: refSha, state: .sourceDeleteStarted, stores: stores
        )

        do {
            try fileOps.moveItem(action.item.absURL, dstURL)
        } catch {
            // If a Files provider partially copied & verified dst while failing to unlink src, keep verified dst!
            if fileOps.fileExists(dstURL),
               let dstSha = try? Hashing.computeSha256(dstURL, kind: action.item.kind, cancel: cancel),
               dstSha == refSha {
                let status: RecordStatus = action.action == .duplicate ? .duplicate : .placed
                recordDestinationOnly(action: action, finalURL: dstURL, finalRel: dstRel, status: status, refSha: refSha, stores: stores)
                let detail = "BOTH_COPIES_RETAINED: verified copy at \(action.dstDiskName):\(dstRel); source move error: \(error.localizedDescription)"
                recordTxBoth(
                    txId: txId, action: action,
                    srcDiskKey: action.item.diskId, srcRel: action.item.relPath,
                    dstDiskKey: action.dstDiskId, dstRel: dstRel,
                    refSha256: refSha, state: .needsReconciliation, detail: detail, stores: stores
                )
                result.reconciliationNeeded.append("\(action.srcDiskName):\(action.item.relPath) -> \(action.dstDiskName):\(dstRel) (\(detail))")
            }
            throw error
        }

        let postMoveSha = try Hashing.computeSha256(dstURL, kind: action.item.kind, cancel: cancel)
        if postMoveSha != refSha {
            let detail = "Destination SHA-256 mismatch after local move (\(dstRel)); original move requires inspection"
            recordTxBoth(
                txId: txId, action: action,
                srcDiskKey: action.item.diskId, srcRel: action.item.relPath,
                dstDiskKey: action.dstDiskId, dstRel: dstRel,
                refSha256: refSha, state: .needsReconciliation, detail: detail, stores: stores
            )
            result.reconciliationNeeded.append("\(action.dstDiskName):\(dstRel) (\(detail))")
            throw ExecutorError.verificationFailed(detail)
        }

        recordTxBoth(
            txId: txId, action: action,
            srcDiskKey: action.item.diskId, srcRel: action.item.relPath,
            dstDiskKey: action.dstDiskId, dstRel: dstRel,
            refSha256: refSha, state: .sourceDeleteCompleted, stores: stores
        )
        let parent = (action.item.relPath as NSString).deletingLastPathComponent
        if !parent.isEmpty {
            touchedDirs.append((action.item.diskId, action.item.diskRoot, parent))
        }
        let status: RecordStatus = action.action == .duplicate ? .duplicate : .placed
        recordPlaced(action: action, finalRel: dstRel, status: status, stores: stores)
        recordTxBoth(
            txId: txId, action: action,
            srcDiskKey: action.item.diskId, srcRel: action.item.relPath,
            dstDiskKey: action.dstDiskId, dstRel: dstRel,
            refSha256: refSha, state: .inventoryCommitted, stores: stores
        )
        journal(action: action, stores: stores, outcome: "done", detail: dstRel)
    }

    private func executeCrossMoves(
        cross: [PlannedAction],
        diskById: [String: DiskVolume],
        staging: DiskVolume?,
        stores: [String: MetadataStore],
        cancel: CancelToken,
        totalCrossBytes: Int64,
        doneCrossBytes: inout Int64,
        touchedDirs: inout [(String, URL, String)],
        result: inout ExecutionResult,
        progress: @escaping (Double?, String) -> Void
    ) throws {
        var pending = cross.sorted(by: { $0.item.size > $1.item.size })
        var parked: [UUID: URL] = [:]

        while !pending.isEmpty {
            if cancel.isCancelled { throw CancellationError.cancelled }
            var progressed = false
            var remaining: [PlannedAction] = []

            for action in pending {
                if cancel.isCancelled { throw CancellationError.cancelled }
                guard let dstDisk = diskById[action.dstDiskId] else {
                    result.failed.append(("\(action.srcDiskName):\(action.item.relPath)", "Unknown destination disk"))
                    continue
                }
                if !hasSpace(disk: dstDisk, bytes: action.item.size) {
                    remaining.append(action)
                    continue
                }
                progressed = true
                progress(min(0.99, Double(doneCrossBytes) / Double(totalCrossBytes)), "Moving \(action.item.name)...")
                let stagedURL = parked.removeValue(forKey: action.id)
                do {
                    let completed = try executeSingleCrossMove(
                        action: action,
                        stagedSrcURL: stagedURL,
                        staging: staging,
                        stores: stores,
                        cancel: cancel,
                        touchedDirs: &touchedDirs,
                        result: &result
                    )
                    if completed {
                        result.done += 1
                        result.bytesMoved += action.item.size
                        doneCrossBytes += action.item.size
                    }
                } catch is CancellationError {
                    throw CancellationError.cancelled
                } catch let ExecutorError.sourceChanged(msg) {
                    let srcLabel = "\(action.srcDiskName):\(action.item.relPath)"
                    result.skippedChanged.append(srcLabel)
                    journal(action: action, stores: stores, outcome: "skipped", detail: msg)
                } catch {
                    let srcLabel = "\(action.srcDiskName):\(action.item.relPath)"
                    result.failed.append((srcLabel, error.localizedDescription))
                    journal(action: action, stores: stores, outcome: "failed", detail: error.localizedDescription)
                }
            }

            pending = remaining
            if progressed || pending.isEmpty { continue }

            // Deadlock breaking via optional staging volume
            if let staging {
                var blockedBySrc: [String: Int] = [:]
                for a in pending { blockedBySrc[a.dstDiskId, default: 0] += 1 }
                let candidates = pending
                    .filter { parked[$0.id] == nil && hasSpace(disk: staging, bytes: $0.item.size) }
                    .sorted { a, b in
                        let ba = blockedBySrc[a.item.diskId, default: 0]
                        let bb = blockedBySrc[b.item.diskId, default: 0]
                        if ba != bb { return ba > bb }
                        return a.item.size > b.item.size
                    }
                if let victim = candidates.first {
                    do {
                        let staged = try parkToStaging(
                            action: victim,
                            staging: staging,
                            stores: stores,
                            cancel: cancel,
                            touchedDirs: &touchedDirs,
                            result: &result
                        )
                        parked[victim.id] = staged
                        continue
                    } catch is CancellationError {
                        throw CancellationError.cancelled
                    } catch {
                        // Fall through to reporting unplaceable items
                    }
                }
            }

            for action in pending {
                let stagedWhere = parked[action.id].map { relativePath(of: $0, under: staging?.rootURL ?? $0) }
                if let stagedWhere {
                    result.leftOnStaging.append(stagedWhere)
                }
                let reason = (diskById[action.dstDiskId]?.capacityUnknown == true)
                    ? "capacity unavailable via Files provider for \(action.dstDiskName)"
                    : "not enough free space on \(action.dstDiskName)"
                let detail = stagedWhere.map { "\(reason) (file is safe on staging: \($0))" } ?? reason
                result.failed.append(("\(action.srcDiskName):\(action.item.relPath)", detail))
            }
            break
        }
    }

    private func executeSingleCrossMove(
        action: PlannedAction,
        stagedSrcURL: URL?,
        staging: DiskVolume?,
        stores: [String: MetadataStore],
        cancel: CancelToken,
        touchedDirs: inout [(String, URL, String)],
        result: inout ExecutionResult
    ) throws -> Bool {
        let refSha = try requireRefSha256(action)
        let activeSrcURL = stagedSrcURL ?? action.item.absURL
        let activeSrcDiskKey = stagedSrcURL != nil ? "__staging__" : action.item.diskId
        let activeSrcRel = stagedSrcURL.map { relativePath(of: $0, under: staging?.rootURL ?? $0) } ?? action.item.relPath
        let fromStaging = stagedSrcURL != nil

        try verifySourceMatchesReference(
            srcURL: activeSrcURL,
            kind: action.item.kind,
            item: action.item,
            refSha: refSha,
            checkMetadata: !fromStaging,
            cancel: cancel
        )

        let txId = String(UUID().uuidString.prefix(16))
        recordTxBoth(
            txId: txId, action: action,
            srcDiskKey: activeSrcDiskKey, srcRel: activeSrcRel,
            dstDiskKey: action.dstDiskId, dstRel: action.dstRel,
            refSha256: refSha, state: .copyStarted, stores: stores
        )

        let dstURL = freeDest(action.dstURL)
        let dstParent = dstURL.deletingLastPathComponent()
        try fileOps.createDirectory(dstParent)
        let tmpName = "\(SortingConstants.partialPrefix)\(UUID().uuidString.prefix(8))-\(action.item.name)"
        let tmpURL = dstParent.appendingPathComponent(tmpName)

        do {
            try fileOps.copyItem(activeSrcURL, tmpURL)
            let copiedSha = try Hashing.computeSha256(tmpURL, kind: action.item.kind, cancel: cancel)
            if copiedSha != refSha {
                throw ExecutorError.verificationFailed("Destination copy SHA-256 does not match approved dry-run reference")
            }
            try fileOps.moveItem(tmpURL, dstURL)
        } catch {
            if fileOps.fileExists(tmpURL) { try? fileOps.removeItem(tmpURL) }
            throw error
        }

        let postPromoteSha = try Hashing.computeSha256(dstURL, kind: action.item.kind, cancel: cancel)
        if postPromoteSha != refSha {
            if fileOps.fileExists(dstURL) { try? fileOps.removeItem(dstURL) }
            throw ExecutorError.verificationFailed("Destination SHA-256 verification failed after promote")
        }

        let dstRel = relativePath(of: dstURL, under: action.dstRoot)
        recordTxBoth(
            txId: txId, action: action,
            srcDiskKey: activeSrcDiskKey, srcRel: activeSrcRel,
            dstDiskKey: action.dstDiskId, dstRel: dstRel,
            refSha256: refSha, state: .destinationVerified, stores: stores
        )

        if settings.backupToStaging && !fromStaging, let staging {
            do {
                try copyVerifiedBackup(action: action, srcURL: activeSrcURL, staging: staging, refSha: refSha, cancel: cancel)
            } catch {
                let srcIntact = ((try? Hashing.computeSha256(activeSrcURL, kind: action.item.kind, cancel: cancel)) == refSha)
                if srcIntact && fileOps.fileExists(dstURL) {
                    try? fileOps.removeItem(dstURL)
                }
                throw error
            }
        }

        do {
            try verifySourceMatchesReference(
                srcURL: activeSrcURL,
                kind: action.item.kind,
                item: action.item,
                refSha: refSha,
                checkMetadata: !fromStaging,
                cancel: cancel
            )
        } catch let ExecutorError.sourceChanged(msg) {
            // Only remove unlinked destination copy if confirmed original source still exists.
            if fileOps.fileExists(activeSrcURL) && fileOps.fileExists(dstURL) {
                try? fileOps.removeItem(dstURL)
            }
            throw ExecutorError.sourceChanged(msg)
        }

        recordTxBoth(
            txId: txId, action: action,
            srcDiskKey: activeSrcDiskKey, srcRel: activeSrcRel,
            dstDiskKey: action.dstDiskId, dstRel: dstRel,
            refSha256: refSha, state: .sourceRevalidated, stores: stores
        )
        recordTxBoth(
            txId: txId, action: action,
            srcDiskKey: activeSrcDiskKey, srcRel: activeSrcRel,
            dstDiskKey: action.dstDiskId, dstRel: dstRel,
            refSha256: refSha, state: .sourceDeleteStarted, stores: stores
        )

        // IRREVERSIBLE POINT: Once source deletion starts, NEVER delete the verified destination copy!
        do {
            try fileOps.removeItem(activeSrcURL)
        } catch {
            let srcStillThere = fileOps.fileExists(activeSrcURL)
            let detail = srcStillThere
                ? "BOTH_COPIES_RETAINED: verified copy preserved at \(action.dstDiskName):\(dstRel), source remains at \(action.srcDiskName):\(activeSrcRel) (\(error.localizedDescription))"
                : "PARTIAL_OR_UNCERTAIN_DELETE: verified copy preserved at \(action.dstDiskName):\(dstRel), source deletion returned error (\(error.localizedDescription))"
            recordDestinationOnly(action: action, finalURL: dstURL, finalRel: dstRel, status: .placed, refSha: refSha, stores: stores)
            recordTxBoth(
                txId: txId, action: action,
                srcDiskKey: activeSrcDiskKey, srcRel: activeSrcRel,
                dstDiskKey: action.dstDiskId, dstRel: dstRel,
                refSha256: refSha, state: .needsReconciliation, detail: detail, stores: stores
            )
            journal(action: action, stores: stores, outcome: "needs_reconciliation", detail: detail)
            let entryMsg = "\(action.srcDiskName):\(activeSrcRel) -> \(action.dstDiskName):\(dstRel) (\(detail))"
            result.reconciliationNeeded.append(entryMsg)
            result.failed.append(("\(action.srcDiskName):\(action.item.relPath)", detail))
            return false
        }

        recordTxBoth(
            txId: txId, action: action,
            srcDiskKey: activeSrcDiskKey, srcRel: activeSrcRel,
            dstDiskKey: action.dstDiskId, dstRel: dstRel,
            refSha256: refSha, state: .sourceDeleteCompleted, stores: stores
        )

        if !fromStaging {
            let parent = (action.item.relPath as NSString).deletingLastPathComponent
            if !parent.isEmpty {
                touchedDirs.append((action.item.diskId, action.item.diskRoot, parent))
            }
        }
        recordPlaced(action: action, finalRel: dstRel, status: .placed, stores: stores)
        recordTxBoth(
            txId: txId, action: action,
            srcDiskKey: activeSrcDiskKey, srcRel: activeSrcRel,
            dstDiskKey: action.dstDiskId, dstRel: dstRel,
            refSha256: refSha, state: .inventoryCommitted, stores: stores
        )
        journal(action: action, stores: stores, outcome: "done", detail: dstRel)
        return true
    }

    private func parkToStaging(
        action: PlannedAction,
        staging: DiskVolume,
        stores: [String: MetadataStore],
        cancel: CancelToken,
        touchedDirs: inout [(String, URL, String)],
        result: inout ExecutionResult
    ) throws -> URL {
        let refSha = try requireRefSha256(action)
        try verifySourceMatchesReference(
            srcURL: action.item.absURL,
            kind: action.item.kind,
            item: action.item,
            refSha: refSha,
            checkMetadata: true,
            cancel: cancel
        )

        let srcParent = (action.item.relPath as NSString).deletingLastPathComponent
        var stagingDir = staging.rootURL
            .appendingPathComponent(".sds-staging", isDirectory: true)
            .appendingPathComponent(runId, isDirectory: true)
            .appendingPathComponent(action.srcDiskName, isDirectory: true)
        if !srcParent.isEmpty {
            stagingDir = stagingDir.appendingPathComponent(srcParent, isDirectory: true)
        }
        try fileOps.createDirectory(stagingDir)

        let txId = String(UUID().uuidString.prefix(16))
        let dstURL = freeDest(stagingDir.appendingPathComponent(action.item.name))
        let stagedRel = relativePath(of: dstURL, under: staging.rootURL)

        stores[action.item.diskId]?.recordTx(
            txId: txId, runId: runId, action: "park",
            srcDiskKey: action.item.diskId, srcRel: action.item.relPath,
            dstDiskKey: "__staging__", dstRel: stagedRel,
            itemKind: action.item.kind, refSha256: refSha, state: .copyStarted
        )

        let tmpURL = stagingDir.appendingPathComponent("\(SortingConstants.partialPrefix)\(UUID().uuidString.prefix(8))-\(action.item.name)")
        do {
            try fileOps.copyItem(action.item.absURL, tmpURL)
            if (try Hashing.computeSha256(tmpURL, kind: action.item.kind, cancel: cancel)) != refSha {
                throw ExecutorError.verificationFailed("Staging copy SHA-256 verification failed")
            }
            try fileOps.moveItem(tmpURL, dstURL)
        } catch {
            if fileOps.fileExists(tmpURL) { try? fileOps.removeItem(tmpURL) }
            throw error
        }

        if (try Hashing.computeSha256(dstURL, kind: action.item.kind, cancel: cancel)) != refSha {
            if fileOps.fileExists(dstURL) { try? fileOps.removeItem(dstURL) }
            throw ExecutorError.verificationFailed("Staging promoted copy SHA-256 verification failed")
        }

        stores[action.item.diskId]?.recordTx(
            txId: txId, runId: runId, action: "park",
            srcDiskKey: action.item.diskId, srcRel: action.item.relPath,
            dstDiskKey: "__staging__", dstRel: stagedRel,
            itemKind: action.item.kind, refSha256: refSha, state: .destinationVerified
        )

        do {
            try verifySourceMatchesReference(
                srcURL: action.item.absURL,
                kind: action.item.kind,
                item: action.item,
                refSha: refSha,
                checkMetadata: true,
                cancel: cancel
            )
        } catch let ExecutorError.sourceChanged(msg) {
            if fileOps.fileExists(action.item.absURL) && fileOps.fileExists(dstURL) {
                try? fileOps.removeItem(dstURL)
            }
            throw ExecutorError.sourceChanged(msg)
        }

        stores[action.item.diskId]?.recordTx(
            txId: txId, runId: runId, action: "park",
            srcDiskKey: action.item.diskId, srcRel: action.item.relPath,
            dstDiskKey: "__staging__", dstRel: stagedRel,
            itemKind: action.item.kind, refSha256: refSha, state: .sourceDeleteStarted
        )

        do {
            try fileOps.removeItem(action.item.absURL)
        } catch {
            let detail = "BOTH_COPIES_RETAINED: verified staged copy at staging:\(stagedRel), source remains at \(action.item.relPath) (\(error.localizedDescription))"
            stores[action.item.diskId]?.recordTx(
                txId: txId, runId: runId, action: "park",
                srcDiskKey: action.item.diskId, srcRel: action.item.relPath,
                dstDiskKey: "__staging__", dstRel: stagedRel,
                itemKind: action.item.kind, refSha256: refSha, state: .needsReconciliation, detail: detail
            )
            result.reconciliationNeeded.append("\(action.srcDiskName):\(action.item.relPath) -> staging:\(stagedRel) (\(detail))")
            throw ExecutorError.general(detail)
        }

        if !srcParent.isEmpty {
            touchedDirs.append((action.item.diskId, action.item.diskRoot, srcParent))
        }
        if let srcStore = stores[action.item.diskId] {
            srcStore.delete(relPath: action.item.relPath)
            srcStore.appendHistory(action: "park", src: action.item.relPath, dst: stagedRel, hash: refSha, size: action.item.size, result: "done")
            srcStore.recordTx(
                txId: txId, runId: runId, action: "park",
                srcDiskKey: action.item.diskId, srcRel: action.item.relPath,
                dstDiskKey: "__staging__", dstRel: stagedRel,
                itemKind: action.item.kind, refSha256: refSha, state: .inventoryCommitted
            )
        }
        return dstURL
    }

    private func copyVerifiedBackup(
        action: PlannedAction,
        srcURL: URL,
        staging: DiskVolume,
        refSha: String,
        cancel: CancelToken
    ) throws {
        guard hasSpace(disk: staging, bytes: action.item.size) else {
            throw ExecutorError.general("Not enough space on staging disk for backup copy")
        }
        let backupDir = staging.rootURL
            .appendingPathComponent("\(settings.libraryRoot)-Backup", isDirectory: true)
            .appendingPathComponent(runId, isDirectory: true)
            .appendingPathComponent(action.srcDiskName, isDirectory: true)
        try fileOps.createDirectory(backupDir)
        let tmpURL = backupDir.appendingPathComponent("\(SortingConstants.partialPrefix)\(UUID().uuidString.prefix(8))-\(action.item.name)")
        let backupDst = freeDest(backupDir.appendingPathComponent(action.item.name))
        do {
            try fileOps.copyItem(srcURL, tmpURL)
            if (try Hashing.computeSha256(tmpURL, kind: action.item.kind, cancel: cancel)) != refSha {
                throw ExecutorError.verificationFailed("Staging backup SHA-256 verification failed")
            }
            try fileOps.moveItem(tmpURL, backupDst)
            if (try Hashing.computeSha256(backupDst, kind: action.item.kind, cancel: cancel)) != refSha {
                if fileOps.fileExists(backupDst) { try? fileOps.removeItem(backupDst) }
                throw ExecutorError.verificationFailed("Staging backup promoted SHA-256 verification failed")
            }
        } catch {
            if fileOps.fileExists(tmpURL) { try? fileOps.removeItem(tmpURL) }
            throw error
        }
    }

    private func requireRefSha256(_ action: PlannedAction) throws -> String {
        guard let ref = action.item.refSha256, Hashing.isSha256Digest(ref) else {
            throw ExecutorError.verificationFailed("Missing approved SHA-256 reference digest from dry run")
        }
        return ref
    }

    private func verifyMetadataUnchanged(_ action: PlannedAction) throws {
        guard fileOps.fileExists(action.item.absURL) else {
            throw ExecutorError.sourceChanged("Source disappeared since dry run")
        }
        if action.item.kind == .bundle {
            let stats = DiskScanner.bundleStats(url: action.item.absURL)
            if stats.size != action.item.size || stats.newestNs != action.item.mtimeNs {
                throw ExecutorError.sourceChanged("Bundle changed since dry run")
            }
        } else {
            let vals = try action.item.absURL.resourceValues(forKeys: [.fileSizeKey, .contentModificationDateKey])
            let size = Int64(vals.fileSize ?? 0)
            let mtimeNs = Int64((vals.contentModificationDate?.timeIntervalSince1970 ?? 0) * 1_000_000_000.0)
            if size != action.item.size || mtimeNs != action.item.mtimeNs {
                throw ExecutorError.sourceChanged("File changed since dry run")
            }
        }
    }

    private func verifySourceMatchesReference(
        srcURL: URL,
        kind: ItemKind,
        item: ScannedItem,
        refSha: String,
        checkMetadata: Bool,
        cancel: CancelToken
    ) throws {
        guard fileOps.fileExists(srcURL) else {
            throw ExecutorError.sourceChanged("Source no longer exists")
        }
        if checkMetadata {
            if kind == .bundle {
                let stats = DiskScanner.bundleStats(url: srcURL)
                if stats.size != item.size || stats.newestNs != item.mtimeNs {
                    throw ExecutorError.sourceChanged("Bundle content changed since dry run")
                }
            } else {
                let vals = try srcURL.resourceValues(forKeys: [.fileSizeKey, .contentModificationDateKey])
                let size = Int64(vals.fileSize ?? 0)
                let mtimeNs = Int64((vals.contentModificationDate?.timeIntervalSince1970 ?? 0) * 1_000_000_000.0)
                if size != item.size || mtimeNs != item.mtimeNs {
                    throw ExecutorError.sourceChanged("File size or modification time changed since dry run")
                }
            }
        }
        let liveSha = try Hashing.computeSha256(srcURL, kind: kind, cancel: cancel)
        if liveSha != refSha {
            throw ExecutorError.sourceChanged("Source SHA-256 no longer matches approved dry-run reference")
        }
    }

    private func hasSpace(disk: DiskVolume, bytes: Int64) -> Bool {
        guard let free = fileOps.availableBytes(disk) else { return false }
        return (free - settings.execMarginBytes) >= bytes
    }

    private func recordTxBoth(
        txId: String,
        action: PlannedAction,
        srcDiskKey: String,
        srcRel: String,
        dstDiskKey: String,
        dstRel: String,
        refSha256: String?,
        state: TxState,
        detail: String = "",
        stores: [String: MetadataStore]
    ) {
        var seen = Set<ObjectIdentifier>()
        for key in [srcDiskKey, dstDiskKey] {
            if let st = stores[key], seen.insert(ObjectIdentifier(st)).inserted {
                st.recordTx(
                    txId: txId, runId: runId, action: action.action.rawValue,
                    srcDiskKey: srcDiskKey, srcRel: srcRel,
                    dstDiskKey: dstDiskKey, dstRel: dstRel,
                    itemKind: action.item.kind, refSha256: refSha256, state: state, detail: detail
                )
            }
        }
    }

    private func recordDestinationOnly(
        action: PlannedAction,
        finalURL: URL,
        finalRel: String,
        status: RecordStatus,
        refSha: String,
        stores: [String: MetadataStore]
    ) {
        let size: Int64
        let mtimeNs: Int64
        if action.item.kind == .bundle {
            let stats = DiskScanner.bundleStats(url: finalURL)
            size = stats.size
            mtimeNs = stats.newestNs
        } else {
            let vals = try? finalURL.resourceValues(forKeys: [.fileSizeKey, .contentModificationDateKey])
            size = Int64(vals?.fileSize ?? Int(action.item.size))
            mtimeNs = vals?.contentModificationDate.map { Int64($0.timeIntervalSince1970 * 1_000_000_000.0) } ?? action.item.mtimeNs
        }
        stores[action.dstDiskId]?.upsert(
            relPath: finalRel, kind: action.item.kind, size: size, mtimeNs: mtimeNs,
            hash: action.item.hash ?? refSha, refSha256: refSha,
            mime: action.item.analysis?.mime, category: action.category,
            targetRel: finalRel, status: status,
            policyVersion: SortingConstants.policyVersion, analysis: action.item.analysis
        )
    }

    private func recordPlaced(
        action: PlannedAction,
        finalRel: String,
        status: RecordStatus,
        stores: [String: MetadataStore]
    ) {
        if action.item.diskId != action.dstDiskId || finalRel != action.item.relPath {
            stores[action.item.diskId]?.delete(relPath: action.item.relPath)
        }
        recordDestinationOnly(
            action: action,
            finalURL: action.dstRoot.appendingPathComponent(finalRel),
            finalRel: finalRel,
            status: status,
            refSha: action.item.refSha256 ?? action.item.hash ?? "",
            stores: stores
        )
    }

    private func journal(action: PlannedAction, stores: [String: MetadataStore], outcome: String, detail: String) {
        stores[action.item.diskId]?.appendHistory(
            action: action.action.rawValue,
            src: action.item.relPath,
            dst: "\(action.dstDiskName):\(action.dstRel)",
            hash: action.item.refSha256 ?? action.item.hash,
            size: action.item.size,
            result: outcome,
            detail: detail
        )
    }

    private func canonicalPath(_ url: URL) -> String {
        url.standardizedFileURL.resolvingSymlinksInPath().path
    }

    private func relativePath(of url: URL, under root: URL) -> String {
        let rPath = canonicalPath(root)
        let normRoot = rPath.hasSuffix("/") ? String(rPath.dropLast()) : rPath
        let uPath = canonicalPath(url)
        let prefix = normRoot + "/"
        if uPath.hasPrefix(prefix) {
            return String(uPath.dropFirst(prefix.count))
        }
        return url.lastPathComponent
    }

    private func freeDest(_ url: URL) -> URL {
        if !fileOps.fileExists(url) { return url }
        var n = 2
        while true {
            let next = url.deletingLastPathComponent().appendingPathComponent(PathSanitizer.numberedName(url.lastPathComponent, number: n))
            if !fileOps.fileExists(next) { return next }
            n += 1
        }
    }

    private func cleanupDirs(touchedDirs: [(String, URL, String)]) {
        let fm = FileManager.default
        let protected: Set<String> = ["", settings.libraryRoot, settings.toDeleteRoot, SortingConstants.metaDirName]
        var seen = Set<String>()
        let sorted = touchedDirs.sorted { $0.2.filter { $0 == "/" }.count > $1.2.filter { $0 == "/" }.count }
        for (diskId, rootURL, relDir) in sorted {
            var current = relDir
            while !current.isEmpty && !protected.contains(current) {
                let key = "\(diskId)::\(current)"
                if !seen.insert(key).inserted { break }
                let dirURL = rootURL.appendingPathComponent(current, isDirectory: true)
                guard let entries = try? fm.contentsOfDirectory(atPath: dirURL.path) else { break }
                if entries.contains(where: { !Self.junkNames.contains($0) }) { break }
                for junk in entries {
                    try? fileOps.removeItem(dirURL.appendingPathComponent(junk))
                }
                do {
                    try fileOps.removeItem(dirURL)
                } catch {
                    break
                }
                current = (current as NSString).deletingLastPathComponent
            }
        }
    }
}
