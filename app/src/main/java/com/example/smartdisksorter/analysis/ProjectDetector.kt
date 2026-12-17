package com.example.smartdisksorter.analysis

import com.example.smartdisksorter.core.CoreUtils

object ProjectDetector {
    private val YEARISH = Regex("""^((19|20)\d{2})([-_. ]?(0[1-9]|1[0-2]))?([-_. ]?(0[1-9]|[12]\d|3[01]))?$""")
    private val MONTHS = setOf(
        "jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec",
        "januar", "februar", "marec", "april", "maj", "junij", "julij", "avgust", "september",
        "oktober", "november", "december"
    )
    private val CAMERA_DIR = Regex("""^\d{3}[a-z0-9_]{5}$""", RegexOption.IGNORE_CASE)
    private val CAMERA_CARD = Regex("""^(card|cam|camera|a|b|c)[ _-]?\d{0,3}$""", RegexOption.IGNORE_CASE)
    private val ROLL = Regex("""^[a-z]?\d{3,4}([_-]?[a-z0-9]{1,6})?$""", RegexOption.IGNORE_CASE)
    private val VERSION = Regex("""^(v|ver|version)[ _-]?\d+$""", RegexOption.IGNORE_CASE)

    fun isGenericFolder(name: String, extraGeneric: Set<String> = emptySet()): Boolean {
        val lower = name.trim().lowercase()
        if (lower.isEmpty() || lower.startsWith(".") || lower.startsWith("_")) return true
        if (lower in FileTypes.GENERIC_FOLDER_NAMES || lower in extraGeneric) return true
        if (YEARISH.matches(lower) || lower in MONTHS) return true
        val words = lower.split(Regex("""[\s_-]+"""))
        if (words.size == 2 && words[0] in MONTHS && YEARISH.matches(words[1])) return true
        if (CAMERA_DIR.matches(lower) || CAMERA_CARD.matches(lower) || ROLL.matches(lower) || VERSION.matches(lower)) {
            return true
        }
        return lower.length < 2
    }

    fun detectProject(relPath: String, extraGeneric: Set<String> = emptySet(), maxDepth: Int = 4): String? {
        val parts = relPath.split('/').dropLast(1)
        if (parts.isEmpty()) return null
        var checked = 0
        for (index in parts.indices.reversed()) {
            val name = parts[index]
            if (index > 0 && parts[index - 1].lowercase() in setOf("users", "home")) continue
            if (!isGenericFolder(name, extraGeneric)) {
                return CoreUtils.sanitizeComponent(name)
            }
            checked++
            if (checked >= maxDepth) break
        }
        return null
    }
}
