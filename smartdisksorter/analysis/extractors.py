"""Metadata extractors.

Each extractor is defensive: it returns an empty result instead of raising,
because a single corrupt file must never stop a run over millions of files.
Optional libraries (Pillow, pillow-heif, mutagen, pypdf) are used when
installed; pure-Python fallbacks exist for the important cases (MP4/MOV
creation date, Office/ODF documents, plain text).
"""

from __future__ import annotations

import logging
import re
import struct
import subprocess
import sys
import zipfile
from datetime import datetime, timedelta, timezone
from pathlib import Path
from typing import Any
from xml.etree import ElementTree

log = logging.getLogger(__name__)

try:
    from PIL import Image  # type: ignore[import-not-found]

    try:
        from pillow_heif import register_heif_opener  # type: ignore[import-not-found]

        register_heif_opener()
    except Exception:  # pragma: no cover - optional
        pass
except ImportError:  # pragma: no cover - optional
    Image = None  # type: ignore[assignment]

try:
    import mutagen  # type: ignore[import-not-found]
except ImportError:  # pragma: no cover - optional
    mutagen = None

try:
    from pypdf import PdfReader  # type: ignore[import-not-found]
except ImportError:  # pragma: no cover - optional
    PdfReader = None  # type: ignore[assignment]

_MIN_PLAUSIBLE = datetime(1971, 1, 1)


def _plausible(dt: datetime | None) -> datetime | None:
    if dt is None:
        return None
    if dt.tzinfo is not None:
        dt = dt.astimezone().replace(tzinfo=None)
    if dt < _MIN_PLAUSIBLE or dt > datetime.now() + timedelta(days=2):
        return None
    return dt


# --------------------------------------------------------------------- dates
_FILENAME_DATE = re.compile(
    r"(?<!\d)((?:19|20)\d{2})[-_.]?(0[1-9]|1[0-2])[-_.]?(0[1-9]|[12]\d|3[01])(?!\d)"
)


def date_from_filename(name: str) -> datetime | None:
    """Parse dates like ``IMG_20240512_101500``, ``2024-05-12 Party``, ``PXL_20240512``."""
    match = _FILENAME_DATE.search(name)
    if not match:
        return None
    try:
        return _plausible(datetime(int(match[1]), int(match[2]), int(match[3])))
    except ValueError:
        return None


# ---------------------------------------------------------------------- EXIF
_EXIF_IFD = 0x8769
_TAG_DATETIME_ORIGINAL = 36867
_TAG_DATETIME_DIGITIZED = 36868
_TAG_DATETIME = 306
_TAG_MAKE = 271
_TAG_MODEL = 272


def _parse_exif_date(value: Any) -> datetime | None:
    if not value:
        return None
    text = str(value).strip().replace("\x00", "")
    for fmt in ("%Y:%m:%d %H:%M:%S", "%Y-%m-%d %H:%M:%S", "%Y:%m:%d"):
        try:
            return _plausible(datetime.strptime(text[:19], fmt))
        except ValueError:
            continue
    return None


def extract_image(path: Path) -> dict[str, Any]:
    """EXIF capture date, camera, dimensions."""
    if Image is None:
        return {}
    try:
        with Image.open(path) as img:
            result: dict[str, Any] = {"width": img.width, "height": img.height}
            exif = img.getexif()
            if exif:
                sub = exif.get_ifd(_EXIF_IFD)
                date = (
                    _parse_exif_date(sub.get(_TAG_DATETIME_ORIGINAL))
                    or _parse_exif_date(sub.get(_TAG_DATETIME_DIGITIZED))
                    or _parse_exif_date(exif.get(_TAG_DATETIME))
                )
                if date:
                    result["captured"] = date
                make, model = exif.get(_TAG_MAKE), exif.get(_TAG_MODEL)
                if make or model:
                    result["camera"] = " ".join(str(x).strip("\x00 ") for x in (make, model) if x)
            return result
    except Exception as exc:
        log.debug("EXIF read failed for %s: %s", path, exc)
        return {}


# ------------------------------------------------------------ MP4 / QuickTime
_EPOCH_1904 = datetime(1904, 1, 1, tzinfo=timezone.utc)


