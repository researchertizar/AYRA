from PySide6.QtWidgets import QApplication, QMessageBox

from aira.config import Settings
from aira.lifecycle import SingleInstanceGuard
from aira.qt_app import AiraWindow
from aira.store import Store


def _make_window(tmp_path, monkeypatch, settings=None):
    monkeypatch.setenv("QT_QPA_PLATFORM", "offscreen")
    monkeypatch.setenv("LOCALAPPDATA", str(tmp_path))
    data = tmp_path / "AIRA"
    data.mkdir(exist_ok=True)
    (settings or Settings(wake_word_enabled=False, start_with_windows=False)).save(data / "settings.json")
    monkeypatch.setattr(AiraWindow, "_write_startup", lambda _self, _enabled: None)
    monkeypatch.setattr(AiraWindow, "refresh_apps", lambda _self: None)
    monkeypatch.setattr(AiraWindow, "_setup_tray", lambda _self: None)
    app = QApplication.instance() or QApplication([])
    window = AiraWindow(SingleInstanceGuard(platform="linux"))
    return app, window


def test_cloud_approval_preview_strips_ask_online_ai_prefix(tmp_path, monkeypatch):
    app, window = _make_window(tmp_path, monkeypatch)
    seen_prompts = []
    try:
        window.settings.cloud_provider = "openrouter"
        window.settings.cloud_model = "demo-model"

        class _FakeSecrets:
            def get(self, _name):
                return "sk-fake-secret"

        window.credentials = _FakeSecrets()
        monkeypatch.setattr(
            QMessageBox,
            "question",
            staticmethod(lambda _parent, _title, text, *_args: seen_prompts.append(text) or QMessageBox.StandardButton.No),
        )
        window.input.setPlainText("ask online ai explain tides")
        window.send()
        assert len(seen_prompts) == 1
        assert "explain tides" in seen_prompts[0]
        assert "online ai explain tides" not in seen_prompts[0]
    finally:
        window.close()
        app.processEvents()


def test_navigation_accessibility_and_cancel_controls(tmp_path, monkeypatch):
    app, window = _make_window(tmp_path, monkeypatch)
    try:
        window._navigate(2)
        assert [btn.isChecked() for btn in window.nav_buttons] == [False, False, True, False]
        assert window.input.accessibleName()
        assert window.send_button.accessibleName()
        assert window.mic_button.accessibleName()
        assert window.cancel_background_button.accessibleName()
        assert not window.cancel_background_button.isEnabled()

        window.background_cancel.clear()
        window.cancel_background_work()
        assert window.background_cancel.is_set()
    finally:
        window.close()
        app.processEvents()


def test_diagnostics_report_and_startup_file_recovery(tmp_path, monkeypatch):
    approved = tmp_path / "approved"
    approved.mkdir()
    src = approved / "before.txt"
    dst = approved / "after.txt"
    dst.write_text("ok", encoding="utf-8")

    data = tmp_path / "AIRA"
    data.mkdir()
    store = Store(data / "aira.sqlite3")
    store.record_file_operation("op-startup-1", "move", str(src), str(dst), "prepared")
    store.close()

    settings = Settings(wake_word_enabled=False, start_with_windows=False, approved_roots=[str(approved)])
    app, window = _make_window(tmp_path, monkeypatch, settings=settings)
    try:
        record = window.store.get_file_operation("op-startup-1")
        assert record is not None
        assert record["status"] == "completed"

        report = window.diagnostics_report()
        assert "Python:" in report
        assert "Log file:" in report
        assert window.log_path.is_file()
    finally:
        window.close()
        app.processEvents()


def test_seamless_cloud_without_key_does_not_crash_and_mute_cancels_pending_capture(tmp_path, monkeypatch):
    settings = Settings(
        wake_word_enabled=False,
        start_with_windows=False,
        cloud_consent_mode="seamless_chat",
        cloud_provider="gemini",
        cloud_model="gemini-2.5-flash",
    )
    app, window = _make_window(tmp_path, monkeypatch, settings=settings)
    try:
        # Must not raise TypeError when no API key is stored
        class _EmptyCreds:
            def get(self, _name): return None
        window.credentials = _EmptyCreds()
        window._prepare_cloud_silent()
        assert window.assistant.cloud_provider is None

        # Muting while model-release voice capture is pending must cancel capture
        started = []
        monkeypatch.setattr(window, "_begin_voice_capture", lambda auto=False: started.append(auto))
        window.voice_capture_pending = True
        window.toggle_mute(False)  # muted
        assert not window.voice_capture_pending
        window._background_done("model-stopped-for-voice", "")
        assert started == []

        # Stale tts-finished generation must be ignored
        window._tts_generation = 5
        window._is_speaking = True
        window._background_done("tts-finished:4", "")
        assert window._is_speaking is True
        window._background_done("tts-finished:5", "")
        assert window._is_speaking is False
    finally:
        window.close()
        app.processEvents()
