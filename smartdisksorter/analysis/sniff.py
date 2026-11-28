"""Real file type detection from magic bytes.

Uses ``python-magic`` (libmagic) when available, and otherwise a built-in
signature table that covers the formats relevant for sorting. Both paths
return a ``(mime, label)`` tuple, e.g. ``("image/jpeg", "jpeg")``.
"""

from __future__ import annotations

import logging

log = logging.getLogger(__name__)

try:  # optional: needs `brew install libmagic`
    import magic as _magic  # type: ignore[import-not-found]

    _MAGIC = _magic.Magic(mime=True)
except Exception:  # ImportError or libmagic missing
    _MAGIC = None

HEAD_BYTES = 8192

#: (offset, signature, mime, label) - checked in order.
_SIGNATURES: list[tuple[int, bytes, str, str]] = [
    (0, b"\xff\xd8\xff", "image/jpeg", "jpeg"),
    (0, b"\x89PNG\r\n\x1a\n", "image/png", "png"),
    (0, b"GIF87a", "image/gif", "gif"),
    (0, b"GIF89a", "image/gif", "gif"),
    (0, b"BM", "image/bmp", "bmp"),
    (0, b"8BPS", "image/vnd.adobe.photoshop", "psd"),
    (0, b"%PDF-", "application/pdf", "pdf"),
    (0, b"{\\rtf", "application/rtf", "rtf"),
    (0, b"Rar!\x1a\x07", "application/vnd.rar", "rar"),
    (0, b"7z\xbc\xaf\x27\x1c", "application/x-7z-compressed", "7z"),
    (0, b"\x1f\x8b", "application/gzip", "gzip"),
    (0, b"BZh", "application/x-bzip2", "bzip2"),
    (0, b"\xfd7zXZ\x00", "application/x-xz", "xz"),
    (0, b"\x28\xb5\x2f\xfd", "application/zstd", "zstd"),
    (0, b"PK\x03\x04", "application/zip", "zip"),
    (0, b"PK\x05\x06", "application/zip", "zip"),
    (0, b"fLaC", "audio/flac", "flac"),
    (0, b"ID3", "audio/mpeg", "mp3"),
    (0, b"OggS", "audio/ogg", "ogg"),
    (0, b"MThd", "audio/midi", "midi"),
    (0, b"\x1a\x45\xdf\xa3", "video/x-matroska", "matroska"),
    (0, b"\x00\x00\x01\xba", "video/mpeg", "mpeg"),
    (0, b"\x47", "video/mp2t", "mpeg-ts"),  # weak; validated below
    (0, b"0&\xb2u\x8ef\xcf\x11", "video/x-ms-asf", "asf"),
    (0, b"FLV\x01", "video/x-flv", "flv"),
    (0, b"SQLite format 3\x00", "application/vnd.sqlite3", "sqlite"),
    (0, b"\xd0\xcf\x11\xe0\xa1\xb1\x1a\xe1", "application/x-ole-storage", "ole"),
    (0, b"\x7fELF", "application/x-executable", "elf"),
    (0, b"\xcf\xfa\xed\xfe", "application/x-mach-binary", "macho"),
    (0, b"\xca\xfe\xba\xbe", "application/x-mach-binary", "macho"),
    (0, b"MZ", "application/x-msdownload", "exe"),
    (0, b"xar!", "application/x-xar", "xar"),
    (0, b"wOFF", "font/woff", "woff"),
    (0, b"wOF2", "font/woff2", "woff2"),
    (0, b"OTTO", "font/otf", "otf"),
    (0, b"\x00\x01\x00\x00\x00", "font/ttf", "ttf"),
    (0, b"AT&TFORM", "image/vnd.djvu", "djvu"),
    (0, b"BLENDER", "application/x-blender", "blend"),
    (257, b"ustar", "application/x-tar", "tar"),
    (32769, b"CD001", "application/x-iso9660-image", "iso"),
]

_FTYP_BRANDS: dict[bytes, tuple[str, str]] = {
    b"qt  ": ("video/quicktime", "mov"),
    b"heic": ("image/heic", "heic"), b"heix": ("image/heic", "heic"),
    b"hevc": ("image/heic", "heic"), b"heim": ("image/heic", "heic"),
    b"mif1": ("image/heif", "heif"), b"msf1": ("image/heif", "heif"),
    b"avif": ("image/avif", "avif"),
    b"M4A ": ("audio/mp4", "m4a"), b"M4B ": ("audio/mp4", "m4a"), b"M4P ": ("audio/mp4", "m4a"),
    b"crx ": ("image/x-canon-cr3", "cr3"),
    b"3gp4": ("video/3gpp", "3gp"), b"3gp5": ("video/3gpp", "3gp"), b"3g2a": ("video/3gpp2", "3gp"),
}


