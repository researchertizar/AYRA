from __future__ import annotations

import array
import threading
from collections.abc import Callable
from pathlib import Path
from typing import Any

from .types import TranscriptResult, TranscriptSegment

_DEFAULT_INITIAL_PROMPT = (
    "AIRA, Chrome, YouTube, Google, Notepad, Thesis, folder, browser, "
    "scroll down, scroll up, search, open, close, type, click, window, screen."
)


class FasterWhisperRecognizer:
    """CPU/int8 English speech recognizer using a user-selected local model folder."""

    def __init__(self, model_directory: Path, *, cpu_threads: int = 2,
                 model_factory: Callable[..., Any] | None = None):
        if cpu_threads < 1:
            raise ValueError("CPU thread count must be positive.")
        self.model_directory = model_directory.expanduser().resolve(strict=False)
        self.cpu_threads = cpu_threads
        self.model_factory = model_factory
        self.model: Any | None = None
        self._lock = threading.Lock()

    def load(self) -> None:
        if not self.model_directory.is_dir():
            raise FileNotFoundError(f"Choose a local model directory first: {self.model_directory}")
        factory = self.model_factory
        if factory is None:
            try:
                from faster_whisper import WhisperModel
            except ImportError as exc:
                raise RuntimeError(
                    f'Local speech engine failed to load ({exc}). Install with: pip install -e ".[voice]"'
                ) from exc
            factory = WhisperModel
        # Supplying a filesystem path prevents the library from resolving a remote model name.
        self.model = factory(str(self.model_directory), device="cpu", compute_type="int8", cpu_threads=self.cpu_threads)

    def supported_languages(self) -> set[str]:
        return {"en"}

    def transcribe(self, audio: Any, language_hint: str | None = None) -> TranscriptResult:
        with self._lock:
            if self.model is None:
                self.load()
            if isinstance(audio, array.array):
                try:
                    import numpy as np
                except ImportError as exc:
                    raise RuntimeError('Audio conversion requires NumPy. Install with: pip install -e ".[voice]"') from exc
                audio = np.asarray(audio, dtype="float32")
            # Pin English to the smaller/faster .en model family with greedy decoding (beam_size=1)
            # for 2-3x faster CPU latency on dual-core laptops.
            try:
                segments_iter, info = self.model.transcribe(
                    audio,
                    language="en",
                    vad_filter=True,
                    beam_size=1,
                    initial_prompt=_DEFAULT_INITIAL_PROMPT,
                    condition_on_previous_text=False,
                )
            except TypeError:
                try:
                    segments_iter, info = self.model.transcribe(audio, language="en", vad_filter=True, beam_size=1)
                except TypeError:
                    segments_iter, info = self.model.transcribe(audio, language="en", vad_filter=True)
            raw_segments = list(segments_iter)
        segments = tuple(TranscriptSegment(
            text=str(segment.text),
            start=float(segment.start) if segment.start is not None else None,
            end=float(segment.end) if segment.end is not None else None,
        ) for segment in raw_segments)
        text = " ".join(segment.text.strip() for segment in segments if segment.text.strip()).strip()
        detected_language = getattr(info, "language", None)
        confidence: float | None = None
        logprobs = [float(s.avg_logprob) for s in raw_segments if getattr(s, "avg_logprob", None) is not None]
        if logprobs:
            import math
            confidence = max(0.0, min(1.0, math.exp(sum(logprobs) / len(logprobs))))
        return TranscriptResult(
            text=text,
            detected_language=detected_language,
            confidence=confidence,
            segments=segments,
            engine_id="faster-whisper",
            model_id=self.model_directory.name,
        )

    def close(self) -> None:
        with self._lock:
            self.model = None
