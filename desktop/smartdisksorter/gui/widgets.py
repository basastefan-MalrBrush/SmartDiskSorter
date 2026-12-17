"""Reusable cross-platform CustomTkinter widgets (macOS, Windows, Linux)."""

from __future__ import annotations

import sys
import tkinter as tk
from collections.abc import Callable
from tkinter import ttk
from typing import Any

import customtkinter as ctk

from ..models import DiskInfo
from ..utils import human_size


def mono_font(size: int = 12) -> tuple[str, int]:
    """Return a crisp platform-appropriate monospace font tuple."""
    if sys.platform == "darwin":
        return ("Menlo", size)
    if sys.platform == "win32":
        return ("Consolas", size)
    return ("DejaVu Sans Mono", size)


class DataTable(ctk.CTkFrame):
    """Scrollable sortable ``ttk.Treeview`` styled to blend with CustomTkinter."""

    _style_counter = 0

    def __init__(self, master: Any, columns: list[tuple[str, str, int]], **kwargs: Any) -> None:
        super().__init__(master, **kwargs)
        DataTable._style_counter += 1
        style_name = f"SDS{DataTable._style_counter}.Treeview"

        style = ttk.Style()
        try:
            style.theme_use("clam")
        except tk.TclError:
            pass
        style.configure(style_name, rowheight=24, font=("", 12), borderwidth=0)
        style.configure(f"{style_name}.Heading", font=("", 12, "bold"))

        ids = [c[0] for c in columns]
        self.tree = ttk.Treeview(self, columns=ids, show="headings", style=style_name, selectmode="browse")
        self._sort_state: dict[str, bool] = {}
        for col_id, title, width in columns:
            self.tree.heading(col_id, text=title, command=lambda c=col_id: self._sort_by(c))
            self.tree.column(col_id, width=width, anchor="w", stretch=True)

        vsb = ttk.Scrollbar(self, orient="vertical", command=self.tree.yview)
        hsb = ttk.Scrollbar(self, orient="horizontal", command=self.tree.xview)
        self.tree.configure(yscrollcommand=vsb.set, xscrollcommand=hsb.set)

        self.tree.grid(row=0, column=0, sticky="nsew")
        vsb.grid(row=0, column=1, sticky="ns")
        hsb.grid(row=1, column=0, sticky="ew")
        self.grid_rowconfigure(0, weight=1)
        self.grid_columnconfigure(0, weight=1)

    def clear(self) -> None:
        self.tree.delete(*self.tree.get_children())

    def set_rows(self, rows: list[tuple[Any, ...]]) -> None:
        self.clear()
        for row in rows:
            self.tree.insert("", "end", values=row)

    def _sort_by(self, col: str) -> None:
        reverse = not self._sort_state.get(col, False)
        self._sort_state[col] = reverse
        items = [(self.tree.set(k, col), k) for k in self.tree.get_children("")]
        items.sort(key=lambda t: t[0].lower(), reverse=reverse)
        for idx, (_val, k) in enumerate(items):
            self.tree.move(k, "", idx)


class DiskRow(ctk.CTkFrame):
    """One selectable disk card showing name, mount point, bus/fs, capacity bar, and usage."""

    def __init__(
        self,
        master: Any,
        disk: DiskInfo,
        checked: bool,
        on_toggle: Callable[[], None],
    ) -> None:
        super().__init__(master, corner_radius=8)
        self.disk = disk
        self.var = tk.BooleanVar(value=checked and disk.selectable)

        self.grid_columnconfigure(1, weight=1)

        state = "normal" if disk.selectable else "disabled"
        self.checkbox = ctk.CTkCheckBox(
            self,
            text="",
            variable=self.var,
            width=26,
            state=state,
            command=on_toggle,
        )
        self.checkbox.grid(row=0, column=0, rowspan=2, padx=(10, 6), pady=8, sticky="w")

        badge_parts = [p for p in (disk.bus, disk.fs_type) if p]
        if disk.is_internal:
            badge_parts.append("Internal")
        else:
            badge_parts.append("External")
        if not disk.selectable:
            badge_parts.append(disk.unselectable_reason)
        badge = " · ".join(badge_parts)

        title = f"{disk.name}   ({disk.mount})"
        self.title_lbl = ctk.CTkLabel(
            self,
            text=title,
            font=ctk.CTkFont(size=13, weight="bold"),
            anchor="w",
        )
        self.title_lbl.grid(row=0, column=1, sticky="ew", padx=(0, 8), pady=(6, 0))

        self.badge_lbl = ctk.CTkLabel(
            self,
            text=badge,
            font=ctk.CTkFont(size=11),
            text_color=("gray40", "gray70"),
            anchor="e",
        )
        self.badge_lbl.grid(row=0, column=2, sticky="e", padx=(0, 10), pady=(6, 0))

        self.bar = ctk.CTkProgressBar(self, height=8)
        self.bar.set(max(0.0, min(1.0, disk.used_fraction)))
        self.bar.grid(row=1, column=1, sticky="ew", padx=(0, 10), pady=(4, 8))

        stats = (
            f"Total {human_size(disk.total)}  |  "
            f"Used {human_size(disk.used)}  |  "
            f"Free {human_size(disk.free)}"
        )
        self.stats_lbl = ctk.CTkLabel(
            self,
            text=stats,
            font=ctk.CTkFont(family=mono_font(11)[0], size=11),
            anchor="e",
        )
        self.stats_lbl.grid(row=1, column=2, sticky="e", padx=(0, 10), pady=(2, 8))

    @property
    def selected(self) -> bool:
        return bool(self.var.get()) and self.disk.selectable
