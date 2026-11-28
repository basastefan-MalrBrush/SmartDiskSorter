# SmartDiskSorter

Incremental, safe and content-aware file sorting across multiple external disks on macOS (Apple Silicon first, works anywhere Python + Tk run).

SmartDiskSorter looks at all the disks you select **together**, puts the **largest files on the largest disks** and the **smallest files on the smallest disks**, and organizes everything into an adaptive folder structure such as `Video/Projects/Dance Show`, `Photo/2024`, `Documents/Invoices/2025` or `Music/Artist/Album`. It always starts with a **dry run**, never overwrites anything, verifies every cross-disk copy by hash, and remembers what it already processed, so later runs only touch new or changed files.

---

## Features

| Area | What it does |
|---|---|
| Disk detection | Lists every volume in `/Volumes` with name, bus (USB/Thunderbolt), file system, total/used/free space. Blocks read-only volumes, Time Machine disks, network shares and mounted `.dmg` files. |
| Incremental | Per-disk inventory in `<disk>/.disk-sort-meta/inventory.db` (SQLite). Files that are already sorted and unchanged (size + mtime) are skipped without being read. |
| Deep analysis | Real type from magic bytes (built-in signatures, optional libmagic). Detects wrong extensions. EXIF capture date and camera (JPEG/HEIC/RAW), MP4/MOV creation date and duration (pure-Python atom parser), audio tags, PDF/Office/ODF metadata and the first ~96 KB of text, dates in file names, project context from folder names. |
| Smart allocation | Size bands proportional to disk capacity, hysteresis against churn, per-disk free-space reserve, projects kept on one disk. |
| Adaptive folders | Specific folders (project, album, topic) are only created when they are worth it (at least 3 items by default) or already exist. Huge folders are split by month. |
| Keeps things intact | `.app`, `.photoslibrary`, `.fcpbundle`, `.logicx`, Git repositories, Premiere/Resolve/After Effects/Ableton/Lightroom project folders move as **one unit**. Sidecars (`.xmp`, `.aae`, `.thm`, `.lrv`, DJI `.srt`) stay with their photo/video. |
| Safety | Dry run first. Confirmation required. No overwrites; name clashes get `name (2).ext`. Duplicates (same hash) go to `_ToDelete/Duplicates/` on their own disk; nothing is ever deleted permanently. Copy → fsync → hash verify → atomic rename → delete source. Files changed after the dry run are skipped. Symlinks and locked files are never touched. |
| Staging disk | Optional: a temporary disk that breaks space deadlocks (A→B and B→A while both are full) and can keep a verified **backup** copy of every file before its source is removed. |
| Transparency | Report with moves, space per disk, size bands, categories, proposed folders, skips, conflicts and warnings; CSV/JSON/TXT export; inventory browser; journal of every action in the `history` table; rotating log in `~/Library/Logs/SmartDiskSorter/`. |

---

## Installation (macOS, Apple Silicon)

```bash
# 1. Python with Tk support (Homebrew)
brew install python@3.12 python-tk@3.12

# 2. Optional: libmagic for extra file type coverage
brew install libmagic

# 3. Get the code and create a virtual environment
git clone https://github.com/basastefan-MalrBrush/SmartDiskSorter.git
cd SmartDiskSorter
python3.12 -m venv .venv
source .venv/bin/activate

# 4. Dependencies
pip install -r requirements.txt
pip install python-magic          # optional, only if you installed libmagic

# (or install as a package with a `smartdisksorter` command)
pip install -e .
```

**Permissions.** macOS asks the first time an app reads a removable volume. If files show up as "permission denied", open *System Settings → Privacy & Security → Files and Folders* (or *Full Disk Access*) and allow your Terminal / Python.

---

## Usage

### GUI

```bash
python -m smartdisksorter          # or: smartdisksorter
```

