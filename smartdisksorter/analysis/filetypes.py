"""Knowledge base: file extensions, bundle types, sidecars, generic folder names.

Pure data - extend freely. Extensions are lower case without the dot.
"""

from __future__ import annotations

CATEGORY_EXTENSIONS: dict[str, set[str]] = {
    "Photo": {
        "jpg", "jpeg", "jpe", "png", "gif", "heic", "heif", "webp", "tif", "tiff", "bmp",
        "avif", "jxl", "raw", "cr2", "cr3", "crw", "nef", "nrw", "arw", "srf", "sr2", "dng",
        "orf", "rw2", "raf", "srw", "pef", "x3f", "3fr", "iiq", "erf", "mos", "kdc",
    },
    "Video": {
        "mp4", "mov", "m4v", "avi", "mkv", "mts", "m2ts", "ts", "wmv", "flv", "webm", "mpg",
        "mpeg", "3gp", "mxf", "braw", "r3d", "insv", "360", "vob", "ogv", "dv", "hevc",
    },
    "Audio": {
        "mp3", "wav", "aiff", "aif", "aifc", "flac", "m4a", "aac", "ogg", "oga", "opus", "wma",
        "alac", "caf", "mid", "midi", "ape", "wv", "dsf", "m4b",
    },
    "Documents": {"pdf", "doc", "docx", "odt", "rtf", "txt", "md", "markdown", "pages", "tex", "wpd"},
    "Spreadsheets": {"xls", "xlsx", "xlsm", "ods", "csv", "tsv", "numbers"},
    "Presentations": {"ppt", "pptx", "odp", "key"},
    "Books": {"epub", "mobi", "azw", "azw3", "fb2", "djvu", "cbz", "cbr"},
    "Archives": {"zip", "rar", "7z", "tar", "gz", "tgz", "bz2", "tbz2", "xz", "txz", "zst", "lz", "lzma", "cab", "sit", "sitx"},
    "Disk Images": {"dmg", "iso", "img", "sparseimage", "vhd", "vhdx", "vmdk", "qcow2", "toast", "cdr"},
    "Installers": {"pkg", "mpkg", "exe", "msi", "deb", "rpm", "apk", "appimage", "xip"},
    "Code": {
        "py", "js", "mjs", "ts", "jsx", "tsx", "java", "c", "cc", "cpp", "h", "hpp", "cs", "go",
        "rs", "rb", "php", "swift", "kt", "m", "mm", "sh", "zsh", "bash", "sql", "html", "htm",
        "css", "scss", "lua", "pl", "r", "ipynb", "vue", "dart", "scala",
    },
    "Data": {"json", "xml", "yaml", "yml", "toml", "ini", "plist", "sqlite", "db", "parquet", "log"},
    "Design": {"psd", "psb", "ai", "eps", "indd", "idml", "sketch", "fig", "xd", "afdesign", "afphoto", "afpub", "svg", "xcf", "kra", "procreate"},
    "3D": {"blend", "obj", "fbx", "stl", "3mf", "dae", "glb", "gltf", "usdz", "usd", "c4d", "max", "ma", "mb", "step", "stp", "iges", "igs", "skp", "f3d"},
    "Fonts": {"ttf", "otf", "woff", "woff2", "ttc", "dfont", "pfb"},
    "Subtitles": {"srt", "vtt", "ass", "ssa", "sub", "sbv"},
}

EXTENSION_TO_CATEGORY: dict[str, str] = {
    ext: cat for cat, exts in CATEGORY_EXTENSIONS.items() for ext in exts
}

#: Files that only make sense next to a media file with the same stem.
SIDECAR_EXTENSIONS = {"xmp", "aae", "thm", "lrv", "lrf", "srt", "xml", "dop", "pp3", "cos", "on1"}

#: Directory suffixes that are packages / libraries and must never be split.
BUNDLE_SUFFIXES: dict[str, str] = {
    ".app": "application",
    ".photoslibrary": "photos-library",
    ".fcpbundle": "video-project",
    ".imovielibrary": "video-project",
    ".tvlibrary": "library",
    ".musiclibrary": "library",
    ".aplibrary": "photos-library",
    ".logicx": "audio-project",
    ".band": "audio-project",
    ".lrdata": "photo-catalog",
    ".lrlibrary": "photo-catalog",
    ".cocatalog": "photo-catalog",
    ".xcodeproj": "code-project",
    ".xcworkspace": "code-project",
    ".pages": "document",
    ".numbers": "document",
    ".key": "document",
    ".rtfd": "document",
    ".bundle": "application",
    ".framework": "application",
    ".plugin": "application",
    ".kext": "application",
    ".pkg": "installer",
    ".sparsebundle": "disk-image",
    ".dtbase2": "library",
    ".dvdmedia": "video-project",
    ".sketch": "design",
    ".graffle": "design",
}

