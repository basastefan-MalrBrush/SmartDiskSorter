package com.example.smartdisksorter.analysis

object FileTypes {
    val CATEGORY_EXTENSIONS: Map<String, Set<String>> = mapOf(
        "Photo" to setOf(
            "jpg", "jpeg", "jpe", "png", "gif", "heic", "heif", "webp", "tif", "tiff", "bmp",
            "avif", "jxl", "raw", "cr2", "cr3", "crw", "nef", "nrw", "arw", "srf", "sr2", "dng",
            "orf", "rw2", "raf", "srw", "pef", "x3f", "3fr", "iiq", "erf", "mos", "kdc"
        ),
        "Video" to setOf(
            "mp4", "mov", "m4v", "avi", "mkv", "mts", "m2ts", "ts", "wmv", "flv", "webm", "mpg",
            "mpeg", "3gp", "mxf", "braw", "r3d", "insv", "360", "vob", "ogv", "dv", "hevc"
        ),
        "Audio" to setOf(
            "mp3", "wav", "aiff", "aif", "aifc", "flac", "m4a", "aac", "ogg", "oga", "opus", "wma",
            "alac", "caf", "mid", "midi", "ape", "wv", "dsf", "m4b"
        ),
        "Documents" to setOf("pdf", "doc", "docx", "odt", "rtf", "txt", "md", "markdown", "pages", "tex", "wpd"),
        "Spreadsheets" to setOf("xls", "xlsx", "xlsm", "ods", "csv", "tsv", "numbers"),
        "Presentations" to setOf("ppt", "pptx", "odp", "key"),
        "Books" to setOf("epub", "mobi", "azw", "azw3", "fb2", "djvu", "cbz", "cbr"),
        "Archives" to setOf("zip", "rar", "7z", "tar", "gz", "tgz", "bz2", "tbz2", "xz", "txz", "zst", "lz", "lzma", "cab", "sit", "sitx"),
        "Disk Images" to setOf("dmg", "iso", "img", "sparseimage", "vhd", "vhdx", "vmdk", "qcow2", "toast", "cdr"),
        "Installers" to setOf("pkg", "mpkg", "exe", "msi", "deb", "rpm", "apk", "appimage", "xip"),
        "Code" to setOf(
            "py", "js", "mjs", "ts", "jsx", "tsx", "java", "c", "cc", "cpp", "h", "hpp", "cs", "go",
            "rs", "rb", "php", "swift", "kt", "m", "mm", "sh", "zsh", "bash", "sql", "html", "htm",
            "css", "scss", "lua", "pl", "r", "ipynb", "vue", "dart", "scala"
        ),
        "Data" to setOf("json", "xml", "yaml", "yml", "toml", "ini", "plist", "sqlite", "db", "parquet", "log"),
        "Design" to setOf("psd", "psb", "ai", "eps", "indd", "idml", "sketch", "fig", "xd", "afdesign", "afphoto", "afpub", "svg", "xcf", "kra", "procreate"),
        "3D" to setOf("blend", "obj", "fbx", "stl", "3mf", "dae", "glb", "gltf", "usdz", "usd", "c4d", "max", "ma", "mb", "step", "stp", "iges", "igs", "skp", "f3d"),
        "Fonts" to setOf("ttf", "otf", "woff", "woff2", "ttc", "dfont", "pfb"),
        "Subtitles" to setOf("srt", "vtt", "ass", "ssa", "sub", "sbv")
    )

    val EXTENSION_TO_CATEGORY: Map<String, String> = buildMap {
        for ((cat, exts) in CATEGORY_EXTENSIONS) {
            for (ext in exts) put(ext, cat)
        }
    }

    val SIDECAR_EXTENSIONS = setOf("xmp", "aae", "thm", "lrv", "lrf", "srt", "xml", "dop", "pp3", "cos", "on1")

