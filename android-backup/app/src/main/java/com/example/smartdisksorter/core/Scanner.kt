package com.example.smartdisksorter.core

import com.example.smartdisksorter.analysis.FileTypes
import com.example.smartdisksorter.storage.VolumeEntry
import com.example.smartdisksorter.storage.VolumeHandle
import java.util.Locale

sealed interface ScanEvent {
    data class Item(val item: ScannedItem) : ScanEvent
    data class Skipped(val entry: SkippedEntry) : ScanEvent
}

class Scanner(
    private val settings: Settings,
    private val progress: ProgressCallback? = null,
    private val cancel: CancelToken = CancelToken()
) {
    companion object {
        val SYSTEM_NAMES = setOf(
            AppConfig.META_DIR_NAME, ".Spotlight-V100", ".fseventsd", ".Trashes", ".TemporaryItems",
            ".DocumentRevisions-V100", ".PKInstallSandboxManager", ".PKInstallSandboxManager-SystemSoftware",
            "\$RECYCLE.BIN", "System Volume Information", ".DS_Store", ".localized", ".VolumeIcon.icns",
            ".apdisk", "Backups.backupdb", ".MobileBackups", ".HFS+ Private Directory Data\r",
            "Icon\r", ".com.apple.timemachine.donotpresent", "lost+found", ".Trash", ".sds-staging",
            ".thumbnails", "LOST.DIR"
        )

        val PROJECT_SUBDIR_HINTS = setOf(
            "premiere", "premiere pro", "resolve", "davinci", "davinci resolve", "final cut",
            "after effects", "ae", "pr", "project", "project files", "projects", "edit", "edits",
            "ableton", "lightroom", "catalog", "session", "sessions"
        )

        const val PARTIAL_PREFIX = ".sds-partial-"

        fun projectMarkerIn(names: List<String>): String? {
            for (name in names) {
                if (name in FileTypes.CODE_MARKERS || name.endsWith(".xcodeproj")) {
                    return "code-project"
                }
                val ext = if ('.' in name) name.substringAfterLast('.').lowercase(Locale.ROOT) else ""
                if (ext in FileTypes.PROJECT_FILE_MARKERS && !name.startsWith("._")) {
                    return FileTypes.PROJECT_FILE_MARKERS[ext]
                }
            }
            return null
        }

        fun bundleStats(volume: VolumeHandle, relRoot: String, cancel: CancelToken? = null): Triple<Long, Int, Long> {
            var total = 0L
            var files = 0
            var newest = volume.stat(relRoot)?.mtimeNs ?: 0L
            val stack = ArrayDeque<String>()
            stack.addLast(relRoot)
            while (stack.isNotEmpty()) {
                cancel?.check()
                val dir = stack.removeLast()
                val entries = try {
                    volume.listChildren(dir)
                } catch (_: Throwable) {
                    continue
                }
                for (entry in entries) {
                    if (entry.mtimeNs > newest) newest = entry.mtimeNs
                    if (entry.isSymlink) continue
                    if (entry.isDirectory) {
                        stack.addLast(entry.relPath)
                    } else {
                        total += entry.size
                        files++
                    }
                }
            }
            return Triple(total, files, newest)
        }
    }

    private var count = 0

    fun scan(volume: VolumeHandle): List<ScanEvent> {
        val results = mutableListOf<ScanEvent>()
        val topLevelSkip = setOf(settings.todeleteRoot, "Android")
        val stack = ArrayDeque<String>()
        stack.addLast("")

        while (stack.isNotEmpty()) {
            cancel.check()
            val relDir = stack.removeLast()
            val entries: List<VolumeEntry> = try {
                volume.listChildren(relDir)
            } catch (_: SecurityException) {
                results.add(ScanEvent.Skipped(SkippedEntry(volume.disk.key, volume.disk.name, relDir.ifEmpty { "." }, "permission denied")))
                continue
            } catch (e: Throwable) {
                results.add(
                    ScanEvent.Skipped(
                        SkippedEntry(
                            volume.disk.key,
                            volume.disk.name,
                            relDir.ifEmpty { "." },
                            "cannot read folder: ${e.message ?: "error"}"
                        )
                    )
                )
                continue
            }

            for (entry in entries) {
                cancel.check()
                val name = entry.name
                val rel = entry.relPath
                if (name in SYSTEM_NAMES || name.startsWith("._") || name.startsWith(PARTIAL_PREFIX)) {
                    continue
                }
                if (relDir.isEmpty() && name in topLevelSkip) {
                    continue
                }
                if (settings.skipHidden && name.startsWith(".")) {
                    continue
                }
                tick(volume.disk.name, rel)

                if (entry.isSymlink) {
                    results.add(ScanEvent.Skipped(SkippedEntry(volume.disk.key, volume.disk.name, rel, "symbolic link (never moved)")))
                    continue
                }
                if (entry.isDirectory) {
                    val btype = bundleType(volume, rel, name, isRootChild = relDir.isEmpty())
                    if (btype != null) {
                        val (size, fileCount, newest) = bundleStats(volume, rel, cancel)
                        results.add(
                            ScanEvent.Item(
                                ScannedItem(
                                    diskKey = volume.disk.key,
                                    diskName = volume.disk.name,
                                    relPath = rel,
                                    kind = ItemKind.BUNDLE,
                                    size = size,
                                    mtimeNs = newest,
                                    fileCount = fileCount,
                                    bundleType = btype
                                )
                            )
                        )
                    } else {
                        stack.addLast(rel)
                    }
                    continue
                }
                results.add(
                    ScanEvent.Item(
                        ScannedItem(
                            diskKey = volume.disk.key,
                            diskName = volume.disk.name,
                            relPath = rel,
                            kind = ItemKind.FILE,
                            size = entry.size,
                            mtimeNs = entry.mtimeNs,
                            birthtimeMs = entry.birthtimeMs
                        )
                    )
                )
            }
        }
        return results
    }

    private fun tick(diskName: String, rel: String) {
        count++
        if (progress != null && count % 100 == 0) {
            progress.invoke(null, "Scanning $diskName: $count entries... ${rel.takeLast(55)}")
        }
    }

    private fun bundleType(volume: VolumeHandle, relPath: String, name: String, isRootChild: Boolean): String? {
        val lower = name.lowercase(Locale.ROOT)
        for ((suffix, btype) in FileTypes.BUNDLE_SUFFIXES) {
            if (lower.endsWith(suffix) && lower.length > suffix.length) {
                return btype
            }
        }
        if (isRootChild && name == settings.libraryRoot) {
            return null
        }
        val children = try {
            volume.listChildren(relPath)
        } catch (_: Throwable) {
            return null
        }
        val names = children.map { it.name }
        val marker = projectMarkerIn(names)
        if (marker != null) return marker

        for (child in children) {
            if (child.isDirectory && !child.isSymlink && child.name.lowercase(Locale.ROOT) in PROJECT_SUBDIR_HINTS) {
                val subNames = try {
                    volume.listChildren(child.relPath).map { it.name }
                } catch (_: Throwable) {
                    continue
                }
                val subMarker = projectMarkerIn(subNames)
                if (subMarker != null && subMarker != "code-project") {
                    return subMarker
                }
            }
        }
        return null
    }
}
