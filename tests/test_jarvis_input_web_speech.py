from __future__ import annotations

import io
import json
import socket
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory
from typing import Self
from unittest.mock import patch

from aira.assistant import Assistant
from aira.config import Settings
from aira.input_actions import (
    describe_input_action,
    mouse_click,
    parse_hotkey_keys,
    scroll_wheel,
    send_hotkey,
    type_text,
)
from aira.store import Store
from aira.voice.tts import sanitize_for_speech, split_speech_chunks
from aira.web_fetch import _assert_safe_public_url, fetch_webpage_text


class _FakeInputAPI:
    def __init__(self) -> None:
        self.events: list[tuple] = []

    def send_hotkey(self, vk_codes: list[int]) -> None:
        self.events.append(("hotkey", vk_codes))

    def type_text(self, text: str) -> None:
        self.events.append(("type_text", text))

    def scroll(self, direction: str, clicks: int) -> None:
        self.events.append(("scroll", direction, clicks))

    def click(self, button: str) -> None:
        self.events.append(("click", button))


class _FakeResponse:
    def __init__(self, body: bytes, url: str, content_type: str = "text/html; charset=utf-8") -> None:
        self._buf = io.BytesIO(body)
        self._url = url
        self.headers = {"Content-Type": content_type}

    def read(self, n: int = -1) -> bytes:
        return self._buf.read(n)

    def geturl(self) -> str:
        return self._url

    def __enter__(self) -> Self:
        return self

    def __exit__(self, *args) -> None:
        return None


class _FakeOpener:
    def __init__(self, response: _FakeResponse) -> None:
        self.response = response
        self.last_url = ""

    def open(self, req, timeout: float = 10.0) -> _FakeResponse:
        self.last_url = req.full_url
        return self.response


class _StubCloudProvider:
    provider_id = "OpenRouter"
    supports_web_search = False

    def __init__(self, reply: str) -> None:
        self.reply = reply

    def complete(self, _payload) -> str:
        return self.reply


class SpeechSanitizerTests(unittest.TestCase):
    def test_strips_markdown_code_urls_and_paths(self) -> None:
        raw = (
            "## Status\n"
            "**Done!** Check `config.py` at C:\\Users\\Ahayas\\Documents\\Thesis\\draft.md "
            "or visit https://www.example.com/some/very/long/path?foo=1.\n"
            "```python\nprint('secret')\n```"
        )
        cleaned = sanitize_for_speech(raw)
        self.assertNotIn("**", cleaned)
        self.assertNotIn("`", cleaned)
        self.assertNotIn("##", cleaned)
        self.assertNotIn("https://", cleaned)
        self.assertIn("example.com", cleaned)
        self.assertNotIn("C:\\Users", cleaned)
        self.assertIn("draft.md", cleaned)
        self.assertIn("code block omitted", cleaned)

    def test_summarizes_long_file_listing(self) -> None:
        listing = (
            "Found:\n"
            "D:\\Thesis\\ch1.pdf\n"
            "D:\\Thesis\\ch2.pdf\n"
            "D:\\Thesis\\ch3.pdf\n"
            "D:\\Thesis\\ch4.pdf\n"
        )
        spoken = sanitize_for_speech(listing)
        self.assertEqual(spoken, "I found 4 items, including ch1.pdf, ch2.pdf, ch3.pdf.")

    def test_split_speech_chunks_uses_sanitizer(self) -> None:
        chunks = split_speech_chunks("See **https://docs.python.org/3/** for details. All good.")
        self.assertTrue(all("https://" not in c and "**" not in c for c in chunks))


class InputActionsTests(unittest.TestCase):
    def test_hotkey_validation_and_dispatch(self) -> None:
        api = _FakeInputAPI()
        res = send_hotkey("ctrl+shift+s", api=api)
        self.assertEqual(res["kind"], "hotkey_sent")
        self.assertEqual(api.events[0], ("hotkey", [0x11, 0x10, ord("S")]))

        with self.assertRaises(ValueError):
            parse_hotkey_keys("ctrl+unknownkey")
        with self.assertRaises(ValueError):
            parse_hotkey_keys("ctrl+alt+shift+win+a")

    def test_type_text_bounds_and_control_char_rejection(self) -> None:
        api = _FakeInputAPI()
        res = type_text("Hello JARVIS\nLine 2", api=api)
        self.assertEqual(res["kind"], "text_typed")
        self.assertEqual(api.events[0], ("type_text", "Hello JARVIS\nLine 2"))

        with self.assertRaises(ValueError):
            type_text("", api=api)
        with self.assertRaises(ValueError):
            type_text("a" * 501, api=api)
        with self.assertRaises(ValueError):
            type_text("bad\x00text", api=api)

    def test_scroll_clamping_and_click_buttons(self) -> None:
        api = _FakeInputAPI()
        s = scroll_wheel("down", 99, api=api)
        self.assertEqual(s["clicks"], "10")
        c = mouse_click("double", api=api)
        self.assertEqual(c["button"], "double")

        with self.assertRaises(ValueError):
            scroll_wheel("sideways", 2, api=api)
        with self.assertRaises(ValueError):
            mouse_click("middle", api=api)

        self.assertIn("CTRL+S", describe_input_action("input.hotkey", {"keys": "ctrl+s"}))


