package com.example.smartdisksorter.storage

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.storage.StorageManager
import android.os.storage.StorageVolume
import android.provider.DocumentsContract
import android.system.Os
import androidx.documentfile.provider.DocumentFile
import com.example.smartdisksorter.core.DiskInfo
import java.io.File

class DiskDetector(private val context: Context) : VolumeProvider {

    private val prefs = context.getSharedPreferences("sds_volumes", Context.MODE_PRIVATE)

    fun getSavedTreeUris(): List<String> {
        val raw = prefs.getStringSet("tree_uris", emptySet()) ?: emptySet()
        // Keep only URIs that still have valid persisted permissions
        val valid = context.contentResolver.persistedUriPermissions
            .filter { it.isReadPermission && it.isWritePermission }
            .map { it.uri.toString() }
            .toSet()
        return raw.filter { it in valid }.sorted()
    }

    fun addTreeUri(uri: Uri) {
        try {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            context.contentResolver.takePersistableUriPermission(uri, flags)
        } catch (_: SecurityException) {
            // Some providers may not support persistable grants across reboot
        }
        val current = (prefs.getStringSet("tree_uris", emptySet()) ?: emptySet()).toMutableSet()
        current.add(uri.toString())
        prefs.edit().putStringSet("tree_uris", current).apply()
    }

    fun removeTreeUri(uriStr: String) {
        val current = (prefs.getStringSet("tree_uris", emptySet()) ?: emptySet()).toMutableSet()
        current.remove(uriStr)
        prefs.edit().putStringSet("tree_uris", current).apply()
        try {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            context.contentResolver.releasePersistableUriPermission(Uri.parse(uriStr), flags)
        } catch (_: Throwable) {
        }
    }

    fun listVolumes(includeInternal: Boolean = false): List<DiskInfo> {
        val disks = mutableListOf<DiskInfo>()
        val seenKeys = mutableSetOf<String>()

        // 1. User-granted SAF tree volumes (USB drives, SD cards, or chosen folders)
        for (uriStr in getSavedTreeUris()) {
            val uri = Uri.parse(uriStr)
            val doc = DocumentFile.fromTreeUri(context, uri)
            if (doc == null || !doc.exists() || !doc.isDirectory) continue
            val docName = doc.name?.takeIf { it.isNotBlank() }
                ?: DocumentsContract.getTreeDocumentId(uri).substringAfterLast(':').ifBlank { "Storage Volume" }
            val safStat = statForSafTree(uri)
            val caps = SafVolumeHandle.inspectCapabilities(context, uri)
            val key = "saf::$uriStr"
            seenKeys.add(key)
            val isInternal = uriStr.contains("primary%3A", ignoreCase = true)
            if (isInternal && !includeInternal) continue
            val warnings = listOfNotNull(
                caps.warning,
                if (safStat.capacityUnknown) "Free/total capacity unavailable via SAF provider" else null
            )
            disks.add(
                DiskInfo(
                    key = key,
                    name = docName,
                    mountLabel = safStat.path ?: docName,
                    total = safStat.total,
                    used = safStat.used,
                    free = safStat.free,
                    fsType = "SAF",
                    isInternal = isInternal,
                    isRemovable = !isInternal,
                    isWritable = doc.canWrite() && caps.canCreate,
                    bus = if (isInternal) "Internal" else "External / SAF",
                    uuid = SafVolumeHandle.safeKeyForUri(uriStr),
                    treeUri = uriStr,
                    filePath = safStat.path,
                    capacityUnknown = safStat.capacityUnknown,
                    capabilityWarning = warnings.joinToString("; ").takeIf { it.isNotEmpty() }
                )
            )
        }

        // 2. Hardware volumes detected by Android StorageManager
        val sm = context.getSystemService(Context.STORAGE_SERVICE) as StorageManager
        for (vol in sm.storageVolumes) {
            val state = vol.state
            if (state != Environment.MEDIA_MOUNTED && state != Environment.MEDIA_MOUNTED_READ_ONLY) continue
            val isInternal = vol.isPrimary && !vol.isRemovable
            if (isInternal && !includeInternal) continue

            val dir: File? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) vol.directory else null
            val key = if (dir != null) "file::${dir.absolutePath}" else "vol::${vol.uuid ?: vol.getDescription(context)}"
            // Skip if already represented as a granted SAF tree pointing to the same path
            if (dir != null && disks.any { it.filePath == dir.absolutePath }) continue
            if (!seenKeys.add(key)) continue

            val writableFs = state == Environment.MEDIA_MOUNTED
            val directWritable = writableFs && dir != null && dir.canRead() && dir.canWrite()
            val (total, used, free) = if (dir != null) statForPath(dir) else Triple(0L, 0L, 0L)
            val volName = vol.getDescription(context) ?: dir?.name ?: "Volume"

            disks.add(
                DiskInfo(
                    key = key,
                    name = volName,
                    mountLabel = dir?.absolutePath ?: (vol.uuid ?: "StorageVolume"),
                    total = total,
                    used = used,
                    free = free,
                    fsType = if (vol.isRemovable) "External" else "Internal",
                    isInternal = isInternal,
                    isRemovable = vol.isRemovable,
                    isWritable = writableFs,
                    bus = if (vol.isRemovable) "USB / SD" else "Internal Flash",
                    uuid = vol.uuid ?: "",
                    filePath = dir?.absolutePath,
                    needsPermissionGrant = writableFs && !directWritable,
                    capacityUnknown = dir == null || total == 0L
                )
            )
        }

