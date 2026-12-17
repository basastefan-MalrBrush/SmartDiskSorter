"""Command-line interface for SmartDiskSorter (macOS, Windows, and Linux)."""

from __future__ import annotations

import argparse
import logging
import os
import sys
from pathlib import Path

from .config import APP_NAME, APP_VERSION, Settings
from .core.disks import disk_info_for_path, list_volumes
from .core.executor import Executor
from .core.planner import Planner
from .core.report import execution_summary, export_csv, export_json, plan_summary
from .logging_setup import setup_logging
from .models import DiskInfo
from .utils import human_size


def _resolve_disk(spec: str, volumes: list[DiskInfo]) -> DiskInfo:
    norm = spec.rstrip("\\/")
    if sys.platform == "win32" and len(norm) == 2 and norm[1] == ":":
        norm_mount = norm + "\\"
    else:
        norm_mount = spec
    for v in volumes:
        if (
            v.name.lower() == spec.lower()
            or str(v.mount).rstrip("\\/").lower() == norm.lower()
            or str(v.mount).lower() == norm_mount.lower()
        ):
            return v
    path = Path(norm_mount).expanduser()
    if path.is_dir():
        return disk_info_for_path(path)
    raise SystemExit(f"Unknown disk or folder: {spec!r}")


def _add_common_flags(p: argparse.ArgumentParser) -> None:
    p.add_argument("disks", nargs="+", help="Disk names (e.g. 'MyDrive'), drive letters (E:\\), or folder paths")
    p.add_argument("--staging", help="Optional staging / backup disk or folder")
    p.add_argument("--library", default="SmartSorted", help="Root folder created on each disk (default: SmartSorted)")
    p.add_argument("--verify", action="store_true", help="Re-hash already placed files (slower)")
    p.add_argument("--backup", action="store_true", help="Copy originals to staging disk before removing")
    p.add_argument("--keep-empty", action="store_true", help="Do not delete emptied folders after moves")
    p.add_argument("--no-projects", action="store_true", help="Do not keep multi-file project folders together")
    p.add_argument("--export", type=Path, help="Write dry-run report to .csv or .json")


def _settings_from(args: argparse.Namespace) -> Settings:
    return Settings(
        library_root=args.library,
        verify_hashes=args.verify,
        backup_to_staging=args.backup,
        cleanup_empty_dirs=not args.keep_empty,
        keep_projects_together=not args.no_projects,
    )


def _cmd_list(args: argparse.Namespace) -> int:
    vols = list_volumes(include_internal=args.include_internal)
    if not vols:
        print("No mounted volumes detected.")
        return 0
    print(f"{'Name':<22}{'Mount':<20}{'FS':<8}{'Bus':<10}{'Total':>10}{'Used':>10}{'Free':>10}  Status")
    print("-" * 100)
    for d in vols:
        status = "ready" if d.selectable else d.unselectable_reason
        if d.is_internal and d.selectable:
            status = "internal"
        print(
            f"{d.name[:21]:<22}{str(d.mount)[:19]:<20}{d.fs_type[:7]:<8}{(d.bus or '-')[:9]:<10}"
            f"{human_size(d.total):>10}{human_size(d.used):>10}{human_size(d.free):>10}  {status}"
        )
    return 0


def _progress(fraction: float | None, message: str) -> None:
    if fraction is None:
        return
    pct = int(fraction * 100)
    if sys.stderr.isatty():
        print(f"\r[{pct:3d}%] {message:<68}"[:80], end="", file=sys.stderr, flush=True)


def _cmd_analyze_or_execute(args: argparse.Namespace, execute: bool) -> int:
    volumes = list_volumes(include_internal=True)
    disks = [_resolve_disk(s, volumes) for s in args.disks]
    staging = _resolve_disk(args.staging, volumes) if args.staging else None
    for d in disks:
        if not d.selectable:
            raise SystemExit(f"Disk '{d.name}' cannot be sorted ({d.unselectable_reason}).")
    if staging and not staging.selectable:
        raise SystemExit(f"Staging disk '{staging.name}' cannot be used ({staging.unselectable_reason}).")

    settings = _settings_from(args)
    if settings.backup_to_staging and staging is None:
        raise SystemExit("--backup requires --staging <disk>")

    plan = Planner(settings, progress=_progress).plan(disks, staging=staging)
    if sys.stderr.isatty():
        print("", file=sys.stderr)
    print(plan_summary(plan))

    if args.export:
        if args.export.suffix.lower() == ".json":
            export_json(plan, args.export)
        else:
            export_csv(plan, args.export)
        print(f"\nReport exported to {args.export}")

    if not execute:
        return 0
    if not plan.has_work:
        print("\nNothing to move.")
        return 0
    if not args.yes:
        reply = input("\nProceed with the plan above? [y/N]: ").strip().lower()
        if reply not in {"y", "yes"}:
            print("Aborted. No files were changed.")
            return 1

    result = Executor(settings, progress=_progress).execute(plan)
    if sys.stderr.isatty():
        print("", file=sys.stderr)
    print("\n" + execution_summary(result))
    return 0 if not result.failed else 2


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="smartdisksorter",
        description=f"{APP_NAME} v{APP_VERSION} - Cross-platform intelligent multi-disk sorter",
    )
    parser.add_argument("-v", "--verbose", action="store_true", help="Verbose logging to stderr")
    sub = parser.add_subparsers(dest="command")

    p_list = sub.add_parser("list", help="List detected mounted volumes")
    p_list.add_argument("--include-internal", action="store_true", help="Include internal system volumes")

    p_an = sub.add_parser("analyze", help="Run a non-destructive dry run and print report")
    _add_common_flags(p_an)

    p_ex = sub.add_parser("execute", help="Run a dry run, ask for confirmation, and execute moves")
    _add_common_flags(p_ex)
    p_ex.add_argument("-y", "--yes", action="store_true", help="Skip interactive confirmation prompt")

    return parser


def main(argv: list[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    if args.command is None:
        parser.print_help()
        return 0
    log_path = setup_logging(verbose=args.verbose)
    if args.verbose:
        print(f"Logging to {log_path}", file=sys.stderr)
    if args.command == "list":
        return _cmd_list(args)
    if args.command == "analyze":
        return _cmd_analyze_or_execute(args, execute=False)
    if args.command == "execute":
        return _cmd_analyze_or_execute(args, execute=True)
    return 1


__all__ = ["build_parser", "main"]
