package com.example.smartdisksorter

import com.example.smartdisksorter.analysis.Classifier
import com.example.smartdisksorter.analysis.MagicSniffer
import com.example.smartdisksorter.analysis.MetadataExtractors
import com.example.smartdisksorter.analysis.ProjectDetector
import com.example.smartdisksorter.core.FileAnalysis
import com.example.smartdisksorter.core.FolderRequest
import com.example.smartdisksorter.core.ItemKind
import com.example.smartdisksorter.core.ScannedItem
import com.example.smartdisksorter.core.Settings
import com.example.smartdisksorter.core.StructureOptimizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class AnalysisAndStructureTest {

    @Test
    fun magicSnifferDetectsJpegAndPdf() {
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
        assertEquals("image/jpeg" to "jpeg", MagicSniffer.sniff(jpeg))

        val pdf = "%PDF-1.7\n".toByteArray(Charsets.US_ASCII)
        assertEquals("application/pdf" to "pdf", MagicSniffer.sniff(pdf))
    }

    @Test
    fun projectDetectorSkipsGenericFolders() {
        assertEquals("Dance Show 2024", ProjectDetector.detectProject("Dance Show 2024/Footage/100CANON/A001.mov"))
        assertEquals(null, ProjectDetector.detectProject("DCIM/100CANON/IMG_0001.JPG"))
    }

    @Test
    fun filenameDateParsesIsoAndCameraNames() {
        val ms = MetadataExtractors.dateFromFilename("IMG_20240512_101500.jpg")
        assertNotNull(ms)
    }

    @Test
    fun structureOptimizerCollapsesBelowMinItems() {
        val requests = listOf(
            FolderRequest("u1", "d1", listOf("Photo/2024/Trip", "Photo/2024")),
            FolderRequest("u2", "d1", listOf("Photo/2024/Trip", "Photo/2024")),
            FolderRequest("u3", "d1", listOf("Photo/2024/Lone", "Photo/2024"))
        )
        val chosen = StructureOptimizer.chooseFolders(
            requests = requests,
            folderExists = { _, _ -> false },
            minItems = 2,
            maxItems = 400
        )
        assertEquals("Photo/2024/Trip", chosen["u1"])
        assertEquals("Photo/2024/Trip", chosen["u2"])
        assertEquals("Photo/2024", chosen["u3"])
    }

    @Test
    fun classifierRoutesTypeMismatchByRealType() {
        val item = ScannedItem(
            diskKey = "d1",
            diskName = "Disk1",
            relPath = "fake.jpg",
            kind = ItemKind.FILE,
            size = 1024L,
            mtimeNs = 1_700_000_000_000_000_000L,
            analysis = FileAnalysis(
                extension = "jpg",
                mime = "application/pdf",
                detectedType = "pdf",
                typeMismatch = true,
                metadata = mapOf("real_category" to "Documents")
            )
        )
        val cls = Classifier(Settings()).classify(item)
        assertEquals("Documents", cls.category)
        assertEquals(listOf("Documents/PDF"), cls.candidates)
    }
}