def _iter_atoms(fh: Any, start: int, end: int):
    pos = start
    while pos + 8 <= end:
        fh.seek(pos)
        header = fh.read(8)
        if len(header) < 8:
            return
        size, kind = struct.unpack(">I4s", header)
        header_len = 8
        if size == 1:
            ext = fh.read(8)
            if len(ext) < 8:
                return
            size = struct.unpack(">Q", ext)[0]
            header_len = 16
        elif size == 0:
            size = end - pos
        if size < header_len:
            return
        yield kind, pos + header_len, pos + size
        pos += size


def extract_mp4(path: Path) -> dict[str, Any]:
    """Read creation time and duration from the ``moov/mvhd`` atom (pure Python)."""
    try:
        with open(path, "rb") as fh:
            fh.seek(0, 2)
            file_end = fh.tell()
            for kind, body, end in _iter_atoms(fh, 0, file_end):
                if kind != b"moov":
                    continue
                for sub_kind, sub_body, _sub_end in _iter_atoms(fh, body, end):
                    if sub_kind != b"mvhd":
                        continue
                    fh.seek(sub_body)
                    version = fh.read(1)[0]
                    fh.read(3)
                    if version == 1:
                        created, _mod, timescale, duration = struct.unpack(">QQIQ", fh.read(28))
                    else:
                        created, _mod, timescale, duration = struct.unpack(">IIII", fh.read(16))
                    result: dict[str, Any] = {}
                    if timescale:
                        result["duration_s"] = round(duration / timescale, 2)
                    if created:
                        dt = _plausible(_EPOCH_1904 + timedelta(seconds=created))
                        if dt:
                            result["captured"] = dt
                    return result
    except Exception as exc:
        log.debug("MP4 parse failed for %s: %s", path, exc)
    return {}


# --------------------------------------------------------------------- audio
def extract_audio(path: Path) -> dict[str, Any]:
    """Artist / album / title / year via mutagen (easy tags)."""
    if mutagen is None:
        return {}
    try:
        tags = mutagen.File(path, easy=True)
    except Exception as exc:
        log.debug("mutagen failed for %s: %s", path, exc)
        return {}
    if tags is None:
        return {}
    result: dict[str, Any] = {}
    for key in ("artist", "albumartist", "album", "title", "date", "genre"):
        try:
            value = tags.get(key)
        except Exception:
            value = None
        if value:
            result[key] = str(value[0]).strip()
    info = getattr(tags, "info", None)
    if info is not None and getattr(info, "length", None):
        result["duration_s"] = round(float(info.length), 2)
    return result


# ----------------------------------------------------------------- documents
_TAG_RE = re.compile(r"<[^>]+>")
_NS = {
    "dc": "http://purl.org/dc/elements/1.1/",
    "cp": "http://schemas.openxmlformats.org/package/2006/metadata/core-properties",
    "dcterms": "http://purl.org/dc/terms/",
    "meta": "urn:oasis:names:tc:opendocument:xmlns:meta:1.0",
    "office": "urn:oasis:names:tc:opendocument:xmlns:office:1.0",
}


def _parse_iso(text: str | None) -> datetime | None:
    if not text:
        return None
    try:
        return _plausible(datetime.fromisoformat(text.strip().replace("Z", "+00:00")))
    except ValueError:
        return None


def _zip_text(zf: zipfile.ZipFile, names: list[str], limit: int) -> str:
    chunks: list[str] = []
    total = 0
    for name in names:
        try:
            with zf.open(name) as fh:
                raw = fh.read(limit * 4).decode("utf-8", "ignore")
        except KeyError:
            continue
        text = _TAG_RE.sub(" ", raw)
        chunks.append(text)
        total += len(text)
        if total >= limit:
            break
    return " ".join(chunks)[:limit]


