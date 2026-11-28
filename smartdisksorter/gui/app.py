"""Main window (CustomTkinter).

Threading model: all long-running work (planning, executing) happens in a
single background thread. The worker never touches widgets; it posts
messages into a :class:`queue.Queue` that the Tk main loop drains every
100 ms. Cancellation is cooperative via :class:`CancelToken`.
"""

from __future__ import annotations

import copy
import logging
import queue
import threading
import time
import tkinter as tk
import traceback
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
from ..logging_setup import CallbackHandler, setup_logging
from ..models import ActionType, DiskInfo, ExecutionResult, Plan
from ..utils import CancelToken, human_size, open_in_finder
from .inventory import InventoryWindow
from .widgets import MONO_FONT, DataTable, DiskRow, style_treeview

log = logging.getLogger(__name__)

MAX_TABLE_ROWS = 20_000
_FILTERS = {
    "All actions": None,
    "Move to other disk": ActionType.MOVE_CROSS_DISK,
    "Reorganize on disk": ActionType.MOVE_SAME_DISK,
    "Duplicates": ActionType.DUPLICATE,
    "Already in place": ActionType.IN_PLACE,
}


class SmartDiskSorterApp(ctk.CTk):
    def __init__(self) -> None:
        super().__init__()
        self.title(f"{APP_NAME} {APP_VERSION}")
        self.geometry("1280x860")
        self.minsize(1000, 700)

        self.settings = Settings()
        self.events: queue.Queue[tuple[Any, ...]] = queue.Queue()
        self.cancel = CancelToken()
        self.worker: threading.Thread | None = None
        self.disks: list[DiskInfo] = []
        self.rows: list[DiskRow] = []
        self.plan: Plan | None = None
        self.plan_signature: tuple | None = None
        self._last_progress = 0.0

        self._log_handler = CallbackHandler(lambda line: self.events.put(("log", line)))
        logging.getLogger().addHandler(self._log_handler)

        self._build()
        style_treeview(self)
        self.refresh_disks()
        self.after(100, self._drain_events)
        self.protocol("WM_DELETE_WINDOW", self._on_close)

    # ================================================================ layout
    def _build(self) -> None:
        self.grid_columnconfigure(0, weight=1)
        self.grid_rowconfigure(4, weight=1)

        header = ctk.CTkFrame(self, fg_color="transparent")
        header.grid(row=0, column=0, sticky="ew", padx=16, pady=(14, 4))
        header.grid_columnconfigure(1, weight=1)
        ctk.CTkLabel(header, text=APP_NAME, font=ctk.CTkFont(size=22, weight="bold")).grid(
            row=0, column=0, sticky="w")
        ctk.CTkLabel(header, text="Incremental, safe sorting across your external disks",
                     text_color=("gray35", "gray65")).grid(row=1, column=0, sticky="w")
        self.appearance = ctk.CTkSegmentedButton(header, values=["System", "Light", "Dark"],
                                                 command=self._set_appearance)
        self.appearance.set("System")
        self.appearance.grid(row=0, column=2, rowspan=2, padx=(8, 0))
        ctk.CTkButton(header, text="Refresh disks", width=120, command=self.refresh_disks).grid(
            row=0, column=3, rowspan=2, padx=(8, 0))

        # Disk list
        disk_box = ctk.CTkFrame(self)
        disk_box.grid(row=1, column=0, sticky="ew", padx=16, pady=6)
        disk_box.grid_columnconfigure(0, weight=1)
        ctk.CTkLabel(disk_box, text="Disks to include", font=ctk.CTkFont(size=14, weight="bold")).grid(
            row=0, column=0, sticky="w", padx=12, pady=(8, 0))
        self.show_internal = tk.BooleanVar(value=False)
        ctk.CTkSwitch(disk_box, text="Show internal volumes", variable=self.show_internal,
                      command=self.refresh_disks).grid(row=0, column=1, padx=12, pady=(8, 0))
        self.disk_list = ctk.CTkScrollableFrame(disk_box, height=170, fg_color="transparent")
        self.disk_list.grid(row=1, column=0, columnspan=2, sticky="ew", padx=6, pady=6)
        self.disk_list.grid_columnconfigure(0, weight=1)

        # Options
        opts = ctk.CTkFrame(self)
        opts.grid(row=2, column=0, sticky="ew", padx=16, pady=6)
        ctk.CTkLabel(opts, text="Staging disk:").grid(row=0, column=0, padx=(12, 4), pady=8)
        self.staging_var = tk.StringVar(value="None")
        self.staging_menu = ctk.CTkOptionMenu(opts, values=["None"], variable=self.staging_var,
                                              command=lambda _v: self._on_selection_change(), width=180)
        self.staging_menu.grid(row=0, column=1, padx=4)
        ctk.CTkLabel(opts, text="Library folder:").grid(row=0, column=2, padx=(16, 4))
        self.library_var = tk.StringVar(value=self.settings.library_root)
        lib_entry = ctk.CTkEntry(opts, textvariable=self.library_var, width=140)
        lib_entry.grid(row=0, column=3, padx=4)
        self.library_var.trace_add("write", lambda *_: self._on_selection_change())

        self.opt_projects = tk.BooleanVar(value=self.settings.keep_projects_together)
        self.opt_verify = tk.BooleanVar(value=self.settings.verify_hashes)
        self.opt_backup = tk.BooleanVar(value=self.settings.backup_to_staging)
        self.opt_cleanup = tk.BooleanVar(value=self.settings.cleanup_empty_dirs)
        for col, (text, var) in enumerate((
            ("Keep projects together", self.opt_projects),
            ("Re-verify hashes (slow)", self.opt_verify),
            ("Backup to staging first", self.opt_backup),
            ("Remove empty folders", self.opt_cleanup),
        ), start=4):
            ctk.CTkCheckBox(opts, text=text, variable=var, command=self._on_selection_change).grid(
                row=0, column=col, padx=8)

        # Action bar
        bar = ctk.CTkFrame(self, fg_color="transparent")
        bar.grid(row=3, column=0, sticky="ew", padx=16, pady=6)
        self.btn_analyze = ctk.CTkButton(bar, text="Analyze (Dry Run)", width=170, height=36,
                                         command=self.start_analysis)
        self.btn_analyze.pack(side="left")
        self.btn_execute = ctk.CTkButton(bar, text="Execute Sorting", width=170, height=36,
                                         fg_color="#2e7d32", hover_color="#1b5e20",
                                         state="disabled", command=self.start_execution)
        self.btn_execute.pack(side="left", padx=8)
        self.btn_cancel = ctk.CTkButton(bar, text="Cancel", width=90, height=36, state="disabled",
                                        fg_color="#b71c1c", hover_color="#7f0000", command=self.cancel_work)
        self.btn_cancel.pack(side="left")
        ctk.CTkButton(bar, text="View Inventory", width=130, height=36,
                      command=self.open_inventory).pack(side="right")
        ctk.CTkButton(bar, text="Open Metadata Folder", width=170, height=36,
                      command=self.open_meta).pack(side="right", padx=8)
        self.btn_export = ctk.CTkButton(bar, text="Export Report", width=130, height=36,
                                        state="disabled", command=self.export_report)
        self.btn_export.pack(side="right")

        # Tabs
        self.tabs = ctk.CTkTabview(self)
        self.tabs.grid(row=4, column=0, sticky="nsew", padx=16, pady=(0, 6))
        for name in ("Summary", "Planned moves", "Skipped", "Issues", "Log"):
            self.tabs.add(name)
        self.summary = self._textbox(self.tabs.tab("Summary"))
        self.summary.insert("end", "Select one or more disks and click 'Analyze (Dry Run)'.\n\n"
                                   "Nothing is moved until you review the plan and confirm it.")
        self.summary.configure(state="disabled")

        moves_tab = self.tabs.tab("Planned moves")
        filt = ctk.CTkFrame(moves_tab, fg_color="transparent")
        filt.pack(fill="x")
        self.filter_var = tk.StringVar(value="All actions")
        ctk.CTkOptionMenu(filt, values=list(_FILTERS), variable=self.filter_var,
                          command=lambda _v: self._fill_moves()).pack(side="left", pady=(0, 6))
        self.moves_info = ctk.CTkLabel(filt, text="")
        self.moves_info.pack(side="left", padx=12)
        self.moves = DataTable(moves_tab, [
            ("action", "Action", 150), ("size", "Size", 80), ("category", "Category", 100),
            ("src", "From", 360), ("dst", "To", 420), ("reason", "Reason", 240),
        ])
        self.moves.pack(fill="both", expand=True)

        self.skipped = DataTable(self.tabs.tab("Skipped"), [
            ("path", "Path", 600), ("size", "Size", 90), ("reason", "Reason", 360)])
        self.skipped.pack(fill="both", expand=True)
        self.issues = self._textbox(self.tabs.tab("Issues"))
        self.log_box = self._textbox(self.tabs.tab("Log"))

        # Status bar
        status = ctk.CTkFrame(self, fg_color="transparent")
        status.grid(row=5, column=0, sticky="ew", padx=16, pady=(0, 12))
        status.grid_columnconfigure(1, weight=1)
        self.progress = ctk.CTkProgressBar(status, width=320)
        self.progress.set(0)
        self.progress.grid(row=0, column=0, padx=(0, 12))
        self.status = ctk.CTkLabel(status, text="Ready", anchor="w")
        self.status.grid(row=0, column=1, sticky="ew")

    @staticmethod
    def _textbox(parent: tk.Misc) -> ctk.CTkTextbox:
        box = ctk.CTkTextbox(parent, font=MONO_FONT, wrap="none")
        box.pack(fill="both", expand=True)
        return box

    @staticmethod
    def _set_text(box: ctk.CTkTextbox, text: str) -> None:
        box.configure(state="normal")
        box.delete("1.0", "end")
        box.insert("end", text)
        box.configure(state="disabled")

    def _set_appearance(self, mode: str) -> None:
        ctk.set_appearance_mode(mode)
        self.after(50, lambda: style_treeview(self))

    # ================================================================= disks
    def refresh_disks(self) -> None:
        if self._busy():
            return
        previously = {r.disk.key for r in self.rows if r.selected}
        for row in self.rows:
            row.destroy()
        self.rows.clear()
        try:
            self.disks = list_volumes(include_internal=self.show_internal.get())
        except Exception as exc:  # noqa: BLE001
            log.exception("Disk detection failed")
            messagebox.showerror(APP_NAME, f"Could not detect disks:\n{exc}")
            self.disks = []
        if not self.disks:
            ctk.CTkLabel(self.disk_list, text="No external disks found. Connect a disk and click "
                                              "'Refresh disks'.").grid(row=0, column=0, pady=20)
        for index, disk in enumerate(self.disks):
            row = DiskRow(self.disk_list, disk, self._on_selection_change)
            row.grid(row=index, column=0, sticky="ew", padx=4, pady=3)
            if disk.key in previously:
                row.var.set(True)
            self.rows.append(row)
        staging_values = ["None"] + [d.name for d in self.disks if d.selectable]
        self.staging_menu.configure(values=staging_values)
        if self.staging_var.get() not in staging_values:
            self.staging_var.set("None")
        self._on_selection_change()
        self.status.configure(text=f"{len(self.disks)} volume(s) detected")

    def _staging_disk(self) -> DiskInfo | None:
        name = self.staging_var.get()
        return next((d for d in self.disks if d.name == name), None) if name != "None" else None

    def _selected_disks(self) -> list[DiskInfo]:
        return [r.disk for r in self.rows if r.selected]

    def _current_settings(self) -> Settings:
        settings = copy.deepcopy(self.settings)
        settings.library_root = self.library_var.get().strip() or "SmartSorted"
        settings.keep_projects_together = self.opt_projects.get()
        settings.verify_hashes = self.opt_verify.get()
        settings.backup_to_staging = self.opt_backup.get()
        settings.cleanup_empty_dirs = self.opt_cleanup.get()
        return settings

    def _signature(self) -> tuple:
        staging = self._staging_disk()
        return (tuple(sorted(d.key for d in self._selected_disks())),
                staging.key if staging else None, tuple(sorted(self._current_settings().to_dict().items())))

    def _on_selection_change(self) -> None:
        staging = self._staging_disk()
        for row in self.rows:
            row.set_enabled(staging is None or row.disk.key != staging.key)
        if self.plan is not None and self._signature() != self.plan_signature:
            self.btn_execute.configure(state="disabled")
            self.status.configure(text="Selection or options changed - run the dry run again.")

    # =========================================================== background
    def _busy(self) -> bool:
        return self.worker is not None and self.worker.is_alive()

    def _set_busy(self, busy: bool) -> None:
        self.btn_analyze.configure(state="disabled" if busy else "normal")
        self.btn_cancel.configure(state="normal" if busy else "disabled")
        if busy:
            self.btn_execute.configure(state="disabled")
            self.btn_export.configure(state="disabled")

    def _post_progress(self, fraction: float | None, message: str) -> None:
        now = time.monotonic()
        if now - self._last_progress >= 0.08 or (fraction is not None and fraction >= 1.0):
            self._last_progress = now
            self.events.put(("progress", fraction, message))

    def _start_worker(self, target, *args) -> None:  # noqa: ANN001
        self.cancel.reset()
        self._set_busy(True)

        def run() -> None:
            try:
                target(*args)
            except Exception as exc:  # noqa: BLE001
                log.exception("Background task failed")
                self.events.put(("error", str(exc), traceback.format_exc()))

        self.worker = threading.Thread(target=run, daemon=True, name="sds-worker")
        self.worker.start()

    def cancel_work(self) -> None:
        if self._busy():
            self.cancel.cancel()
            self.status.configure(text="Cancelling after the current file...")

    # ============================================================== analyze
    def start_analysis(self) -> None:
        disks = self._selected_disks()
        if not disks:
            messagebox.showinfo(APP_NAME, "Please select at least one disk.")
            return
        settings = self._current_settings()
        staging = self._staging_disk()
        if settings.backup_to_staging and staging is None:
            messagebox.showwarning(APP_NAME, "'Backup to staging first' needs a staging disk.")
            return
        self.plan = None
        self.plan_signature = self._signature()
        self.progress.configure(mode="indeterminate")
        self.progress.start()
        log.info("Dry run started for: %s", ", ".join(d.name for d in disks))

        def work() -> None:
            plan = Planner(settings, self._post_progress, self.cancel).plan(disks, staging)
            self.events.put(("plan", plan))

        self._start_worker(work)

    def _show_plan(self, plan: Plan) -> None:
        self.plan = plan
        self._set_text(self.summary, plan_summary(plan))
        self._fill_moves()
        self.skipped.clear()
        for entry in plan.skipped[:MAX_TABLE_ROWS]:
            self.skipped.add([f"{entry.disk.name}:{entry.rel_path}", human_size(entry.size), entry.reason],
                             {"size": entry.size})
        issues = []
        if plan.conflicts:
            issues += ["CONFLICTS", "-" * 60, *plan.conflicts, ""]
        if plan.warnings:
            issues += ["WARNINGS", "-" * 60, *plan.warnings]
        self._set_text(self.issues, "\n".join(issues) or "No conflicts or warnings.")
        movable = not plan.cancelled and plan.has_work
        self.btn_execute.configure(state="normal" if movable else "disabled")
        self.btn_export.configure(state="normal" if not plan.cancelled else "disabled")
        self.tabs.set("Summary")
        moves = len([a for a in plan.actions if a.action is not ActionType.IN_PLACE])
        self.status.configure(text="Dry run cancelled." if plan.cancelled else
                              f"Dry run finished: {moves:,} planned moves. Review, then Execute.")

    def _fill_moves(self) -> None:
        self.moves.clear()
        if self.plan is None:
            return
        wanted = _FILTERS[self.filter_var.get()]
        actions = [a for a in self.plan.actions if wanted is None or a.action is wanted]
        for a in actions[:MAX_TABLE_ROWS]:
            self.moves.add(
                [a.action.label, human_size(a.size), a.category, f"{a.src_disk.name}:{a.src_rel}",
                 f"{a.dst_disk.name}:{a.dst_rel}" + ("  (renamed)" if a.renamed_due_to_conflict else ""),
                 a.reason],
                {"size": a.size},
            )
        more = ""
        if len(actions) > MAX_TABLE_ROWS:
            more = f" (showing first {MAX_TABLE_ROWS:,} - export for the full list)"
        self.moves_info.configure(text=f"{len(actions):,} actions{more}")

    # ============================================================== execute
    def start_execution(self) -> None:
        plan = self.plan
        if plan is None or self._busy():
            return
        if self._signature() != self.plan_signature:
            messagebox.showwarning(APP_NAME, "Selection or options changed. Please run the dry run again.")
            return
        cross = plan.actions_of(ActionType.MOVE_CROSS_DISK)
        local = plan.actions_of(ActionType.MOVE_SAME_DISK)
        dups = plan.actions_of(ActionType.DUPLICATE)
        text = (
            f"This will now:\n\n"
            f"  • move {len(cross):,} items to other disks ({human_size(sum(a.size for a in cross))})\n"
            f"  • reorganize {len(local):,} items on their disk\n"
            f"  • move {len(dups):,} duplicates to '{self._current_settings().todelete_root}/Duplicates'\n\n"
            "Every cross-disk copy is verified by hash before the source is removed. "
            "Nothing is overwritten or deleted permanently.\n\nContinue?"
        )
        if not messagebox.askyesno("Confirm sorting", text, icon="warning"):
            return
        settings = self._current_settings()
        self.progress.stop()
        self.progress.configure(mode="determinate")
        self.progress.set(0)
        log.info("Execution started")

        def work() -> None:
            result = Executor(settings, self._post_progress, self.cancel).execute(plan)
            self.events.put(("executed", result))

        self._start_worker(work)

    def _show_result(self, result: ExecutionResult) -> None:
        self._set_text(self.summary, execution_summary(result) + "\n\nRun a new dry run to see the current state.")
        self.tabs.set("Summary")
        self.plan = None
        self.btn_execute.configure(state="disabled")
        self.refresh_disks()  # updated free space
        self.status.configure(text=f"Done: {result.done:,} moves, {len(result.failed):,} failed.")
        if result.failed:
            messagebox.showwarning(APP_NAME, f"{len(result.failed):,} item(s) could not be moved. "
                                             "See the Summary and Log tabs for details.")

    # ========================================================= event pump
    def _drain_events(self) -> None:
        try:
            while True:
                event = self.events.get_nowait()
                kind = event[0]
                if kind == "progress":
                    _, fraction, message = event
                    if fraction is not None:
                        if self.progress.cget("mode") == "indeterminate":
                            self.progress.stop()
                            self.progress.configure(mode="determinate")
                        self.progress.set(fraction)
                    self.status.configure(text=message)
                elif kind == "log":
                    self.log_box.configure(state="normal")
                    self.log_box.insert("end", event[1] + "\n")
                    self.log_box.see("end")
                    self.log_box.configure(state="disabled")
                elif kind == "plan":
                    self._finish_work()
                    self._show_plan(event[1])
                elif kind == "executed":
                    self._finish_work()
                    self._show_result(event[1])
                elif kind == "error":
                    self._finish_work()
                    self.status.configure(text="Error - see Log tab")
                    messagebox.showerror(APP_NAME, f"The operation failed:\n\n{event[1]}")
        except queue.Empty:
            pass
        self.after(100, self._drain_events)

    def _finish_work(self) -> None:
        self.progress.stop()
        self.progress.configure(mode="determinate")
        self.progress.set(1)
        self._set_busy(False)

    # ============================================================ utilities
    def export_report(self) -> None:
        if self.plan is None:
            return
        path = filedialog.asksaveasfilename(
            title="Export dry run report", defaultextension=".csv",
            filetypes=[("CSV", "*.csv"), ("JSON", "*.json"), ("Text", "*.txt")],
            initialfile=f"SmartDiskSorter-plan-{time.strftime('%Y%m%d-%H%M')}.csv",
        )
        if not path:
            return
        target = Path(path)
        try:
            if target.suffix.lower() == ".json":
                export_json(self.plan, target)
            elif target.suffix.lower() == ".txt":
                target.write_text(plan_summary(self.plan, max_lines=10_000), encoding="utf-8")
            else:
                export_csv(self.plan, target)
        except OSError as exc:
            messagebox.showerror(APP_NAME, f"Export failed:\n{exc}")
            return
        self.status.configure(text=f"Report exported to {target}")

    def open_meta(self) -> None:
        disks = self._selected_disks() or self.disks
        opened = 0
        for disk in disks:
            folder = meta_dir(disk.mount)
            if folder.is_dir():
                open_in_finder(folder)
                opened += 1
        if not opened:
            messagebox.showinfo(APP_NAME, "No metadata folder yet. Run an analysis first.")

    def open_inventory(self) -> None:
        InventoryWindow(self, self._selected_disks() or self.disks)

    def _on_close(self) -> None:
        if self._busy():
            if not messagebox.askyesno(APP_NAME, "An operation is running. Cancel it and quit?"):
                return
            self.cancel.cancel()
            self.worker.join(timeout=10)  # type: ignore[union-attr]
        logging.getLogger().removeHandler(self._log_handler)
        self.destroy()


def run_gui() -> int:
    setup_logging()
    ctk.set_appearance_mode("System")
    ctk.set_default_color_theme("blue")
    app = SmartDiskSorterApp()
    app.mainloop()
    return 0