def _looks_like_text(head: bytes) -> bool:
    if not head:
        return False
    if b"\x00" in head[:4096]:
        # UTF-16 with BOM is still text
        return head.startswith((b"\xff\xfe", b"\xfe\xff"))
    try:
        head[:4096].decode("utf-8")
        return True
    except UnicodeDecodeError as exc:
        # A multi-byte char cut at the buffer end is fine.
        if exc.start >= len(head[:4096]) - 4:
            return True
    printable = sum(32 <= b < 127 or b in (9, 10, 13) or b >= 160 for b in head[:4096])
    return printable / max(1, len(head[:4096])) > 0.95


def _builtin_sniff(head: bytes) -> tuple[str, str]:
    if len(head) >= 12 and head[4:8] == b"ftyp":
        brand = head[8:12]
        if brand in _FTYP_BRANDS:
            return _FTYP_BRANDS[brand]
        return "video/mp4", "mp4"
    if head[:4] == b"RIFF" and len(head) >= 12:
        sub = head[8:12]
        if sub == b"WAVE":
            return "audio/wav", "wav"
        if sub == b"AVI ":
            return "video/x-msvideo", "avi"
        if sub == b"WEBP":
            return "image/webp", "webp"
    if head[:4] == b"FORM" and head[8:12] in (b"AIFF", b"AIFC"):
        return "audio/aiff", "aiff"
    if head[:4] in (b"II*\x00", b"MM\x00*"):
        if head[8:10] == b"CR":
            return "image/x-canon-cr2", "cr2"
        return "image/tiff", "tiff"  # also NEF/ARW/DNG - extension decides
    if len(head) >= 2 and head[0] == 0xFF and head[1] & 0xE0 == 0xE0 and head[1] & 0x06:
        return "audio/mpeg", "mp3"
    for offset, sig, mime, label in _SIGNATURES:
        if head[offset:offset + len(sig)] == sig:
            if label == "mpeg-ts" and not (len(head) > 188 and head[188] == 0x47):
                continue
            return mime, label
    stripped = head.lstrip()[:512].lower()
    if stripped.startswith((b"<!doctype html", b"<html")):
        return "text/html", "html"
    if stripped.startswith(b"<?xml"):
        if b"<svg" in head[:4096].lower():
            return "image/svg+xml", "svg"
        return "application/xml", "xml"
    if stripped.startswith(b"<svg"):
        return "image/svg+xml", "svg"
    if _looks_like_text(head):
        return "text/plain", "text"
    return "application/octet-stream", "unknown"


def sniff(head: bytes) -> tuple[str, str]:
    """Detect ``(mime, label)`` from the first bytes of a file."""
    if not head:
        return "application/x-empty", "empty"
    builtin = _builtin_sniff(head)
    if _MAGIC is not None and builtin[1] in ("unknown", "text"):
        # libmagic knows thousands of formats; use it where we are unsure.
        try:
            mime = _MAGIC.from_buffer(head)
            if mime and mime != "application/octet-stream":
                return mime, mime.split("/")[-1]
        except Exception as exc:  # pragma: no cover
            log.debug("libmagic failed: %s", exc)
    return builtin


def category_for_mime(mime: str, label: str) -> str | None:
    """Coarse category implied by the real content type (None = unsure)."""
    if label in ("zip", "ole", "text", "unknown", "empty", "xml", "tiff"):
        return None  # container / ambiguous formats: the extension decides
    if label in ("pdf", "rtf"):
        return "Documents"
    if mime.startswith("image/"):
        return "Design" if label in ("psd", "svg") else "Photo"
    if mime.startswith("video/"):
        return "Video"
    if mime.startswith("audio/"):
        return "Audio"
    if label in ("rar", "7z", "gzip", "bzip2", "xz", "zstd", "tar"):
        return "Archives"
    if label in ("iso",):
        return "Disk Images"
    if label in ("woff", "woff2", "otf", "ttf"):
        return "Fonts"
    if label == "djvu":
        return "Books"
    return None
