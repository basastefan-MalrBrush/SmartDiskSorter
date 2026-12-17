import XCTest
@testable import SmartDiskSorter

final class SmartDiskSorterSafetyTests: XCTestCase {
    private var tempRoot: URL!

    override func setUpWithError() throws {
        tempRoot = FileManager.default.temporaryDirectory
            .appendingPathComponent("sds-ios-tests-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: tempRoot, withIntermediateDirectories: true)
    }

    override func tearDownWithError() throws {
        if let tempRoot, FileManager.default.fileExists(atPath: tempRoot.path) {
            try? FileManager.default.removeItem(at: tempRoot)
        }
    }

    private func makeVolume(id: String, name: String, totalGB: Int64, freeGB: Int64, capacityUnknown: Bool = false) throws -> DiskVolume {
        let dir = tempRoot.appendingPathComponent(name, isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let total = totalGB * 1024 * 1024 * 1024
        let free = freeGB * 1024 * 1024 * 1024
        return DiskVolume(
            id: id,
            name: name,
            rootURL: dir,
            totalBytes: total,
            freeBytes: free,
            usedBytes: max(0, total - free),
            isRemovable: true,
            isInternal: false,
            isWritable: true,
            fileSystem: "APFS",
            isSecurityScopedBookmark: false,
            capacityUnknown: capacityUnknown,
            capabilityWarning: capacityUnknown ? "Free/total capacity unavailable" : nil
        )
    }

    func testDeterministicBundleHashIncludesRelativePathsAndSymlinkTargets() throws {
        let bundle = tempRoot.appendingPathComponent("Demo.xcodeproj", isDirectory: true)
        let sub = bundle.appendingPathComponent("Sub", isDirectory: true)
        try FileManager.default.createDirectory(at: sub, withIntermediateDirectories: true)
        try Data("alpha".utf8).write(to: bundle.appendingPathComponent("a.txt"))
        try Data("beta".utf8).write(to: sub.appendingPathComponent("b.txt"))
        try FileManager.default.createSymbolicLink(
            atPath: bundle.appendingPathComponent("link.txt").path,
            withDestinationPath: "a.txt"
        )

        let h1 = try Hashing.hashBundle(bundle)
        XCTAssertTrue(h1.hasPrefix("bundle-sha256:"))

        // Rename nested file with identical contents -> hash MUST change
        try FileManager.default.moveItem(
            at: sub.appendingPathComponent("b.txt"),
            to: sub.appendingPathComponent("renamed.txt")
        )
        let h2 = try Hashing.hashBundle(bundle)
        XCTAssertNotEqual(h1, h2)

        // Mutate symlink target -> hash MUST change
        try FileManager.default.removeItem(at: bundle.appendingPathComponent("link.txt"))
        try FileManager.default.createSymbolicLink(
            atPath: bundle.appendingPathComponent("link.txt").path,
            withDestinationPath: "other.txt"
        )
        let h3 = try Hashing.hashBundle(bundle)
        XCTAssertNotEqual(h2, h3)
    }

    func testAllocatorPrefersLargestDiskForLargestUnits() {
        let small = AllocDiskCapacity(key: "small", total: 100 * 1024 * 1024, free: 90 * 1024 * 1024, reserve: 5 * 1024 * 1024)
        let large = AllocDiskCapacity(key: "large", total: 1000 * 1024 * 1024, free: 900 * 1024 * 1024, reserve: 50 * 1024 * 1024)
        let bigUnit = AllocUnit(key: "big", size: 40 * 1024 * 1024, currentDisk: "small", bytesByDisk: ["small": 40 * 1024 * 1024])
        let tinyUnit = AllocUnit(key: "tiny", size: 1024, currentDisk: "large", bytesByDisk: ["large": 1024])

        let res = Allocator.allocate(
            units: [bigUnit, tinyUnit],
            disks: [small, large],
            bandSizes: [bigUnit.size, tinyUnit.size]
        )
        XCTAssertEqual(res.assignment["big"], "large")
        XCTAssertEqual(res.assignment["tiny"], "small")
    }

    func testPlannerEstablishesRefSha256AndSurfacesOpenTransactions() throws {
        let vol = try makeVolume(id: "d1", name: "DriveOne", totalGB: 100, freeGB: 80)
        let sample = vol.rootURL.appendingPathComponent("photo.jpg")
        try Data([0xFF, 0xD8, 0xFF, 0xE0, 0x00, 0x10]).write(to: sample)

        let store = try MetadataStore(diskRoot: vol.rootURL, createIfMissing: true)
        store.recordTx(
            txId: "tx-open-1",
            runId: "20261217-010000",
            action: "move_cross_disk",
            srcDiskKey: "d1",
            srcRel: "old.jpg",
            dstDiskKey: "d2",
            dstRel: "SmartSorted/Photo/old.jpg",
            itemKind: .file,
            refSha256: "sha256:abc",
            state: .sourceDeleteStarted,
            detail: "interrupted"
        )
        store.close()

        let settings = SorterSettings()
        let plan = try Planner(settings: settings).plan(disks: [vol], staging: nil, cancel: CancelToken()) { _, _ in }

        XCTAssertFalse(plan.actions.isEmpty)
        for action in plan.actions {
            XCTAssertTrue(Hashing.isSha256Digest(action.item.refSha256))
        }
        XCTAssertTrue(plan.warnings.contains { $0.contains("unresolved transaction") })
    }

    func testExecutorRejectsMissingRefSha256() throws {
        let d1 = try makeVolume(id: "d1", name: "Src", totalGB: 100, freeGB: 80)
        let d2 = try makeVolume(id: "d2", name: "Dst", totalGB: 200, freeGB: 150)
        let srcFile = d1.rootURL.appendingPathComponent("doc.txt")
        let payload = Data("hello world".utf8)
        try payload.write(to: srcFile)

        let item = ScannedItem(diskId: d1.id, diskRoot: d1.rootURL, relPath: "doc.txt", kind: .file, size: Int64(payload.count), mtimeNs: 100)
        item.refSha256 = nil
        item.hash = "xxh3:notsha256"

        let action = PlannedAction(
            action: .moveCrossDisk,
            item: item,
            srcDiskName: d1.name,
            dstDiskId: d2.id,
            dstDiskName: d2.name,
            dstRoot: d2.rootURL,
            dstRel: "SmartSorted/Documents/doc.txt",
            category: "Documents",
            reason: "test",
            renamedDueToConflict: false,
            duplicateOf: nil
        )
        var plan = SortingPlan(disks: [d1, d2], staging: nil)
        plan.actions = [action]

        let res = Executor(settings: SorterSettings()).execute(plan: plan, cancel: CancelToken()) { _, _ in }
        XCTAssertEqual(res.done, 0)
        XCTAssertFalse(res.failed.isEmpty)
        XCTAssertTrue(FileManager.default.fileExists(atPath: srcFile.path))
    }

    func testExecutorAbortsOnSameSizeAndMtimeTampering() throws {
        let d1 = try makeVolume(id: "d1", name: "Src", totalGB: 100, freeGB: 80)
        let d2 = try makeVolume(id: "d2", name: "Dst", totalGB: 200, freeGB: 150)
        let srcFile = d1.rootURL.appendingPathComponent("notes.txt")
        let original = Data("AAAA1111".utf8)
        try original.write(to: srcFile)

        let fixedDate = Date(timeIntervalSince1970: 1_700_000_000)
        try FileManager.default.setAttributes([.modificationDate: fixedDate], ofItemAtPath: srcFile.path)

        let settings = SorterSettings()
        let plan = try Planner(settings: settings).plan(disks: [d1, d2], staging: nil, cancel: CancelToken()) { _, _ in }
        guard let moveAction = plan.actions.first(where: { $0.item.name == "notes.txt" && $0.action != .inPlace }) else {
            return XCTFail("Expected non-inplace action")
        }

        // Tamper bytes while keeping exact length and mtime
        try Data("BBBB2222".utf8).write(to: srcFile)
        try FileManager.default.setAttributes([.modificationDate: fixedDate], ofItemAtPath: srcFile.path)

        let res = Executor(settings: settings).execute(plan: plan, cancel: CancelToken()) { _, _ in }
        XCTAssertEqual(res.done, 0)
        XCTAssertFalse(res.skippedChanged.isEmpty)
        XCTAssertEqual(try Data(contentsOf: srcFile), Data("BBBB2222".utf8))
        XCTAssertFalse(FileManager.default.fileExists(atPath: moveAction.dstURL.path))
    }

    func testSourceDeleteFailurePreservesVerifiedDestinationAndMarksReconciliation() throws {
        let d1 = try makeVolume(id: "d1", name: "Src", totalGB: 50, freeGB: 40)
        let d2 = try makeVolume(id: "d2", name: "Dst", totalGB: 200, freeGB: 150)
        let srcFile = d1.rootURL.appendingPathComponent("important.bin")
        let payload = Data(repeating: 0x5A, count: 256 * 1024)
        try payload.write(to: srcFile)

        let settings = SorterSettings()
        let plan = try Planner(settings: settings).plan(disks: [d1, d2], staging: nil, cancel: CancelToken()) { _, _ in }
        guard let crossAction = plan.actions.first(where: { $0.item.name == "important.bin" }) else {
            return XCTFail("Expected planned action")
        }

        var ops = ExecutorFileOps.live
        let baseRemove = ops.removeItem
        ops.removeItem = { url in
            if url.standardizedFileURL.resolvingSymlinksInPath().path == srcFile.standardizedFileURL.resolvingSymlinksInPath().path {
                throw NSError(domain: "SimulatedIO", code: 13, userInfo: [NSLocalizedDescriptionKey: "Simulated unlink EACCES"])
            }
            try baseRemove(url)
        }
        ops.availableBytes = { disk in
            disk.freeBytes
        }

        let res = Executor(settings: settings, fileOps: ops).execute(plan: plan, cancel: CancelToken()) { _, _ in }
        XCTAssertFalse(res.reconciliationNeeded.isEmpty)
        XCTAssertTrue(FileManager.default.fileExists(atPath: srcFile.path))
        XCTAssertTrue(FileManager.default.fileExists(atPath: crossAction.dstURL.path))
        XCTAssertEqual(try Hashing.hashFile(crossAction.dstURL), crossAction.item.refSha256)

        let store = try MetadataStore(diskRoot: d1.rootURL, createIfMissing: false)
        defer { store.close() }
        let openTxs = store.listOpenTransactions()
        XCTAssertTrue(openTxs.contains { $0.state == TxState.needsReconciliation.rawValue })
    }
}
