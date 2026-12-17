"""Human-readable and machine-readable reports for plans and executions."""

from __future__ import annotations

import csv
import json
from collections import Counter
from datetime import datetime
from pathlib import Path

from ..models import ActionType, ExecutionResult, Plan
from ..utils import human_size
from .allocator import INFINITY


def _disk_label(mount: Path) -> str:
    return mount.name or str(mount).rstrip("\\/")


def _band(lo: int, hi: int) -> str:
    if hi >= INFINITY and lo == 0:
        return "all sizes"
    if hi >= INFINITY:
        return f">= {human_size(lo)}"
    if lo == 0:
        return f"< {human_size(hi)}"
    if lo >= hi:
        return "(no files)"
    return f"{human_size(lo)} - {human_size(hi)}"


def plan_summary(plan: Plan, max_lines: int = 15) -> str:
    lines: list[str] = []
    when = datetime.fromtimestamp(plan.created_at).strftime("%Y-%m-%d %H:%M")
    lines.append(f"DRY RUN REPORT  ({when}, {plan.duration_s:.1f}s)")
    if plan.cancelled:
        lines.append("!! The dry run was cancelled - nothing can be executed.")
        return "\n".join(lines)
    lines.append("=" * 72)

    counts = Counter(a.action for a in plan.actions)
    cross_bytes = sum(a.size for a in plan.actions_of(ActionType.MOVE_CROSS_DISK))
    lines += [
        f"Moves to another disk : {counts[ActionType.MOVE_CROSS_DISK]:>8,}   ({human_size(cross_bytes)})",
        f"Reorganize on same disk: {counts[ActionType.MOVE_SAME_DISK]:>7,}",
        f"Already in place       : {counts[ActionType.IN_PLACE]:>7,}",
        f"Duplicates -> ToDelete : {counts[ActionType.DUPLICATE]:>7,}   "
        f"({human_size(sum(a.size for a in plan.actions_of(ActionType.DUPLICATE)))})",
        f"Skipped                : {len(plan.skipped):>7,}",
        f"Conflicts              : {len(plan.conflicts):>7,}",
        f"Warnings               : {len(plan.warnings):>7,}",
        "",
        "SPACE PER DISK",
        "-" * 72,
        f"{'Disk':<22}{'Size band':<22}{'Free now':>10}{'In':>9}{'Out':>9}{'Free after':>11}",
    ]
    for disk in plan.disks:
        proj = plan.projections[disk.key]
        band = _band(*plan.bands.get(disk.key, (0, INFINITY)))
        lines.append(
            f"{disk.name[:21]:<22}{band[:21]:<22}{human_size(disk.free):>10}"
            f"{human_size(proj.bytes_in):>9}{human_size(proj.bytes_out):>9}{human_size(proj.free_after):>11}"
        )
    if plan.staging:
        lines.append(f"Staging disk: {plan.staging.name} ({human_size(plan.staging.free)} free)")

    categories = Counter(a.category for a in plan.actions if a.action is not ActionType.DUPLICATE)
    if categories:
        lines += ["", "CATEGORIES", "-" * 72]
        lines += [f"  {cat:<24}{n:>8,}" for cat, n in categories.most_common()]

    folders = Counter(
        f"{_disk_label(a.dst_disk)}:{a.dst_rel.rsplit('/', 1)[0]}"
        for a in plan.actions if a.action in (ActionType.MOVE_CROSS_DISK, ActionType.MOVE_SAME_DISK)
    )
    if folders:
        lines += ["", "PROPOSED FOLDERS (top)", "-" * 72]
        lines += [f"  {n:>6,}  {folder}" for folder, n in folders.most_common(max_lines)]

    skip_reasons = Counter(s.reason for s in plan.skipped)
    if skip_reasons:
        lines += ["", "SKIPPED", "-" * 72]
        lines += [f"  {n:>8,}  {reason}" for reason, n in skip_reasons.most_common()]

    if plan.policy_changed:
        lines += ["", f"Sorting rules changed since the last run on: {', '.join(plan.policy_changed)} "
                      "- already placed files were re-evaluated."]
    for title, entries in (("CONFLICTS", plan.conflicts), ("WARNINGS", plan.warnings)):
        if entries:
            lines += ["", title, "-" * 72]
            lines += [f"  - {e}" for e in entries[:max_lines]]
            if len(entries) > max_lines:
                lines.append(f"  ... and {len(entries) - max_lines:,} more (see Issues tab / export)")
    return "\n".join(lines)


def execution_summary(result: ExecutionResult) -> str:
    lines = [
        "EXECUTION " + ("CANCELLED" if result.cancelled else "COMPLETE") + f"  ({result.duration_s:.1f}s)",
        "=" * 72,
        f"Moves completed          : {result.done:,}",
        f"Inventory updated in place: {result.marked_in_place:,}",
        f"Data moved across disks  : {human_size(result.bytes_moved)}",
        f"Skipped (changed)        : {len(result.skipped_changed):,}",
        f"Needs reconciliation     : {len(result.reconciliation_needed):,}",
        f"Failed                   : {len(result.failed):,}",
    ]
    if result.reconciliation_needed:
        lines += [
            "",
            "RECONCILIATION REQUIRED (verified destination copies preserved!)",
            "-" * 72,
        ] + [f"  - {entry}" for entry in result.reconciliation_needed[:50]]
    if result.failed:
        lines += ["", "FAILURES", "-" * 72] + [f"  - {src}: {err}" for src, err in result.failed[:50]]
    if result.left_on_staging:
        lines += ["", "FILES LEFT ON STAGING DISK (safe, move manually)", "-" * 72]
        lines += [f"  - {p}" for p in result.left_on_staging]
    return "\n".join(lines)


def export_csv(plan: Plan, path: Path) -> None:
    with open(path, "w", newline="", encoding="utf-8") as fh:
        writer = csv.writer(fh)
        writer.writerow(["action", "size_bytes", "category", "source_disk", "source_path",
                         "target_disk", "target_path", "reason", "renamed", "hash", "ref_sha256"])
        for a in plan.actions:
            writer.writerow([a.action.value, a.size, a.category, _disk_label(a.src_disk), a.src_rel,
                             _disk_label(a.dst_disk), a.dst_rel, a.reason, a.renamed_due_to_conflict,
                             a.item.hash, a.item.ref_sha256 or ""])
        for s in plan.skipped:
            writer.writerow(["skipped", s.size, "", _disk_label(s.disk), s.rel_path, "", "", s.reason, "", "", ""])


def export_json(plan: Plan, path: Path) -> None:
    data = {
        "created_at": plan.created_at,
        "disks": [{"name": d.name, "mount": d.key, "total": d.total, "free": d.free,
                   "band": plan.bands.get(d.key)} for d in plan.disks],
        "staging": plan.staging.key if plan.staging else None,
        "actions": [
            {"action": a.action.value, "size": a.size, "category": a.category,
             "src": f"{a.src_disk}/{a.src_rel}", "dst": f"{a.dst_disk}/{a.dst_rel}",
             "ref_sha256": a.item.ref_sha256,
             "reason": a.reason, "renamed": a.renamed_due_to_conflict}
            for a in plan.actions
        ],
        "skipped": [{"path": f"{s.disk}/{s.rel_path}", "reason": s.reason} for s in plan.skipped],
        "conflicts": plan.conflicts,
        "warnings": plan.warnings,
    }
    path.write_text(json.dumps(data, indent=2, default=str), encoding="utf-8")
