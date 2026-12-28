from PySide6.QtWidgets import QApplication

from aira.config import Settings
from aira.lifecycle import SingleInstanceGuard
from aira.qt_app import AiraWindow


def test_settings_page_builds_with_english_wake_bundle_controls(tmp_path, monkeypatch):
    monkeypatch.setenv("QT_QPA_PLATFORM", "offscreen")
    monkeypatch.setenv("LOCALAPPDATA", str(tmp_path))
    data = tmp_path / "AIRA"
    data.mkdir()
    Settings(wake_word_enabled=False, start_with_windows=False).save(data / "settings.json")
    monkeypatch.setattr(AiraWindow, "_write_startup", lambda _self, _enabled: None)
    monkeypatch.setattr(AiraWindow, "refresh_apps", lambda _self: None)
    monkeypatch.setattr(AiraWindow, "_setup_tray", lambda _self: None)

    app = QApplication.instance() or QApplication([])
    window = AiraWindow(SingleInstanceGuard(platform="linux"))
    try:
        assert window.windowTitle() == "AIRA · Personal Assistant"
        assert window.wake_manifest.placeholderText() == "Validated AYRA wake model bundle"
        assert window.wake_check.text() == "Enable AYRA / Hey AYRA wake standby automatically"
    finally:
        window.close()
        app.processEvents()
