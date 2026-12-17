package com.example.smartdisksorter.core

object AppConfig {
    const val APP_NAME = "SmartDiskSorter"
    const val APP_VERSION = "1.0.0"

    /** Version of the sorting policy (classification + folder rules). */
    const val POLICY_VERSION = "2026.1"

    /** Version of the analysis pipeline. */
    const val ANALYZER_VERSION = 1

    const val META_DIR_NAME = ".disk-sort-meta"
    const val DB_FILE_NAME = "inventory.db"
    const val POLICY_FILE_NAME = "policy_version.txt"
    const val DISK_ID_FILE_NAME = "disk_id.txt"

    const val KiB = 1024L
    const val MiB = 1024L * KiB
    const val GiB = 1024L * MiB
    const val TiB = 1024L * GiB
}

data class Settings(
    val libraryRoot: String = "SmartSorted",
    val todeleteRoot: String = "_ToDelete",
    val reserveFraction: Double = 0.05,
    val reserveMinBytes: Long = 1L * AppConfig.GiB,
    val execMarginBytes: Long = 256L * AppConfig.MiB,
    val hysteresis: Double = 0.25,
    val minFolderItems: Int = 3,
    val maxFolderItems: Int = 400,
    val keepProjectsTogether: Boolean = true,
    val verifyHashes: Boolean = false,
    val backupToStaging: Boolean = false,
    val cleanupEmptyDirs: Boolean = true,
    val skipHidden: Boolean = true,
    val contentSniffBytes: Int = (96 * AppConfig.KiB).toInt()
) {
    fun reserveFor(totalBytes: Long): Long {
        if (totalBytes <= 0L) return 0L
        val proportional = (totalBytes * reserveFraction).toLong()
        // On small user-selected folder roots (< 2 GiB), cap reserve at 20% so sorting remains possible
        val effectiveMin = if (totalBytes < 2L * AppConfig.GiB) {
            minOf(reserveMinBytes, (totalBytes * 0.15).toLong())
        } else {
            reserveMinBytes
        }
        return maxOf(proportional, effectiveMin)
    }

    fun signatureKey(): String = listOf(
        libraryRoot,
        todeleteRoot,
        reserveFraction,
        reserveMinBytes,
        execMarginBytes,
        hysteresis,
        minFolderItems,
        maxFolderItems,
        keepProjectsTogether,
        verifyHashes,
        backupToStaging,
        cleanupEmptyDirs,
        skipHidden,
        contentSniffBytes
    ).joinToString("|")
}
