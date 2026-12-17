import Foundation

enum SortingConstants {
    static let appName = "SmartDiskSorter"
    static let appVersion = "1.0.0"
    static let policyVersion = "2026.1"
    static let analyzerVersion = 1
    static let metaDirName = ".disk-sort-meta"
    static let dbFileName = "inventory.db"
    static let policyFileName = "policy_version.txt"
    static let diskIdFileName = "disk_id.txt"
    static let partialPrefix = ".sds-partial-"
}

enum ItemKind: String, Codable {
    case file
    case bundle
}

enum RecordStatus: String, Codable {
    case analyzed
    case placed
    case duplicate
}

enum ActionType: String, Codable, CaseIterable {
    case moveCrossDisk = "move_cross_disk"
    case moveSameDisk = "move_same_disk"
    case inPlace = "in_place"
    case duplicate = "duplicate"

    var label: String {
        switch self {
        case .moveCrossDisk: return "Move to other disk"
        case .moveSameDisk: return "Reorganize on disk"
        case .inPlace: return "Already in place"
        case .duplicate: return "Duplicate → _ToDelete"
        }
    }
}

enum TxState: String, Codable {
    case copyStarted = "COPY_STARTED"
    case destinationVerified = "DESTINATION_VERIFIED"
    case sourceRevalidated = "SOURCE_REVALIDATED"
    case sourceDeleteStarted = "SOURCE_DELETE_STARTED"
    case sourceDeleteCompleted = "SOURCE_DELETE_COMPLETED"
    case inventoryCommitted = "INVENTORY_COMMITTED"
    case needsReconciliation = "NEEDS_RECONCILIATION"
}

struct DiskVolume: Identifiable, Hashable {
    let id: String
    let name: String
    let rootURL: URL
    var totalBytes: Int64
    var freeBytes: Int64
    var usedBytes: Int64
    let isRemovable: Bool
    let isInternal: Bool
    let isWritable: Bool
    let fileSystem: String
    let isSecurityScopedBookmark: Bool
    var capacityUnknown: Bool = false
    var capabilityWarning: String? = nil

    var usedFraction: Double {
        guard !capacityUnknown, totalBytes > 0 else { return 0 }
        return min(1.0, max(0.0, Double(usedBytes) / Double(totalBytes)))
    }
}

struct FileAnalysis: Codable, Hashable {
    let extensionName: String
    let mime: String
    let detectedType: String
    let typeMismatch: Bool
    let bestDate: Date?
    let dateSource: String
    let project: String?
    let docTopic: String?
    let bundleType: String?
    let metadata: [String: String]
}

struct Classification: Hashable {
    let category: String
    let candidates: [String]
    let splitKey: String?
    let reason: String
}

final class ScannedItem: Identifiable {
    let id: String
    let diskId: String
    let diskRoot: URL
    let relPath: String
    let kind: ItemKind
    let size: Int64
    let mtimeNs: Int64
    let fileCount: Int
    let bundleType: String?

    var hash: String?
    var refSha256: String?
    var analysis: FileAnalysis?
    var classification: Classification?
    var fromCache: Bool = false
    weak var sidecarOf: ScannedItem?
    var previousStatus: String?

    var absURL: URL {
        diskRoot.appendingPathComponent(relPath)
    }

    var name: String {
        (relPath as NSString).lastPathComponent
    }

    init(
        diskId: String,
        diskRoot: URL,
        relPath: String,
        kind: ItemKind,
        size: Int64,
        mtimeNs: Int64,
        fileCount: Int = 1,
        bundleType: String? = nil
    ) {
        self.id = "\(diskId)::\(relPath)"
        self.diskId = diskId
        self.diskRoot = diskRoot
        self.relPath = relPath
        self.kind = kind
        self.size = size
        self.mtimeNs = mtimeNs
        self.fileCount = fileCount
        self.bundleType = bundleType
    }
}

