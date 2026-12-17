# SmartDiskSorter for iOS & iPadOS

Native SwiftUI iOS 17+ / iPadOS 17+ application for sorting files across connected USB-C SSDs, SD cards, and Files folders using Apple frameworks (`SwiftUI`, `CryptoKit`, `SQLite3`, `NSFileCoordinator`, `ImageIO`, `AVFoundation`, `PDFKit`).

## Features

- **USB-C Drive & Files Integration**: Add external SSDs, SD cards, or folders via `UIDocumentPickerViewController` with persistent security-scoped bookmarks, coordinated resource queries, and honest `capacityUnknown` detection when a third-party Files provider omits volume capacity.
- **Per-Disk SQLite Inventory (Schema v2)**: Maintains `.disk-sort-meta/inventory.db` + `.metadata_never_index`, `disk_id.txt`, and `policy_version.txt`, with automatic Application Support cache + `NSFileCoordinator` mirror writeback when a Files provider blocks POSIX SQLite locking.
- **Canonical SHA-256 & Recovery State Machine**: Establishes `refSha256` during Dry Run, revalidates both promoted destination and live source against `refSha256`, and tracks `TxState` transitions (`COPY_STARTED` → `DESTINATION_VERIFIED` → `SOURCE_REVALIDATED` → `SOURCE_DELETE_STARTED` → `INVENTORY_COMMITTED` / `NEEDS_RECONCILIATION`) so verified destination copies are preserved if source deletion fails.
- **Deep Content Analysis**: Magic-byte sniffing + `UTType`, EXIF camera/date (`ImageIO`), video/audio metadata (`AVFoundation`), PDF metadata + 96 KB text (`PDFKit`), filename date parsing, sidecar pairing (`.xmp`, `.aae`, `.srt`), and multi-language topic detection.

## Testing & Distribution (macOS + Xcode 15+)

Public iOS distribution is via **TestFlight / App Store Connect** (`EXPORT_METHOD=app-store-connect`), with optional `ad-hoc` or `development` profiles for enrolled team devices. Without `DEVELOPMENT_TEAM`, `build_ios.sh` runs `SmartDiskSorterTests` on iOS Simulator and performs unsigned Release compilation verification (without fabricating fake `.ipa` files).

```bash
cd ios

# Open in Xcode (or regenerate with `xcodegen generate` from project.yml)
open SmartDiskSorter.xcodeproj

# Run XCTests on iOS Simulator + verify Release compilation:
./packaging/build_ios.sh

# Build & export signed .ipa for TestFlight / App Store Connect (or ad-hoc / development):
DEVELOPMENT_TEAM=YOURTEAMID EXPORT_METHOD=app-store-connect ./packaging/build_ios.sh
```
