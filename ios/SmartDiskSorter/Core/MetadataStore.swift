import CryptoKit
import Foundation
import SQLite3

private let sqliteTransient = unsafeBitCast(-1, to: sqlite3_destructor_type.self)

/// Per-disk SQLite inventory stored in `<disk>/.disk-sort-meta/inventory.db`
/// (with an Application Support cache fallback if an external Files provider blocks SQLite locking).
final class MetadataStore {
    static let schemaVersion = 2

    let diskRoot: URL
    let metaDir: URL
    let remoteDbURL: URL
    let localDbURL: URL
    private let usingMirrorFallback: Bool
    private var db: OpaquePointer?
    private var closed = false
    private var lastSyncError: String?

    init(diskRoot: URL, createIfMissing: Bool = true) throws {
        self.diskRoot = diskRoot
        self.metaDir = diskRoot.appendingPathComponent(SortingConstants.metaDirName, isDirectory: true)
        self.remoteDbURL = metaDir.appendingPathComponent(SortingConstants.dbFileName)

        let fm = FileManager.default
        if createIfMissing {
            if !fm.fileExists(atPath: metaDir.path) {
                try Self.coordinatedCreateDirectory(at: metaDir)
            }
            let marker = metaDir.appendingPathComponent(".metadata_never_index")
            if !fm.fileExists(atPath: marker.path) {
                fm.createFile(atPath: marker.path, contents: Data())
            }
        } else if !fm.fileExists(atPath: remoteDbURL.path) {
            throw NSError(domain: "SmartDiskSorter", code: 404, userInfo: [NSLocalizedDescriptionKey: "No inventory database on disk"])
        }

        var handle: OpaquePointer?
        var mirrorMode = false
        var activeURL = remoteDbURL

        if sqlite3_open_v2(remoteDbURL.path, &handle, SQLITE_OPEN_READWRITE | SQLITE_OPEN_CREATE, nil) == SQLITE_OK {
            // Probe writeability / locking in case a third-party Files provider rejects POSIX SQLite locking.
            if sqlite3_exec(handle, "PRAGMA journal_mode=DELETE; PRAGMA synchronous=NORMAL;", nil, nil, nil) != SQLITE_OK {
                sqlite3_close(handle)
                handle = nil
            }
        } else {
            if let handle { sqlite3_close(handle) }
            handle = nil
        }

        if handle == nil {
            mirrorMode = true
            let appSupport = fm.urls(for: .applicationSupportDirectory, in: .userDomainMask).first ?? fm.temporaryDirectory
            let digest = SHA256.hash(data: Data(diskRoot.standardizedFileURL.path.utf8)).prefix(12).map { String(format: "%02x", $0) }.joined()
            let cacheDir = appSupport.appendingPathComponent("sds-inventories/\(digest)", isDirectory: true)
            try fm.createDirectory(at: cacheDir, withIntermediateDirectories: true)
            activeURL = cacheDir.appendingPathComponent(SortingConstants.dbFileName)
            if fm.fileExists(atPath: remoteDbURL.path) {
                if let remoteData = try? Data(contentsOf: remoteDbURL), !remoteData.isEmpty {
                    try? remoteData.write(to: activeURL, options: .atomic)
                }
            } else if !createIfMissing && !fm.fileExists(atPath: activeURL.path) {
                throw NSError(domain: "SmartDiskSorter", code: 404, userInfo: [NSLocalizedDescriptionKey: "No inventory database on disk"])
            }
            if sqlite3_open_v2(activeURL.path, &handle, SQLITE_OPEN_READWRITE | SQLITE_OPEN_CREATE, nil) != SQLITE_OK {
                let msg = handle.map { String(cString: sqlite3_errmsg($0)) } ?? "Unable to open SQLite"
                if let handle { sqlite3_close(handle) }
                throw NSError(domain: "SmartDiskSorter", code: 500, userInfo: [NSLocalizedDescriptionKey: msg])
            }
        }

        self.localDbURL = activeURL
        self.usingMirrorFallback = mirrorMode
        self.db = handle
        try migrate()
    }

    deinit {
        _ = closeAndSync()
    }