struct SkippedEntry: Identifiable, Hashable {
    let id = UUID()
    let diskName: String
    let relPath: String
    let reason: String
    let size: Int64
}

struct PlannedAction: Identifiable {
    let id = UUID()
    let action: ActionType
    let item: ScannedItem
    let srcDiskName: String
    let dstDiskId: String
    let dstDiskName: String
    let dstRoot: URL
    let dstRel: String
    let category: String
    let reason: String
    let renamedDueToConflict: Bool
    let duplicateOf: String?

    var dstURL: URL {
        dstRoot.appendingPathComponent(dstRel)
    }
}

struct DiskProjection: Identifiable {
    var id: String { disk.id }
    let disk: DiskVolume
    var bytesIn: Int64 = 0
    var bytesOut: Int64 = 0

    var freeAfter: Int64 {
        disk.freeBytes - bytesIn + bytesOut
    }

    var usedAfter: Int64 {
        disk.usedBytes + bytesIn - bytesOut
    }
}

struct SizeBand {
    let lower: Int64
    let upper: Int64

    func label() -> String {
        let inf = Int64.max / 4
        if upper >= inf && lower == 0 { return "all sizes" }
        if upper >= inf { return ">= \(ByteFormatting.human(lower))" }
        if lower == 0 { return "< \(ByteFormatting.human(upper))" }
        if lower >= upper { return "(no files)" }
        return "\(ByteFormatting.human(lower)) – \(ByteFormatting.human(upper))"
    }
}

struct SortingPlan {
    let disks: [DiskVolume]
    let staging: DiskVolume?
    var actions: [PlannedAction] = []
    var skipped: [SkippedEntry] = []
    var warnings: [String] = []
    var conflicts: [String] = []
    var projections: [String: DiskProjection] = [:]
    var bands: [String: SizeBand] = [:]
    var policyChangedDisks: [String] = []
    let createdAt: Date = Date()
    var durationSeconds: TimeInterval = 0
    var cancelled: Bool = false

    var hasWork: Bool { !actions.isEmpty }

    func actions(of types: ActionType...) -> [PlannedAction] {
        actions.filter { types.contains($0.action) }
    }
}

struct ExecutionResult {
    var done: Int = 0
    var markedInPlace: Int = 0
    var bytesMoved: Int64 = 0
    var skippedChanged: [String] = []
    var reconciliationNeeded: [String] = []
    var failed: [(String, String)] = []
    var leftOnStaging: [String] = []
    var cancelled: Bool = false
    var durationSeconds: TimeInterval = 0
}

struct InventoryRecord: Identifiable, Hashable {
    var id: String { relPath }
    let relPath: String
    let kind: String
    let size: Int64
    let mtimeNs: Int64
    let hash: String?
    let refSha256: String?
    let mime: String?
    let category: String?
    let targetRel: String?
    let status: String
    let policyVersion: String?
    let analysisJSON: String?
    let lastProcessed: TimeInterval
}

struct TransactionRecord: Identifiable, Hashable {
    var id: String { txId }
    let txId: String
    let runId: String
    let action: String
    let srcDiskKey: String
    let srcRel: String
    let dstDiskKey: String
    let dstRel: String
    let itemKind: String
    let refSha256: String?
    let state: String
    let detail: String
    let updatedAt: TimeInterval
}

struct HistoryEntry: Identifiable, Hashable {
    let id: Int64
    let timestamp: TimeInterval
    let action: String
    let src: String?
    let dst: String?
    let hash: String?
    let size: Int64?
    let result: String
    let detail: String?
}

