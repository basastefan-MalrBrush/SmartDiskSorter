"""Deep analysis of a single item: real type, dates, metadata, content, project."""

from __future__ import annotations

import logging
from datetime import datetime
from typing import Any

from ..config import Settings
from ..models import FileAnalysis, ItemKind, ScannedItem
from . import extractors
from .filetypes import CATEGORY_EXTENSIONS, DOCUMENT_TOPICS, EXTENSION_TO_CATEGORY
from .project import detect_project
from .sniff import HEAD_BYTES, category_for_mime, sniff

log = logging.getLogger(__name__)

_OFFICE_EXT = {"docx", "xlsx", "xlsm", "pptx", "odt", "ods", "odp"}
_TEXT_EXT = {"txt", "md", "markdown", "rtf", "csv", "tsv", "tex"}
_MP4_FAMILY = {"mp4", "mov", "m4v", "3gp", "m4a", "insv"}

#: Families that legitimately share a container signature.
_COMPATIBLE = {
    "zip": {"docx", "xlsx", "xlsm", "pptx", "odt", "ods", "odp", "epub", "jar", "apk", "pages",
            "numbers", "key", "cbz", "xip", "idml", "sketch", "fig", "kra", "procreate", "usdz", "ipa"},
    "ole": {"doc", "xls", "ppt", "msi", "msg"},
    "tiff": CATEGORY_EXTENSIONS["Photo"],
    "mp4": _MP4_FAMILY | {"heic", "avif", "cr3"},
    "mov": _MP4_FAMILY,
    "mpeg-ts": {"mts", "m2ts", "ts"},
}


class FileAnalyzer:
    """Stateless analyzer; one instance can be reused for all items."""

    def __init__(self, settings: Settings, extra_generic: set[str] | None = None) -> None:
        self.settings = settings
        self.extra_generic = {s.lower() for s in (extra_generic or set())}

    # ----------------------------------------------------------------- public
    def analyze(self, item: ScannedItem) -> FileAnalysis:
        if item.kind is ItemKind.BUNDLE:
            return self._analyze_bundle(item)
        return self._analyze_file(item)

    # ---------------------------------------------------------------- helpers
    def _analyze_bundle(self, item: ScannedItem) -> FileAnalysis:
        ext = item.name.rsplit(".", 1)[-1].lower() if "." in item.name else ""
        best = datetime.fromtimestamp(item.mtime_ns / 1e9)
        # The bundle *is* the project: its own name is the project name.
        project = item.name.rsplit(".", 1)[0] if ext else item.name
        return FileAnalysis(
            extension=ext,
            mime="inode/directory",
            detected_type="bundle",
            best_date=best,
            date_source="mtime",
            project=project,
            bundle_type=item.bundle_type,
            metadata={"files": item.file_count},
        )

    def _analyze_file(self, item: ScannedItem) -> FileAnalysis:
        path = item.abs_path
        name = item.name
        ext = name.rsplit(".", 1)[-1].lower() if "." in name.strip(".") else ""

        try:
            with open(path, "rb") as fh:
                head = fh.read(HEAD_BYTES)
                if len(head) == HEAD_BYTES and item.size > 33000:
                    fh.seek(32769)  # ISO 9660 signature lives here
                    iso = fh.read(5)
                    if iso == b"CD001":
                        head = head[:32769].ljust(32769, b"\0") + iso
        except OSError as exc:
            log.debug("Cannot read %s: %s", path, exc)
            head = b""
        mime, label = sniff(head)

        ext_category = EXTENSION_TO_CATEGORY.get(ext)
        real_category = category_for_mime(mime, label)
        mismatch = bool(
            ext and real_category and ext_category and real_category != ext_category
            and ext not in _COMPATIBLE.get(label, set())
        )

        metadata: dict[str, Any] = {}
        category = real_category if mismatch else (ext_category or real_category)

        if category == "Photo":
            metadata.update(extractors.extract_image(path))
        elif category in ("Video", "Audio"):
            if label in ("mp4", "mov", "m4a", "3gp") or ext in _MP4_FAMILY:
                metadata.update(extractors.extract_mp4(path))
            if category == "Audio":
                metadata.update(extractors.extract_audio(path))
        elif category in ("Documents", "Spreadsheets", "Presentations", "Books"):
            limit = self.settings.content_sniff_bytes
            if label == "pdf":
                metadata.update(extractors.extract_pdf(path, limit))
            elif ext in _OFFICE_EXT:
                metadata.update(extractors.extract_office(path, limit))
            elif ext in _TEXT_EXT or label == "text":
                metadata.update(extractors.extract_text(path, limit))

        if (
            self.settings.use_spotlight
            and category in ("Photo", "Video", "Audio")
            and "captured" not in metadata
        ):
            metadata.update(extractors.extract_spotlight(path))

        best_date, date_source = self._best_date(item, metadata)
        text = metadata.pop("text", "") or ""
        doc_topic = self._doc_topic(name, metadata.get("title", ""), text) if category in (
            "Documents", "Spreadsheets", "Presentations") else None
        # Dates are serialised into the JSON cache; keep only primitives.
        for key in ("captured", "created"):
            if isinstance(metadata.get(key), datetime):
                metadata[key] = metadata[key].isoformat()
        if mismatch:
            metadata["real_category"] = real_category

        return FileAnalysis(
            extension=ext,
            mime=mime,
            detected_type=label,
            type_mismatch=mismatch,
            best_date=best_date,
            date_source=date_source,
            project=detect_project(item.rel_path, self.extra_generic),
            doc_topic=doc_topic,
            metadata=metadata,
        )

    @staticmethod
    def _best_date(item: ScannedItem, metadata: dict[str, Any]) -> tuple[datetime, str]:
        """Content date > filename date > creation (birth) time > mtime."""
        captured = metadata.get("captured")
        if isinstance(captured, datetime):
            return captured, "embedded"
        created = metadata.get("created")
        if isinstance(created, datetime):
            return created, "document"
        from_name = extractors.date_from_filename(item.name)
        if from_name:
            return from_name, "filename"
        mtime = datetime.fromtimestamp(item.mtime_ns / 1e9)
        if item.birthtime:
            birth = datetime.fromtimestamp(item.birthtime)
            # Copying resets birth time; the older of both is the better guess.
            if birth < mtime:
                return birth, "created"
        return mtime, "mtime"

    @staticmethod
    def _doc_topic(name: str, title: str, text: str) -> str | None:
        """Keyword scoring. The filename/title count double."""
        haystack_name = f"{name} {title}".lower()
        haystack_text = text.lower()
        best: tuple[int, str] | None = None
        for topic, keywords in DOCUMENT_TOPICS.items():
            score = 0
            for kw in keywords:
                if kw in haystack_name:
                    score += 3
                score += min(haystack_text.count(kw), 3)
            if score >= 2 and (best is None or score > best[0]):
                best = (score, topic)
        return best[1] if best else None
