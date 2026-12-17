package com.example.smartdisksorter.core

import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

typealias ProgressCallback = (fraction: Float?, message: String) -> Unit

class CancelToken {
    private val flag = AtomicBoolean(false)

    fun cancel() {
        flag.set(true)
    }

    fun reset() {
        flag.set(false)
    }

    val cancelled: Boolean
        get() = flag.get()

    fun check() {
        if (flag.get()) throw OperationCancelled()
    }
}

class OperationCancelled : RuntimeException("Operation cancelled by user")

object CoreUtils {
    private val INVALID_CHARS = Regex("""[/:\\\x00-\x1f<>"|?*]""")
    private val WS = Regex("""\s+""")
    private val COMPOUND_SUFFIXES = listOf(".tar.gz", ".tar.bz2", ".tar.xz", ".tar.zst")

    fun humanSize(bytes: Long): String = humanSize(bytes.toDouble())

    fun humanSize(bytes: Double): String {
        val sign = if (bytes < 0) "-" else ""
        var num = kotlin.math.abs(bytes)
        val units = arrayOf("B", "KB", "MB", "GB", "TB")
        for (unit in units) {
            if (num < 1024.0 || unit == "TB") {
                return if (unit == "B") {
                    String.format(Locale.US, "%s%.0f %s", sign, num, unit)
                } else {
                    String.format(Locale.US, "%s%.1f %s", sign, num, unit)
                }
            }
            num /= 1024.0
        }
        return String.format(Locale.US, "%s%.1f PB", sign, num)
    }

    fun sanitizeComponent(name: String, maxLen: Int = 80): String {
        var cleaned = INVALID_CHARS.replace(name, "_")
        cleaned = WS.replace(cleaned, " ").trim { it == ' ' || it == '.' }
        if (cleaned.isEmpty()) cleaned = "Unnamed"
        return cleaned.take(maxLen).trimEnd { it == ' ' || it == '.' }.ifEmpty { "Unnamed" }
    }

    fun splitName(name: String): Pair<String, String> {
        val lower = name.lowercase(Locale.ROOT)
        for (compound in COMPOUND_SUFFIXES) {
            if (lower.endsWith(compound) && name.length > compound.length) {
                return name.substring(0, name.length - compound.length) to name.substring(name.length - compound.length)
            }
        }
        val dot = name.lastIndexOf('.')
        if (dot <= 0) return name to ""
        return name.substring(0, dot) to name.substring(dot)
    }

    fun numberedName(name: String, n: Int): String {
        val (stem, ext) = splitName(name)
        return "$stem ($n)$ext"
    }

    fun safeFilename(name: String, maxLen: Int = 200): String {
        val (rawStem, rawExt) = splitName(name)
        val ext = INVALID_CHARS.replace(rawExt, "_").take(20)
        val stem = if (rawStem.trim { it == ' ' || it == '.' }.isEmpty()) {
            "Unnamed"
        } else {
            sanitizeComponent(rawStem, maxOf(1, maxLen - ext.length))
        }
        return "$stem$ext"
    }

    fun casefoldPath(path: String): String = path.lowercase(Locale.ROOT)

    fun extensionOf(name: String): String {
        val trimmed = name.trim('.')
        val dot = trimmed.lastIndexOf('.')
        return if (dot >= 0 && dot < trimmed.length - 1) {
            trimmed.substring(dot + 1).lowercase(Locale.ROOT)
        } else {
            ""
        }
    }
}
