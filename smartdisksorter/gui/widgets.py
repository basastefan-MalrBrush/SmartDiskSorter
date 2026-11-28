"""Reusable GUI widgets."""

from __future__ import annotations

import sys
import tkinter as tk
from collections.abc import Callable, Sequence
from tkinter import ttk

import customtkinter as ctk

from ..models import DiskInfo
from ..utils import human_size

MONO_FONT = ("Menlo", 12) if sys.platform == "darwin" else ("DejaVu Sans Mono", 11)


def style_treeview(root: tk.Misc) -> None:
    """Make ttk.Treeview match the current CustomTkinter appearance."""
    dark = ctk.get_appearance_mode() == "Dark"
    bg, fg = ("#1f1f1f", "#e6e6e6") if dark else ("#ffffff", "#1a1a1a")
    head_bg = "#2b2b2b" if dark else "#ececec"
    select = "#1f6aa5"
    style = ttk.Style(root)
    try:
        style.theme_use("clam")
    except tk.TclError:  # pragma: no cover
        pass
    style.configure("Treeview", background=bg, fieldbackground=bg, foreground=fg,
                    rowheight=24, borderwidth=0)
    style.map("Treeview", background=[("selected", select)], foreground=[("selected", "#ffffff")])
    style.configure("Treeview.Heading", background=head_bg, foreground=fg, relief="flat")
    style.map("Treeview.Heading", background=[("active", head_bg)])


class DataTable(ctk.CTkFrame):
    """A Treeview with scrollbars and sortable columns."""

    def __init__(self, master: tk.Misc, columns: Sequence[tuple[str, str, int]], **kwargs) -> None:
        super().__init__(master, fg_color="transparent", **kwargs)
        self.grid_rowconfigure(0, weight=1)
        self.grid_columnconfigure(0, weight=1)
        ids = [c[0] for c in columns]
        self.tree = ttk.Treeview(self, columns=ids, show="headings", selectmode="extended")
        for col_id, title, width in columns:
            self.tree.heading(col_id, text=title, command=lambda c=col_id: self._sort(c, False))
            self.tree.column(col_id, width=width, minwidth=60, stretch=True,
                             anchor="e" if col_id in ("size", "count") else "w")
        ysb = ctk.CTkScrollbar(self, command=self.tree.yview)
        xsb = ctk.CTkScrollbar(self, orientation="horizontal", command=self.tree.xview)
        self.tree.configure(yscrollcommand=ysb.set, xscrollcommand=xsb.set)
        self.tree.grid(row=0, column=0, sticky="nsew")
        ysb.grid(row=0, column=1, sticky="ns")
        xsb.grid(row=1, column=0, sticky="ew")
        self._raw: dict[str, dict[str, object]] = {}

    def clear(self) -> None:
        self.tree.delete(*self.tree.get_children())
        self._raw.clear()

    def add(self, values: Sequence[object], sort_values: dict[str, object] | None = None) -> None:
        iid = self.tree.insert("", "end", values=[str(v) for v in values])
        if sort_values:
            self._raw[iid] = sort_values

    def _sort(self, col: str, reverse: bool) -> None:
        def key(iid: str) -> object:
            raw = self._raw.get(iid, {})
            return raw[col] if col in raw else self.tree.set(iid, col).lower()

        items = sorted(self.tree.get_children(""), key=key, reverse=reverse)
        for index, iid in enumerate(items):
            self.tree.move(iid, "", index)
        self.tree.heading(col, command=lambda: self._sort(col, not reverse))


class DiskRow(ctk.CTkFrame):
    """One line in the disk list: checkbox, usage bar and details."""

    def __init__(self, master: tk.Misc, disk: DiskInfo, on_change: Callable[[], None]) -> None:
        super().__init__(master, corner_radius=8)
        self.disk = disk
        self.var = tk.BooleanVar(value=False)
        self.grid_columnconfigure(1, weight=1)

        self.check = ctk.CTkCheckBox(self, text=disk.name, variable=self.var, command=on_change,
                                     font=ctk.CTkFont(size=14, weight="bold"), width=220)
        self.check.grid(row=0, column=0, rowspan=2, padx=(12, 8), pady=8, sticky="w")

        bar = ctk.CTkProgressBar(self, height=10)
        bar.set(disk.used_fraction)
        bar.grid(row=0, column=1, padx=8, pady=(10, 2), sticky="ew")
        if disk.used_fraction > 0.9:
            bar.configure(progress_color="#d9534f")

        tags = [t for t in (disk.bus, disk.fs_type, "internal" if disk.is_internal else "",
                            "removable" if disk.is_removable else "") if t]
        details = (f"{human_size(disk.total)} total  ·  {human_size(disk.used)} used  ·  "
                   f"{human_size(disk.free)} free  ·  {disk.mount}")
        if tags:
            details = " · ".join(tags) + "   |   " + details
        ctk.CTkLabel(self, text=details, anchor="w", text_color=("gray30", "gray70")).grid(
            row=1, column=1, padx=8, pady=(0, 8), sticky="ew")

        if not disk.selectable:
            self.check.configure(state="disabled")
            ctk.CTkLabel(self, text=disk.unselectable_reason, text_color="#d9534f").grid(
                row=0, column=2, rowspan=2, padx=12)

    def set_enabled(self, enabled: bool) -> None:
        if not self.disk.selectable:
            return
        self.check.configure(state="normal" if enabled else "disabled")
        if not enabled:
            self.var.set(False)

    @property
    def selected(self) -> bool:
        return bool(self.var.get()) and self.disk.selectable
