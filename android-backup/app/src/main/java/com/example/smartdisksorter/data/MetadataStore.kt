package com.example.smartdisksorter.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import com.example.smartdisksorter.core.AppConfig
import com.example.smartdisksorter.core.FileAnalysis
import com.example.smartdisksorter.core.HistoryEntry
import com.example.smartdisksorter.core.InventoryRecord
import com.example.smartdisksorter.core.RecordStatus
import com.example.smartdisksorter.storage.FileVolumeHandle
import com.example.smartdisksorter.storage.SafVolumeHandle
import com.example.smartdisksorter.storage.VolumeHandle
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.Closeable
import java.io.File
import java.util.UUID

/**
 * SQLite-backed per-disk inventory stored in <disk>/.disk-sort-meta/inventory.db
 * (and mirrored locally when operating over a SAF content:// DocumentTree).
 */
class MetadataStore(
    private val context: Context,
    private val volume: VolumeHandle,
    private val create: Boolean = true
) : Closeable {

    companion object {
        const val SCHEMA_VERSION = 1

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
            db.execSQL("PRAGMA user_version=$SCHEMA_VERSION")
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun diskId(): String {
        val rel = "${AppConfig.META_DIR_NAME}/${AppConfig.DISK_ID_FILE_NAME}"
        val existing = volume.readTextFile(rel)?.trim()
        if (!existing.isNullOrEmpty()) return existing
        val id = UUID.randomUUID().toString()
        volume.writeTextFile(rel, "$id\n")
        return id
    }

    fun readPolicyVersion(): String? {
        val rel = "${AppConfig.META_DIR_NAME}/${AppConfig.POLICY_FILE_NAME}"
        return volume.readTextFile(rel)?.trim()?.takeIf { it.isNotEmpty() }
    }

    fun writePolicyVersion(version: String) {
        val rel = "${AppConfig.META_DIR_NAME}/${AppConfig.POLICY_FILE_NAME}"
        volume.writeTextFile(rel, "$version\n")
    }

    fun get(relPath: String): InventoryRecord? {
        db.rawQuery("SELECT * FROM files WHERE rel_path=?", arrayOf(relPath)).use { c ->
            return if (c.moveToFirst()) readRecord(c) else null
        }
    }

    fun allRecords(): Map<String, InventoryRecord> {
        val out = linkedMapOf<String, InventoryRecord>()
        db.rawQuery("SELECT * FROM files", null).use { c ->
            while (c.moveToNext()) {
                val rec = readRecord(c)
                out[rec.relPath] = rec
            }
        }
        return out
    }

    fun iterRecords(search: String = "", limit: Int = 10_000): List<InventoryRecord> {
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

    fun historyRecords(limit: Int = 1_000): List<HistoryEntry> {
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

    fun count(): Int {
        db.rawQuery("SELECT COUNT(*) FROM files", null).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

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
        analysis: FileAnalysis?
    ) {
        ensureTransaction()
        val cv = ContentValues().apply {
            put("rel_path", relPath)
            put("kind", kind)
            put("size", size)
            put("mtime_ns", mtimeNs)
            put("hash", hash)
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

    fun delete(relPath: String) {
        ensureTransaction()
        db.delete("files", "rel_path=?", arrayOf(relPath))
        tick()
    }

    fun deletePrefix(relDir: String) {
        ensureTransaction()
        val prefix = relDir.trimEnd('/') + "/%"
        db.delete("files", "rel_path=? OR rel_path LIKE ?", arrayOf(relDir, prefix))
        tick()
    }

    fun journal(
        action: String,
        src: String?,
        dst: String?,
        hash: String?,
        size: Long?,
        result: String,
        detail: String = ""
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

    fun commit() {
        if (db.inTransaction()) {
            db.setTransactionSuccessful()
            db.endTransaction()
        }
        pendingWrites = 0
    }

    override fun close() {
        try {
            commit()
        } finally {
            db.close()
            if (!isDirectFile && localDbFile.isFile) {
                try {
                    volume.writeBinaryFile(
                        "${AppConfig.META_DIR_NAME}/${AppConfig.DB_FILE_NAME}",
                        localDbFile.readBytes()
                    )
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun readRecord(c: android.database.Cursor): InventoryRecord {
        return InventoryRecord(
            relPath = c.getString(0),
            kind = c.getString(1),
            size = c.getLong(2),
            mtimeNs = c.getLong(3),
            hash = c.getString(4),
            mime = c.getString(5),
            category = c.getString(6),
            targetRel = c.getString(7),
            status = c.getString(8),
            policyVersion = c.getString(9),
            analysisJson = c.getString(10),
            lastProcessedSec = c.getDouble(11)
        )
    }
}
