import SwiftUI

@main
struct SmartDiskSorterApp: App {
    @StateObject private var vm = DiskSorterViewModel()

    var body: some Scene {
        WindowGroup {
            TabView(selection: $vm.selectedTab) {
                DisksView(vm: vm)
                    .tabItem { Label("Disks", systemImage: "externaldrive.fill") }
                    .tag(0)
                PlanView(vm: vm)
                    .tabItem { Label("Plan", systemImage: "list.bullet.rectangle") }
                    .tag(1)
                InventoryView(vm: vm)
                    .tabItem { Label("Inventory", systemImage: "cylinder.split.1x2") }
                    .tag(2)
                SettingsView(vm: vm)
                    .tabItem { Label("Settings", systemImage: "gearshape.fill") }
                    .tag(3)
            }
            .tint(.teal)
            .alert("SmartDiskSorter", isPresented: Binding(
                get: { vm.errorMessage != nil },
                set: { if !$0 { vm.errorMessage = nil } }
            )) {
                Button("OK", role: .cancel) {}
            } message: {
                Text(vm.errorMessage ?? "")
            }
        }
    }
}
