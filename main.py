from __future__ import annotations

import os
import sys
import tempfile
import traceback
from pathlib import Path


def _self_test_voice(model_path: str) -> int:
    from aira.voice.tts import PiperSynthesizer

    try:
        audio = PiperSynthesizer({"english": Path(model_path)}).synthesize(
            "AIRA local speech test.", "english")
        success = bool(audio.pcm) and audio.sample_rate > 0
        if sys.stdout is not None:
            print(f"voice-ok={success}; sample-rate={audio.sample_rate}; pcm-bytes={len(audio.pcm)}")
        return 0 if success else 1
    except Exception as exc:  # noqa: BLE001 - include backend details in the voice self-test result
        if sys.stderr is not None:
            print(f"voice-test-failed={type(exc).__name__}", file=sys.stderr)
        return 2


def _self_test_stt(model_directory: str) -> int:
    from aira.voice.stt import FasterWhisperRecognizer

    recognizer = FasterWhisperRecognizer(Path(model_directory), cpu_threads=2)
    try:
        recognizer.load()
        return 0 if recognizer.model is not None else 1
    except Exception as exc:  # noqa: BLE001 - diagnostic boundary reports STT startup failures
        if sys.stderr is not None:
            print(f"speech-recognition-test-failed={type(exc).__name__}", file=sys.stderr)
        return 2
    finally:
        recognizer.close()


def _self_test_wake_engine() -> int:
    try:
        from openwakeword.model import Model
        from openwakeword.utils import AudioFeatures
        if not callable(Model):
            return 1
        if getattr(sys, "frozen", False):
            feature_dir = Path(sys._MEIPASS) / "openwakeword" / "resources" / "models"
        else:
            feature_dir = Path(__file__).resolve().parent / ".models" / "openwakeword-feature"
        AudioFeatures(
            inference_framework="onnx",
            melspec_model_path=str(feature_dir / "melspectrogram.onnx"),
            embedding_model_path=str(feature_dir / "embedding_model.onnx"),
            ncpu=1,
        )
        return 0
    except Exception as exc:  # noqa: BLE001 - diagnostic boundary reports wake engine failures
        if sys.stderr is not None:
            print(f"wake-engine-test-failed={type(exc).__name__}", file=sys.stderr)
        diagnostic_path = os.environ.get("AIRA_SELFTEST_LOG")
        if diagnostic_path:
            Path(diagnostic_path).write_text(
                f"{type(exc).__name__}: {exc}\n{traceback.format_exc()}", encoding="utf-8")
        return 2


def _self_test_core() -> int:
    """Construct and close the packaged desktop window using temporary user data."""
    temporary = tempfile.TemporaryDirectory(prefix="aira-core-selftest-")
    previous_appdata = os.environ.get("LOCALAPPDATA")
    os.environ["LOCALAPPDATA"] = temporary.name
    try:
        os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
        from PySide6.QtWidgets import QApplication

        from aira.lifecycle import SingleInstanceGuard
        from aira.qt_app import AiraWindow

        orig_write_startup = AiraWindow._write_startup
        orig_refresh_apps = AiraWindow.refresh_apps
        orig_setup_tray = AiraWindow._setup_tray
        window = None
        try:
            AiraWindow._write_startup = lambda _self, _enabled: None
            AiraWindow.refresh_apps = lambda _self: None
            AiraWindow._setup_tray = lambda _self: None
            app = QApplication.instance() or QApplication([])
            window = AiraWindow(SingleInstanceGuard(platform="self-test"))
            constructed = window.windowTitle() == "AIRA · Personal Assistant"
            window.close()
            app.processEvents()
            if sys.stdout is not None:
                print(f"core-ui-ok={constructed}")
            return 0 if constructed else 1
        finally:
            if window is not None:
                from contextlib import suppress
                with suppress(Exception):
                    window.close()
            AiraWindow._write_startup = orig_write_startup
            AiraWindow.refresh_apps = orig_refresh_apps
            AiraWindow._setup_tray = orig_setup_tray
    except Exception as exc:  # noqa: BLE001 - this diagnostic boundary reports UI startup failures
        if sys.stderr is not None:
            print(f"core-ui-test-failed={type(exc).__name__}", file=sys.stderr)
        return 2
    finally:
        if previous_appdata is None:
            os.environ.pop("LOCALAPPDATA", None)
        else:
            os.environ["LOCALAPPDATA"] = previous_appdata
        try:
            temporary.cleanup()
        except OSError:
            pass


def main(argv: list[str] | None = None) -> int:
    args = list(sys.argv[1:] if argv is None else argv)
    if len(args) == 2 and args[0] == "--self-test-voice":
        return _self_test_voice(args[1])
    if len(args) == 2 and args[0] == "--self-test-stt":
        return _self_test_stt(args[1])
    if len(args) == 1 and args[0] == "--self-test-wake-engine":
        return _self_test_wake_engine()
    if len(args) == 1 and args[0] == "--self-test-core":
        return _self_test_core()
    from aira.qt_app import run
    run()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
