from __future__ import annotations

import json
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest.mock import patch

from aira.assistant import Assistant
from aira.config import GRANTABLE_PERMISSIONS, Settings
from aira.store import Store


class _StubCloudProvider:
    provider_id = "OpenRouter"
    supports_web_search = False

    def __init__(self, reply: str) -> None:
        self.reply = reply

    def complete(self, _payload) -> str:
        return self.reply


class PermissionsAndPlannerTests(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = TemporaryDirectory()
        self.root = Path(self.tmp.name)
        self.settings = Settings(
            approved_roots=[str(self.root)],
            local_llm_enabled=False,
            cloud_consent_mode="seamless_chat",
        )
        self.store = Store(self.root / "aira.sqlite3")
        self.assistant = Assistant(self.settings, self.store)

    def tearDown(self) -> None:
        self.store.close()
        self.tmp.cleanup()

    def test_settings_granted_permissions_roundtrip_and_sanitization(self) -> None:
        cfg_path = self.root / "settings.json"
        self.settings.granted_permissions = ["mouse", "keyboard"]
        self.settings.save(cfg_path)
        loaded = Settings.load(cfg_path)
        self.assertEqual(loaded.granted_permissions, ["mouse", "keyboard"])

        # Inject forbidden/unknown entries into JSON and confirm strict filtering.
        raw = json.loads(cfg_path.read_text(encoding="utf-8"))
        raw["granted_permissions"] = ["mouse", "shutdown", "files.delete", "mouse", "web_fetch", 123]
        cfg_path.write_text(json.dumps(raw), encoding="utf-8")
        sanitized = Settings.load(cfg_path)
        self.assertEqual(sanitized.granted_permissions, ["mouse", "web_fetch"])
        self.assertNotIn("shutdown", GRANTABLE_PERMISSIONS)
        self.assertNotIn("files.delete", GRANTABLE_PERMISSIONS)

    def test_active_window_callable_from_cloud_llm_without_approval(self) -> None:
        self.assistant.cloud_provider = _StubCloudProvider(
            json.dumps({"tool": "windows.active_window", "arguments": {}, "reply": ""})
        )
        with patch("aira.assistant.get_active_window_title", return_value="YouTube - Google Chrome"):
            reply = self.assistant.ask("check screen and tell")
        self.assertIn("YouTube - Google Chrome", reply)
        self.assertIsNone(self.assistant.pending_r3_proposal)

    def test_llm_proposed_scroll_gates_on_permission_and_respects_grant_and_revoke(self) -> None:
        self.assistant.cloud_provider = _StubCloudProvider(
            json.dumps({"tool": "input.scroll", "arguments": {"direction": "down", "clicks": 5}, "reply": ""})
        )
        # 1. Not granted -> queues proposal, never executes
        with patch("aira.assistant.scroll_wheel", return_value={"kind": "scrolled", "message": "Scrolled down (5)."}) as sw:
            reply = self.assistant.ask("Okay, can you do a scroll down there? You too.")
            self.assertIn("permission", reply.lower())
            self.assertEqual(self.assistant.pending_r3_proposal, ("input.scroll", {"direction": "down", "clicks": 5}))
            sw.assert_not_called()

            # 2. Explicit one-time approval executes the queued proposal
            approved_reply = self.assistant.execute_approved_proposal(
                "Okay, can you do a scroll down there? You too.",
                "input.scroll",
                {"direction": "down", "clicks": 5},
            )
            self.assertIn("Scrolled down", approved_reply)
            sw.assert_called_once_with(direction="down", clicks=5)

        # 3. Granting "mouse" allows seamless execution without re-prompting
        self.settings.granted_permissions = ["mouse"]
        self.assistant.settings = self.settings
        with patch("aira.assistant.scroll_wheel", return_value={"kind": "scrolled", "message": "Scrolled down (5)."}) as sw:
            reply = self.assistant.ask("Okay, can you do a scroll down there? You too.")
            self.assertIn("Scrolled down", reply)
            self.assertIsNone(self.assistant.pending_r3_proposal)
            sw.assert_called_once_with(direction="down", clicks=5)

        # 4. Revoking "mouse" immediately re-gates it
        self.settings.granted_permissions = []
        self.assistant.settings = self.settings
        with patch("aira.assistant.scroll_wheel") as sw:
            reply = self.assistant.ask("Okay, can you do a scroll down there? You too.")
            self.assertIn("permission", reply.lower())
            self.assertIsNotNone(self.assistant.pending_r3_proposal)
            sw.assert_not_called()

    def test_destructive_tools_never_proposable_by_cloud_llm(self) -> None:
        for tool_id in ("windows.shutdown", "windows.restart", "windows.lock", "windows.sleep", "files.delete"):
            self.assistant.cloud_provider = _StubCloudProvider(
                json.dumps({"tool": tool_id, "arguments": {"path": "a.txt"} if tool_id == "files.delete" else {}, "reply": ""})
            )
            self.assertIsNone(self.assistant._try_parse_tool_json(self.assistant.cloud_provider.reply), tool_id)

    def test_prompt_lists_granted_permissions_and_forbids_asking_in_chat(self) -> None:
        self.settings.granted_permissions = ["mouse", "keyboard"]
        self.assistant.settings = self.settings
        summary = self.assistant._local_capabilities_summary()
        self.assertIn("Already granted permissions (execute immediately, NEVER ask permission): mouse, keyboard.", summary)
        self.assertIn("NEVER tell the user 'I need your permission' in chat", summary)
        self.assertIn("windows.focus_app", summary)
        self.assertIn("memory.save_preference", summary)

    def test_focus_app_and_save_preference_callable_from_cloud_llm(self) -> None:
        self.assistant.cloud_provider = _StubCloudProvider(
            json.dumps({"tool": "windows.focus_app", "arguments": {"app": "youtube"}, "reply": ""})
        )
        with patch("aira.assistant.focus_application", return_value={"kind": "window_focused", "title": "YouTube", "message": "Switched to YouTube."}) as focus_mock:
            reply = self.assistant.ask("switch back to youtube")
        self.assertEqual(reply, "Switched to YouTube.")
        focus_mock.assert_called_once_with("youtube")

        self.assistant.cloud_provider = _StubCloudProvider(
            json.dumps({"tool": "memory.save_preference", "arguments": {"preference": "User name is Ahayas"}, "reply": ""})
        )
        mem_reply = self.assistant.ask("by the way my name is Ahayas")
        self.assertIn("remember", mem_reply.lower())
        saved = [content for _pid, content, _c, _u in self.store.preferences()]
        self.assertIn("User name is Ahayas", saved)

    def test_multistep_plan_allows_granted_r3_and_blocks_ungranted(self) -> None:
        compound = json.dumps({
            "steps": [
                {"tool": "windows.focus_app", "arguments": {"app": "youtube"}},
                {"tool": "input.scroll", "arguments": {"direction": "down", "clicks": 5}},
            ],
            "reply": "",
        })
        # Not granted -> rejected cleanly
        self.settings.granted_permissions = []
        self.assistant.settings = self.settings
        self.assertIsNone(self.assistant._try_parse_tool_json(compound))

        # Granted "mouse" -> executes both steps cleanly!
        self.settings.granted_permissions = ["mouse"]
        self.assistant.settings = self.settings
        self.assistant.cloud_provider = _StubCloudProvider(compound)
        with (
            patch("aira.assistant.focus_application", return_value={"kind": "window_focused", "title": "YouTube", "message": "Switched to YouTube."}) as fm,
            patch("aira.assistant.scroll_wheel", return_value={"kind": "scrolled", "message": "Scrolled down in YouTube."}) as sw,
        ):
            reply = self.assistant.ask("go to youtube and scroll down")
        self.assertIn("Switched to YouTube.", reply)
        self.assertIn("Scrolled down in YouTube.", reply)
        fm.assert_called_once_with("youtube")
        sw.assert_called_once_with(direction="down", clicks=5)


if __name__ == "__main__":
    unittest.main()
