package com.example.smartdisksorter.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import com.example.smartdisksorter.core.AppConfig
import com.example.smartdisksorter.core.FileAnalysis
import com.example.smartdisksorter.core.HistoryEntry
import com.example.smartdisksorter.core.InventoryRecord
import com.example.smartdisksorter.core.RecordStatus
import com.example.smartdisksorter.core.TransactionRecord
import com.example.smartdisksorter.core.TxState
import com.example.smartdisksorter.storage.FileVolumeHandle
import com.example.smartdisksorter.storage.SafVolumeHandle
import com.example.smartdisksorter.storage.VolumeHandle
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.Closeable
import java.io.File
import java.util.UUID

interface InventoryStore : Closeable {
    fun diskId(): String
    fun readPolicyVersion(): String?
    fun writePolicyVersion(version: String)
    fun get(relPath: String): InventoryRecord?
    fun allRecords(): Map<String, InventoryRecord>
    fun iterRecords(search: String = "", limit: Int = 10_000): List<InventoryRecord>
    fun historyRecords(limit: Int = 1_000): List<HistoryEntry>
    fun count(): Int
    fun upsert(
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
        refSha256: String? = null
    )
    fun delete(relPath: String)
    fun deletePrefix(relDir: String)
    fun journal(
        action: String,
        src: String?,
        dst: String?,
        hash: String?,
        size: Long?,
        result: String,
        detail: String = ""
    )
    fun recordTx(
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
        detail: String = ""
    )
    fun listOpenTransactions(): List<TransactionRecord>
    fun commit()
    fun closeAndSync(): String?
}

/**
 * SQLite-backed per-disk inventory stored in <disk>/.disk-sort-meta/inventory.db
 * (and mirrored locally when operating over a SAF content:// DocumentTree).
 */
