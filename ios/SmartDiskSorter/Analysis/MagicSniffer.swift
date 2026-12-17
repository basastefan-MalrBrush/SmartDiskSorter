import Foundation
import UniformTypeIdentifiers

enum MagicSniffer {
    static let headBytes = 8192

    private struct Sig {
        let offset: Int
        let bytes: [UInt8]
        let mime: String
        let label: String
    }

    private static let signatures: [Sig] = [
        Sig(offset: 0, bytes: [0xFF, 0xD8, 0xFF], mime: "image/jpeg", label: "jpeg"),
        Sig(offset: 0, bytes: [0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A], mime: "image/png", label: "png"),
        Sig(offset: 0, bytes: Array("GIF87a".utf8), mime: "image/gif", label: "gif"),
        Sig(offset: 0, bytes: Array("GIF89a".utf8), mime: "image/gif", label: "gif"),
        Sig(offset: 0, bytes: Array("8BPS".utf8), mime: "image/vnd.adobe.photoshop", label: "psd"),
        Sig(offset: 0, bytes: Array("%PDF-".utf8), mime: "application/pdf", label: "pdf"),
        Sig(offset: 0, bytes: Array("{\\rtf".utf8), mime: "application/rtf", label: "rtf"),
        Sig(offset: 0, bytes: [0x52, 0x61, 0x72, 0x21, 0x1A, 0x07], mime: "application/vnd.rar", label: "rar"),
        Sig(offset: 0, bytes: [0x37, 0x7A, 0xBC, 0xAF, 0x27, 0x1C], mime: "application/x-7z-compressed", label: "7z"),
        Sig(offset: 0, bytes: [0x1F, 0x8B], mime: "application/gzip", label: "gzip"),
        Sig(offset: 0, bytes: [0x50, 0x4B, 0x03, 0x04], mime: "application/zip", label: "zip"),
        Sig(offset: 0, bytes: Array("fLaC".utf8), mime: "audio/flac", label: "flac"),
        Sig(offset: 0, bytes: Array("ID3".utf8), mime: "audio/mpeg", label: "mp3"),
        Sig(offset: 0, bytes: Array("OggS".utf8), mime: "audio/ogg", label: "ogg"),
        Sig(offset: 0, bytes: [0x1A, 0x45, 0xDF, 0xA3], mime: "video/x-matroska", label: "matroska"),
        Sig(offset: 0, bytes: Array("SQLite format 3\u{0000}".utf8), mime: "application/vnd.sqlite3", label: "sqlite"),
        Sig(offset: 0, bytes: Array("wOFF".utf8), mime: "font/woff", label: "woff"),
        Sig(offset: 0, bytes: Array("wOF2".utf8), mime: "font/woff2", label: "woff2"),
        Sig(offset: 0, bytes: Array("OTTO".utf8), mime: "font/otf", label: "otf"),
    ]

    static func sniff(_ data: Data, ext: String) -> (mime: String, label: String) {
        if data.isEmpty { return ("application/x-empty", "empty") }
        let bytes = [UInt8](data)

        // ISO Base Media File Format (MP4, MOV, HEIC, M4A)
        if bytes.count >= 12 && Array(bytes[4..<8]) == Array("ftyp".utf8) {
            let brand = String(bytes: bytes[8..<12], encoding: .ascii) ?? ""
            switch brand {
            case "qt  ": return ("video/quicktime", "mov")
            case "heic", "heix", "hevc", "heim": return ("image/heic", "heic")
            case "mif1", "msf1": return ("image/heif", "heif")
            case "avif": return ("image/avif", "avif")
            case "M4A ", "M4B ", "M4P ": return ("audio/mp4", "m4a")
            default: return ("video/mp4", "mp4")
            }
        }

        // RIFF containers
        if bytes.count >= 12 && Array(bytes[0..<4]) == Array("RIFF".utf8) {
            let sub = String(bytes: bytes[8..<12], encoding: .ascii) ?? ""
            if sub == "WAVE" { return ("audio/wav", "wav") }
            if sub == "AVI " { return ("video/x-msvideo", "avi") }
            if sub == "WEBP" { return ("image/webp", "webp") }
        }

        for sig in signatures {
            if bytes.count >= sig.offset + sig.bytes.count &&
                Array(bytes[sig.offset..<(sig.offset + sig.bytes.count)]) == sig.bytes {
                return (sig.mime, sig.label)
            }
        }

        // Text check
        if looksLikeText(bytes) {
            return ("text/plain", "text")
        }

        if let ut = UTType(filenameExtension: ext), let mime = ut.preferredMIMEType {
            return (mime, ext)
        }
        return ("application/octet-stream", "unknown")
    }

    static func categoryForMime(_ mime: String, label: String) -> String? {
        if ["zip", "text", "unknown", "empty"].contains(label) { return nil }
        if ["pdf", "rtf"].contains(label) { return "Documents" }
        if mime.hasPrefix("image/") { return label == "psd" ? "Design" : "Photo" }
        if mime.hasPrefix("video/") { return "Video" }
        if mime.hasPrefix("audio/") { return "Audio" }
        if ["rar", "7z", "gzip"].contains(label) { return "Archives" }
        if ["woff", "woff2", "otf"].contains(label) { return "Fonts" }
        if label == "sqlite" { return "Data" }
        return nil
    }

    private static func looksLikeText(_ bytes: [UInt8]) -> Bool {
        let sample = Array(bytes.prefix(4096))
        if sample.contains(0) { return false }
        if String(bytes: sample, encoding: .utf8) != nil { return true }
        let printable = sample.filter { ($0 >= 32 && $0 < 127) || $0 == 9 || $0 == 10 || $0 == 13 || $0 >= 160 }.count
        return Double(printable) / Double(max(1, sample.count)) > 0.95
    }
}
