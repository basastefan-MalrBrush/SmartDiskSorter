import Foundation

enum Classifier {
    static func resolveCategory(_ analysis: FileAnalysis) -> String {
        let extCat = FileTypes.extensionToCategory[analysis.extensionName]
        let realCat = MagicSniffer.categoryForMime(analysis.mime, analysis.detectedType)
        if analysis.typeMismatch, let realCat {
            return realCat
        }
        return extCat ?? realCat ?? "Other"
    }

    static func classify(item: ScannedItem) -> Classification {
        guard let a = item.analysis else {
            return Classification(category: "Other", candidates: ["Other"], splitKey: nil, reason: "no analysis")
        }
        if item.kind == .bundle {
            let folder = a.bundleType == "App Bundle" ? "Installers/Apps" : "Projects/Bundles"
            return Classification(category: "Projects", candidates: [folder, "Other"], splitKey: nil, reason: "bundle")
        }
        let category = resolveCategory(a)
        let cal = Calendar.current
        let year = a.bestDate.map { String(cal.component(.year, from: $0)) }
        let month = a.bestDate.map { String(format: "%04d-%02d", cal.component(.year, from: $0), cal.component(.month, from: $0)) }

        var candidates: [String] = []
        switch category {
        case "Photo":
            if let proj = a.project {
                candidates.append("Photo/Projects/\(proj)")
            }
            if let year { candidates.append("Photo/\(year)") }
            candidates.append("Photo/Undated")
        case "Video":
            if let proj = a.project {
                candidates.append("Video/Projects/\(proj)")
            }
            if let year { candidates.append("Video/\(year)") }
            candidates.append("Video/Undated")
        case "Audio":
            if let proj = a.project {
                candidates.append("Audio/Projects/\(proj)")
            }
            if let year { candidates.append("Audio/\(year)") }
            candidates.append("Audio/Library")
        case "Documents":
            let sub = FileTypes.docSubtype(ext: a.extensionName)
            if let topic = a.docTopic {
                candidates.append("Documents/\(topic)")
            }
            candidates.append("Documents/\(sub)")
            if let year { candidates.append("Documents/\(year)") }
        case "Spreadsheets", "Presentations":
            if let topic = a.docTopic {
                candidates.append("Documents/\(topic)")
            }
            candidates.append("Documents/\(category)")
        case "Code":
            if let proj = a.project {
                candidates.append("Code/\(proj)")
            }
            candidates.append("Code/Snippets")
        case "Design", "3D":
            if let proj = a.project {
                candidates.append("\(category)/\(proj)")
            }
            candidates.append("\(category)/Assets")
        default:
            if let year, ["Archives", "Disk Images", "Books"].contains(category) {
                candidates.append("\(category)/\(year)")
            }
            candidates.append(category)
        }

        let reason = [
            a.typeMismatch ? "magic-type mismatch (\(a.detectedType))" : a.detectedType,
            a.project.map { "project:\($0)" },
            a.docTopic.map { "topic:\($0)" },
            year.map { "date:\($0) (\(a.dateSource))" },
        ].compactMap { $0 }.joined(separator: ", ")

        return Classification(category: category, candidates: candidates, splitKey: month, reason: reason)
    }
}
