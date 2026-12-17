package com.example.smartdisksorter.analysis

import android.media.MediaMetadataRetriever
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.exifinterface.media.ExifInterface
import com.example.smartdisksorter.storage.VolumeHandle
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.StringReader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.zip.Inflater
import java.util.zip.ZipInputStream

data class ExtractedMetadata(
    val capturedEpochMs: Long? = null,
    val createdEpochMs: Long? = null,
    val title: String? = null,
    val text: String? = null,
    val extra: Map<String, String> = emptyMap()
)

object MetadataExtractors {

    private val MIN_PLAUSIBLE_MS = LocalDate.of(1971, 1, 1)
        .atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()

    private fun plausibleMs(epochMs: Long?): Long? {
        if (epochMs == null) return null
        val maxMs = System.currentTimeMillis() + 2L * 86_400_000L
        return if (epochMs in MIN_PLAUSIBLE_MS..maxMs) epochMs else null
    }

    private val FILENAME_DATE = Regex("""(?<!\d)((?:19|20)\d{2})[-_.]?(0[1-9]|1[0-2])[-_.]?(0[1-9]|[12]\d|3[01])(?!\d)""")

    fun dateFromFilename(name: String): Long? {
        val m = FILENAME_DATE.find(name) ?: return null
        return try {
            val date = LocalDate.of(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt())
            plausibleMs(date.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli())
        } catch (_: Throwable) {
            null
        }
    }

