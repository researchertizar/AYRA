from PySide6.QtWidgets import QApplication, QMessageBox

from aira.config import Settings
from aira.lifecycle import SingleInstanceGuard
from aira.qt_app import AiraWindow
from aira.voice.audio_capture import AudioRecorder


def test_settings_microphone_selector_persists_choice_and_defaults_to_system(tmp_path, monkeypatch):
    monkeypatch.setenv("QT_QPA_PLATFORM", "offscreen")
    monkeypatch.setenv("LOCALAPPDATA", str(tmp_path))
    data = tmp_path / "AIRA"
    data.mkdir()
    Settings(wake_word_enabled=False, start_with_windows=False).save(data / "settings.json")
    monkeypatch.setattr(AiraWindow, "_write_startup", lambda _self, _enabled: None)
    monkeypatch.setattr(AiraWindow, "refresh_apps", lambda _self: None)
    monkeypatch.setattr(AiraWindow, "_setup_tray", lambda _self: None)
    monkeypatch.setattr(QMessageBox, "information", staticmethod(lambda *_args, **_kwargs: QMessageBox.StandardButton.Ok))
    monkeypatch.setattr(
        AudioRecorder,
        "list_input_devices",
        staticmethod(lambda: [
            {"index": 1, "name": "Internal Microphone (Conexant ISST Audio)", "channels": 2},
            {"index": 18, "name": "Headset (Nirvana Zenith Pro)", "channels": 1},
        ]),
    )

    app = QApplication.instance() or QApplication([])
    window = AiraWindow(SingleInstanceGuard(platform="linux"))
    try:
        assert window.mic_device_combo.currentData() is None
        assert window.mic_device_combo.itemText(0) == "System default"
        assert window.mic_device_combo.count() == 3

        window.mic_device_combo.setCurrentIndex(1)
        window.save_settings()
        reloaded = Settings.load(data / "settings.json")
        assert reloaded.microphone_device == 1

        window.mic_device_combo.setCurrentIndex(0)
        window.save_settings()
        reloaded = Settings.load(data / "settings.json")
        assert reloaded.microphone_device is None
    finally:
        window.close()
        app.processEvents()
