from __future__ import annotations

import array
import math
import threading
import time
from dataclasses import dataclass
from typing import Any


@dataclass(frozen=True)
class AudioClip:
    samples: array.array
    sample_rate: int
    truncated: bool = False
    warnings: tuple[str, ...] = ()


class AudioRecorder:
    """Bounded mono microphone capture held in memory only; never creates audio files."""

    def __init__(self, sample_rate: int = 16_000, max_seconds: int = 120, device: int | str | None = None,
                 *, stop_on_silence: bool = False, silence_seconds: float = 1.0,
                 min_speech_seconds: float = 0.4, on_silence=None,
                 on_level=None, no_speech_seconds: float | None = None, on_no_speech=None):
        if sample_rate < 1 or max_seconds < 1:
            raise ValueError("Sample rate and maximum recording time must be positive.")
        if silence_seconds <= 0 or min_speech_seconds < 0:
            raise ValueError("Voice activity thresholds must be positive.")
        self.sample_rate = sample_rate
        self.max_seconds = max_seconds
        self.device = device
        self.stop_on_silence = stop_on_silence
        self.silence_seconds = silence_seconds
        self.min_speech_seconds = min_speech_seconds
        self.on_silence = on_silence
        self.on_level = on_level
        self.no_speech_seconds = no_speech_seconds
        self.on_no_speech = on_no_speech
        self._capture_started: float | None = None
        self._last_level_emit = 0.0
        self._speech_started: float | None = None
        self._last_voice: float | None = None
        self._voiced_seconds = 0.0
        self._ambient_rms: float | None = None
        self._completion_sent = False
        self._max_samples = sample_rate * max_seconds
        self._frames: list[bytes] = []
        self._sample_count = 0
        self._truncated = False
        self._warnings: list[str] = []
        self._stream: Any | None = None
        self._lock = threading.Lock()

    @staticmethod
    def list_input_devices() -> list[dict[str, Any]]:
        try:
            import sounddevice as sd
        except ImportError as exc:
            raise RuntimeError('Install microphone dependencies with: pip install -e ".[voice]"') from exc
        return [{"index": i, "name": d["name"], "channels": d["max_input_channels"]}
                for i, d in enumerate(sd.query_devices()) if d["max_input_channels"] > 0]

    @property
    def is_recording(self) -> bool:
        return self._stream is not None

    def start(self) -> None:
        if self._stream is not None:
            raise RuntimeError("Microphone capture is already active.")
        try:
            import sounddevice as sd
        except ImportError as exc:
            raise RuntimeError('Install microphone dependencies with: pip install -e ".[voice]"') from exc
        with self._lock:
            self._frames.clear()
            self._sample_count = 0
            self._truncated = False
            self._warnings.clear()
            self._capture_started = time.monotonic()
            self._last_level_emit = 0.0
            self._speech_started = None
            self._last_voice = None
            self._voiced_seconds = 0.0
            self._ambient_rms = None
            self._completion_sent = False
        stream = None
        try:
            stream = sd.InputStream(samplerate=self.sample_rate, channels=1, dtype="float32",
                                    device=self.device, callback=self._on_audio)
            stream.start()
            self._stream = stream
        except Exception:
            if stream is not None:
                try:
                    stream.close()
                except OSError:
                    pass
            self._stream = None
            raise

    def _append_frame(self, raw: bytes, frame_count: int) -> None:
        with self._lock:
            remaining = max(0, self._max_samples - self._sample_count)
            accepted = min(frame_count, remaining)
            if accepted:
                self._frames.append(raw[:accepted * 4])  # float32 mono samples
                self._sample_count += accepted
            if accepted < frame_count:
                self._truncated = True

    def _on_audio(self, indata: Any, frames: int, _time_info: Any, status: Any) -> None:
        if status:
            with self._lock:
                self._warnings.append(str(status))
        if self._truncated:
            with self._lock:
                if not self._completion_sent and self.stop_on_silence and self.on_silence is not None:
                    self._completion_sent = True
                    fire_trunc = True
                else:
                    fire_trunc = False
            if fire_trunc and self.on_silence is not None:
                self.on_silence()
            return
        raw = indata.tobytes()
        self._append_frame(raw, frames)
        if not frames or (not self.stop_on_silence and self.on_level is None and self.no_speech_seconds is None):
            return
        now = time.monotonic()
        frame_seconds = frames / float(self.sample_rate)
        # Use vectorized RMS when indata is a NumPy array; fall back to array.array otherwise.
        if type(indata).__module__.startswith("numpy"):
            rms = float((indata.astype("float32", copy=False) ** 2).mean() ** 0.5)
        else:
            samples = array.array("f")
            samples.frombytes(raw[:frames * 4])
            rms = math.sqrt(sum(value * value for value in samples) / max(1, len(samples)))
        if self.on_level is not None and now - self._last_level_emit >= 0.04:
            self._last_level_emit = now
            normalized = max(0.0, min(1.0, rms * 10.0))
            self.on_level(normalized)
        fire_silence = False
        fire_no_speech = False
        with self._lock:
            if not self._completion_sent:
                # Adaptive ambient noise floor so steady laptop fan hum does not defeat silence/no-speech detection.
                if self._ambient_rms is None:
                    self._ambient_rms = min(rms, 0.03)
                threshold = max(0.012, self._ambient_rms * 2.2)
                if rms >= threshold:
                    self._speech_started = self._speech_started or now
                    self._last_voice = now
                    self._voiced_seconds += frame_seconds
                else:
                    # Slowly track ambient noise floor during unvoiced frames.
                    self._ambient_rms = 0.90 * self._ambient_rms + 0.10 * rms
                    # Discard brief transient clicks (< 120 ms) followed by silence so they don't trigger end-of-speech.
                    if (
                        self._speech_started is not None
                        and self._last_voice is not None
                        and self._voiced_seconds < 0.12
                        and (now - self._last_voice) >= 0.25
                    ):
                        self._speech_started = None
                        self._last_voice = None
                        self._voiced_seconds = 0.0
                    elif (
                        self.stop_on_silence
                        and self._speech_started is not None
                        and self._last_voice is not None
                        and self._voiced_seconds >= self.min_speech_seconds
                        and (now - self._last_voice) >= self.silence_seconds
                    ):
                        self._completion_sent = True
                        fire_silence = self.on_silence is not None
                    elif (
                        self.no_speech_seconds is not None
                        and self._speech_started is None
                        and self._capture_started is not None
                        and (now - self._capture_started) >= self.no_speech_seconds
                    ):
                        self._completion_sent = True
                        fire_no_speech = self.on_no_speech is not None
        if fire_silence and self.on_silence is not None:
            self.on_silence()
        elif fire_no_speech and self.on_no_speech is not None:
            self.on_no_speech()

    def stop(self) -> AudioClip:
        stream = self._stream
        if stream is None:
            raise RuntimeError("Microphone capture is not active.")
        self._stream = None
        try:
            stream.stop()
        finally:
            stream.close()
        with self._lock:
            samples = array.array("f")
            samples.frombytes(b"".join(self._frames))
            clip = AudioClip(samples, self.sample_rate, self._truncated, tuple(self._warnings))
            self._frames.clear()
            self._sample_count = 0
            return clip

    def discard(self) -> None:
        """Emergency mute: stop capture and throw away the in-memory audio buffer."""
        stream = self._stream
        self._stream = None
        if stream is not None:
            try:
                stream.stop()
            finally:
                stream.close()
        with self._lock:
            self._frames.clear()
            self._sample_count = 0
            self._truncated = False
            self._warnings.clear()
