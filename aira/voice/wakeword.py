from __future__ import annotations

import hashlib
import json
import math
import queue
import threading
import time
from collections.abc import Callable, Mapping
from dataclasses import dataclass
from pathlib import Path
from typing import Any, ClassVar


def load_wake_manifest(manifest_path: Path) -> dict[str, Any]:
    """Load only local AYRA phrase models whose checksums and held-out gates pass."""
    path = Path(manifest_path).expanduser().resolve(strict=True)
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, ValueError) as exc:
        raise ValueError("Wake model manifest is unreadable or invalid JSON.") from exc
    if not isinstance(data, dict) or type(data.get("schema_version")) is not int or data.get("schema_version") != 1:
        raise ValueError("Unsupported wake model manifest version.")
    if data.get("wake_name") != "AYRA" or data.get("pronunciation") != "AY-rah":
        raise ValueError("Wake model manifest must describe the AYRA (AY-rah) wake name.")
    if data.get("raw_recordings_deleted") is not True:
        raise ValueError("Wake model manifest does not confirm raw recordings were deleted.")
    phrases = data.get("phrases")
    required = {"aira": "AYRA", "hey_aira": "Hey AYRA"}
    if not isinstance(phrases, dict) or set(phrases) != set(required):
        raise ValueError("Wake manifest must contain both AYRA and Hey AYRA phrase models.")
    models: dict[str, Path] = {}
    thresholds: dict[str, float] = {}
    manifest_root = path.parent.resolve(strict=True)
    for key, display in required.items():
        entry = phrases[key]
        if not isinstance(entry, dict) or entry.get("display_phrase") != display:
            raise ValueError(f"Wake phrase metadata is invalid for {display}.")
        model_name = entry.get("model")
        if not isinstance(model_name, str) or not model_name:
            raise ValueError(f"Wake model path is missing for {display}.")
        model_path = (manifest_root / model_name).resolve(strict=True)
        if not model_path.is_relative_to(manifest_root) or not model_path.is_file():
            raise ValueError(f"Wake model path escapes its model folder or is missing for {display}.")
        expected_hash = entry.get("sha256")
        actual_hash = hashlib.sha256(model_path.read_bytes()).hexdigest()
        if not isinstance(expected_hash, str) or actual_hash.casefold() != expected_hash.casefold():
            raise ValueError(f"Wake model checksum mismatch for {display}.")
        try:
            threshold = float(entry["threshold"])
            trials = int(entry["positive_trials"])
            misses = int(entry["misses"])
        except (KeyError, TypeError, ValueError) as exc:
            raise ValueError(f"Wake evaluation data is incomplete for {display}.") from exc
        if not 0.0 < threshold <= 1.0:
            raise ValueError(f"Wake threshold is invalid for {display}.")
        if trials < 200 or misses < 0 or misses >= trials or misses / trials >= 0.05:
            raise ValueError(f"Wake miss rate gate was not passed for {display}.")
        models[key] = model_path
        thresholds[key] = threshold
    negative = data.get("negative_evaluation")
    if not isinstance(negative, dict):
        raise ValueError("Wake negative-audio evaluation is missing.")  # noqa: TRY004
    try:
        hours = float(negative["hours"])
        false_activations = int(negative["false_activations"])
    except (KeyError, TypeError, ValueError) as exc:
        raise ValueError("Wake negative-audio evaluation is incomplete.") from exc
    if not math.isfinite(hours) or hours < 6.0 or false_activations < 0 or false_activations / hours >= 0.5:
        raise ValueError("Wake false-activation rate gate was not passed.")
    verifier_path: Path | None = None
    verifier_entry = data.get("speaker_verifier")
    if verifier_entry is not None:
        if not isinstance(verifier_entry, dict) or not isinstance(verifier_entry.get("file"), str) or not verifier_entry["file"]:
            raise ValueError("Wake speaker verifier metadata is invalid.")
        verifier_path = (manifest_root / verifier_entry["file"]).resolve(strict=True)
        if not verifier_path.is_relative_to(manifest_root) or not verifier_path.is_file():
            raise ValueError("Wake speaker verifier path escapes its model folder or is missing.")
        expected_v_hash = verifier_entry.get("sha256")
        actual_v_hash = hashlib.sha256(verifier_path.read_bytes()).hexdigest()
        if not isinstance(expected_v_hash, str) or actual_v_hash.casefold() != expected_v_hash.casefold():
            raise ValueError("Wake speaker verifier checksum mismatch.")
        SpeakerVerifier.from_file(verifier_path)
    return {
        "models": models,
        "thresholds": thresholds,
        "manifest": path,
        "speaker_verifier": verifier_path,
    }


