# Third-Party Licenses & Notices

SmartDiskSorter bundles or dynamically depends on the following third-party open-source components across its Android, Desktop, and iOS/iPadOS targets. Always verify exact transitive dependencies from lockfiles or generated SBOMs when producing official distribution packages.

---

## 1. Android (`/app/`)

| Dependency | Version | License | Source |
|---|---|---|---|
| **Kotlin Standard Library & Gradle Plugins** (`org.jetbrains.kotlin.*`) | 2.2.21 | Apache License 2.0 | JetBrains |
| **AndroidX Core KTX** (`androidx.core:core-ktx`) | 1.16.0 | Apache License 2.0 | AOSP / Google |
| **AndroidX Lifecycle** (`lifecycle-runtime-*`, `lifecycle-viewmodel-compose`) | 2.9.0 | Apache License 2.0 | AOSP / Google |
| **AndroidX Activity Compose** (`androidx.activity:activity-compose`) | 1.10.1 | Apache License 2.0 | AOSP / Google |
| **Jetpack Compose BOM / Material 3 / Material Icons** | 2025.05.00 / 1.7.8 | Apache License 2.0 | AOSP / Google |
| **AndroidX ExifInterface** (`androidx.exifinterface`) | 1.4.1 | Apache License 2.0 | AOSP / Google |
| **AndroidX DocumentFile** (`androidx.documentfile`) | 1.1.0 | Apache License 2.0 | AOSP / Google |
| **AndroidX DataStore Preferences** (`androidx.datastore`) | 1.1.7 | Apache License 2.0 | AOSP / Google |
| **kotlinx.serialization** (`kotlinx-serialization-json`) | 1.8.1 | Apache License 2.0 | JetBrains |
| **kotlinx.coroutines** (`kotlinx-coroutines-android`) | 1.10.2 | Apache License 2.0 | JetBrains |
| **JUnit 4** (`junit:junit`, test-only) | 4.13.2 | Eclipse Public License 1.0 | JUnit Team |

### Bundled Fonts (`app/src/main/res/font/`)

| Font File | Family | License |
|---|---|---|
| `space_grotesk.ttf` | Space Grotesk | SIL Open Font License 1.1 (OFL-1.1) |
| `plus_jakarta_sans.ttf` | Plus Jakarta Sans | SIL Open Font License 1.1 (OFL-1.1) |
| `jetbrains_mono.ttf` | JetBrains Mono | SIL Open Font License 1.1 (OFL-1.1) |

---

## 2. Desktop (`/desktop/`)

| Package | Constraint | License | Notes |
|---|---|---|---|
| **Python Runtime** | `>=3.11` | PSF License Version 2 | Bundled inside PyInstaller standalone packages |
| **CustomTkinter** | `>=5.2.2` | MIT License | UI widget framework on Tk |
| **xxhash** | `>=3.4.1` | BSD-2-Clause / BSD-3-Clause | Python bindings to xxHash C library |
| **Pillow** | `>=10.2.0` | MIT-CMU / HPND | Image/EXIF decoding |
| **pillow-heif** | `>=0.16.0` | Apache-2.0 / LGPL-3.0 (libheif) | Optional HEIC/HEIF reader; review LGPL dynamic/source compliance when bundling `libheif` in binary installers |
| **mutagen** | `>=1.47.0` | GPL-2.0-or-later | **Copyleft notice:** check GPL-2.0+ obligations before distributing binary standalone bundles that embed `mutagen`, or ensure source offer/compatibility with overall bundle license |
| **pypdf** | `>=4.0.0` | BSD-3-Clause | PDF metadata & stream parsing |
| **python-magic / python-magic-bin** | `>=0.4.27` / `>=0.4.14` | MIT (`python-magic`) + `libmagic` (BSD-2-Clause) | Optional magic-byte identification (pure-Python fallback included) |
| **PyInstaller** (build-time) | `>=6.6.0` | GPL-2.0-or-later with Bootloader Exception | Bundling tool with explicit exception allowing distribution of bundled applications under chosen terms (subject to included libraries) |
| **pytest / ruff** (dev-only) | `>=8.0.0` / `>=0.4.0` | MIT | Development/CI test & lint tooling; not shipped in runtime bundles |

> **Important Binary Distribution Compliance Note:** Because `desktop` standalone builds package `mutagen` (GPL-2.0-or-later) and `pillow-heif` (wrapping LGPL-3.0 `libheif`), any binary distribution of desktop `.dmg`, `.zip`, `.deb`, or `.AppImage` packages must comply with GPL-2.0-or-later source availability requirements (including `LICENSE` and corresponding source link/offer).

---

## 3. iOS / iPadOS (`/ios/`)

- Uses only Apple system frameworks provided by iOS 17+ SDK (`Foundation`, `SwiftUI`, `CryptoKit`, `ImageIO`, `AVFoundation`, `PDFKit`, `UniformTypeIdentifiers`, `SQLite3`).
- Links system `libsqlite3.tbd` (SQLite is Public Domain).
- No third-party SwiftPM, CocoaPods, or Carthage packages are required.
