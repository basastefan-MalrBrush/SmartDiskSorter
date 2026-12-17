# SmartDiskSorter (macOS Apple Silicon & Windows 10/11)

SmartDiskSorter is a safe, incremental, content-aware desktop application that organizes files across multiple external USB/Thunderbolt drives and internal volumes on **macOS (Apple Silicon / M4 Pro)** and **Windows 10/11**.

---

## Key Features

- **Native Multi-OS Volume Detection**:
  - **macOS**: Scans `/Volumes` enriched with `diskutil info -plist` (APFS/exFAT/HFS+/NTFS, USB/Thunderbolt bus protocol, Time Machine protection, read-only & network checks).
  - **Windows**: Queries Win32 `kernel32` (`GetLogicalDriveStringsW`, `GetDriveTypeW`, `GetVolumeInformationW`) plus PowerShell/CIM physical bus lookup (`USB`, `NVMe`, `SATA`).
- **Incremental Operation (`.disk-sort-meta/`)**:
  - Stores a per-disk SQLite inventory (`inventory.db`), UUID (`disk_id.txt`), and sorting policy stamp (`policy_version.txt`).
  - Automatically hidden from Spotlight (`.metadata_never_index`) and Windows Explorer (`FILE_ATTRIBUTE_HIDDEN`).
  - Skips unchanged already-placed files across runs; supports optional `--verify` hash re-checking.
- **Deep File & Content Analysis**:
  - Magic-byte signature detection (`python-magic` when installed + pure-Python byte sniffer) to detect true types and catch extension mismatches.
  - Photo EXIF & HEIC metadata (`Pillow` + `pillow-heif`), MP4/MOV/M4V `mvhd` atom dates, audio tags (`mutagen`), PDF metadata & text (`pypdf`), Office/ODF XML properties, 96 KB document topic heuristics (English, Slovenian, German), filename dates, project folder context, and macOS Spotlight (`mdls`) fallback.
- **Intelligent Capacity-Aware Allocation**:
  - Places largest files on largest disks and smallest files on smallest disks using dynamic size bands, `±25%` hysteresis against churn, project grouping, and per-disk free-space reserves.
  - Handles atomic bundles (`.git` repos, `.fcpbundle`, `.xcodeproj`, etc.) and media sidecars (`.xmp`, `.aae`, `.srt`, etc.) cleanly.
- **Safety-First Execution & Recovery State Machine**:
  - Mandatory **Dry Run** first with projected disk usage, conflict warnings, skipped reasons, canonical `ref_sha256` digests, and CSV/JSON export.
  - Cross-disk transfers write to `.sds-partial-*`, `fsync` file & directory, verify destination SHA-256 against `ref_sha256`, revalidate live source against `ref_sha256` right before unlink, and persist `TxState` checkpoints so verified destination copies are never deleted if source removal fails (`NEEDS_RECONCILIATION`).
  - Identical duplicates are moved to `_ToDelete/Duplicates/` instead of being overwritten or deleted.
  - Supports a **Staging Disk** to break cross-disk swap deadlocks and store optional pre-removal backups.
- **Modern CustomTkinter GUI + Full CLI + Standalone Packaging**:
  - Interactive GUI with disk checkboxes, capacity bars, staging selector, 5 report tabs, `Open Metadata`, `View Inventory` SQLite browser, and `Export Report`.
  - Full headless CLI (`list`, `analyze`, `execute`).
  - PyInstaller specs and build scripts for standalone macOS `.app`/`.dmg`, Windows `.exe`, and Linux `.AppImage`/`.deb`/`.tar.gz`.

---

## Quick Start (From Source)

### macOS (Apple Silicon)

```bash
cd desktop
python3 -m venv .venv
source .venv/bin/activate
pip install -r requirements.txt
# Optional for libmagic on macOS: brew install libmagic

# Launch GUI
python -m smartdisksorter

# Or run CLI
python -m smartdisksorter list
python -m smartdisksorter analyze "DriveA" "DriveB" --export plan.csv
python -m smartdisksorter execute "DriveA" "DriveB" --staging "StagingSSD"
```

### Windows 10 / 11 (PowerShell)

```powershell
cd desktop
python -m venv .venv
.\.venv\Scripts\Activate.ps1
pip install -r requirements.txt

# Launch GUI
python -m smartdisksorter

# Or run CLI
python -m smartdisksorter list
python -m smartdisksorter analyze E:\ F:\ --export plan.csv
python -m smartdisksorter execute E:\ F:\ --staging G:\
```

### Linux x64

```bash
cd desktop
python3 -m venv .venv
source .venv/bin/activate
pip install -r requirements.txt
python -m smartdisksorter
```

---

## Building Standalone Apps (.app, .exe, .AppImage / .deb / .tar.gz)

### macOS Apple Silicon (`SmartDiskSorter.app` + `.dmg`)

```bash
cd desktop
./packaging/build_macos.sh
# Output:
#   desktop/dist/SmartDiskSorter.app
#   desktop/dist/SmartDiskSorter-macOS-arm64.dmg
```

### Windows 10/11 (`SmartDiskSorter.exe`)

```powershell
cd desktop
.\packaging\build_windows.ps1
# Or Command Prompt:
# packaging\build_windows.bat
#
# Output:
#   desktop\dist\SmartDiskSorter\SmartDiskSorter.exe
```

### Linux x64 (`.AppImage`, `.deb`, `.tar.gz`)

```bash
cd desktop
./packaging/build_linux.sh
# Outputs (depending on installed dpkg-deb / appimagetool):
#   desktop/dist/SmartDiskSorter-Linux-x64-v1.0.0.tar.gz
#   desktop/dist/SmartDiskSorter-Linux-x64-v1.0.0.deb
#   desktop/dist/SmartDiskSorter-Linux-x64-v1.0.0.AppImage
```

---

## Running Tests

```bash
cd desktop
PYTHONPATH=. python3 -m unittest discover -s tests -v
```
