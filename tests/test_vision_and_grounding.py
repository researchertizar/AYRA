from __future__ import annotations

import json
import math
from pathlib import Path
from typing import Any

import pytest

from aira.assistant import Assistant
from aira.config import GRANTABLE_PERMISSIONS, Settings
from aira.input_actions import click_and_type, click_at
from aira.local_runtime import LlamaServerRuntime
from aira.privacy.gateway import CloudRequest, PrivacyGateway
from aira.providers.chat_completion import (
    GeminiChatProvider,
    LocalLlamaServer,
    OpenAICompatibleChatProvider,
)
from aira.store import Store
from aira.ui_automation import is_visual_or_ordinal_query, score_element_match
from aira.vision import (
    ScreenCapture,
    map_normalized_point,
    parse_agent_step_response,
    parse_grounding_response,
)
from aira.windows_actions import clean_window_title


class _FakeResponse:
    def __init__(self, payload: dict[str, Any], status: int = 200):
        self.status = status
        self._body = json.dumps(payload).encode("utf-8")

    def read(self, _n: int = -1) -> bytes:
        return self._body


class _FakeConnection:
    def __init__(self, response_payload: dict[str, Any]):
        self.response_payload = response_payload
        self.last_body: dict[str, Any] | None = None
        self.last_path: str = ""
        self.closed = False

    def request(self, _method: str, path: str, body: bytes | None = None, headers: dict[str, str] | None = None):
        self.last_path = path
        self.last_body = json.loads(body.decode("utf-8")) if body else None

    def getresponse(self) -> _FakeResponse:
        return _FakeResponse(self.response_payload)

    def close(self) -> None:
        self.closed = True


class _FakeInputApi:
    def __init__(self) -> None:
        self.events: list[tuple[Any, ...]] = []

    def click_at(self, x: int, y: int, button: str) -> None:
        self.events.append(("click_at", x, y, button))

    def type_text(self, text: str) -> None:
        self.events.append(("type_text", text))

    def send_hotkey(self, keys: list[int]) -> None:
        self.events.append(("hotkey", keys))


def test_clean_window_title_strips_badges_and_normalizes_browsers():
    assert clean_window_title("(293) YouTube - Google Chrome") == "YouTube on Google Chrome"
    assert clean_window_title("[12] Inbox - Microsoft Edge") == "Inbox on Microsoft Edge"
    assert clean_window_title("(99+) Reddit - Mozilla Firefox") == "Reddit on Firefox"
    assert clean_window_title("Untitled - Notepad") == "Untitled - Notepad"
    assert clean_window_title("   ") == ""


def test_map_normalized_point_offset_and_clamping():
    bounds = (100, 50, 1000, 500)
    assert map_normalized_point(500, 500, bounds) == (600, 300)
    assert map_normalized_point(0, 0, bounds) == (101, 51)
    assert map_normalized_point(1000, 1000, bounds) == (1098, 548)
    with pytest.raises(ValueError):
        map_normalized_point(math.nan, 100, bounds)
    with pytest.raises(ValueError):
        map_normalized_point(1200, 100, bounds)


def test_parse_grounding_response_strict_and_fail_closed():
    assert parse_grounding_response('{"found": true, "x": 250, "y": 400, "label": "First Short"}') == (
        True,
        250.0,
        400.0,
        "First Short",
    )
    fenced = '<think>checking</think>\n```json\n{"found": true, "x": 0.5, "y": 0.25, "label": "Search"}\n```'
    assert parse_grounding_response(fenced) == (True, 500.0, 250.0, "Search")
    assert parse_grounding_response('{"found": false, "reason": "not visible"}')[0] is False
    assert parse_grounding_response("Sorry, I cannot tell.")[0] is False
    assert parse_grounding_response('{"found": true, "x": "bad", "y": 100}')[0] is False
    assert parse_grounding_response('{"found": true, "x": true, "y": 100}')[0] is False


