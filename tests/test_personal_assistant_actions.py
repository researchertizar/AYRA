from __future__ import annotations

import json
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest.mock import patch

from aira.assistant import Assistant
from aira.config import Settings
from aira.store import Store
from aira.tools import (
    AppEntry,
    discover_chrome_profiles,
    launch_chrome_profile,
    normalize_web_url,
    resolve_folder,
)


class _StubCloudProvider:
    provider_id = "OpenRouter"
    supports_web_search = False

    def __init__(self, reply: str):
        self.reply = reply
        self.last_payload = None

    def complete(self, payload):
        self.last_payload = payload
        return self.reply


class PersonalAssistantActionsTests(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = TemporaryDirectory()
        self.root = Path(self.tmp.name)
        self.thesis = self.root / "Thesis"
        self.thesis.mkdir()
        (self.thesis / "chapter1.txt").write_text("Chapter 1 draft", encoding="utf-8")
        (self.thesis / "Notes").mkdir()

        self.settings = Settings(
            approved_roots=[str(self.thesis)],
            local_llm_enabled=False,
            cloud_consent_mode="seamless_chat",
        )
        self.store = Store(self.root / "aira.sqlite3")
        self.assistant = Assistant(self.settings, self.store)
        self.assistant.cached_apps = [
            AppEntry("Notepad", str(self.root / "notepad.exe")),
            AppEntry("Google Chrome", str(self.root / "chrome.exe")),
        ]

    def tearDown(self) -> None:
        self.store.close()
        self.tmp.cleanup()

    def test_open_thesis_folder_variants(self) -> None:
        opened: list[Path] = []
        with patch("aira.assistant.open_folder", side_effect=lambda p: (opened.append(p), f"Opened folder {p}.")[1]):
            r1 = self.assistant.ask("could you open thesis folder")
            r2 = self.assistant.ask("Let me open the folder thesis.")
            r3 = self.assistant.ask("open thesis")
        self.assertIn("Opened folder", r1)
        self.assertIn("Opened folder", r2)
        self.assertIn("Opened folder", r3)
        self.assertEqual(len(opened), 3)
        self.assertTrue(all(p.resolve() == self.thesis.resolve() for p in opened))

    def test_list_folder_contents(self) -> None:
        reply = self.assistant.ask("what's in my thesis folder?")
        self.assertIn("Notes/", reply)
        self.assertIn("chapter1.txt", reply)

    def test_resolve_folder_blocks_outside_explicit_path(self) -> None:
        outside = self.root / "OutsideSecret"
        outside.mkdir()
        self.assertIsNone(resolve_folder(str(outside), [str(self.thesis)]))
        self.assertEqual(resolve_folder(str(self.thesis), [str(self.thesis)]), self.thesis.resolve())

    def test_chrome_profile_discovery_and_launch(self) -> None:
        local_state = self.root / "Local State"
        local_state.write_text(json.dumps({
            "profile": {
                "info_cache": {
                    "Default": {"name": "Ahayas"},
                    "Profile 1": {"name": "Researcher"},
                    "Profile 8": {"name": "Horizon"},
                }
            }
        }), encoding="utf-8")
        fake_chrome = self.root / "chrome.exe"
        fake_chrome.write_text("", encoding="utf-8")

        profiles = discover_chrome_profiles(local_state)
        self.assertEqual(len(profiles), 3)

        with patch("aira.tools.subprocess.Popen") as popen:
            res = launch_chrome_profile("Ahayas Technology", local_state_path=local_state, chrome_exe=fake_chrome)
            self.assertEqual(res["kind"], "launched")
            self.assertEqual(res["directory"], "Default")
            self.assertEqual(res["profile"], "Ahayas")
            popen.assert_called_once()
            args = popen.call_args[0][0]
            self.assertEqual(args, [str(fake_chrome), "--profile-directory=Default"])

        miss = launch_chrome_profile("NonExistentProfile999", local_state_path=local_state, chrome_exe=fake_chrome)
        self.assertEqual(miss["kind"], "not_found")
        self.assertIn("Researcher", miss["available"])

    def test_chrome_profile_natural_english_routing(self) -> None:
        with patch(
            "aira.assistant.launch_chrome_profile",
            return_value={"kind": "launched", "profile": "Ahayas", "directory": "Default", "message": "Opened Chrome with profile “Ahayas”."},
        ) as launcher:
            reply = self.assistant.ask("open chrome and open profile Ahayas Technology")
        self.assertIn("Ahayas", reply)
        launcher.assert_called_once_with("Ahayas Technology", url="")

    def test_website_and_browser_search_and_scheme_safety(self) -> None:
        with patch("aira.assistant.open_web_url", side_effect=lambda u: f"Opened {u} in your browser.") as opener:
            r1 = self.assistant.ask("open youtube")
            r2 = self.assistant.ask("search youtube for lo-fi beats")
            r3 = self.assistant.ask("google python decorators")
        self.assertIn("youtube", r1.lower())
        self.assertIn("Searching Youtube", r2)
        self.assertIn("Searching Google", r3)
        self.assertEqual(opener.call_count, 3)

        with self.assertRaises(ValueError):
            normalize_web_url("javascript:alert(1)")
        with self.assertRaises(ValueError):
            normalize_web_url("file:///C:/Windows/win.ini")

    def test_date_punctuation_and_summarize_topic_and_whisper_ira_notepad(self) -> None:
        date_reply = self.assistant.ask("What is today's date?")
        self.assertTrue(date_reply.startswith("Today is "))

        self.assistant.cloud_provider = _StubCloudProvider("The French Revolution began in 1789.")
        topic_reply = self.assistant.ask("Summarize the French Revolution")
        self.assertIn("1789", topic_reply)

        with patch("aira.assistant.launch_app", return_value="Launch request sent for Notepad."):
            whisper_reply = self.assistant.ask("Hey, Ira, open note pad")
        self.assertIn("Notepad", whisper_reply)

    def test_seamless_cloud_tool_execution_and_safety_rejection(self) -> None:
        self.assistant.cloud_provider = _StubCloudProvider(
            json.dumps({"tool": "folders.open", "arguments": {"query": "thesis"}, "reply": ""})
        )
        with patch("aira.assistant.open_folder", return_value=f"Opened folder {self.thesis}."):
            reply = self.assistant.ask("pull up my thesis directory please")
        self.assertIn("Opened folder", reply)

        # Disallowed R3 tool from cloud JSON must NEVER execute
        self.assistant.cloud_provider = _StubCloudProvider(
            json.dumps({"tool": "windows.shutdown", "arguments": {}, "reply": "shutting down"})
        )
        with patch("aira.assistant.perform_windows_action") as win_act:
            self.assistant.ask("turn everything off maybe")
            win_act.assert_not_called()


if __name__ == "__main__":
    unittest.main()
