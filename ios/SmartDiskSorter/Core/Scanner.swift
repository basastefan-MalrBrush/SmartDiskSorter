import Foundation

enum DiskScanner {
    private static let systemSkipNames: Set<String> = [
        ".DS_Store", ".Spotlight-V100", ".Trashes", ".fseventsd", ".TemporaryItems",
        "System Volume Information", "$RECYCLE.BIN", "Thumbs.db", "desktop.ini",
        SortingConstants.metaDirName,
    ]

    static func scan(
        disk: DiskVolume,
        settings: SorterSettings,
        cancel: CancelToken,
        onItem: (ScannedItem) -> Void,
        onSkipped: (SkippedEntry) -> Void
    ) throws {
        let fm = FileManager.default
        let canonicalRoot = disk.rootURL.standardizedFileURL.resolvingSymlinksInPath()
        let rawRoot = canonicalRoot.path
        let rootPath = rawRoot.hasSuffix("/") ? String(rawRoot.dropLast()) : rawRoot
        let rootPrefix = rootPath + "/"
        let toDeletePrefix = settings.toDeleteRoot.lowercased()
        let skipPrefixes = [SortingConstants.metaDirName.lowercased(), toDeletePrefix, ".sds-staging", ".trash"]

        guard let enumerator = fm.enumerator(
            at: canonicalRoot,
            includingPropertiesForKeys: [
                .isDirectoryKey, .isRegularFileKey, .isSymbolicLinkKey,
                .fileSizeKey, .contentModificationDateKey, .isHiddenKey
            ],
            options: []
        ) else {
            return
        }

        while let url = enumerator.nextObject() as? URL {
            if cancel.isCancelled { throw CancellationError.cancelled }
            let name = url.lastPathComponent
            let stdPath = url.standardizedFileURL.path
            let relPath = stdPath.hasPrefix(rootPrefix)
                ? String(stdPath.dropFirst(rootPrefix.count))
                : name

            let firstSeg = relPath.split(separator: "/").first.map { String($0).lowercased() } ?? ""
            if skipPrefixes.contains(firstSeg) || systemSkipNames.contains(name) || name.hasPrefix(SortingConstants.partialPrefix) {
                enumerator.skipDescendants()
                continue
            }

            let vals = try? url.resourceValues(forKeys: [
                .isDirectoryKey, .isRegularFileKey, .isSymbolicLinkKey,
                .fileSizeKey, .contentModificationDateKey, .isHiddenKey
            ])

            if settings.skipHidden && (vals?.isHidden == true || name.hasPrefix(".")) {
                if vals?.isDirectory == true {
                    enumerator.skipDescendants()
                }
                onSkipped(SkippedEntry(diskName: disk.name, relPath: relPath, reason: "hidden file", size: Int64(vals?.fileSize ?? 0)))
                continue
            }

            if vals?.isSymbolicLink == true {
                if vals?.isDirectory == true { enumerator.skipDescendants() }
                onSkipped(SkippedEntry(diskName: disk.name, relPath: relPath, reason: "symbolic link", size: 0))
                continue
            }

            if vals?.isDirectory == true {
                if let bundleType = detectBundle(url: url, name: name) {
                    enumerator.skipDescendants()
                    let stats = bundleStats(url: url)
                    onItem(ScannedItem(
                        diskId: disk.id,
                        diskRoot: canonicalRoot,
                        relPath: relPath,
                        kind: .bundle,
                        size: stats.size,
                        mtimeNs: stats.newestNs,
                        fileCount: stats.count,
                        bundleType: bundleType
                    ))
                }
                continue
            }

            guard vals?.isRegularFile == true else { continue }
            let size = Int64(vals?.fileSize ?? 0)
            let mtime = vals?.contentModificationDate?.timeIntervalSince1970 ?? 0
            let mtimeNs = Int64(mtime * 1_000_000_000.0)
            onItem(ScannedItem(
                diskId: disk.id,
                diskRoot: canonicalRoot,
                relPath: relPath,
                kind: .file,
                size: size,
                mtimeNs: mtimeNs
            ))
        }
    }

    static func bundleStats(url: URL) -> (size: Int64, count: Int, newestNs: Int64) {
        let fm = FileManager.default
        let canonical = url.standardizedFileURL.resolvingSymlinksInPath()
        guard let en = fm.enumerator(
            at: canonical,
            includingPropertiesForKeys: [.isRegularFileKey, .isDirectoryKey, .isSymbolicLinkKey, .fileSizeKey, .contentModificationDateKey],
            options: []
        ) else {
            return (0, 0, 0)
        }
        var total: Int64 = 0
        var count = 0
        var newest: Int64 = 0
        for case let f as URL in en {
            let v = try? f.resourceValues(forKeys: [.isRegularFileKey, .isDirectoryKey, .isSymbolicLinkKey, .fileSizeKey, .contentModificationDateKey])
            if v?.isSymbolicLink == true {
                if v?.isDirectory == true { en.skipDescendants() }
                continue
            }
            guard v?.isRegularFile == true else { continue }
            count += 1
            total += Int64(v?.fileSize ?? 0)
            let ns = Int64((v?.contentModificationDate?.timeIntervalSince1970 ?? 0) * 1_000_000_000.0)
            if ns > newest { newest = ns }
        }
        return (total, count, newest)
    }

    private static func detectBundle(url: URL, name: String) -> String? {
        let lower = name.lowercased()
        for (suffix, label) in FileTypes.bundleExtensions where lower.hasSuffix(suffix) {
            return label
        }
        if FileManager.default.fileExists(atPath: url.appendingPathComponent(".git").path) {
            return "Git Repository"
        }
        return nil
    }
}
