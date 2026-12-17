import CryptoKit
import Foundation

enum Hashing {
    static let chunkSize = 1024 * 1024

    static func isSha256Digest(_ digest: String?) -> Bool {
        guard let digest, !digest.isEmpty else { return false }
        return digest.hasPrefix("sha256:") || digest.hasPrefix("bundle-sha256:")
    }

    static func computeSha256(_ url: URL, kind: ItemKind, cancel: CancelToken? = nil) throws -> String {
        switch kind {
        case .bundle:
            return try hashBundle(url, cancel: cancel)
        case .file:
            return try hashFile(url, cancel: cancel)
        }
    }

    static func hashFile(_ url: URL, cancel: CancelToken? = nil) throws -> String {
        let handle = try FileHandle(forReadingFrom: url)
        defer { try? handle.close() }
        var hasher = SHA256()
        while true {
            if cancel?.isCancelled == true { throw CancellationError.cancelled }
            let data = try handle.read(upToCount: chunkSize) ?? Data()
            if data.isEmpty { break }
            hasher.update(data: data)
        }
        let digest = hasher.finalize()
        return "sha256:" + digest.map { String(format: "%02x", $0) }.joined()
    }

    static func hashBundle(_ folderURL: URL, cancel: CancelToken? = nil) throws -> String {
        let fm = FileManager.default
        let canonicalRoot = folderURL.standardizedFileURL.resolvingSymlinksInPath()
        let rootPath = canonicalRoot.path.hasSuffix("/") ? String(canonicalRoot.path.dropLast()) : canonicalRoot.path
        let rootPrefix = rootPath + "/"

        guard let enumerator = fm.enumerator(
            at: canonicalRoot,
            includingPropertiesForKeys: [.isRegularFileKey, .isDirectoryKey, .isSymbolicLinkKey],
            options: []
        ) else {
            return "bundle-sha256:empty"
        }

        enum EntryKind: Int, Comparable {
            case dir = 0
            case symlink = 1
            case file = 2
            static func < (lhs: EntryKind, rhs: EntryKind) -> Bool { lhs.rawValue < rhs.rawValue }
        }

        var entries: [(String, EntryKind, URL)] = []
        for case let entryURL as URL in enumerator {
            if cancel?.isCancelled == true { throw CancellationError.cancelled }
            let vals = try entryURL.resourceValues(forKeys: [.isRegularFileKey, .isDirectoryKey, .isSymbolicLinkKey])
            let stdPath = entryURL.standardizedFileURL.path
            let rel: String
            if stdPath.hasPrefix(rootPrefix) {
                rel = String(stdPath.dropFirst(rootPrefix.count))
            } else {
                rel = entryURL.lastPathComponent
            }

            if vals.isSymbolicLink == true {
                if vals.isDirectory == true { enumerator.skipDescendants() }
                entries.append((rel, .symlink, entryURL))
            } else if vals.isDirectory == true {
                entries.append((rel, .dir, entryURL))
            } else if vals.isRegularFile == true {
                entries.append((rel, .file, entryURL))
            }
        }

        entries.sort {
            if $0.0 != $1.0 { return $0.0 < $1.0 }
            return $0.1 < $1.1
        }

        var outer = SHA256()
        for (rel, kind, entryURL) in entries {
            if cancel?.isCancelled == true { throw CancellationError.cancelled }
            switch kind {
            case .dir:
                outer.update(data: Data("D".utf8))
                outer.update(data: Data([0]))
                outer.update(data: Data(rel.utf8))
                outer.update(data: Data([10]))
            case .symlink:
                let target = (try? fm.destinationOfSymbolicLink(atPath: entryURL.path)) ?? ""
                outer.update(data: Data("L".utf8))
                outer.update(data: Data([0]))
                outer.update(data: Data(rel.utf8))
                outer.update(data: Data([0]))
                outer.update(data: Data(target.utf8))
                outer.update(data: Data([10]))
            case .file:
                let fh = try hashFile(entryURL, cancel: cancel)
                outer.update(data: Data("F".utf8))
                outer.update(data: Data([0]))
                outer.update(data: Data(rel.utf8))
                outer.update(data: Data([0]))
                outer.update(data: Data(fh.utf8))
                outer.update(data: Data([10]))
            }
        }
        let digest = outer.finalize()
        return "bundle-sha256:" + digest.map { String(format: "%02x", $0) }.joined()
    }
}