struct SorterSettings: Codable, Equatable {
    var libraryRoot: String = "SmartSorted"
    var toDeleteRoot: String = "_ToDelete"
    var reserveFraction: Double = 0.05
    var reserveMinBytes: Int64 = 512 * 1024 * 1024
    var execMarginBytes: Int64 = 128 * 1024 * 1024
    var hysteresis: Double = 0.25
    var minFolderItems: Int = 3
    var maxFolderItems: Int = 400
    var keepProjectsTogether: Bool = true
    var verifyHashes: Bool = false
    var backupToStaging: Bool = false
    var cleanupEmptyDirs: Bool = true
    var skipHidden: Bool = true
    var contentSniffBytes: Int = 96 * 1024

    func reserveFor(totalBytes: Int64) -> Int64 {
        max(Int64(Double(totalBytes) * reserveFraction), reserveMinBytes)
    }
}

final class CancelToken {
    private let lock = NSLock()
    private var _cancelled = false

    var isCancelled: Bool {
        lock.lock()
        defer { lock.unlock() }
        return _cancelled
    }

    func cancel() {
        lock.lock()
        _cancelled = true
        lock.unlock()
    }

    func reset() {
        lock.lock()
        _cancelled = false
        lock.unlock()
    }
}

enum CancellationError: Error {
    case cancelled
}

enum ByteFormatting {
    static func human(_ bytes: Int64) -> String {
        let sign = bytes < 0 ? "-" : ""
        var value = abs(Double(bytes))
        let units = ["B", "KB", "MB", "GB", "TB"]
        for unit in units {
            if value < 1024.0 || unit == "TB" {
                return unit == "B" ? "\(sign)\(Int(value)) B" : String(format: "%@%.1f %@", sign, value, unit)
            }
            value /= 1024.0
        }
        return "\(sign)\(bytes) B"
    }
}

enum PathSanitizer {
    private static let invalidChars = CharacterSet(charactersIn: "/:\\<>\"|?*\u{0000}...\u{001F}")
    private static let reservedNames: Set<String> = {
        var set: Set<String> = ["CON", "PRN", "AUX", "NUL"]
        for i in 1...9 {
            set.insert("COM\(i)")
            set.insert("LPT\(i)")
        }
        return set
    }()

    static func sanitizeComponent(_ input: String, maxLen: Int = 80) -> String {
        var cleaned = input.unicodeScalars.map { invalidChars.contains($0) ? "_" : String($0) }.joined()
        cleaned = cleaned.replacingOccurrences(of: "\\s+", with: " ", options: .regularExpression)
            .trimmingCharacters(in: CharacterSet(charactersIn: " ."))
        if cleaned.isEmpty { cleaned = "Unnamed" }
        if cleaned.count > maxLen {
            cleaned = String(cleaned.prefix(maxLen)).trimmingCharacters(in: CharacterSet(charactersIn: " ."))
        }
        if cleaned.isEmpty { cleaned = "Unnamed" }
        if reservedNames.contains(cleaned.uppercased()) {
            cleaned = "_\(cleaned)"
        }
        return cleaned
    }

    static func safeFilename(_ name: String, maxLen: Int = 200) -> String {
        let (stem, ext) = splitName(name)
        let cleanExt = ext.unicodeScalars.map { invalidChars.contains($0) ? "_" : String($0) }.joined().prefix(20)
        let cleanStem = sanitizeComponent(stem, maxLen: max(1, maxLen - cleanExt.count))
        return "\(cleanStem)\(cleanExt)"
    }

    static func splitName(_ name: String) -> (String, String) {
        let lower = name.lowercased()
        for compound in [".tar.gz", ".tar.bz2", ".tar.xz", ".tar.zst"] where lower.hasSuffix(compound) && name.count > compound.count {
            let idx = name.index(name.endIndex, offsetBy: -compound.count)
            return (String(name[..<idx]), String(name[idx...]))
        }
        guard let dot = name.lastIndex(of: "."), dot != name.startIndex else {
            return (name, "")
        }
        return (String(name[..<dot]), String(name[dot...]))
    }

    static func numberedName(_ name: String, number: Int) -> String {
        let (stem, ext) = splitName(name)
        return "\(stem) (\(number))\(ext)"
    }
}
