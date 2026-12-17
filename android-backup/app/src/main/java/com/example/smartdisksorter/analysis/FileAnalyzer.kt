package com.example.smartdisksorter.analysis

import com.example.smartdisksorter.core.AppConfig
import com.example.smartdisksorter.core.CoreUtils
import com.example.smartdisksorter.core.FileAnalysis
import com.example.smartdisksorter.core.ItemKind
import com.example.smartdisksorter.core.ScannedItem
import com.example.smartdisksorter.core.Settings
import com.example.smartdisksorter.storage.VolumeHandle

class FileAnalyzer(
    private val settings: Settings,
    extraGeneric: Set<String> = emptySet()
) {
    private val extraGenericLower = extraGeneric.map { it.lowercase() }.toSet()

    companion object {
        private val OFFICE_EXT = setOf("docx", "xlsx", "xlsm", "pptx", "odt", "ods", "odp")
        private val TEXT_EXT = setOf("txt", "md", "markdown", "rtf", "csv", "tsv", "tex")
        private val MP4_FAMILY = setOf("mp4", "mov", "m4v", "3gp", "m4a", "insv")

        private val COMPATIBLE: Map<String, Set<String>> = mapOf(
            "zip" to setOf(
                "docx", "xlsx", "xlsm", "pptx", "odt", "ods", "odp", "epub", "jar", "apk", "pages",
                "numbers", "key", "cbz", "xip", "idml", "sketch", "fig", "kra", "procreate", "usdz", "ipa"
            ),
            "ole" to setOf("doc", "xls", "ppt", "msi", "msg"),
            "tiff" to (FileTypes.CATEGORY_EXTENSIONS["Photo"] ?: emptySet()),
            "mp4" to (MP4_FAMILY + setOf("heic", "avif", "cr3")),
            "mov" to MP4_FAMILY,
            "mpeg-ts" to setOf("mts", "m2ts", "ts")
        )
    }

    fun analyze(volume: VolumeHandle, item: ScannedItem): FileAnalysis {
        if (item.kind == ItemKind.BUNDLE) {
            return analyzeBundle(item)
        }
        return analyzeFile(volume, item)
    }

    private fun analyzeBundle(item: ScannedItem): FileAnalysis {
        val ext = if ('.' in item.name) item.name.substringAfterLast('.').lowercase() else ""
        val bestMs = item.mtimeNs / 1_000_000L
        val project = if (ext.isNotEmpty()) item.name.substringBeforeLast('.') else item.name
        return FileAnalysis(
            extension = ext,
            mime = "inode/directory",
            detectedType = "bundle",
            bestDateEpochMs = bestMs,
            dateSource = "mtime",
            project = project,
            bundleType = item.bundleType,
            metadata = mapOf("files" to item.fileCount.toString()),
            analyzerVersion = AppConfig.ANALYZER_VERSION
        )
    }

    private fun analyzeFile(volume: VolumeHandle, item: ScannedItem): FileAnalysis {
        val name = item.name
        val ext = CoreUtils.extensionOf(name)

        val head = try {
            volume.readHead(item.relPath, MagicSniffer.HEAD_BYTES)
        } catch (_: Throwable) {
            ByteArray(0)
        }
        val isoSig = if (head.size == MagicSniffer.HEAD_BYTES && item.size > 33000L) {
            volume.readIsoSignature(item.relPath)
        } else null

        val (mime, label) = MagicSniffer.sniff(head, isoSig)
        val extCategory = FileTypes.EXTENSION_TO_CATEGORY[ext]
        val realCategory = MagicSniffer.categoryForMime(mime, label)
        val mismatch = ext.isNotEmpty() && realCategory != null && extCategory != null &&
            realCategory != extCategory && ext !in (COMPATIBLE[label] ?: emptySet())

        val category = if (mismatch) realCategory else (extCategory ?: realCategory)

        var extracted = ExtractedMetadata()
        when (category) {
            "Photo" -> extracted = MetadataExtractors.extractImage(volume, item.relPath)
            "Video", "Audio" -> {
                val mp4Meta = if (label in setOf("mp4", "mov", "m4a", "3gp") || ext in MP4_FAMILY) {
                    MetadataExtractors.extractMp4(volume, item.relPath, item.size)
                } else ExtractedMetadata()
                val audioMeta = if (category == "Audio") {
                    MetadataExtractors.extractAudio(volume, item.relPath)
                } else ExtractedMetadata()
                extracted = ExtractedMetadata(
                    capturedEpochMs = mp4Meta.capturedEpochMs ?: audioMeta.capturedEpochMs,
                    createdEpochMs = mp4Meta.createdEpochMs ?: audioMeta.createdEpochMs,
                    title = audioMeta.title ?: mp4Meta.title,
                    extra = mp4Meta.extra + audioMeta.extra
                )
            }
            "Documents", "Spreadsheets", "Presentations", "Books" -> {
                val limit = settings.contentSniffBytes
                extracted = when {
                    label == "pdf" -> MetadataExtractors.extractPdf(volume, item.relPath, limit)
                    ext in OFFICE_EXT -> MetadataExtractors.extractOffice(volume, item.relPath, limit)
                    ext in TEXT_EXT || label == "text" -> MetadataExtractors.extractText(volume, item.relPath, ext, limit)
                    else -> ExtractedMetadata()
                }
            }
        }

        val (bestDateMs, dateSource) = bestDate(item, extracted)
        val docTopic = if (category in setOf("Documents", "Spreadsheets", "Presentations")) {
            detectDocTopic(name, extracted.title.orEmpty(), extracted.text.orEmpty())
        } else null

        val meta = extracted.extra.toMutableMap()
        extracted.capturedEpochMs?.let { meta["captured_ms"] = it.toString() }
        extracted.createdEpochMs?.let { meta["created_ms"] = it.toString() }
        if (mismatch && realCategory != null) {
            meta["real_category"] = realCategory
        }

        return FileAnalysis(
            extension = ext,
            mime = mime,
            detectedType = label,
            typeMismatch = mismatch,
            bestDateEpochMs = bestDateMs,
            dateSource = dateSource,
            project = ProjectDetector.detectProject(item.relPath, extraGenericLower),
            docTopic = docTopic,
            metadata = meta,
            analyzerVersion = AppConfig.ANALYZER_VERSION
        )
    }

    private fun bestDate(item: ScannedItem, extracted: ExtractedMetadata): Pair<Long, String> {
        extracted.capturedEpochMs?.let { return it to "embedded" }
        extracted.createdEpochMs?.let { return it to "document" }
        MetadataExtractors.dateFromFilename(item.name)?.let { return it to "filename" }
        val mtimeMs = item.mtimeNs / 1_000_000L
        val birth = item.birthtimeMs
        if (birth != null && birth < mtimeMs) {
            return birth to "created"
        }
        return mtimeMs to "mtime"
    }

    private fun detectDocTopic(name: String, title: String, text: String): String? {
        val haystackName = "$name $title".lowercase()
        val haystackText = text.lowercase()
        var bestScore = 0
        var bestTopic: String? = null
        for ((topic, keywords) in FileTypes.DOCUMENT_TOPICS) {
            var score = 0
            for (kw in keywords) {
                if (kw in haystackName) score += 3
                score += countOccurrences(haystackText, kw, max = 3)
            }
            if (score >= 2 && score > bestScore) {
                bestScore = score
                bestTopic = topic
            }
        }
        return bestTopic
    }

    private fun countOccurrences(text: String, needle: String, max: Int): Int {
        if (needle.isEmpty() || text.isEmpty()) return 0
        var count = 0
        var idx = 0
        while (count < max) {
            val found = text.indexOf(needle, idx)
            if (found < 0) break
            count++
            idx = found + needle.length
        }
        return count
    }
}
