import Foundation

enum ReportExporter {
    static func planSummary(_ plan: SortingPlan) -> String {
        var lines: [String] = []
        lines.append(String(format: "DRY RUN REPORT (%.1fs)", plan.durationSeconds))
        if plan.cancelled {
            lines.append("Cancelled by user - nothing can be executed.")
            return lines.joined(separator: "\n")
        }
        lines.append(String(repeating: "=", count: 48))
        let cross = plan.actions(of: .moveCrossDisk)
        let local = plan.actions(of: .moveSameDisk)
        let inPlace = plan.actions(of: .inPlace)
        let dupes = plan.actions(of: .duplicate)
        lines.append("Move across disks : \(cross.count) (\(ByteFormatting.human(cross.reduce(0) { $0 + $1.item.size })))")
        lines.append("Reorganize local  : \(local.count)")
        lines.append("Already in place  : \(inPlace.count)")
        lines.append("Duplicates -> Trash: \(dupes.count) (\(ByteFormatting.human(dupes.reduce(0) { $0 + $1.item.size })))")
        lines.append("Skipped           : \(plan.skipped.count)")
        lines.append("Conflicts         : \(plan.conflicts.count)")
        lines.append("Warnings          : \(plan.warnings.count)")
        lines.append("")
        lines.append("SPACE PER DISK")
        for d in plan.disks {
            if let proj = plan.projections[d.id] {
                let band = plan.bands[d.id]?.label() ?? "all sizes"
                if d.capacityUnknown {
                    lines.append("• \(d.name) [\(band)]: Capacity unknown (Files provider)")
                } else {
                    lines.append("• \(d.name) [\(band)]: Free \(ByteFormatting.human(d.freeBytes)) -> \(ByteFormatting.human(proj.freeAfter))")
                }
            }
        }
        return lines.joined(separator: "\n")
    }

    static func executionSummary(_ res: ExecutionResult) -> String {
        var lines = [
            String(format: "EXECUTION %@ (%.1fs)", res.cancelled ? "CANCELLED" : "COMPLETE", res.durationSeconds),
            String(repeating: "=", count: 48),
            "Moves completed         : \(res.done)",
            "Inventory in place      : \(res.markedInPlace)",
            "Bytes moved cross-disk  : \(ByteFormatting.human(res.bytesMoved))",
            "Skipped (changed)       : \(res.skippedChanged.count)",
            "Needs reconciliation    : \(res.reconciliationNeeded.count)",
            "Failed                  : \(res.failed.count)",
        ]
        if !res.reconciliationNeeded.isEmpty {
            lines.append("")
            lines.append("NEEDS RECONCILIATION")
            for item in res.reconciliationNeeded.prefix(20) {
                lines.append("• \(item)")
            }
        }
        return lines.joined(separator: "\n")
    }

    static func toCSV(_ plan: SortingPlan) -> String {
        var rows = ["action,size_bytes,category,source_disk,source_path,target_disk,target_path,ref_sha256,reason"]
        func esc(_ s: String) -> String { "\"\(s.replacingOccurrences(of: "\"", with: "\"\""))\"" }
        for a in plan.actions {
            rows.append([
                a.action.rawValue, "\(a.item.size)", esc(a.category), esc(a.srcDiskName),
                esc(a.item.relPath), esc(a.dstDiskName), esc(a.dstRel),
                esc(a.item.refSha256 ?? ""), esc(a.reason),
            ].joined(separator: ","))
        }
        return rows.joined(separator: "\n")
    }
}
