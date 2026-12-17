"""Main CustomTkinter desktop GUI for SmartDiskSorter (macOS & Windows)."""

from __future__ import annotations

import ctypes
import logging
import os
import queue
import sys
import threading
import tkinter as tk
from pathlib import Path
from tkinter import filedialog, messagebox
from typing import Any

import customtkinter as ctk

from ..config import APP_NAME, APP_VERSION, Settings
from ..core.disks import list_volumes
from ..core.executor import Executor
from ..core.planner import Planner
from ..core.report import execution_summary, export_csv, export_json, plan_summary
from ..core.store import meta_dir
from ..logging_setup import setup_logging
from ..models import ActionType, DiskInfo, ExecutionResult, Plan
from ..utils import CancelToken, human_size, open_in_file_manager
from .inventory import InventoryWindow
from .widgets import DataTable, DiskRow, mono_font

log = logging.getLogger(__name__)


class _QueueLogHandler(logging.Handler):
    def __init__(self, target_queue: queue.Queue[tuple[str, Any]]) -> None:
        super().__init__()
        self._queue = target_queue

    def emit(self, record: logging.LogRecord) -> None:
        try:
            self._queue.put(("log", self.format(record)))
        except Exception:
            pass


class SmartDiskSorterApp(ctk.CTk):
    def __init__(self, log_path: Path | None = None) -> None:
        super().__init__()
        self.title(f"{APP_NAME} v{APP_VERSION}")
        self.geometry("1160x820")
        self.minsize(920, 660)

        self.log_path = log_path
        self.disks: list[DiskInfo] = []
        self.disk_rows: list[DiskRow] = []
        self.plan: Plan | None = None
        self.busy = False
        self.cancel_token = CancelToken()
        self._events: queue.Queue[tuple[str, Any]] = queue.Queue()

        self._attach_log_handler()
        self._build_ui()
        self.refresh_disks()
        self.after(80, self._poll_events)

    def _attach_log_handler(self) -> None:
        handler = _QueueLogHandler(self._events)
        handler.setFormatter(logging.Formatter("%(asctime)s  %(levelname)-7s  %(message)s", "%H:%M:%S"))
        logging.getLogger().addHandler(handler)

    def _build_ui(self) -> None:
        self.grid_columnconfigure(0, weight=1)
        self.grid_rowconfigure(2, weight=1)

        # Header bar
        header = ctk.CTkFrame(self, fg_color="transparent")
        header.grid(row=0, column=0, sticky="ew", padx=16, pady=(12, 6))
        header.grid_columnconfigure(1, weight=1)

        ctk.CTkLabel(
            header,
            text=APP_NAME,
            font=ctk.CTkFont(size=22, weight="bold"),
        ).grid(row=0, column=0, sticky="w")

        platform_tag = {
            "darwin": "macOS Edition",
            "win32": "Windows Edition",
        }.get(sys.platform, "Desktop Edition")
        ctk.CTkLabel(
            header,
            text=f"v{APP_VERSION} · {platform_tag} · Safe Dry-Run Multi-Disk Organizer",
            text_color=("gray40", "gray70"),
            font=ctk.CTkFont(size=12),
        ).grid(row=0, column=1, sticky="w", padx=(12, 0))

        self.theme_var = tk.StringVar(value="System")
        ctk.CTkOptionMenu(
            header,
            values=["System", "Light", "Dark"],
            variable=self.theme_var,
            width=105,
            command=lambda m: ctk.set_appearance_mode(m),
        ).grid(row=0, column=2, padx=(8, 0))

        # Top workspace: Disk selection (left) + Options & Staging (right)
        top_pane = ctk.CTkFrame(self, fg_color="transparent")
        top_pane.grid(row=1, column=0, sticky="ew", padx=16, pady=4)
        top_pane.grid_columnconfigure(0, weight=3)
        top_pane.grid_columnconfigure(1, weight=2)

        # Disk list card
        disk_card = ctk.CTkFrame(top_pane, corner_radius=10)
        disk_card.grid(row=0, column=0, sticky="nsew", padx=(0, 8))
        disk_card.grid_columnconfigure(0, weight=1)

        d_hdr = ctk.CTkFrame(disk_card, fg_color="transparent")
        d_hdr.grid(row=0, column=0, sticky="ew", padx=12, pady=(10, 4))
        d_hdr.grid_columnconfigure(0, weight=1)

        ctk.CTkLabel(d_hdr, text="Connected Disks", font=ctk.CTkFont(size=15, weight="bold")).grid(
            row=0, column=0, sticky="w"
        )
        self.include_internal_var = tk.BooleanVar(value=False)
        ctk.CTkCheckBox(
            d_hdr,
            text="Show internal disks",
            variable=self.include_internal_var,
            command=self.refresh_disks,
            font=ctk.CTkFont(size=12),
        ).grid(row=0, column=1, padx=(8, 8))
        self.refresh_btn = ctk.CTkButton(d_hdr, text="Refresh", width=85, command=self.refresh_disks)
        self.refresh_btn.grid(row=0, column=2)

        self.disk_scroll = ctk.CTkScrollableFrame(disk_card, height=190, corner_radius=8)
        self.disk_scroll.grid(row=1, column=0, sticky="nsew", padx=10, pady=(2, 10))
        self.disk_scroll.grid_columnconfigure(0, weight=1)

        # Options card
        opt_card = ctk.CTkFrame(top_pane, corner_radius=10)
        opt_card.grid(row=0, column=1, sticky="nsew", padx=(8, 0))
        opt_card.grid_columnconfigure(1, weight=1)

        ctk.CTkLabel(opt_card, text="Sorting Policy & Safety", font=ctk.CTkFont(size=15, weight="bold")).grid(
            row=0, column=0, columnspan=2, sticky="w", padx=12, pady=(10, 6)
        )

        ctk.CTkLabel(opt_card, text="Staging / Backup Disk:").grid(row=1, column=0, sticky="w", padx=(12, 6), pady=4)
        self.staging_var = tk.StringVar(value="None")
        self.staging_menu = ctk.CTkOptionMenu(
            opt_card, values=["None"], variable=self.staging_var, command=lambda _: self._invalidate_plan()
        )
        self.staging_menu.grid(row=1, column=1, sticky="ew", padx=(0, 12), pady=4)

        ctk.CTkLabel(opt_card, text="Library Root Folder:").grid(row=2, column=0, sticky="w", padx=(12, 6), pady=4)
        self.library_var = tk.StringVar(value="SmartSorted")
        lib_entry = ctk.CTkEntry(opt_card, textvariable=self.library_var)
        lib_entry.grid(row=2, column=1, sticky="ew", padx=(0, 12), pady=4)
        lib_entry.bind("<KeyRelease>", lambda _: self._invalidate_plan())

        self.keep_projects_var = tk.BooleanVar(value=True)
        self.backup_var = tk.BooleanVar(value=False)
        self.verify_var = tk.BooleanVar(value=False)
        self.cleanup_var = tk.BooleanVar(value=True)

        toggles = ctk.CTkFrame(opt_card, fg_color="transparent")
        toggles.grid(row=3, column=0, columnspan=2, sticky="ew", padx=12, pady=(6, 10))
        toggles.grid_columnconfigure((0, 1), weight=1)

        ctk.CTkCheckBox(
            toggles, text="Keep projects together", variable=self.keep_projects_var, command=self._invalidate_plan
        ).grid(row=0, column=0, sticky="w", pady=3)
        ctk.CTkCheckBox(
            toggles, text="Verify hashes (slower)", variable=self.verify_var, command=self._invalidate_plan
        ).grid(row=0, column=1, sticky="w", pady=3)
        ctk.CTkCheckBox(
            toggles, text="Backup originals to staging", variable=self.backup_var, command=self._invalidate_plan
        ).grid(row=1, column=0, sticky="w", pady=3)
        ctk.CTkCheckBox(
            toggles, text="Remove emptied folders", variable=self.cleanup_var, command=self._invalidate_plan
        ).grid(row=1, column=1, sticky="w", pady=3)

        # Report Tabs
        self.tabs = ctk.CTkTabview(self, corner_radius=10)
        self.tabs.grid(row=2, column=0, sticky="nsew", padx=16, pady=(6, 6))
        for name in ("Summary", "Planned Moves", "Skipped", "Conflicts & Warnings", "Log"):
            self.tabs.add(name)

        self.summary_box = ctk.CTkTextbox(self.tabs.tab("Summary"), font=ctk.CTkFont(family=mono_font(12)[0], size=12))
        self.summary_box.pack(fill="both", expand=True, padx=6, pady=6)
        self._set_text(
            self.summary_box,
            "1. Select the disks you want to sort above.\n"
            "2. Click 'Analyze (Dry Run)' to inspect all proposed moves, space changes, and duplicates.\n"
            "3. Review the tabs, then click 'Execute Sorting' to move files safely with hash verification.\n",
        )

        self.plan_table = DataTable(
            self.tabs.tab("Planned Moves"),
            [
                ("action", "Action", 145),
                ("size", "Size", 90),
                ("category", "Category", 110),
                ("src", "Source", 290),
                ("dst", "Target", 290),
                ("reason", "Reason", 180),
            ],
        )
        self.plan_table.pack(fill="both", expand=True, padx=6, pady=6)

        self.skipped_table = DataTable(
            self.tabs.tab("Skipped"),
            [
                ("disk", "Disk", 130),
                ("size", "Size", 90),
                ("path", "Path", 460),
                ("reason", "Reason", 280),
            ],
        )
        self.skipped_table.pack(fill="both", expand=True, padx=6, pady=6)

        self.issues_box = ctk.CTkTextbox(
            self.tabs.tab("Conflicts & Warnings"), font=ctk.CTkFont(family=mono_font(12)[0], size=12)
        )
        self.issues_box.pack(fill="both", expand=True, padx=6, pady=6)

        self.log_box = ctk.CTkTextbox(self.tabs.tab("Log"), font=ctk.CTkFont(family=mono_font(11)[0], size=11))
        self.log_box.pack(fill="both", expand=True, padx=6, pady=6)
        if self.log_path:
            self._append_log(f"Log file: {self.log_path}")

        # Bottom Action & Progress Bar
        bottom = ctk.CTkFrame(self, corner_radius=10)
        bottom.grid(row=3, column=0, sticky="ew", padx=16, pady=(4, 14))
        bottom.grid_columnconfigure(3, weight=1)

        self.analyze_btn = ctk.CTkButton(
            bottom,
            text="Analyze (Dry Run)",
            height=38,
            width=160,
            font=ctk.CTkFont(size=13, weight="bold"),
            command=self.start_dry_run,
        )
        self.analyze_btn.grid(row=0, column=0, padx=(12, 6), pady=10)

        self.execute_btn = ctk.CTkButton(
            bottom,
            text="Execute Sorting",
            height=38,
            width=160,
            fg_color=("#1D7A4C", "#1E8753"),
            hover_color=("#16613C", "#16683F"),
            state="disabled",
            font=ctk.CTkFont(size=13, weight="bold"),
            command=self.start_execute,
        )
        self.execute_btn.grid(row=0, column=1, padx=6, pady=10)

        self.cancel_btn = ctk.CTkButton(
            bottom,
            text="Cancel",
            width=85,
            fg_color="gray45",
            state="disabled",
            command=self._cancel,
        )
        self.cancel_btn.grid(row=0, column=2, padx=6, pady=10)

        prog_frame = ctk.CTkFrame(bottom, fg_color="transparent")
        prog_frame.grid(row=0, column=3, sticky="ew", padx=10, pady=8)
        prog_frame.grid_columnconfigure(0, weight=1)
        self.status_lbl = ctk.CTkLabel(prog_frame, text="Ready", anchor="w", font=ctk.CTkFont(size=12))
        self.status_lbl.grid(row=0, column=0, sticky="ew")
        self.progress_bar = ctk.CTkProgressBar(prog_frame)
        self.progress_bar.set(0)
        self.progress_bar.grid(row=1, column=0, sticky="ew", pady=(4, 0))

        self.meta_btn = ctk.CTkButton(bottom, text="Open Metadata", width=120, command=self._open_metadata_folder)
        self.meta_btn.grid(row=0, column=4, padx=4, pady=10)

        self.inv_btn = ctk.CTkButton(bottom, text="View Inventory", width=120, command=self._open_inventory)
        self.inv_btn.grid(row=0, column=5, padx=4, pady=10)

        self.export_btn = ctk.CTkButton(
            bottom, text="Export Report", width=115, state="disabled", command=self._export_report
        )
        self.export_btn.grid(row=0, column=6, padx=(4, 12), pady=10)

    def refresh_disks(self) -> None:
        if self.busy:
            return
        prev = {r.disk.key: r.selected for r in self.disk_rows}
        for row in self.disk_rows:
            row.destroy()
        self.disk_rows.clear()

        self.disks = list_volumes(include_internal=self.include_internal_var.get())
        if not self.disks:
            lbl = ctk.CTkLabel(
                self.disk_scroll,
                text="No external disks detected. Connect a USB / Thunderbolt drive or enable 'Show internal disks'.",
                text_color=("gray40", "gray70"),
            )
            lbl.grid(row=0, column=0, padx=12, pady=24)
            self.disk_rows = []
            self._invalidate_plan()
            return

        # Clear any placeholder label widgets
        for w in self.disk_scroll.winfo_children():
            w.destroy()

        for idx, disk in enumerate(self.disks):
            checked = prev.get(disk.key, not disk.is_internal)
            row = DiskRow(self.disk_scroll, disk, checked=checked, on_toggle=self._invalidate_plan)
            row.grid(row=idx, column=0, sticky="ew", padx=4, pady=4)
            self.disk_rows.append(row)

        staging_choices = ["None"] + [f"{d.name} ({d.mount})" for d in self.disks if d.selectable]
        self.staging_menu.configure(values=staging_choices)
        if self.staging_var.get() not in staging_choices:
            self.staging_var.set("None")
        self._invalidate_plan()

    def _selected_disks(self) -> list[DiskInfo]:
        return [r.disk for r in self.disk_rows if r.selected]

    def _selected_staging(self) -> DiskInfo | None:
        choice = self.staging_var.get()
        if choice == "None":
            return None
        for d in self.disks:
            if f"{d.name} ({d.mount})" == choice:
                return d
        return None

    def _build_settings(self) -> Settings:
        lib = self.library_var.get().strip() or "SmartSorted"
        return Settings(
            library_root=lib,
            verify_hashes=self.verify_var.get(),
            backup_to_staging=self.backup_var.get(),
            cleanup_empty_dirs=self.cleanup_var.get(),
            keep_projects_together=self.keep_projects_var.get(),
        )

    def _invalidate_plan(self) -> None:
        self.plan = None
        self.execute_btn.configure(state="disabled")
        self.export_btn.configure(state="disabled")

    def _set_busy(self, busy: bool) -> None:
        self.busy = busy
        state = "disabled" if busy else "normal"
        self.analyze_btn.configure(state=state)
        self.refresh_btn.configure(state=state)
        self.cancel_btn.configure(state="normal" if busy else "disabled")
        if busy:
            self.execute_btn.configure(state="disabled")

    def _cancel(self) -> None:
        self.cancel_token.cancel()
        self.status_lbl.configure(text="Cancelling...")

    def start_dry_run(self) -> None:
        selected = self._selected_disks()
        staging = self._selected_staging()
        if not selected:
            messagebox.showwarning("No disks selected", "Select at least one writable disk to analyze.")
            return
        if staging and all(d.key == staging.key for d in selected):
            messagebox.showwarning("Invalid selection", "The staging disk cannot be the only disk selected.")
            return
        settings = self._build_settings()
        if settings.backup_to_staging and staging is None:
            messagebox.showwarning("Staging required", "'Backup originals to staging' requires selecting a staging disk.")
            return

        self.cancel_token.reset()
        self._invalidate_plan()
        self._set_busy(True)
        self.progress_bar.set(0)
        self.status_lbl.configure(text="Starting dry run...")

        def worker() -> None:
            try:
                plan = Planner(
                    settings,
                    progress=lambda f, m: self._events.put(("progress", (f, m))),
                    cancel=self.cancel_token,
                ).plan(selected, staging=staging)
                self._events.put(("plan_done", plan))
            except Exception as exc:
                log.exception("Dry run failed")
                self._events.put(("error", f"Dry run failed: {exc}"))

        threading.Thread(target=worker, daemon=True).start()

    def start_execute(self) -> None:
        if self.plan is None or self.plan.cancelled:
            return
        cross = self.plan.actions_of(ActionType.MOVE_CROSS_DISK)
        local = self.plan.actions_of(ActionType.MOVE_SAME_DISK)
        dupes = self.plan.actions_of(ActionType.DUPLICATE)
        cross_bytes = sum(a.size for a in cross)
        msg = (
            f"Ready to execute the reviewed dry run?\n\n"
            f"• Move across disks: {len(cross):,} ({human_size(cross_bytes)})\n"
            f"• Reorganize on same disk: {len(local):,}\n"
            f"• Duplicates -> _ToDelete: {len(dupes):,}\n\n"
            "Every cross-disk copy is verified by content hash before the original is removed."
        )
        if not messagebox.askyesno("Confirm Execution", msg):
            return

        settings = self._build_settings()
        plan = self.plan
        self.cancel_token.reset()
        self._set_busy(True)
        self.progress_bar.set(0)
        self.status_lbl.configure(text="Executing plan...")

        def worker() -> None:
            try:
                result = Executor(
                    settings,
                    progress=lambda f, m: self._events.put(("progress", (f, m))),
                    cancel=self.cancel_token,
                ).execute(plan)
                self._events.put(("exec_done", result))
            except Exception as exc:
                log.exception("Execution failed")
                self._events.put(("error", f"Execution failed: {exc}"))

        threading.Thread(target=worker, daemon=True).start()

    def _poll_events(self) -> None:
        while True:
            try:
                kind, payload = self._events.get_nowait()
            except queue.Empty:
                break
            if kind == "log":
                self._append_log(payload)
            elif kind == "progress":
                frac, msg = payload
                if frac is not None:
                    self.progress_bar.set(max(0.0, min(1.0, frac)))
                self.status_lbl.configure(text=msg)
            elif kind == "plan_done":
                self._on_plan_done(payload)
            elif kind == "exec_done":
                self._on_exec_done(payload)
            elif kind == "error":
                self._set_busy(False)
                self.status_lbl.configure(text="Error")
                messagebox.showerror("SmartDiskSorter", str(payload))
        self.after(80, self._poll_events)

    def _on_plan_done(self, plan: Plan) -> None:
        self._set_busy(False)
        self.plan = plan
        self._set_text(self.summary_box, plan_summary(plan, max_lines=30))

        action_rows = []
        for a in plan.actions[:8000]:
            action_rows.append((
                a.action.label,
                human_size(a.size),
                a.category,
                f"{a.src_disk.name or a.src_disk}:{a.src_rel}",
                f"{a.dst_disk.name or a.dst_disk}:{a.dst_rel}",
                a.reason,
            ))
        self.plan_table.set_rows(action_rows)

        skip_rows = [
            (s.disk.name or str(s.disk), human_size(s.size), s.rel_path, s.reason)
            for s in plan.skipped[:8000]
        ]
        self.skipped_table.set_rows(skip_rows)

        issues_lines = []
        if plan.conflicts:
            issues_lines.append("CONFLICTS\n" + "-" * 60)
            issues_lines.extend(f"• {c}" for c in plan.conflicts)
            issues_lines.append("")
        if plan.warnings:
            issues_lines.append("WARNINGS\n" + "-" * 60)
            issues_lines.extend(f"• {w}" for w in plan.warnings)
        if not issues_lines:
            issues_lines.append("No conflicts or warnings detected.")
        self._set_text(self.issues_box, "\n".join(issues_lines))

        self.progress_bar.set(1.0 if not plan.cancelled else 0.0)
        self.status_lbl.configure(text="Dry run cancelled" if plan.cancelled else "Dry run complete")
        self.export_btn.configure(state="normal" if not plan.cancelled else "disabled")
        can_exec = (not plan.cancelled) and plan.has_work
        self.execute_btn.configure(state="normal" if can_exec else "disabled")

    def _on_exec_done(self, result: ExecutionResult) -> None:
        self._set_busy(False)
        self.plan = None
        self.execute_btn.configure(state="disabled")
        self.progress_bar.set(1.0 if not result.cancelled else 0.0)
        self.status_lbl.configure(text="Cancelled" if result.cancelled else "Sorting complete")
        summary = execution_summary(result)
        self._set_text(self.summary_box, summary)
        self.tabs.set("Summary")
        self.refresh_disks()
        messagebox.showinfo("Sorting Complete" if not result.cancelled else "Sorting Cancelled", summary)

    def _open_metadata_folder(self) -> None:
        selected = self._selected_disks() or [d for d in self.disks if d.selectable]
        if not selected:
            messagebox.showinfo("No disk", "Select or connect a disk first.")
            return
        mdir = meta_dir(selected[0].mount)
        open_in_file_manager(mdir if mdir.exists() else selected[0].mount)

    def _open_inventory(self) -> None:
        selected = self._selected_disks() or self.disks
        if not selected:
            messagebox.showinfo("No disk", "No disks available to inspect.")
            return
        InventoryWindow(self, selected)

    def _export_report(self) -> None:
        if self.plan is None:
            return
        path = filedialog.asksaveasfilename(
            title="Export Dry-Run Report",
            defaultextension=".csv",
            filetypes=[("CSV Report", "*.csv"), ("JSON Report", "*.json")],
        )
        if not path:
            return
        out = Path(path)
        if out.suffix.lower() == ".json":
            export_json(self.plan, out)
        else:
            export_csv(self.plan, out)
        messagebox.showinfo("Exported", f"Report written to:\n{out}")

    @staticmethod
    def _set_text(widget: ctk.CTkTextbox, text: str) -> None:
        widget.configure(state="normal")
        widget.delete("1.0", "end")
        widget.insert("1.0", text)
        widget.configure(state="disabled")

    def _append_log(self, line: str) -> None:
        self.log_box.configure(state="normal")
        self.log_box.insert("end", line + "\n")
        self.log_box.see("end")
        self.log_box.configure(state="disabled")


def _enable_windows_dpi_awareness() -> None:
    if sys.platform == "win32":
        try:
            ctypes.windll.shcore.SetProcessDpiAwareness(1)  # type: ignore[attr-defined]
        except Exception:
            pass


def run_gui() -> int:
    _enable_windows_dpi_awareness()
    log_path = setup_logging()
    ctk.set_appearance_mode("System")
    ctk.set_default_color_theme("blue")
    app = SmartDiskSorterApp(log_path=log_path)
    app.mainloop()
    return 0