    private func migrate() throws {
        let curVersion = queryInt("PRAGMA user_version;")
        if curVersion > Self.schemaVersion {
            throw NSError(
                domain: "SmartDiskSorter",
                code: 500,
                userInfo: [NSLocalizedDescriptionKey: "Inventory DB schema \(curVersion) is newer than supported (\(Self.schemaVersion))"]
            )
        }
        try execute("""
        PRAGMA journal_mode=DELETE;
        PRAGMA synchronous=NORMAL;
        CREATE TABLE IF NOT EXISTS files (
            rel_path       TEXT PRIMARY KEY,
            kind           TEXT NOT NULL,
            size           INTEGER NOT NULL,
            mtime_ns       INTEGER NOT NULL,
            hash           TEXT,
            ref_sha256     TEXT,
            mime           TEXT,
            category       TEXT,
            target_rel     TEXT,
            status         TEXT NOT NULL,
            policy_version TEXT,
            analysis_json  TEXT,
            last_processed REAL NOT NULL
        );
        """)
        if curVersion >= 1 && curVersion < 2 && !hasColumn("files", column: "ref_sha256") {
            try execute("ALTER TABLE files ADD COLUMN ref_sha256 TEXT;")
        }
        try execute("""
        CREATE INDEX IF NOT EXISTS idx_files_hash ON files(hash);
        CREATE INDEX IF NOT EXISTS idx_files_status ON files(status);
        CREATE TABLE IF NOT EXISTS history (
            id        INTEGER PRIMARY KEY AUTOINCREMENT,
            ts        REAL NOT NULL,
            action    TEXT NOT NULL,
            src       TEXT,
            dst       TEXT,
            hash      TEXT,
            size      INTEGER,
            result    TEXT NOT NULL,
            detail    TEXT
        );
        CREATE TABLE IF NOT EXISTS transactions (
            tx_id        TEXT PRIMARY KEY,
            run_id       TEXT NOT NULL,
            action       TEXT NOT NULL,
            src_disk_key TEXT NOT NULL,
            src_rel      TEXT NOT NULL,
            dst_disk_key TEXT NOT NULL,
            dst_rel      TEXT NOT NULL,
            item_kind    TEXT NOT NULL,
            ref_sha256   TEXT,
            state        TEXT NOT NULL,
            detail       TEXT,
            updated_at   REAL NOT NULL
        );
        CREATE INDEX IF NOT EXISTS idx_tx_state ON transactions(state);
        PRAGMA user_version=\(Self.schemaVersion);
        """)
    }

    @discardableResult
    func closeAndSync() -> String? {
        if closed { return lastSyncError }
        closed = true
        if let db {
            sqlite3_close(db)
            self.db = nil
        }
        if usingMirrorFallback {
            do {
                let data = try Data(contentsOf: localDbURL)
                let coordinator = NSFileCoordinator(filePresenter: nil)
                var coordErr: NSError?
                var writeErr: Error?
                coordinator.coordinate(writingItemAt: remoteDbURL, options: .forReplacing, error: &coordErr) { destURL in
                    do {
                        try data.write(to: destURL, options: .atomic)
                    } catch {
                        writeErr = error
                    }
                }
                if let err = coordErr ?? writeErr {
                    lastSyncError = "Files provider rejected inventory DB mirror write: \(err.localizedDescription)"
                }
            } catch {
                lastSyncError = "Files provider mirror sync failed: \(error.localizedDescription)"
            }
        }
        return lastSyncError
    }

    func close() {
        _ = closeAndSync()
    }

    func diskId() -> String {
        let url = metaDir.appendingPathComponent(SortingConstants.diskIdFileName)
        if let text = try? String(contentsOf: url, encoding: .utf8).trimmingCharacters(in: .whitespacesAndNewlines), !text.isEmpty {
            return text
        }
        let generated = UUID().uuidString
        try? (generated + "\n").write(to: url, atomically: true, encoding: .utf8)
        return generated
    }

    func readPolicyVersion() -> String? {
        let url = metaDir.appendingPathComponent(SortingConstants.policyFileName)
        let text = try? String(contentsOf: url, encoding: .utf8).trimmingCharacters(in: .whitespacesAndNewlines)
        return (text?.isEmpty == false) ? text : nil
    }

