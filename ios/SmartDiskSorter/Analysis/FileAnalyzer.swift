import AVFoundation
import Foundation
import ImageIO
import PDFKit

/// Deep content & metadata analyzer using ImageIO, AVFoundation, PDFKit, and text/folder heuristics.
final class FileAnalyzer {
    private let settings: SorterSettings
    private let genericNames: Set<String>

    init(settings: SorterSettings, extraGeneric: Set<String> = []) {
        self.settings = settings
        self.genericNames = Set(extraGeneric.map { $0.lowercased() })
    }

    func analyze(item: ScannedItem) -> FileAnalysis {
        if item.kind == .bundle {
            let date = Date(timeIntervalSince1970: Double(item.mtimeNs) / 1_000_000_000.0)
            let ext = (item.name as NSString).pathExtension.lowercased()
            let project = ext.isEmpty ? item.name : (item.name as NSString).deletingPathExtension
            return FileAnalysis(
                extensionName: ext,
                mime: "inode/directory",
                detectedType: "bundle",
                typeMismatch: false,
                bestDate: date,
                dateSource: "mtime",
                project: project,
                docTopic: nil,
                bundleType: item.bundleType,
                metadata: ["files": "\(item.fileCount)"]
            )
        }

        let url = item.absURL
        let ext = (item.name as NSString).pathExtension.lowercased()
        let head = readHead(url: url, limit: MagicSniffer.headBytes)
        let (mime, label) = MagicSniffer.sniff(head, ext: ext)

        let extCategory = FileTypes.extensionToCategory[ext]
        let realCategory = MagicSniffer.categoryForMime(mime, label)
        let compatibleZip = label == "zip" && ["docx", "xlsx", "xlsm", "pptx", "odt", "ods", "odp", "epub", "pages", "numbers", "key"].contains(ext)
        let mismatch = !ext.isEmpty && realCategory != nil && extCategory != nil && realCategory != extCategory && !compatibleZip
        let category = mismatch ? realCategory : (extCategory ?? realCategory)

        var metadata: [String: String] = [:]
        var capturedDate: Date?
        var docText = ""

        if category == "Photo" {
            let imgMeta = extractImageMetadata(url: url)
            metadata.merge(imgMeta.metadata) { a, _ in a }
            capturedDate = imgMeta.date
        } else if category == "Video" || category == "Audio" {
            let avMeta = extractAVMetadata(url: url)
            metadata.merge(avMeta.metadata) { a, _ in a }
            capturedDate = avMeta.date
        } else if category == "Documents" || category == "Spreadsheets" || category == "Presentations" || category == "Books" {
            if label == "pdf" {
                let pdfMeta = extractPDFMetadata(url: url, limit: settings.contentSniffBytes)
                metadata.merge(pdfMeta.metadata) { a, _ in a }
                capturedDate = pdfMeta.date
                docText = pdfMeta.text
            } else if label == "text" || ["txt", "md", "markdown", "csv", "tsv", "rtf", "tex"].contains(ext) {
                docText = extractText(url: url, limit: settings.contentSniffBytes)
            }
        }

        let (bestDate, dateSource) = pickBestDate(item: item, embedded: capturedDate)
        let docTopic: String? = (category == "Documents" || category == "Spreadsheets" || category == "Presentations")
            ? detectTopic(name: item.name, title: metadata["title"] ?? "", text: docText)
            : nil

        return FileAnalysis(
            extensionName: ext,
            mime: mime,
            detectedType: label,
            typeMismatch: mismatch,
            bestDate: bestDate,
            dateSource: dateSource,
            project: detectProject(relPath: item.relPath, diskRoot: item.diskRoot),
            docTopic: docTopic,
            bundleType: nil,
            metadata: metadata
        )
    }

    private func readHead(url: URL, limit: Int) -> Data {
        guard let handle = try? FileHandle(forReadingFrom: url) else { return Data() }
        defer { try? handle.close() }
        return (try? handle.read(upToCount: limit)) ?? Data()
    }

    private func extractImageMetadata(url: URL) -> (metadata: [String: String], date: Date?) {
        guard let src = CGImageSourceCreateWithURL(url as CFURL, nil),
              let props = CGImageSourceCopyPropertiesAtIndex(src, 0, nil) as? [CFString: Any] else {
            return ([:], nil)
        }
        var meta: [String: String] = [:]
        var date: Date?
        if let exif = props[kCGImagePropertyExifDictionary] as? [CFString: Any],
           let dateStr = exif[kCGImagePropertyExifDateTimeOriginal] as? String {
            date = parseExifDate(dateStr)
        }
        if let tiff = props[kCGImagePropertyTIFFDictionary] as? [CFString: Any] {
            if let make = tiff[kCGImagePropertyTIFFMake] as? String { meta["make"] = make }
            if let model = tiff[kCGImagePropertyTIFFModel] as? String { meta["model"] = model }
        }
        if let w = props[kCGImagePropertyPixelWidth] as? Int, let h = props[kCGImagePropertyPixelHeight] as? Int {
            meta["dimensions"] = "\(w)x\(h)"
        }
        return (meta, date)
    }

