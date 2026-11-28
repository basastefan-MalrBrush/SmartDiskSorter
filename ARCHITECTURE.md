# Architecture

## Project structure

```
SmartDiskSorter/
├── smartdisksorter/
│   ├── __main__.py          python -m smartdisksorter  (GUI by default, CLI sub-commands)
│   ├── cli.py               list / analyze / execute
│   ├── config.py            constants, POLICY_VERSION, Settings dataclass
│   ├── models.py            pure dataclasses: DiskInfo, ScannedItem, FileAnalysis, Plan, ...
│   ├── utils.py             sizes, safe names, cancel token
│   ├── logging_setup.py     rotating file log + GUI log sink
│   ├── core/
│   │   ├── disks.py         volume detection (diskutil -plist), safety flags
│   │   ├── store.py         per-disk SQLite inventory + history journal
│   │   ├── hashing.py       xxh3_64 / sha256, file + bundle hashing
│   │   ├── scanner.py       walker: files, atomic bundles, skip rules
│   │   ├── allocator.py     size bands + capacity-aware disk assignment
│   │   ├── structure.py     adaptive folder choice (collapse / reuse / split)
│   │   ├── planner.py       dry-run pipeline -> Plan
│   │   ├── executor.py      verified, ordered, journaled moves
│   │   └── report.py        text summary, CSV / JSON export
│   ├── analysis/
│   │   ├── filetypes.py     knowledge base (extensions, bundles, sidecars, keywords)
│   │   ├── sniff.py         magic-byte detection (+ optional libmagic)
│   │   ├── extractors.py    EXIF, MP4 atoms, audio tags, PDF/Office/ODF, text, mdls
│   │   ├── project.py       project context from folder names
│   │   ├── analyzer.py      FileAnalyzer: combines all of the above
│   │   └── classifier.py    category + folder candidates
│   └── gui/
│       ├── app.py           main window, worker thread, event queue
│       ├── widgets.py       DiskRow, DataTable (sortable Treeview)
│       └── inventory.py     inventory browser
└── tests/                   allocator, analysis, end-to-end (incl. staging deadlock)
```

## Pipeline

```
           ┌──────────── Dry run (Planner) ─────────────────────────────────────────┐
 disks ──► │ scan ─► incremental filter ─► hash+analyze ─► sidecars ─► duplicates   │
           │      ─► classify ─► allocate disks ─► choose folders ─► resolve names  │ ──► Plan ──► GUI review
           └────────────────────────────────────────────────────────────────────────┘
                                                                                          │ confirm
                                                                                          ▼
                     Executor: in-place records ─► same-disk renames ─► cross-disk copies (verified, ordered, staging)
```

The GUI and CLI only build `Settings`, call `Planner.plan()` and, after confirmation, `Executor.execute(plan)`. The core has no GUI dependency, so it can be tested headless.

## Key design decisions

**1. The inventory lives on each disk.** `.disk-sort-meta/inventory.db` travels with the disk. Plug it into another Mac and the incremental state is still there. `disk_id.txt` gives the disk a stable identity even after it is renamed. The folder contains `.metadata_never_index` so Spotlight skips it. SQLite runs with `journal_mode=DELETE` and `synchronous=NORMAL`, which handles unplugged removable media more reliably than WAL.

**2. Three record states.** `analyzed` means the hash and analysis are cached but the file has not been sorted. `placed` means the file was sorted and is skipped while unchanged. `duplicate` means it was parked in ToDelete. Because of this split, a dry run can cache expensive work without hiding files from later dry runs. The skip rule is cheap: same path, size, mtime (ns) and kind, plus the same policy version. **Re-verify hashes** also re-reads and compares the content.

**3. Hashing.** XXH3-64 runs at memory speed, so the disk is the bottleneck. SHA-256 is the fallback. The algorithm name is stored as a prefix in each hash, so hashes from different algorithms are never compared. Bundles get a content hash over the sorted list of relative paths and file hashes.

**4. Real type beats extension.** Magic bytes are checked first. When the content family contradicts the extension (a "JPG" that is a PDF), the real type wins and a warning is shown. Known container overlaps (DOCX/XLSX/EPUB inside ZIP, RAW inside TIFF, HEIC/CR3 inside ISO-BMFF) do not count as mismatches.

**5. Best date.** The date comes from embedded data first (EXIF `DateTimeOriginal`, MP4 `mvhd`, document creation date), then the file name (`IMG_20240512…`), then birth time, then mtime. Spotlight (`mdls`) is a macOS fallback for media without embedded dates.

**6. Atomic units.** Some directories only work as a whole: macOS packages, Git and other code repositories, and editing projects whose project file references media by path (Premiere, Resolve, AE, Ableton, Logic, Lightroom). The scanner detects them by suffix, by marker files, and one level deep in typical project subfolders such as `Show/Premiere/show.prproj` next to `Show/Footage`. Each one becomes a single bundle item. Sidecars are attached to their media file and travel with it under the same new name.

**7. Allocation: stable size bands.**
- *Stable bands.* Bands are computed from all known sizes, including files placed in earlier runs. Otherwise a run with three new files would get arbitrary thresholds.
- *Proportional bands.* Each disk gets a share of bytes proportional to its usable capacity. The threshold between two disks is the geometric mean of the two neighbouring file sizes.
- *Hysteresis.* Files close to a threshold stay where they are, which avoids churn.
- *Capacity accounting.* Space is counted as if every movable unit were lifted off first, so the final state always fits within each disk's reserve. When the preferred disk is full, the nearest band is used instead.
- *Projects.* Files of the same project form one unit, so a project is not split across disks. A project larger than any disk is split, with a warning.

**8. Adaptive structure.** The classifier never returns one fixed path. It returns candidates, ordered from specific to general, e.g. `Photo/2024/Wedding Ana` → `Photo/2024`. The optimizer chooses the most specific candidate that holds enough items or already exists on the target disk, and splits folders that would become too large by month. Items already inside the library keep their folder while it is still valid, which avoids churn between runs.

**9. Execution order and safety.**
- *Order.* Files already in place are marked first, then same-disk renames (instant, no space needed), then cross-disk moves, largest first.
- *Waiting for space.* A cross-disk move waits until its target has room.
- *Deadlocks.* If every remaining move is blocked, the executor parks a file on the staging disk. It picks the file whose source disk most other moves are waiting for, which frees that space.
- *Each copy.* Write to a hidden `.sds-partial-*` name → `fsync` → re-read and hash → compare with the dry-run hash → atomic rename to a name that does not exist → optional backup → re-check the source is unchanged → delete the source. If anything fails, that single move is rolled back.
- *Records.* The inventory and the `history` journal are updated after every move. A crash or a cancel never leaves a file half-moved or untracked.

**10. Threading.** The GUI runs one worker thread at a time. The worker reports through a queue that the Tk loop drains every 100 ms, with progress throttled to about 12 updates per second. SQLite connections are created inside the thread that uses them. Cancellation is checked between files and between 4 MB chunks.

## Extending

- **New file types or keywords:** edit `analysis/filetypes.py`.
- **New folder rules:** edit `Classifier.classify` (return candidates from specific to general) and bump `POLICY_VERSION`.
- **New metadata:** add an extractor in `analysis/extractors.py` and call it from `FileAnalyzer`. Bump `ANALYZER_VERSION` to invalidate cached analyses (hashes are reused).
- **Undo:** the `history` table already records every source/destination pair with hash and size.
