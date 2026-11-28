"""Inventory browser: shows the SQLite inventory of a disk."""

from __future__ import annotations

import tkinter as tk
from datetime import datetime
from tkinter import messagebox

import customtkinter as ctk

from ..core.store import MetadataStore, meta_dir
from ..models import DiskInfo
from ..utils import human_size, open_in_finder
from .widgets import DataTable, style_treeview

ROW_LIMIT = 10_000


class InventoryWindow(ctk.CTkToplevel):
    def __init__(self, master: tk.Misc, disks: list[DiskInfo]) -> None:
        super().__init__(master)
        self.title("Inventory")
        self.geometry("1100x620")
        self.disks = [d for d in disks if (meta_dir(d.mount) / "inventory.db").exists()]
        style_treeview(self)

        top = ctk.CTkFrame(self, fg_color="transparent")
        top.pack(fill="x", padx=12, pady=(12, 6))
        names = [d.name for d in self.disks] or ["(no inventory yet)"]
        self.disk_var = tk.StringVar(value=names[0])
        ctk.CTkOptionMenu(top, values=names, variable=self.disk_var,
                          command=lambda _v: self.reload()).pack(side="left")
        self.search_var = tk.StringVar()
        entry = ctk.CTkEntry(top, textvariable=self.search_var, width=320,
                             placeholder_text="Filter by path, category or status...")
        entry.pack(side="left", padx=8)
        entry.bind("<Return>", lambda _e: self.reload())
        ctk.CTkButton(top, text="Search", width=80, command=self.reload).pack(side="left")
        ctk.CTkButton(top, text="Open metadata folder", command=self._open).pack(side="right")
        self.count_label = ctk.CTkLabel(top, text="")
        self.count_label.pack(side="right", padx=12)

        self.table = DataTable(self, [
            ("path", "Path", 420), ("status", "Status", 80), ("category", "Category", 100),
            ("size", "Size", 80), ("mtime", "Modified", 140), ("hash", "Hash", 170),
            ("processed", "Last processed", 140),
        ])
        self.table.pack(fill="both", expand=True, padx=12, pady=(0, 12))
        self.after(50, self.reload)

    def _current(self) -> DiskInfo | None:
        return next((d for d in self.disks if d.name == self.disk_var.get()), None)

    def reload(self) -> None:
        self.table.clear()
        disk = self._current()
        if disk is None:
            self.count_label.configure(text="No inventory found. Run an analysis first.")
            return
        try:
            with MetadataStore(disk.mount, create=False) as store:
                total = store.count()
                shown = 0
                for rec in store.iter_records(self.search_var.get().strip(), ROW_LIMIT):
                    shown += 1
                    self.table.add(
                        [rec.rel_path, rec.status, rec.category or "", human_size(rec.size),
                         datetime.fromtimestamp(rec.mtime_ns / 1e9).strftime("%Y-%m-%d %H:%M"),
                         (rec.hash or "")[:24],
                         datetime.fromtimestamp(rec.last_processed).strftime("%Y-%m-%d %H:%M")],
                        {"size": rec.size, "mtime": rec.mtime_ns, "processed": rec.last_processed},
                    )
        except Exception as exc:  # noqa: BLE001 - show any DB problem to the user
            messagebox.showerror("Inventory", f"Cannot read inventory:\n{exc}", parent=self)
            return
        self.count_label.configure(text=f"{shown:,} shown of {total:,} records")

    def _open(self) -> None:
        disk = self._current()
        if disk is not None:
            open_in_finder(meta_dir(disk.mount))
