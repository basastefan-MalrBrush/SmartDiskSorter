"""Turns an analysis into a logical location (category + folder candidates).

The classifier proposes *several* folder candidates per item, ordered from
most specific to most general, e.g.::

    ["Photo/2024/Wedding Ana", "Photo/2024"]

The structure optimizer (``core/structure.py``) later chooses the most
specific candidate that is actually worth a folder (enough items or the
folder already exists). This is what makes the hierarchy adaptive instead of
rigid. Changing rules here? Bump ``config.POLICY_VERSION``.
"""

from __future__ import annotations

from ..config import Settings
from ..models import Classification, FileAnalysis, ItemKind, ScannedItem
from ..utils import sanitize_component
from .filetypes import (
    EXTENSION_TO_CATEGORY,
    SCREEN_RECORDING_HINTS,
    SCREENSHOT_HINTS,
    VOICE_MEMO_HINTS,
)
from .sniff import category_for_mime

_DOC_GROUP = {
    "pdf": "PDF", "doc": "Word", "docx": "Word", "odt": "Word", "pages": "Word", "rtf": "Text",
    "txt": "Text", "md": "Text", "markdown": "Text", "tex": "Text",
}
_BUNDLE_FOLDERS = {
    "application": ["Applications"],
    "installer": ["Software/Installers"],
    "disk-image": ["Software/Disk Images"],
    "photos-library": ["Libraries"],
    "library": ["Libraries"],
    "document": ["Documents/Packages"],
    "design": ["Design"],
}
_BUNDLE_CATEGORY = {
    "application": "Applications", "installer": "Software", "disk-image": "Software",
    "photos-library": "Libraries", "library": "Libraries", "document": "Documents",
    "design": "Design", "code-project": "Code", "video-project": "Video",
    "audio-project": "Audio", "photo-catalog": "Photo",
}


def resolve_category(analysis: FileAnalysis) -> str:
    """Final top-level category for a file analysis."""
    if analysis.type_mismatch and analysis.metadata.get("real_category"):
        return str(analysis.metadata["real_category"])
    category = EXTENSION_TO_CATEGORY.get(analysis.extension) or category_for_mime(
        analysis.mime, analysis.detected_type
    )
    if category:
        return category
    if analysis.detected_type == "text":
        return "Documents"
    return "Other"


def _c(*parts: str | None) -> str:
    """Join sanitized path components, dropping empty ones."""
    return "/".join(sanitize_component(p) for p in parts if p)


