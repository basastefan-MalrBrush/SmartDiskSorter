package com.example.smartdisksorter.analysis

import com.example.smartdisksorter.core.Classification
import com.example.smartdisksorter.core.CoreUtils
import com.example.smartdisksorter.core.FileAnalysis
import com.example.smartdisksorter.core.ItemKind
import com.example.smartdisksorter.core.ScannedItem
import com.example.smartdisksorter.core.Settings
import java.time.Instant
import java.time.ZoneId
import java.util.Locale

class Classifier(private val settings: Settings) {

    companion object {
        private val DOC_GROUP = mapOf(
            "pdf" to "PDF", "doc" to "Word", "docx" to "Word", "odt" to "Word", "pages" to "Word",
            "rtf" to "Text", "txt" to "Text", "md" to "Text", "markdown" to "Text", "tex" to "Text"
        )
        private val BUNDLE_FOLDERS = mapOf(
            "application" to listOf("Applications"),
            "installer" to listOf("Software/Installers"),
            "disk-image" to listOf("Software/Disk Images"),
            "photos-library" to listOf("Libraries"),
            "library" to listOf("Libraries"),
            "document" to listOf("Documents/Packages"),
            "design" to listOf("Design")
        )
        private val BUNDLE_CATEGORY = mapOf(
            "application" to "Applications", "installer" to "Software", "disk-image" to "Software",
            "photos-library" to "Libraries", "library" to "Libraries", "document" to "Documents",
            "design" to "Design", "code-project" to "Code", "video-project" to "Video",
            "audio-project" to "Audio", "photo-catalog" to "Photo"
        )

        fun resolveCategory(analysis: FileAnalysis): String {
            if (analysis.typeMismatch) {
                analysis.metadata["real_category"]?.let { return it }
            }
            val category = FileTypes.EXTENSION_TO_CATEGORY[analysis.extension]
                ?: MagicSniffer.categoryForMime(analysis.mime, analysis.detectedType)
            if (category != null) return category
            if (analysis.detectedType == "text") return "Documents"
            return "Other"
        }

        private fun c(vararg parts: String?): String {
            return parts.filterNotNull()
                .filter { it.isNotEmpty() }
                .joinToString("/") { CoreUtils.sanitizeComponent(it) }
        }
    }

    fun classify(item: ScannedItem): Classification {
        val analysis = item.analysis ?: error("analyze before classifying")
        if (item.kind == ItemKind.BUNDLE) {
            return classifyBundle(analysis)
        }

        val category = resolveCategory(analysis)
        val name = item.name.lowercase(Locale.ROOT)
        val date = analysis.bestDateEpochMs?.let {
            Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).toLocalDateTime()
        }
        val year = date?.year?.toString()
        val month = date?.let { String.format(Locale.US, "%d-%02d", it.year, it.monthValue) }
        val project = analysis.project
        val dated = analysis.dateSource != "mtime"

        fun done(candidates: List<String>, reason: String, split: String? = null, cat: String = category): Classification {
            val unique = candidates.filter { it.isNotEmpty() }.distinct()
            return Classification(category = cat, candidates = unique, splitKey = split, reason = reason)
        }

