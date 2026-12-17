import CryptoKit
import Foundation

/// Detects mounted app volumes and external USB-C / Files drives via security-scoped bookmarks.
final class VolumeManager {
    private let bookmarkStoreKey = "sds.ios.folder_bookmarks.v1"
    private var activeScopedURLs: [String: URL] = [:]

    deinit {
        for url in activeScopedURLs.values {
            url.stopAccessingSecurityScopedResource()
        }
    }

    func discoverVolumes() -> [DiskVolume] {
        var volumes: [DiskVolume] = []
        var seenPaths = Set<String>()

        // 1. User-selected external USB-C drives, SD cards, and Files folders (security-scoped bookmarks)
        var bookmarks = loadBookmarkDataList()
        var mutatedBookmarks = false
        for idx in bookmarks.indices {
            var stale = false
            guard let url = try? URL(
                resolvingBookmarkData: bookmarks[idx],
                options: [],
                relativeTo: nil,
                bookmarkDataIsStale: &stale
            ) else {
                continue
            }
            if activeScopedURLs[url.path] == nil {
                if url.startAccessingSecurityScopedResource() {
                    activeScopedURLs[url.path] = url
                }
            }
            if stale, let refreshed = try? url.bookmarkData(
                options: .minimalBookmark,
                includingResourceValuesForKeys: nil,
                relativeTo: nil
            ) {
                bookmarks[idx] = refreshed
                mutatedBookmarks = true
            }
            let canonPath = canonicalPath(for: url)
            guard seenPaths.insert(canonPath).inserted else { continue }
            let stableId = "ext-\(shortDigest(canonPath))"
            if let vol = buildVolume(for: url, id: stableId, isBookmark: true) {
                volumes.append(vol)
            }
        }
        if mutatedBookmarks {
            UserDefaults.standard.set(bookmarks, forKey: bookmarkStoreKey)
        }

        // 2. Local App Documents workspace (always available for testing/local organization)
        if let docsURL = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask).first {
            let canonDocs = canonicalPath(for: docsURL)
            if seenPaths.insert(canonDocs).inserted,
               let localVol = buildVolume(for: docsURL, id: "local-documents", isBookmark: false, overrideName: "On My iPhone (Documents)") {
                volumes.append(localVol)
            }
        }

        return volumes.sorted { a, b in
            if a.isInternal != b.isInternal { return !a.isInternal }
            return a.name.localizedCaseInsensitiveCompare(b.name) == .orderedAscending
        }
    }

    func addFolderBookmark(_ url: URL) throws {
        let started = url.startAccessingSecurityScopedResource()
        defer {
            if started && activeScopedURLs[url.path] == nil {
                activeScopedURLs[url.path] = url
            }
        }
        let bookmarkData = try url.bookmarkData(
            options: .minimalBookmark,
            includingResourceValuesForKeys: nil,
            relativeTo: nil
        )
        let targetCanon = canonicalPath(for: url)
        var list = loadBookmarkDataList()
        let existingPaths = Set(list.compactMap { data -> String? in
            var stale = false
            guard let resolved = try? URL(resolvingBookmarkData: data, options: [], relativeTo: nil, bookmarkDataIsStale: &stale) else {
                return nil
            }
            return canonicalPath(for: resolved)
        })
        if !existingPaths.contains(targetCanon) {
            list.append(bookmarkData)
            UserDefaults.standard.set(list, forKey: bookmarkStoreKey)
        }
    }

    func removeBookmark(for volume: DiskVolume) {
        guard volume.isSecurityScopedBookmark else { return }
        if let active = activeScopedURLs.removeValue(forKey: volume.rootURL.path) {
            active.stopAccessingSecurityScopedResource()
        }
        let targetCanon = canonicalPath(for: volume.rootURL)
        let remaining = loadBookmarkDataList().filter { data in
            var stale = false
            guard let resolved = try? URL(resolvingBookmarkData: data, options: [], relativeTo: nil, bookmarkDataIsStale: &stale) else {
                return false
            }
            return canonicalPath(for: resolved) != targetCanon
        }
        UserDefaults.standard.set(remaining, forKey: bookmarkStoreKey)
    }

    private func loadBookmarkDataList() -> [Data] {
        UserDefaults.standard.array(forKey: bookmarkStoreKey) as? [Data] ?? []
    }

    private func canonicalPath(for url: URL) -> String {
        url.standardizedFileURL.resolvingSymlinksInPath().path
    }

    private func shortDigest(_ value: String) -> String {
        let digest = SHA256.hash(data: Data(value.utf8))
        return digest.prefix(6).map { String(format: "%02x", $0) }.joined()
    }

    private func buildVolume(
        for url: URL,
        id: String,
        isBookmark: Bool,
        overrideName: String? = nil
    ) -> DiskVolume? {
        var isDir: ObjCBool = false
        guard FileManager.default.fileExists(atPath: url.path, isDirectory: &isDir), isDir.boolValue else { return nil }
        let keys: Set<URLResourceKey> = [
            .volumeNameKey,
            .volumeTotalCapacityKey,
            .volumeAvailableCapacityForImportantUsageKey,
            .volumeAvailableCapacityKey,
            .volumeIsRemovableKey,
            .volumeIsInternalKey,
            .volumeIsReadOnlyKey,
            .volumeSupportsRenamingKey,
            .volumeLocalizedFormatDescriptionKey,
        ]
        var values: URLResourceValues?
        let coordinator = NSFileCoordinator(filePresenter: nil)
        var coordErr: NSError?
        coordinator.coordinate(readingItemAt: url, options: [], error: &coordErr) { coordinatedURL in
            values = try? coordinatedURL.resourceValues(forKeys: keys)
        }
        if values == nil {
            values = try? url.resourceValues(forKeys: keys)
        }

        let total = Int64(values?.volumeTotalCapacity ?? 0)
        let free = Int64(values?.volumeAvailableCapacityForImportantUsage ?? Int64(values?.volumeAvailableCapacity ?? 0))
        let used = max(0, total - free)
        let capacityUnknown = total <= 0
        let supportsRename = values?.volumeSupportsRenaming ?? true
        let writable = !(values?.volumeIsReadOnly ?? false) && FileManager.default.isWritableFile(atPath: url.path)
        let volName = overrideName ?? values?.volumeName ?? url.lastPathComponent
        let displayName = url.lastPathComponent.isEmpty ? volName : url.lastPathComponent
        let isRemovable = (values?.volumeIsRemovable ?? false) || (isBookmark && !(values?.volumeIsInternal ?? true))
        let isInternal = !isBookmark || (values?.volumeIsInternal ?? false)

        var warnings: [String] = []
        if capacityUnknown {
            warnings.append("Free/total capacity unavailable via Files provider")
        }
        if !supportsRename {
            warnings.append("Volume reports limited rename support")
        }

        return DiskVolume(
            id: id,
            name: overrideName ?? displayName,
            rootURL: url,
            totalBytes: total,
            freeBytes: free,
            usedBytes: used,
            isRemovable: isRemovable,
            isInternal: isInternal,
            isWritable: writable,
            fileSystem: values?.volumeLocalizedFormatDescription ?? "APFS",
            isSecurityScopedBookmark: isBookmark,
            capacityUnknown: capacityUnknown,
            capabilityWarning: warnings.isEmpty ? nil : warnings.joined(separator: "; ")
        )
    }
}
