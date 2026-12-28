from __future__ import annotations

import gc
import hashlib
import importlib.util
import os
import platform
import sys
import threading
import urllib.request
import uuid
from pathlib import Path
from urllib.parse import urlsplit

from PySide6.QtCore import (
    QEasingCurve,
    QObject,
    QPropertyAnimation,
    QSize,
    Qt,
    QThread,
    QTimer,
    Signal,
)
from PySide6.QtGui import QAction, QIcon, QKeySequence, QPixmap, QShortcut
from PySide6.QtWidgets import (
    QApplication,
    QCheckBox,
    QComboBox,
    QDialog,
    QDialogButtonBox,
    QFileDialog,
    QFrame,
    QGraphicsOpacityEffect,
    QHBoxLayout,
    QInputDialog,
    QLabel,
    QLineEdit,
    QListWidget,
    QMainWindow,
    QMenu,
    QMessageBox,
    QPlainTextEdit,
    QPushButton,
    QScrollArea,
    QStackedWidget,
    QSystemTrayIcon,
    QVBoxLayout,
    QWidget,
)

from .assistant import Assistant
from .config import Settings, data_directory
from .document_index import DocumentIndex
from .filesystem import FileOperationService
from .input_actions import describe_input_action
from .lifecycle import SingleInstanceGuard, WindowsStartupManager
from .local_runtime import LlamaServerRuntime
from .logging_setup import (
    close_logging,
    configure_logging,
    install_excepthook,
    log_event,
    read_recent_logs,
)
from .nlu import is_closing_phrase
from .ocr import _find_tesseract, ocr_document
from .privacy.gateway import CloudRequest
from .providers.chat_completion import (
    CLOUD_MODEL_PRESETS,
    GeminiChatProvider,
    OpenAICompatibleChatProvider,
    looks_like_api_key,
    probe_cloud_connection,
)
from .secrets import CredentialSecretStore
from .skills import get_system_vitals
from .store import Store
from .tools import (
    AppEntry,
    discover_apps,
    extract_document,
    launch_app,
    register_app,
    search_files,
    within_roots,
)
from .ui.hud_overlay import JarvisHudOverlay
from .ui.native_win import GlobalHotkeyFilter, apply_native_window_chrome
from .ui.widgets import JarvisOrbWidget, TelemetryGaugePill, VoiceWaveformBar
from .voice.audio_capture import AudioRecorder
from .voice.stt import FasterWhisperRecognizer
from .voice.tts import PiperSynthesizer
from .voice.wakeword import OpenWakeWordDetector, WakeWordListener, load_wake_manifest
from .windows_actions import WINDOWS_ACTIONS

STYLE = """
QWidget { background:#090b10; color:#ecf1f8; font-family:'Segoe UI Variable','Segoe UI'; font-size:10pt; }
QFrame#sidebar { background:#0e1118; border-right:1px solid #1b2230; }
QLabel#brand { color:#f8fafc; font-size:19pt; font-weight:700; letter-spacing:1.6px; }
QLabel#muted { color:#7f8a9f; font-size:9pt; }
QLabel#title { color:#f8fafc; font-size:17pt; font-weight:650; }
QLabel#state { color:#38bdf8; font-weight:600; font-size:9pt; }
QPushButton { background:#141925; border:1px solid #242d40; border-radius:10px; padding:7px 13px; color:#e2e8f0; }
QPushButton:hover { background:#1c2333; border-color:#38bdf8; }
QPushButton:pressed { background:#101520; padding-top:8px; padding-bottom:6px; }
QPushButton:disabled { background:#0f121a; color:#4f5666; border-color:#1a1f2b; }
QPushButton:focus, QLineEdit:focus, QPlainTextEdit:focus, QListWidget:focus, QComboBox:focus, QCheckBox:focus {
    border:1.5px solid #38bdf8;
}
QPushButton#primary { background:#38bdf8; border:1.5px solid transparent; color:#07111a; font-weight:700; padding:8px 16px; border-radius:10px; }
QPushButton#primary:hover { background:#67d0ff; }
QPushButton#primary:pressed { background:#22a5e0; padding-top:9px; padding-bottom:7px; }
QPushButton#primary:focus { border:1.5px solid #e0f2fe; }
QPushButton#nav { text-align:left; padding:9px 12px; background:transparent; border:1.5px solid transparent; border-radius:9px; color:#8f9bb0; font-weight:500; }
QPushButton#nav:hover { background:#141a27; color:#eef2f8; }
QPushButton#nav:checked { background:#162235; border-left:2px solid #38bdf8; color:#ffffff; font-weight:600; }
QPushButton#nav:focus { border:1.5px solid #38bdf8; }
QLineEdit, QPlainTextEdit, QListWidget, QComboBox { background:#10141e; border:1px solid #21293a; border-radius:10px; padding:8px 11px; selection-background-color:#0284c7; }
QListWidget::item { padding:7px 9px; border-radius:6px; }
QListWidget::item:selected { background:#162740; color:#e0f2fe; }
QCheckBox { spacing:9px; padding:3px 4px; border:1.5px solid transparent; border-radius:6px; color:#d2dceb; }
QFrame#card { background:#10141f; border:1px solid #1d2536; border-radius:16px; }
QFrame#settingsCard { background:#0f131d; border:1px solid #1c2536; border-radius:14px; }
QLabel#cardTitle { color:#f4f6fa; font-size:10.8pt; font-weight:650; background:transparent; }
QLabel#fieldLabel { color:#8e9cb2; font-size:8.8pt; font-weight:500; background:transparent; }
QPushButton#subtab { background:transparent; border:1px solid transparent; border-radius:9px; padding:6px 12px; color:#8f9bb0; font-weight:500; font-size:9.3pt; }
QPushButton#subtab:hover { background:#141a27; color:#eef2f8; }
QPushButton#subtab:checked { background:#162235; border-color:#2b4363; color:#e0f2fe; font-weight:600; }
QLabel#badgeOk { background:#0d2c24; color:#34d399; border:1px solid #1c5a46; border-radius:8px; padding:3px 9px; font-size:8.6pt; font-weight:600; }
QLabel#badgeWarn { background:#2a2112; color:#fbbf24; border:1px solid #523e1b; border-radius:8px; padding:3px 9px; font-size:8.6pt; font-weight:600; }
QLabel#badgeErr { background:#2d1419; color:#f87171; border:1px solid #5c242f; border-radius:8px; padding:3px 9px; font-size:8.6pt; font-weight:600; }
QLabel#bubble-user { background:#172236; border:1px solid #243552; border-radius:14px; padding:11px 15px; color:#f4f8ff; }
QLabel#bubble-ai { background:#10141f; border:1px solid #1c2434; border-left:2.5px solid #38bdf8; border-radius:12px; padding:11px 15px; color:#dce4f2; }
QScrollBar:vertical { width:7px; background:transparent; }
QScrollBar::handle:vertical { background:#253044; border-radius:3.5px; min-height:28px; }
QScrollBar::handle:vertical:hover { background:#38bdf8; }
QScrollBar::add-line:vertical, QScrollBar::sub-line:vertical { height:0px; }
"""


def _asset_path(name: str) -> Path:
    base = Path(getattr(sys, "_MEIPASS", Path(__file__).resolve().parents[1]))
    frozen_candidate = base / "aira" / "assets" / name
    if frozen_candidate.is_file():
        return frozen_candidate
    return Path(__file__).resolve().parent / "assets" / name


def _load_icon(name: str) -> QIcon:
    path = _asset_path(name)
    return QIcon(str(path)) if path.is_file() else QIcon()


def _load_pixmap(name: str, size: int) -> QPixmap:
    path = _asset_path(name)
    if not path.is_file():
        return QPixmap()
    pix = QPixmap(str(path))
    if pix.isNull():
        return pix
    return pix.scaled(size, size, Qt.AspectRatioMode.KeepAspectRatio, Qt.TransformationMode.SmoothTransformation)


class TaskWorker(QObject):
    done = Signal(str, str, bool)
    model_state = Signal(str)

    def __init__(self, assistant: Assistant, prompt: str, consent: bool, runtime: LlamaServerRuntime,
                 runtime_path: str, model_path: str, approved_actions: set[str] | None = None,
                 mmproj_path: str = ""):
        super().__init__()
        self.assistant = assistant
        self.prompt = prompt
        self.consent = consent
        self.runtime = runtime
        self.runtime_path = runtime_path
        self.model_path = model_path
        self.mmproj_path = mmproj_path
        self.approved_actions = approved_actions or set()

    def run(self):
        used_model = False
        startup_error = ""
        try:
            if self.assistant.needs_local_model(self.prompt) and self.assistant.settings.local_llm_enabled:
                from .providers.chat_completion import LocalLlamaServer
                if not self.runtime.running:
                    if not self.runtime_path or not self.model_path:
                        raise RuntimeError("Select the llama.cpp runtime and small GGUF model in Settings first.")
                    self.model_state.emit("Loading local model · first reply may take a little longer…")
                    endpoint = urlsplit(self.assistant.settings.local_llm_url)
                    port = endpoint.port or 8080
                    mmproj = Path(self.mmproj_path) if self.mmproj_path.strip() else None
                    self.runtime.start(
                        Path(self.runtime_path), Path(self.model_path), mmproj=mmproj, port=port, threads=2
                    )
                # Always keep LocalLlamaServer synced with the active runtime's session API key.
                self.assistant.local_provider = LocalLlamaServer(
                    self.assistant.settings.local_llm_url,
                    Path(self.model_path).name if self.model_path else self.assistant.settings.local_llm_model,
                    api_key=getattr(self.runtime, "api_key", ""),
                )
                self.assistant.local_mmproj_enabled = bool(getattr(self.runtime, "mmproj_loaded", False))
                used_model = True
        except Exception as exc:  # noqa: BLE001 - worker boundary prevents unhandled thread crash
            startup_error = f"{type(exc).__name__}: {exc}"
        self.assistant.local_model_error = startup_error
        if startup_error:
            self.assistant.local_provider = None
            self.assistant.local_mmproj_enabled = False
        try:
            answer = self.assistant.ask(
                self.prompt,
                cloud_consent=(lambda _provider, _request: self.consent) if self.consent else None,
                approved_actions=self.approved_actions,
            )
        except Exception as exc:  # noqa: BLE001 - worker boundary turns unexpected errors into safe status
            answer = f"The request failed safely ({type(exc).__name__})."
        self.done.emit(answer, "", used_model)