def test_openai_compatible_multimodal_payload():
    conn = _FakeConnection({"choices": [{"message": {"content": "YouTube is open."}}]})
    provider = OpenAICompatibleChatProvider(
        "openrouter",
        "sk-test-1234567890",
        "openai/gpt-4o-mini",
        connection_factory=lambda *_a, **_k: conn,
    )
    out = provider.complete({
        "content": "What is on screen?",
        "system": "Be brief.",
        "image_base64": "AAAA",
        "image_mime": "image/jpeg",
    })
    assert out == "YouTube is open."
    assert conn.last_body is not None
    user_msg = conn.last_body["messages"][1]["content"]
    assert isinstance(user_msg, list)
    assert user_msg[0] == {"type": "text", "text": "What is on screen?"}
    assert user_msg[1]["image_url"]["url"] == "data:image/jpeg;base64,AAAA"

    with pytest.raises(ValueError, match="MIME"):
        provider.complete({"content": "hi", "image_base64": "AA", "image_mime": "image/svg+xml"})
    with pytest.raises(ValueError, match="size"):
        provider.complete({"content": "hi", "image_base64": "A" * 600_001})


def test_gemini_and_local_llama_multimodal_payloads():
    gem_conn = _FakeConnection({"candidates": [{"content": {"parts": [{"text": "A browser."}]}}]})
    gemini = GeminiChatProvider(
        "AIzaTestKey123456",
        "gemini-2.5-flash",
        connection_factory=lambda *_a, **_k: gem_conn,
    )
    assert gemini.complete({
        "content": "Describe screen",
        "system": "Custom system",
        "image_base64": "BBBB",
        "image_mime": "image/jpeg",
    }) == "A browser."
    assert gem_conn.last_body is not None
    assert gem_conn.last_body["system_instruction"]["parts"][0]["text"] == "Custom system"
    parts = gem_conn.last_body["contents"][0]["parts"]
    assert parts[1] == {"inlineData": {"mimeType": "image/jpeg", "data": "BBBB"}}

    loc_conn = _FakeConnection({"choices": [{"message": {"content": "Local description."}}]})
    local = LocalLlamaServer(
        "http://127.0.0.1:8080/v1/chat/completions",
        "SmolVLM2-500M.gguf",
        connection_factory=lambda *_a, **_k: loc_conn,
    )
    assert local.complete({
        "content": "Describe",
        "image_base64": "CCCC",
        "plain_text": True,
    }) == "Local description."
    assert loc_conn.last_body is not None
    assert "response_format" not in loc_conn.last_body
    assert loc_conn.last_body["messages"][1]["content"][1]["image_url"]["url"] == "data:image/jpeg;base64,CCCC"


def test_privacy_gateway_preserves_image_and_redacts_system():
    seen: dict[str, Any] = {}

    class _Provider:
        provider_id = "Test"

        def complete(self, payload: dict[str, Any]) -> str:
            seen.update(payload)
            return "ok"

    req = CloudRequest(
        purpose="Inspect screen",
        content="token=sk-1234567890123456789012",
        data_categories=("on-demand screen capture (in-memory JPEG)",),
        image_base64="DDDD",
        system="password=supersecret",
    )
    assert PrivacyGateway().submit(req, _Provider(), approve=lambda _p, _r: True) == "ok"
    assert seen["image_base64"] == "DDDD"
    assert "[REDACTED_TOKEN]" in seen["content"]
    assert "[REDACTED]" in seen["system"]


def test_click_at_and_click_and_type_bounds_and_actions():
    api = _FakeInputApi()
    res = click_at(50, 80, button="left", bounds=(0, 0, 1000, 600), api=api)
    assert res["message"] == "Clicked."
    assert api.events == [("click_at", 50, 80, "left")]

    api.events.clear()
    res2 = click_and_type(100, 120, "python tutorials", press_enter=True, bounds=(0, 0, 1000, 600), api=api)
    assert res2["message"] == "Done."
    assert api.events == [
        ("click_at", 100, 120, "left"),
        ("type_text", "python tutorials"),
        ("hotkey", [0x0D]),
    ]

    with pytest.raises(ValueError, match="outside screen bounds"):
        click_at(1500, 100, bounds=(0, 0, 1000, 600), api=api)


def test_uia_scoring_and_ordinal_detection():
    assert is_visual_or_ordinal_query("first YouTube Short") is True
    assert is_visual_or_ordinal_query("Close") is False
    assert score_element_match("Close", "Close", 50000) == 1.0
    assert score_element_match("Search", "Search YouTube", 50004) >= 0.88
    assert score_element_match("Subscribe", "Unrelated Button", 50000) == 0.0


