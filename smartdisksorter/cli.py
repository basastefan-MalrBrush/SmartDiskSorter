"""Command line interface (handy for scripting, testing and headless use).

Examples::

    python -m smartdisksorter list
    python -m smartdisksorter analyze /Volumes/A /Volumes/B --export plan.csv
    python -m smartdisksorter execute /Volumes/A /Volumes/B --staging /Volumes/T
"""

from __future__ import annotations

import argparse
import sys
from pathlib import Path

from .config import APP_NAME, APP_VERSION, Settings
from .core.disks import disk_info_for_path, list_volumes
from .core.executor import Executor
from .core.planner import Planner
from .core.report import execution_summary, export_csv, export_json, plan_summary
from .logging_setup import setup_logging
from .utils import human_size


def _progress(fraction: float | None, message: str) -> None:
    pct = f"{fraction * 100:5.1f}%" if fraction is not None else "  ... "
    sys.stderr.write(f"\r{pct} {message[:100]:<100}")
    sys.stderr.flush()


def _settings_from(args: argparse.Namespace) -> Settings:
    settings = Settings()
    if args.library_root:
        settings.library_root = args.library_root
    settings.verify_hashes = args.verify_hashes
    settings.backup_to_staging = args.backup
    settings.keep_projects_together = not args.split_projects
    return settings


def _cmd_list(_args: argparse.Namespace) -> int:
    for disk in list_volumes(include_internal=True):
        flags = ", ".join(f for f, on in (
            ("internal", disk.is_internal), ("removable", disk.is_removable),
            ("read-only", not disk.is_writable), ("time machine", disk.is_time_machine),
            ("network", disk.is_network)) if on)
        print(f"{disk.name:<24} {str(disk.mount):<32} {human_size(disk.total):>9} total "
              f"{human_size(disk.free):>9} free  {disk.fs_type or '-':<8} {disk.bus or '-':<10} {flags}")
    return 0


def _run(args: argparse.Namespace, execute: bool) -> int:
    settings = _settings_from(args)
    disks = []
    for raw in args.disks:
        disk = disk_info_for_path(Path(raw).expanduser().resolve())
        if not disk.selectable:
            print(f"Refusing to use {disk.mount}: {disk.unselectable_reason}", file=sys.stderr)
            return 2
        disks.append(disk)
    staging = disk_info_for_path(Path(args.staging).expanduser().resolve()) if args.staging else None

    plan = Planner(settings, _progress).plan(disks, staging)
    sys.stderr.write("\n")
    print(plan_summary(plan, max_lines=args.max_lines))
    if args.export:
        target = Path(args.export)
        (export_json if target.suffix.lower() == ".json" else export_csv)(plan, target)
        print(f"\nReport written to {target}")
    if not execute or plan.cancelled:
        return 0
    if not plan.has_work:
        print("\nNothing to do.")
        return 0
    if not args.yes:
        answer = input("\nExecute this plan? Type 'yes' to continue: ").strip().lower()
        if answer != "yes":
            print("Aborted - nothing was changed.")
            return 1
    result = Executor(settings, _progress).execute(plan)
    sys.stderr.write("\n")
    print(execution_summary(result))
    return 0 if not result.failed else 3


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(prog="smartdisksorter", description=f"{APP_NAME} {APP_VERSION}")
    parser.add_argument("--debug", action="store_true", help="verbose logging")
    sub = parser.add_subparsers(dest="command")
    sub.add_parser("gui", help="start the graphical interface (default)")
    sub.add_parser("list", help="list detected volumes")
    for name, help_text in (("analyze", "dry run only"), ("execute", "dry run, confirm, then sort")):
        p = sub.add_parser(name, help=help_text)
        p.add_argument("disks", nargs="+", help="mount points of the disks to sort")
        p.add_argument("--staging", help="mount point of a temporary staging/backup disk")
        p.add_argument("--backup", action="store_true", help="back up files to staging before moving")
        p.add_argument("--library-root", help="folder name for sorted files (default: SmartSorted)")
        p.add_argument("--verify-hashes", action="store_true", help="re-hash unchanged files")
        p.add_argument("--split-projects", action="store_true", help="allow projects to span disks")
        p.add_argument("--export", help="write the plan to a .csv or .json file")
        p.add_argument("--max-lines", type=int, default=20)
        if name == "execute":
            p.add_argument("--yes", action="store_true", help="do not ask for confirmation")
    return parser


def main(argv: list[str] | None = None) -> int:
    args = build_parser().parse_args(argv)
    import logging

    setup_logging(logging.DEBUG if args.debug else logging.INFO)
    if args.command in (None, "gui"):
        from .gui.app import run_gui

        return run_gui()
    if args.command == "list":
        return _cmd_list(args)
    return _run(args, execute=args.command == "execute")