    private fun parseExifDate(value: String?): Long? {
        val text = value?.trim()?.replace("\u0000", "")?.takeIf { it.isNotEmpty() } ?: return null
        val patterns = listOf(
            DateTimeFormatter.ofPattern("yyyy:MM:dd HH:mm:ss", Locale.US),
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.US),
            DateTimeFormatter.ofPattern("yyyy:MM:dd", Locale.US)
        )
        for ((idx, fmt) in patterns.withIndex()) {
            try {
                val ldt = if (idx == 2) {
                    LocalDate.parse(text.take(10), fmt).atStartOfDay()
                } else {
                    LocalDateTime.parse(text.take(19), fmt)
                }
                return plausibleMs(ldt.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli())
            } catch (_: Throwable) {
            }
        }
        return null
    }

    fun extractImage(volume: VolumeHandle, relPath: String): ExtractedMetadata {
        return try {
            volume.openInputStream(relPath).use { ins ->
                val exif = ExifInterface(ins)
                val extra = mutableMapOf<String, String>()
                val width = exif.getAttributeInt(ExifInterface.TAG_IMAGE_WIDTH, 0)
                val height = exif.getAttributeInt(ExifInterface.TAG_IMAGE_LENGTH, 0)
                if (width > 0 && height > 0) {
                    extra["width"] = width.toString()
                    extra["height"] = height.toString()
                }
                val captured = parseExifDate(exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL))
                    ?: parseExifDate(exif.getAttribute(ExifInterface.TAG_DATETIME_DIGITIZED))
                    ?: parseExifDate(exif.getAttribute(ExifInterface.TAG_DATETIME))
                val make = exif.getAttribute(ExifInterface.TAG_MAKE)?.trim('\u0000', ' ')
                val model = exif.getAttribute(ExifInterface.TAG_MODEL)?.trim('\u0000', ' ')
                val camera = listOfNotNull(make, model).filter { it.isNotEmpty() }.joinToString(" ")
                if (camera.isNotEmpty()) extra["camera"] = camera
                ExtractedMetadata(capturedEpochMs = captured, extra = extra)
            }
        } catch (_: Throwable) {
            ExtractedMetadata()
        }
    }

    private const val EPOCH_1904_SEC = -2082844800L // Seconds from 1904-01-01 to 1970-01-01

    fun extractMp4(volume: VolumeHandle, relPath: String, fileSize: Long): ExtractedMetadata {
        // Pure-stream MP4/MOV atom walker for moov/mvhd
        return try {
            volume.openInputStream(relPath).use { ins ->
                val result = parseMp4Atoms(ins, fileSize)
                result
            }
        } catch (_: Throwable) {
            ExtractedMetadata()
        }
    }

    private fun readFully(ins: InputStream, buf: ByteArray): Int {
        var off = 0
        while (off < buf.size) {
            val n = ins.read(buf, off, buf.size - off)
            if (n <= 0) break
            off += n
        }
        return off
    }

    private fun skipFully(ins: InputStream, count: Long) {
        var rem = count
        val scratch = ByteArray(8192)
        while (rem > 0L) {
            val skipped = ins.skip(rem)
            if (skipped > 0L) {
                rem -= skipped
            } else {
                val r = ins.read(scratch, 0, minOf(rem, scratch.size.toLong()).toInt())
                if (r <= 0) break
                rem -= r
            }
        }
    }

    private fun parseMp4Atoms(ins: InputStream, totalSize: Long): ExtractedMetadata {
        var pos = 0L
        val hdr = ByteArray(8)
        while (pos + 8L <= totalSize) {
            if (readFully(ins, hdr) < 8) return ExtractedMetadata()
            val bb = ByteBuffer.wrap(hdr).order(ByteOrder.BIG_ENDIAN)
            var size = bb.int.toLong() and 0xFFFFFFFFL
            val kind = String(hdr, 4, 4, Charsets.ISO_8859_1)
            var headerLen = 8L
            if (size == 1L) {
                val ext = ByteArray(8)
                if (readFully(ins, ext) < 8) return ExtractedMetadata()
                size = ByteBuffer.wrap(ext).order(ByteOrder.BIG_ENDIAN).long
                headerLen = 16L
            } else if (size == 0L) {
                size = totalSize - pos
            }
            if (size < headerLen) return ExtractedMetadata()
            if (kind == "moov") {
                return parseMoovChildren(ins, size - headerLen)
            }
            skipFully(ins, size - headerLen)
            pos += size
        }
        return ExtractedMetadata()
    }

    private fun parseMoovChildren(ins: InputStream, moovBodyLen: Long): ExtractedMetadata {
        var pos = 0L
        val hdr = ByteArray(8)
        while (pos + 8L <= moovBodyLen) {
            if (readFully(ins, hdr) < 8) return ExtractedMetadata()
            val bb = ByteBuffer.wrap(hdr).order(ByteOrder.BIG_ENDIAN)
            var size = bb.int.toLong() and 0xFFFFFFFFL
            val kind = String(hdr, 4, 4, Charsets.ISO_8859_1)
            var headerLen = 8L
            if (size == 1L) {
                val ext = ByteArray(8)
                if (readFully(ins, ext) < 8) return ExtractedMetadata()
                size = ByteBuffer.wrap(ext).order(ByteOrder.BIG_ENDIAN).long
                headerLen = 16L
            } else if (size == 0L) {
                size = moovBodyLen - pos
            }
            if (size < headerLen) return ExtractedMetadata()
            val bodyLen = size - headerLen
            if (kind == "mvhd" && bodyLen >= 20L) {
                val mvhd = ByteArray(minOf(bodyLen, 64L).toInt())
                if (readFully(ins, mvhd) < 20) return ExtractedMetadata()
                val mbb = ByteBuffer.wrap(mvhd).order(ByteOrder.BIG_ENDIAN)
                val version = mvhd[0].toInt() and 0xFF
                mbb.position(4)
                val createdSec: Long
                val timescale: Long
                val duration: Long
                if (version == 1 && mvhd.size >= 32) {
                    createdSec = mbb.long
                    mbb.long // mod
                    timescale = mbb.int.toLong() and 0xFFFFFFFFL
                    duration = mbb.long
                } else {
                    createdSec = mbb.int.toLong() and 0xFFFFFFFFL
                    mbb.int // mod
                    timescale = mbb.int.toLong() and 0xFFFFFFFFL
                    duration = mbb.int.toLong() and 0xFFFFFFFFL
                }
                val extra = mutableMapOf<String, String>()
                if (timescale > 0L) {
                    val durS = duration.toDouble() / timescale.toDouble()
                    extra["duration_s"] = String.format(Locale.US, "%.2f", durS)
                }
                val captured = if (createdSec > 0L) {
                    plausibleMs((EPOCH_1904_SEC + createdSec) * 1000L)
                } else null
                return ExtractedMetadata(capturedEpochMs = captured, extra = extra)
            }
            skipFully(ins, bodyLen)
            pos += size
        }
        return ExtractedMetadata()
    }

    fun extractAudio(volume: VolumeHandle, relPath: String): ExtractedMetadata {
        val mmr = MediaMetadataRetriever()
        return try {
            val filePath = volume.disk.filePath
            if (filePath != null) {
                mmr.setDataSource(java.io.File(filePath, relPath).absolutePath)
            } else {
                // MediaMetadataRetriever can read via FileInputStream FD if seekable; skip gracefully if SAF stream
                return ExtractedMetadata()
            }
            val extra = mutableMapOf<String, String>()
            fun put(key: Int, name: String) {
                mmr.extractMetadata(key)?.trim()?.takeIf { it.isNotEmpty() }?.let { extra[name] = it }
            }
            put(MediaMetadataRetriever.METADATA_KEY_ARTIST, "artist")
            put(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST, "albumartist")
            put(MediaMetadataRetriever.METADATA_KEY_ALBUM, "album")
            put(MediaMetadataRetriever.METADATA_KEY_TITLE, "title")
            put(MediaMetadataRetriever.METADATA_KEY_DATE, "date")
            put(MediaMetadataRetriever.METADATA_KEY_GENRE, "genre")
            mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.let { ms ->
                extra["duration_s"] = String.format(Locale.US, "%.2f", ms / 1000.0)
            }
            ExtractedMetadata(title = extra["title"], extra = extra)
        } catch (_: Throwable) {
            ExtractedMetadata()
        } finally {
            try {
                mmr.release()
            } catch (_: Throwable) {
            }
        }
    }

    private fun parseIsoDate(text: String?): Long? {
        val s = text?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return try {
            plausibleMs(Instant.parse(s).toEpochMilli())
        } catch (_: Throwable) {
            try {
                plausibleMs(OffsetDateTime.parse(s).toInstant().toEpochMilli())
            } catch (_: Throwable) {
                try {
                    plausibleMs(LocalDateTime.parse(s.take(19)).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli())
                } catch (_: Throwable) {
                    try {
                        plausibleMs(LocalDate.parse(s.take(10)).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli())
                    } catch (_: Throwable) {
                        null
                    }
                }
            }
        }
    }

    private val TAG_REGEX = Regex("""<[^>]+>""")

    fun extractOffice(volume: VolumeHandle, relPath: String, limit: Int): ExtractedMetadata {
        return try {
            var title: String? = null
            var author: String? = null
            var created: Long? = null
            val textChunks = StringBuilder()

            volume.openInputStream(relPath).use { ins ->
                ZipInputStream(ins).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null) {
                        val name = entry.name
                        if (name == "docProps/core.xml" || name == "meta.xml") {
                            val xml = readLimitedUtf8(zis, 128 * 1024)
                            val parsed = parseOfficeXml(xml)
                            title = title ?: parsed.first
                            author = author ?: parsed.second
                            created = created ?: parsed.third
                        } else if (
                            name == "word/document.xml" ||
                            name == "content.xml" ||
                            name.startsWith("ppt/slides/slide") ||
                            name.startsWith("xl/sharedStrings")
                        ) {
                            if (textChunks.length < limit) {
                                val raw = readLimitedUtf8(zis, limit * 4)
                                val stripped = TAG_REGEX.replace(raw, " ")
                                textChunks.append(stripped).append(' ')
                            }
                        }
                        zis.closeEntry()
                        entry = zis.nextEntry
                    }
                }
            }

            val extra = mutableMapOf<String, String>()
            if (!title.isNullOrBlank()) extra["title"] = title!!.trim()
            if (!author.isNullOrBlank()) extra["author"] = author!!.trim()
            ExtractedMetadata(
                createdEpochMs = created,
                title = title?.trim(),
                text = textChunks.toString().take(limit),
                extra = extra
            )
        } catch (_: Throwable) {
            ExtractedMetadata()
        }
    }

    private fun readLimitedUtf8(ins: InputStream, maxBytes: Int): String {
        val baos = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        var total = 0
        while (total < maxBytes) {
            val n = ins.read(buf, 0, minOf(buf.size, maxBytes - total))
            if (n <= 0) break
            baos.write(buf, 0, n)
            total += n
        }
        return baos.toByteArray().toString(Charsets.UTF_8)
    }

    private fun parseOfficeXml(xml: String): Triple<String?, String?, Long?> {
        var title: String? = null
        var author: String? = null
        var created: Long? = null
        try {
            val factory = XmlPullParserFactory.newInstance().apply { isNamespaceAware = true }
            val parser = factory.newPullParser()
            parser.setInput(StringReader(xml))
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG) {
                    when (parser.name) {
                        "title" -> title = parser.nextText()
                        "creator", "initial-creator" -> if (author == null) author = parser.nextText()
                        "created", "creation-date" -> if (created == null) created = parseIsoDate(parser.nextText())
                    }
                }
                event = parser.next()
            }
        } catch (_: Throwable) {
        }
        return Triple(title, author, created)
    }

    private val PDF_TITLE = Regex("""/Title\s*\(([^)]{1,200})\)""")
    private val PDF_AUTHOR = Regex("""/Author\s*\(([^)]{1,200})\)""")
    private val PDF_DATE = Regex("""/CreationDate\s*\(D?:?(\d{4})(\d{2})?(\d{2})?""")
    private val PDF_TEXT_OP = Regex("""\(([^()\\]{1,200})\)\s*Tj""")

    fun extractPdf(volume: VolumeHandle, relPath: String, limit: Int): ExtractedMetadata {
        return try {
            val headBytes = volume.readHead(relPath, minOf(limit * 2, 256 * 1024))
            val latin = String(headBytes, Charsets.ISO_8859_1)
            val extra = mutableMapOf<String, String>()
            val title = PDF_TITLE.find(latin)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }
            val author = PDF_AUTHOR.find(latin)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }
            if (title != null) extra["title"] = title
            if (author != null) extra["author"] = author
            val dateMatch = PDF_DATE.find(latin)
            val created = if (dateMatch != null) {
                try {
                    val y = dateMatch.groupValues[1].toInt()
                    val m = dateMatch.groupValues[2].toIntOrNull() ?: 1
                    val d = dateMatch.groupValues[3].toIntOrNull() ?: 1
                    plausibleMs(LocalDate.of(y, m, d).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli())
                } catch (_: Throwable) {
                    null
                }
            } else null

            val sb = StringBuilder()
            for (m in PDF_TEXT_OP.findAll(latin)) {
                sb.append(m.groupValues[1]).append(' ')
                if (sb.length >= limit) break
            }
            // Also try decompressing first few FlateDecode streams for text extraction
            if (sb.length < 256) {
                var idx = 0
                var streams = 0
                while (streams < 4 && sb.length < limit) {
                    val streamPos = latin.indexOf("stream", idx)
                    if (streamPos < 0) break
                    var dataStart = streamPos + 6
                    if (dataStart < headBytes.size && headBytes[dataStart] == '\r'.code.toByte()) dataStart++
                    if (dataStart < headBytes.size && headBytes[dataStart] == '\n'.code.toByte()) dataStart++
                    val endStream = latin.indexOf("endstream", dataStart)
                    if (endStream > dataStart) {
                        val compressed = headBytes.copyOfRange(dataStart, endStream)
                        try {
                            val inflater = Inflater()
                            inflater.setInput(compressed)
                            val out = ByteArray(16384)
                            val len = inflater.inflate(out)
                            inflater.end()
                            if (len > 0) {
                                val decoded = String(out, 0, len, Charsets.ISO_8859_1)
                                for (tm in PDF_TEXT_OP.findAll(decoded)) {
                                    sb.append(tm.groupValues[1]).append(' ')
                                    if (sb.length >= limit) break
                                }
                            }
                        } catch (_: Throwable) {
                        }
                        idx = endStream + 9
                        streams++
                    } else {
                        break
                    }
                }
            }
            ExtractedMetadata(
                createdEpochMs = created,
                title = title,
                text = sb.toString().take(limit),
                extra = extra
            )
        } catch (_: Throwable) {
            ExtractedMetadata()
        }
    }

    private val RTF_STRIP = Regex("""\\[a-z]+-?\d* ?|[{}]""")

    fun extractText(volume: VolumeHandle, relPath: String, ext: String, limit: Int): ExtractedMetadata {
        return try {
            val raw = volume.readHead(relPath, limit)
            val charsets = listOf(
                Charsets.UTF_8,
                Charsets.UTF_16,
                Charset.forName("windows-1250"),
                Charsets.ISO_8859_1
            )
            var decoded = ""
            for (cs in charsets) {
                try {
                    val dec = cs.newDecoder()
                        .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                        .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                    decoded = dec.decode(ByteBuffer.wrap(raw)).toString()
                    break
                } catch (_: Throwable) {
                }
            }
            if (decoded.isEmpty() && raw.isNotEmpty()) {
                decoded = String(raw, Charsets.ISO_8859_1)
            }
            if (ext == "rtf") {
                decoded = RTF_STRIP.replace(decoded, " ")
            }
            ExtractedMetadata(text = decoded)
        } catch (_: Throwable) {
            ExtractedMetadata()
        }
    }
}