@dataclass(frozen=True)
class _PhraseVerifierParams:
    mean: Any
    scale: Any
    coef: Any
    intercept: float
    threshold: float


class SpeakerVerifier:
    """Zero-pickle JSON voice-lock gate verifying the enrolled speaker's embeddings and mel timbre."""

    def __init__(
        self,
        *,
        window_frames: int,
        mel_min_cosine: float,
        mel_centroid: Any,
        phrases: Mapping[str, _PhraseVerifierParams],
    ):
        self.window_frames = window_frames
        self.mel_min_cosine = mel_min_cosine
        self.mel_centroid = mel_centroid
        self.phrases = dict(phrases)

    @classmethod
    def from_file(cls, path: Path) -> SpeakerVerifier:
        import numpy as np

        try:
            raw = json.loads(Path(path).read_text(encoding="utf-8"))
        except (OSError, ValueError) as exc:
            raise ValueError("Speaker verifier profile is unreadable or invalid JSON.") from exc
        if not isinstance(raw, dict) or raw.get("schema_version") != 1 or raw.get("feature_type") != "embedding_plus_mel_v1":
            raise ValueError("Unsupported speaker verifier profile.")
        window_frames = raw.get("window_frames")
        mel_min_cosine = float(raw.get("mel_min_cosine", 0.0))
        if type(window_frames) is not int or window_frames < 1 or not math.isfinite(mel_min_cosine):
            raise ValueError("Speaker verifier window or cosine configuration is invalid.")
        centroid = np.asarray(raw.get("mel_centroid", []), dtype="float64").reshape(-1)
        if centroid.size == 0 or not np.all(np.isfinite(centroid)):
            raise ValueError("Speaker verifier mel centroid is missing or invalid.")
        phrases_raw = raw.get("phrases")
        if not isinstance(phrases_raw, dict) or set(phrases_raw) != {"aira", "hey_aira"}:
            raise ValueError("Speaker verifier must configure both 'aira' and 'hey_aira'.")
        parsed: dict[str, _PhraseVerifierParams] = {}
        for phrase in ("aira", "hey_aira"):
            entry = phrases_raw[phrase]
            if not isinstance(entry, dict):
                raise ValueError(f"Speaker verifier entry is invalid for {phrase}.")  # noqa: TRY004
            mean = np.asarray(entry.get("mean", []), dtype="float64").reshape(-1)
            scale = np.asarray(entry.get("scale", []), dtype="float64").reshape(-1)
            coef = np.asarray(entry.get("coef", []), dtype="float64").reshape(-1)
            intercept = float(entry.get("intercept", 0.0))
            threshold = float(entry.get("threshold", 0.5))
            if (
                mean.size == 0
                or not (mean.shape == scale.shape == coef.shape)
                or not (np.all(np.isfinite(mean)) and np.all(np.isfinite(scale)) and np.all(np.isfinite(coef)))
                or np.any(scale <= 0.0)
                or not math.isfinite(intercept)
                or not (0.0 < threshold <= 1.0)
            ):
                raise ValueError(f"Speaker verifier parameters are invalid for {phrase}.")
            parsed[phrase] = _PhraseVerifierParams(mean, scale, coef, intercept, threshold)
        return cls(
            window_frames=window_frames,
            mel_min_cosine=mel_min_cosine,
            mel_centroid=centroid,
            phrases=parsed,
        )

    def verify(self, phrase: str, embedding_window: Any, mel_window: Any = None) -> bool:
        import numpy as np

        params = self.phrases.get(phrase)
        if params is None or embedding_window is None:
            return False
        try:
            vec = np.asarray(embedding_window, dtype="float64").reshape(-1)
        except (TypeError, ValueError):
            return False
        if vec.shape != params.mean.shape or not np.all(np.isfinite(vec)):
            return False
        logit = float(np.dot((vec - params.mean) / params.scale, params.coef) + params.intercept)
        prob = 1.0 / (1.0 + math.exp(-max(-40.0, min(40.0, logit))))
        if prob < params.threshold:
            return False
        if mel_window is None:
            # Fail closed when a mel timbre threshold is configured.
            return self.mel_min_cosine <= 0.0
        try:
            mel = np.asarray(mel_window, dtype="float64")
        except (TypeError, ValueError):
            return False
        if mel.ndim != 2 or mel.shape[0] < 1:
            return False
        stats = np.concatenate([mel.mean(axis=0), mel.std(axis=0)])
        if stats.shape != self.mel_centroid.shape or not np.all(np.isfinite(stats)):
            return False
        denom = float(np.linalg.norm(stats) * np.linalg.norm(self.mel_centroid))
        if denom <= 1e-12:
            return False
        cosine = float(np.dot(stats, self.mel_centroid) / denom)
        return cosine >= self.mel_min_cosine


