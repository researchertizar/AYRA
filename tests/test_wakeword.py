import hashlib
import importlib.util
import json
import math
import tempfile
import threading
import unittest
from pathlib import Path
from unittest.mock import patch

from aira.voice.wakeword import OpenWakeWordDetector, WakeWordListener, load_wake_manifest


class Model:
    def __init__(self, score):
        self.score = score
        self.calls = 0

    def predict(self, _audio):
        self.calls += 1
        return {"aira": self.score, "hey_aira": self.score}


class Frame:
    def copy(self):
        return self


class Stream:
    def __init__(self, **kwargs):
        self.callback = kwargs["callback"]
        self.closed = False

    def start(self):
        self.callback(Frame(), 1280, None, None)

    def stop(self):
        pass

    def close(self):
        self.closed = True


class WakeWordTests(unittest.TestCase):
    def test_wake_manifest_requires_both_models_checksums_and_passed_local_gates(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder) / "bundle"
            root.mkdir()
            phrases = {}
            for key, display in (("aira", "AYRA"), ("hey_aira", "Hey AYRA")):
                model = root / f"{key}.onnx"
                model.write_bytes(key.encode())
                phrases[key] = {
                    "display_phrase": display,
                    "model": model.name,
                    "sha256": hashlib.sha256(model.read_bytes()).hexdigest(),
                    "threshold": 0.72,
                    "positive_trials": 200,
                    "misses": 4,
                }
            manifest = root / "manifest.json"
            manifest.write_text(json.dumps({
                "schema_version": 1,
                "wake_name": "AYRA",
                "pronunciation": "AY-rah",
                "raw_recordings_deleted": True,
                "phrases": phrases,
                "negative_evaluation": {"hours": 6.0, "false_activations": 1},
            }), encoding="utf-8")

            verified = load_wake_manifest(manifest)

            self.assertEqual(set(verified["models"]), {"aira", "hey_aira"})
            self.assertEqual(verified["thresholds"], {"aira": 0.72, "hey_aira": 0.72})

    def test_wake_manifest_rejects_hash_mismatch_and_failed_miss_gate(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            phrase_info = {}
            for key in ("aira", "hey_aira"):
                model = root / f"{key}.onnx"
                model.write_bytes(key.encode())
                phrase_info[key] = {"display_phrase": "AYRA" if key == "aira" else "Hey AYRA",
                                    "model": model.name, "sha256": "bad", "threshold": 0.7,
                                    "positive_trials": 200, "misses": 10}
            manifest = root / "manifest.json"
            manifest.write_text(json.dumps({"schema_version": 1, "wake_name": "AYRA",
                "pronunciation": "AY-rah", "raw_recordings_deleted": True, "phrases": phrase_info,
                "negative_evaluation": {"hours": 6, "false_activations": 0}}), encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "checksum"):
                load_wake_manifest(manifest)

            phrase_info["aira"]["sha256"] = hashlib.sha256((root / "aira.onnx").read_bytes()).hexdigest()
            phrase_info["hey_aira"]["sha256"] = hashlib.sha256((root / "hey_aira.onnx").read_bytes()).hexdigest()
            manifest.write_text(json.dumps({"schema_version": 1, "wake_name": "AYRA",
                "pronunciation": "AY-rah", "raw_recordings_deleted": True, "phrases": phrase_info,
                "negative_evaluation": {"hours": 6, "false_activations": 0}}), encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "miss rate"):
                load_wake_manifest(manifest)

    def test_wake_manifest_rejects_nonfinite_evaluation_and_escaped_model_path(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder) / "bundle"
            root.mkdir()
            phrase_info = {}
            for key, display in (("aira", "AYRA"), ("hey_aira", "Hey AYRA")):
                model = root / f"{key}.onnx"
                model.write_bytes(key.encode())
                phrase_info[key] = {"display_phrase": display, "model": model.name,
                    "sha256": hashlib.sha256(model.read_bytes()).hexdigest(), "threshold": 0.7,
                    "positive_trials": 200, "misses": 0}
            manifest = root / "manifest.json"
            data = {"schema_version": 1, "wake_name": "AYRA", "pronunciation": "AY-rah",
                "raw_recordings_deleted": True, "phrases": phrase_info,
                "negative_evaluation": {"hours": math.nan, "false_activations": 0}}
            manifest.write_text(json.dumps(data), encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "false-activation"):
                load_wake_manifest(manifest)

            data["negative_evaluation"]["hours"] = 6
            data["phrases"]["aira"]["model"] = "../outside.onnx"
            outside = root.parent / "outside.onnx"
            outside.write_bytes(b"outside")
            data["phrases"]["aira"]["sha256"] = hashlib.sha256(outside.read_bytes()).hexdigest()
            manifest.write_text(json.dumps(data), encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "escapes"):
                load_wake_manifest(manifest)

    @unittest.skipUnless(importlib.util.find_spec("openwakeword"), "optional wake profile is not installed")
    def test_default_engine_requires_and_passes_local_feature_models(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            models = {}
            for phrase in ("aira", "hey_aira"):
                models[phrase] = root / f"{phrase}.onnx"
                models[phrase].write_bytes(b"phrase")
            mel = root / "melspectrogram.onnx"
            embedding = root / "embedding_model.onnx"
            mel.write_bytes(b"mel")
            embedding.write_bytes(b"embedding")

            detector = OpenWakeWordDetector(models)
            with self.assertRaises(FileNotFoundError):
                detector.load()

            captured = {}

            class FakeEngine:
                def __init__(self, **kwargs):
                    captured.update(kwargs)

            detector = OpenWakeWordDetector(models, melspec_model_path=mel,
                                             embedding_model_path=embedding)
            with patch("openwakeword.model.Model", FakeEngine):
                detector.load()
            self.assertEqual(captured["melspec_model_path"], str(mel.resolve()))
            self.assertEqual(captured["embedding_model_path"], str(embedding.resolve()))
            self.assertEqual(captured["ncpu"], 1)

    def test_requires_both_selected_local_models(self):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "aira.onnx"
            path.write_bytes(b"model")
            detector = OpenWakeWordDetector({"aira": path})
            with self.assertRaises(ValueError):
                detector.load()

    def test_reports_phrase_id_and_debounces_repeated_activation(self):
        with tempfile.TemporaryDirectory() as folder:
            models = {}
            for phrase in ("aira", "hey_aira"):
                path = Path(folder) / f"{phrase}.onnx"
                path.write_bytes(b"model")
                models[phrase] = path
            clock = [10.0]
            detector = OpenWakeWordDetector(models, threshold=0.6,
                model_factory=lambda _paths: Model(0.9), audio_converter=lambda audio: audio,
                clock=lambda: clock[0], cooldown_seconds=2.0)
            detector.load()
            event = detector.process_audio([1, 2, 3])
            self.assertEqual(event.phrase_id, "aira")
            self.assertIsNone(detector.process_audio([1, 2, 3]))
            clock[0] += 3
            self.assertIsNotNone(detector.process_audio([1, 2, 3]))

    def test_phrase_specific_thresholds_select_only_qualified_wake(self):
        with tempfile.TemporaryDirectory() as folder:
            models = {}
            for phrase in ("aira", "hey_aira"):
                path = Path(folder) / f"{phrase}.onnx"
                path.write_bytes(b"model")
                models[phrase] = path
            detector = OpenWakeWordDetector(models, threshold={"aira": 0.5, "hey_aira": 0.8},
                model_factory=lambda _paths: Model(0.6), audio_converter=lambda audio: audio)
            detector.load()
            self.assertEqual(detector.process_audio([1, 2, 3]).phrase_id, "aira")

    def test_listener_streams_frames_and_stops_cleanly(self):
        with tempfile.TemporaryDirectory() as folder:
            models = {}
            for phrase in ("aira", "hey_aira"):
                path = Path(folder) / f"{phrase}.onnx"
                path.write_bytes(b"model")
                models[phrase] = path
            detector = OpenWakeWordDetector(models, threshold=0.6,
                model_factory=lambda _paths: Model(0.9), audio_converter=lambda audio: audio)
            events = []
            arrived = threading.Event()
            listener = WakeWordListener(detector, lambda event: (events.append(event), arrived.set()),
                                        sounddevice_module=type("SD", (), {"InputStream": Stream}))
            listener.start()
            self.assertTrue(arrived.wait(1))
            listener.stop()
            self.assertEqual(events[0].phrase_id, "aira")
            self.assertFalse(listener.is_listening)

    @unittest.skipUnless(importlib.util.find_spec("numpy") is not None, "numpy optional dependency not installed")
    def test_speaker_verifier_manifest_checks_hash_and_rejects_non_owner_voice(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder) / "bundle"
            root.mkdir()
            phrases = {}
            for key, display in (("aira", "AYRA"), ("hey_aira", "Hey AYRA")):
                model = root / f"{key}.onnx"
                model.write_bytes(key.encode())
                phrases[key] = {
                    "display_phrase": display,
                    "model": model.name,
                    "sha256": hashlib.sha256(model.read_bytes()).hexdigest(),
                    "threshold": 0.5,
                    "positive_trials": 200,
                    "misses": 2,
                }
            # Feature dim 2 for tiny deterministic unit test (window_frames=1 -> 2 dims)
            verifier_path = root / "speaker_verifier.json"
            verifier_data = {
                "schema_version": 1,
                "feature_type": "embedding_plus_mel_v1",
                "window_frames": 1,
                "mel_min_cosine": 0.90,
                "mel_centroid": [1.0, 0.0, 0.0, 0.0],
                "phrases": {
                    "aira": {"mean": [0.0, 0.0], "scale": [1.0, 1.0], "coef": [4.0, -4.0], "intercept": 0.0, "threshold": 0.6},
                    "hey_aira": {"mean": [0.0, 0.0], "scale": [1.0, 1.0], "coef": [4.0, -4.0], "intercept": 0.0, "threshold": 0.6},
                },
            }
            verifier_path.write_text(json.dumps(verifier_data), encoding="utf-8")
            manifest = root / "manifest.json"
            manifest_data = {
                "schema_version": 1,
                "wake_name": "AYRA",
                "pronunciation": "AY-rah",
                "raw_recordings_deleted": True,
                "phrases": phrases,
                "negative_evaluation": {"hours": 6.0, "false_activations": 0},
                "speaker_verifier": {
                    "file": verifier_path.name,
                    "sha256": hashlib.sha256(verifier_path.read_bytes()).hexdigest(),
                },
            }
            manifest.write_text(json.dumps(manifest_data), encoding="utf-8")
            verified = load_wake_manifest(manifest)
            self.assertEqual(verified["speaker_verifier"], verifier_path.resolve())

            # Tampered verifier hash must fail closed
            verifier_path.write_text(json.dumps({**verifier_data, "mel_min_cosine": 0.1}), encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "checksum"):
                load_wake_manifest(manifest)
            verifier_path.write_text(json.dumps(verifier_data), encoding="utf-8")

            # Detector accepts owner vector + matching mel timbre, rejects non-owner
            owner_state = {"emb": [[1.0, 0.0]], "mel": [[1.0, 0.0], [1.0, 0.0]]}
            detector = OpenWakeWordDetector(
                verified["models"],
                threshold=verified["thresholds"],
                speaker_verifier=verified["speaker_verifier"],
                speaker_extractor=lambda _phrase: (owner_state["emb"], owner_state["mel"]),
                model_factory=lambda _paths: Model(0.9),
                audio_converter=lambda audio: audio,
            )
            detector.load()
            self.assertIsNotNone(detector.process_audio([1, 2, 3]))

            # Different speaker voice saying the same wake word must be rejected
            owner_state["emb"] = [[0.0, 1.0]]
            owner_state["mel"] = [[0.0, 1.0], [0.0, 1.0]]
            detector.last_event = float("-inf")
            self.assertIsNone(detector.process_audio([1, 2, 3]))
            self.assertEqual(detector.speaker_rejections, 1)


if __name__ == "__main__":
    unittest.main()
