"""Viewer window for the per-disk ``.disk-sort-meta/inventory.db`` SQLite store."""

from __future__ import annotations

import tkinter as tk
from typing import Any

import customtkinter as ctk

from ..core.store import MetadataStore, meta_dir
from ..models import DiskInfo
from ..utils import human_size, open_in_file_manager
from .widgets import DataTable


class InventoryWindow(ctk.CTkToplevel):
    def __init__(self, master: Any, disks: list[DiskInfo]) -> None:
        super().__init__(master)
        self.disks = disks
        self.title("Disk Inventory (.disk-sort-meta/inventory.db)")
        self.geometry("1040x620")
        self.minsize(780, 460)
        self.after(50, self.lift)

        self.grid_columnconfigure(0, weight=1)
        self.grid_rowconfigure(1, weight=1)

        top = ctk.CTkFrame(self, fg_color="transparent")
        top.grid(row=0, column=0, sticky="ew", padx=14, pady=(12, 6))
        top.grid_columnconfigure(2, weight=1)

        names = [f"{d.name} ({d.mount})" for d in disks] or ["(no disks selected)"]
        self._disk_map = {f"{d.name} ({d.mount})": d for d in disks}
        self.disk_var = tk.StringVar(value=names[0])
        self.disk_menu = ctk.CTkOptionMenu(top, values=names, variable=self.disk_var, command=lambda _: self._reload())
        self.disk_menu.grid(row=0, column=0, padx=(0, 8))

        self.open_btn = ctk.CTkButton(top, text="Open Metadata Folder", width=170, command=self._open_meta)
        self.open_btn.grid(row=0, column=1, padx=(0, 8))

        self.search_var = tk.StringVar()
        self.search_entry = ctk.CTkEntry(
            top, textvariable=self.search_var, placeholder_text="Filter by path, category, or status..."
        )
        self.search_entry.grid(row=0, column=2, sticky="ew", padx=(0, 8))
        self.search_entry.bind("<Return>", lambda _: self._reload())

        ctk.CTkButton(top, text="Filter", width=80, command=self._reload).grid(row=0, column=3, padx=(0, 6))
        ctk.CTkButton(top, text="Refresh", width=85, command=self._reload).grid(row=0, column=4)

        self.table = DataTable(
            self,
            [
                ("status", "Status", 95),
                ("category", "Category", 120),
                ("size", "Size", 95),
                ("mime", "Detected Type", 170),
                ("rel_path", "Path on Disk", 340),
                ("hash", "Hash", 160),
            ],
        )
        self.table.grid(row=1, column=0, sticky="nsew", padx=14, pady=4)

        self.footer = ctk.CTkLabel(self, text="", anchor="w")
        self.footer.grid(row=2, column=0, sticky="ew", padx=14, pady=(4, 10))

        self._reload()

    def _current_disk(self) -> DiskInfo | None:
        return self._disk_map.get(self.disk_var.get())

    def _open_meta(self) -> None:
        disk = self._current_disk()
        if not disk:
            return
        mdir = meta_dir(disk.mount)
        target = mdir if mdir.exists() else disk.mount
        open_in_file_manager(target)

    def _reload(self) -> None:
        disk = self._current_disk()
        if not disk:
            self.table.clear()
            self.footer.configure(text="Select at least one disk first.")
            return
        db = meta_dir(disk.mount) / "inventory.db"
        if not db.exists():
            self.table.clear()
            self.footer.configure(text=f"No inventory yet on {disk.name} — run Analyze (Dry Run) first.")
            return
        search = self.search_var.get().strip()
        rows = []
        with MetadataStore(disk.mount, create=False) as store:
            total = store.count()
            policy = store.read_policy_version() or "not executed yet"
            for rec in store.iter_records(search=search, limit=5000):
                rows.append((
                    rec.status,
                    rec.category or "-",
                    human_size(rec.size),
                    rec.mime or "-",
                    rec.rel_path,
                    (rec.hash or "")[:20],
                ))
        self.table.set_rows(rows)
        self.footer.configure(
            text=f"{disk.name}: showing {len(rows):,} of {total:,} indexed items  |  policy {policy}"
        )