#: Marker files that turn the *containing* directory into an atomic bundle.
CODE_MARKERS = {
    ".git", ".hg", ".svn", "package.json", "pyproject.toml", "setup.py", "Cargo.toml",
    "go.mod", "pom.xml", "build.gradle", "build.gradle.kts", "CMakeLists.txt", "Gemfile",
    "composer.json", "Package.swift", "pubspec.yaml", "mix.exs",
}
#: Project files of editing applications that reference media by path:
#: moving the media away from the project would break the project.
PROJECT_FILE_MARKERS: dict[str, str] = {
    "prproj": "video-project", "aep": "video-project", "drp": "video-project",
    "veg": "video-project", "kdenlive": "video-project", "wfp": "video-project",
    "fcpxml": "video-project", "mlt": "video-project", "imovieproj": "video-project",
    "als": "audio-project", "ptx": "audio-project", "cpr": "audio-project",
    "flp": "audio-project", "rpp": "audio-project", "song": "audio-project",
    "lrcat": "photo-catalog", "cocatalogdb": "photo-catalog",
}

#: Folder names that never describe a project.
GENERIC_FOLDER_NAMES = {
    "desktop", "downloads", "documents", "document", "docs", "doc", "notes", "misc files", "pictures", "picture", "photos",
    "photo", "images", "image", "img", "imgs", "pics", "videos", "video", "movies",
    "movie", "music", "audio", "files", "file", "misc", "other", "others", "stuff",
    "new folder", "untitled folder", "nova mapa", "neuer ordner", "backup", "backups",
    "export", "exports", "exported", "raw", "jpg", "jpeg", "png", "final", "finals",
    "render", "renders", "footage", "media", "assets", "tmp", "temp", "old", "archive",
    "archives", "sorted", "unsorted", "users", "user", "home", "library", "data",
    "dcim", "private", "avchd", "bdmv", "stream", "clip", "clips", "m4root", "mp_root",
    "camera", "camera roll", "screenshots", "projects", "project", "work", "personal",
    "shared", "public", "volumes", "edit", "edits", "proxy", "proxies", "cache",
    "originals", "original", "selects", "copy", "sync", "dropbox", "google drive",
    "onedrive", "icloud drive", "mobile", "phone", "iphone", "android", "whatsapp",
    "telegram", "sent", "received", "inbox", "src", "source", "sources", "dist", "build",
    "slike", "dokumenti", "glasba", "posnetki", "prenosi", "namizje", "fotografije",
}

#: Keywords (lower case, any language) -> document topic folder.
DOCUMENT_TOPICS: dict[str, tuple[str, ...]] = {
    "Invoices": ("invoice", "račun št", "racun st", "rechnung", "faktura", "fattura", "factura",
                  "bill to", "amount due", "vat number", "ddv", "id za ddv", "invoice number"),
    "Receipts": ("receipt", "potrdilo o plačilu", "quittung", "kassenbon", "paid with", "blagajna"),
    "Contracts": ("contract", "pogodba", "agreement", "vertrag", "terms and conditions",
                   "pogodbene stranke", "contracting parties", "hereby agree", "aneks"),
    "Taxes": ("tax return", "dohodnina", "furs", "steuererklärung", "irs", "form 1040", "davčn"),
    "Banking": ("bank statement", "izpisek", "iban", "kontoauszug", "account statement", "swift/bic"),
    "CV": ("curriculum vitae", "resume", "résumé", "življenjepis", "lebenslauf", "work experience",
           "delovne izkušnje"),
    "Manuals": ("user manual", "user guide", "navodila za uporabo", "bedienungsanleitung",
                 "installation guide", "safety instructions", "quick start"),
    "Medical": ("diagnosis", "izvid", "patient", "pacient", "befund", "prescription", "recept za"),
    "Insurance": ("insurance policy", "zavarovaln", "versicherung", "policy number", "polica"),
    "Offers": ("quotation", "ponudba", "angebot", "offer valid", "price quote"),
}

#: Filename hints (lower case substrings) -> special photo/video/audio groups.
SCREENSHOT_HINTS = ("screenshot", "screen shot", "posnetek zaslona", "bildschirmfoto", "capture d")
SCREEN_RECORDING_HINTS = ("screen recording", "bildschirmaufnahme", "posnetek zaslona", "screencast")
VOICE_MEMO_HINTS = ("new recording", "voice memo", "recording", "posnetek", "aufnahme", "voice")