@dataclass(frozen=True)
class WakeEvent:
    phrase_id: str
    score: float
    timestamp: float
    model_id: str


class OpenWakeWordDetector:
    """Custom local wake models for both configured phrases; no weight downloads."""

    REQUIRED_PHRASES: ClassVar[frozenset[str]] = frozenset({"aira", "hey_aira"})

    def __init__(self, model_paths: Mapping[str, Path], *, threshold: float | Mapping[str, float] = 0.7,
                 melspec_model_path: Path | None = None, embedding_model_path: Path | None = None,
                 speaker_verifier: SpeakerVerifier | Path | None = None,
                 speaker_extractor: Callable[[str], tuple[Any, Any]] | None = None,
                 model_factory: Callable[[str], Any] | None = None,
                 audio_converter: Callable[[Any], Any] | None = None,
                 clock: Callable[[], float] = time.monotonic, cooldown_seconds: float = 1.5):
        if isinstance(threshold, Mapping):
            if set(threshold) != self.REQUIRED_PHRASES or any(not 0.0 < float(value) <= 1.0 for value in threshold.values()):
                raise ValueError("Provide a valid threshold for both wake phrases.")
            self.thresholds = {key: float(value) for key, value in threshold.items()}
        elif 0.0 < threshold <= 1.0:
            self.thresholds = {key: float(threshold) for key in self.REQUIRED_PHRASES}
        else:
            raise ValueError("Wake threshold must be greater than 0 and at most 1.")
        if cooldown_seconds < 0:
            raise ValueError("Wake cooldown cannot be negative.")
        self.model_paths = {phrase: Path(path).expanduser().resolve(strict=False) for phrase, path in model_paths.items()}
        self.melspec_model_path = Path(melspec_model_path).expanduser().resolve(strict=False) if melspec_model_path else None
        self.embedding_model_path = Path(embedding_model_path).expanduser().resolve(strict=False) if embedding_model_path else None
        if isinstance(speaker_verifier, (str, Path)):
            self.speaker_verifier: SpeakerVerifier | None = SpeakerVerifier.from_file(Path(speaker_verifier))
        else:
            self.speaker_verifier = speaker_verifier
        self.speaker_extractor = speaker_extractor
        self.speaker_rejections = 0
        self.threshold = threshold
        self.model_factory = model_factory
        self.audio_converter = audio_converter or self._to_int16
        self.clock = clock
        self.cooldown_seconds = cooldown_seconds
        self.model: Any | None = None
        self.last_event = float("-inf")
        self._last_rejection = float("-inf")

    @staticmethod
    def _to_int16(audio: Any) -> Any:
        try:
            import numpy as np
        except ImportError as exc:
            raise RuntimeError('Wake-word inference requires NumPy. Install with: pip install -e ".[voice]"') from exc
        samples = np.asarray(audio)
        if samples.dtype == np.int16:
            return samples.reshape(-1)
        if np.issubdtype(samples.dtype, np.floating):
            return np.clip(samples.astype("float32") * 32767.0, -32768, 32767).astype(np.int16).reshape(-1)
        return np.clip(samples, -32768, 32767).astype(np.int16).reshape(-1)

    def load(self) -> None:
        if set(self.model_paths) != self.REQUIRED_PHRASES:
            raise ValueError("Provide one local model for each phrase: 'aira' and 'hey_aira'.")
        missing = [str(path) for path in self.model_paths.values() if not path.is_file()]
        if missing:
            raise FileNotFoundError("Wake-word model file not found: " + ", ".join(missing))
        factory = self.model_factory
        if factory is None:
            try:
                from openwakeword.model import Model
            except ImportError as exc:
                raise RuntimeError('Install wake-word dependencies with: pip install -e ".[wake]"') from exc
            feature_paths = (self.melspec_model_path, self.embedding_model_path)
            if any(path is None for path in feature_paths):
                raise FileNotFoundError("Wake inference requires the local melspectrogram and embedding ONNX feature models.")
            missing_features = [str(path) for path in feature_paths if not path.is_file()]
            if missing_features:
                raise FileNotFoundError("Wake feature model not found: " + ", ".join(missing_features))
            factory = lambda paths: Model(
                wakeword_models=paths,
                inference_framework="onnx",
                melspec_model_path=str(self.melspec_model_path),
                embedding_model_path=str(self.embedding_model_path),
                ncpu=1,
            )
        self.model = factory([str(self.model_paths[phrase]) for phrase in ("aira", "hey_aira")])

    def _extract_speaker_features(self, phrase: str) -> tuple[Any, Any]:
        if self.speaker_extractor is not None:
            return self.speaker_extractor(phrase)
        assert self.speaker_verifier is not None
        preprocessor = getattr(self.model, "preprocessor", None)
        if preprocessor is None:
            return None, None
        n_frames = self.speaker_verifier.window_frames
        emb = preprocessor.get_features(n_frames)
        mel_buf = getattr(preprocessor, "melspectrogram_buffer", None)
        mel_window = mel_buf[-80:] if mel_buf is not None and len(mel_buf) >= 16 else None
        return emb, mel_window

    def process_audio(self, audio: Any) -> WakeEvent | None:
        if self.model is None:
            raise RuntimeError("Wake-word detector is not loaded.")
        if self.clock() - self.last_event < self.cooldown_seconds:
            return None
        pcm = self.audio_converter(audio)
        scores = self.model.predict(pcm)
        if not isinstance(scores, Mapping) or not scores:
            return None
        candidates: list[tuple[float, str]] = []
        for phrase, path in self.model_paths.items():
            raw_score = scores.get(path.stem, scores.get(phrase))
            if raw_score is None:
                continue
            score = float(raw_score)
            if score >= self.thresholds[phrase]:
                candidates.append((score, phrase))
        if not candidates:
            return None
        if self.speaker_verifier is not None:
            now = self.clock()
            if now - self._last_rejection < 0.8:
                return None
            verified: list[tuple[float, str]] = []
            for score, phrase in candidates:
                emb, mel = self._extract_speaker_features(phrase)
                if self.speaker_verifier.verify(phrase, emb, mel):
                    verified.append((score, phrase))
            if not verified:
                self.speaker_rejections += 1
                self._last_rejection = now
                return None
            candidates = verified
        score, phrase = max(candidates, key=lambda item: item[0])
        self.last_event = self.clock()
        self.reset()
        return WakeEvent(phrase, score, self.last_event, self.model_paths[phrase].name)

    def reset(self) -> None:
        # Clear prediction buffers in O(1) without triggering openwakeword's 4-second dummy ONNX pass.
        pred_buf = getattr(self.model, "prediction_buffer", None)
        if isinstance(pred_buf, dict):
            for dq in pred_buf.values():
                if hasattr(dq, "clear"):
                    dq.clear()
            return
        reset = getattr(self.model, "reset", None)
        if callable(reset):
            reset()

    def close(self) -> None:
        close = getattr(self.model, "close", None)
        if callable(close):
            close()
        self.model = None


