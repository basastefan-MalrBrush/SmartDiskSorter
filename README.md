# SmartDiskSorter

Incremental, content-aware multi-disk file organizer for **Desktop (macOS Apple Silicon, Windows 10/11, Linux x64)**, **Android (API 26+)**, and **iOS / iPadOS (17.0+)**.

Every non-trivial file move locks a **canonical `ref_sha256` digest** during the mandatory dry run, validates destination copies against `ref_sha256`, revalidates the live source against `ref_sha256` immediately before deletion, and records durable transaction recovery checkpoints (`COPY_STARTED` → `DESTINATION_VERIFIED` → `SOURCE_REVALIDATED` → `SOURCE_DELETE_STARTED` → `INVENTORY_COMMITTED` / `NEEDS_RECONCILIATION`) so a verified destination copy is never removed if source deletion fails.

See:
- [`docs/SPECIFICATION.md`](docs/SPECIFICATION.md) — SHA-256 reference workflow, transaction state machine, platform capabilities, and honest residual risks
- [`docs/PHYSICAL_DEVICE_ACCEPTANCE.md`](docs/PHYSICAL_DEVICE_ACCEPTANCE.md) — real-hardware test checklist across all 5 OS targets
- [`THIRD_PARTY_LICENSES.md`](THIRD_PARTY_LICENSES.md) — open-source dependency & bundled font notices

---

## Multi-Platform Workspace Layout

- `/desktop/` — **macOS Apple Silicon, Windows 10/11 & Linux x64 Standalone Desktop Edition** (Python 3.11+, CustomTkinter GUI + CLI, SQLite v2, PyInstaller packaging for `.app`/`.dmg`, `.exe`, `.AppImage`/`.deb`/`.tar.gz`). See [`desktop/README.md`](desktop/README.md).
- `/app/` — **Active Android Application** (Kotlin, Jetpack Compose, Material 3, Android Storage Access Framework).
- `/android-backup/` — Preserved archived snapshot of the original Android application (not an active build target).
- `/ios/` — **iOS 17+ / iPadOS 17+ Native SwiftUI Application** (`SmartDiskSorter.xcodeproj`, `SmartDiskSorterTests`, USB-C/Files security-scoped bookmarks, `NSFileCoordinator`, SQLite v2). See [`ios/README.md`](ios/README.md).
- `/.github/workflows/build-all-releases.yml` — Automated CI test & fail-safe release workflow.

---

## Quick Verification & Build Commands

### Desktop Tests & Packaging
```bash
cd desktop
PYTHONPATH=. python3 -m unittest discover -s tests -v

# macOS Apple Silicon (.app + .dmg)
./packaging/build_macos.sh

# Linux x64 (.AppImage, .deb, .tar.gz)
./packaging/build_linux.sh
```
```powershell
# Windows 10/11 (.exe)
cd desktop
.\packaging\build_windows.ps1
```

### Android Tests & Builds
```bash
./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug

# Release APK / AAB (requires release keystore env vars or Gradle properties)
REQUIRE_RELEASE_SIGNING=true ./gradlew :app:assembleRelease :app:bundleRelease
```

### iOS Tests & Distribution (macOS + Xcode 15+)
Public iOS distribution is via **TestFlight / App Store Connect** (`EXPORT_METHOD=app-store-connect`). Unsigned builds verify compilation cleanly and never fabricate sideloaded `.ipa` archives:
```bash
cd ios
./packaging/build_ios.sh

# Signed archive/IPA export with your Apple Developer Team ID:
DEVELOPMENT_TEAM=YOURTEAMID EXPORT_METHOD=app-store-connect ./packaging/build_ios.sh
```
