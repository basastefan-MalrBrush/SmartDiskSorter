import Foundation

struct AllocDiskCapacity {
    let key: String
    let total: Int64
    let free: Int64
    let reserve: Int64

    var usable: Int64 { max(0, total - reserve) }
}

struct AllocUnit {
    let key: String
    let size: Int64
    let currentDisk: String
    let bytesByDisk: [String: Int64]
}

struct AllocationResult {
    var assignment: [String: String] = [:]
    var bands: [String: SizeBand] = [:]
    var warnings: [String] = []
    var unplaceable: [String] = []
}

enum Allocator {
    static let infinity: Int64 = Int64.max / 4

    static func computeBands(sizes: [Int64], disks: [AllocDiskCapacity]) -> [String: SizeBand] {
        guard !disks.isEmpty else { return [:] }
        if disks.count == 1 { return [disks[0].key: SizeBand(lower: 0, upper: infinity)] }

        let ordered = sizes.filter { $0 > 0 }.sorted(by: >)
        let totalBytes = Double(ordered.reduce(0, +))
        let totalCap = Double(max(1, disks.reduce(0) { $0 + $1.usable }))

        var bands: [String: SizeBand] = [:]
        var upper = infinity
        var cumulative: Int64 = 0
        var index = 0
        var target = 0.0

        for (dIndex, disk) in disks.enumerated() {
            if dIndex == disks.count - 1 {
                bands[disk.key] = SizeBand(lower: 0, upper: upper)
                break
            }
            target += totalBytes * Double(disk.usable) / totalCap
            while index < ordered.count && Double(cumulative) < target {
                cumulative += ordered[index]
                index += 1
            }
            var lower: Int64
            if index == 0 {
                lower = upper
            } else if index >= ordered.count {
                lower = max(1, (ordered.last ?? 2) / 2)
            } else if ordered[index - 1] == ordered[index] {
                lower = ordered[index] + 1
            } else {
                lower = max(ordered[index] + 1, Int64(sqrt(Double(ordered[index - 1]) * Double(ordered[index]))))
            }
            lower = min(lower, upper)
            bands[disk.key] = SizeBand(lower: lower, upper: upper)
            upper = lower
        }
        return bands
    }

    private static func inBand(_ size: Int64, _ band: SizeBand, tolerance: Double = 0.0) -> Bool {
        let lo = tolerance > 0 ? Double(band.lower) / (1.0 + tolerance) : Double(band.lower)
        let hi = (tolerance > 0 && band.upper < infinity) ? Double(band.upper) * (1.0 + tolerance) : Double(band.upper)
        return Double(size) >= lo && Double(size) < hi
    }

    static func allocate(
        units: [AllocUnit],
        disks inputDisks: [AllocDiskCapacity],
        bandSizes: [Int64],
        hysteresis: Double = 0.25
    ) -> AllocationResult {
        let disks = inputDisks.sorted { $0.total > $1.total }
        let bands = computeBands(sizes: bandSizes, disks: disks)
        let rank = Dictionary(uniqueKeysWithValues: disks.enumerated().map { ($0.element.key, $0.offset) })

        var capacity: [String: Int64] = Dictionary(uniqueKeysWithValues: disks.map { ($0.key, $0.free - $0.reserve) })
        for unit in units {
            let parts = unit.bytesByDisk.isEmpty ? [unit.currentDisk: unit.size] : unit.bytesByDisk
            for (dKey, nBytes) in parts where capacity[dKey] != nil {
                capacity[dKey]! += nBytes
            }
        }

        var result = AllocationResult(bands: bands)
        for unit in units.sorted(by: { $0.size > $1.size }) {
            var preferred: String?
            if let curBand = bands[unit.currentDisk], inBand(unit.size, curBand, tolerance: hysteresis) {
                preferred = unit.currentDisk
            } else {
                for d in disks {
                    if let b = bands[d.key], inBand(unit.size, b) {
                        preferred = d.key
                        break
                    }
                }
            }
            let pref = preferred ?? (disks.first?.key ?? unit.currentDisk)
            let prefRank = rank[pref] ?? 0
            let candidates = disks.map(\.key).sorted { a, b in
                let da = abs((rank[a] ?? 0) - prefRank)
                let db = abs((rank[b] ?? 0) - prefRank)
                if da != db { return da < db }
                return (rank[a] ?? 0) < (rank[b] ?? 0)
            }
            if let chosen = candidates.first(where: { (capacity[$0] ?? Int64.min) >= unit.size }) {
                if chosen != pref {
                    result.warnings.append("\(unit.key): preferred disk full, using \(chosen)")
                }
                result.assignment[unit.key] = chosen
                capacity[chosen, default: 0] -= unit.size
            } else {
                let fallback = capacity[unit.currentDisk] != nil ? unit.currentDisk : pref
                result.assignment[unit.key] = fallback
                result.unplaceable.append(unit.key)
                capacity[fallback, default: 0] -= unit.size
            }
        }
        return result
    }
}