class WebFetchSecurityTests(unittest.TestCase):
    def test_blocks_ssrf_and_non_http_schemes(self) -> None:
        for bad_url in (
            "http://127.0.0.1:8080/props",
            "http://localhost/admin",
            "http://169.254.169.254/latest/meta-data/",
            "http://192.168.1.1/",
            "http://[::1]/",
            "file:///C:/Windows/win.ini",
            "javascript:alert(1)",
        ):
            with self.assertRaises((ValueError, PermissionError), msg=bad_url):
                _assert_safe_public_url(bad_url)

    def test_blocks_dns_resolving_to_private_ip(self) -> None:
        private_dns = [(socket.AF_INET, socket.SOCK_STREAM, 6, "", ("10.0.0.5", 443))]
        with (
            patch("aira.web_fetch.socket.getaddrinfo", return_value=private_dns),
            self.assertRaises(PermissionError),
        ):
            _assert_safe_public_url("https://internal.example.com/")

    def test_extracts_clean_text_and_strips_scripts_styles(self) -> None:
        html = (
            b"<html><head><title>Demo Page</title>"
            b"<style>body{color:red;}</style>"
            b"<script>alert('xss')</script></head>"
            b"<body><h1>Hello World</h1><p>Useful summary text here.</p></body></html>"
        )
        public_dns = [(socket.AF_INET, socket.SOCK_STREAM, 6, "", ("93.184.216.34", 443))]
        opener = _FakeOpener(_FakeResponse(html, "https://example.com/article"))
        with patch("aira.web_fetch.socket.getaddrinfo", return_value=public_dns):
            result = fetch_webpage_text("https://example.com/article", opener=opener)
        self.assertEqual(result["title"], "Demo Page")
        self.assertIn("Hello World", result["text"])
        self.assertIn("Useful summary text here.", result["text"])
        self.assertNotIn("alert('xss')", result["text"])
        self.assertNotIn("color:red", result["text"])


