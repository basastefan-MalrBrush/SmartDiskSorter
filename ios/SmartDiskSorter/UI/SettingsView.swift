import SwiftUI

struct SettingsView: View {
    @ObservedObject var vm: DiskSorterViewModel

    var body: some View {
        NavigationStack {
            Form {
                Section("Folders") {
                    TextField("Library root folder", text: $vm.settings.libraryRoot)
                        .onChange(of: vm.settings.libraryRoot) { _, _ in vm.saveSettings() }
                    TextField("Duplicates folder", text: $vm.settings.toDeleteRoot)
                        .onChange(of: vm.settings.toDeleteRoot) { _, _ in vm.saveSettings() }
                }

                Section("Safety & Verification") {
                    Toggle("Keep multi-file projects together", isOn: $vm.settings.keepProjectsTogether)
                        .onChange(of: vm.settings.keepProjectsTogether) { _, _ in vm.saveSettings() }
                    Toggle("Verify hashes on unchanged files", isOn: $vm.settings.verifyHashes)
                        .onChange(of: vm.settings.verifyHashes) { _, _ in vm.saveSettings() }
                    Toggle("Backup originals to staging disk", isOn: $vm.settings.backupToStaging)
                        .onChange(of: vm.settings.backupToStaging) { _, _ in vm.saveSettings() }
                    Toggle("Skip hidden files", isOn: $vm.settings.skipHidden)
                        .onChange(of: vm.settings.skipHidden) { _, _ in vm.saveSettings() }
                }

                Section("Allocation & Adaptive Folders") {
                    Stepper("Reserve: \(Int(vm.settings.reserveFraction * 100))%", value: $vm.settings.reserveFraction, in: 0.01...0.25, step: 0.01)
                        .onChange(of: vm.settings.reserveFraction) { _, _ in vm.saveSettings() }
                    Stepper("Min items for subfolder: \(vm.settings.minFolderItems)", value: $vm.settings.minFolderItems, in: 1...20)
                        .onChange(of: vm.settings.minFolderItems) { _, _ in vm.saveSettings() }
                    Stepper("Split folder above: \(vm.settings.maxFolderItems)", value: $vm.settings.maxFolderItems, in: 50...2000, step: 50)
                        .onChange(of: vm.settings.maxFolderItems) { _, _ in vm.saveSettings() }
                }

                Section("Live Session Log") {
                    if vm.logs.isEmpty {
                        Text("No log entries yet.").foregroundStyle(.secondary)
                    } else {
                        ForEach(Array(vm.logs.reversed().prefix(40).enumerated()), id: \.offset) { _, line in
                            Text(line).font(.system(.caption2, design: .monospaced))
                        }
                    }
                }
            }
            .navigationTitle("Settings & Logs")
        }
    }
}
