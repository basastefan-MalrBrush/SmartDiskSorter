package com.example.smartdisksorter.analysis

import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

object MagicSniffer {
    const val HEAD_BYTES = 8192

    private data class Sig(val offset: Int, val bytes: ByteArray, val mime: String, val label: String)

    private fun s(offset: Int, bytes: ByteArray, mime: String, label: String) = Sig(offset, bytes, mime, label)
    private fun ascii(str: String) = str.toByteArray(Charsets.US_ASCII)

    private val SIGNATURES = listOf(
        s(0, byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()), "image/jpeg", "jpeg"),
        s(0, byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A), "image/png", "png"),
        s(0, ascii("GIF87a"), "image/gif", "gif"),
        s(0, ascii("GIF89a"), "image/gif", "gif"),
        s(0, ascii("BM"), "image/bmp", "bmp"),
        s(0, ascii("8BPS"), "image/vnd.adobe.photoshop", "psd"),
        s(0, ascii("%PDF-"), "application/pdf", "pdf"),
        s(0, ascii("{\\rtf"), "application/rtf", "rtf"),
        s(0, byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07), "application/vnd.rar", "rar"),
        s(0, byteArrayOf(0x37, 0x7A, 0xBC.toByte(), 0xAF.toByte(), 0x27, 0x1C), "application/x-7z-compressed", "7z"),
        s(0, byteArrayOf(0x1F, 0x8B.toByte()), "application/gzip", "gzip"),
        s(0, ascii("BZh"), "application/x-bzip2", "bzip2"),
        s(0, byteArrayOf(0xFD.toByte(), 0x37, 0x7A, 0x58, 0x5A, 0x00), "application/x-xz", "xz"),
        s(0, byteArrayOf(0x28, 0xB5.toByte(), 0x2F, 0xFD.toByte()), "application/zstd", "zstd"),
        s(0, byteArrayOf(0x50, 0x4B, 0x03, 0x04), "application/zip", "zip"),
        s(0, byteArrayOf(0x50, 0x4B, 0x05, 0x06), "application/zip", "zip"),
        s(0, ascii("fLaC"), "audio/flac", "flac"),
        s(0, ascii("ID3"), "audio/mpeg", "mp3"),
        s(0, ascii("OggS"), "audio/ogg", "ogg"),
        s(0, ascii("MThd"), "audio/midi", "midi"),
        s(0, byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()), "video/x-matroska", "matroska"),
        s(0, byteArrayOf(0x00, 0x00, 0x01, 0xBA.toByte()), "video/mpeg", "mpeg"),
        s(0, byteArrayOf(0x47), "video/mp2t", "mpeg-ts"),
        s(0, byteArrayOf(0x30, 0x26, 0xB2.toByte(), 0x75, 0x8E.toByte(), 0x66, 0xCF.toByte(), 0x11), "video/x-ms-asf", "asf"),
        s(0, byteArrayOf(0x46, 0x4C, 0x56, 0x01), "video/x-flv", "flv"),
        s(0, ascii("SQLite format 3\u0000"), "application/vnd.sqlite3", "sqlite"),
        s(0, byteArrayOf(0xD0.toByte(), 0xCF.toByte(), 0x11, 0xE0.toByte(), 0xA1.toByte(), 0xB1.toByte(), 0x1A, 0xE1.toByte()), "application/x-ole-storage", "ole"),
        s(0, byteArrayOf(0x7F, 0x45, 0x4C, 0x46), "application/x-executable", "elf"),
        s(0, byteArrayOf(0xCF.toByte(), 0xFA.toByte(), 0xED.toByte(), 0xFE.toByte()), "application/x-mach-binary", "macho"),
        s(0, byteArrayOf(0xCA.toByte(), 0xFE.toByte(), 0xBA.toByte(), 0xBE.toByte()), "application/x-mach-binary", "macho"),
        s(0, ascii("MZ"), "application/x-msdownload", "exe"),
        s(0, ascii("xar!"), "application/x-xar", "xar"),
        s(0, ascii("wOFF"), "font/woff", "woff"),
        s(0, ascii("wOF2"), "font/woff2", "woff2"),
        s(0, ascii("OTTO"), "font/otf", "otf"),
        s(0, byteArrayOf(0x00, 0x01, 0x00, 0x00, 0x00), "font/ttf", "ttf"),
        s(0, ascii("AT&TFORM"), "image/vnd.djvu", "djvu"),
        s(0, ascii("BLENDER"), "application/x-blender", "blend"),
        s(257, ascii("ustar"), "application/x-tar", "tar")
    )

    private val FTYP_BRANDS: Map<String, Pair<String, String>> = mapOf(
        "qt  " to ("video/quicktime" to "mov"),
        "heic" to ("image/heic" to "heic"), "heix" to ("image/heic" to "heic"),
        "hevc" to ("image/heic" to "heic"), "heim" to ("image/heic" to "heic"),
        "mif1" to ("image/heif" to "heif"), "msf1" to ("image/heif" to "heif"),
        "avif" to ("image/avif" to "avif"),
        "M4A " to ("audio/mp4" to "m4a"), "M4B " to ("audio/mp4" to "m4a"), "M4P " to ("audio/mp4" to "m4a"),
        "crx " to ("image/x-canon-cr3" to "cr3"),
        "3gp4" to ("video/3gpp" to "3gp"), "3gp5" to ("video/3gpp" to "3gp"), "3g2a" to ("video/3gpp2" to "3gp")
    )

    private fun matchAt(buf: ByteArray, offset: Int, sig: ByteArray): Boolean {
        if (offset < 0 || buf.size < offset + sig.size) return false
        for (i in sig.indices) {
            if (buf[offset + i] != sig[i]) return false
        }
        return true
    }

    private fun looksLikeText(head: ByteArray): Boolean {
        if (head.isEmpty()) return false
        val sample = if (head.size > 4096) head.copyOf(4096) else head
        if (sample.contains(0.toByte())) {
            return (sample.size >= 2 && ((sample[0] == 0xFF.toByte() && sample[1] == 0xFE.toByte()) ||
                (sample[0] == 0xFE.toByte() && sample[1] == 0xFF.toByte())))
        }
        try {
            val decoder = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            decoder.decode(java.nio.ByteBuffer.wrap(sample))
            return true
        } catch (_: CharacterCodingException) {
            // Check if truncation only happened at last 1-3 bytes
            if (sample.size > 4) {
                try {
                    val decoder = Charsets.UTF_8.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                    decoder.decode(java.nio.ByteBuffer.wrap(sample, 0, sample.size - 4))
                    return true
                } catch (_: CharacterCodingException) {
                }
            }
        }
        var printable = 0
        for (b in sample) {
            val u = b.toInt() and 0xFF
            if (u in 32..126 || u == 9 || u == 10 || u == 13 || u >= 160) printable++
        }
        return printable.toDouble() / sample.size.coerceAtLeast(1) > 0.95
    }

    fun sniff(head: ByteArray, isoSig: ByteArray? = null): Pair<String, String> {
        if (head.isEmpty()) return "application/x-empty" to "empty"
        if (isoSig != null && isoSig.contentEquals(ascii("CD001"))) {
            return "application/x-iso9660-image" to "iso"
        }
        if (head.size >= 12 && matchAt(head, 4, ascii("ftyp"))) {
            val brand = String(head, 8, 4, Charsets.ISO_8859_1)
            return FTYP_BRANDS[brand] ?: ("video/mp4" to "mp4")
        }
        if (head.size >= 12 && matchAt(head, 0, ascii("RIFF"))) {
            return when (String(head, 8, 4, Charsets.ISO_8859_1)) {
                "WAVE" -> "audio/wav" to "wav"
                "AVI " -> "video/x-msvideo" to "avi"
                "WEBP" -> "image/webp" to "webp"
                else -> "application/octet-stream" to "unknown"
            }
        }
        if (head.size >= 12 && matchAt(head, 0, ascii("FORM"))) {
            val sub = String(head, 8, 4, Charsets.ISO_8859_1)
            if (sub == "AIFF" || sub == "AIFC") return "audio/aiff" to "aiff"
        }
        if (matchAt(head, 0, byteArrayOf(0x49, 0x49, 0x2A, 0x00)) ||
            matchAt(head, 0, byteArrayOf(0x4D, 0x4D, 0x00, 0x2A))
        ) {
            if (head.size >= 10 && head[8] == 'C'.code.toByte() && head[9] == 'R'.code.toByte()) {
                return "image/x-canon-cr2" to "cr2"
            }
            return "image/tiff" to "tiff"
        }
        if (head.size >= 2 && (head[0].toInt() and 0xFF) == 0xFF &&
            (head[1].toInt() and 0xE0) == 0xE0 && (head[1].toInt() and 0x06) != 0
        ) {
            return "audio/mpeg" to "mp3"
        }
        for (sig in SIGNATURES) {
            if (matchAt(head, sig.offset, sig.bytes)) {
                if (sig.label == "mpeg-ts" && !(head.size > 188 && head[188] == 0x47.toByte())) {
                    continue
                }
                return sig.mime to sig.label
            }
        }
        val prefixStr = String(head, 0, minOf(head.size, 512), Charsets.ISO_8859_1).trimStart().lowercase()
        if (prefixStr.startsWith("<!doctype html") || prefixStr.startsWith("<html")) {
            return "text/html" to "html"
        }
        if (prefixStr.startsWith("<?xml")) {
            val fullSample = String(head, 0, minOf(head.size, 4096), Charsets.ISO_8859_1).lowercase()
            return if ("<svg" in fullSample) "image/svg+xml" to "svg" else "application/xml" to "xml"
        }
        if (prefixStr.startsWith("<svg")) {
            return "image/svg+xml" to "svg"
        }
        if (looksLikeText(head)) {
            return "text/plain" to "text"
        }
        return "application/octet-stream" to "unknown"
    }

    fun categoryForMime(mime: String, label: String): String? {
        if (label in setOf("zip", "ole", "text", "unknown", "empty", "xml", "tiff")) return null
        if (label in setOf("pdf", "rtf")) return "Documents"
        if (mime.startsWith("image/")) return if (label in setOf("psd", "svg")) "Design" else "Photo"
        if (mime.startsWith("video/")) return "Video"
        if (mime.startsWith("audio/")) return "Audio"
        if (label in setOf("rar", "7z", "gzip", "bzip2", "xz", "zstd", "tar")) return "Archives"
        if (label == "iso") return "Disk Images"
        if (label in setOf("woff", "woff2", "otf", "ttf")) return "Fonts"
        if (label == "djvu") return "Books"
        return null
    }
}
