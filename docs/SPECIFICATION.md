# SmartDiskSorter — Technical Specification & Safety Guarantees

## 1. Overview

SmartDiskSorter is a multi-volume incremental file organizer across three native platform implementations that share identical sorting rules, classification heuristics, allocation bands, per-disk SQLite inventory schema (v2), and transaction safety invariants:

| Platform | Location | Stack | Volume Integration |
|---|---|---|---|
| **Desktop** (macOS Apple Silicon, Windows 10/11, Linux x64) | `/desktop/` | Python 3.11+, CustomTkinter, CLI, SQLite | Direct POSIX / Win32 volume APIs (`diskutil`, `kernel32`/CIM, `findmnt`/`lsblk`) |
| **Android** (API 26+) | `/app/` | Kotlin, Jetpack Compose, Material 3, Android SDK SQLite | Storage Access Framework (`DocumentFile` / `ContentResolver` / `DocumentsContract`) + `StorageManager` |
| **iOS / iPadOS** (17.0+) | `/ios/` | Swift 5.9, SwiftUI, CryptoKit, SQLite3 | Security-scoped `UIDocumentPickerViewController` bookmarks + `NSFileCoordinator` |

> `/android-backup/` is an archived read-only snapshot preserved separately from the active `/app/` target.

---

## 2. Canonical SHA-256 Reference Workflow

SmartDiskSorter separates fast scan caching from authoritative transfer verification:

1. **Fast Inventory & Cache (Desktop / Android / iOS):**
   - Each volume stores `.disk-sort-meta/inventory.db` (schema v2) alongside `disk_id.txt` and `policy_version.txt`.
   - Desktop uses `XXH3` (`xxhash`) when available for rapid incremental fingerprinting during scan; Android and iOS compute `SHA-256` directly.
   - Files already recorded as `status = 'placed'` with matching `(size, mtime_ns, kind)` and current `policy_version` are skipped unless `--verify` / hash verification is enabled.

2. **Establishing `ref_sha256` During Dry-Run Planning:**
   - Before scheduling any non-trivial move (`.move_cross_disk`, `.move_same_disk`, `.duplicate`), `Planner` establishes and locks a **canonical `ref_sha256` digest** (`sha256:<hex>` for regular files, `bundle-sha256:<hex>` for directory bundles) for that item and stores it in both `ScannedItem.ref_sha256` and `files.ref_sha256`.
   - If `ref_sha256` cannot be computed or validated during planning, the item (and any dependent sidecars) is skipped with a warning and excluded from execution.

3. **Deterministic Directory Bundle Hashing (`hashBundle`):**
   - Every directory bundle (`.git` repository, `.xcodeproj`, `.fcpbundle`, etc.) is canonicalized by walking the subtree without following symlinks and sorting entries by `(posix_relative_path, entry_kind)`:
     - Directories: `D\0<rel_posix_path>\n`
     - Symbolic links: `L\0<rel_posix_path>\0<symlink_target>\n` (or skipped with warning on Android SAF where symlinks are unsupported/filtered)
     - Regular files: `F\0<rel_posix_path>\0sha256:<file_hex>\n`
   - Any file rename, metadata tree reshape, byte modification, or symlink target mutation inside the bundle changes `bundle-sha256:<hex>`.

4. **Strict Three-Point Validation During Execution (`Executor`):**
   - **Pre-copy source check:** Verify `ref_sha256` is present and valid (`sha256:` or `bundle-sha256:`), verify file `(size, mtime_ns)` (or bundle stats), and verify live source SHA-256 equals `ref_sha256`. Abort and skip if mutated.
   - **Destination copy & promote check:** Write cross-volume copy to temporary `.sds-partial-*` path, `fsync` file & parent directory (Desktop), verify copied SHA-256 equals `ref_sha256`, atomically/SAF-promote to final destination name, and **re-verify promoted destination SHA-256 equals `ref_sha256`**. Delete temporary `.sds-partial-*` if any check fails before promotion.
   - **Pre-delete source revalidation:** Immediately before unlinking/deleting the source, re-check `(size, mtime_ns)` and recompute **live source SHA-256** against the **original approved `ref_sha256`**. If the source changed after copy (even with identical size & timestamp), abort cleanly: remove the extra destination copy **only if** the original source is confirmed intact, and record `skipped_changed`.

---

## 3. Recoverable Multi-Step Transaction State Machine

Cross-volume file moves are **not atomic** across separate filesystems or storage providers. SmartDiskSorter models every non-in-place move, park, and duplicate move as a durable state machine recorded in the `transactions` table of `.disk-sort-meta/inventory.db` on both source and destination volumes:

```
COPY_STARTED
   │
   ▼ (temp copy written, promoted, and SHA-256 verified == ref_sha256)
DESTINATION_VERIFIED
   │
   ▼ (live source re-read and SHA-256 verified == ref_sha256)
SOURCE_REVALIDATED
   │
   ▼ (IRREVERSIBLE POINT — NEVER delete verified destination after entering)
SOURCE_DELETE_STARTED
   │
   ├───[source delete succeeds]──► SOURCE_DELETE_COMPLETED ──► INVENTORY_COMMITTED
   │
   └───[source delete errors / partial / uncertain]──► NEEDS_RECONCILIATION
```

### Non-Negotiable Recovery Rules

