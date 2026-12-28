from __future__ import annotations

import logging
import sys
import threading
import time
from logging.handlers import RotatingFileHandler
from pathlib import Path

from .config import data_directory
from .privacy.gateway import PrivacyGateway


class _SanitizingFilter(logging.Filter):
    """Redact credentials and normalize log messages to single-line structured entries."""

    def filter(self, record: logging.LogRecord) -> bool:
        message = PrivacyGateway.redact(record.getMessage())
        cleaned = " ".join(message.replace("\r", " ").replace("\n", " ").split())
        record.msg = cleaned
        record.args = ()
        return True


class _SanitizingFormatter(logging.Formatter):
    """Ensure formatted output, including exception tracebacks, is secret-redacted."""

    def format(self, record: logging.LogRecord) -> str:
        return PrivacyGateway.redact(super().format(record))


class _SafeRotatingFileHandler(RotatingFileHandler):
    """Avoid crashing or thrashing on Windows if another reader locks the active log during rollover."""

    def __init__(self, *args, **kwargs):
        super().__init__(*args, **kwargs)
        self._rollover_backoff_until = 0.0

    def shouldRollover(self, record: logging.LogRecord) -> int:
        if time.monotonic() < self._rollover_backoff_until:
            return 0
        return super().shouldRollover(record)

    def doRollover(self) -> None:
        try:
            super().doRollover()
            self._rollover_backoff_until = 0.0
        except PermissionError:
            self._rollover_backoff_until = time.monotonic() + 60.0
            if self.stream is None:
                self.stream = self._open()


def configure_logging(log_dir: Path | None = None) -> tuple[logging.Logger, Path]:
    """Configure a rotating, secret-redacted diagnostic logger for AIRA."""
    directory = (log_dir or (data_directory() / "logs")).expanduser().resolve(strict=False)
    directory.mkdir(parents=True, exist_ok=True)
    log_path = directory / "aira.log"
    logger = logging.getLogger("aira")
    logger.setLevel(logging.INFO)
    logger.propagate = False

    for handler in list(logger.handlers):
        if getattr(handler, "_aira_log_path", None) == log_path:
            return logger, log_path
        handler.close()
        logger.removeHandler(handler)

    handler = _SafeRotatingFileHandler(log_path, maxBytes=512_000, backupCount=3, encoding="utf-8")
    handler.setFormatter(_SanitizingFormatter("%(asctime)s | %(levelname)s | %(name)s | %(message)s"))
    handler.addFilter(_SanitizingFilter())
    handler._aira_log_path = log_path  # type: ignore[attr-defined]
    logger.addHandler(handler)
    return logger, log_path


def log_event(logger: logging.Logger, category: str, message: str, *, level: int = logging.INFO) -> None:
    """Emit a categorized operational log entry without raw transcripts or secrets."""
    logger.log(level, "[%s] %s", category, message)


def read_recent_logs(log_path: Path, max_lines: int = 20, *, max_bytes: int = 65_536) -> list[str]:
    """Return the most recent sanitized diagnostic log lines without reading huge files into RAM."""
    if not log_path.is_file() or max_lines < 1:
        return []
    try:
        with log_path.open("rb") as handle:
            handle.seek(0, 2)
            size = handle.tell()
            handle.seek(max(0, size - max_bytes))
            chunk = handle.read().decode("utf-8", errors="replace")
    except OSError:
        return []
    lines = chunk.splitlines()[-max_lines:]
    return [PrivacyGateway.redact(line) for line in lines]


def close_logging(logger: logging.Logger) -> None:
    """Flush and release all file handlers owned by the AIRA logger."""
    for handler in list(logger.handlers):
        handler.close()
        logger.removeHandler(handler)


def install_excepthook(logger: logging.Logger) -> None:
    """Idempotently log unhandled main-thread and worker-thread exceptions to the sanitized log."""
    if getattr(sys.excepthook, "_aira_installed", False):
        return
    previous_sys = sys.excepthook
    previous_thr = threading.excepthook

    def _sys_hook(exc_type, exc_value, exc_tb) -> None:
        if not issubclass(exc_type, KeyboardInterrupt):
            logger.error("Unhandled exception", exc_info=(exc_type, exc_value, exc_tb))
        previous_sys(exc_type, exc_value, exc_tb)

    def _thr_hook(args: threading.ExceptHookArgs) -> None:
        if args.exc_type is not None and not issubclass(args.exc_type, KeyboardInterrupt):
            logger.error(
                "Unhandled thread exception in %s",
                getattr(args.thread, "name", "thread"),
                exc_info=(args.exc_type, args.exc_value, args.exc_traceback),
            )
        previous_thr(args)

    _sys_hook._aira_installed = True  # type: ignore[attr-defined]
    _thr_hook._aira_installed = True  # type: ignore[attr-defined]
    sys.excepthook = _sys_hook
    threading.excepthook = _thr_hook
