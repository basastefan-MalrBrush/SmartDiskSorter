package com.example.smartdisksorter.storage

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.StatFs
import android.provider.DocumentsContract
import android.system.Os
import com.example.smartdisksorter.core.AppConfig
import com.example.smartdisksorter.core.DiskInfo
import com.example.smartdisksorter.core.Hashing
import com.example.smartdisksorter.core.SourceChangedException
import com.example.smartdisksorter.core.VerificationFailedException
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

class PartialDeleteException(message: String, val verifiedDstRel: String) : RuntimeException(message)

data class SafCapabilities(
    val canCreate: Boolean = true,
    val canWrite: Boolean = true,
    val canDelete: Boolean = true,
    val canRename: Boolean = true,
    val canMove: Boolean = true,
    val warning: String? = null
)

interface VolumeProvider {
    fun openHandle(disk: DiskInfo): VolumeHandle
    fun refresh(disk: DiskInfo): DiskInfo
}

data class VolumeEntry(
    val name: String,
    val relPath: String,
    val isDirectory: Boolean,
    val isSymlink: Boolean,
    val size: Long,
    val mtimeNs: Long,
    val birthtimeMs: Long? = null
)

interface VolumeHandle {
    val disk: DiskInfo
    fun isMounted(): Boolean
    fun freeBytes(): Long
    fun totalBytes(): Long
    fun listChildren(relDir: String): List<VolumeEntry>
    fun stat(relPath: String): VolumeEntry?
    fun exists(relPath: String): Boolean
    fun isDirectory(relPath: String): Boolean
    fun isWritableDir(relDir: String): Boolean
    fun openInputStream(relPath: String): InputStream
    fun readHead(relPath: String, maxBytes: Int): ByteArray
    fun readIsoSignature(relPath: String): ByteArray?
    fun createDirectory(relDir: String): Boolean
    fun createTempAndWrite(dstDirRel: String, tempName: String, writer: (OutputStream) -> Unit): String
    fun renameOrMoveSameVolume(srcRel: String, dstRel: String): String
    fun delete(relPath: String): Boolean
    fun deleteEmptyDir(relDir: String): Boolean
    fun readTextFile(relPath: String): String?
    fun writeTextFile(relPath: String, content: String): Boolean
    fun readBinaryFile(relPath: String): ByteArray?
    fun writeBinaryFile(relPath: String, bytes: ByteArray): Boolean
    fun setLastModified(relPath: String, mtimeMs: Long)
}

/**
 * Direct POSIX/java.io.File volume implementation (for accessible directories / volumes).
 */