- **Rule 1 (Single Known-Good Copy Preservation):** Once `SOURCE_DELETE_STARTED` is recorded, `Executor` **never** deletes the verified destination copy, even if deleting the source fails with `EACCES`, disconnect, SAF failure, or FileProvider error.
- **Rule 2 (No False-Clean Inventory):** If source deletion fails or returns uncertain status, the destination inventory record is updated (`placed` / `duplicate` with `ref_sha256`), the source record is retained, the transaction is persisted as `NEEDS_RECONCILIATION` with `BOTH_COPIES_RETAINED` or `PARTIAL_OR_UNCERTAIN_DELETE` detail, and the UI/CLI/report explicitly surfaces `reconciliationNeeded`.
- **Rule 3 (Next-Run Visibility):** On subsequent runs, `Planner` scans `transactions WHERE state != 'INVENTORY_COMMITTED'` and injects explicit warnings naming the unresolved source and destination paths so operators inspect both copies before sorting again.
- **Rule 4 (Same-Volume SAF Fallback Safety):** When Android SAF `DocumentsContract.moveDocument` / `renameDocument` is unsupported and falls back to copy+delete, source and destination SHA-256 digests are compared around copy, destination promotion occurs before source deletion, and source deletion failure raises `PartialDeleteException` while preserving the verified destination copy.

---

## 4. Platform Capabilities & Provider Limitations Matrix

| Capability | Desktop (POSIX / Win32) | Android (SAF) | iOS / iPadOS (Files) |
|---|---|---|---|
| **Auto volume discovery** | `/Volumes` + `diskutil` (macOS), `kernel32` + CIM (Windows), `findmnt` / `lsblk` (Linux) | `StorageManager` public primary/SD + user `OpenDocumentTree` bookmarks | Saved security-scoped folder bookmarks (`UIDocumentPickerViewController`) + App Documents |
| **Capacity telemetry** | `os.statvfs` / `GetDiskFreeSpaceExW` | `StatFs` / `Os.fstatvfs` probe; sets `capacityUnknown = true` on opaque SAF providers (no fake fallback) | `URLResourceValues` via `NSFileCoordinator`; sets `capacityUnknown = true` if omitted by provider |
| **Atomic same-volume rename** | POSIX `os.replace` / Win32 `MoveFileExW` + directory `fsync` | `DocumentsContract.moveDocument` / `renameDocument` with SHA-256-verified fallback if `FLAG_SUPPORTS_MOVE` absent | `NSFileCoordinator` `moveItem` with post-move SHA-256 re-verification |
| **Hidden metadata DB locking** | Direct `.disk-sort-meta/inventory.db` + `DELETE` journal + `fsync` | App-private SQLite cache + atomic SAF writeback mirror via `ContentResolver` | Direct SQLite when provider supports POSIX locking; automatic App Support cache + `NSFileCoordinator` mirror fallback if blocked |
| **Symlink preservation** | Recorded in bundle hash; skipped on scan | Filtered/unsupported by SAF document trees | Skipped on scan; recorded in local bundle hash |

---

## 5. Measurable Safety Invariants & Honest Residual Risks

### Enforced Invariants (Covered by Automated Tests)

- **Zero unverified destination commits:** No cross-disk destination file or bundle enters `DESTINATION_VERIFIED` unless its full SHA-256 equals `ref_sha256` both in staging temp form and after final promotion.
- **Same-size & same-mtime tampering caught:** Modifying file content while preserving byte count and `mtime` aborts execution before source deletion.
- **Verified destination never rolled back on delete failure:** Simulated or real permission/I/O failures during source deletion leave the SHA-256-verified destination intact and emit `NEEDS_RECONCILIATION`.
- **Android SAF mirror sync errors surfaced:** Failure to flush inventory SQLite back to external SAF storage is reported to execution results and never silently ignored.
- **Fail-safe release packaging:** Release APKs fail fast without signing credentials; iOS avoids fabricating fake unsigned `.ipa` sideloads and distributes publicly via TestFlight / App Store Connect (`app-store-connect`).

### Honest Residual Risks Outside Software Control

1. **Sudden physical USB disconnect / power loss during `SOURCE_DELETE_STARTED`:** Hardware write-back caches or exFAT FAT-table corruption may leave partial directory entries or unmounted metadata mirrors; `NEEDS_RECONCILIATION` and per-disk history logs minimize ambiguity but cannot replace hardware UPS / safe eject discipline.
2. **Opaque third-party Cloud/SAF/Files providers:** Cloud-backed document providers (e.g., Google Drive, OneDrive, SMB bridges) may return synthetic file sizes, omit `volumeAvailableCapacity`, or reject `DELETE`-mode file locks; cross-disk overflow onto `capacityUnknown` targets is blocked unless reliable capacity is reported.
3. **Concurrent external edits between verification and OS unlink:** On platforms without kernel mandatory locks across processes, an external app modifying a file in the microseconds between pre-delete `verifySourceMatchesReference` and `unlink()` cannot be prevented by userspace alone.
4. **No hardware-assisted verification in container CI:** Full macOS (`xcodebuild test`, Apple Notary), Windows PyInstaller/`signtool`, and real USB-C / SAF / Files hardware acceptance require physical hosts/devices as documented in [`PHYSICAL_DEVICE_ACCEPTANCE.md`](PHYSICAL_DEVICE_ACCEPTANCE.md).
