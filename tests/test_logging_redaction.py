import sys
import tempfile
import threading
import unittest
from pathlib import Path

from aira.logging_setup import (
    close_logging,
    configure_logging,
    install_excepthook,
    log_event,
    read_recent_logs,
)


class LoggingRedactionTests(unittest.TestCase):
    def test_sanitized_logging_redacts_secrets_and_reads_tail(self):
        with tempfile.TemporaryDirectory() as folder:
            log_dir = Path(folder) / "logs"
            logger, log_path = configure_logging(log_dir)
            try:
                secret = "sk-1234567890abcdefghijklmnop"
                log_event(logger, "cloud", f"Initialized provider api_key=supersecret token {secret}\ninjected line")
                for handler in logger.handlers:
                    handler.flush()
                contents = log_path.read_text(encoding="utf-8")
                self.assertNotIn("supersecret", contents)
                self.assertNotIn(secret, contents)
                self.assertIn("[REDACTED]", contents)
                self.assertIn("[REDACTED_TOKEN]", contents)
                self.assertIn("[cloud]", contents)
                self.assertEqual(len(contents.strip().splitlines()), 1)
                tail = read_recent_logs(log_path, max_lines=5)
                self.assertEqual(len(tail), 1)
            finally:
                close_logging(logger)

    def test_read_recent_logs_redacts_and_install_excepthook_is_idempotent(self):
        with tempfile.TemporaryDirectory() as folder:
            raw_log = Path(folder) / "llama-server.log"
            raw_log.write_text('line1\n{"api_key": "LeakMe999"}\nline3\n', encoding="utf-8")
            tail = read_recent_logs(raw_log, max_lines=5)
            joined = "\n".join(tail)
            self.assertNotIn("LeakMe999", joined)
            self.assertIn("[REDACTED]", joined)

            logger, _ = configure_logging(Path(folder) / "logs")
            orig_sys = sys.excepthook
            orig_thr = threading.excepthook
            try:
                install_excepthook(logger)
                hook1 = sys.excepthook
                thr1 = threading.excepthook
                install_excepthook(logger)
                self.assertIs(sys.excepthook, hook1)
                self.assertIs(threading.excepthook, thr1)
                self.assertIsNot(thr1, orig_thr)
            finally:
                sys.excepthook = orig_sys
                threading.excepthook = orig_thr
                close_logging(logger)


if __name__ == "__main__":
    unittest.main()