class FileVolumeHandle(
    override val disk: DiskInfo,
    private val rootDir: File
) : VolumeHandle {

    private fun resolve(relPath: String): File {
        if (relPath.isEmpty()) return rootDir
        return File(rootDir, relPath)
    }

    override fun isMounted(): Boolean = rootDir.isDirectory && rootDir.canRead()

    override fun freeBytes(): Long = try {
        val sf = StatFs(rootDir.absolutePath)
        sf.availableBytes
    } catch (_: Throwable) {
        rootDir.usableSpace
    }

    override fun totalBytes(): Long = try {
        val sf = StatFs(rootDir.absolutePath)
        sf.totalBytes
    } catch (_: Throwable) {
        rootDir.totalSpace
    }

    override fun listChildren(relDir: String): List<VolumeEntry> {
        val dir = resolve(relDir)
        if (!dir.canRead()) throw SecurityException("permission denied")
        val children = dir.listFiles() ?: throw IllegalStateException("cannot read folder: $relDir")
        return children.sortedBy { it.name }.mapNotNull { file ->
            val childRel = if (relDir.isEmpty()) file.name else "$relDir/${file.name}"
            statFile(file, childRel)
        }
    }

    private fun statFile(file: File, relPath: String): VolumeEntry? {
        return try {
            val path = file.toPath()
            val isSymlink = Files.isSymbolicLink(path)
            val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            val mtimeNs = attrs.lastModifiedTime().toMillis() * 1_000_000L
            val birthMs = attrs.creationTime()?.toMillis()?.takeIf { it > 0L }
            VolumeEntry(
                name = file.name,
                relPath = relPath,
                isDirectory = attrs.isDirectory,
                isSymlink = isSymlink,
                size = if (attrs.isRegularFile) attrs.size() else 0L,
                mtimeNs = mtimeNs,
                birthtimeMs = birthMs
            )
        } catch (_: Throwable) {
            if (!file.exists()) return null
            VolumeEntry(
                name = file.name,
                relPath = relPath,
                isDirectory = file.isDirectory,
                isSymlink = Files.isSymbolicLink(file.toPath()),
                size = if (file.isFile) file.length() else 0L,
                mtimeNs = file.lastModified() * 1_000_000L,
                birthtimeMs = null
            )
        }
    }

    override fun stat(relPath: String): VolumeEntry? {
        val file = resolve(relPath)
        if (!file.exists() && !Files.isSymbolicLink(file.toPath())) return null
        return statFile(file, relPath)
    }

    override fun exists(relPath: String): Boolean {
        val file = resolve(relPath)
        return file.exists() || Files.isSymbolicLink(file.toPath())
    }

    override fun isDirectory(relPath: String): Boolean = resolve(relPath).isDirectory

    override fun isWritableDir(relDir: String): Boolean = resolve(relDir).canWrite()

    override fun openInputStream(relPath: String): InputStream = FileInputStream(resolve(relPath))

    override fun readHead(relPath: String, maxBytes: Int): ByteArray {
        FileInputStream(resolve(relPath)).use { fis ->
            val buf = ByteArray(maxBytes)
            val read = fis.read(buf)
            return if (read <= 0) ByteArray(0) else buf.copyOf(read)
        }
    }

    override fun readIsoSignature(relPath: String): ByteArray? {
        val file = resolve(relPath)
        if (file.length() <= 33000L) return null
        return FileInputStream(file).use { fis ->
            var skipped = 0L
            while (skipped < 32769L) {
                val n = fis.skip(32769L - skipped)
                if (n <= 0) break
                skipped += n
            }
            if (skipped != 32769L) return null
            val sig = ByteArray(5)
            val r = fis.read(sig)
            if (r == 5) sig else null
        }
    }

    override fun createDirectory(relDir: String): Boolean {
        val dir = resolve(relDir)
        return dir.isDirectory || dir.mkdirs()
    }

    override fun createTempAndWrite(dstDirRel: String, tempName: String, writer: (OutputStream) -> Unit): String {
        val dir = resolve(dstDirRel)
        if (!dir.isDirectory && !dir.mkdirs()) {
            throw IllegalStateException("Cannot create directory $dstDirRel")
        }
        val tmpFile = File(dir, tempName)
        FileOutputStream(tmpFile).use { fos ->
            writer(fos)
            fos.flush()
            fos.fd.sync()
        }
        return if (dstDirRel.isEmpty()) tempName else "$dstDirRel/$tempName"
    }

    override fun renameOrMoveSameVolume(srcRel: String, dstRel: String): String {
        val src = resolve(srcRel)
        val dst = resolve(dstRel)
        dst.parentFile?.mkdirs()
        if (!src.renameTo(dst)) {
            throw IllegalStateException("Failed to rename $srcRel -> $dstRel")
        }
        return dstRel
    }

    override fun delete(relPath: String): Boolean {
        val target = resolve(relPath)
        return if (target.isDirectory && !Files.isSymbolicLink(target.toPath())) {
            target.deleteRecursively()
        } else {
            target.delete()
        }
    }

    override fun deleteEmptyDir(relDir: String): Boolean {
        val dir = resolve(relDir)
        return dir.isDirectory && dir.delete()
    }

    override fun readTextFile(relPath: String): String? {
        val file = resolve(relPath)
        if (!file.isFile) return null
        return try {
            file.readText(Charsets.UTF_8)
        } catch (_: Throwable) {
            null
        }
    }

    override fun writeTextFile(relPath: String, content: String): Boolean = try {
        val file = resolve(relPath)
        file.parentFile?.mkdirs()
        file.writeText(content, Charsets.UTF_8)
        true
    } catch (_: Throwable) {
        false
    }

    override fun readBinaryFile(relPath: String): ByteArray? {
        val file = resolve(relPath)
        if (!file.isFile) return null
        return try {
            file.readBytes()
        } catch (_: Throwable) {
            null
        }
    }

    override fun writeBinaryFile(relPath: String, bytes: ByteArray): Boolean = try {
        val file = resolve(relPath)
        file.parentFile?.mkdirs()
        file.writeBytes(bytes)
        true
    } catch (_: Throwable) {
        false
    }

    override fun setLastModified(relPath: String, mtimeMs: Long) {
        try {
            resolve(relPath).setLastModified(mtimeMs)
        } catch (_: Throwable) {
        }
    }
}