    func writePolicyVersion(_ version: String) {
        let url = metaDir.appendingPathComponent(SortingConstants.policyFileName)
        try? (version + "\n").write(to: url, atomically: true, encoding: .utf8)
    }

    func allRecords() -> [String: InventoryRecord] {
        var map: [String: InventoryRecord] = [:]
        for rec in listRecords(search: "", limit: 100_000) {
            map[rec.relPath] = rec
        }
        return map
    }

    func listRecords(search: String = "", limit: Int = 5000) -> [InventoryRecord] {
        guard let db else { return [] }
        var sql = "SELECT rel_path, kind, size, mtime_ns, hash, ref_sha256, mime, category, target_rel, status, policy_version, analysis_json, last_processed FROM files"
        if !search.isEmpty {
            sql += " WHERE rel_path LIKE ? OR category LIKE ? OR status LIKE ?"
        }
        sql += " ORDER BY rel_path LIMIT ?"

        var stmt: OpaquePointer?
        guard sqlite3_prepare_v2(db, sql, -1, &stmt, nil) == SQLITE_OK, let stmt else { return [] }
        defer { sqlite3_finalize(stmt) }

        var bindIdx: Int32 = 1
        if !search.isEmpty {
            let pattern = "%\(search)%"
            sqlite3_bind_text(stmt, bindIdx, pattern, -1, sqliteTransient); bindIdx += 1
            sqlite3_bind_text(stmt, bindIdx, pattern, -1, sqliteTransient); bindIdx += 1
            sqlite3_bind_text(stmt, bindIdx, pattern, -1, sqliteTransient); bindIdx += 1
        }
        sqlite3_bind_int(stmt, bindIdx, Int32(limit))

        var items: [InventoryRecord] = []
        while sqlite3_step(stmt) == SQLITE_ROW {
            items.append(InventoryRecord(
                relPath: colText(stmt, 0) ?? "",
                kind: colText(stmt, 1) ?? "file",
                size: sqlite3_column_int64(stmt, 2),
                mtimeNs: sqlite3_column_int64(stmt, 3),
                hash: colText(stmt, 4),
                refSha256: colText(stmt, 5),
                mime: colText(stmt, 6),
                category: colText(stmt, 7),
                targetRel: colText(stmt, 8),
                status: colText(stmt, 9) ?? "analyzed",
                policyVersion: colText(stmt, 10),
                analysisJSON: colText(stmt, 11),
                lastProcessed: sqlite3_column_double(stmt, 12)
            ))
        }
        return items
    }

    func listHistory(limit: Int = 1000) -> [HistoryEntry] {
        guard let db else { return [] }
        let sql = "SELECT id, ts, action, src, dst, hash, size, result, detail FROM history ORDER BY id DESC LIMIT ?"
        var stmt: OpaquePointer?
        guard sqlite3_prepare_v2(db, sql, -1, &stmt, nil) == SQLITE_OK, let stmt else { return [] }
        defer { sqlite3_finalize(stmt) }
        sqlite3_bind_int(stmt, 1, Int32(limit))

        var out: [HistoryEntry] = []
        while sqlite3_step(stmt) == SQLITE_ROW {
            let sizeVal: Int64? = sqlite3_column_type(stmt, 6) == SQLITE_NULL ? nil : sqlite3_column_int64(stmt, 6)
            out.append(HistoryEntry(
                id: sqlite3_column_int64(stmt, 0),
                timestamp: sqlite3_column_double(stmt, 1),
                action: colText(stmt, 2) ?? "",
                src: colText(stmt, 3),
                dst: colText(stmt, 4),
                hash: colText(stmt, 5),
                size: sizeVal,
                result: colText(stmt, 7) ?? "",
                detail: colText(stmt, 8)
            ))
        }
        return out
    }

