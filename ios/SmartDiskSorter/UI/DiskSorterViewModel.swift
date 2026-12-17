import Foundation
import SwiftUI

@MainActor
final class DiskSorterViewModel: ObservableObject {
    @Published var volumes: [DiskVolume] = []
    @Published var selectedIds: Set<String> = []
    @Published var stagingId: String? = nil
    @Published var settings: SorterSettings = SorterSettings()

    @Published var isBusy: Bool = false
    @Published var progress: Double = 0
    @Published var statusText: String = "Ready"
    @Published var plan: SortingPlan? = nil
    @Published var lastExecution: ExecutionResult? = nil
    @Published var errorMessage: String? = nil
    @Published var logs: [String] = []
    @Published var selectedTab: Int = 0

    @Published var inventoryRecords: [InventoryRecord] = []
    @Published var historyEntries: [HistoryEntry] = []

    private let volumeManager = VolumeManager()
    private let cancelToken = CancelToken()
    private let settingsKey = "sds.ios.settings.v1"

    init() {
        if let data = UserDefaults.standard.data(forKey: settingsKey),
           let decoded = try? JSONDecoder().decode(SorterSettings.self, from: data) {
            settings = decoded
        }
        refreshVolumes()
    }

    func refreshVolumes() {
        let found = volumeManager.discoverVolumes()
        volumes = found
        let validIds = Set(found.map(\.id))
        selectedIds = selectedIds.intersection(validIds)
        if selectedIds.isEmpty {
            let externals = found.filter { !$0.isInternal && $0.isWritable }.map(\.id)
            if !externals.isEmpty {
                selectedIds = Set(externals)
            } else if let first = found.first(where: \.isWritable) {
                selectedIds = [first.id]
            }
        }
        if let st = stagingId, !validIds.contains(st) {
            stagingId = nil
        }
        appendLog("Detected \(found.count) volume(s)")
    }

    func toggleVolume(_ id: String) {
        if selectedIds.contains(id) {
            selectedIds.remove(id)
        } else {
            selectedIds.insert(id)
            if stagingId == id { stagingId = nil }
        }
        plan = nil
    }

    func addExternalFolder(_ url: URL) {
        do {
            try volumeManager.addFolderBookmark(url)
            appendLog("Added drive/folder: \(url.lastPathComponent)")
            refreshVolumes()
        } catch {
            errorMessage = "Could not access folder: \(error.localizedDescription)"
        }
    }

    func removeBookmark(_ vol: DiskVolume) {
        volumeManager.removeBookmark(for: vol)
        refreshVolumes()
    }

    func saveSettings() {
        if let data = try? JSONEncoder().encode(settings) {
            UserDefaults.standard.set(data, forKey: settingsKey)
        }
        plan = nil
    }

    func startDryRun() {
        let selected = volumes.filter { selectedIds.contains($0.id) && $0.isWritable }
        let staging = volumes.first { $0.id == stagingId }
        guard !selected.isEmpty else {
            errorMessage = "Select at least one writable disk or folder first."
            return
        }
        if settings.backupToStaging && staging == nil {
            errorMessage = "Select a staging disk before enabling backup to staging."
            return
        }

        cancelToken.reset()
        isBusy = true
        progress = 0
        statusText = "Starting dry run..."
        plan = nil
        lastExecution = nil
        let cfg = settings
        let token = cancelToken

        appendLog("Starting dry run across \(selected.count) disk(s)...")
        DispatchQueue.global(qos: .userInitiated).async { [weak self] in
            do {
                let result = try Planner(settings: cfg).plan(
                    disks: selected,
                    staging: staging,
                    cancel: token
                ) { frac, msg in
                    DispatchQueue.main.async {
                        if let frac { self?.progress = frac }
                        self?.statusText = msg
                    }
                }
                DispatchQueue.main.async {
                    self?.isBusy = false
                    self?.plan = result
                    self?.progress = result.cancelled ? 0 : 1
                    self?.statusText = result.cancelled ? "Dry run cancelled" : "Dry run complete"
                    self?.appendLog("Dry run finished: \(result.actions.count) actions, \(result.skipped.count) skipped")
                    self?.selectedTab = 1
                }
            } catch {
                DispatchQueue.main.async {
                    self?.isBusy = false
                    self?.statusText = "Dry run failed"
                    self?.errorMessage = error.localizedDescription
                    self?.appendLog("ERROR: \(error.localizedDescription)")
                }
            }
        }
    }

    func startExecute() {
        guard let currentPlan = plan, !currentPlan.cancelled, currentPlan.hasWork else { return }
        cancelToken.reset()
        isBusy = true
        progress = 0
        statusText = "Executing moves..."
        let cfg = settings
        let token = cancelToken

        appendLog("Executing \(currentPlan.actions.count) planned action(s)...")
        DispatchQueue.global(qos: .userInitiated).async { [weak self] in
            let res = Executor(settings: cfg).execute(plan: currentPlan, cancel: token) { frac, msg in
                DispatchQueue.main.async {
                    if let frac { self?.progress = frac }
                    self?.statusText = msg
                }
            }
            DispatchQueue.main.async {
                self?.isBusy = false
                self?.lastExecution = res
                self?.plan = nil
                self?.progress = res.cancelled ? 0 : 1
                self?.statusText = res.cancelled ? "Cancelled" : (res.reconciliationNeeded.isEmpty ? "Sorting complete" : "Completed with reconciliation warnings")
                self?.appendLog("Execution done: \(res.done) moved, \(res.reconciliationNeeded.count) need reconciliation, \(res.failed.count) failed")
                for entry in res.reconciliationNeeded {
                    self?.appendLog("RECONCILE: \(entry)")
                }
                if !res.reconciliationNeeded.isEmpty {
                    self?.errorMessage = "Manual reconciliation needed for \(res.reconciliationNeeded.count) item(s). Verified destination copies were preserved. See Plan/Logs for details."
                }
                self?.refreshVolumes()
            }
        }
    }

    func cancelOperation() {
        cancelToken.cancel()
        statusText = "Cancelling..."
        appendLog("Cancellation requested by user")
    }

    func loadInventory(for disk: DiskVolume, search: String) {
        do {
            let store = try MetadataStore(diskRoot: disk.rootURL, createIfMissing: false)
            defer { store.close() }
            inventoryRecords = store.listRecords(search: search, limit: 2000)
            historyEntries = store.listHistory(limit: 500)
        } catch {
            inventoryRecords = []
            historyEntries = []
        }
    }

    private func appendLog(_ line: String) {
        let ts = DateFormatter.localizedString(from: Date(), dateStyle: .none, timeStyle: .medium)
        logs.append("[\(ts)] \(line)")
        if logs.count > 400 { logs.removeFirst(logs.count - 400) }
    }
}