def test_vision_permission_gating_and_settings(tmp_path: Path):
    assert "vision" in GRANTABLE_PERMISSIONS
    settings_path = tmp_path / "settings.json"
    s = Settings(granted_permissions=["vision", "mouse"], local_mmproj_file="C:/models/mmproj.gguf")
    s.save(settings_path)
    loaded = Settings.load(settings_path)
    assert loaded.granted_permissions == ["vision", "mouse"]
    assert loaded.local_mmproj_file == "C:/models/mmproj.gguf"

    store = Store(tmp_path / "aira.sqlite3")
    assistant = Assistant(Settings(granted_permissions=["vision"]), store)
    assert assistant.has_permission("vision.inspect_screen") is True
    assert assistant.has_permission("vision.click_target") is False
    assert assistant.has_permission("vision.click_target", {"target": "Search", "type_text": "cats"}) is False
    assert assistant.required_permissions("vision.click_target", {"target": "Search", "type_text": "cats"}) == (
        "vision",
        "mouse",
        "keyboard",
    )


def test_vision_click_target_fail_closed_and_uia_fast_path(tmp_path: Path, monkeypatch: pytest.MonkeyPatch):
    store = Store(tmp_path / "aira.sqlite3")
    settings = Settings(granted_permissions=["vision", "mouse"])
    assistant = Assistant(settings, store)

    class _MockVisionProvider:
        provider_id = "OpenRouter"
        calls = 0

        def complete(self, payload: dict[str, Any]) -> str:
            self.calls += 1
            return '{"found": false, "reason": "not on screen"}'

    cloud = _MockVisionProvider()
    assistant.cloud_provider = cloud

    fake_cap = ScreenCapture(
        jpeg_base64="AAAA",
        bounds=(0, 0, 1000, 500),
        window_title="YouTube on Google Chrome",
        hwnd=123,
        scope="window",
        image_width=1000,
        image_height=500,
    )
    clicks: list[tuple[int, int, str]] = []
    monkeypatch.setattr("aira.assistant.capture_screen", lambda scope="window": fake_cap)
    monkeypatch.setattr("aira.assistant.find_target_window", lambda q="": (123, "YouTube - Google Chrome"))
    monkeypatch.setattr("aira.assistant.focus_window_hwnd", lambda hwnd: (500, 250))
    monkeypatch.setattr("aira.assistant.find_ui_element", lambda hwnd, target: None)
    monkeypatch.setattr(
        "aira.assistant.click_at",
        lambda x, y, button="left", **_kw: (clicks.append((x, y, button)) or {"message": "Clicked."}),
    )

    # Vision says not found -> fail closed, ZERO clicks sent!
    res = assistant._click_target_tool("first YouTube Short")
    assert res["kind"] == "not_found"
    assert clicks == []
    assert cloud.calls == 1

    # UIA fast path hit -> clicks directly with ZERO vision call!
    monkeypatch.setattr("aira.assistant.find_ui_element", lambda hwnd, target: (420, 90, "Sign in"))
    res_uia = assistant._click_target_tool("Sign in")
    assert res_uia["kind"] == "clicked_uia"
    assert clicks == [(420, 90, "left")]
    assert cloud.calls == 1


def test_mmproj_validation_rejects_non_gguf(tmp_path: Path):
    exe = tmp_path / "llama-server.exe"
    exe.write_bytes(b"MZ")
    model = tmp_path / "model.gguf"
    model.write_bytes(b"GGUF")
    bad_proj = tmp_path / "projector.bin"
    bad_proj.write_bytes(b"bad")
    rt = LlamaServerRuntime()
    with pytest.raises(ValueError, match="mmproj"):
        rt.start(exe, model, mmproj=bad_proj, port=18089)