class DownloadWorker(QObject):
    progress = Signal(int)
    done = Signal(str, str)

    def __init__(self, url: str, target: Path, expected_sha256: str):
        super().__init__()
        self.url, self.target, self.expected_sha256 = url, target, expected_sha256

    def run(self):
        temp = self.target.with_suffix(self.target.suffix + ".part")
        try:
            request = urllib.request.Request(self.url, headers={"User-Agent": "AIRA-Personal-Assistant"})
            with urllib.request.urlopen(request, timeout=45) as response, temp.open("wb") as out:
                total = int(response.headers.get("Content-Length", "0"))
                received = 0
                while True:
                    chunk = response.read(1024 * 1024)
                    if not chunk:
                        break
                    out.write(chunk)
                    received += len(chunk)
                    if total:
                        self.progress.emit(min(100, received * 100 // total))
            if temp.stat().st_size < 100_000_000:
                raise RuntimeError("Downloaded model is unexpectedly small; it was not installed.")
            digest = hashlib.sha256()
            with temp.open("rb") as model_file:
                for chunk in iter(lambda: model_file.read(8 * 1024 * 1024), b""):
                    digest.update(chunk)
            if digest.hexdigest().casefold() != self.expected_sha256.casefold():
                raise RuntimeError("Downloaded model checksum does not match the pinned release; the file was discarded.")
            temp.replace(self.target)
            self.done.emit(str(self.target), "")
        except Exception as exc:  # noqa: BLE001 - worker boundary cleans up partial download on error
            try:
                temp.unlink(missing_ok=True)
            except OSError:
                pass
            self.done.emit("", f"{type(exc).__name__}: {exc}")


class WhisperDownloadWorker(QObject):
    done = Signal(str, str)
    MODEL_REVISION = "0d3d19a32d3338f10357c0889762bd8d64bbdeba"
    MODEL_SHA256 = "1a5afae06a4db91c975c9a9d78be5cc110ee4ea022ad57d55492e4550e936b2a"

    def __init__(self, target: Path):
        super().__init__(); self.target = target

    def run(self):
        try:
            from huggingface_hub import snapshot_download
            repo = "Systran/faster-whisper-tiny.en"
            path = snapshot_download(repo_id=repo, revision=self.MODEL_REVISION, local_dir=str(self.target),
                                    allow_patterns=["config.json", "model.bin", "tokenizer.json", "vocabulary.*", "preprocessor_config.json"])
            weights = Path(path) / "model.bin"
            digest = hashlib.sha256()
            with weights.open("rb") as model_file:
                for chunk in iter(lambda: model_file.read(1024 * 1024), b""):
                    digest.update(chunk)
            if digest.hexdigest().casefold() != self.MODEL_SHA256:
                weights.unlink(missing_ok=True)
                raise RuntimeError("Whisper model checksum failed; the model was removed.")
            self.done.emit(str(Path(path).resolve()), "")
        except Exception as exc:  # noqa: BLE001 - worker boundary reports download failure safely
            self.done.emit("", f"{type(exc).__name__}: {exc}")


class PiperVoiceDownloadWorker(QObject):
    done = Signal(str, str)
    MODEL_REVISION = "cf910fb59f1d79ab3b625a63993a108751c6c25d"
    MODEL_SHA256 = "abf4b998e34045cbd00eaf050de2de620f81ded6eb8b85a24b022a1c2b3f08d2"
    VOICE_PATH = "en/en_US/joe/medium"

    def __init__(self, target: Path):
        super().__init__()
        self.target = target

    def run(self):
        try:
            from huggingface_hub import snapshot_download

            repo_path = f"{self.VOICE_PATH}/en_US-joe-medium.onnx"
            path = snapshot_download(
                repo_id="rhasspy/piper-voices",
                revision=self.MODEL_REVISION,
                local_dir=str(self.target),
                allow_patterns=[f"{self.VOICE_PATH}/*"],
            )
            voice = Path(path) / repo_path
            digest = hashlib.sha256()
            with voice.open("rb") as model_file:
                for chunk in iter(lambda: model_file.read(1024 * 1024), b""):
                    digest.update(chunk)
            if digest.hexdigest().casefold() != self.MODEL_SHA256:
                voice.unlink(missing_ok=True)
                raise RuntimeError("English voice checksum failed; the model was removed.")
            card = voice.parent / "MODEL_CARD"
            if not card.is_file() or "License: CC0" not in card.read_text(encoding="utf-8"):
                raise RuntimeError("The downloaded voice model card did not match the pinned CC0 voice.")
            self.done.emit(str(voice.resolve()), "")
        except Exception as exc:  # noqa: BLE001 - worker boundary reports voice download failure safely
            self.done.emit("", f"{type(exc).__name__}: {exc}")


class FunctionWorker(QObject):
    done = Signal(object, str)

    def __init__(self, callback):
        super().__init__(); self.callback = callback

    def run(self):
        try: self.done.emit(self.callback(), "")
        except Exception as exc: self.done.emit(None, f"{type(exc).__name__}: {exc}")  # noqa: BLE001 - worker boundary


class WakeStartWorker(QObject):
    """Load wake models and open the microphone away from Qt's UI thread."""
    done = Signal(object, str, int)

    def __init__(self, start_callback, generation: int):
        super().__init__()
        self.start_callback = start_callback
        self.generation = generation

    def run(self):
        try:
            self.done.emit(self.start_callback(), "", self.generation)
        except Exception as exc:  # noqa: BLE001 - worker boundary reports wake startup failure
            self.done.emit(None, f"{type(exc).__name__}: {exc}", self.generation)


class AiraWindow(QMainWindow):
    background_result = Signal(str, str)
    voice_capture_done = Signal()
    voice_no_speech = Signal()
    audio_level_signal = Signal(float)
    timer_fired = Signal(str, str)
    stop_speaking_requested = Signal()
    MODEL_URL = "https://huggingface.co/ggml-org/Qwen3.5-0.8B-GGUF/resolve/4c11520cef475dd40ed72ec4a1e68b26721bd769/Qwen3.5-0.8B-Q4_0.gguf"
    MODEL_SHA256 = "57d1997790d1744fba5b40a7317df71ea5e2acee28c47e78f0cce39c0703f8cf"

    def __init__(self, guard: SingleInstanceGuard):
        super().__init__()
        self.guard = guard
        self.data = data_directory()
        self.data.mkdir(parents=True, exist_ok=True)
        self.logger, self.log_path = configure_logging(self.data / "logs")
        install_excepthook(self.logger)
        self.llama_log_path = self.data / "logs" / "llama-server.log"
        log_event(self.logger, "app", f"AIRA starting (Python {platform.python_version()}, OS {platform.system()})")
        self.settings_path = self.data / "settings.json"
        self.settings = Settings.load(self.settings_path)
        self.store = Store(self.data / "aira.sqlite3")
        if self.settings.approved_roots:
            try:
                recovered = FileOperationService(self.settings.approved_roots, self.store).recover_pending()
                if recovered:
                    log_event(self.logger, "recovery", f"Reconciled {len(recovered)} pending file operations")
            except (OSError, ValueError) as exc:
                log_event(self.logger, "recovery", f"Startup file recovery skipped: {type(exc).__name__}")
        self.assistant = Assistant(self.settings, self.store)
        self.assistant.timers.on_fire = lambda tid, label: self.timer_fired.emit(tid, label) if not self._closing else None
        self.assistant.on_stop_speaking = self.stop_speaking_requested.emit
        self.runtime = LlamaServerRuntime(log_path=self.llama_log_path)
        self.model_idle_timer = QTimer(self)
        self.model_idle_timer.setSingleShot(True)
        self.model_idle_timer.setInterval(5 * 60 * 1000)
        self.model_idle_timer.timeout.connect(self._unload_idle_model)
        self.voice_idle_timer = QTimer(self)
        self.voice_idle_timer.setSingleShot(True)
        self.voice_idle_timer.setInterval(3 * 60 * 1000)
        self.voice_idle_timer.timeout.connect(self._unload_idle_voice_models)
        self.recorder: AudioRecorder | None = None
        self.voice_auto_send = False
        self._last_prompt_was_voice = False
        self._speak_this_reply = False
        self._last_prompt_text = ""
        self.voice_capture_pending = False
        self.live_conversation_active = False
        self._is_speaking = False
        self._tts_generation = 0
        self._stt_busy = False
        self.capture_timer = QTimer(self)
        self.capture_timer.setSingleShot(True)
        self.capture_timer.timeout.connect(self.finish_voice_capture)
        self.voice_capture_done.connect(self.finish_voice_capture)
        self.voice_no_speech.connect(self._on_voice_no_speech)
        self.audio_level_signal.connect(self._on_audio_level)
        self.timer_fired.connect(self._on_timer_fired)
        self.stop_speaking_requested.connect(self.stop_speaking)
        self.wake_listener: WakeWordListener | None = None
        self.wake_start_thread: QThread | None = None
        self.wake_start_worker: WakeStartWorker | None = None
        self.wake_generation = 0
        self.wake_start_cancel: threading.Event | None = None
        self.worker_thread: QThread | None = None
        self.download_thread: QThread | None = None
        self.background_thread: QThread | None = None
        self._active_workers: set[tuple[QThread, QObject]] = set()
        self._closing = False
        self._starting_local_model = False
        self._pending_runtime_paths: tuple[str, str] | None = None
        self._tts_synthesizer: PiperSynthesizer | None = None
        self._tts_model_loaded: str = ""
        self._stt_recognizer: FasterWhisperRecognizer | None = None
        self._stt_model_dir_loaded: str = ""
        self.background_cancel = threading.Event()
        self.apps: list[AppEntry] = []
        self.app_catalog_loading = False
        self.file_paths: list[Path] = []
        self.credentials: CredentialSecretStore | None = None
        self.force_exit = False
        self.background_result.connect(self._background_done)
        self.mic_muted = not self.settings.wake_word_enabled
        self.setWindowTitle("AIRA · Personal Assistant")
        app_icon = _load_icon("aira.ico")
        if not app_icon.isNull():
            self.setWindowIcon(app_icon)
        self.resize(1240, 790)
        self.setMinimumSize(900, 620)
        self.setStyleSheet(STYLE)
        self.hud = JarvisHudOverlay()
        self.hud.prompt_submitted.connect(self._send_from_hud)
        self.hud.orb_clicked.connect(self._on_orb_clicked)
        self.hud.live_toggled.connect(self.toggle_live_conversation)
        self.hud.expand_requested.connect(self._show_command_center)
        self.hud.dismissed.connect(self._on_hud_dismissed)
        self._build_ui()
        apply_native_window_chrome(self)
        self.hotkey_filter = GlobalHotkeyFilter(self._toggle_hud, hotkey=self.settings.hud_hotkey)
        app_inst = QApplication.instance()
        if app_inst is not None and self.hotkey_filter.register():
            app_inst.installNativeEventFilter(self.hotkey_filter)
        self.vitals_timer = QTimer(self)
        self.vitals_timer.setInterval(5000)
        self.vitals_timer.timeout.connect(self._refresh_vitals)
        self._refresh_vitals()
        self._bind_shortcuts()
        if self.settings.wake_word_enabled:
            self.mic_button.setChecked(True)
            self.mic_button.setText("●  Mic starting · Mute")
        self._load_history()
        self.refresh_apps()
        if self.settings.cloud_consent_mode == "seamless_chat":
            self._prepare_cloud_silent()
        self._update_local_status()
        self._setup_tray()
        if self.settings.wake_word_enabled:
            QTimer.singleShot(500, self.start_wake)
        if sys.platform == "win32":
            try:
                self._write_startup(self.settings.start_with_windows)
            except OSError as exc:
                self.set_state(f"Startup registration unavailable: {exc}", error=True)

    def _build_ui(self):
        central = QWidget()
        root = QHBoxLayout(central)
        root.setContentsMargins(0, 0, 0, 0)
        root.setSpacing(0)
        sidebar = QFrame(objectName="sidebar")
        sidebar.setFixedWidth(220)
        side = QVBoxLayout(sidebar)
        side.setContentsMargins(18, 23, 18, 18)
        brand_row = QHBoxLayout()
        brand_row.setSpacing(10)
        brand_badge = QLabel()
        badge_pix = _load_pixmap("aira_logo.png", 34)
        if not badge_pix.isNull():
            brand_badge.setPixmap(badge_pix)
            brand_badge.setFixedSize(34, 34)
            brand_row.addWidget(brand_badge)
        brand = QLabel("AIRA", objectName="brand")
        brand_row.addWidget(brand)
        brand_row.addStretch(1)
        side.addLayout(brand_row)
        side.addWidget(QLabel("LOCAL PERSONAL ASSISTANT", objectName="muted"))
        side.addSpacing(30)
        self.stack = QStackedWidget()
        self.nav_buttons = []
        nav_items = (
            ("Assistant", "nav_assistant.png"),
            ("Applications", "nav_apps.png"),
            ("Files", "nav_files.png"),
            ("Settings", "nav_settings.png"),
        )
        for index, (label, icon_name) in enumerate(nav_items):
            button = QPushButton("  " + label, objectName="nav")
            icon = _load_icon(icon_name)
            if not icon.isNull():
                button.setIcon(icon)
                button.setIconSize(QSize(18, 18))
            button.setCheckable(True)
            button.setAccessibleName(f"Navigate to {label}")
            button.clicked.connect(lambda _checked=False, i=index: self._navigate(i))
            side.addWidget(button)
            self.nav_buttons.append(button)
        side.addStretch(1)
        vitals_box = QFrame(objectName="card")
        vitals_layout = QVBoxLayout(vitals_box)
        vitals_layout.setContentsMargins(11, 9, 11, 9)
        vitals_layout.setSpacing(6)
        self.cpu_gauge = TelemetryGaugePill("CPU", "#60a5fa", vitals_box)
        self.ram_gauge = TelemetryGaugePill("RAM", "#34d399", vitals_box)
        self.bat_gauge = TelemetryGaugePill("POWER", "#94a3b8", vitals_box)
        vitals_layout.addWidget(self.cpu_gauge)
        vitals_layout.addWidget(self.ram_gauge)
        vitals_layout.addWidget(self.bat_gauge)
        side.addWidget(vitals_box)
        side.addSpacing(8)
        self.side_status = QLabel("● Ready", objectName="state")
        side.addWidget(self.side_status)
        root.addWidget(sidebar)

        body = QWidget()
        body_layout = QVBoxLayout(body)
        body_layout.setContentsMargins(28, 20, 28, 22)
        top = QHBoxLayout()
        top.setSpacing(8)
        self.page_title = QLabel("Assistant", objectName="title")
        top.addWidget(self.page_title)
        top.addStretch(1)
        self.status = QLabel("Ready", objectName="state")
        top.addWidget(self.status)
        top.addSpacing(6)
        self.hud_button = QPushButton("HUD")
        self.hud_button.setToolTip("Summon floating HUD (Alt+Space)")
        self.hud_button.setAccessibleName("Toggle floating HUD")
        self.hud_button.clicked.connect(self._toggle_hud)
        top.addWidget(self.hud_button)
        self.live_talk_button = QPushButton("Live Talk")
        self.live_talk_button.setToolTip("Continuous voice conversation (Ctrl+L)")
        self.live_talk_button.setAccessibleName("Toggle live continuous voice conversation")
        self.live_talk_button.setCheckable(True)
        self.live_talk_button.clicked.connect(self.toggle_live_conversation)
        top.addWidget(self.live_talk_button)
        self.mic_button = QPushButton("●  Mic")
        self.mic_button.setAccessibleName("Toggle microphone mute")
        self.mic_button.setCheckable(True)
        self.mic_button.clicked.connect(self.toggle_mute)
        top.addWidget(self.mic_button)
        self.stop_speaking_button = QPushButton("Stop")
        self.stop_speaking_button.setAccessibleName("Stop speech output")
        self.stop_speaking_button.setVisible(False)
        self.stop_speaking_button.clicked.connect(self.stop_speaking)
        top.addWidget(self.stop_speaking_button)
        body_layout.addLayout(top)
        self.stack.addWidget(self._chat_page())
        self.stack.addWidget(self._apps_page())
        self.stack.addWidget(self._files_page())
        self.stack.addWidget(self._settings_page())
        body_layout.addWidget(self.stack, 1)
        root.addWidget(body, 1)
        self.setCentralWidget(central)
        self._navigate(0)

    def _chat_page(self):
        page = QWidget()
        layout = QVBoxLayout(page)
        layout.setContentsMargins(0, 12, 0, 0)
        intro = QFrame(objectName="card")
        intro_layout = QHBoxLayout(intro)
        intro_layout.setContentsMargins(16, 12, 16, 12)
        intro_layout.setSpacing(14)
        self.heartbeat_orb = JarvisOrbWidget(size=78, parent=intro)
        self.heartbeat_orb.clicked.connect(self._on_orb_clicked)
        intro_layout.addWidget(self.heartbeat_orb)
        text = QVBoxLayout()
        title = QLabel("AIRA · Neural Core Online")
        title.setStyleSheet("font-size:15pt;font-weight:650;color:#f5f9ff;")
        text.addWidget(title)
        text.addWidget(QLabel("Press Alt+Space for the floating HUD, click the orb for Live Talk, or ask naturally — apps, files, vitals, timers, and conversation.", objectName="muted"))
        self.chat_waveform = VoiceWaveformBar(bars=24, parent=intro)
        self.chat_waveform.setMaximumWidth(220)
        text.addWidget(self.chat_waveform)
        intro_layout.addLayout(text, 1)
        layout.addWidget(intro)
        self.chat_area = QVBoxLayout()
        self.chat_area.setAlignment(Qt.AlignmentFlag.AlignTop)
        self.chat_scroll_content = QWidget()
        self.chat_scroll_content.setLayout(self.chat_area)
        scroll = QScrollArea()
        scroll.setWidgetResizable(True)
        scroll.setWidget(self.chat_scroll_content)
        scroll.setStyleSheet("QScrollArea {border:0;background:transparent}")
        self.chat_scroll = scroll
        layout.addWidget(scroll, 1)
        composer = QFrame(objectName="card")
        comp = QVBoxLayout(composer)
        self.input = QPlainTextEdit()
        self.input.setAccessibleName("Message AIRA")
        self.input.setPlaceholderText("Message AIRA…  (Enter to send · Shift+Enter for a new line)")
        self.input.setMaximumHeight(105)
        self.input.installEventFilter(self)
        comp.addWidget(self.input)
        buttons = QHBoxLayout()
        self.voice_button = QPushButton("Start voice input")
        mic_icon = _load_icon("ic_mic.png")
        if not mic_icon.isNull():
            self.voice_button.setIcon(mic_icon)
            self.voice_button.setIconSize(QSize(16, 16))
        self.voice_button.setAccessibleName("Start or stop voice input")
        self.voice_button.clicked.connect(self.start_voice)
        buttons.addWidget(self.voice_button)
        self.voice_status = QLabel("Audio is never saved · wake standby follows Settings", objectName="muted")
        buttons.addWidget(self.voice_status, 1)
        self.send_button = QPushButton("Send", objectName="primary")
        send_icon = _load_icon("ic_send.png")
        if not send_icon.isNull():
            self.send_button.setIcon(send_icon)
            self.send_button.setIconSize(QSize(16, 16))
        self.send_button.setAccessibleName("Send message")
        self.send_button.clicked.connect(self.send)
        buttons.addWidget(self.send_button)
        comp.addLayout(buttons)
        layout.addWidget(composer)
        return page

    def _apps_page(self):
        page = QWidget(); layout = QVBoxLayout(page)
        bar = QHBoxLayout(); self.app_query = QLineEdit(); self.app_query.setPlaceholderText("Filter installed applications")
        self.app_query.textChanged.connect(self.filter_apps)
        refresh = QPushButton("Refresh catalogue"); refresh.clicked.connect(self.refresh_apps)
        add = QPushButton("Register application…"); add.clicked.connect(self.add_app)
        launch = QPushButton("Launch selected"); launch.clicked.connect(self.launch_selected)
        bar.addWidget(self.app_query, 1); bar.addWidget(refresh); bar.addWidget(add); bar.addWidget(launch)
        layout.addLayout(bar)
        self.app_list = QListWidget(); self.app_list.itemDoubleClicked.connect(lambda _item: self.launch_selected())
        layout.addWidget(self.app_list)
        return page

    def _files_page(self):
        page = QWidget(); layout = QVBoxLayout(page)
        info = QLabel("Search and read are limited to folders you explicitly approve in Settings.", objectName="muted")
        layout.addWidget(info)
        row = QHBoxLayout()
        self.file_query = QLineEdit()
        self.file_query.setAccessibleName("Search approved folders")
        self.file_query.setPlaceholderText("Search approved folders by filename or indexed text")
        self.file_query.returnPressed.connect(self.search_files)
        search = QPushButton("Search", objectName="primary"); search.clicked.connect(self.search_files)
        search_text = QPushButton("Search text"); search_text.clicked.connect(self.search_document_text)
        build_index = QPushButton("Rebuild index"); build_index.clicked.connect(self.build_document_index)
        row.addWidget(self.file_query, 1); row.addWidget(search); row.addWidget(search_text); row.addWidget(build_index)
        layout.addLayout(row)
        action_row = QHBoxLayout()
        read = QPushButton("Read"); read.clicked.connect(self.read_file)
        move = QPushButton("Move…"); move.clicked.connect(self.move_file)
        undo = QPushButton("Undo"); undo.clicked.connect(self.undo_move)
        self.ocr_language = QComboBox(); self.ocr_language.addItem("English"); self.ocr_language.setAccessibleName("OCR language")
        ocr = QPushButton("OCR"); ocr.clicked.connect(self.ocr_selected)
        action_row.addWidget(read); action_row.addWidget(move); action_row.addWidget(undo)
        action_row.addWidget(self.ocr_language); action_row.addWidget(ocr); action_row.addStretch(1)
        layout.addLayout(action_row)
        edit_row = QHBoxLayout()
        create_file = QPushButton("Create empty file…"); create_file.clicked.connect(self.create_file)
        rename_file = QPushButton("Rename selected…"); rename_file.clicked.connect(self.rename_file)
        self.cancel_background_button = QPushButton("Cancel task")
        self.cancel_background_button.setAccessibleName("Cancel active indexing or OCR task")
        self.cancel_background_button.setEnabled(False)
        self.cancel_background_button.clicked.connect(self.cancel_background_work)
        self.files_progress = QLabel("", objectName="muted")
        edit_row.addWidget(create_file)
        edit_row.addWidget(rename_file)
        edit_row.addWidget(self.cancel_background_button)
        edit_row.addWidget(self.files_progress, 1)
        layout.addLayout(edit_row)
        self.file_list = QListWidget(); layout.addWidget(self.file_list)
        return page

    @staticmethod
    def _settings_card(title: str, subtitle: str = "") -> tuple[QFrame, QVBoxLayout]:
        card = QFrame()
        card.setObjectName("settingsCard")
        v = QVBoxLayout(card)
        v.setContentsMargins(16, 14, 16, 14)
        v.setSpacing(10)
        head = QLabel(title, objectName="cardTitle")
        v.addWidget(head)
        if subtitle:
            sub = QLabel(subtitle, objectName="muted")
            sub.setWordWrap(True)
            v.addWidget(sub)
        return card, v

    @staticmethod
    def _scroll_tab(inner: QWidget) -> QScrollArea:
        scroll = QScrollArea()
        scroll.setWidgetResizable(True)
        scroll.setFrameShape(QFrame.Shape.NoFrame)
        scroll.setHorizontalScrollBarPolicy(Qt.ScrollBarPolicy.ScrollBarAlwaysOff)
        scroll.setStyleSheet("QScrollArea { border:0; background:transparent; }")
        scroll.setWidget(inner)
        return scroll

    def _switch_settings_tab(self, index: int) -> None:
        self.settings_stack.setCurrentIndex(index)
        for idx, btn in enumerate(self.settings_subtabs):
            btn.setChecked(idx == index)
        if index == 4 and hasattr(self, "inline_diag_view"):
            self.inline_diag_view.setPlainText(self.diagnostics_report())

    def _show_settings_toast(self, message: str, *, error: bool = False) -> None:
        if not hasattr(self, "settings_toast"):
            return
        self.settings_toast.setText(message)
        self.settings_toast.setStyleSheet(
            f"color:{'#f87171' if error else '#34d399'}; font-size:9pt; font-weight:600; background:transparent;"
        )
        QTimer.singleShot(3500, lambda: self.settings_toast.setText("") if hasattr(self, "settings_toast") else None)

    def _settings_page(self):
        page = QWidget()
        outer = QVBoxLayout(page)
        outer.setContentsMargins(4, 4, 4, 4)
        outer.setSpacing(12)

        # Top header bar
        header = QHBoxLayout()
        header.setSpacing(10)
        header.addWidget(QLabel("Settings", objectName="title"))
        self.settings_toast = QLabel("")
        header.addWidget(self.settings_toast)
        header.addStretch(1)
        save_btn = QPushButton("Save changes", objectName="primary")
        save_btn.clicked.connect(lambda: self.save_settings(show_toast=True))
        header.addWidget(save_btn)
        outer.addLayout(header)

        # Segmented sub-tab navigation
        tab_bar = QHBoxLayout()
        tab_bar.setSpacing(6)
        self.settings_subtabs: list[QPushButton] = []
        for idx, label in enumerate(("AI & Models", "Voice & Wake", "Folders & Privacy", "Memory & Data", "System & Logs")):
            btn = QPushButton(label, objectName="subtab")
            btn.setCheckable(True)
            btn.setChecked(idx == 0)
            btn.clicked.connect(lambda _checked=False, i=idx: self._switch_settings_tab(i))
            tab_bar.addWidget(btn)
            self.settings_subtabs.append(btn)
        tab_bar.addStretch(1)
        outer.addLayout(tab_bar)

        self.settings_stack = QStackedWidget()
        outer.addWidget(self.settings_stack, 1)

        # ── Tab 0: AI & Models ───────────────────────────────────────────────
        ai_tab = QWidget()
        ai_layout = QVBoxLayout(ai_tab)
        ai_layout.setContentsMargins(0, 4, 8, 8)
        ai_layout.setSpacing(12)

        brain_card, brain_v = self._settings_card(
            "Assistant Brain Mode",
            "Choose whether general chat uses your configured cloud model seamlessly while keeping apps, files, vitals, and timers 100% local.",
        )
        brain_row = QHBoxLayout()
        brain_row.setSpacing(10)
        self.brain_mode_choice = QComboBox()
        self.brain_mode_choice.setSizeAdjustPolicy(QComboBox.SizeAdjustPolicy.AdjustToMinimumContentsLengthWithIcon)
        self.brain_mode_choice.setMinimumContentsLength(16)
        self.brain_mode_choice.addItem("Seamless cloud chat (local tools stay local)", "seamless_chat")
        self.brain_mode_choice.addItem("Ask before every cloud request", "ask")
        mode_idx = self.brain_mode_choice.findData(self.settings.cloud_consent_mode)
        self.brain_mode_choice.setCurrentIndex(max(mode_idx, 0))
        self.brain_mode_choice.currentIndexChanged.connect(lambda _i: self.save_settings(show_toast=True))
        brain_row.addWidget(self.brain_mode_choice, 1)
        self.active_brain_pill = QLabel("", objectName="badgeOk")
        brain_row.addWidget(self.active_brain_pill)
        brain_v.addLayout(brain_row)
        ai_layout.addWidget(brain_card)

        cloud_card, cloud_v = self._settings_card(
            "Cloud AI Provider",
            "Pick a provider and model from the dropdown, paste your API key, and click Test Connection.",
        )
        pm_row = QHBoxLayout()
        pm_row.setSpacing(10)
        prov_col = QVBoxLayout()
        prov_col.setSpacing(4)
        prov_col.addWidget(QLabel("Provider", objectName="fieldLabel"))
        self.provider_choice = QComboBox()
        self.provider_choice.addItems(["gemini", "openrouter", "nvidia", "freellmapi"])
        self.provider_choice.setCurrentText(self.settings.cloud_provider if self.settings.cloud_provider in CLOUD_MODEL_PRESETS else "gemini")
        self.provider_choice.currentTextChanged.connect(self._on_provider_changed)
        prov_col.addWidget(self.provider_choice)
        pm_row.addLayout(prov_col, 1)

        mod_col = QVBoxLayout()
        mod_col.setSpacing(4)
        mod_col.addWidget(QLabel("Model ID (pick preset or type custom)", objectName="fieldLabel"))
        self.provider_model = QComboBox()
        self.provider_model.setEditable(True)
        self.provider_model.setInsertPolicy(QComboBox.InsertPolicy.NoInsert)
        self.provider_model.setSizeAdjustPolicy(QComboBox.SizeAdjustPolicy.AdjustToMinimumContentsLengthWithIcon)
        self.provider_model.setMinimumContentsLength(16)
        if self.provider_model.lineEdit() is not None:
            self.provider_model.lineEdit().setPlaceholderText("e.g. gemini-2.5-flash")
        mod_col.addWidget(self.provider_model)
        pm_row.addLayout(mod_col, 2)
        cloud_v.addLayout(pm_row)

        self.gateway_row_widget = QWidget()
        gw_l = QVBoxLayout(self.gateway_row_widget)
        gw_l.setContentsMargins(0, 0, 0, 0)
        gw_l.setSpacing(4)
        gw_l.addWidget(QLabel("FreeLLMAPI Loopback /v1 Endpoint", objectName="fieldLabel"))
        self.gateway_endpoint = QLineEdit(self.settings.freellmapi_endpoint)
        self.gateway_endpoint.setPlaceholderText("http://127.0.0.1:3001/v1")
        gw_l.addWidget(self.gateway_endpoint)
        cloud_v.addWidget(self.gateway_row_widget)

        key_header = QHBoxLayout()
        key_header.addWidget(QLabel("API Key (stored in Windows Credential Manager)", objectName="fieldLabel"))
        key_header.addStretch(1)
        self.key_status_badge = QLabel("Checking…", objectName="badgeWarn")
        key_header.addWidget(self.key_status_badge)
        cloud_v.addLayout(key_header)

        key_row = QHBoxLayout()
        key_row.setSpacing(8)
        self.key_input = QLineEdit()
        self.key_input.setEchoMode(QLineEdit.EchoMode.Password)
        self.key_input.setPlaceholderText("Paste API key here (leave blank to keep saved key)")
        save_key = QPushButton("Save key")
        save_key.clicked.connect(self.store_cloud_key)
        forget_key = QPushButton("Clear")
        forget_key.clicked.connect(self.forget_cloud_key)
        key_row.addWidget(self.key_input, 1)
        key_row.addWidget(save_key)
        key_row.addWidget(forget_key)
        cloud_v.addLayout(key_row)

        test_row = QHBoxLayout()
        test_row.setSpacing(10)
        self.test_cloud_button = QPushButton("Test connection")
        self.test_cloud_button.clicked.connect(self.test_cloud_provider)
        self.cloud_test_status = QLabel("", objectName="muted")
        self.cloud_test_status.setWordWrap(True)
        test_row.addWidget(self.test_cloud_button)
        test_row.addWidget(self.cloud_test_status, 1)
        cloud_v.addLayout(test_row)
        ai_layout.addWidget(cloud_card)

        local_card, local_v = self._settings_card(
            "Local Fallback Model (llama.cpp)",
            "Runs completely offline on your laptop when no cloud model is active.",
        )
        local_v.addWidget(QLabel("llama-server.exe", objectName="fieldLabel"))
        self.runtime_path = QLineEdit(self.settings.llama_server_executable)
        self.runtime_path.setPlaceholderText("Path to llama-server.exe")
        rt_row = QHBoxLayout()
        rt_row.setSpacing(8)
        rt_row.addWidget(self.runtime_path, 1)
        choose_runtime = QPushButton("Browse…")
        choose_runtime.clicked.connect(self.choose_runtime)
        rt_row.addWidget(choose_runtime)
        local_v.addLayout(rt_row)

        local_v.addWidget(QLabel("GGUF Model File", objectName="fieldLabel"))
        self.model_path = QLineEdit(self.settings.local_model_file)
        self.model_path.setPlaceholderText("Path to a GGUF model file")
        mdl_row = QHBoxLayout()
        mdl_row.setSpacing(8)
        mdl_row.addWidget(self.model_path, 1)
        choose_model = QPushButton("Browse…")
        choose_model.clicked.connect(self.choose_model)
        mdl_row.addWidget(choose_model)
        local_v.addLayout(mdl_row)

        local_v.addWidget(QLabel("Optional Vision Projector (mmproj GGUF)", objectName="fieldLabel"))
        self.mmproj_path = QLineEdit(self.settings.local_mmproj_file)
        self.mmproj_path.setPlaceholderText("Optional mmproj .gguf for offline screen vision")
        mmproj_row = QHBoxLayout()
        mmproj_row.setSpacing(8)
        mmproj_row.addWidget(self.mmproj_path, 1)
        choose_mmproj = QPushButton("Browse…")
        choose_mmproj.clicked.connect(self.choose_mmproj)
        mmproj_row.addWidget(choose_mmproj)
        local_v.addLayout(mmproj_row)

        rt_actions = QHBoxLayout()
        rt_actions.setSpacing(8)
        start_model = QPushButton("Start")
        start_model.clicked.connect(self.start_local_model)
        stop_model = QPushButton("Stop")
        stop_model.clicked.connect(self.stop_local_model)
        self.download_model_button = QPushButton("Download Qwen 0.8B")
        self.download_model_button.clicked.connect(self.download_model)
        self.local_status = QLabel("Model not installed", objectName="muted")
        self.local_status.setWordWrap(True)
        rt_actions.addWidget(start_model)
        rt_actions.addWidget(stop_model)
        rt_actions.addWidget(self.download_model_button)
        rt_actions.addWidget(self.local_status, 1)
        local_v.addLayout(rt_actions)
        ai_layout.addWidget(local_card)
        ai_layout.addStretch(1)
        self.settings_stack.addWidget(self._scroll_tab(ai_tab))

        # Populate provider presets & key status cleanly now that widgets exist
        self._on_provider_changed(self.provider_choice.currentText(), initial=True)

        # ── Tab 1: Voice & Wake ──────────────────────────────────────────────
        voice_tab = QWidget()
        voice_layout = QVBoxLayout(voice_tab)
        voice_layout.setContentsMargins(0, 4, 8, 8)
        voice_layout.setSpacing(12)

        speech_card, speech_v = self._settings_card(
            "Microphone, Speech Recognition & Voice Output",
            "All voice recognition (Whisper) and speech synthesis (Piper) run locally on your device.",
        )
        speech_v.addWidget(QLabel("Microphone Input", objectName="fieldLabel"))
        mic_row = QHBoxLayout()
        mic_row.setSpacing(8)
        self.mic_device_combo = QComboBox()
        self.mic_device_combo.setAccessibleName("Microphone input device")
        refresh_mics = QPushButton("Refresh")
        refresh_mics.clicked.connect(self.refresh_microphones)
        mic_row.addWidget(self.mic_device_combo, 1)
        mic_row.addWidget(refresh_mics)
        speech_v.addLayout(mic_row)
        self.refresh_microphones()

        speech_v.addWidget(QLabel("Whisper STT Model Directory", objectName="fieldLabel"))
        stt_row = QHBoxLayout()
        stt_row.setSpacing(8)
        self.stt_path = QLineEdit(self.settings.stt_model_directory)
        self.stt_path.setPlaceholderText("Whisper model directory")
        choose_stt = QPushButton("Browse…")
        choose_stt.clicked.connect(self.choose_stt)
        download_stt = QPushButton("Download tiny.en")
        download_stt.clicked.connect(self.download_stt)
        stt_row.addWidget(self.stt_path, 1)
        stt_row.addWidget(choose_stt)
        stt_row.addWidget(download_stt)
        speech_v.addLayout(stt_row)

        speech_v.addWidget(QLabel("Piper TTS Voice (.onnx)", objectName="fieldLabel"))
        tts_row = QHBoxLayout()
        tts_row.setSpacing(8)
        self.tts_en = QLineEdit(self.settings.tts_model_english)
        self.tts_en.setPlaceholderText("English Piper voice .onnx")
        pick_en = QPushButton("Browse…")
        pick_en.clicked.connect(lambda: self.choose_tts("english"))
        install_voice = QPushButton("Install Joe voice")
        install_voice.clicked.connect(self.download_piper_voice)
        tts_row.addWidget(self.tts_en, 1)
        tts_row.addWidget(pick_en)
        tts_row.addWidget(install_voice)
        speech_v.addLayout(tts_row)

        self.speak_check = QCheckBox("Speak responses aloud locally (Piper TTS)")
        self.speak_check.setChecked(self.settings.speak_responses)
        self.speak_check.toggled.connect(lambda _v: self.save_settings(show_toast=True))
        self.live_followup_check = QCheckBox("Keep listening for follow-ups during Live Talk (7s window)")
        self.live_followup_check.setChecked(self.settings.live_follow_up_enabled)
        self.live_followup_check.toggled.connect(lambda _v: self.save_settings(show_toast=True))
        speech_v.addWidget(self.speak_check)
        speech_v.addWidget(self.live_followup_check)
        voice_layout.addWidget(speech_card)

        wake_card, wake_v = self._settings_card(
            "Wake Word Standby",
            "Optional offline wake phrase detection ('AYRA' / 'Hey AYRA'). Raw audio is never saved.",
        )
        self.wake_check = QCheckBox("Enable AYRA / Hey AYRA wake standby automatically")
        self.wake_check.setChecked(self.settings.wake_word_enabled)
        self.wake_check.toggled.connect(self.set_wake_enabled)
        wake_v.addWidget(self.wake_check)
        wake_row = QHBoxLayout()
        wake_row.setSpacing(8)
        self.wake_manifest = QLineEdit(self.settings.wake_model_manifest)
        self.wake_manifest.setReadOnly(True)
        self.wake_manifest.setPlaceholderText("Validated AYRA wake model bundle")
        choose_wake_bundle = QPushButton("Choose bundle…")
        choose_wake_bundle.clicked.connect(self.choose_wake_manifest)
        wake_row.addWidget(self.wake_manifest, 1)
        wake_row.addWidget(choose_wake_bundle)
        wake_v.addLayout(wake_row)
        voice_layout.addWidget(wake_card)
        voice_layout.addStretch(1)
        self.settings_stack.addWidget(self._scroll_tab(voice_tab))

        # ── Tab 2: Folders & Privacy ─────────────────────────────────────────
        folders_tab = QWidget()
        folders_layout = QVBoxLayout(folders_tab)
        folders_layout.setContentsMargins(0, 4, 8, 8)
        folders_layout.setSpacing(12)

        root_card, root_v = self._settings_card(
            "Approved Folders",
            "AIRA can only search, read, create, move, or rename files inside folders you explicitly approve.",
        )
        self.approved_list = QListWidget()
        self.approved_list.setMinimumHeight(140)
        self._refresh_roots()
        root_v.addWidget(self.approved_list)
        root_row = QHBoxLayout()
        root_row.setSpacing(8)
        add_root = QPushButton("Approve folder…")
        add_root.clicked.connect(self.add_root)
        remove_root = QPushButton("Remove selected")
        remove_root.clicked.connect(self.remove_root)
        root_row.addWidget(add_root)
        root_row.addWidget(remove_root)
        root_row.addStretch(1)
        root_v.addLayout(root_row)
        folders_layout.addWidget(root_card)

        perm_card, perm_v = self._settings_card(
            "Action Permissions",
            "Control which desktop capabilities AIRA can run without asking every time. "
            "You can revoke any permission anytime. File deletion and power controls always ask.",
        )
        self.permission_checkboxes: dict[str, QCheckBox] = {}
        perm_labels = (
            ("keyboard", "Keyboard & Shortcuts (typing text, Alt+Tab, Ctrl+S, etc.)"),
            ("mouse", "Mouse Scroll & Click (scrolling webpages, left/right/double click)"),
            ("vision", "Screen Vision (on-demand in-memory screenshot when you ask to see or click on screen)"),
            ("close_apps", "Close Applications (gracefully close Chrome, Notepad, etc.)"),
            ("web_fetch", "Read Public Webpages (SSRF-protected HTTPS fetch)"),
        )
        for perm_key, perm_label in perm_labels:
            cb = QCheckBox(perm_label)
            cb.setChecked(perm_key in self.settings.granted_permissions)
            cb.toggled.connect(lambda checked, k=perm_key: self._set_permission_granted(k, checked))
            self.permission_checkboxes[perm_key] = cb
            perm_v.addWidget(cb)
        revoke_row = QHBoxLayout()
        revoke_btn = QPushButton("Revoke all permissions")
        revoke_btn.clicked.connect(self._revoke_all_permissions)
        revoke_row.addWidget(revoke_btn)
        revoke_row.addStretch(1)
        perm_v.addLayout(revoke_row)
        folders_layout.addWidget(perm_card)

        folders_layout.addStretch(1)
        self.settings_stack.addWidget(self._scroll_tab(folders_tab))

        # ── Tab 3: Memory & Data ─────────────────────────────────────────────
        mem_tab = QWidget()
        mem_layout = QVBoxLayout(mem_tab)
        mem_layout.setContentsMargins(0, 4, 8, 8)
        mem_layout.setSpacing(12)

        pref_card, pref_v = self._settings_card(
            "Remembered Preferences",
            "Personal notes AIRA keeps locally and uses as context in conversations.",
        )
        self.preference_list = QListWidget()
        self.preference_list.setMinimumHeight(120)
        self._refresh_preferences()
        pref_v.addWidget(self.preference_list)
        pref_row = QHBoxLayout()
        pref_row.setSpacing(8)
        add_pref = QPushButton("Add")
        add_pref.clicked.connect(self.add_preference)
        edit_pref = QPushButton("Edit")
        edit_pref.clicked.connect(self.edit_preference)
        delete_pref = QPushButton("Delete")
        delete_pref.clicked.connect(self.delete_preference)
        pref_row.addWidget(add_pref)
        pref_row.addWidget(edit_pref)
        pref_row.addWidget(delete_pref)
        pref_row.addStretch(1)
        pref_v.addLayout(pref_row)
        mem_layout.addWidget(pref_card)

        tx_card, tx_v = self._settings_card(
            "Transcripts & Backups",
            "Search, export, back up, or clear your local SQLite history.",
        )
        tx_search_row = QHBoxLayout()
        tx_search_row.setSpacing(8)
        self.transcript_search = QLineEdit()
        self.transcript_search.setPlaceholderText("Search saved transcript text…")
        search_transcripts = QPushButton("Search")
        search_transcripts.clicked.connect(self.search_transcripts)
        tx_search_row.addWidget(self.transcript_search, 1)
        tx_search_row.addWidget(search_transcripts)
        tx_v.addLayout(tx_search_row)

        tx_actions = QHBoxLayout()
        tx_actions.setSpacing(8)
        export = QPushButton("Export CSV")
        export.clicked.connect(self.export_transcripts)
        backup = QPushButton("Back up")
        backup.clicked.connect(self.backup_database)
        restore = QPushButton("Restore")
        restore.clicked.connect(self.restore_database)
        delete_history = QPushButton("Delete transcripts")
        delete_history.clicked.connect(self.delete_transcripts)
        tx_actions.addWidget(export)
        tx_actions.addWidget(backup)
        tx_actions.addWidget(restore)
        tx_actions.addWidget(delete_history)
        tx_actions.addStretch(1)
        tx_v.addLayout(tx_actions)
        mem_layout.addWidget(tx_card)
        mem_layout.addStretch(1)
        self.settings_stack.addWidget(self._scroll_tab(mem_tab))

        # ── Tab 4: System & Logs ─────────────────────────────────────────────
        sys_tab = QWidget()
        sys_layout = QVBoxLayout(sys_tab)
        sys_layout.setContentsMargins(0, 4, 8, 8)
        sys_layout.setSpacing(12)

        win_card, win_v = self._settings_card(
            "Windows Integration & Shortcuts",
            "Global HUD hotkey: Alt+Space · Live Talk: Ctrl+L · Mute Mic: Ctrl+M",
        )
        self.startup_check = QCheckBox("Start AIRA automatically when I sign in to Windows")
        self.startup_check.setChecked(self.settings.start_with_windows)
        self.startup_check.toggled.connect(self.set_startup)
        self.close_to_tray_check = QCheckBox("Closing the window minimizes AIRA to the system tray")
        self.close_to_tray_check.setChecked(self.settings.close_to_tray)
        self.close_to_tray_check.toggled.connect(self.set_close_to_tray)
        win_v.addWidget(self.startup_check)
        win_v.addWidget(self.close_to_tray_check)
        sys_layout.addWidget(win_card)

        diag_card, diag_v = self._settings_card(
            "Diagnostics & Live Logs",
            "Inspect aira.log and llama-server.log directly without leaving Settings.",
        )
        diag_actions = QHBoxLayout()
        diag_actions.setSpacing(8)
        refresh_diag = QPushButton("Refresh logs")
        refresh_diag.clicked.connect(lambda: self.inline_diag_view.setPlainText(self.diagnostics_report()))
        open_logs = QPushButton("Open logs folder")
        open_logs.clicked.connect(self._open_logs_folder)
        pop_diag = QPushButton("Pop-out report")
        pop_diag.clicked.connect(self.diagnostics)
        diag_actions.addWidget(refresh_diag)
        diag_actions.addWidget(open_logs)
        diag_actions.addWidget(pop_diag)
        diag_actions.addStretch(1)
        diag_v.addLayout(diag_actions)

        self.inline_diag_view = QPlainTextEdit()
        self.inline_diag_view.setReadOnly(True)
        self.inline_diag_view.setMinimumHeight(210)
        self.inline_diag_view.setStyleSheet("font-family:'Cascadia Code','Consolas',monospace; font-size:8.6pt;")
        diag_v.addWidget(self.inline_diag_view)
        sys_layout.addWidget(diag_card)
        sys_layout.addStretch(1)
        self.settings_stack.addWidget(self._scroll_tab(sys_tab))

        return page

    def _open_logs_folder(self) -> None:
        log_dir = self.log_path.parent
        log_dir.mkdir(parents=True, exist_ok=True)
        try:
            os.startfile(str(log_dir))  # type: ignore[attr-defined]
        except Exception as exc:  # noqa: BLE001 - OS shell boundary
            self._show_settings_toast(f"Could not open folder: {exc}", error=True)

    def _bind_shortcuts(self):
        for idx in range(4):
            shortcut = QShortcut(QKeySequence(f"Ctrl+{idx + 1}"), self)
            shortcut.activated.connect(lambda i=idx: self._navigate(i))
        mute_shortcut = QShortcut(QKeySequence("Ctrl+M"), self)
        mute_shortcut.activated.connect(self.mic_button.click)
        live_shortcut = QShortcut(QKeySequence("Ctrl+L"), self)
        live_shortcut.activated.connect(self.live_talk_button.click)
        esc_shortcut = QShortcut(QKeySequence("Escape"), self)
        esc_shortcut.activated.connect(self._handle_escape)

    def _handle_escape(self):
        if self.live_conversation_active:
            self.toggle_live_conversation(False)
        if self.stop_speaking_button.isVisible():
            self.stop_speaking()
        if self.background_thread is not None and self.cancel_background_button.isEnabled():
            self.cancel_background_work()

    def cancel_background_work(self):
        self.background_cancel.set()
        self.cancel_background_button.setEnabled(False)
        if hasattr(self, "files_progress"):
            self.files_progress.setText("Cancelling active task…")
        self.set_state("Cancelling background task…")

    def eventFilter(self, watched, event):
        from PySide6.QtCore import QEvent
        if (
            watched is getattr(self, "input", None)
            and event.type() == QEvent.Type.KeyPress
            and event.key() in (Qt.Key.Key_Return, Qt.Key.Key_Enter)
            and not (event.modifiers() & Qt.KeyboardModifier.ShiftModifier)
        ):
            self.send()
            return True
        return super().eventFilter(watched, event)

    def _navigate(self, index):
        self.stack.setCurrentIndex(index)
        for i, button in enumerate(self.nav_buttons):
            button.setChecked(i == index)
        self.page_title.setText(("Assistant", "Applications", "Files", "Settings")[index])
        current = self.stack.currentWidget()
        if current is not None and self.isVisible():
            effect = QGraphicsOpacityEffect(current)
            current.setGraphicsEffect(effect)
            anim = QPropertyAnimation(effect, b"opacity", current)
            anim.setDuration(170)
            anim.setStartValue(0.35)
            anim.setEndValue(1.0)
            anim.setEasingCurve(QEasingCurve.Type.OutCubic)
            anim.finished.connect(lambda w=current: w.setGraphicsEffect(None))
            anim.start(QPropertyAnimation.DeletionPolicy.DeleteWhenStopped)

    def showEvent(self, event):
        super().showEvent(event)
        if hasattr(self, "vitals_timer") and not self.vitals_timer.isActive():
            self._refresh_vitals()
            self.vitals_timer.start()

    def hideEvent(self, event):
        super().hideEvent(event)
        if hasattr(self, "vitals_timer"):
            self.vitals_timer.stop()

    def _refresh_vitals(self):
        if self._closing:
            return
        vitals = get_system_vitals()
        if hasattr(self, "cpu_gauge"):
            self.cpu_gauge.set_metric(vitals.cpu_percent, f"{vitals.cpu_percent}%" if vitals.cpu_percent is not None else "--")
        if hasattr(self, "ram_gauge"):
            self.ram_gauge.set_metric(vitals.ram_percent, f"{vitals.ram_avail_gb:.1f}G free" if vitals.ram_avail_gb is not None else "--")
        if hasattr(self, "bat_gauge"):
            if vitals.battery_percent is not None:
                tag = "⚡" if vitals.ac_plugged else ""
                self.bat_gauge.set_metric(vitals.battery_percent, f"{vitals.battery_percent}%{tag}")
            else:
                self.bat_gauge.set_metric(100, "AC")

    def _toggle_hud(self):
        self.hud.toggle_hud()

    def _show_command_center(self):
        self.hud.hide()
        self.showNormal()
        self.raise_()
        self.activateWindow()

    def _on_hud_dismissed(self):
        if self.live_conversation_active and not self.isVisible():
            self.toggle_live_conversation(False)

    def _send_from_hud(self, text: str):
        self.input.setPlainText(text)
        self.send()

    def _on_orb_clicked(self):
        # Apple Design Interruptibility: clicking the orb while speaking immediately barges in.
        if self._is_speaking:
            self.stop_speaking()
            self.live_conversation_active = True
            self.live_talk_button.setChecked(True)
            self.hud.live_button.setChecked(True)
            self.start_voice(automatic=True)
            return
        if self.recorder is not None:
            self.finish_voice_capture()
            return
        self.toggle_live_conversation(not self.live_conversation_active)

    def toggle_live_conversation(self, enabled: bool):
        self.live_conversation_active = bool(enabled)
        self.live_talk_button.blockSignals(True)
        self.live_talk_button.setChecked(self.live_conversation_active)
        self.live_talk_button.setText("Live Talk · ON" if self.live_conversation_active else "Live Talk")
        self.live_talk_button.blockSignals(False)
        self.hud.live_button.blockSignals(True)
        self.hud.live_button.setChecked(self.live_conversation_active)
        self.hud.live_button.setText("Live · ON" if self.live_conversation_active else "Live Talk")
        self.hud.live_button.blockSignals(False)
        if self.live_conversation_active:
            self.set_state("Live conversation active · listening")
            self.start_voice(automatic=True)
        else:
            self.capture_timer.stop()
            if self.recorder:
                self.recorder.discard()
                self.recorder = None
                self.voice_button.setText("Start voice input")
                self.voice_button.setEnabled(True)
            self.set_state("Standing by · local mode")
            if not self.mic_muted and self.settings.wake_word_enabled:
                self.start_wake()

    def _on_audio_level(self, level: float):
        if self._closing:
            return
        if isinstance(self.heartbeat_orb, JarvisOrbWidget):
            self.heartbeat_orb.set_audio_level(level)
        if hasattr(self, "chat_waveform"):
            self.chat_waveform.set_level(level)
        self.hud.set_audio_level(level)

    def _on_voice_no_speech(self):
        if self._closing:
            return
        self.capture_timer.stop()
        if self.recorder:
            self.recorder.discard()
            self.recorder = None
        self.voice_button.setEnabled(True)
        self.voice_button.setText("Start voice input")
        if self.live_conversation_active:
            self.toggle_live_conversation(False)
            self.voice_status.setText("Live follow-up timed out · standing by")
            self.hud.set_reply("Standing by. Press Alt+Space or say ‘Hey AYRA’ anytime.")

    def _on_timer_fired(self, _timer_id: str, label: str):
        if self._closing:
            return
        msg = f"Timer complete: {label}."
        self._add_bubble("assistant", msg)
        self.hud.set_reply(msg)
        if not self.isVisible():
            self.hud.summon()
        if hasattr(self, "tray") and self.tray.isVisible():
            self.tray.showMessage("AIRA Timer", msg, QSystemTrayIcon.MessageIcon.Information, 5000)
        if self.settings.speak_responses and self.settings.tts_model_english:
            self._speak_response(msg)

    def set_state(self, text, error=False):
        self.status.setText(text)
        self.status.setStyleSheet(f"color:{'#ff8b92' if error else '#5eead4'};font-weight:600")
        self.side_status.setText("● " + text[:42])
        state = text.casefold()
        if error:
            orb_state = "error"
        elif "listening" in state:
            orb_state = "listening"
        elif "speaking" in state:
            orb_state = "speaking"
        elif any(word in state for word in ("thinking", "loading", "transcribing", "preparing", "working", "sending")):
            orb_state = "thinking"
        else:
            orb_state = "idle"
        if isinstance(self.heartbeat_orb, JarvisOrbWidget):
            self.heartbeat_orb.set_state(orb_state)
        if hasattr(self, "chat_waveform"):
            self.chat_waveform.set_mode(orb_state if orb_state in {"listening", "speaking"} else "idle")
        self.hud.set_visual_state(orb_state, text)

    def _load_history(self):
        for role, content, _stamp in self.store.history():
            self._add_bubble(role, content, animate=False)

    def _add_bubble(self, role, content, *, animate: bool = True):
        label = QLabel(("You" if role == "user" else "AIRA") + "\n" + content)
        label.setWordWrap(True)
        label.setTextInteractionFlags(Qt.TextInteractionFlag.TextSelectableByMouse)
        label.setObjectName("bubble-user" if role == "user" else "bubble-ai")
        label.setMaximumWidth(820)
        row = QHBoxLayout()
        row.addStretch(1 if role == "user" else 0)
        row.addWidget(label)
        row.addStretch(0 if role == "user" else 1)
        self.chat_area.addLayout(row)
        if animate and self.isVisible():
            effect = QGraphicsOpacityEffect(label)
            label.setGraphicsEffect(effect)
            anim = QPropertyAnimation(effect, b"opacity", label)
            anim.setDuration(190)
            anim.setStartValue(0.0)
            anim.setEndValue(1.0)
            anim.setEasingCurve(QEasingCurve.Type.OutCubic)
            anim.finished.connect(lambda w=label: w.setGraphicsEffect(None))
            anim.start(QPropertyAnimation.DeletionPolicy.DeleteWhenStopped)
        QTimer.singleShot(0, self._scroll_chat_to_bottom)

    def _scroll_chat_to_bottom(self):
        if self._closing:
            return
        self.chat_scroll_content.adjustSize()
        bar = self.chat_scroll.verticalScrollBar()
        bar.setValue(bar.maximum())

    def _register_worker(self, thread: QThread, worker: QObject, attr_name: str) -> None:
        pair = (thread, worker)
        self._active_workers.add(pair)
        setattr(self, attr_name, thread)

        def _cleanup() -> None:
            self._active_workers.discard(pair)
            if getattr(self, attr_name, None) is thread:
                setattr(self, attr_name, None)

        thread.finished.connect(_cleanup)
        thread.finished.connect(worker.deleteLater)
        thread.finished.connect(thread.deleteLater)

    def _show_text_dialog(self, title: str, text: str) -> None:
        dialog = QDialog(self)
        dialog.setWindowTitle(title)
        dialog.resize(720, 460)
        layout = QVBoxLayout(dialog)
        view = QPlainTextEdit(text)
        view.setReadOnly(True)
        view.setAccessibleName(title)
        layout.addWidget(view)
        buttons = QDialogButtonBox(QDialogButtonBox.StandardButton.Close)
        buttons.rejected.connect(dialog.reject)
        layout.addWidget(buttons)
        dialog.exec()

    def _refresh_permission_checkboxes(self) -> None:
        boxes = getattr(self, "permission_checkboxes", {})
        granted = set(self.settings.granted_permissions)
        for key, cb in boxes.items():
            prev = cb.blockSignals(True)
            cb.setChecked(key in granted)
            cb.blockSignals(prev)

    def _set_permission_granted(self, category: str, granted: bool) -> None:
        current = list(self.settings.granted_permissions)
        if granted and category not in current:
            current.append(category)
        elif not granted and category in current:
            current.remove(category)
        self.settings.granted_permissions = current
        self.assistant.settings = self.settings
        self.settings.save(self.settings_path)
        self.set_state(f"Permission {'granted' if granted else 'revoked'}: {category}")

    def _revoke_all_permissions(self) -> None:
        self.settings.granted_permissions = []
        self.assistant.settings = self.settings
        self.settings.save(self.settings_path)
        self._refresh_permission_checkboxes()
        self.set_state("All desktop action permissions revoked")

    def _confirm_permission_dialog(self, tool_id: str, arguments: dict) -> tuple[bool, bool]:
        if tool_id == "files.delete":
            summary = f"Send this file to the Windows Recycle Bin?\n\n{arguments['path']}"
        elif tool_id.startswith("input."):
            summary = describe_input_action(tool_id, arguments) + "\n\nThis sends real keyboard or mouse input. Continue?"
        elif tool_id == "web.fetch":
            summary = f"Fetch and read text from this public webpage?\n\n{arguments['url']}\n\nOnly public http/https URLs are allowed (private/local IPs are blocked)."
        elif tool_id == "windows.close_app":
            summary = f"Close {arguments['app']} gracefully?\n\nUnsaved work may prompt to save. Continue?"
        elif tool_id == "vision.inspect_screen":
            scope_lbl = "full primary screen" if arguments.get("scope") == "screen" else "active window"
            summary = (
                f"Capture an on-demand in-memory screenshot of your {scope_lbl} to answer:\n\n"
                f"“{str(arguments.get('question', ''))[:200]}”\n\n"
                "Screenshots are never saved to disk or captured in the background."
            )
        elif tool_id == "vision.click_target":
            extra = f" and type “{str(arguments['type_text'])[:80]}”" if arguments.get("type_text") else ""
            summary = (
                f"Locate “{str(arguments.get('target', ''))[:120]}” on screen "
                f"(using local UI Automation first, then on-demand vision if needed) and click it{extra}?"
            )
        elif tool_id == "vision.perform_task":
            steps = min(6, max(1, int(arguments.get("max_steps", 5))))
            summary = (
                f"Run up to {steps} on-demand screen-guided steps (clicking/typing) to complete:\n\n"
                f"“{str(arguments.get('goal', ''))[:200]}”\n\n"
                "Screenshots stay in memory only and stop immediately if confirmation is needed."
            )
        else:
            summary = WINDOWS_ACTIONS[tool_id.removeprefix("windows.")]["description"]
            summary += "\n\nThis action can interrupt work. Continue?"

        required_cats = self.assistant.required_permissions(tool_id, arguments)
        if not required_cats:
            choice = QMessageBox.warning(
                self,
                "Confirm important action",
                summary,
                QMessageBox.StandardButton.Yes | QMessageBox.StandardButton.No,
                QMessageBox.StandardButton.No,
            )
            return (choice == QMessageBox.StandardButton.Yes, False)

        cats_label = ", ".join(required_cats)
        box = QMessageBox(self)
        box.setIcon(QMessageBox.Icon.Warning)
        box.setWindowTitle("Permission required")
        box.setText(summary)
        box.setInformativeText(f"You can revoke ({cats_label}) anytime in Settings → Folders & Privacy.")
        allow_once_btn = box.addButton("Allow once", QMessageBox.ButtonRole.AcceptRole)
        always_btn = box.addButton("Always allow", QMessageBox.ButtonRole.YesRole)
        deny_btn = box.addButton("Deny", QMessageBox.ButtonRole.RejectRole)
        box.setDefaultButton(deny_btn)
        box.exec()
        clicked = box.clickedButton()
        if clicked is always_btn:
            for cat in required_cats:
                self._set_permission_granted(cat, True)
            self._refresh_permission_checkboxes()
            return (True, True)
        if clicked is allow_once_btn:
            return (True, False)
        return (False, False)

    def send(self):
        text = self.input.toPlainText().strip()
        if not text or self.worker_thread is not None:
            return
        consent = False
        approved_actions: set[str] = set()
        direct_action = Assistant.direct_action(text)
        if direct_action and (
            direct_action[0].startswith("files.delete")
            or direct_action[0].startswith("input.")
            or direct_action[0] in {"web.fetch", "windows.close_app"}
            or direct_action[0] in {"windows.lock", "windows.sleep", "windows.restart", "windows.shutdown"}
        ):
            tool_id, arguments = direct_action
            if self.assistant.has_permission(tool_id):
                approved_actions.add(tool_id)
            else:
                approved, _remember = self._confirm_permission_dialog(tool_id, dict(arguments))
                if not approved:
                    self._last_prompt_was_voice = False
                    self.input.clear()
                    self._add_bubble("user", text)
                    self._add_bubble("assistant", "The action was not approved; nothing was changed.")
                    self.store.add_message(self.assistant.conversation_id, "user", text)
                    self.store.add_message(self.assistant.conversation_id, "assistant", "Critical action denied; no operation performed.")
                    return
                approved_actions.add(tool_id)
        cloud_info = Assistant.cloud_prompt(text)
        is_cloud = cloud_info is not None
        if cloud_info is not None:
            is_web_search, content = cloud_info
            if not self._prepare_cloud(web_search=is_web_search):
                return
            request = CloudRequest("Search online and summarize sourced results" if is_web_search else "Answer the user's explicit cloud AI request",
                                   content, ("web search query" if is_web_search else "current request text",), is_web_search)
            from .privacy.gateway import PrivacyGateway
            safe_content = PrivacyGateway.redact(content)
            preview = safe_content[:900] + ("…" if len(safe_content) > 900 else "")
            choice = QMessageBox.question(self, "Approve one cloud request?",
                f"Provider: {self.assistant.cloud_provider.provider_id}\nData sent: {'web search query' if is_web_search else 'current request text'}\n"
                f"Purpose: {request.purpose}\n\n{preview}\n\nProvider terms and usage charges may apply. Send this request?",
                QMessageBox.StandardButton.Yes | QMessageBox.StandardButton.No, QMessageBox.StandardButton.No)
            consent = choice == QMessageBox.StandardButton.Yes
            if not consent:
                self._add_bubble("user", text)
                self._add_bubble("assistant", "No request was sent. Cloud requests require approval each time.")
                self.store.add_message(self.assistant.conversation_id, "user", text)
                self.store.add_message(self.assistant.conversation_id, "assistant", "No request was sent. Cloud request denied.")
                return
        if (
            not is_cloud
            and self.settings.cloud_consent_mode == "seamless_chat"
            and self.assistant.cloud_provider is None
            and (self.settings.cloud_model or self.settings.openai_model).strip()
        ):
            self._prepare_cloud_silent()
        was_voice = self._last_prompt_was_voice
        self._last_prompt_was_voice = False
        self._speak_this_reply = was_voice or self.live_conversation_active
        self._last_prompt_text = text
        self.input.clear()
        self._add_bubble("user", text)
        self.send_button.setEnabled(False)
        self.model_idle_timer.stop()
        self.voice_idle_timer.stop()
        if self.assistant.needs_local_model(text) and self.settings.local_llm_enabled and not is_cloud:
            self.set_state("Preparing local AI…")
        else:
            self.set_state("Sending approved cloud request…" if is_cloud else "Working locally…")
        thread = QThread(self)
        worker = TaskWorker(self.assistant, text, consent, self.runtime,
                            self.settings.llama_server_executable, self.settings.local_model_file,
                            approved_actions, self.settings.local_mmproj_file)
        worker.moveToThread(thread)
        thread.started.connect(worker.run)
        worker.model_state.connect(self.set_state)
        worker.done.connect(self._task_done)
        worker.done.connect(thread.quit)
        self._register_worker(thread, worker, "worker_thread")
        thread.start()

    def _task_done(self, answer, _error, used_model=False):
        if self._closing:
            return
        pending = self.assistant.pending_r3_proposal
        if pending is not None:
            self.assistant.pending_r3_proposal = None
            tool_id, args = pending
            approved, _remember = self._confirm_permission_dialog(tool_id, args)
            if approved:
                answer = self.assistant.execute_approved_proposal(self._last_prompt_text, tool_id, args)
            else:
                answer = "Permission denied — no action was taken."
                self.store.add_message(self.assistant.conversation_id, "assistant", answer)
        self._add_bubble("assistant", answer)
        self.hud.set_reply(answer)
        self.send_button.setEnabled(True)
        if self.assistant.last_cloud_error:
            self.set_state(f"Cloud failed · local fallback ({self.assistant.last_cloud_error[:60]})", error=True)
        else:
            self.set_state("Local mode · ready")
        if used_model and self.runtime.running:
            self.local_status.setText(f"Local model running ({Path(self.settings.local_model_file).name})")
            self.model_idle_timer.setInterval(5 * 60 * 1000)
            self.model_idle_timer.start()
        if self.settings.speak_responses and self.settings.tts_model_english and self._speak_this_reply:
            self._speak_response(answer)
        elif self.live_conversation_active and self.settings.live_follow_up_enabled:
            QTimer.singleShot(350, lambda: self.start_voice(automatic=True) if self.live_conversation_active else None)

    def _unload_idle_model(self):
        if self._closing or not self.runtime.running:
            return
        if self.worker_thread is not None or self.background_thread is not None:
            QTimer.singleShot(30_000, self._unload_idle_model)
            return
        self.set_state("Local AI idle · releasing model memory")
        self._launch_worker(self.runtime.stop, self._model_unloaded)

    def _model_unloaded(self, _result, error):
        if self._closing:
            return
        if error:
            self.set_state("Could not unload local model", error=True)
        elif not self.runtime.running:
            self.assistant.local_provider = None
            self.set_state("Local model asleep · fast tools ready")

    def _unload_idle_voice_models(self):
        if self._closing or self._is_speaking or self._stt_busy or (self.recorder and self.recorder.is_recording):
            return
        released = False
        if self._stt_recognizer is not None:
            self._stt_recognizer.close()
            self._stt_recognizer = None
            self._stt_model_dir_loaded = ""
            released = True
        if self._tts_synthesizer is not None:
            self._tts_synthesizer.close()
            self._tts_synthesizer = None
            self._tts_model_loaded = ""
            released = True
        if released:
            gc.collect()
            log_event(self.logger, "voice", "Released idle STT/TTS models from memory")

    def _get_tts_synthesizer(self) -> PiperSynthesizer:
        self.voice_idle_timer.start()
        model_path = self.settings.tts_model_english
        if self._tts_synthesizer is None or self._tts_model_loaded != model_path:
            if self._tts_synthesizer is not None:
                self._tts_synthesizer.close()
            self._tts_synthesizer = PiperSynthesizer({"english": Path(model_path)})
            self._tts_model_loaded = model_path
        return self._tts_synthesizer

    def _speak_response(self, text):
        language = "english"
        synthesizer = self._get_tts_synthesizer()
        if self._is_speaking:
            synthesizer.stop()
        self._tts_generation += 1
        gen = self._tts_generation
        self._is_speaking = True
        def speak():
            try:
                synthesizer.speak_streaming(text[:5000], language)
            except Exception as exc:  # noqa: BLE001 - TTS thread isolates audio backend failures
                if not self._closing:
                    self.background_result.emit(f"tts-error:{gen}", type(exc).__name__)
            else:
                if not self._closing:
                    self.background_result.emit(f"tts-finished:{gen}", "")
        threading.Thread(target=speak, name="AIRA-TTS", daemon=True).start()
        self.stop_speaking_button.setVisible(True)
        self.set_state("Speaking locally…")

    def stop_speaking(self):
        self._tts_generation += 1
        self._is_speaking = False
        if self._tts_synthesizer is not None:
            self._tts_synthesizer.stop()
        else:
            PiperSynthesizer({}).stop()
        self.stop_speaking_button.setVisible(False)
        self.set_state("Speech stopped · local")

    def _on_provider_changed(self, provider: str, *, initial: bool = False) -> None:
        key = provider.strip().casefold()
        presets = CLOUD_MODEL_PRESETS.get(key, ())
        current = (self.settings.cloud_model or self.settings.openai_model).strip() if initial else self.provider_model.currentText().strip()
        all_other_presets = {
            m for p, models in CLOUD_MODEL_PRESETS.items() if p != key for m in models
        }
        self.provider_model.blockSignals(True)
        self.provider_model.clear()
        for preset in presets:
            self.provider_model.addItem(preset)
        if current and not looks_like_api_key(current) and current not in all_other_presets:
            self.provider_model.setCurrentText(current)
        elif presets:
            self.provider_model.setCurrentText(presets[0])
        self.provider_model.blockSignals(False)
        if hasattr(self, "gateway_row_widget"):
            self.gateway_row_widget.setVisible(key == "freellmapi")
        if hasattr(self, "cloud_test_status"):
            self.cloud_test_status.setText("")
        self._refresh_key_badge()

    def _refresh_key_badge(self) -> None:
        if not hasattr(self, "key_status_badge"):
            return
        provider = self.provider_choice.currentText().strip().casefold()
        has_key = False
        try:
            has_key = bool(self._credential_store().get(f"cloud-api-key:{provider}"))
        except Exception:  # noqa: BLE001 - keyring read boundary
            has_key = False
        if has_key:
            self.key_status_badge.setObjectName("badgeOk")
            self.key_status_badge.setText("Key saved ✓")
        else:
            self.key_status_badge.setObjectName("badgeWarn")
            self.key_status_badge.setText("No key saved")
        self.key_status_badge.style().unpolish(self.key_status_badge)
        self.key_status_badge.style().polish(self.key_status_badge)

        if hasattr(self, "active_brain_pill"):
            mode = str(self.brain_mode_choice.currentData() or "ask")
            model = self.provider_model.currentText().strip()
            if mode == "seamless_chat" and has_key and model and not looks_like_api_key(model):
                self.active_brain_pill.setObjectName("badgeOk")
                self.active_brain_pill.setText(f"Cloud: {provider} · {model[:24]}")
            else:
                local_name = Path(self.settings.local_model_file).name if self.settings.local_model_file else "Local tools"
                self.active_brain_pill.setObjectName("badgeWarn" if mode == "seamless_chat" else "badgeOk")
                self.active_brain_pill.setText(f"Local: {local_name[:26]}")
            self.active_brain_pill.style().unpolish(self.active_brain_pill)
            self.active_brain_pill.style().polish(self.active_brain_pill)

    def test_cloud_provider(self) -> None:
        pasted_key = self.key_input.text().strip()
        if pasted_key:
            self.store_cloud_key(silent=True)
        provider = self.provider_choice.currentText().strip().casefold()
        model = self.provider_model.currentText().strip()
        if not model:
            self._set_cloud_test_status("Select or enter a model ID first.", ok=False)
            return
        if looks_like_api_key(model):
            self._set_cloud_test_status("That looks like an API key in the Model ID box. Pick a model from the dropdown and paste your key in the API Key field.", ok=False)
            return
        try:
            key = self._credential_store().get(f"cloud-api-key:{provider}")
        except Exception as exc:  # noqa: BLE001 - keyring boundary
            self._set_cloud_test_status(f"Could not read saved key: {exc}", ok=False)
            return
        if not key:
            self._set_cloud_test_status(f"No API key saved for {provider}. Paste your key above and click Save key.", ok=False)
            return
        try:
            if provider == "gemini":
                client = GeminiChatProvider(key, model, timeout=25.0)
            elif provider == "freellmapi":
                client = OpenAICompatibleChatProvider("freellmapi", key, model, base_url=self.gateway_endpoint.text().strip(), timeout=25.0)
            else:
                client = OpenAICompatibleChatProvider(provider, key, model, timeout=25.0)
        except Exception as exc:  # noqa: BLE001 - provider validation boundary
            self._set_cloud_test_status(str(exc), ok=False)
            return
        self.save_settings(show_toast=False)
        self.test_cloud_button.setEnabled(False)
        self.cloud_test_status.setStyleSheet("color:#93c5fd; font-size:8.8pt; background:transparent;")
        self.cloud_test_status.setText(f"Testing {provider} ({model})…")
        def _run_test():
            ok, detail, elapsed = probe_cloud_connection(client)
            if not self._closing:
                tag = "ok" if ok else "err"
                self.background_result.emit(f"cloud-test:{tag}:{elapsed}", detail)
        threading.Thread(target=_run_test, name="AIRA-Cloud-Test", daemon=True).start()

    def _set_cloud_test_status(self, text: str, *, ok: bool) -> None:
        if not hasattr(self, "cloud_test_status"):
            return
        color = "#34d399" if ok else "#f87171"
        self.cloud_test_status.setStyleSheet(f"color:{color}; font-size:8.8pt; font-weight:600; background:transparent;")
        self.cloud_test_status.setText(text)

    def _prepare_cloud_silent(self) -> None:
        """Best-effort cloud provider init for seamless personal chat mode without popups."""
        provider = self.settings.cloud_provider.casefold()
        model = (self.settings.cloud_model or self.settings.openai_model).strip()
        if not model or looks_like_api_key(model):
            self.assistant.cloud_provider = None
            log_event(self.logger, "cloud", f"Skipped seamless cloud init: invalid or empty model for {provider}")
            return
        try:
            key = self._credential_store().get(f"cloud-api-key:{provider}")
            if not key:
                self.assistant.cloud_provider = None
                log_event(self.logger, "cloud", f"Skipped seamless cloud init: no API key stored for {provider}")
                return
            if provider == "gemini":
                self.assistant.cloud_provider = GeminiChatProvider(key, model)
            elif provider == "freellmapi":
                self.assistant.cloud_provider = OpenAICompatibleChatProvider(
                    "freellmapi", key, model, base_url=self.settings.freellmapi_endpoint
                )
            else:
                self.assistant.cloud_provider = OpenAICompatibleChatProvider(provider, key, model)
        except Exception as exc:  # noqa: BLE001 - fall back seamlessly to local model
            self.assistant.cloud_provider = None
            log_event(self.logger, "cloud", f"Cloud init failed for {provider}: {exc}")
            return

    def _prepare_cloud(self, *, web_search=False):
        provider = self.settings.cloud_provider.casefold()
        model = (self.settings.cloud_model or self.settings.openai_model).strip()
        if not model:
            QMessageBox.information(self, "Cloud model not set", "Choose a model ID in Settings first.")
            return False
        try:
            key = self._credential_store().get(f"cloud-api-key:{provider}")
            if not key:
                QMessageBox.information(self, "Cloud key not set", "Store the selected provider's API key in Settings first.")
                return False
            if provider in ("openrouter", "nvidia"):
                if web_search: raise ValueError("Grounded web search is currently available through Gemini only.")
                self.assistant.cloud_provider = OpenAICompatibleChatProvider(provider, key, model)
            elif provider == "gemini":
                self.assistant.cloud_provider = GeminiChatProvider(key, model)
            elif provider == "freellmapi":
                if web_search: raise ValueError("Grounded web search is currently available through Gemini only.")
                self.assistant.cloud_provider = OpenAICompatibleChatProvider("freellmapi", key, model, base_url=self.gateway_endpoint.text().strip())
            else:
                raise ValueError("Select a supported cloud provider.")
            return True
        except Exception as exc:  # noqa: BLE001 - cloud provider setup boundary surfaces error cleanly
            QMessageBox.critical(self, "Cloud provider unavailable", str(exc))
            return False

    def _credential_store(self):
        if self.credentials is None:
            self.credentials = CredentialSecretStore()
        return self.credentials

    def store_cloud_key(self, *, silent: bool = False):
        key_text = self.key_input.text().strip()
        if not key_text:
            if not silent:
                self._show_settings_toast("Paste an API key first", error=True)
            return
        try:
            provider = self.provider_choice.currentText()
            self._credential_store().set(f"cloud-api-key:{provider}", key_text)
            self.key_input.clear()
            self._refresh_key_badge()
            if self.settings.cloud_consent_mode == "seamless_chat":
                self._prepare_cloud_silent()
            if not silent:
                self._show_settings_toast(f"Saved {provider} key securely ✓")
        except Exception as exc:  # noqa: BLE001 - keyring backend boundary
            self._show_settings_toast(f"Could not store key: {exc}", error=True)

    def forget_cloud_key(self):
        try:
            provider = self.provider_choice.currentText()
            self._credential_store().delete(f"cloud-api-key:{provider}")
            self.assistant.cloud_provider = None
            self._refresh_key_badge()
            self._show_settings_toast(f"Cleared {provider} key")
        except Exception as exc:  # noqa: BLE001 - keyring backend boundary
            self._show_settings_toast(f"Could not remove key: {exc}", error=True)

    def refresh_microphones(self):
        selected = self.settings.microphone_device
        if hasattr(self, "mic_device_combo") and self.mic_device_combo.count() > 0:
            selected = self.mic_device_combo.currentData()
        self.mic_device_combo.clear()
        self.mic_device_combo.addItem("System default", None)
        try:
            devices = AudioRecorder.list_input_devices()
        except RuntimeError:
            devices = []
        for entry in devices:
            self.mic_device_combo.addItem(f"{entry['name']} (#{entry['index']})", entry["index"])
        idx = self.mic_device_combo.findData(selected)
        self.mic_device_combo.setCurrentIndex(max(idx, 0))

    def save_settings(self, *, show_toast: bool = True):
        previous_mic = self.settings.microphone_device
        if hasattr(self, "key_input") and self.key_input.text().strip():
            self.store_cloud_key(silent=True)
        model_text = self.provider_model.currentText().strip()
        if looks_like_api_key(model_text):
            self._show_settings_toast("That looks like an API key in Model ID — paste it in API Key instead.", error=True)
            return
        self.settings.cloud_provider = self.provider_choice.currentText()
        self.settings.cloud_model = model_text
        self.settings.openai_model = self.settings.cloud_model
        self.settings.local_model_file = self.model_path.text().strip()
        if hasattr(self, "mmproj_path"):
            self.settings.local_mmproj_file = self.mmproj_path.text().strip()
        self.settings.llama_server_executable = self.runtime_path.text().strip()
        self.settings.freellmapi_endpoint = self.gateway_endpoint.text().strip()
        if hasattr(self, "brain_mode_choice"):
            self.settings.cloud_consent_mode = str(self.brain_mode_choice.currentData() or "ask")
        if hasattr(self, "live_followup_check"):
            self.settings.live_follow_up_enabled = self.live_followup_check.isChecked()
        self.settings.stt_model_directory = self.stt_path.text().strip()
        self.settings.tts_model_english = self.tts_en.text().strip()
        self.settings.speak_responses = self.speak_check.isChecked()
        self.settings.close_to_tray = self.close_to_tray_check.isChecked()
        self.settings.wake_model_manifest = self.wake_manifest.text().strip()
        self.settings.microphone_device = self.mic_device_combo.currentData()
        self.settings.save(self.settings_path)
        self.assistant.settings = self.settings
        if not self.runtime.running:
            self.assistant.local_provider = None
        if self.settings.cloud_consent_mode == "seamless_chat":
            self._prepare_cloud_silent()
        self._update_local_status()
        self._refresh_key_badge()
        if previous_mic != self.settings.microphone_device and self.wake_listener is not None:
            self.stop_wake()
            if not self.mic_muted and self.settings.wake_word_enabled:
                self.start_wake()
        if show_toast:
            self._show_settings_toast("Saved ✓")

    def _update_local_status(self):
        if self.runtime.running:
            name = Path(self.settings.local_model_file).name if self.settings.local_model_file else self.settings.local_llm_model
            self.local_status.setText(f"Running ({name})")
            self.set_state("Local model running · ready")
        elif self.settings.local_model_file and self.settings.llama_server_executable:
            self.local_status.setText("Ready · starts automatically when needed")
            self.set_state("Local model configured · ready to start")
        elif not self.settings.local_llm_enabled:
            self.local_status.setText("Local model disabled")
            self.set_state("Local tools available · language model disabled")
        else:
            self.local_status.setText("Install llama.cpp and select a GGUF model")
            self.set_state("Local model not installed · computer actions still use safe local tools")

    def choose_runtime(self):
        path, _ = QFileDialog.getOpenFileName(self, "Choose llama-server", "", "llama-server (llama-server.exe)")
        if path: self.runtime_path.setText(path)

    def choose_model(self):
        path, _ = QFileDialog.getOpenFileName(self, "Choose local GGUF model", str(data_directory()), "GGUF models (*.gguf)")
        if path: self.model_path.setText(path)

    def choose_mmproj(self):
        path, _ = QFileDialog.getOpenFileName(
            self, "Choose optional mmproj vision projector GGUF", str(data_directory()), "GGUF models (*.gguf)"
        )
        if path:
            self.mmproj_path.setText(path)

    def download_model(self):
        if self.download_thread is not None:
            return
        filename, url, digest, size_label = (
            "Qwen3.5-0.8B-Q4_0.gguf", self.MODEL_URL, self.MODEL_SHA256, "563 MB"
        )
        target = data_directory() / "models" / filename
        if target.exists():
            self.model_path.setText(str(target)); self.save_settings(); return
        if QMessageBox.question(self, "Download local model", f"Download the English Qwen3.5 0.8B GGUF model ({size_label}) from Hugging Face? AIRA verifies the SHA-256 before keeping it under local models.", QMessageBox.StandardButton.Yes | QMessageBox.StandardButton.No, QMessageBox.StandardButton.No) != QMessageBox.StandardButton.Yes:
            return
        target.parent.mkdir(parents=True, exist_ok=True)
        thread = QThread(self)
        self.downloader = DownloadWorker(url, target, digest)
        self.downloader.moveToThread(thread)
        thread.started.connect(self.downloader.run)
        self.downloader.progress.connect(lambda n: self.local_status.setText(f"Downloading model… {n}%"))
        self.downloader.done.connect(self._download_done)
        self.downloader.done.connect(thread.quit)
        self._register_worker(thread, self.downloader, "download_thread")
        thread.start()

    def _download_done(self, path, error):
        if self._closing:
            return
        if error:
            self.local_status.setText("Model download failed")
            QMessageBox.critical(self, "Model download failed", error)
        else:
            self.model_path.setText(path)
            self.save_settings()
            QMessageBox.information(self, "Model ready", "The local GGUF model was downloaded. Install/select llama-server to run it.")

    def start_local_model(self):
        if self._starting_local_model:
            return
        exe, model = self.runtime_path.text().strip(), self.model_path.text().strip()
        mmproj_text = self.mmproj_path.text().strip() if hasattr(self, "mmproj_path") else self.settings.local_mmproj_file
        if not exe or not model:
            QMessageBox.information(self, "Local model setup", "Select llama-server.exe and a GGUF model first. Use the model download button to get the small Qwen model.")
            return
        self._starting_local_model = True
        self._pending_runtime_paths = (exe, model)
        self.local_status.setText("Starting model · first load may take a minute…")
        self.send_button.setEnabled(False)
        endpoint = urlsplit(self.settings.local_llm_url)
        port = endpoint.port or 8080
        mmproj_arg = Path(mmproj_text) if mmproj_text else None
        def start():
            try: result, error = self.runtime.start(Path(exe), Path(model), mmproj=mmproj_arg, port=port, threads=2), ""
            except Exception as exc: result, error = "", f"{type(exc).__name__}: {exc}"  # noqa: BLE001 - worker boundary
            if not self._closing:
                self.background_result.emit("runtime:" + result, error)
        threading.Thread(target=start, name="AIRA-Local-Model", daemon=True).start()

    def _runtime_started(self, result, error):
        self._starting_local_model = False
        pending = self._pending_runtime_paths
        self._pending_runtime_paths = None
        if self._closing:
            return
        self.send_button.setEnabled(True)
        if error:
            self.local_status.setText("Local model failed to start")
            QMessageBox.critical(self, "Model startup failed", error)
        else:
            exe, model = pending if pending is not None else (self.runtime_path.text().strip(), self.model_path.text().strip())
            self.settings.local_model_file = model
            self.settings.llama_server_executable = exe
            self.settings.save(self.settings_path)
            self.assistant.settings = self.settings
            from .providers.chat_completion import LocalLlamaServer
            self.assistant.local_provider = LocalLlamaServer(
                self.settings.local_llm_url,
                Path(model).name,
                api_key=self.runtime.api_key,
            )
            self.assistant.local_mmproj_enabled = bool(getattr(self.runtime, "mmproj_loaded", False))
            self.local_status.setText(result)
            self.set_state("Local language model ready")
            self.model_idle_timer.setInterval(5 * 60 * 1000)
            self.model_idle_timer.start()

    def stop_local_model(self):
        self.model_idle_timer.stop()
        self.voice_idle_timer.stop()
        self.runtime.stop()
        self.assistant.local_provider = None
        self.assistant.local_mmproj_enabled = False
        self._update_local_status()

    def _refresh_roots(self):
        self.approved_list.clear()
        self.approved_list.addItems(self.settings.approved_roots)

    def add_root(self):
        path = QFileDialog.getExistingDirectory(self, "Approve folder for AIRA")
        if path:
            resolved = str(Path(path).resolve())
            if resolved not in self.settings.approved_roots:
                self.settings.approved_roots.append(resolved); self.settings.save(self.settings_path); self._refresh_roots()

    def remove_root(self):
        item = self.approved_list.currentItem()
        if item and QMessageBox.question(self, "Remove approved folder", f"Stop allowing AIRA to search/read in {item.text()}?", QMessageBox.StandardButton.Yes | QMessageBox.StandardButton.No) == QMessageBox.StandardButton.Yes:
            self.settings.approved_roots.remove(item.text()); self.settings.save(self.settings_path); self._refresh_roots()
            index_path = self.data / "documents.sqlite3"
            if index_path.exists():
                try:
                    index = DocumentIndex(index_path, self.settings.approved_roots)
                    try: index.set_approved_roots(self.settings.approved_roots)
                    finally: index.close()
                except Exception as exc:  # noqa: BLE001 - index cleanup warning boundary
                    QMessageBox.warning(self, "Index cleanup needs attention", f"The folder permission was removed, but the local index cleanup failed: {type(exc).__name__}")

    def _refresh_preferences(self):
        if not hasattr(self, "preference_list"): return
        self.preferences = self.store.preferences()
        self.preference_list.clear()
        self.preference_list.addItems([row[1] for row in self.preferences])

    def add_preference(self):
        value, ok = QInputDialog.getText(self, "Remember preference", "Preference to store on this device:")
        if ok:
            try: self.store.save_preference(value); self._refresh_preferences()
            except ValueError as exc: QMessageBox.warning(self, "Not saved", str(exc))

    def edit_preference(self):
        row = self.preference_list.currentRow()
        if row < 0: return
        ident, content = self.preferences[row][0], self.preferences[row][1]
        value, ok = QInputDialog.getText(self, "Edit preference", "Update this saved preference:", text=content)
        if ok:
            try: self.store.update_preference(ident, value); self._refresh_preferences()
            except (ValueError, KeyError) as exc: QMessageBox.warning(self, "Not updated", str(exc))

    def delete_preference(self):
        row = self.preference_list.currentRow()
        if row < 0: return
        ident, content = self.preferences[row][0], self.preferences[row][1]
        if QMessageBox.question(self, "Delete preference", f"Delete this local preference?\n\n{content}", QMessageBox.StandardButton.Yes | QMessageBox.StandardButton.No) == QMessageBox.StandardButton.Yes:
            self.store.delete_preference(ident); self._refresh_preferences()

    def search_transcripts(self):
        query = self.transcript_search.text().strip()
        if not query: return
        matches = self.store.search_messages(query)
        report = "\n\n".join(f"{row['created_at']} · {row['role']}\n{row['text']}" for row in matches)
        QMessageBox.information(self, f"Transcript matches ({len(matches)})", report[:12000] or "No matching messages.")

    def export_transcripts(self):
        path, _ = QFileDialog.getSaveFileName(self, "Export transcripts", "aira-transcripts.csv", "CSV (*.csv)")
        if path:
            self.store.export_transcripts(Path(path)); QMessageBox.information(self, "Export complete", f"Transcript CSV saved to:\n{path}")

    def delete_transcripts(self):
        if QMessageBox.question(self, "Delete transcripts", "Permanently delete all saved conversation text on this device? This cannot be undone.", QMessageBox.StandardButton.Yes | QMessageBox.StandardButton.No, QMessageBox.StandardButton.No) != QMessageBox.StandardButton.Yes:
            return
        self.store.delete_transcripts()
        while self.chat_area.count():
            item = self.chat_area.takeAt(0)
            if item.layout():
                while item.layout().count():
                    child = item.layout().takeAt(0)
                    if child.widget(): child.widget().deleteLater()
        self._add_bubble("assistant", "Saved transcripts were deleted.")

    def backup_database(self):
        path, _ = QFileDialog.getSaveFileName(self, "Back up AIRA data", "aira-backup.sqlite3", "SQLite database (*.sqlite3)")
        if path:
            try: self.store.backup_to(Path(path)); QMessageBox.information(self, "Backup complete", f"Backup saved to:\n{path}")
            except Exception as exc: QMessageBox.critical(self, "Backup failed", str(exc))  # noqa: BLE001 - backup UI boundary

    def restore_database(self):
        path, _ = QFileDialog.getOpenFileName(self, "Restore AIRA database backup", "", "SQLite database (*.sqlite3 *.db)")
        if not path: return
        if QMessageBox.question(self, "Restore backup", "Restore conversations, preferences and history? A safety copy of current data will be retained.", QMessageBox.StandardButton.Yes | QMessageBox.StandardButton.No, QMessageBox.StandardButton.No) != QMessageBox.StandardButton.Yes: return
        try:
            safety = self.store.restore_from(Path(path))
            self.assistant.conversation_id = str(uuid.uuid4())
            self._refresh_preferences()
            QMessageBox.information(self, "Restore complete", f"Previous database saved at:\n{safety}")
        except Exception as exc: QMessageBox.critical(self, "Restore failed", str(exc))  # noqa: BLE001 - restore UI boundary

    def refresh_apps(self):
        if self.app_catalog_loading:
            return
        self.app_catalog_loading = True
        self.set_state("Refreshing application catalogue…")
        self._launch_worker(self._discover_app_catalogue, self._apps_loaded)

    def _discover_app_catalogue(self):
        entries = discover_apps()
        for item in self.settings.custom_apps:
            try:
                entry = register_app(item["name"], item["target"])
                if all(app.target.casefold() != entry.target.casefold() for app in entries):
                    entries.append(entry)
            except (KeyError, OSError, ValueError):
                continue
        return entries

    def _apps_loaded(self, entries, error):
        self.app_catalog_loading = False
        if error:
            self.apps = []
            self.set_state("Application catalogue unavailable", error=True)
            QMessageBox.warning(self, "Catalogue refresh failed", error)
        else:
            self.apps = entries or []
            self.assistant.cached_apps = list(self.apps)
            self.set_state(f"Application catalogue ready · {len(self.apps)} apps")
        self.filter_apps()

    def filter_apps(self, *_):
        if not hasattr(self, "app_list"): return
        query = self.app_query.text().casefold()
        self.app_list.clear()
        for entry in self.apps:
            if query in entry.name.casefold(): self.app_list.addItem(f"{entry.name}    ·    {entry.target}")

    def add_app(self):
        path, _ = QFileDialog.getOpenFileName(self, "Choose application or shortcut", "", "Applications (*.exe *.lnk);;All files (*)")
        if not path: return
        name, ok = self._text_dialog("Register application", "Name for this application:", Path(path).stem)
        if ok and name.strip():
            entry = register_app(name, path)
            self.settings.custom_apps.append({"name": entry.name, "target": entry.target})
            self.settings.save(self.settings_path); self.refresh_apps()

    @staticmethod
    def _text_dialog(title, prompt, initial=""):
        dialog = QDialog()
        dialog.setWindowTitle(title)
        layout = QVBoxLayout(dialog); layout.addWidget(QLabel(prompt)); edit = QLineEdit(initial); layout.addWidget(edit)
        buttons = QDialogButtonBox(QDialogButtonBox.StandardButton.Ok | QDialogButtonBox.StandardButton.Cancel)
        buttons.accepted.connect(dialog.accept); buttons.rejected.connect(dialog.reject); layout.addWidget(buttons)
        ok = dialog.exec() == QDialog.DialogCode.Accepted
        return edit.text(), ok

    def launch_selected(self):
        item = self.app_list.currentItem()
        if not item: return
        name = item.text().split("    ·    ", 1)[0]
        entry = next((x for x in self.apps if x.name == name), None)
        if not entry: return
        try:
            message = launch_app(entry)
            self.store.add_task(f"Launch {entry.name}", "completed", "Launch request issued; app readiness not verified")
            QMessageBox.information(self, "Launch requested", message)
        except (OSError, ValueError) as exc:
            QMessageBox.critical(self, "Launch failed", str(exc))

    def search_files(self):
        query = self.file_query.text().strip()
        if not query: return
        if not self.settings.approved_roots:
            QMessageBox.information(self, "Approve a folder", "Add an approved folder in Settings before searching."); return
        try:
            self.file_paths = search_files(self.settings.approved_roots, query)
            self.file_list.clear(); self.file_list.addItems([str(p) for p in self.file_paths])
        except (OSError, ValueError) as exc:
            QMessageBox.critical(self, "Search failed", str(exc))

    def read_file(self):
        row = self.file_list.currentRow()
        if row < 0: return
        path = self.file_paths[row]
        try:
            if not within_roots(path, self.settings.approved_roots):
                raise PermissionError("This file is no longer inside an approved folder.")
            content = extract_document(path)
            self._show_text_dialog(f"Read {path.name}", content[:12000])
        except Exception as exc:  # noqa: BLE001 - document read UI boundary
            QMessageBox.critical(self, "Document read failed", str(exc))

    def _launch_worker(self, callback, finished):
        if self.background_thread is not None:
            QMessageBox.information(self, "AIRA is busy", "Wait for the current background operation to finish."); return
        thread = QThread(self)
        worker = FunctionWorker(callback)
        worker.moveToThread(thread)
        thread.started.connect(worker.run)
        worker.done.connect(finished)
        worker.done.connect(thread.quit)
        self._register_worker(thread, worker, "background_thread")
        thread.start()

    def build_document_index(self):
        if not self.settings.approved_roots:
            QMessageBox.information(self, "Approve folders", "Approve one or more folders first."); return
        self.background_cancel.clear()
        self.cancel_background_button.setEnabled(True)
        self.files_progress.setText("Indexing approved documents…")
        self.set_state("Building local document index…")
        def build():
            index = DocumentIndex(self.data / "documents.sqlite3", self.settings.approved_roots)
            try:
                return index.rebuild(
                    progress=lambda done, total: self.background_result.emit(f"progress:Indexing {done}/{total}", ""),
                    cancelled=self.background_cancel.is_set,
                )
            finally: index.close()
        self._launch_worker(build, self._index_done)

    def _index_done(self, result, error):
        self.cancel_background_button.setEnabled(False)
        self.files_progress.setText("")
        if error:
            self.set_state("Document indexing failed", error=True); QMessageBox.critical(self, "Index failed", error); return
        if result.get("cancelled"):
            self.set_state("Document indexing cancelled")
            QMessageBox.information(self, "Index cancelled", "Document indexing was cancelled before completion.")
            return
        self.set_state("Local document index ready")
        QMessageBox.information(self, "Index complete", f"Indexed {result['chunks_indexed']} text passages from the approved folders.\nWarnings: {len(result['warnings'])}")

    def search_document_text(self):
        query = self.file_query.text().strip()
        if not query: return
        try:
            index = DocumentIndex(self.data / "documents.sqlite3", self.settings.approved_roots)
            try: hits = index.search(query)
            finally: index.close()
            report = "\n\n".join(f"{hit['path']}" + (f" · page {hit['page']}" if hit['page'] else "") + f"\n{hit['snippet']}" for hit in hits)
            self._show_text_dialog(f"Document matches ({len(hits)})", report[:12000] or "No matching indexed document text.")
        except Exception as exc:  # noqa: BLE001 - document search UI boundary
            QMessageBox.critical(self, "Document search failed", f"Build the index first.\n\n{exc}")

    def ocr_selected(self):
        row = self.file_list.currentRow()
        if row < 0: return
        path = self.file_paths[row]
        if path.suffix.casefold() not in {".pdf", ".png", ".jpg", ".jpeg", ".tif", ".tiff", ".bmp"}:
            QMessageBox.information(self, "Choose a scan", "Select a PDF or image file first."); return
        if not within_roots(path, self.settings.approved_roots):
            QMessageBox.warning(self, "OCR stopped", "This file is no longer inside an approved folder."); return
        self.background_cancel.clear()
        self.cancel_background_button.setEnabled(True)
        self.files_progress.setText(f"Running local OCR on {path.name}…")
        self.set_state("Running local OCR…")
        self._launch_worker(
            lambda: ocr_document(
                path,
                languages="eng",
                approved_roots=list(self.settings.approved_roots),
                progress=lambda done, total: self.background_result.emit(f"progress:OCR page {done}/{total}", ""),
                cancelled=self.background_cancel.is_set,
            ),
            self._ocr_done,
        )

    def _ocr_done(self, result, error):
        self.cancel_background_button.setEnabled(False)
        self.files_progress.setText("")
        if error:
            self.set_state("OCR unavailable", error=True); QMessageBox.critical(self, "OCR failed", f"Install Tesseract and the selected language data.\n\n{error}"); return
        if result.get("cancelled"):
            self.set_state("OCR cancelled")
            QMessageBox.information(self, "OCR cancelled", "Local OCR was cancelled before completion.")
            return
        self.set_state("OCR complete · text stayed local")
        warnings = "\n\nWarnings:\n" + "\n".join(result["warnings"]) if result["warnings"] else ""
        self._show_text_dialog("OCR result", (str(result["text"])[:10000] or "No text was extracted.") + warnings[:2500])

    def move_file(self):
        row = self.file_list.currentRow()
        if row < 0:
            QMessageBox.information(self, "Choose a file", "Select one search result first."); return
        source = self.file_paths[row]
        destination, _ = QFileDialog.getSaveFileName(self, "Choose destination inside an approved folder", str(source.parent / source.name))
        if not destination:
            return
        try:
            operation = FileOperationService(self.settings.approved_roots, self.store).move(source, Path(destination))
            self.store.add_task("Move approved file", "completed", "Move was journaled")
            QMessageBox.information(self, "Move complete", f"Moved to:\n{operation['destination']}\n\nUse Undo last move if needed.")
            self.search_files()
        except Exception as exc:  # noqa: BLE001 - file move UI boundary
            QMessageBox.critical(self, "Move stopped", str(exc))

    def create_file(self):
        if not self.settings.approved_roots:
            QMessageBox.information(self, "Approve a folder", "Add an approved folder in Settings first.")
            return
        destination, _ = QFileDialog.getSaveFileName(
            self, "Create empty file inside an approved folder", self.settings.approved_roots[0], "All files (*)")
        if not destination:
            return
        try:
            operation = FileOperationService(self.settings.approved_roots, self.store).create_file(Path(destination))
            self.store.add_task("Create approved file", "completed", "Empty file created and journaled")
            self.set_state("File created · local")
            QMessageBox.information(self, "File created", f"Created:\n{operation['destination']}")
            self.search_files()
        except Exception as exc:  # noqa: BLE001 - file creation UI boundary
            QMessageBox.critical(self, "Creation stopped", str(exc))

    def rename_file(self):
        row = self.file_list.currentRow()
        if row < 0:
            QMessageBox.information(self, "Choose a file", "Select one search result first.")
            return
        source = self.file_paths[row]
        new_name, accepted = QInputDialog.getText(self, "Rename approved file", "New file name:", text=source.name)
        if not accepted or not new_name.strip() or new_name.strip() == source.name:
            return
        try:
            operation = FileOperationService(self.settings.approved_roots, self.store).rename(source, new_name)
            self.store.add_task("Rename approved file", "completed", "Rename was journaled")
            QMessageBox.information(self, "File renamed", f"Renamed to:\n{operation['destination']}\n\nUse Undo last file change to reverse it.")
            self.search_files()
        except Exception as exc:  # noqa: BLE001 - file rename UI boundary
            QMessageBox.critical(self, "Rename stopped", str(exc))

    def undo_move(self):
        operations = self.store.recent_file_operations(50)
        record = next((op for op in operations if op["action"] in {"move", "rename", "create"} and op["status"] == "completed"), None)
        if record is None:
            QMessageBox.information(self, "Nothing to undo", "There is no completed create, move, or rename to undo."); return
        if record["action"] == "create" and QMessageBox.question(
                self, "Remove the file AIRA created?",
                f"Undo creation and remove this unchanged file?\n\n{record['destination']}",
                QMessageBox.StandardButton.Yes | QMessageBox.StandardButton.No,
                QMessageBox.StandardButton.No) != QMessageBox.StandardButton.Yes:
            return
        try:
            FileOperationService(self.settings.approved_roots, self.store).undo(record["operation_id"])
            QMessageBox.information(self, "File operation undone", "The file was restored to its original location.")
            self.search_files()
        except Exception as exc:  # noqa: BLE001 - file undo UI boundary
            QMessageBox.critical(self, "Undo stopped", str(exc))

    def choose_stt(self):
        path = QFileDialog.getExistingDirectory(self, "Choose local faster-whisper model folder")
        if path: self.stt_path.setText(path)

    def download_stt(self):
        if self.background_thread is not None:
            QMessageBox.information(self, "AIRA is busy", "Wait for the current background operation first."); return
        if QMessageBox.question(self, "Download speech model", "Download the English-only faster-whisper tiny.en model (about 75 MB) from Systran/Hugging Face? It is stored locally and used on this device.", QMessageBox.StandardButton.Yes | QMessageBox.StandardButton.No, QMessageBox.StandardButton.No) != QMessageBox.StandardButton.Yes:
            return
        target = data_directory() / "models" / "faster-whisper-tiny.en"
        thread = QThread(self)
        worker = WhisperDownloadWorker(target)
        worker.moveToThread(thread)
        thread.started.connect(worker.run)
        worker.done.connect(self._stt_download_done)
        worker.done.connect(thread.quit)
        self._register_worker(thread, worker, "background_thread")
        self.voice_status.setText("Downloading English speech model…")
        thread.start()

    def _stt_download_done(self, path, error):
        if error:
            self.voice_status.setText("Speech model download failed")
            QMessageBox.critical(self, "Speech model download failed", error)
        else:
            self.stt_path.setText(path)
            self.settings.stt_model_directory = path
            self.settings.save(self.settings_path)
            self.voice_status.setText("English Whisper tiny.en ready · local speech recognition")
            QMessageBox.information(self, "Speech model ready", f"The model was installed locally at:\n{path}")

    def download_piper_voice(self):
        if self.background_thread is not None:
            QMessageBox.information(self, "AIRA is busy", "Wait for the current background operation to finish.")
            return
        voice = data_directory() / "models" / "piper-voices"
        expected = voice / "en" / "en_US" / "joe" / "medium" / "en_US-joe-medium.onnx"
        if expected.is_file():
            self._piper_voice_downloaded(str(expected), "")
            return
        if QMessageBox.question(
            self,
            "Download English speech voice",
            "Download the optional English Piper Joe medium voice (about 63 MB)? AIRA checks the model checksum and keeps the model card with it.",
            QMessageBox.StandardButton.Yes | QMessageBox.StandardButton.No,
            QMessageBox.StandardButton.No,
        ) != QMessageBox.StandardButton.Yes:
            return
        thread = QThread(self)
        worker = PiperVoiceDownloadWorker(voice)
        worker.moveToThread(thread)
        thread.started.connect(worker.run)
        worker.done.connect(self._piper_voice_downloaded)
        worker.done.connect(thread.quit)
        self._register_worker(thread, worker, "background_thread")
        self.voice_status.setText("Downloading optional English voice…")
        thread.start()

    def _piper_voice_downloaded(self, path, error):
        if error:
            self.voice_status.setText("English voice download failed")
            QMessageBox.critical(self, "Voice download failed", error)
            return
        self.tts_en.setText(path)
        self.settings.tts_model_english = path
        self.settings.save(self.settings_path)
        self.voice_status.setText("English Piper voice ready")
        QMessageBox.information(self, "Voice ready", "Local English speech output is configured.")

    def choose_wake_manifest(self):
        path, _ = QFileDialog.getOpenFileName(self, "Choose validated AYRA wake bundle", str(data_directory()), "Wake manifest (manifest.json)")
        if not path:
            return
        try:
            bundle = load_wake_manifest(Path(path))
        except (OSError, ValueError) as exc:
            QMessageBox.warning(self, "Wake bundle not accepted", str(exc))
            return
        self.settings.wake_model_manifest = str(Path(path).resolve())
        self.settings.wake_model_aira = str(bundle["models"]["aira"])
        self.settings.wake_model_hey_aira = str(bundle["models"]["hey_aira"])
        self.wake_manifest.setText(self.settings.wake_model_manifest)
        self.settings.save(self.settings_path)
        self.voice_status.setText("Validated AYRA wake bundle selected · unmute the microphone to start standby")

    def choose_tts(self, language):
        path, _ = QFileDialog.getOpenFileName(self, f"Choose local {language} Piper voice", "", "Piper voice (*.onnx)")
        if path:
            self.tts_en.setText(path)

    def set_wake_enabled(self, enabled):
        self.settings.wake_word_enabled = enabled; self.settings.save(self.settings_path)
        if enabled:
            self.mic_muted = False
            self.mic_button.setChecked(True)
            self.start_wake(force=True)
        else: self.stop_wake()

    def start_wake(self, *, force=False):
        if (self.mic_muted and not force) or self.wake_listener is not None or self.wake_start_thread is not None: return
        if not self.settings.wake_model_manifest:
            self.voice_status.setText("Wake standby requested · choose a validated AYRA bundle in Settings")
            self.mic_muted = True
            self.mic_button.setChecked(False)
            self.mic_button.setText("●  Mic muted · setup needed")
            self.set_state("Microphone muted · validated wake bundle not configured", error=True)
            return
        self.mic_button.setText("●  Mic starting · Mute")
        self.voice_status.setText("Loading local wake models and opening microphone…")
        self.set_state("Starting local wake standby")
        self.wake_generation += 1
        generation = self.wake_generation
        cancellation = threading.Event()
        self.wake_start_cancel = cancellation

        def create_and_start_listener():
            if cancellation.is_set():
                raise RuntimeError("Wake startup cancelled before model loading.")
            bundle = load_wake_manifest(Path(self.settings.wake_model_manifest))
            if getattr(sys, "frozen", False):
                feature_dir = Path(sys._MEIPASS) / "openwakeword" / "resources" / "models"
            else:
                feature_dir = Path(__file__).resolve().parents[1] / ".models" / "openwakeword-feature"
            detector = OpenWakeWordDetector(
                bundle["models"], threshold=bundle["thresholds"],
                melspec_model_path=feature_dir / "melspectrogram.onnx",
                embedding_model_path=feature_dir / "embedding_model.onnx",
                speaker_verifier=bundle.get("speaker_verifier"),
            )
            if cancellation.is_set():
                detector.close()
                raise RuntimeError("Wake startup cancelled before microphone access.")
            listener = WakeWordListener(
                detector,
                lambda event: self.background_result.emit("wake:" + event.phrase_id, "") if not self._closing else None,
                device=self.settings.microphone_device,
                on_error=lambda err: self.background_result.emit("wake-error", err) if not self._closing else None,
            )
            listener.start()
            if cancellation.is_set():
                listener.stop()
                raise RuntimeError("Wake startup cancelled while opening the microphone.")
            return listener

        self.wake_start_thread = QThread(self)
        self.wake_start_worker = WakeStartWorker(create_and_start_listener, generation)
        self.wake_start_worker.moveToThread(self.wake_start_thread)
        self.wake_start_thread.started.connect(self.wake_start_worker.run)
        self.wake_start_worker.done.connect(self._wake_start_done)
        self.wake_start_worker.done.connect(
            self.wake_start_thread.quit, Qt.ConnectionType.DirectConnection)
        self.wake_start_worker.done.connect(self.wake_start_worker.deleteLater)
        self.wake_start_thread.finished.connect(self.wake_start_thread.deleteLater)
        self.wake_start_thread.finished.connect(self._wake_start_finished)
        self.wake_start_thread.start()

    def _wake_start_done(self, listener, error, generation):
        if generation != self.wake_generation or self.mic_muted or not self.settings.wake_word_enabled:
            if listener is not None:
                listener.stop()
            self.voice_status.setText("Wake startup cancelled · microphone muted")
            return
        if error:
            self.mic_muted = True
            self.mic_button.setChecked(False)
            self.mic_button.setText("●  Mic muted · setup needed")
            self.voice_status.setText(f"Wake standby unavailable: {error}")
            self.set_state("Microphone muted · wake engine unavailable", error=True)
            return
        self.wake_listener = listener
        self.mic_muted = False
        self.mic_button.setChecked(True)
        self.mic_button.setText("●  Mic live · Mute")
        self.voice_status.setText("AYRA wake standby active · local audio processing")
        self.set_state("Wake standby · local audio processing")

    def _wake_start_finished(self):
        self.wake_start_thread = None
        self.wake_start_worker = None
        self.wake_start_cancel = None
        if (
            not self._closing
            and not self.mic_muted
            and self.settings.wake_word_enabled
            and self.wake_listener is None
            and self.recorder is None
        ):
            QTimer.singleShot(0, self.start_wake)

    def stop_wake(self):
        self.wake_generation += 1
        if self.wake_start_cancel is not None:
            self.wake_start_cancel.set()
        listener, self.wake_listener = self.wake_listener, None
        if listener: listener.stop()

    def toggle_mute(self, checked):
        self.mic_muted = not checked
        if self.mic_muted:
            self.voice_capture_pending = False
            self.capture_timer.stop()
            self.stop_wake()
            if self.recorder:
                self.recorder.discard(); self.recorder = None
            self.mic_button.setText("●  Mic muted")
            self.set_state("Microphone muted")
        else:
            self.mic_button.setText("●  Mic live · Mute")
            if self.settings.wake_word_enabled: self.start_wake()
            else: self.set_state("Microphone enabled · start manual voice input")

    def start_voice(self, *, automatic=False):
        if self.voice_capture_pending or self._stt_busy:
            return
        if self.recorder:
            self.finish_voice_capture()
            return
        if not self.settings.stt_model_directory:
            QMessageBox.information(self, "Speech model needed", "Choose an installed English faster-whisper model in Settings.")
            self._navigate(3)
            return
        self.voice_auto_send = automatic
        if self.runtime.running:
            # Keep local LLM warm during voice capture when enough free RAM remains.
            avail = self.runtime.available_memory_bytes()
            if not (avail is not None and avail >= 1_500_000_000):
                self.voice_capture_pending = True
                self.set_state("Releasing model memory for speech…")
                threading.Thread(target=self._release_model_for_voice, daemon=True, name="AIRA-Model-Release").start()
                return
        self._begin_voice_capture(automatic)

    def _release_model_for_voice(self):
        try:
            self.runtime.stop()
            error = ""
        except Exception as exc:  # noqa: BLE001 - worker boundary reports model release error
            error = f"{type(exc).__name__}: {exc}"
        self.background_result.emit("model-stopped-for-voice", error)

    def _begin_voice_capture(self, automatic=False):
        try:
            self.stop_wake()
            self.model_idle_timer.stop()
            self.voice_idle_timer.stop()
            self.recorder = AudioRecorder(
                device=self.settings.microphone_device,
                max_seconds=15 if automatic else 120,
                stop_on_silence=automatic,
                silence_seconds=0.9 if self.live_conversation_active else 1.0,
                on_silence=self.voice_capture_done.emit if automatic else None,
                on_level=self.audio_level_signal.emit,
                no_speech_seconds=7.0 if (automatic and self.live_conversation_active) else None,
                on_no_speech=self.voice_no_speech.emit if (automatic and self.live_conversation_active) else None,
            )
            self.recorder.start()
            self.voice_auto_send = automatic
            self.voice_button.setText("Listening · click to stop" if automatic else "Stop & transcribe")
            self.voice_status.setText(
                "Listening locally · silence ends the turn; audio stays in memory" if automatic
                else "Microphone live · audio held in memory; press stop to transcribe"
            )
            self.capture_timer.start(15_000 if automatic else 120_000)
            self.mic_muted = False
            self.mic_button.setChecked(True)
            self.mic_button.setText("●  Mic live · Mute")
            self.set_state("Listening · audio stays in memory")
        except Exception as exc:  # noqa: BLE001 - audio capture device boundary
            self.recorder = None
            self.voice_button.setText("Start voice input")
            self.voice_status.setText("Microphone unavailable")
            self.set_state("Microphone unavailable", error=True)
            QMessageBox.critical(self, "Microphone unavailable", str(exc))

    def finish_voice_capture(self):
        self.capture_timer.stop()
        if not self.recorder:
            return
        try:
            clip = self.recorder.stop()
            self.recorder = None
        except Exception as exc:  # noqa: BLE001 - audio capture stop boundary discards audio safely
            self.recorder = None
            self.voice_status.setText(f"Capture failed · audio discarded ({type(exc).__name__})")
            self.voice_button.setText("Start voice input")
            self.set_state("Microphone capture failed", error=True)
            return
        self._stt_busy = True
        self.voice_button.setText("Transcribing…")
        self.voice_button.setEnabled(False)

        model_dir = self.settings.stt_model_directory

        def transcribe():
            try:
                if self._stt_recognizer is None or self._stt_model_dir_loaded != model_dir:
                    if self._stt_recognizer is not None:
                        self._stt_recognizer.close()
                    self._stt_recognizer = FasterWhisperRecognizer(Path(model_dir), cpu_threads=2)
                    self._stt_model_dir_loaded = model_dir
                result = self._stt_recognizer.transcribe(clip.samples)
                if not self._closing:
                    self.background_result.emit("voice:" + result.text, "")
            except Exception as exc:  # noqa: BLE001 - STT thread isolates transcription failures
                if not self._closing:
                    self.background_result.emit("voice:", f"{type(exc).__name__}: {exc}")

        threading.Thread(target=transcribe, daemon=True, name="AIRA-STT").start()

    def _voice_done(self, text, error):
        self.voice_idle_timer.start()
        self.voice_button.setEnabled(True); self.voice_button.setText("Start voice input")
        if error:
            self.voice_auto_send = False
            self.voice_status.setText("Transcription failed · audio discarded")
            QMessageBox.critical(self, "Speech recognition failed", error)
        else:
            if self.live_conversation_active and is_closing_phrase(text):
                self.toggle_live_conversation(False)
                self._add_bubble("user", text)
                self._add_bubble("assistant", "Standing by.")
                self.hud.set_reply("Standing by.")
                return
            self.input.setPlainText(text); self.voice_status.setText("Transcript ready · review and edit before Send")
            if self.voice_auto_send and text.strip():
                self.voice_auto_send = False
                direct = Assistant.direct_action(text)
                if direct and (direct[0].startswith("filesystem.") or direct[0] == "files.delete" or
                               direct[0].startswith("input.") or direct[0] in {"web.fetch", "windows.close_app"} or
                               direct[0] in {"windows.lock", "windows.sleep", "windows.restart", "windows.shutdown"}):
                    corrected, accepted = QInputDialog.getMultiLineText(
                        self, "Review voice command", "Check or correct the transcript before this file or system action:", text)
                    if not accepted or not corrected.strip():
                        self.voice_status.setText("Voice action cancelled · no action taken")
                        return
                    self.input.setPlainText(corrected.strip())
                self._last_prompt_was_voice = True
                QTimer.singleShot(0, self.send)
            else:
                self.voice_auto_send = False
        if not self.mic_muted and self.settings.wake_word_enabled: self.start_wake()

    def _background_done(self, first, second):
        if self._closing:
            return
        if first == "tts-error" or first.startswith("tts-error:"):
            gen = int(first.split(":", 1)[1]) if ":" in first else self._tts_generation
            if gen != self._tts_generation:
                return
            self._is_speaking = False
            self.stop_speaking_button.setVisible(False)
            self.voice_status.setText(f"Speech unavailable: {second}")
            self.set_state("Ready · speech unavailable", error=True)
        elif first == "tts-finished" or first.startswith("tts-finished:"):
            gen = int(first.split(":", 1)[1]) if ":" in first else self._tts_generation
            if gen != self._tts_generation:
                return
            self._is_speaking = False
            self.stop_speaking_button.setVisible(False)
            self.set_state("Local mode · ready")
            if self.live_conversation_active and self.settings.live_follow_up_enabled and self.recorder is None:
                QTimer.singleShot(250, lambda: self.start_voice(automatic=True) if self.live_conversation_active else None)
        elif first == "wake-error":
            self.wake_listener = None
            self.mic_muted = True
            self.mic_button.setChecked(False)
            self.mic_button.setText("●  Mic muted · wake error")
            self.voice_status.setText(f"Wake listener stopped: {second}")
            self.set_state("Wake standby stopped · check microphone", error=True)
        elif first.startswith("progress:"):
            message = first.removeprefix("progress:")
            if hasattr(self, "files_progress"):
                self.files_progress.setText(message)
            self.set_state(message)
        elif first.startswith("wake:"):
            self.stop_wake()
            self.voice_status.setText(f"Wake phrase heard ({first.removeprefix('wake:')}) · listening")
            if not self.isVisible() or self.isMinimized():
                self.hud.summon()
            if not self.settings.stt_model_directory:
                self.voice_status.setText("Wake is ready · install English speech recognition to understand requests")
                self.set_state("Wake standby · speech model needed")
                self.start_wake()
            else:
                if self.settings.live_follow_up_enabled:
                    self.toggle_live_conversation(True)
                else:
                    self.start_voice(automatic=True)
        elif first.startswith("voice:"):
            self._stt_busy = False
            self._voice_done(first.removeprefix("voice:"), second)
        elif first == "model-stopped-for-voice":
            was_pending = self.voice_capture_pending
            self.voice_capture_pending = False
            self.assistant.local_provider = None
            if not was_pending or self.mic_muted:
                return
            if second:
                self.set_state("Could not release local model memory", error=True)
                QMessageBox.warning(self, "Speech memory", second)
            else:
                self._begin_voice_capture(self.voice_auto_send)
        elif first.startswith("cloud-test:"):
            parts = first.split(":")
            ok = len(parts) > 1 and parts[1] == "ok"
            elapsed = parts[2] if len(parts) > 2 else "0"
            if hasattr(self, "test_cloud_button"):
                self.test_cloud_button.setEnabled(True)
            if ok:
                self._set_cloud_test_status(f"{second} · {elapsed} ms", ok=True)
                self._refresh_key_badge()
            else:
                self._set_cloud_test_status(second, ok=False)
        elif first.startswith("runtime:"):
            self._runtime_started(first.removeprefix("runtime:"), second)
        else:
            log_event(self.logger, "app", f"Ignored unrecognized background event: {first[:60]}")

    def diagnostics_report(self) -> str:
        log_tail = read_recent_logs(self.log_path, max_lines=5)
        details = [
            f"Python: {platform.python_version()}",
            f"OS: {platform.platform()}",
            f"Data: {self.data}",
            f"Log file: {self.log_path}",
            f"Database: {self.store.quick_check()}",
            f"Tesseract: {_find_tesseract() or 'not found'}",
            f"PySide6: {importlib.util.find_spec('PySide6') is not None}",
            f"faster-whisper: {importlib.util.find_spec('faster_whisper') is not None}",
            f"sounddevice: {importlib.util.find_spec('sounddevice') is not None}",
            f"STT model: {self.settings.stt_model_directory or 'not configured'}",
            f"Wake bundle: {self.settings.wake_model_manifest or 'not configured'}",
            f"Local model: {Path(self.settings.local_model_file).is_file()}",
            f"llama-server: {Path(self.settings.llama_server_executable).is_file()}",
        ]
        if log_tail:
            details.append("\nRecent sanitized logs (aira.log):\n" + "\n".join(log_tail))
        llama_tail = read_recent_logs(self.llama_log_path, max_lines=10)
        if llama_tail:
            details.append("\nRecent llama-server logs (llama-server.log):\n" + "\n".join(llama_tail))
        return "\n".join(details)

    def diagnostics(self):
        dialog = QDialog(self)
        dialog.setWindowTitle("AIRA diagnostics")
        dialog.resize(680, 420)
        layout = QVBoxLayout(dialog)
        view = QPlainTextEdit(self.diagnostics_report())
        view.setReadOnly(True)
        view.setAccessibleName("AIRA diagnostics report")
        layout.addWidget(view)
        buttons = QDialogButtonBox(QDialogButtonBox.StandardButton.Close)
        buttons.rejected.connect(dialog.reject)
        layout.addWidget(buttons)
        dialog.exec()

    def set_startup(self, enabled):
        if sys.platform != "win32": return
        try:
            self.settings.start_with_windows = enabled; self._write_startup(enabled); self.settings.save(self.settings_path)
        except OSError as exc:
            QMessageBox.critical(self, "Startup setting failed", str(exc))
            self.startup_check.blockSignals(True)
            self.startup_check.setChecked(not enabled)
            self.startup_check.blockSignals(False)

    def set_close_to_tray(self, enabled):
        if enabled and not QSystemTrayIcon.isSystemTrayAvailable():
            self.close_to_tray_check.blockSignals(True)
            self.close_to_tray_check.setChecked(False)
            self.close_to_tray_check.blockSignals(False)
            QMessageBox.information(self, "System tray unavailable", "AIRA cannot hide to tray because this Windows session has no available notification area.")
            return
        self.settings.close_to_tray = enabled
        self.settings.save(self.settings_path)

    def _write_startup(self, enabled):
        script = Path(__file__).resolve().parents[1] / "main.py"
        WindowsStartupManager().set_enabled(enabled, Path(sys.executable), script, packaged=bool(getattr(sys, "frozen", False)))

    def _setup_tray(self):
        if not QSystemTrayIcon.isSystemTrayAvailable(): return
        self.tray = QSystemTrayIcon(self)
        self.tray.setToolTip("AIRA Personal Assistant")
        tray_icon = _load_icon("aira_tray.png")
        if tray_icon.isNull():
            tray_icon = self.style().standardIcon(self.style().StandardPixmap.SP_ComputerIcon)
        self.tray.setIcon(tray_icon)
        menu = QMenu()
        show = QAction("Show AIRA", self); show.triggered.connect(self.showNormal); menu.addAction(show)
        exit_action = QAction("Exit", self); exit_action.triggered.connect(self._exit_app); menu.addAction(exit_action)
        self.tray.setContextMenu(menu); self.tray.activated.connect(lambda reason: self.showNormal() if reason == QSystemTrayIcon.ActivationReason.Trigger else None); self.tray.show()

    def _exit_app(self):
        self.force_exit = True
        self.close()

    def closeEvent(self, event):
        if self.settings.close_to_tray and hasattr(self, "tray") and self.tray.isVisible() and not self.force_exit:
            self.hide()
            event.ignore()
            return
        self._closing = True
        self.live_conversation_active = False
        self.assistant.timers.cancel_all()
        if hasattr(self, "vitals_timer"):
            self.vitals_timer.stop()
        if hasattr(self, "hud"):
            self.hud.close()
        if hasattr(self, "hotkey_filter"):
            app_inst = QApplication.instance()
            if app_inst is not None:
                app_inst.removeNativeEventFilter(self.hotkey_filter)
            self.hotkey_filter.unregister()
        self.runtime.cancel_startup()
        self.stop_wake()
        self.background_cancel.set()
        if self._tts_synthesizer is not None:
            self._tts_synthesizer.close()
        if self._stt_recognizer is not None:
            self._stt_recognizer.close()
        # Never destroy a Qt-owned worker thread while it is still running.
        active_threads = {t for t, _w in list(self._active_workers)}
        for thread in (self.worker_thread, self.download_thread, self.background_thread, self.wake_start_thread):
            if thread is not None:
                active_threads.add(thread)
        for thread in active_threads:
            try:
                if thread.isRunning():
                    thread.requestInterruption()
                    thread.quit()
                    if not thread.wait(5000):
                        self._closing = False
                        self.force_exit = False
                        self.set_state("Waiting for a background task to finish…")
                        event.ignore()
                        return
            except RuntimeError:
                continue
        self.model_idle_timer.stop()
        self.voice_idle_timer.stop()
        self.runtime.stop()
        if self.recorder:
            self.recorder.discard(); self.recorder = None
        self.store.close(); self.guard.close(); close_logging(self.logger)
        if hasattr(self, "tray"): self.tray.hide()
        event.accept()


def run():
    app = QApplication(sys.argv)
    app.setApplicationName("AIRA")
    app_icon = _load_icon("aira.ico")
    if not app_icon.isNull():
        app.setWindowIcon(app_icon)
    guard = SingleInstanceGuard()
    if not guard.acquire():
        QMessageBox.information(None, "AIRA already running", "AIRA is already open.")
        return
    window = AiraWindow(guard)
    window.show()
    sys.exit(app.exec())
