import json
import tempfile
import threading
import unittest
from pathlib import Path

from aira.assistant import Assistant
from aira.config import Settings
from aira.filesystem import FileOperationService
from aira.logging_setup import close_logging, configure_logging, read_recent_logs
from aira.privacy.gateway import PrivacyGateway
from aira.providers.chat_completion import GeminiChatProvider, OpenAICompatibleChatProvider
from aira.store import Store
from aira.tools import _registry_target


class AuditFixRegressionTests(unittest.TestCase):
    def test_store_restore_preserves_cross_thread_access_and_escapes_csv_formulas(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            store = Store(root / "aira.sqlite3")
            try:
                store.add_message("c1", "user", "=cmd|' /C calc'!A0")
                csv_path = root / "export.csv"
                store.export_transcripts(csv_path)
                self.assertIn("'=cmd|", csv_path.read_text(encoding="utf-8-sig"))

                backup = root / "backup#1.sqlite3"
                store.backup_to(backup)
                store.restore_from(backup)

                errors: list[Exception] = []

                def worker():
                    try:
                        store.add_message("c1", "assistant", "cross-thread-ok")
                    except Exception as exc:  # noqa: BLE001
                        errors.append(exc)

                t = threading.Thread(target=worker)
                t.start()
                t.join(timeout=5)
                self.assertEqual(errors, [])
                self.assertEqual(store.quick_check(), "ok")
            finally:
                store.close()

    def test_privacy_gateway_redacts_prefixed_keys_bearer_nvapi_and_tracebacks(self):
        sample = (
            "OPENAI_API_KEY=sk-123456789012345678901234567890 "
            "Authorization: Bearer super_secret_token_99 "
            "nvapi-abcdefghijklmnopqrstuvwxyz123456 "
            "db_password=mysecret"
        )
        redacted = PrivacyGateway.redact(sample)
        self.assertNotIn("sk-1234567890", redacted)
        self.assertNotIn("super_secret_token_99", redacted)
        self.assertNotIn("nvapi-abcdef", redacted)
        self.assertNotIn("mysecret", redacted)

        with tempfile.TemporaryDirectory() as folder:
            logger, log_path = configure_logging(Path(folder))
            try:
                try:
                    raise RuntimeError("boom Authorization: Bearer leaked_traceback_token_123")
                except RuntimeError:
                    logger.exception("operation failed")
                lines = "\n".join(read_recent_logs(log_path, max_lines=50))
                self.assertNotIn("leaked_traceback_token_123", lines)
            finally:
                close_logging(logger)

    def test_gemini_uses_header_not_query_string_and_handles_empty_candidates(self):
        captured: dict[str, object] = {}

        class _FakeResponse:
            status = 200

            def read(self, _limit=None):
                return json.dumps({"candidates": []}).encode("utf-8")

        class _FakeConn:
            def __init__(self, host, timeout=60.0):
                captured["host"] = host

            def request(self, method, path, body=None, headers=None):
                captured["path"] = path
                captured["headers"] = dict(headers or {})

            def getresponse(self):
                return _FakeResponse()

            def close(self):
                pass

        provider = GeminiChatProvider("secret-gemini-key", "gemini-2.5-flash", connection_factory=_FakeConn)
        with self.assertRaisesRegex(RuntimeError, "no text response"):
            provider.complete({"content": "hello"})
        self.assertNotIn("secret-gemini-key", str(captured["path"]))
        self.assertEqual(captured["headers"]["x-goog-api-key"], "secret-gemini-key")

    def test_assistant_routing_does_not_hijack_local_commands_or_false_remember(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            (root / "weather-report.txt").write_text("Sunny 28C", encoding="utf-8")
            store = Store(root / "aira.sqlite3")
            try:
                assistant = Assistant(Settings(approved_roots=[str(root)], local_llm_enabled=False), store)
                self.assertIsNone(Assistant.online_query("find my weather report"))
                self.assertIsNone(Assistant.online_query(f'read "{root / "weather-report.txt"}"'))
                found = assistant.ask("find my weather report")
                self.assertIn("weather-report.txt", found)
                # Casual "I don't remember" must not save a preference
                assistant.ask("I don't remember that movie")
                self.assertEqual(store.preferences(), [])
            finally:
                store.close()

    def test_filesystem_rejects_ads_reserved_names_and_handles_missing_roots(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            missing = root / "unplugged_usb"
            store = Store(root / "aira.sqlite3")
            try:
                svc = FileOperationService([str(root), str(missing)], store)
                self.assertEqual(len(svc.approved_roots), 1)
                with self.assertRaises(ValueError):
                    svc.create_file(root / "CON.txt")
                with self.assertRaises(ValueError):
                    svc.create_file(root / "notes.txt:hidden")
            finally:
                store.close()

    def test_registry_target_rejects_uninstallers_and_non_exe(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            unins = root / "unins000.exe"
            unins.write_bytes(b"MZ")
            ico = root / "app.ico"
            ico.write_bytes(b"ICO")
            good = root / "app.exe"
            good.write_bytes(b"MZ")
            self.assertIsNone(_registry_target(str(unins)))
            self.assertIsNone(_registry_target(str(ico)))
            self.assertEqual(_registry_target(f'"{good}" /arg'), str(good.resolve()))

    def test_freellmapi_rejects_path_traversal(self):
        with self.assertRaises(ValueError):
            OpenAICompatibleChatProvider("freellmapi", "key", "model", base_url="http://127.0.0.1:3001/admin/../v1")


if __name__ == "__main__":
    unittest.main()