        return disks.sortedWith(compareBy<DiskInfo> { it.isInternal }.thenBy { it.name.lowercase() })
    }

    override fun openHandle(disk: DiskInfo): VolumeHandle {
        return when {
            disk.treeUri != null -> SafVolumeHandle(context, disk, Uri.parse(disk.treeUri))
            disk.filePath != null -> FileVolumeHandle(disk, File(disk.filePath))
            else -> throw IllegalStateException("No accessible root for volume ${disk.name}")
        }
    }

    override fun refresh(disk: DiskInfo): DiskInfo {
        if (disk.treeUri != null) {
            val uri = Uri.parse(disk.treeUri)
            val safStat = statForSafTree(uri)
            val caps = SafVolumeHandle.inspectCapabilities(context, uri)
            val warnings = listOfNotNull(
                caps.warning,
                if (safStat.capacityUnknown) "Free/total capacity unavailable via SAF provider" else null
            )
            return disk.copy(
                total = safStat.total,
                used = safStat.used,
                free = safStat.free,
                capacityUnknown = safStat.capacityUnknown,
                isWritable = caps.canCreate && disk.isWritable,
                capabilityWarning = warnings.joinToString("; ").takeIf { it.isNotEmpty() }
            )
        }
        if (disk.filePath != null) {
            val (total, used, free) = statForPath(File(disk.filePath))
            return disk.copy(
                total = total,
                used = used,
                free = free,
                capacityUnknown = total <= 0L
            )
        }
        return disk
    }

    fun createOpenTreeIntentForVolume(disk: DiskInfo): Intent? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val sm = context.getSystemService(Context.STORAGE_SERVICE) as StorageManager
        val match: StorageVolume? = sm.storageVolumes.firstOrNull { vol ->
            val dir = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) vol.directory?.absolutePath else null
            (disk.filePath != null && dir == disk.filePath) ||
                (disk.uuid.isNotBlank() && vol.uuid == disk.uuid)
        }
        return match?.createOpenDocumentTreeIntent()
    }

    private fun statForPath(dir: File): Triple<Long, Long, Long> {
        return try {
            val sf = StatFs(dir.absolutePath)
            val total = sf.totalBytes
            val free = sf.availableBytes
            val used = (total - free).coerceAtLeast(0L)
            Triple(total, used, free)
        } catch (_: Throwable) {
            Triple(0L, 0L, 0L)
        }
    }

    private data class SafStat(
        val total: Long,
        val used: Long,
        val free: Long,
        val path: String?,
        val capacityUnknown: Boolean
    )

    private fun statForSafTree(uri: Uri): SafStat {
        val docId = DocumentsContract.getTreeDocumentId(uri)
        val colonIdx = docId.indexOf(':')
        val volumePart = if (colonIdx >= 0) docId.substring(0, colonIdx) else docId
        val relPart = if (colonIdx >= 0) docId.substring(colonIdx + 1) else ""

        // Try resolving physical mount path from StorageManager so StatFs reports exact disk capacity
        val sm = context.getSystemService(Context.STORAGE_SERVICE) as StorageManager
        var candidateDir: File? = null
        if (volumePart.equals("primary", ignoreCase = true)) {
            val base = Environment.getExternalStorageDirectory()
            candidateDir = if (relPart.isEmpty()) base else File(base, relPart)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val match = sm.storageVolumes.firstOrNull { it.uuid.equals(volumePart, ignoreCase = true) }
            val base = match?.directory
            if (base != null) {
                candidateDir = if (relPart.isEmpty()) base else File(base, relPart)
            }
        }
        if (candidateDir != null && candidateDir.exists()) {
            val (total, used, free) = statForPath(candidateDir)
            if (total > 0L) {
                return SafStat(total, used, free, candidateDir.absolutePath, capacityUnknown = false)
            }
        }

        // Try Os.fstatvfs directly on the SAF document descriptor (works on some external/USB providers)
        try {
            val docUri = DocumentsContract.buildDocumentUriUsingTree(uri, docId)
            context.contentResolver.openFileDescriptor(docUri, "r")?.use { pfd ->
                val st = Os.fstatvfs(pfd.fileDescriptor)
                if (st.f_blocks > 0L && st.f_frsize > 0L) {
                    val total = st.f_blocks * st.f_frsize
                    val free = st.f_bavail * st.f_frsize
                    val used = (total - free).coerceAtLeast(0L)
                    return SafStat(total, used, free, candidateDir?.absolutePath, capacityUnknown = false)
                }
            }
        } catch (_: Throwable) {
        }

        // Never fabricate capacity from primary internal storage when external SAF volume stats are unavailable.
        return SafStat(0L, 0L, 0L, candidateDir?.absolutePath, capacityUnknown = true)
    }
}
