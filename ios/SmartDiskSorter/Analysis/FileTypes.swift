import Foundation

enum FileTypes {
    static let categoryExtensions: [String: Set<String>] = [
        "Photo": ["jpg", "jpeg", "png", "gif", "webp", "heic", "heif", "avif", "tiff", "tif", "bmp", "raw", "dng", "cr2", "cr3", "nef", "arw", "orf", "rw2", "raf"],
        "Video": ["mp4", "mov", "m4v", "mkv", "avi", "webm", "wmv", "flv", "mts", "m2ts", "ts", "3gp", "insv"],
        "Audio": ["mp3", "flac", "wav", "aiff", "aif", "aac", "m4a", "m4b", "ogg", "opus", "wma", "mid", "midi"],
        "Documents": ["pdf", "doc", "docx", "odt", "rtf", "txt", "md", "markdown", "pages", "tex"],
        "Spreadsheets": ["xls", "xlsx", "xlsm", "ods", "csv", "tsv", "numbers"],
        "Presentations": ["ppt", "pptx", "odp", "key"],
        "Books": ["epub", "mobi", "azw3", "djvu", "cbz", "cbr"],
        "Archives": ["zip", "tar", "gz", "tgz", "bz2", "xz", "7z", "rar", "zst"],
        "Disk Images": ["dmg", "iso", "img", "sparseimage"],
        "Installers": ["pkg", "mpkg", "ipa", "apk", "exe", "msi"],
        "Code": ["py", "swift", "kt", "kts", "java", "js", "ts", "tsx", "jsx", "c", "cpp", "h", "hpp", "rs", "go", "rb", "sh", "sql", "html", "css", "json", "yaml", "yml", "toml", "xml"],
        "Design": ["psd", "psb", "ai", "fig", "sketch", "xd", "svg", "kra", "procreate"],
        "3D": ["obj", "fbx", "glb", "gltf", "stl", "blend", "usdz"],
        "Fonts": ["ttf", "otf", "woff", "woff2"],
        "Data": ["db", "sqlite", "sqlite3", "parquet"],
    ]

    static let extensionToCategory: [String: String] = {
        var map: [String: String] = [:]
        for (cat, exts) in categoryExtensions {
            for ext in exts {
                map[ext] = cat
            }
        }
        return map
    }()

    static let sidecarExtensions: Set<String> = [
        "xmp", "aae", "thm", "lrv", "lrf", "srt", "ass", "vtt", "sub", "dop", "pp3", "cos", "on1"
    ]

    static let strictSidecars: Set<String> = [
        "xmp", "aae", "thm", "lrv", "lrf", "dop", "pp3", "cos", "on1"
    ]

    static let bundleExtensions: [String: String] = [
        ".app": "App Bundle",
        ".fcpbundle": "Final Cut Library",
        ".imovielibrary": "iMovie Library",
        ".photoslibrary": "Photos Library",
        ".xcodeproj": "Xcode Project",
        ".xcworkspace": "Xcode Workspace",
        ".logicx": "Logic Pro Project",
        ".band": "GarageBand Project",
    ]

    static let projectMarkers: Set<String> = [
        ".git", "package.json", "pyproject.toml", "Cargo.toml", "go.mod", "CMakeLists.txt",
        "Makefile", "Package.swift", "build.gradle.kts", "build.gradle", "pom.xml",
    ]

    static let documentTopics: [String: [String]] = [
        "Invoices": ["invoice", "receipt", "subtotal", "tax", "vat", "payment", "račun", "ddv", "rechnung", "mwst"],
        "Contracts": ["agreement", "contract", "terms", "signature", "pogodba", "vertrag"],
        "Reports": ["report", "summary", "analysis", "quarterly", "poročilo", "bericht"],
        "Resumes": ["curriculum vitae", "resume", "experience", "education", "življenjepis", "lebenslauf"],
        "Manuals": ["manual", "user guide", "instructions", "troubleshooting", "navodila", "anleitung"],
        "Notes": ["meeting", "agenda", "notes", "todo", "minutes", "zapisnik", "notizen"],
    ]

    static func docSubtype(ext: String) -> String {
        switch ext {
        case "pdf": return "PDF"
        case "doc", "docx", "odt", "pages": return "Word"
        case "xls", "xlsx", "xlsm", "ods", "csv", "tsv", "numbers": return "Spreadsheets"
        case "ppt", "pptx", "odp", "key": return "Presentations"
        case "txt", "md", "markdown", "rtf", "tex": return "Text"
        default: return "Other"
        }
    }
}
