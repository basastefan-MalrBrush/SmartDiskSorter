"""Logging configuration: rotating log file + optional GUI sink."""

from __future__ import annotations

import logging
import logging.handlers
from collections.abc import Callable
from pathlib import Path

from .config import APP_NAME, default_log_dir

_FORMAT = "%(asctime)s %(levelname)-7s %(name)s: %(message)s"


def setup_logging(level: int = logging.INFO, log_dir: Path | None = None) -> Path:
    """Configure the root logger. Returns the log file path."""
    log_dir = log_dir or default_log_dir()
    log_file = log_dir / f"{APP_NAME.lower()}.log"
    root = logging.getLogger()
    root.setLevel(level)
    if getattr(root, "_sds_configured", False):
        return log_file

    try:
        log_dir.mkdir(parents=True, exist_ok=True)
        file_handler = logging.handlers.RotatingFileHandler(
            log_file, maxBytes=5 * 1024 * 1024, backupCount=5, encoding="utf-8"
        )
        file_handler.setFormatter(logging.Formatter(_FORMAT))
        root.addHandler(file_handler)
    except OSError as exc:  # pragma: no cover - unwritable home
        logging.basicConfig(level=level, format=_FORMAT)
        logging.getLogger(__name__).warning("Cannot write log file %s: %s", log_file, exc)

    console = logging.StreamHandler()
    console.setFormatter(logging.Formatter("%(levelname)-7s %(message)s"))
    console.setLevel(logging.WARNING)
    root.addHandler(console)
    root._sds_configured = True  # type: ignore[attr-defined]
    return log_file


class CallbackHandler(logging.Handler):
    """Forwards formatted records to a callable (used by the GUI log view)."""

    def __init__(self, sink: Callable[[str], None], level: int = logging.INFO) -> None:
        super().__init__(level)
        self._sink = sink
        self.setFormatter(logging.Formatter("%(asctime)s  %(levelname)-7s %(message)s", "%H:%M:%S"))

    def emit(self, record: logging.LogRecord) -> None:
        try:
            self._sink(self.format(record))
        except Exception:  # pragma: no cover - never break logging
            self.handleError(record)