class MetadataStore(
    private val context: Context,
    private val volume: VolumeHandle,
    private val create: Boolean = true
) : InventoryStore {

    companion object {
        const val SCHEMA_VERSION = 2

        private val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

        fun encodeAnalysis(analysis: FileAnalysis): String = json.encodeToString(analysis)

        fun decodeAnalysis(raw: String?): FileAnalysis? {
            if (raw.isNullOrBlank()) return null
            return try {
                json.decodeFromString<FileAnalysis>(raw)
            } catch (_: Throwable) {
                null
            }
        }
    }

    private val isDirectFile = volume is FileVolumeHandle && volume.disk.filePath != null
    private val localDbFile: File
    private val db: SQLiteDatabase
    private var pendingWrites = 0
    private var closed = false
    private var lastSyncError: String? = null

    init {
        val metaRel = AppConfig.META_DIR_NAME
        if (create) {
            volume.createDirectory(metaRel)
            volume.writeTextFile("$metaRel/.nomedia", "")
        }
        localDbFile = if (isDirectFile) {
            val dir = File(volume.disk.filePath!!, metaRel)
            if (create && !dir.exists()) dir.mkdirs()
            val file = File(dir, AppConfig.DB_FILE_NAME)
            if (!create && !file.exists()) {
                throw java.io.FileNotFoundException(file.absolutePath)
            }
            file
        } else {
            val cacheDir = SafVolumeHandle.safCacheDir(context, volume.disk.key)
            val file = File(cacheDir, AppConfig.DB_FILE_NAME)
            val remoteBytes = volume.readBinaryFile("$metaRel/${AppConfig.DB_FILE_NAME}")
            if (remoteBytes != null && remoteBytes.isNotEmpty()) {
                file.writeBytes(remoteBytes)
            } else if (!create && !file.exists()) {
                throw java.io.FileNotFoundException("$metaRel/${AppConfig.DB_FILE_NAME}")
            }
            file
        }

        db = SQLiteDatabase.openOrCreateDatabase(localDbFile, null)
        db.rawQuery("PRAGMA journal_mode=DELETE", null).use { }
        db.rawQuery("PRAGMA synchronous=NORMAL", null).use { }
        migrate()
    }

    private fun migrate() {
        val version = db.rawQuery("PRAGMA user_version", null).use { c ->
            if (c.moveToFirst()) c.getInt(0) else 0
        }
        if (version > SCHEMA_VERSION) {
            throw IllegalStateException("Inventory DB schema $version is newer than supported ($SCHEMA_VERSION)")
        }
        db.beginTransaction()
        try {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS files (
                    rel_path        TEXT PRIMARY KEY,
                    kind            TEXT NOT NULL,
                    size            INTEGER NOT NULL,
                    mtime_ns        INTEGER NOT NULL,
                    hash            TEXT,
                    ref_sha256      TEXT,
                    mime            TEXT,
                    category        TEXT,
                    target_rel      TEXT,
                    status          TEXT NOT NULL,
                    policy_version  TEXT,
                    analysis_json   TEXT,
                    last_processed  REAL NOT NULL
                )
                """.trimIndent()
            )
            if (version in 1 until 2) {
                val cols = mutableSetOf<String>()
                db.rawQuery("PRAGMA table_info(files)", null).use { c ->
                    val nameIdx = c.getColumnIndex("name")
                    while (c.moveToNext()) {
                        if (nameIdx >= 0) cols.add(c.getString(nameIdx))
                    }
                }
                if ("ref_sha256" !in cols) {
                    db.execSQL("ALTER TABLE files ADD COLUMN ref_sha256 TEXT")
                }
            }
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_files_hash ON files(hash)")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_files_status ON files(status)")
            db.execSQL(
                """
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
                )
                """.trimIndent()
            )
            db.execSQL(
                """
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
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_tx_state ON transactions(state)")
            db.execSQL("PRAGMA user_version=$SCHEMA_VERSION")
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun diskId(): String {
        val rel = "${AppConfig.META_DIR_NAME}/${AppConfig.DISK_ID_FILE_NAME}"
        val existing = volume.readTextFile(rel)?.trim()
        if (!existing.isNullOrEmpty()) return existing
        val id = UUID.randomUUID().toString()
        volume.writeTextFile(rel, "$id\n")
        return id
    }

    override fun readPolicyVersion(): String? {
        val rel = "${AppConfig.META_DIR_NAME}/${AppConfig.POLICY_FILE_NAME}"
        return volume.readTextFile(rel)?.trim()?.takeIf { it.isNotEmpty() }
    }

    override fun writePolicyVersion(version: String) {
        val rel = "${AppConfig.META_DIR_NAME}/${AppConfig.POLICY_FILE_NAME}"
        volume.writeTextFile(rel, "$version\n")
    }

    override fun get(relPath: String): InventoryRecord? {
        db.rawQuery("SELECT * FROM files WHERE rel_path=?", arrayOf(relPath)).use { c ->
            return if (c.moveToFirst()) readRecord(c) else null
        }
    }

    override fun allRecords(): Map<String, InventoryRecord> {
        val out = linkedMapOf<String, InventoryRecord>()
        db.rawQuery("SELECT * FROM files", null).use { c ->
            while (c.moveToNext()) {
                val rec = readRecord(c)
                out[rec.relPath] = rec
            }
        }
        return out
    }

    override fun iterRecords(search: String, limit: Int): List<InventoryRecord> {
        val out = mutableListOf<InventoryRecord>()
        val trimmed = search.trim()
        val sql: String
        val args: Array<String>
        if (trimmed.isEmpty()) {
            sql = "SELECT * FROM files ORDER BY rel_path LIMIT ?"
            args = arrayOf(limit.toString())
        } else {
            sql = "SELECT * FROM files WHERE rel_path LIKE ? OR category LIKE ? OR status LIKE ? ORDER BY rel_path LIMIT ?"
            val like = "%$trimmed%"
            args = arrayOf(like, like, like, limit.toString())
        }
        db.rawQuery(sql, args).use { c ->
            while (c.moveToNext()) {
                out.add(readRecord(c))
            }
        }
        return out
    }

    override fun historyRecords(limit: Int): List<HistoryEntry> {
        val out = mutableListOf<HistoryEntry>()
        db.rawQuery("SELECT * FROM history ORDER BY id DESC LIMIT ?", arrayOf(limit.toString())).use { c ->
            while (c.moveToNext()) {
                out.add(
                    HistoryEntry(
                        id = c.getLong(0),
                        tsSec = c.getDouble(1),
                        action = c.getString(2) ?: "",
                        src = c.getString(3),
                        dst = c.getString(4),
                        hash = c.getString(5),
                        size = if (c.isNull(6)) null else c.getLong(6),
                        result = c.getString(7) ?: "",
                        detail = c.getString(8) ?: ""
                    )
                )
            }
        }
        return out
    }

    override fun count(): Int {
        db.rawQuery("SELECT COUNT(*) FROM files", null).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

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
        ensureTransaction()
        val cv = ContentValues().apply {
            put("rel_path", relPath)
            put("kind", kind)
            put("size", size)
            put("mtime_ns", mtimeNs)
            put("hash", hash)
            put("ref_sha256", refSha256)
            put("mime", mime)
            put("category", category)
            put("target_rel", targetRel)
            put("status", status.value)
            put("policy_version", policyVersion)
            put("analysis_json", analysis?.let { encodeAnalysis(it) })
            put("last_processed", System.currentTimeMillis() / 1000.0)
        }
        db.insertWithOnConflict("files", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        tick()
    }

    override fun delete(relPath: String) {
        ensureTransaction()
        db.delete("files", "rel_path=?", arrayOf(relPath))
        tick()
    }

    override fun deletePrefix(relDir: String) {
        ensureTransaction()
        val prefix = relDir.trimEnd('/') + "/%"
        db.delete("files", "rel_path=? OR rel_path LIKE ?", arrayOf(relDir, prefix))
        tick()
    }

    override fun journal(
        action: String,
        src: String?,
        dst: String?,
        hash: String?,
        size: Long?,
        result: String,
        detail: String
    ) {
        ensureTransaction()
        val cv = ContentValues().apply {
            put("ts", System.currentTimeMillis() / 1000.0)
            put("action", action)
            put("src", src)
            put("dst", dst)
            put("hash", hash)
            put("size", size)
            put("result", result)
            put("detail", detail)
        }
        db.insert("history", null, cv)
        tick()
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
        ensureTransaction()
        val cv = ContentValues().apply {
            put("tx_id", txId)
            put("run_id", runId)
            put("action", action)
            put("src_disk_key", srcDiskKey)
            put("src_rel", srcRel)
            put("dst_disk_key", dstDiskKey)
            put("dst_rel", dstRel)
            put("item_kind", itemKind)
            put("ref_sha256", refSha256)
            put("state", state.value)
            put("detail", detail)
            put("updated_at", System.currentTimeMillis() / 1000.0)
        }
        db.insertWithOnConflict("transactions", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        commit()
    }

    override fun listOpenTransactions(): List<TransactionRecord> {
        val out = mutableListOf<TransactionRecord>()
        db.rawQuery(
            "SELECT tx_id, run_id, action, src_disk_key, src_rel, dst_disk_key, dst_rel, item_kind, ref_sha256, state, detail, updated_at " +
                "FROM transactions WHERE state != ? ORDER BY updated_at DESC",
            arrayOf(TxState.INVENTORY_COMMITTED.value)
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    TransactionRecord(
                        txId = c.getString(0),
                        runId = c.getString(1),
                        action = c.getString(2),
                        srcDiskKey = c.getString(3),
                        srcRel = c.getString(4),
                        dstDiskKey = c.getString(5),
                        dstRel = c.getString(6),
                        itemKind = c.getString(7),
                        refSha256 = c.getString(8),
                        state = c.getString(9),
                        detail = c.getString(10) ?: "",
                        updatedAtSec = c.getDouble(11)
                    )
                )
            }
        }
        return out
    }

    private fun ensureTransaction() {
        if (!db.inTransaction()) {
            db.beginTransaction()
        }
    }

    private fun tick() {
        pendingWrites++
        if (pendingWrites >= 250) {
            commit()
        }
    }

    override fun commit() {
        if (db.inTransaction()) {
            db.setTransactionSuccessful()
            db.endTransaction()
        }
        pendingWrites = 0
    }

    override fun closeAndSync(): String? {
        if (closed) return lastSyncError
        closed = true
        try {
            commit()
        } finally {
            db.close()
            if (!isDirectFile && localDbFile.isFile) {
                lastSyncError = try {
                    val ok = volume.writeBinaryFile(
                        "${AppConfig.META_DIR_NAME}/${AppConfig.DB_FILE_NAME}",
                        localDbFile.readBytes()
                    )
                    if (ok) null else "SAF provider rejected inventory DB mirror write"
                } catch (e: Throwable) {
                    "SAF inventory DB mirror write failed: ${e.message ?: e::class.simpleName}"
                }
            }
        }
        return lastSyncError
    }

    override fun close() {
        closeAndSync()
    }

    private fun readRecord(c: android.database.Cursor): InventoryRecord {
        fun str(col: String): String? {
            val idx = c.getColumnIndex(col)
            return if (idx >= 0 && !c.isNull(idx)) c.getString(idx) else null
        }
        fun lng(col: String): Long {
            val idx = c.getColumnIndex(col)
            return if (idx >= 0 && !c.isNull(idx)) c.getLong(idx) else 0L
        }
        fun dbl(col: String): Double {
            val idx = c.getColumnIndex(col)
            return if (idx >= 0 && !c.isNull(idx)) c.getDouble(idx) else 0.0
        }
        return InventoryRecord(
            relPath = str("rel_path") ?: "",
            kind = str("kind") ?: "file",
            size = lng("size"),
            mtimeNs = lng("mtime_ns"),
            hash = str("hash"),
            refSha256 = str("ref_sha256"),
            mime = str("mime"),
            category = str("category"),
            targetRel = str("target_rel"),
            status = str("status") ?: "analyzed",
            policyVersion = str("policy_version"),
            analysisJson = str("analysis_json"),
            lastProcessedSec = dbl("last_processed")
        )
    }
}
