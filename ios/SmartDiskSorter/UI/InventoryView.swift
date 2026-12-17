import SwiftUI

struct InventoryView: View {
    @ObservedObject var vm: DiskSorterViewModel
    @State private var selectedDiskId: String = ""
    @State private var search = ""
    @State private var mode = 0

    var body: some View {
        NavigationStack {
            VStack(spacing: 0) {
                HStack {
                    Picker("Volume", selection: $selectedDiskId) {
                        ForEach(vm.volumes) { vol in
                            Text(vol.name).tag(vol.id)
                        }
                    }
                    .pickerStyle(.menu)
                    Spacer()
                    Picker("Table", selection: $mode) {
                        Text("Files").tag(0)
                        Text("History").tag(1)
                    }
                    .pickerStyle(.segmented)
                    .frame(width: 170)
                }
                .padding(.horizontal)
                .padding(.vertical, 8)

                if mode == 0 {
                    if vm.inventoryRecords.isEmpty {
                        ContentUnavailableView(
                            "No Inventory Indexed",
                            systemImage: "cylinder.split.1x2",
                            description: Text("Run Analyze (Dry Run) on this disk to inspect .disk-sort-meta/inventory.db.")
                        )
                    } else {
                        List(vm.inventoryRecords) { rec in
                            VStack(alignment: .leading, spacing: 3) {
                                HStack {
                                    Text(rec.status.uppercased())
                                        .font(.caption2.bold())
                                        .padding(.horizontal, 6)
                                        .padding(.vertical, 2)
                                        .background(Color.teal.opacity(0.15))
                                        .clipShape(Capsule())
                                    if let cat = rec.category {
                                        Text(cat).font(.caption.bold())
                                    }
                                    Spacer()
                                    Text(ByteFormatting.human(rec.size))
                                        .font(.caption.monospacedDigit())
                                        .foregroundStyle(.secondary)
                                }
                                Text(rec.relPath).font(.caption)
                                if let h = rec.hash {
                                    Text(String(h.prefix(28))).font(.caption2.monospaced()).foregroundStyle(.secondary)
                                }
                            }
                        }
                        .searchable(text: $search, prompt: "Filter path, category, or status")
                        .onChange(of: search) { _, _ in reload() }
                    }
                } else {
                    if vm.historyEntries.isEmpty {
                        ContentUnavailableView(
                            "No Move History Yet",
                            systemImage: "clock.arrow.circlepath",
                            description: Text("Executed file moves will appear here.")
                        )
                    } else {
                        List(vm.historyEntries) { entry in
                            VStack(alignment: .leading, spacing: 2) {
                                HStack {
                                    Text(entry.action).font(.caption.bold())
                                    Spacer()
                                    Text(entry.result).font(.caption2).foregroundStyle(entry.result == "done" ? .green : .orange)
                                }
                                if let src = entry.src { Text(src).font(.caption) }
                                if let dst = entry.dst { Text("→ \(dst)").font(.caption2).foregroundStyle(.secondary) }
                            }
                        }
                    }
                }
            }
            .navigationTitle("Disk Inventory")
            .onAppear {
                if selectedDiskId.isEmpty, let first = vm.volumes.first {
                    selectedDiskId = first.id
                }
                reload()
            }
            .onChange(of: selectedDiskId) { _, _ in reload() }
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) {
                    Button(action: reload) {
                        Image(systemName: "arrow.clockwise")
                    }
                }
            }
        }
    }

    private func reload() {
        guard let disk = vm.volumes.first(where: { $0.id == selectedDiskId }) ?? vm.volumes.first else { return }
        selectedDiskId = disk.id
        vm.loadInventory(for: disk, search: search)
    }
}