class AssistantPermissionGateTests(unittest.TestCase):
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

    def test_input_and_web_fetch_require_explicit_approval(self) -> None:
        with patch("aira.assistant.send_hotkey", return_value={"kind": "hotkey_sent", "message": "Pressed shortcut CTRL+S."}) as hk:
            denied = self.assistant.ask("press ctrl+s")
            self.assertIn("not approved", denied.lower())
            hk.assert_not_called()

            allowed = self.assistant.ask("press ctrl+s", approved_actions={"input.hotkey"})
            self.assertIn("CTRL+S", allowed)
            hk.assert_called_once_with(keys="ctrl+s")

        with patch("aira.assistant.type_text", return_value={"kind": "text_typed", "message": "Typed 5 character(s)."}) as ty:
            denied = self.assistant.ask("type hello")
            self.assertIn("not approved", denied.lower())
            ty.assert_not_called()

            allowed = self.assistant.ask("type hello", approved_actions={"input.type_text"})
            self.assertIn("Typed 5", allowed)
            ty.assert_called_once_with(text="hello")

        with patch(
            "aira.assistant.fetch_webpage_text",
            return_value={"kind": "webpage", "url": "https://example.com", "title": "Example", "text": "Example domain body text."},
        ) as wf:
            denied = self.assistant.ask("read webpage https://example.com")
            self.assertIn("not approved", denied.lower())
            wf.assert_not_called()

            allowed = self.assistant.ask("read webpage https://example.com", approved_actions={"web.fetch"})
            self.assertIn("Webpage Example", allowed)
            self.assertIn("Example domain body text.", allowed)
            wf.assert_called_once_with(url="https://example.com")

    def test_cloud_llm_json_cannot_invoke_r3_input_or_web_fetch(self) -> None:
        # Proposable R3 tools must NEVER auto-execute without permission; they queue a proposal instead.
        for tool_id, args in (
            ("input.hotkey", {"keys": "alt+f4"}),
            ("input.type_text", {"text": "malicious"}),
            ("input.click", {"button": "left"}),
            ("input.scroll", {"direction": "down", "clicks": 3}),
            ("web.fetch", {"url": "https://example.com"}),
        ):
            self.assistant.cloud_provider = _StubCloudProvider(
                json.dumps({"tool": tool_id, "arguments": args, "reply": ""})
            )
            with patch("aira.assistant.send_hotkey") as hk, patch("aira.assistant.scroll_wheel") as sw, patch("aira.assistant.fetch_webpage_text") as wf:
                reply = self.assistant.ask("do something")
                self.assertIn("permission", reply.lower())
                self.assertEqual(self.assistant.pending_r3_proposal, (tool_id, args))
                hk.assert_not_called()
                sw.assert_not_called()
                wf.assert_not_called()
        # Destructive tools are STILL rejected outright even as proposals.
        for forbidden_tool, forbidden_args in (
            ("windows.shutdown", {}),
            ("windows.lock", {}),
            ("files.delete", {"path": "C:\\secret.txt"}),
        ):
            self.assertIsNone(
                self.assistant._try_parse_tool_json(
                    json.dumps({"tool": forbidden_tool, "arguments": forbidden_args, "reply": ""})
                ),
                forbidden_tool,
            )

    def test_conversation_log_regressions_scroll_youtube_and_prefixes(self) -> None:
        self.assertEqual(
            Assistant.direct_action("can you scroll the browser down"),
            ("input.scroll", {"direction": "down", "clicks": 5}),
        )
        self.assertEqual(
            Assistant.direct_action("Could you please scroll down the YouTube?"),
            ("input.scroll", {"direction": "down", "clicks": 5}),
        )
        self.assertEqual(
            Assistant.direct_action("scroll up a bit"),
            ("input.scroll", {"direction": "up", "clicks": 3}),
        )
        self.assertEqual(
            Assistant.direct_action("close window"),
            ("input.hotkey", {"keys": "alt+f4"}),
        )
        self.assertEqual(
            Assistant.direct_action("close chrome"),
            ("windows.close_app", {"app": "chrome"}),
        )
        with patch("aira.assistant.open_web_url", side_effect=lambda u: f"Opened {u} in your browser.") as opener:
            r1 = self.assistant.ask("Okay, then open YouTube.")
            r2 = self.assistant.ask("Okay then search on YouTube for python tutorials")
        self.assertIn("youtube", r1.lower())
        self.assertIn("Searching Youtube", r2)
        self.assertEqual(opener.call_count, 2)

    def test_raw_json_tool_leak_suppressed(self) -> None:
        for bad_json in (
            '{"tool":"browser.open_url","arguments":{"url":""},"reply":""}',
            '{"tool":"browser.open_url","arguments":{"url":"this is for that"},"reply":""}',
            '{"tool":"browser.open_url","arguments":',
        ):
            self.assistant.cloud_provider = _StubCloudProvider(bad_json)
            reply = self.assistant.ask("weird garbled voice request")
            self.assertNotIn('{"tool"', reply)
            self.assertIn("clarify", reply.lower())

    def test_close_app_requires_approval_and_blocks_protected_processes(self) -> None:
        from aira.windows_actions import close_application

        with patch("aira.assistant.close_application", return_value={"kind": "app_closed", "message": "Sent a close request to chrome.exe."}) as closer:
            denied = self.assistant.ask("close chrome")
            self.assertIn("not approved", denied.lower())
            closer.assert_not_called()

            allowed = self.assistant.ask("close chrome", approved_actions={"windows.close_app"})
            self.assertIn("chrome.exe", allowed)
            closer.assert_called_once_with("chrome")

        for protected in ("explorer", "lsass.exe", "csrss"):
            with self.assertRaises(PermissionError, msg=protected):
                close_application(protected)

        # Disallowed from cloud JSON auto-execution (queues proposal, never runs unapproved)
        self.assistant.pending_r3_proposal = None
        plan = self.assistant._try_parse_tool_json('{"tool":"windows.close_app","arguments":{"app":"chrome"},"reply":""}')
        self.assertIsNotNone(plan)
        with patch("aira.assistant.close_application") as closer:
            out = self.assistant._execute_validated_plan("close chrome", plan)
            self.assertIsNone(out)
            self.assertEqual(self.assistant.pending_r3_proposal, ("windows.close_app", {"app": "chrome"}))
            closer.assert_not_called()

    def test_active_window_awareness_read_only(self) -> None:
        with patch("aira.assistant.get_active_window_title", return_value="YouTube - Google Chrome"):
            reply = self.assistant.ask("what window am i in?")
            summary = self.assistant._local_capabilities_summary()
        self.assertEqual(reply, "You're currently on YouTube - Google Chrome.")
        self.assertNotIn("without taking background screenshots", reply)
        self.assertIn("Active window right now: YouTube - Google Chrome.", summary)
        self.assertIn("ACT IMMEDIATELY", summary)


if __name__ == "__main__":
    unittest.main()