/**
 * Storage Access Framework (SAF) DocumentTree volume handle.
 * Works with USB OTG drives, SD cards, and any user-selected directory without broad permissions.
 */
class SafVolumeHandle(
    private val context: Context,
    override val disk: DiskInfo,
    private val treeUri: Uri
) : VolumeHandle {

    private val resolver = context.contentResolver
    private val rootDocId: String = DocumentsContract.getTreeDocumentId(treeUri)
    private val docIdCache = ConcurrentHashMap<String, String>().apply {
        put("", rootDocId)
    }

    private fun docUri(docId: String): Uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)

    private fun flagsOfDoc(docId: String): Int? {
        return try {
            resolver.query(
                docUri(docId),
                arrayOf(DocumentsContract.Document.COLUMN_FLAGS),
                null,
                null,
                null
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return null
                val idx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_FLAGS)
                if (idx < 0 || cursor.isNull(idx)) null else cursor.getInt(idx)
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun resolveDocId(relPath: String): String? {
        val clean = relPath.trim('/')
        if (clean.isEmpty()) return rootDocId
        docIdCache[clean]?.let { return it }

        val parts = clean.split('/')
        var currentPath = ""
        var currentId = rootDocId
        for (part in parts) {
            currentPath = if (currentPath.isEmpty()) part else "$currentPath/$part"
            val cached = docIdCache[currentPath]
            if (cached != null) {
                currentId = cached
                continue
            }
            val found = findChildDocId(currentId, part) ?: return null
            docIdCache[currentPath] = found
            currentId = found
        }
        return currentId
    }

    private fun findChildDocId(parentDocId: String, name: String): String? {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME
        )
        resolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
            val idIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            while (cursor.moveToNext()) {
                val docName = cursor.getString(nameIdx) ?: continue
                if (docName == name) {
                    return cursor.getString(idIdx)
                }
            }
        }
        return null
    }

    override fun isMounted(): Boolean {
        return try {
            val uri = docUri(rootDocId)
            resolver.query(uri, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID), null, null, null)?.use {
                it.moveToFirst()
            } ?: false
        } catch (_: Throwable) {
            false
        }
    }

    private fun statVfsForDocId(docId: String): Pair<Long, Long>? {
        return try {
            resolver.openFileDescriptor(docUri(docId), "r")?.use { pfd ->
                val st = Os.fstatvfs(pfd.fileDescriptor)
                if (st.f_blocks > 0L && st.f_frsize > 0L) {
                    (st.f_bavail * st.f_frsize) to (st.f_blocks * st.f_frsize)
                } else {
                    null
                }
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun statFsFromTree(): Pair<Long, Long>? {
        disk.filePath?.let { fp ->
            try {
                val sf = StatFs(fp)
                if (sf.totalBytes > 0L) {
                    return sf.availableBytes to sf.totalBytes
                }
            } catch (_: Throwable) {
            }
        }
        statVfsForDocId(rootDocId)?.let { return it }
        return try {
            val children = listChildren("")
            val firstFile = children.firstOrNull { !it.isDirectory } ?: return null
            val docId = resolveDocId(firstFile.relPath) ?: return null
            statVfsForDocId(docId)
        } catch (_: Throwable) {
            null
        }
    }

    override fun freeBytes(): Long = statFsFromTree()?.first ?: if (disk.capacityUnknown) 0L else disk.free

    override fun totalBytes(): Long = statFsFromTree()?.second ?: if (disk.capacityUnknown) 0L else disk.total

    override fun listChildren(relDir: String): List<VolumeEntry> {
        val cleanDir = relDir.trim('/')
        val parentDocId = resolveDocId(cleanDir) ?: throw IllegalStateException("folder not found: $relDir")
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        )
        val out = mutableListOf<VolumeEntry>()
        resolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
            val idIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            val sizeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
            val modIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
            while (cursor.moveToNext()) {
                val id = cursor.getString(idIdx) ?: continue
                val name = cursor.getString(nameIdx) ?: continue
                val mime = cursor.getString(mimeIdx) ?: ""
                val isDir = mime == DocumentsContract.Document.MIME_TYPE_DIR
                val size = if (cursor.isNull(sizeIdx)) 0L else cursor.getLong(sizeIdx)
                val modMs = if (cursor.isNull(modIdx)) 0L else cursor.getLong(modIdx)
                val childRel = if (cleanDir.isEmpty()) name else "$cleanDir/$name"
                docIdCache[childRel] = id
                out.add(
                    VolumeEntry(
                        name = name,
                        relPath = childRel,
                        isDirectory = isDir,
                        isSymlink = false,
                        size = size,
                        mtimeNs = modMs * 1_000_000L
                    )
                )
            }
        } ?: throw SecurityException("permission denied")
        return out.sortedBy { it.name }
    }

    override fun stat(relPath: String): VolumeEntry? {
        val clean = relPath.trim('/')
        val docId = resolveDocId(clean) ?: return null
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        )
        return try {
            resolver.query(docUri(docId), projection, null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return null
                val name = cursor.getString(0) ?: clean.substringAfterLast('/')
                val mime = cursor.getString(1) ?: ""
                val isDir = mime == DocumentsContract.Document.MIME_TYPE_DIR
                val size = if (cursor.isNull(2)) 0L else cursor.getLong(2)
                val modMs = if (cursor.isNull(3)) 0L else cursor.getLong(3)
                VolumeEntry(
                    name = name,
                    relPath = clean,
                    isDirectory = isDir,
                    isSymlink = false,
                    size = size,
                    mtimeNs = modMs * 1_000_000L
                )
            }
        } catch (_: Throwable) {
            null
        }
    }

    override fun exists(relPath: String): Boolean = resolveDocId(relPath) != null

    override fun isDirectory(relPath: String): Boolean = stat(relPath)?.isDirectory == true

    override fun isWritableDir(relDir: String): Boolean {
        val docId = resolveDocId(relDir) ?: return false
        val flags = flagsOfDoc(docId) ?: return true
        if (flags == 0) return false
        val createMask = DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE or
            DocumentsContract.Document.FLAG_SUPPORTS_WRITE
        return (flags and createMask) != 0
    }

    override fun openInputStream(relPath: String): InputStream {
        val docId = resolveDocId(relPath) ?: throw java.io.FileNotFoundException(relPath)
        return resolver.openInputStream(docUri(docId)) ?: throw java.io.FileNotFoundException(relPath)
    }

    override fun readHead(relPath: String, maxBytes: Int): ByteArray {
        openInputStream(relPath).use { ins ->
            val buf = ByteArray(maxBytes)
            var total = 0
            while (total < maxBytes) {
                val n = ins.read(buf, total, maxBytes - total)
                if (n <= 0) break
                total += n
            }
            return if (total == buf.size) buf else buf.copyOf(total)
        }
    }

    override fun readIsoSignature(relPath: String): ByteArray? {
        return try {
            openInputStream(relPath).use { ins ->
                var skipped = 0L
                while (skipped < 32769L) {
                    val n = ins.skip(32769L - skipped)
                    if (n <= 0) break
                    skipped += n
                }
                if (skipped != 32769L) return null
                val sig = ByteArray(5)
                val r = ins.read(sig)
                if (r == 5) sig else null
            }
        } catch (_: Throwable) {
            null
        }
    }

    override fun createDirectory(relDir: String): Boolean {
        val clean = relDir.trim('/')
        if (clean.isEmpty()) return true
        val parts = clean.split('/')
        var currentPath = ""
        var currentId = rootDocId
        for (part in parts) {
            currentPath = if (currentPath.isEmpty()) part else "$currentPath/$part"
            val existing = docIdCache[currentPath] ?: findChildDocId(currentId, part)
            if (existing != null) {
                docIdCache[currentPath] = existing
                currentId = existing
            } else {
                val createdUri = DocumentsContract.createDocument(
                    resolver,
                    docUri(currentId),
                    DocumentsContract.Document.MIME_TYPE_DIR,
                    part
                ) ?: return false
                val newId = DocumentsContract.getDocumentId(createdUri)
                docIdCache[currentPath] = newId
                currentId = newId
            }
        }
        return true
    }

    override fun createTempAndWrite(dstDirRel: String, tempName: String, writer: (OutputStream) -> Unit): String {
        val cleanDir = dstDirRel.trim('/')
        if (!createDirectory(cleanDir)) throw IllegalStateException("Cannot create directory $dstDirRel")
        val parentId = resolveDocId(cleanDir) ?: throw IllegalStateException("Parent not found $dstDirRel")
        val createdUri = DocumentsContract.createDocument(
            resolver,
            docUri(parentId),
            "application/octet-stream",
            tempName
        ) ?: throw IllegalStateException("Failed to create temp document $tempName")
        val createdId = DocumentsContract.getDocumentId(createdUri)
        val tempRel = if (cleanDir.isEmpty()) tempName else "$cleanDir/$tempName"
        docIdCache[tempRel] = createdId
        resolver.openOutputStream(createdUri, "w")?.use { out ->
            writer(out)
            out.flush()
        } ?: throw IllegalStateException("Cannot open output stream for $tempRel")
        return tempRel
    }

    override fun renameOrMoveSameVolume(srcRel: String, dstRel: String): String {
        val cleanSrc = srcRel.trim('/')
        val cleanDst = dstRel.trim('/')
        val srcId = resolveDocId(cleanSrc) ?: throw java.io.FileNotFoundException(cleanSrc)
        val srcParentRel = cleanSrc.substringBeforeLast('/', "")
        val dstParentRel = cleanDst.substringBeforeLast('/', "")
        val srcName = cleanSrc.substringAfterLast('/')
        val dstName = cleanDst.substringAfterLast('/')

        var workingId = srcId
        if (srcParentRel != dstParentRel) {
            createDirectory(dstParentRel)
            val srcParentId = resolveDocId(srcParentRel) ?: rootDocId
            val dstParentId = resolveDocId(dstParentRel) ?: rootDocId
            val srcFlags = flagsOfDoc(workingId)
            val canNativeMove = srcFlags == null || (srcFlags and DocumentsContract.Document.FLAG_SUPPORTS_MOVE) != 0
            val movedUri = if (canNativeMove) {
                try {
                    DocumentsContract.moveDocument(
                        resolver,
                        docUri(workingId),
                        docUri(srcParentId),
                        docUri(dstParentId)
                    )
                } catch (_: Throwable) {
                    null
                }
            } else {
                null
            }
            if (movedUri != null) {
                workingId = DocumentsContract.getDocumentId(movedUri)
            } else {
                // Safe verified fallback when SAF provider lacks native moveDocument:
                // 1) hash source -> 2) copy to temp -> 3) verify temp SHA-256 ->
                // 4) rename temp to dstName (final destination preserved!) ->
                // 5) re-verify source SHA-256 -> 6) delete source (never deleting verified dst on delete error).
                val entry = stat(cleanSrc) ?: throw SourceChangedException("source missing before SAF move")
                if (entry.isDirectory) {
                    throw IllegalStateException("SAF provider does not support moving directory bundle '$cleanSrc' on same volume")
                }
                if (srcFlags != null && srcFlags != 0 && (srcFlags and DocumentsContract.Document.FLAG_SUPPORTS_DELETE) == 0) {
                    throw IllegalStateException("SAF provider does not advertise delete permission for '$cleanSrc'")
                }
                val preHash = Hashing.hashFile(this, cleanSrc)
                val tempName = ".sds-partial-move-${System.nanoTime()}"
                val tempRel = createTempAndWrite(dstParentRel, tempName) { out ->
                    openInputStream(cleanSrc).use { it.copyTo(out) }
                }
                try {
                    val copiedHash = Hashing.hashFile(this, tempRel)
                    if (copiedHash != preHash) {
                        throw VerificationFailedException("SAF move fallback verification failed (hash mismatch)")
                    }
                    val tempId = resolveDocId(tempRel) ?: throw IllegalStateException("temp SAF document lost")
                    val renamedUri = DocumentsContract.renameDocument(resolver, docUri(tempId), dstName)
                        ?: throw IllegalStateException("SAF provider failed to finalize destination '$dstName'")
                    val finalId = DocumentsContract.getDocumentId(renamedUri)
                    docIdCache.remove(tempRel)
                    docIdCache[cleanDst] = finalId
                    val finalHash = Hashing.hashFile(this, cleanDst)
                    if (finalHash != preHash) {
                        delete(cleanDst)
                        throw VerificationFailedException("SAF destination verification failed after rename")
                    }
                } catch (e: Throwable) {
                    delete(tempRel)
                    throw e
                }

                val liveSrcHash = try {
                    Hashing.hashFile(this, cleanSrc)
                } catch (e: Throwable) {
                    throw PartialDeleteException(
                        "Verified copy created at $cleanDst, but source $cleanSrc could not be revalidated before delete: ${e.message}",
                        cleanDst
                    )
                }
                if (liveSrcHash != preHash) {
                    throw PartialDeleteException(
                        "Verified copy created at $cleanDst, but source $cleanSrc changed during move (both kept)",
                        cleanDst
                    )
                }
                val deleted = try {
                    DocumentsContract.deleteDocument(resolver, docUri(srcId))
                } catch (_: Throwable) {
                    false
                }
                if (!deleted) {
                    throw PartialDeleteException(
                        "Verified copy created at $cleanDst, but SAF failed to delete source $cleanSrc (both kept)",
                        cleanDst
                    )
                }
                docIdCache.remove(cleanSrc)
                return cleanDst
            }
        }
        if (srcName != dstName) {
            val renamedUri = DocumentsContract.renameDocument(resolver, docUri(workingId), dstName)
                ?: throw IllegalStateException("SAF provider failed to rename '$cleanSrc' to '$dstName'")
            workingId = DocumentsContract.getDocumentId(renamedUri)
        }
        docIdCache.remove(cleanSrc)
        docIdCache[cleanDst] = workingId
        return cleanDst
    }

    override fun delete(relPath: String): Boolean {
        val clean = relPath.trim('/')
        val docId = resolveDocId(clean) ?: return false
        val ok = try {
            DocumentsContract.deleteDocument(resolver, docUri(docId))
        } catch (_: Throwable) {
            false
        }
        if (ok) {
            docIdCache.keys.removeIf { it == clean || it.startsWith("$clean/") }
        }
        return ok
    }

    override fun deleteEmptyDir(relDir: String): Boolean {
        return try {
            val children = listChildren(relDir)
            if (children.isNotEmpty()) false else delete(relDir)
        } catch (_: Throwable) {
            false
        }
    }

    override fun readTextFile(relPath: String): String? = readBinaryFile(relPath)?.toString(Charsets.UTF_8)

    override fun writeTextFile(relPath: String, content: String): Boolean =
        writeBinaryFile(relPath, content.toByteArray(Charsets.UTF_8))

    override fun readBinaryFile(relPath: String): ByteArray? {
        return try {
            openInputStream(relPath).use { ins ->
                val baos = ByteArrayOutputStream()
                ins.copyTo(baos)
                baos.toByteArray()
            }
        } catch (_: Throwable) {
            null
        }
    }

    override fun writeBinaryFile(relPath: String, bytes: ByteArray): Boolean {
        return try {
            val clean = relPath.trim('/')
            val parentRel = clean.substringBeforeLast('/', "")
            val name = clean.substringAfterLast('/')
            createDirectory(parentRel)
            val existingId = resolveDocId(clean)
            val targetUri = if (existingId != null) {
                docUri(existingId)
            } else {
                val parentId = resolveDocId(parentRel) ?: return false
                val created = DocumentsContract.createDocument(resolver, docUri(parentId), "application/octet-stream", name)
                    ?: return false
                docIdCache[clean] = DocumentsContract.getDocumentId(created)
                created
            }
            resolver.openOutputStream(targetUri, "wt")?.use { out ->
                out.write(bytes)
                out.flush()
            } ?: return false
            true
        } catch (_: Throwable) {
            false
        }
    }

    override fun setLastModified(relPath: String, mtimeMs: Long) {
        // SAF DocumentProvider manages timestamps internally.
    }

    companion object {
        fun inspectCapabilities(context: Context, treeUri: Uri): SafCapabilities {
            val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
            val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId)
            return try {
                context.contentResolver.query(
                    docUri,
                    arrayOf(DocumentsContract.Document.COLUMN_FLAGS),
                    null,
                    null,
                    null
                )?.use { cursor ->
                    if (!cursor.moveToFirst()) return SafCapabilities()
                    val idx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_FLAGS)
                    if (idx < 0 || cursor.isNull(idx)) return SafCapabilities()
                    val flags = cursor.getInt(idx)
                    val canCreate = (flags and DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE) != 0
                    val canWrite = (flags and DocumentsContract.Document.FLAG_SUPPORTS_WRITE) != 0 || canCreate
                    val canDelete = (flags and DocumentsContract.Document.FLAG_SUPPORTS_DELETE) != 0
                    val canRename = (flags and DocumentsContract.Document.FLAG_SUPPORTS_RENAME) != 0
                    val canMove = (flags and DocumentsContract.Document.FLAG_SUPPORTS_MOVE) != 0
                    val missing = mutableListOf<String>()
                    if (!canCreate) missing.add("create")
                    if (!canDelete) missing.add("delete")
                    if (!canRename) missing.add("rename")
                    val warn = if (!canCreate) {
                        "SAF root does not permit creating files/folders"
                    } else if (missing.isNotEmpty()) {
                        "SAF provider may restrict: ${missing.joinToString(", ")}"
                    } else {
                        null
                    }
                    SafCapabilities(
                        canCreate = canCreate,
                        canWrite = canWrite,
                        canDelete = canDelete,
                        canRename = canRename,
                        canMove = canMove,
                        warning = warn
                    )
                } ?: SafCapabilities()
            } catch (_: Throwable) {
                SafCapabilities()
            }
        }

        fun safeKeyForUri(uri: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(uri.toByteArray(Charsets.UTF_8))
            return digest.take(12).joinToString("") { "%02x".format(it) }
        }

        fun safCacheDir(context: Context, diskKey: String): File {
            val dir = File(context.filesDir, "sds-inventories/${safeKeyForUri(diskKey)}")
            dir.mkdirs()
            return dir
        }
    }
}
