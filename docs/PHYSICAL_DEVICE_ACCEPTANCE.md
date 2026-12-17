# Physical Device & Hardware Acceptance Checklist

Because headless Linux CI containers lack physical USB/Thunderbolt removable drives, Android USB OTG SAF hardware providers, Windows hosts, and macOS/iOS Xcode toolchains, execute the following acceptance tests on real hardware before cutting public `v*` releases.

---

## 1. Desktop — macOS (Apple Silicon)

**Environment:** Apple Silicon Mac running macOS 14+, two external USB-C/Thunderbolt SSDs (`DriveA` APFS, `DriveB` exFAT), plus an optional `StagingSSD`.

- [ ] Run `./desktop/packaging/build_macos.sh`; confirm `SmartDiskSorter.app` launches on Apple Silicon without Python pre-installed.
- [ ] Verify Gatekeeper & notarization on signed release `.dmg`: `spctl -a -vvv /Applications/SmartDiskSorter.app` and `xcrun stapler validate SmartDiskSorter-macOS-arm64.dmg`.
- [ ] Connect two external drives (`DriveA`, `DriveB`); verify `SmartDiskSorter list` shows correct bus (`USB`/`Thunderbolt`), FS type, capacity, and hides Time Machine backup destinations from default selection.
- [ ] Run Dry Run -> verify `ref_sha256` column in exported CSV and zero file modifications on either drive.
- [ ] Copy a large >500 MB file across drives -> verify `.disk-sort-meta/inventory.db` exists (`chflags hidden` on macOS, `.metadata_never_index` present) and destination SHA-256 matches original.
- [ ] **Tamper test:** Run Dry Run, alter 1 byte of a queued source file without changing length or `mtime` (`touch -d`), run Execute -> confirm item appears in `Skipped (changed)` and modified file is untouched.
- [ ] **Delete-failure test:** Make one source folder read-only after Dry Run, run Execute -> confirm verified destination copy is **preserved**, `NEEDS_RECONCILIATION` warning is logged, and next Dry Run warns of the unresolved transaction.
- [ ] **Sudden unplug / cancel test:** Cancel mid-transfer on a multi-GB file -> verify `.sds-partial-*` temp file is cleaned up and original file remains untouched.

---

## 2. Desktop — Windows 10 / 11 (x64)

**Environment:** Windows 10/11 x64 PC with two USB 3.x drives (`E:\` NTFS, `F:\` exFAT).

- [ ] Build with `.\desktop\packaging\build_windows.ps1` and verify `SmartDiskSorter.exe` launches GUI and `--help` CLI cleanly.
- [ ] If Authenticode-signed, verify `Get-AuthenticodeSignature .\SmartDiskSorter.exe` reports `Valid`.
- [ ] Verify `.disk-sort-meta` carries `FILE_ATTRIBUTE_HIDDEN` on NTFS and exFAT.
- [ ] Verify Windows reserved filenames (`CON`, `PRN`, `AUX`, `NUL`, trailing spaces/dots) are sanitized cleanly in `PathSanitizer`.
- [ ] Verify cross-drive move + duplicate detection + `_ToDelete/Duplicates/` parking across `E:\` and `F:\`.

---

## 3. Desktop — Linux (x64)

**Environment:** Ubuntu 22.04+ / Debian 12+ x64 with two USB removable mounts under `/media/$USER/`.

- [ ] Build via `./desktop/packaging/build_linux.sh` and test `.AppImage`, `.deb` (`sudo apt install ./SmartDiskSorter-Linux-x64-*.deb`), and `.tar.gz` fallback.
- [ ] Confirm removable volumes appear without listing root `/boot`, `snap`, or read-only loop mounts.
- [ ] Run `PYTHONPATH=. python3 -m unittest discover -s tests -v` cleanly inside the repo and smoke-test Dry Run -> Execute across two USB drives.

---

## 4. Android (Physical Device + USB-C OTG SSD / SD Card)

**Environment:** Android 12–15 phone/tablet + USB-C SSD (exFAT) + microSD or second SAF folder.

- [ ] Install signed release APK (`SmartDiskSorter-android-release.apk`) built with `REQUIRE_RELEASE_SIGNING=true`; confirm PackageInstaller shows release cert (not `androiddebugkey`).
- [ ] Grant SAF folder access via `Add Storage / USB` (`OpenDocumentTree`) on USB OTG drive + local/SD folder; verify **no** `MANAGE_EXTERNAL_STORAGE` or `READ_MEDIA_*` runtime prompts are requested.
- [ ] Verify `DiskDetector` accurately shows capacity when `Os.fstatvfs` / `StatFs` succeeds, and honestly marks opaque cloud/SAF providers as `Capacity unavailable` without substituting internal phone storage stats!
- [ ] Run Dry Run -> review Summary/Moves/Issues -> Execute cross-drive move on >100 MB video + `.xmp` sidecar; verify sidecar moves with primary video and destination SHA-256 matches.
- [ ] **SAF fallback test:** Move a file within a SAF tree whose provider lacks `FLAG_SUPPORTS_MOVE` -> verify SHA-256 copy + promotion before deletion and clean `.disk-sort-meta` sync back to external drive.

---

## 5. iOS / iPadOS (Physical iPhone / iPad + USB-C Drive via Files)

**Environment:** iPhone 15+ or iPad (USB-C) on iOS/iPadOS 17+ with external APFS/exFAT USB-C SSD, enrolled via Apple Developer Team / TestFlight.

- [ ] Run `xcodebuild test -project SmartDiskSorter.xcodeproj -scheme SmartDiskSorter` on macOS Simulator (`SmartDiskSorterSafetyTests` passes 100%).
- [ ] Install build via **TestFlight / App Store Connect** (or signed Ad-Hoc/Dev profile on test device).
- [ ] Connect USB-C SSD; add drive root via `Add External Drive or Folder` picker; unplug, force-quit app, reconnect drive, relaunch -> confirm security-scoped bookmark resolves cleanly (`stale` bookmarks refresh without losing access).
- [ ] Test sorting between two external folders/drives via `NSFileCoordinator`: confirm EXIF photo + `.xmp` sidecar, PDF document, and `.git`/`.xcodeproj` bundle stay intact and pass SHA-256 verification.
- [ ] Test a third-party Files provider folder (e.g., SMB or cloud provider) -> verify SQLite automatically falls back to Application Support cache + `NSFileCoordinator` mirror writeback when POSIX locking is rejected, and `capacityUnknown` triggers honest UI warning instead of `0 B free`.
