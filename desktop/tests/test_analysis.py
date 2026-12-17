"""Tests for deep content sniffing, metadata extraction, classification, and Windows filename sanitization."""

from __future__ import annotations

import shutil
import tempfile
import unittest
from pathlib import Path

from smartdisksorter.analysis.analyzer import FileAnalyzer
from smartdisksorter.analysis.classifier import Classifier
from smartdisksorter.analysis.sniff import sniff
from smartdisksorter.config import Settings
from smartdisksorter.models import ItemKind, ScannedItem
from smartdisksorter.utils import safe_filename, sanitize_component


class AnalysisTests(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = Path(tempfile.mkdtemp(prefix="sds_analysis_"))
        self.settings = Settings()
        self.analyzer = FileAnalyzer(self.settings)
        self.classifier = Classifier(self.settings)

    def tearDown(self) -> None:
        shutil.rmtree(self.tmp, ignore_errors=True)

    def test_magic_sniff_catches_png_disguised_as_txt(self) -> None:
        fake_txt = self.tmp / "receipt.txt"
        # PNG magic bytes header
        fake_txt.write_bytes(b"\x89PNG\r\n\x1a\n\x00\x00\x00\rIHDR" + b"\x00" * 32)
        item = ScannedItem(
            disk=self.tmp,
            rel_path="receipt.txt",
            kind=ItemKind.FILE,
            size=fake_txt.stat().st_size,
            mtime_ns=fake_txt.stat().st_mtime_ns,
        )
        item.analysis = self.analyzer.analyze(item)
        self.assertEqual(item.analysis.detected_type, "png")
        self.assertTrue(item.analysis.type_mismatch)
        cls = self.classifier.classify(item)
        self.assertEqual(cls.category, "Photo")

    def test_document_topic_and_filename_date(self) -> None:
        doc = self.tmp / "2024-06-15_invoice_acme.txt"
        doc.write_text("Invoice #1042\nSubtotal: $420.00\nTax ID: 99-12345\nTotal due.", encoding="utf-8")
        item = ScannedItem(
            disk=self.tmp,
            rel_path=doc.name,
            kind=ItemKind.FILE,
            size=doc.stat().st_size,
            mtime_ns=doc.stat().st_mtime_ns,
        )
        item.analysis = self.analyzer.analyze(item)
        self.assertIsNotNone(item.analysis.best_date)
        assert item.analysis.best_date is not None
        self.assertEqual(item.analysis.best_date.year, 2024)
        self.assertEqual(item.analysis.doc_topic, "Invoices")
        cls = self.classifier.classify(item)
        self.assertEqual(cls.category, "Documents")
        self.assertTrue(any("Invoices" in c for c in cls.candidates))

    def test_project_context_detection_from_folder(self) -> None:
        proj_dir = self.tmp / "Dance Festival 2025" / "Clips"
        proj_dir.mkdir(parents=True)
        vid = proj_dir / "stage_cam_01.mp4"
        # MP4 ftyp header
        vid.write_bytes(b"\x00\x00\x00\x18ftypmp42\x00\x00\x00\x00mp42isom")
        item = ScannedItem(
            disk=self.tmp,
            rel_path="Dance Festival 2025/Clips/stage_cam_01.mp4",
            kind=ItemKind.FILE,
            size=vid.stat().st_size,
            mtime_ns=vid.stat().st_mtime_ns,
        )
        mime, detected = sniff(vid.read_bytes())
        self.assertEqual(mime, "video/mp4")
        self.assertEqual(detected, "mp4")
        item.analysis = self.analyzer.analyze(item)
        self.assertEqual(item.analysis.project, "Dance Festival 2025")
        cls = self.classifier.classify(item)
        self.assertEqual(cls.category, "Video")
        self.assertIn("Video/Projects/Dance Festival 2025", cls.candidates)

    def test_windows_reserved_filename_sanitization(self) -> None:
        self.assertEqual(sanitize_component("CON"), "_CON")
        self.assertEqual(sanitize_component("LPT1"), "_LPT1")
        self.assertEqual(safe_filename("NUL.txt"), "_NUL.txt")
        self.assertEqual(safe_filename("a:b<c>d?.pdf"), "a_b_c_d_.pdf")


if __name__ == "__main__":
    unittest.main()