    val BUNDLE_SUFFIXES: Map<String, String> = mapOf(
        ".app" to "application",
        ".photoslibrary" to "photos-library",
        ".fcpbundle" to "video-project",
        ".imovielibrary" to "video-project",
        ".tvlibrary" to "library",
        ".musiclibrary" to "library",
        ".aplibrary" to "photos-library",
        ".logicx" to "audio-project",
        ".band" to "audio-project",
        ".lrdata" to "photo-catalog",
        ".lrlibrary" to "photo-catalog",
        ".cocatalog" to "photo-catalog",
        ".xcodeproj" to "code-project",
        ".xcworkspace" to "code-project",
        ".pages" to "document",
        ".numbers" to "document",
        ".key" to "document",
        ".rtfd" to "document",
        ".bundle" to "application",
        ".framework" to "application",
        ".plugin" to "application",
        ".kext" to "application",
        ".pkg" to "installer",
        ".sparsebundle" to "disk-image",
        ".dtbase2" to "library",
        ".dvdmedia" to "video-project",
        ".sketch" to "design",
        ".graffle" to "design"
    )

    val CODE_MARKERS = setOf(
        ".git", ".hg", ".svn", "package.json", "pyproject.toml", "setup.py", "Cargo.toml",
        "go.mod", "pom.xml", "build.gradle", "build.gradle.kts", "CMakeLists.txt", "Gemfile",
        "composer.json", "Package.swift", "pubspec.yaml", "mix.exs"
    )

    val PROJECT_FILE_MARKERS: Map<String, String> = mapOf(
        "prproj" to "video-project", "aep" to "video-project", "drp" to "video-project",
        "veg" to "video-project", "kdenlive" to "video-project", "wfp" to "video-project",
        "fcpxml" to "video-project", "mlt" to "video-project", "imovieproj" to "video-project",
        "als" to "audio-project", "ptx" to "audio-project", "cpr" to "audio-project",
        "flp" to "audio-project", "rpp" to "audio-project", "song" to "audio-project",
        "lrcat" to "photo-catalog", "cocatalogdb" to "photo-catalog"
    )

    val GENERIC_FOLDER_NAMES = setOf(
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
        "slike", "dokumenti", "glasba", "posnetki", "prenosi", "namizje", "fotografije"
    )

    val DOCUMENT_TOPICS: Map<String, List<String>> = mapOf(
        "Invoices" to listOf("invoice", "račun št", "racun st", "rechnung", "faktura", "fattura", "factura",
            "bill to", "amount due", "vat number", "ddv", "id za ddv", "invoice number"),
        "Receipts" to listOf("receipt", "potrdilo o plačilu", "quittung", "kassenbon", "paid with", "blagajna"),
        "Contracts" to listOf("contract", "pogodba", "agreement", "vertrag", "terms and conditions",
            "pogodbene stranke", "contracting parties", "hereby agree", "aneks"),
        "Taxes" to listOf("tax return", "dohodnina", "furs", "steuererklärung", "irs", "form 1040", "davčn"),
        "Banking" to listOf("bank statement", "izpisek", "iban", "kontoauszug", "account statement", "swift/bic"),
        "CV" to listOf("curriculum vitae", "resume", "résumé", "življenjepis", "lebenslauf", "work experience",
            "delovne izkušnje"),
        "Manuals" to listOf("user manual", "user guide", "navodila za uporabo", "bedienungsanleitung",
            "installation guide", "safety instructions", "quick start"),
        "Medical" to listOf("diagnosis", "izvid", "patient", "pacient", "befund", "prescription", "recept za"),
        "Insurance" to listOf("insurance policy", "zavarovaln", "versicherung", "policy number", "polica"),
        "Offers" to listOf("quotation", "ponudba", "angebot", "offer valid", "price quote")
    )

    val SCREENSHOT_HINTS = listOf("screenshot", "screen shot", "posnetek zaslona", "bildschirmfoto", "capture d")
    val SCREEN_RECORDING_HINTS = listOf("screen recording", "bildschirmaufnahme", "posnetek zaslona", "screencast")
    val VOICE_MEMO_HINTS = listOf("new recording", "voice memo", "recording", "posnetek", "aufnahme", "voice")
}
