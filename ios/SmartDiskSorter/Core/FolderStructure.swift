import Foundation

struct FolderRequest {
    let uid: String
    let diskId: String
    let candidates: [String]
    let splitKey: String?
    let weight: Int
}

enum FolderStructure {
    static func chooseFolders(
        requests: [FolderRequest],
        folderExists: (String, String) -> Bool,
        minItems: Int,
        maxItems: Int,
        existingCount: (String, String) -> Int
    ) -> [String: String] {
        var counts: [String: [String: Int]] = [:]
        for req in requests {
            for cand in Set(req.candidates) {
                counts[req.diskId, default: [:]][cand, default: 0] += req.weight
            }
        }

        var chosen: [String: String] = [:]
        var finalCounts: [String: [String: Int]] = [:]
        for req in requests {
            var pick = req.candidates.last ?? "Other"
            for cand in req.candidates {
                if cand == req.candidates.last ||
                    (counts[req.diskId]?[cand] ?? 0) >= minItems ||
                    folderExists(req.diskId, cand) {
                    pick = cand
                    break
                }
            }
            chosen[req.uid] = pick
            finalCounts[req.diskId, default: [:]][pick, default: 0] += req.weight
        }

        if maxItems > 0 {
            var overfull: Set<String> = []
            for (diskId, folders) in finalCounts {
                for (folder, count) in folders {
                    if count + existingCount(diskId, folder) > maxItems {
                        overfull.insert("\(diskId)::\(folder)")
                    }
                }
            }
            for req in requests {
                let base = chosen[req.uid] ?? "Other"
                if overfull.contains("\(req.diskId)::\(base)"), let split = req.splitKey {
                    chosen[req.uid] = "\(base)/\(split)"
                }
            }
        }
        return chosen
    }
}
