"""Entry point: ``python -m smartdisksorter`` (GUI by default, CLI when given args)."""

from __future__ import annotations

import multiprocessing
import sys


def main(argv: list[str] | None = None) -> int:
    # Required for PyInstaller frozen binaries on Windows and macOS
    multiprocessing.freeze_support()
    args = sys.argv[1:] if argv is None else argv
    if args:
        from .cli import main as cli_main

        return cli_main(args)
    from .gui.app import run_gui

    return run_gui()


if __name__ == "__main__":
    raise SystemExit(main())