def extract_office(path: Path, limit: int) -> dict[str, Any]:
    """OOXML (docx/xlsx/pptx) and ODF (odt/ods/odp) core metadata + text sample."""
    result: dict[str, Any] = {}
    try:
        with zipfile.ZipFile(path) as zf:
            names = zf.namelist()
            if "docProps/core.xml" in names:
                root = ElementTree.fromstring(zf.read("docProps/core.xml"))
                title = root.findtext("dc:title", namespaces=_NS)
                author = root.findtext("dc:creator", namespaces=_NS)
                created = _parse_iso(root.findtext("dcterms:created", namespaces=_NS))
                text_parts = [n for n in names if n in ("word/document.xml",)
                              or n.startswith(("ppt/slides/slide", "xl/sharedStrings"))]
            elif "meta.xml" in names:
                root = ElementTree.fromstring(zf.read("meta.xml"))
                meta = root.find("office:meta", _NS)
                title = meta.findtext("dc:title", namespaces=_NS) if meta is not None else None
                author = meta.findtext("meta:initial-creator", namespaces=_NS) if meta is not None else None
                created = _parse_iso(meta.findtext("meta:creation-date", namespaces=_NS)) if meta is not None else None
                text_parts = ["content.xml"]
            else:
                return result
            if title:
                result["title"] = title.strip()
            if author:
                result["author"] = author.strip()
            if created:
                result["created"] = created
            result["text"] = _zip_text(zf, text_parts, limit)
    except Exception as exc:
        log.debug("Office parse failed for %s: %s", path, exc)
    return result


def _pdf_date(value: Any) -> datetime | None:
    if isinstance(value, datetime):
        return _plausible(value)
    match = re.match(r"D?:?(\d{4})(\d{2})?(\d{2})?", str(value or ""))
    if not match:
        return None
    try:
        return _plausible(datetime(int(match[1]), int(match[2] or 1), int(match[3] or 1)))
    except ValueError:
        return None


def extract_pdf(path: Path, limit: int) -> dict[str, Any]:
    """PDF info dictionary + text of the first pages (needs pypdf)."""
    if PdfReader is None:
        return {}
    result: dict[str, Any] = {}
    try:
        reader = PdfReader(str(path), strict=False)
        if reader.is_encrypted:
            result["encrypted"] = True
            return result
        info = reader.metadata or {}
        if info.get("/Title"):
            result["title"] = str(info.get("/Title")).strip()
        if info.get("/Author"):
            result["author"] = str(info.get("/Author")).strip()
        created = _pdf_date(info.get("/CreationDate"))
        if created:
            result["created"] = created
        result["pages"] = len(reader.pages)
        text: list[str] = []
        for page in reader.pages[:3]:
            text.append(page.extract_text() or "")
            if sum(map(len, text)) >= limit:
                break
        result["text"] = " ".join(text)[:limit]
    except Exception as exc:
        log.debug("PDF parse failed for %s: %s", path, exc)
    return result


def extract_text(path: Path, limit: int) -> dict[str, Any]:
    try:
        with open(path, "rb") as fh:
            raw = fh.read(limit)
        for enc in ("utf-8", "utf-16", "cp1250", "latin-1"):
            try:
                text = raw.decode(enc)
                break
            except UnicodeDecodeError:
                continue
        else:  # pragma: no cover - latin-1 always succeeds
            text = ""
        if path.suffix.lower() == ".rtf":
            text = re.sub(r"\\[a-z]+-?\d* ?|[{}]", " ", text)
        return {"text": text}
    except OSError:
        return {}


# ----------------------------------------------------------- macOS Spotlight
def extract_spotlight(path: Path) -> dict[str, Any]:
    """Fallback metadata through ``mdls`` (macOS only, works for most media)."""
    if sys.platform != "darwin":
        return {}
    try:
        out = subprocess.run(
            ["mdls", "-name", "kMDItemContentCreationDate", "-name", "kMDItemDurationSeconds",
             "-name", "kMDItemAuthors", "-name", "kMDItemTitle", str(path)],
            capture_output=True, text=True, timeout=5, check=False,
        ).stdout
    except (OSError, subprocess.SubprocessError):
        return {}
    result: dict[str, Any] = {}
    for line in out.splitlines():
        key, _, value = line.partition("=")
        key, value = key.strip(), value.strip()
        if value in ("(null)", ""):
            continue
        if key == "kMDItemContentCreationDate":
            try:
                dt = datetime.strptime(value[:25], "%Y-%m-%d %H:%M:%S %z")
                if _plausible(dt):
                    result["captured"] = _plausible(dt)
            except ValueError:
                pass
        elif key == "kMDItemDurationSeconds":
            try:
                result["duration_s"] = round(float(value), 2)
            except ValueError:
                pass
        elif key == "kMDItemTitle":
            result["title"] = value.strip('"')
    return result
