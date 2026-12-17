# SmartDiskSorter Desktop Architecture

## Module Layout

```
desktop/
├── pyproject.toml
├── requirements.txt
├── requirements-dev.txt
├── packaging/
│   ├── SmartDiskSorter.spec       # Cross-platform PyInstaller spec (.app / .exe)
│   ├── build_macos.sh             # macOS Apple Silicon build + .dmg script
│   ├── build_windows.ps1          # Windows PowerShell build script
│   └── build_windows.bat          # Windows CMD build script
├── smartdisksorter/
│   ├── __main__.py                # Entrypoint (freeze_support + GUI/CLI router)
│   ├── cli.py                     # Argparse CLI (list, analyze, execute)
│   ├── config.py                  # Settings, POLICY_VERSION, OS-specific log paths
│   ├── logging_setup.py           # Rotating file + console logging
│   ├── models.py                  # Plain dataclasses (DiskInfo, Plan, PlannedAction, ...)
│   ├── utils.py                   # Path sanitization, Windows reserved names, Finder/Explorer opener
│   ├── core/
│   │   ├── disks.py               # macOS diskutil, Windows Win32+CIM, Linux /proc/mounts
│   │   ├── store.py               # Per-disk SQLite inventory + history journal
│   │   ├── hashing.py             # xxHash3-64 / SHA-256 streaming & bundle hashing
│   │   ├── scanner.py             # Pruned walker, OS lock/system filtering, bundle detection
│   │   ├── allocator.py           # Dynamic size bands + ±25% hysteresis fit
│   │   ├── structure.py           # Adaptive folder optimizer + monthly splitting
│   │   ├── planner.py             # Orchestrates Dry Run end-to-end
│   │   ├── executor.py            # Verified atomic moves, staging deadlock breaker & backup
│   │   └── report.py              # Text summary, CSV & JSON exports
│   ├── analysis/
│   │   ├── filetypes.py           # Extension tables, sidecars, project markers
│   │   ├── sniff.py               # Pure-Python magic bytes + optional libmagic
│   │   ├── extractors.py          # EXIF/HEIC, MP4 atoms, audio, PDF, Office/ODF, Spotlight
│   │   ├── project.py             # Folder hierarchy project inference
│   │   ├── analyzer.py            # Deep analysis facade + topic detection
│   │   └── classifier.py          # Multi-candidate folder hierarchy generation
│   └── gui/
│       ├── app.py                 # Main CustomTkinter window + background worker thread
│       ├── inventory.py           # Per-disk SQLite inventory browser dialog
│       └── widgets.py             # DiskRow, sortable DataTable, OS monospace font helper
└── tests/
    ├── test_allocator.py
    ├── test_analysis.py
    ├── test_disks.py
    └── test_end_to_end.py
```

## Key Architectural Decisions

1. **Per-Disk Self-Contained Inventory**: Every managed drive keeps `.disk-sort-meta/inventory.db` so disks remain portable between macOS and Windows workstations without losing state or re-hashing unchanged files.
2. **Proportional Banding with Hysteresis**: Items are distributed across selected drives so larger files gravitate toward larger drives while respecting a `±25%` hysteresis band to avoid needless cross-disk churn when capacity fluctuates slightly.
3. **Dry-Run Immutability & Verify-Before-Delete**: Execution validates source size, `mtime_ns`, and content hash before copying, writes `.sds-partial-*` on target, `fsync`s, verifies target hash, optionally writes a backup copy to staging, renames atomically, and only then removes the source.
4. **Cross-Platform Packaging**: Pure-Python fallbacks guarantee core functionality without native system toolchains, while PyInstaller bundles CustomTkinter themes, dependencies, and optional native magic libraries into standalone macOS `.app` and Windows `.exe` distributions.
