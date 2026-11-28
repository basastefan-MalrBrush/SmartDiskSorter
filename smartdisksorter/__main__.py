"""Entry point: ``python -m smartdisksorter`` (GUI) or with a sub command (CLI)."""

from __future__ import annotations

import sys

from .cli import main

if __name__ == "__main__":
    sys.exit(main())
