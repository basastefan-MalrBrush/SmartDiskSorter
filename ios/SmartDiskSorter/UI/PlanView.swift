import SwiftUI

struct PlanView: View {
    @ObservedObject var vm: DiskSorterViewModel
    @State private var segment = 0
    @State private var showConfirmExecute = false
    @State private var searchText = ""

    var body: some View {
        NavigationStack {
            VStack(spacing: 0) {
                Picker("Report Section", selection: $segment) {
                    Text("Summary").tag(0)
                    Text("Moves").tag(1)
                    Text("Skipped").tag(2)
                    Text("Issues").tag(3)
                }
                .pickerStyle(.segmented)
                .padding()

                if vm.isBusy {
                    VStack(spacing: 8) {
                        ProgressView(value: vm.progress)
                        HStack {
                            Text(vm.statusText).font(.caption).foregroundStyle(.secondary)
                            Spacer()
                            Button("Cancel", role: .destructive) { vm.cancelOperation() }.font(.caption)
                        }
                    }
                    .padding(.horizontal)
                    .padding(.bottom, 8)
                }

                if let exec = vm.lastExecution, vm.plan == nil {
                    ScrollView {
                        Text(ReportExporter.executionSummary(exec))
                            .font(.system(.footnote, design: .monospaced))
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .padding()
                    }
                } else if let plan = vm.plan {
                    Group {
                        switch segment {
                        case 0:
                            summaryTab(plan)
                        case 1:
                            movesTab(plan)
                        case 2:
                            skippedTab(plan)
                        default:
                            issuesTab(plan)
                        }
                    }
                } else {
                    ContentUnavailableView(
                        "No Dry Run Yet",
                        systemImage: "doc.text.magnifyingglass",
                        description: Text("Select volumes on the Disks tab and tap Analyze (Dry Run).")
                    )
                }
            }
            .navigationTitle("Sorting Plan")
            .toolbar {
                if let plan = vm.plan, !plan.cancelled {
                    ToolbarItem(placement: .topBarTrailing) {
                        ShareLink(
                            item: ReportExporter.toCSV(plan),
                            preview: SharePreview("SmartDiskSorter-Plan.csv")
                        ) {
                            Image(systemName: "square.and.arrow.up")
                        }
                    }
                }
            }
            .safeAreaInset(edge: .bottom) {
                if let plan = vm.plan, !plan.cancelled, plan.hasWork, !vm.isBusy {
                    Button {
                        showConfirmExecute = true
                    } label: {
                        Label("Execute Sorting", systemImage: "checkmark.shield.fill")
                            .font(.headline)
                            .frame(maxWidth: .infinity)
                    }
                    .buttonStyle(.borderedProminent)
                    .tint(.green)
                    .padding()
                    .background(.ultraThinMaterial)
                }
            }
            .confirmationDialog(
                "Execute Sorting Plan?",
                isPresented: $showConfirmExecute,
                titleVisibility: .visible
            ) {
                Button("Execute Moves Safely", role: .destructive) {
                    vm.startExecute()
                }
                Button("Cancel", role: .cancel) {}
            } message: {
                if let plan = vm.plan {
                    Text("Cross-disk moves are verified with SHA-256 before removing originals. \(plan.actions.count) action(s) queued.")
                }
            }
        }
    }

    private func summaryTab(_ plan: SortingPlan) -> some View {
        List {
            Section("Overview") {
                Text(ReportExporter.planSummary(plan))
                    .font(.system(.caption, design: .monospaced))
            }
            Section("Projected Disk Space") {
                ForEach(plan.disks) { disk in
                    if let proj = plan.projections[disk.id] {
                        VStack(alignment: .leading, spacing: 4) {
                            Text(disk.name).font(.headline)
                            Text("Band: \(plan.bands[disk.id]?.label() ?? "all")")
                                .font(.caption).foregroundStyle(.secondary)
                            HStack {
                                Text("In: +\(ByteFormatting.human(proj.bytesIn))")
                                Spacer()
                                Text("Out: -\(ByteFormatting.human(proj.bytesOut))")
                                Spacer()
                                Text(disk.capacityUnknown ? "Free after: unknown" : "Free after: \(ByteFormatting.human(proj.freeAfter))")
                            }
                            .font(.caption.monospacedDigit())
                        }
                    }
                }
            }
        }
    }

    private func movesTab(_ plan: SortingPlan) -> some View {
        let filtered = plan.actions.filter {
            searchText.isEmpty ||
            $0.item.relPath.localizedCaseInsensitiveContains(searchText) ||
            $0.dstRel.localizedCaseInsensitiveContains(searchText) ||
            $0.category.localizedCaseInsensitiveContains(searchText)
        }
        return List(filtered.prefix(1500)) { action in
            VStack(alignment: .leading, spacing: 4) {
                HStack {
                    Text(action.action.label)
                        .font(.caption.bold())
                        .foregroundStyle(action.action == .duplicate ? .orange : .teal)
                    Spacer()
                    Text(ByteFormatting.human(action.item.size))
                        .font(.caption.monospacedDigit())
                        .foregroundStyle(.secondary)
                }
                Text("\(action.srcDiskName): \(action.item.relPath)")
                    .font(.caption)
                Text("→ \(action.dstDiskName): \(action.dstRel)")
                    .font(.caption.bold())
                if !action.reason.isEmpty {
                    Text(action.reason).font(.caption2).foregroundStyle(.secondary)
                }
            }
            .padding(.vertical, 2)
        }
        .searchable(text: $searchText, prompt: "Filter planned moves")
    }

    private func skippedTab(_ plan: SortingPlan) -> some View {
        List(plan.skipped.prefix(1500)) { entry in
            VStack(alignment: .leading, spacing: 2) {
                HStack {
                    Text(entry.diskName).font(.caption.bold())
                    Spacer()
                    Text(ByteFormatting.human(entry.size)).font(.caption.monospacedDigit()).foregroundStyle(.secondary)
                }
                Text(entry.relPath).font(.caption)
                Text(entry.reason).font(.caption2).foregroundStyle(.secondary)
            }
        }
    }

    private func issuesTab(_ plan: SortingPlan) -> some View {
        List {
            if plan.conflicts.isEmpty && plan.warnings.isEmpty {
                Text("No conflicts or warnings detected.").foregroundStyle(.secondary)
            } else {
                if !plan.conflicts.isEmpty {
                    Section("Conflicts (\(plan.conflicts.count))") {
                        ForEach(plan.conflicts, id: \.self) { Text($0).font(.caption) }
                    }
                }
                if !plan.warnings.isEmpty {
                    Section("Warnings (\(plan.warnings.count))") {
                        ForEach(plan.warnings, id: \.self) { Text($0).font(.caption) }
                    }
                }
            }
        }
    }
}