    func upsert(
        relPath: String,
        kind: ItemKind,
        size: Int64,
        mtimeNs: Int64,
        hash: String?,
        refSha256: String? = nil,
        mime: String?,
        category: String?,
        targetRel: String?,
        status: RecordStatus,
        policyVersion: String?,
        analysis: FileAnalysis?
    ) {
        guard let db else { return }
        let jsonStr: String? = analysis.flatMap {
            let enc = JSONEncoder()
            enc.dateEncodingStrategy = .iso8601
            return try? String(data: enc.encode($0), encoding: .utf8)
        }
        let sql = """
        INSERT INTO files (rel_path, kind, size, mtime_ns, hash, ref_sha256, mime, category, target_rel, status, policy_version, analysis_json, last_processed)
        VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)
        ON CONFLICT(rel_path) DO UPDATE SET
            kind=excluded.kind, size=excluded.size, mtime_ns=excluded.mtime_ns,
            hash=excluded.hash, ref_sha256=excluded.ref_sha256, mime=excluded.mime, category=excluded.category,
            target_rel=excluded.target_rel, status=excluded.status,
            policy_version=excluded.policy_version, analysis_json=excluded.analysis_json,
            last_processed=excluded.last_processed;
        """
        var stmt: OpaquePointer?
        guard sqlite3_prepare_v2(db, sql, -1, &stmt, nil) == SQLITE_OK, let stmt else { return }
        defer { sqlite3_finalize(stmt) }
        bind(stmt, 1, relPath)
        bind(stmt, 2, kind.rawValue)
        sqlite3_bind_int64(stmt, 3, size)
        sqlite3_bind_int64(stmt, 4, mtimeNs)
        bind(stmt, 5, hash)
        bind(stmt, 6, refSha256)
        bind(stmt, 7, mime)
        bind(stmt, 8, category)
        bind(stmt, 9, targetRel)
        bind(stmt, 10, status.rawValue)
        bind(stmt, 11, policyVersion)
        bind(stmt, 12, jsonStr)
        sqlite3_bind_double(stmt, 13, Date().timeIntervalSince1970)
        sqlite3_step(stmt)
    }

    func delete(relPath: String) {
        guard let db else { return }
        let sql = "DELETE FROM files WHERE rel_path=?"
        var stmt: OpaquePointer?
        guard sqlite3_prepare_v2(db, sql, -1, &stmt, nil) == SQLITE_OK, let stmt else { return }
        defer { sqlite3_finalize(stmt) }
        bind(stmt, 1, relPath)
        sqlite3_step(stmt)
    }

    func appendHistory(
        action: String,
        src: String?,
        dst: String?,
        hash: String?,
        size: Int64?,
        result: String,
        detail: String = ""
    ) {
        guard let db else { return }
        let sql = "INSERT INTO history (ts, action, src, dst, hash, size, result, detail) VALUES (?,?,?,?,?,?,?,?)"
        var stmt: OpaquePointer?
        guard sqlite3_prepare_v2(db, sql, -1, &stmt, nil) == SQLITE_OK, let stmt else { return }
        defer { sqlite3_finalize(stmt) }
        sqlite3_bind_double(stmt, 1, Date().timeIntervalSince1970)
        bind(stmt, 2, action)
        bind(stmt, 3, src)
        bind(stmt, 4, dst)
        bind(stmt, 5, hash)
        if let size {
            sqlite3_bind_int64(stmt, 6, size)
        } else {
            sqlite3_bind_null(stmt, 6)
        }
        bind(stmt, 7, result)
        bind(stmt, 8, detail)
        sqlite3_step(stmt)
    }

    func recordTx(
        txId: String,
        runId: String,
        action: String,
        srcDiskKey: String,
        srcRel: String,
        dstDiskKey: String,
        dstRel: String,
        itemKind: ItemKind,
        refSha256: String?,
        state: TxState,
        detail: String = ""
    ) {
        guard let db else { return }
        let sql = """
        INSERT INTO transactions (tx_id, run_id, action, src_disk_key, src_rel, dst_disk_key, dst_rel, item_kind, ref_sha256, state, detail, updated_at)
        VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
        ON CONFLICT(tx_id) DO UPDATE SET
            dst_rel=excluded.dst_rel, ref_sha256=excluded.ref_sha256,
            state=excluded.state, detail=excluded.detail, updated_at=excluded.updated_at;
        """
        var stmt: OpaquePointer?
        guard sqlite3_prepare_v2(db, sql, -1, &stmt, nil) == SQLITE_OK, let stmt else { return }
        defer { sqlite3_finalize(stmt) }
        bind(stmt, 1, txId)
        bind(stmt, 2, runId)
        bind(stmt, 3, action)
        bind(stmt, 4, srcDiskKey)
        bind(stmt, 5, srcRel)
        bind(stmt, 6, dstDiskKey)
        bind(stmt, 7, dstRel)
        bind(stmt, 8, itemKind.rawValue)
        bind(stmt, 9, refSha256)
        bind(stmt, 10, state.rawValue)
        bind(stmt, 11, detail)
        sqlite3_bind_double(stmt, 12, Date().timeIntervalSince1970)
        sqlite3_step(stmt)
    }