1. **Select disks.** Tick the disks you want to sort. Turn on "Show internal volumes" if you need them.
2. **Optional settings:**
   - **Staging disk:** a disk used only as temporary space or backup target. It is not sorted.
   - **Library folder:** where sorted files go on each disk (default `SmartSorted`).
   - **Keep projects together**, **Re-verify hashes (slow)**, **Backup to staging first**, **Remove empty folders**.
3. **Analyze (Dry Run).** Nothing is moved. Review the tabs:
   - *Summary*: counts, space per disk before/after, size band per disk, categories, top folders.
   - *Planned moves*: every action (filterable, sortable): from → to, size, reason.
   - *Skipped*: already processed files, symlinks, locked files, permission problems.
   - *Issues*: name conflicts, type mismatches, space warnings.
   - *Log*: live log.
4. **Export Report** if you want a CSV/JSON/TXT copy.
5. **Execute Sorting.** This only becomes available after a successful dry run, and it is disabled again if you change the selection or options. You must confirm before anything moves.
6. **View Inventory / Open Metadata Folder** to inspect what is stored on each disk.

### Command line

```bash
python -m smartdisksorter list                                   # detected volumes
python -m smartdisksorter analyze /Volumes/Big /Volumes/Small    # dry run
python -m smartdisksorter analyze /Volumes/Big /Volumes/Small --export plan.csv
python -m smartdisksorter execute /Volumes/Big /Volumes/Small --staging /Volumes/Temp --backup
```

`execute` always runs a fresh dry run, prints it and asks you to type `yes`. Use `--yes` only in scripts.

---

## What ends up where (defaults)

```
SmartSorted/
├── Photo/2024/…            Photo/2024/<Project>/…     Photo/Screenshots/2024/…
├── Video/2023/…            Video/Projects/<Project>/… Video/Screen Recordings/…
├── Music/<Artist>/<Album>/…                            Audio/Recordings/2025/…
├── Documents/Invoices/2025/…  Documents/Contracts/…    Documents/PDF/…  Documents/Spreadsheets/…
├── Archives/…   Software/Installers/…   Software/Disk Images/…   Books/…   Fonts/…
├── Code/Projects/<repo>/…  (whole repositories)        Design/…   3D/…   Data/…   Other/<EXT>/…
_ToDelete/Duplicates/<original path>                   (on the disk where the duplicate was)
.disk-sort-meta/inventory.db, policy_version.txt, disk_id.txt
```

Document topics come from keywords in the file name, title and text (English, Slovenian and German keywords included). Examples: invoices/*račun*, contracts/*pogodba*, taxes/*dohodnina*, bank statements/*izpisek*, CV/*življenjepis*, manuals/*navodila*. You can extend them in `smartdisksorter/analysis/filetypes.py`.

---

## Configuration

All tunables live in `smartdisksorter/config.py` (`Settings`): library and ToDelete folder names, free-space reserve (5% / at least 1 GB), hysteresis (±25%), minimum items per specific folder (3), maximum items before a monthly split (400), and more. If you change classification rules, bump `POLICY_VERSION`. Disks sorted with an older policy are then re-evaluated on the next run, using their cached hashes.

---

## Development

```bash
pip install -r requirements-dev.txt
pytest -q          # unit + end-to-end tests on temporary "disks"
ruff check .
```

See [ARCHITECTURE.md](ARCHITECTURE.md) for the design.

## Limitations and notes

- The first run reads every file once to hash it. With xxHash this runs at disk speed, so a full 4 TB HDD can take hours. Later runs are fast.
- Files are moved, not synchronized. Bundles are hashed as a whole, so a large Photos library takes as long as its size requires.
- "Duplicates" means byte-identical content. Similar photos (resized or re-encoded) are not merged.
- Linked media in video projects is kept safe by moving the whole project folder. Media referenced from *outside* that folder is not tracked.
- exFAT/FAT volumes cannot store some macOS metadata (extended attributes, flags). Timestamps are always preserved.