def test_seamless_vision_inspect_returns_description_and_open_falls_through(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
):
    store = Store(tmp_path / "aira.sqlite3")
    settings = Settings(cloud_consent_mode="seamless_chat", granted_permissions=["vision", "mouse"])
    assistant = Assistant(settings, store)

    class _PlannerAndVisionProvider:
        provider_id = "OpenRouter"

        def complete(self, payload: dict[str, Any]) -> str:
            if payload.get("image_base64"):
                return "You have YouTube open showing Shorts."
            content = str(payload.get("content", ""))
            if "first short" in content.casefold():
                return "Handled by seamless planner."
            return json.dumps({
                "tool": "vision.inspect_screen",
                "arguments": {"question": "What is on my screen?"},
                "reply": "",
            })

    assistant.cloud_provider = _PlannerAndVisionProvider()
    fake_cap = ScreenCapture(
        jpeg_base64="AAAA",
        bounds=(0, 0, 1000, 500),
        window_title="YouTube on Google Chrome",
        hwnd=123,
        scope="window",
        image_width=1000,
        image_height=500,
    )
    monkeypatch.setattr("aira.assistant.capture_screen", lambda scope="window": fake_cap)
    monkeypatch.setattr("aira.assistant.discover_apps", list)

    reply = assistant.ask("I think you can see my screen, check your abilities.")
    assert reply == "You have YouTube open showing Shorts."
    assert "couldn't complete" not in reply.casefold()

    fallthrough = assistant.ask("open the first short")
    assert fallthrough == "Handled by seamless planner."
    assert "application catalogue" not in fallthrough.casefold()


def test_parse_agent_step_response_and_safety():
    assert parse_agent_step_response('{"action":"click","x":500,"y":250,"label":"Add"}') == {
        "action": "click",
        "x": 500.0,
        "y": 250.0,
        "button": "left",
        "label": "Add",
    }
    typed = parse_agent_step_response(
        '```json\n{"action":"click_and_type","x":0.4,"y":0.5,"text":"testing","press_enter":true,"label":"Title"}\n```'
    )
    assert typed["action"] == "click_and_type"
    assert typed["x"] == 400.0
    assert typed["y"] == 500.0
    assert typed["text"] == "testing"
    assert typed["press_enter"] is True
    assert parse_agent_step_response('{"action":"hotkey","keys":"alt+f4"}')["action"] == "ask_user"
    assert parse_agent_step_response("garbage")["action"] == "ask_user"


def test_perform_vision_task_ack_and_empty_inspect(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
):
    store = Store(tmp_path / "aira.sqlite3")
    settings = Settings(cloud_consent_mode="seamless_chat", granted_permissions=["vision", "mouse", "keyboard"])
    assistant = Assistant(settings, store)

    assert assistant.required_permissions("vision.perform_task") == ("vision", "mouse", "keyboard")
    assert assistant._is_proposable_r3_step("vision.inspect_screen", {}) is True

    responses = iter([
        '{"action":"click","x":100,"y":200,"label":"Add button"}',
        '{"action":"click_and_type","x":300,"y":400,"text":"testing","press_enter":true,"label":"Task title"}',
        '{"action":"done","message":"Added reminder testing."}',
    ])

    class _AgentProvider:
        provider_id = "OpenRouter"
        calls = 0

        def complete(self, payload: dict[str, Any]) -> str:
            self.calls += 1
            return next(responses)

    cloud = _AgentProvider()
    assistant.cloud_provider = cloud

    # Short acknowledgment returns immediately without calling cloud provider!
    assert assistant.ask("Okay.") == "Standing by."
    assert cloud.calls == 0

    fake_cap = ScreenCapture(
        jpeg_base64="AAAA",
        bounds=(0, 0, 1000, 500),
        window_title="DeskTasks",
        hwnd=77,
        scope="window",
        image_width=1000,
        image_height=500,
    )
    events: list[tuple[Any, ...]] = []
    monkeypatch.setattr("aira.assistant.capture_screen", lambda scope="window": fake_cap)
    monkeypatch.setattr("aira.assistant.click_at", lambda x, y, button="left", **_k: events.append(("click", x, y)))
    monkeypatch.setattr(
        "aira.assistant.click_and_type",
        lambda x, y, text, press_enter=False, **_k: events.append(("type", x, y, text, press_enter)),
    )

    result = assistant._perform_vision_task_tool("Add a reminder named testing")
    assert result["kind"] == "task_done"
    assert result["steps"] == 2
    assert result["message"] == "Added reminder testing."
    assert events == [
        ("click", 100, 100),
        ("type", 300, 200, "testing", True),
    ]