class WakeWordListener:
    """Continuous local listener with a bounded in-memory audio queue."""

    def __init__(self, detector: OpenWakeWordDetector, on_wake: Callable[[WakeEvent], None], *,
                 device: int | str | None = None, sounddevice_module: Any | None = None,
                 queue_frames: int = 8, on_error: Callable[[str], None] | None = None):
        self.detector = detector
        self.on_wake = on_wake
        self.on_error = on_error
        self.device = device
        self.sounddevice_module = sounddevice_module
        self.frames: queue.Queue[Any] = queue.Queue(maxsize=queue_frames)
        self.stop_event = threading.Event()
        self.stream: Any | None = None
        self.worker: threading.Thread | None = None
        self.last_error = ""

    @property
    def is_listening(self) -> bool:
        return self.stream is not None and not self.stop_event.is_set()

    def start(self) -> None:
        if self.is_listening:
            return
        if self.detector.model is None:
            self.detector.load()
        sd = self.sounddevice_module
        if sd is None:
            try:
                import sounddevice as sd
            except ImportError as exc:
                raise RuntimeError('Install microphone dependencies with: pip install -e ".[voice]"') from exc
        self.stop_event.clear()
        self.last_error = ""
        self.stream = sd.InputStream(samplerate=16_000, channels=1, dtype="int16", blocksize=1280,
                                     device=self.device, callback=self._capture)
        try:
            self.stream.start()
            self.worker = threading.Thread(target=self._process, name="AIRA-Wake-Word", daemon=True)
            self.worker.start()
        except Exception:
            try:
                self.stream.stop()
            except OSError:
                pass
            self.stream.close()
            self.stream = None
            self.detector.close()
            raise

    def _capture(self, indata: Any, _frames: int, _time_info: Any, status: Any) -> None:
        if status:
            self.last_error = str(status)
        copy = indata.copy()
        try:
            self.frames.put_nowait(copy)
        except queue.Full:
            try:
                self.frames.get_nowait()
            except queue.Empty:
                pass
            try:
                self.frames.put_nowait(copy)
            except queue.Full:
                self.last_error = "Wake audio queue full; input frame dropped."

    def _process(self) -> None:
        while not self.stop_event.is_set():
            try:
                frame = self.frames.get(timeout=0.1)
            except queue.Empty:
                continue
            try:
                event = self.detector.process_audio(frame)
                if event is not None:
                    self.on_wake(event)
            except Exception as exc:  # noqa: BLE001 - isolate wake worker audio/model errors
                self.last_error = f"{type(exc).__name__}: {exc}"
                self.stop_event.set()
                stream = self.stream
                self.stream = None
                if stream is not None:
                    try:
                        stream.stop()
                    finally:
                        stream.close()
                if self.on_error is not None:
                    try:
                        self.on_error(self.last_error)
                    except Exception:  # noqa: BLE001, S110 - isolate UI callback errors in wake thread
                        pass

    def stop(self) -> None:
        self.stop_event.set()
        stream = self.stream
        self.stream = None
        if stream is not None:
            try:
                stream.stop()
            finally:
                stream.close()
        worker = self.worker
        self.worker = None
        worker_still_alive = False
        if worker is not None and worker is not threading.current_thread():
            worker.join(timeout=2)
            worker_still_alive = worker.is_alive()
        while not self.frames.empty():
            try:
                self.frames.get_nowait()
            except queue.Empty:
                break
        if not worker_still_alive:
            self.detector.close()