    func listOpenTransactions() -> [TransactionRecord] {
        guard let db else { return [] }
        let sql = """
        SELECT tx_id, run_id, action, src_disk_key, src_rel, dst_disk_key, dst_rel, item_kind, ref_sha256, state, detail, updated_at
        FROM transactions WHERE state != ? ORDER BY updated_at DESC
        """
        var stmt: OpaquePointer?
        guard sqlite3_prepare_v2(db, sql, -1, &stmt, nil) == SQLITE_OK, let stmt else { return [] }
        defer { sqlite3_finalize(stmt) }
        bind(stmt, 1, TxState.inventoryCommitted.rawValue)
        var out: [TransactionRecord] = []
        while sqlite3_step(stmt) == SQLITE_ROW {
            out.append(TransactionRecord(
                txId: colText(stmt, 0) ?? "",
                runId: colText(stmt, 1) ?? "",
                action: colText(stmt, 2) ?? "",
                srcDiskKey: colText(stmt, 3) ?? "",
                srcRel: colText(stmt, 4) ?? "",
                dstDiskKey: colText(stmt, 5) ?? "",
                dstRel: colText(stmt, 6) ?? "",
                itemKind: colText(stmt, 7) ?? "file",
                refSha256: colText(stmt, 8),
                state: colText(stmt, 9) ?? "",
                detail: colText(stmt, 10) ?? "",
                updatedAt: sqlite3_column_double(stmt, 11)
            ))
        }
        return out
    }

    private static func coordinatedCreateDirectory(at url: URL) throws {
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

    private func queryInt(_ sql: String) -> Int {
        guard let db else { return 0 }
        var stmt: OpaquePointer?
        guard sqlite3_prepare_v2(db, sql, -1, &stmt, nil) == SQLITE_OK, let stmt else { return 0 }
        defer { sqlite3_finalize(stmt) }
        return sqlite3_step(stmt) == SQLITE_ROW ? Int(sqlite3_column_int(stmt, 0)) : 0
    }

    private func hasColumn(_ table: String, column: String) -> Bool {
        guard let db else { return false }
        var stmt: OpaquePointer?
        guard sqlite3_prepare_v2(db, "PRAGMA table_info(\(table))", -1, &stmt, nil) == SQLITE_OK, let stmt else { return false }
        defer { sqlite3_finalize(stmt) }
        while sqlite3_step(stmt) == SQLITE_ROW {
            if colText(stmt, 1) == column { return true }
        }
        return false
    }

    private func execute(_ sql: String) throws {
        guard let db else { return }
        var errMsg: UnsafeMutablePointer<CChar>?
        if sqlite3_exec(db, sql, nil, nil, &errMsg) != SQLITE_OK {
            let msg = errMsg.map { String(cString: $0) } ?? "SQLite error"
            sqlite3_free(errMsg)
            throw NSError(domain: "SmartDiskSorter", code: 500, userInfo: [NSLocalizedDescriptionKey: msg])
        }
    }

    private func bind(_ stmt: OpaquePointer, _ idx: Int32, _ value: String?) {
        if let value {
            sqlite3_bind_text(stmt, idx, value, -1, sqliteTransient)
        } else {
            sqlite3_bind_null(stmt, idx)
        }
    }

    private func colText(_ stmt: OpaquePointer, _ idx: Int32) -> String? {
        guard let cStr = sqlite3_column_text(stmt, idx) else { return nil }
        return String(cString: cStr)
    }
}