class Classifier:
    def __init__(self, settings: Settings) -> None:
        self.settings = settings

    def classify(self, item: ScannedItem) -> Classification:
        analysis = item.analysis
        assert analysis is not None, "analyze before classifying"
        if item.kind is ItemKind.BUNDLE:
            return self._classify_bundle(item, analysis)

        category = resolve_category(analysis)
        name = item.name.lower()
        date = analysis.best_date
        year = f"{date.year}" if date else None
        month = f"{date.year}-{date.month:02d}" if date else None
        project = analysis.project
        dated = analysis.date_source != "mtime"  # mtime alone is weak evidence

        def done(candidates: list[str], reason: str, split: str | None = None, cat: str = category) -> Classification:
            # Deduplicate while keeping order.
            seen: list[str] = []
            for cand in candidates:
                if cand and cand not in seen:
                    seen.append(cand)
            return Classification(category=cat, candidates=seen, split_key=split, reason=reason)

        if category == "Photo":
            if any(h in name for h in SCREENSHOT_HINTS):
                return done([_c("Photo", "Screenshots", year), "Photo/Screenshots"], "screenshot name")
            if project:
                return done([_c("Photo", year, project), _c("Photo", year)],
                            f"photo, project '{project}', date from {analysis.date_source}", month)
            return done([_c("Photo", year) if year else "Photo/Undated"],
                        f"photo, date from {analysis.date_source}", month)

        if category == "Video":
            if any(h in name for h in SCREEN_RECORDING_HINTS):
                return done(["Video/Screen Recordings"], "screen recording name")
            if project:
                return done([_c("Video", "Projects", project), _c("Video", year)],
                            f"video, project '{project}'", month)
            return done([_c("Video", year)], f"video, date from {analysis.date_source}", month)

        if category == "Audio":
            meta = analysis.metadata
            artist = meta.get("albumartist") or meta.get("artist")
            album = meta.get("album")
            if artist:
                return done([_c("Music", artist, album), _c("Music", artist), "Music/Unsorted"],
                            "audio tags", cat="Music")
            if any(h in name for h in VOICE_MEMO_HINTS) and analysis.extension in ("m4a", "wav", "caf", "aac", "mp3"):
                return done([_c("Audio", "Recordings", year), "Audio/Recordings"], "voice recording")
            if project:
                return done([_c("Audio", "Projects", project), "Music/Unsorted"], f"audio, project '{project}'")
            return done(["Music/Unsorted"], "audio without tags", cat="Music")

        if category in ("Documents", "Spreadsheets", "Presentations"):
            doc_key = analysis.detected_type if analysis.type_mismatch else analysis.extension
            group = {"Spreadsheets": "Spreadsheets", "Presentations": "Presentations"}.get(
                category,
                _DOC_GROUP.get(doc_key) or _DOC_GROUP.get(analysis.detected_type, "Other"),
            )
            base = _c("Documents", group)
            if analysis.doc_topic:
                topic = analysis.doc_topic
                # A topic folder is meaningful even for a single document.
                return done([_c("Documents", topic, year if dated else None), _c("Documents", topic)],
                            f"content suggests {topic}", cat="Documents")
            if project:
                return done([_c("Documents", "Projects", project), base], f"document, project '{project}'",
                            cat="Documents")
            return done([base], f"{group} document", month, cat="Documents")

        if category == "Books":
            return done(["Books"], "e-book")
        if category == "Archives":
            return done([_c("Archives", project), _c("Archives", year), "Archives"], "archive")
        if category == "Disk Images":
            return done(["Software/Disk Images"], "disk image", cat="Software")
        if category == "Installers":
            return done(["Software/Installers"], "installer", cat="Software")
        if category == "Code":
            return done([_c("Code", "Projects", project), _c("Code", "Snippets", analysis.extension)],
                        "source code")
        if category == "Design":
            return done([_c("Design", project), "Design"], "design file")
        if category == "3D":
            return done([_c("3D", project), "3D"], "3D model")
        if category == "Fonts":
            return done(["Fonts"], "font")
        if category == "Subtitles":
            return done([_c("Video", "Projects", project), "Video/Subtitles"], "subtitle", cat="Video")
        if category == "Data":
            return done([_c("Data", project), "Data"], "data file")
        ext_folder = analysis.extension.upper() if analysis.extension else "No Extension"
        return done([_c("Other", project), _c("Other", ext_folder)], "unknown type", cat="Other")

    @staticmethod
    def _classify_bundle(item: ScannedItem, analysis: FileAnalysis) -> Classification:
        """Bundles go *as a whole* into a folder; their own name is kept."""
        btype = analysis.bundle_type or "library"
        category = _BUNDLE_CATEGORY.get(btype, "Other")
        if btype == "code-project":
            return Classification(category, ["Code/Projects"], reason="code repository / project")
        if btype == "video-project":
            return Classification(category, ["Video/Projects"], reason="video editing project (kept intact)")
        if btype == "audio-project":
            return Classification(category, ["Audio/Projects"], reason="audio/DAW project (kept intact)")
        if btype == "photo-catalog":
            return Classification(category, ["Photo/Catalogs"], reason="photo catalog (kept intact)")
        folders = _BUNDLE_FOLDERS.get(btype, ["Other/Bundles"])
        return Classification(category, list(folders), reason=f"{btype} bundle")