        return when (category) {
            "Photo" -> {
                if (FileTypes.SCREENSHOT_HINTS.any { it in name }) {
                    done(listOf(c("Photo", "Screenshots", year), "Photo/Screenshots"), "screenshot name")
                } else if (project != null) {
                    done(
                        listOf(c("Photo", year, project), c("Photo", year)),
                        "photo, project '$project', date from ${analysis.dateSource}",
                        month
                    )
                } else {
                    done(
                        listOf(if (year != null) c("Photo", year) else "Photo/Undated"),
                        "photo, date from ${analysis.dateSource}",
                        month
                    )
                }
            }
            "Video" -> {
                if (FileTypes.SCREEN_RECORDING_HINTS.any { it in name }) {
                    done(listOf("Video/Screen Recordings"), "screen recording name")
                } else if (project != null) {
                    done(
                        listOf(c("Video", "Projects", project), c("Video", year)),
                        "video, project '$project'",
                        month
                    )
                } else {
                    done(listOf(c("Video", year)), "video, date from ${analysis.dateSource}", month)
                }
            }
            "Audio" -> {
                val meta = analysis.metadata
                val artist = meta["albumartist"] ?: meta["artist"]
                val album = meta["album"]
                if (!artist.isNullOrBlank()) {
                    done(listOf(c("Music", artist, album), c("Music", artist), "Music/Unsorted"), "audio tags", cat = "Music")
                } else if (FileTypes.VOICE_MEMO_HINTS.any { it in name } &&
                    analysis.extension in setOf("m4a", "wav", "caf", "aac", "mp3")
                ) {
                    done(listOf(c("Audio", "Recordings", year), "Audio/Recordings"), "voice recording")
                } else if (project != null) {
                    done(listOf(c("Audio", "Projects", project), "Music/Unsorted"), "audio, project '$project'")
                } else {
                    done(listOf("Music/Unsorted"), "audio without tags", cat = "Music")
                }
            }
            "Documents", "Spreadsheets", "Presentations" -> {
                val docKey = if (analysis.typeMismatch) analysis.detectedType else analysis.extension
                val group = when (category) {
                    "Spreadsheets" -> "Spreadsheets"
                    "Presentations" -> "Presentations"
                    else -> DOC_GROUP[docKey] ?: DOC_GROUP[analysis.detectedType] ?: "Other"
                }
                val base = c("Documents", group)
                if (analysis.docTopic != null) {
                    val topic = analysis.docTopic
                    done(
                        listOf(c("Documents", topic, if (dated) year else null), c("Documents", topic)),
                        "content suggests $topic",
                        cat = "Documents"
                    )
                } else if (project != null) {
                    done(listOf(c("Documents", "Projects", project), base), "document, project '$project'", cat = "Documents")
                } else {
                    done(listOf(base), "$group document", month, cat = "Documents")
                }
            }
            "Books" -> done(listOf("Books"), "e-book")
            "Archives" -> done(listOf(c("Archives", project), c("Archives", year), "Archives"), "archive")
            "Disk Images" -> done(listOf("Software/Disk Images"), "disk image", cat = "Software")
            "Installers" -> done(listOf("Software/Installers"), "installer", cat = "Software")
            "Code" -> done(listOf(c("Code", "Projects", project), c("Code", "Snippets", analysis.extension)), "source code")
            "Design" -> done(listOf(c("Design", project), "Design"), "design file")
            "3D" -> done(listOf(c("3D", project), "3D"), "3D model")
            "Fonts" -> done(listOf("Fonts"), "font")
            "Subtitles" -> done(listOf(c("Video", "Projects", project), "Video/Subtitles"), "subtitle", cat = "Video")
            "Data" -> done(listOf(c("Data", project), "Data"), "data file")
            else -> {
                val extFolder = if (analysis.extension.isNotEmpty()) analysis.extension.uppercase(Locale.ROOT) else "No Extension"
                done(listOf(c("Other", project), c("Other", extFolder)), "unknown type", cat = "Other")
            }
        }
    }

    private fun classifyBundle(analysis: FileAnalysis): Classification {
        val btype = analysis.bundleType ?: "library"
        val category = BUNDLE_CATEGORY[btype] ?: "Other"
        return when (btype) {
            "code-project" -> Classification(category, listOf("Code/Projects"), reason = "code repository / project")
            "video-project" -> Classification(category, listOf("Video/Projects"), reason = "video editing project (kept intact)")
            "audio-project" -> Classification(category, listOf("Audio/Projects"), reason = "audio/DAW project (kept intact)")
            "photo-catalog" -> Classification(category, listOf("Photo/Catalogs"), reason = "photo catalog (kept intact)")
            else -> Classification(category, BUNDLE_FOLDERS[btype] ?: listOf("Other/Bundles"), reason = "$btype bundle")
        }
    }
}