    private func extractAVMetadata(url: URL) -> (metadata: [String: String], date: Date?) {
        let asset = AVURLAsset(url: url)
        var meta: [String: String] = [:]
        let date = asset.creationDate?.dateValue
        let durationSec = CMTimeGetSeconds(asset.duration)
        if durationSec.isFinite && durationSec > 0 {
            meta["duration_s"] = String(format: "%.1f", durationSec)
        }
        return (meta, date)
    }

    private func extractPDFMetadata(url: URL, limit: Int) -> (metadata: [String: String], date: Date?, text: String) {
        guard let doc = PDFDocument(url: url) else { return ([:], nil, "") }
        var meta: [String: String] = ["pages": "\(doc.pageCount)"]
        var date: Date?
        if let attrs = doc.documentAttributes {
            if let title = attrs[PDFDocumentAttribute.titleAttribute] as? String, !title.isEmpty {
                meta["title"] = title
            }
            if let author = attrs[PDFDocumentAttribute.authorAttribute] as? String, !author.isEmpty {
                meta["author"] = author
            }
            date = attrs[PDFDocumentAttribute.creationDateAttribute] as? Date
        }
        var collected = ""
        for idx in 0..<min(doc.pageCount, 8) {
            if let pageText = doc.page(at: idx)?.string {
                collected += pageText + "\n"
                if collected.utf8.count >= limit { break }
            }
        }
        return (meta, date, String(collected.prefix(limit)))
    }

    private func extractText(url: URL, limit: Int) -> String {
        let data = readHead(url: url, limit: limit)
        return String(data: data, encoding: .utf8) ?? String(data: data, encoding: .isoLatin1) ?? ""
    }

    private func pickBestDate(item: ScannedItem, embedded: Date?) -> (Date, String) {
        if let embedded { return (embedded, "embedded") }
        if let fromName = parseFilenameDate(item.name) { return (fromName, "filename") }
        return (Date(timeIntervalSince1970: Double(item.mtimeNs) / 1_000_000_000.0), "mtime")
    }

    private func parseExifDate(_ str: String) -> Date? {
        let f = DateFormatter()
        f.locale = Locale(identifier: "en_US_POSIX")
        f.dateFormat = "yyyy:MM:dd HH:mm:ss"
        return f.date(from: str)
    }

    private func parseFilenameDate(_ name: String) -> Date? {
        let pattern = "(19\\d{2}|20\\d{2})[-_.]?(0[1-9]|1[0-2])[-_.]?(0[1-9]|[12]\\d|3[01])"
        guard let regex = try? NSRegularExpression(pattern: pattern),
              let match = regex.firstMatch(in: name, range: NSRange(name.startIndex..., in: name)),
              let rY = Range(match.range(at: 1), in: name),
              let rM = Range(match.range(at: 2), in: name),
              let rD = Range(match.range(at: 3), in: name),
              let y = Int(name[rY]), let m = Int(name[rM]), let d = Int(name[rD]) else {
            return nil
        }
        var comps = DateComponents()
        comps.year = y; comps.month = m; comps.day = d
        return Calendar.current.date(from: comps)
    }

    private func detectTopic(name: String, title: String, text: String) -> String? {
        let head = "\(name) \(title)".lowercased()
        let body = text.lowercased()
        var best: (Int, String)?
        for (topic, keywords) in FileTypes.documentTopics {
            var score = 0
            for kw in keywords {
                if head.contains(kw) { score += 3 }
                let count = body.components(separatedBy: kw).count - 1
                score += min(count, 3)
            }
            if score >= 2 && (best == nil || score > best!.0) {
                best = (score, topic)
            }
        }
        return best?.1
    }

    private func detectProject(relPath: String, diskRoot: URL) -> String? {
        let parts = relPath.split(separator: "/").map(String.init)
        guard parts.count >= 2 else { return nil }
        for i in stride(from: parts.count - 2, through: 0, by: -1) {
            let folder = parts[i]
            if genericNames.contains(folder.lowercased()) { continue }
            let subURL = parts[0...i].reduce(diskRoot) { $0.appendingPathComponent($1) }
            if let contents = try? FileManager.default.contentsOfDirectory(atPath: subURL.path) {
                if contents.contains(where: { FileTypes.projectMarkers.contains($0) }) {
                    return PathSanitizer.sanitizeComponent(folder)
                }
            }
        }
        let parent = parts[parts.count - 2]
        if !genericNames.contains(parent.lowercased()) && parent.count >= 3 {
            return PathSanitizer.sanitizeComponent(parent)
        }
        return nil
    }
}
