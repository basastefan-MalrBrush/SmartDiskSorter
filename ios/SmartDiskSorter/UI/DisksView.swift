import SwiftUI

struct DisksView: View {
    @ObservedObject var vm: DiskSorterViewModel
    @State private var showPicker = false

    var body: some View {
        NavigationStack {
            List {
                Section {
                    VStack(alignment: .leading, spacing: 6) {
                        Label("Connect USB-C Drives or Folders", systemImage: "externaldrive.badge.plus")
                            .font(.headline)
                        Text("Add external SSDs, SD cards, or Files folders below, then run a non-destructive Dry Run before sorting.")
                            .font(.subheadline)
                            .foregroundStyle(.secondary)
                    }
                    .padding(.vertical, 4)

                    Button {
                        showPicker = true
                    } label: {
                        Label("Add External Drive or Folder", systemImage: "folder.badge.plus")
                            .frame(maxWidth: .infinity)
                    }
                    .buttonStyle(.borderedProminent)
                }

                Section("Detected Volumes (\(vm.volumes.count))") {
                    if vm.volumes.isEmpty {
                        ContentUnavailableView(
                            "No Volumes Found",
                            systemImage: "externaldrive.trianglebadge.exclamationmark",
                            description: Text("Tap 'Add External Drive or Folder' to grant access.")
                        )
                    } else {
                        ForEach(vm.volumes) { vol in
                            VolumeRowView(
                                volume: vol,
                                isSelected: vm.selectedIds.contains(vol.id),
                                isStaging: vm.stagingId == vol.id,
                                onToggle: { vm.toggleVolume(vol.id) }
                            )
                            .swipeActions(edge: .trailing) {
                                if vol.isSecurityScopedBookmark {
                                    Button("Remove", role: .destructive) {
                                        vm.removeBookmark(vol)
                                    }
                                }
                            }
                        }
                    }
                }

                Section("Optional Staging / Backup Disk") {
                    Picker("Staging Disk", selection: $vm.stagingId) {
                        Text("None").tag(String?.none)
                        ForEach(vm.volumes.filter(\.isWritable)) { vol in
                            let capLabel = vol.capacityUnknown ? "capacity unknown" : "\(ByteFormatting.human(vol.freeBytes)) free"
                            Text("\(vol.name) (\(capLabel))")
                                .tag(Optional(vol.id))
                        }
                    }
                }

                if vm.isBusy {
                    Section("Progress") {
                        VStack(alignment: .leading, spacing: 8) {
                            ProgressView(value: vm.progress)
                            HStack {
                                Text(vm.statusText)
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                                Spacer()
                                Button("Cancel", role: .destructive) {
                                    vm.cancelOperation()
                                }
                                .font(.caption)
                            }
                        }
                    }
                }

                Section {
                    Button {
                        vm.startDryRun()
                    } label: {
                        Label("Analyze (Dry Run)", systemImage: "magnifyingglass.circle.fill")
                            .font(.headline)
                            .frame(maxWidth: .infinity)
                    }
                    .buttonStyle(.borderedProminent)
                    .tint(.teal)
                    .disabled(vm.isBusy || vm.selectedIds.isEmpty)
                }
            }
            .navigationTitle("SmartDiskSorter")
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) {
                    Button {
                        vm.refreshVolumes()
                    } label: {
                        Image(systemName: "arrow.clockwise")
                    }
                    .disabled(vm.isBusy)
                }
            }
            .sheet(isPresented: $showPicker) {
                FolderDocumentPicker { url in
                    vm.addExternalFolder(url)
                }
            }
        }
    }
}

private struct VolumeRowView: View {
    let volume: DiskVolume
    let isSelected: Bool
    let isStaging: Bool
    let onToggle: () -> Void

    var body: some View {
        Button(action: onToggle) {
            VStack(alignment: .leading, spacing: 6) {
                HStack {
                    Image(systemName: isSelected ? "checkmark.circle.fill" : "circle")
                        .foregroundStyle(isSelected ? .teal : .secondary)
                        .font(.title3)
                    VStack(alignment: .leading, spacing: 2) {
                        Text(volume.name)
                            .font(.headline)
                            .foregroundStyle(.primary)
                        Text("\(volume.isInternal ? "Internal" : "External") • \(volume.fileSystem)\(isStaging ? " • Staging" : "")")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
                    Spacer()
                    Text(volume.capacityUnknown ? "Capacity unknown" : "\(ByteFormatting.human(volume.freeBytes)) free")
                        .font(.caption.monospacedDigit())
                        .foregroundStyle(volume.capacityUnknown ? .orange : .secondary)
                }
                if !volume.capacityUnknown {
                    ProgressView(value: volume.usedFraction)
                        .tint(volume.usedFraction > 0.85 ? .orange : .teal)
                    HStack {
                        Text("Total \(ByteFormatting.human(volume.totalBytes))")
                        Spacer()
                        Text("Used \(ByteFormatting.human(volume.usedBytes))")
                    }
                    .font(.caption2.monospacedDigit())
                    .foregroundStyle(.secondary)
                }
                if let warning = volume.capabilityWarning, !warning.isEmpty {
                    Label(warning, systemImage: "exclamationmark.triangle.fill")
                        .font(.caption2)
                        .foregroundStyle(.orange)
                }
            }
            .padding(.vertical, 4)
        }
        .buttonStyle(.plain)
        .disabled(!volume.isWritable)
    }
}
