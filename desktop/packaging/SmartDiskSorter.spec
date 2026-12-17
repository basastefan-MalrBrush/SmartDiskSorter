# -*- mode: python ; coding: utf-8 -*-
"""PyInstaller spec for building standalone macOS (.app) and Windows (.exe) bundles."""

from __future__ import annotations

import sys
from pathlib import Path

from PyInstaller.utils.hooks import collect_all, collect_submodules

block_cipher = None

datas = []
binaries = []
hiddenimports = []

for pkg in ("customtkinter", "xxhash", "PIL", "mutagen", "pypdf"):
    try:
        d, b, h = collect_all(pkg)
        datas += d
        binaries += b
        hiddenimports += h
    except Exception:
        pass

for optional_pkg in ("pillow_heif", "magic"):
    try:
        d, b, h = collect_all(optional_pkg)
        datas += d
        binaries += b
        hiddenimports += h
    except Exception:
        pass

hiddenimports += collect_submodules("smartdisksorter")

entry_script = str(Path(SPECPATH).parent / "smartdisksorter" / "__main__.py")

a = Analysis(
    [entry_script],
    pathex=[str(Path(SPECPATH).parent)],
    binaries=binaries,
    datas=datas,
    hiddenimports=hiddenimports,
    hookspath=[],
    hooksconfig={},
    runtime_hooks=[],
    excludes=[],
    win_no_prefer_redirects=False,
    win_private_assemblies=False,
    cipher=block_cipher,
    noarchive=False,
)

pyz = PYZ(a.pure, a.zipped_data, cipher=block_cipher)

if sys.platform == "darwin":
    exe = EXE(
        pyz,
        a.scripts,
        [],
        exclude_binaries=True,
        name="SmartDiskSorter",
        debug=False,
        bootloader_ignore_signals=False,
        strip=False,
        upx=False,
        console=False,
        target_arch="arm64",
    )
    coll = COLLECT(
        exe,
        a.binaries,
        a.zipfiles,
        a.datas,
        strip=False,
        upx=False,
        name="SmartDiskSorter",
    )
    app = BUNDLE(
        coll,
        name="SmartDiskSorter.app",
        bundle_identifier="com.aistudio.smartdisksorter.desktop",
        info_plist={
            "CFBundleName": "SmartDiskSorter",
            "CFBundleDisplayName": "SmartDiskSorter",
            "CFBundleShortVersionString": "1.0.0",
            "CFBundleVersion": "1.0.0",
            "NSHighResolutionCapable": True,
            "LSMinimumSystemVersion": "13.0",
        },
    )
else:
    exe = EXE(
        pyz,
        a.scripts,
        [],
        exclude_binaries=True,
        name="SmartDiskSorter",
        debug=False,
        bootloader_ignore_signals=False,
        strip=False,
        upx=False,
        console=False,
    )
    coll = COLLECT(
        exe,
        a.binaries,
        a.zipfiles,
        a.datas,
        strip=False,
        upx=False,
        name="SmartDiskSorter",
    )
