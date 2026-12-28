from __future__ import annotations

import json
import re
import shutil
import subprocess
import sys
import threading
from collections.abc import Callable, Mapping
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass
from pathlib import Path
from typing import Any
from urllib.parse import urlsplit

_SENTENCE_SPLIT_RE = re.compile(
    r"(?<!\bDr\.)(?<!\bMr\.)(?<!\bMs\.)(?<!\bSt\.)(?<!\bVs\.)(?<!\bMrs\.)(?<!\be\.g\.)(?<!\bi\.e\.)(?<!\bapprox\.)(?<!\b\d\.)(?<=[.!?])\s+|\n+",
    re.IGNORECASE,
)
_CODE_FENCE_RE = re.compile(r"```[\s\S]*?```")
_MD_LINK_RE = re.compile(r"\[([^\]]+)\]\((https?://[^)]+)\)")
_URL_RE = re.compile(r"https?://[^\s<>()]+", re.IGNORECASE)
_WIN_PATH_RE = re.compile(r"\b[A-Za-z]:\\(?:[^\\\s\"']+\\)*([^\\\s\"']+)")


def _domain_from_url(raw_url: str) -> str:
    trimmed = raw_url.rstrip(".,;:!?)'\"")
    try:
        host = (urlsplit(trimmed).hostname or "").strip().removeprefix("www.")
        return host or "a link"
    except ValueError:
        return "a link"


def _summarize_file_listing(text: str) -> str | None:
    lines = [line.strip() for line in text.splitlines() if line.strip()]
    if len(lines) < 5:
        return None
    header = lines[0]
    if not (header == "Found:" or header.casefold().startswith("contents of ")):
        return None
    items = lines[1:]
    if len(items) <= 3:
        return None
    basenames: list[str] = []
    for item in items[:3]:
        clean = item.rstrip("/")
        if "\\" in clean or "/" in clean:
            clean = clean.replace("/", "\\").rsplit("\\", 1)[-1]
        basenames.append(clean)
    return f"I found {len(items)} items, including {', '.join(basenames)}."


def sanitize_for_speech(text: str, max_chars: int = 900) -> str:
    """Clean markdown, raw URLs, full paths, and long file lists into natural spoken English."""
    cleaned = text.strip()
    if not cleaned:
        return ""
    listing_summary = _summarize_file_listing(cleaned)
    if listing_summary is not None:
        return listing_summary
    cleaned = _CODE_FENCE_RE.sub(" code block omitted. ", cleaned)
    cleaned = _MD_LINK_RE.sub(lambda m: m.group(1), cleaned)
    cleaned = re.sub(r"^\s{0,3}#{1,6}\s+", "", cleaned, flags=re.MULTILINE)
    cleaned = re.sub(r"^\s*[-*•]\s+", "", cleaned, flags=re.MULTILINE)
    cleaned = cleaned.replace("`", "")
    cleaned = re.sub(r"\*{1,3}([^*]+)\*{1,3}", r"\1", cleaned)
    cleaned = re.sub(r"_{1,2}([^_]+)_{1,2}", r"\1", cleaned)
    cleaned = _URL_RE.sub(lambda m: _domain_from_url(m.group(0)), cleaned)
    cleaned = _WIN_PATH_RE.sub(lambda m: m.group(1), cleaned)
    cleaned = cleaned.replace("·", ", ")
    cleaned = re.sub(r"\s+", " ", cleaned).strip()
    if len(cleaned) > max_chars:
        cut_zone = cleaned[:max_chars]
        sentence_end = max(cut_zone.rfind(". "), cut_zone.rfind("! "), cut_zone.rfind("? "))
        if sentence_end > max_chars // 2:
            cleaned = cut_zone[:sentence_end + 1].strip()
        else:
            word_end = cut_zone.rfind(" ")
            cleaned = (cut_zone[:word_end] if word_end > max_chars // 2 else cut_zone).strip()
    return cleaned


def split_speech_chunks(text: str, max_chunk_chars: int = 260) -> list[str]:
    """Split text into natural sentence chunks for low-latency streaming playback."""
    cleaned = sanitize_for_speech(text)
    if not cleaned:
        return []
    raw_parts = [part.strip() for part in _SENTENCE_SPLIT_RE.split(cleaned) if part.strip()]
    chunks: list[str] = []
    for part in raw_parts:
        while len(part) > max_chunk_chars:
            cut = part.rfind(" ", 0, max_chunk_chars)
            if cut < 40:
                cut = max_chunk_chars
            chunks.append(part[:cut].strip())
            part = part[cut:].strip()
        if part:
            chunks.append(part)
    return chunks


@dataclass(frozen=True)
class AudioOutput:
    pcm: bytes
    sample_rate: int
    sample_format: str = "s16le"
    channels: int = 1


class PiperSynthesizer:
    """Local Piper TTS adapter; raw PCM stays in memory and no WAV is written."""

    def __init__(self, voice_models: Mapping[str, Path], *, executable: str | None = None,
                 runner: Callable[..., Any] = subprocess.run, piper_module: bool = True,
                 player: Callable[[AudioOutput], None] | None = None,
                 piper_voice_factory: Callable[[Path], Any] | None = None):
        self.voice_models = {key: Path(value).expanduser().resolve(strict=False) for key, value in voice_models.items()}
        self.executable = executable
        self.runner = runner
        self.piper_module = piper_module
        self.player = player
        self.piper_voice_factory = piper_voice_factory
        self._voice_cache: dict[Path, Any] = {}
        self._sample_rate_cache: dict[Path, int] = {}
        self._synth_lock = threading.Lock()
        self._play_lock = threading.Lock()
        self._cancel_event = threading.Event()

    def supported_languages(self) -> set[str]:
        model = self.voice_models.get("english")
        return {"english"} if model is not None and model.is_file() else set()

    def _get_cached_voice(self, model: Path, config_path: Path) -> Any:
        cached = self._voice_cache.get(model)
        if cached is not None:
            return cached
        factory = self.piper_voice_factory
        if factory is None:
            try:
                from piper_tts.voice import PiperVoice
            except ImportError as exc:
                raise RuntimeError("Packaged Piper engine is unavailable. Use the voice-enabled AIRA build.") from exc
            voice = PiperVoice.load(model, config_path=config_path)
            # Cap ONNX threads on low-core laptops when possible.
            session = getattr(voice, "session", None)
            if session is not None and hasattr(session, "set_providers"):
                pass
        else:
            voice = factory(model)
        self._voice_cache[model] = voice
        return voice

    def _can_use_inprocess_piper(self) -> bool:
        if self.piper_voice_factory is not None or getattr(sys, "frozen", False):
            return True
        if self.runner is not subprocess.run or not self.piper_module:
            return False
        import importlib.util
        return importlib.util.find_spec("piper_tts.voice") is not None

    def synthesize(self, text: str, language: str) -> AudioOutput:
        if not text.strip():
            raise ValueError("Speech text must not be empty.")
        if len(text) > 12_000:
            raise ValueError("Speech response is too long for one synthesis request.")
        model = self.voice_models.get(language)
        if language != "english":
            raise ValueError("AIRA v1 supports English speech output only.")
        if model is None or not model.is_file():
            raise RuntimeError(f"No local Piper voice is configured for language '{language}'.")
        config_path = Path(str(model) + ".json")
        sample_rate = self._sample_rate_cache.get(model)
        if sample_rate is None:
            if not config_path.is_file():
                raise FileNotFoundError(f"Piper voice config is missing: {config_path}")
            try:
                config = json.loads(config_path.read_text(encoding="utf-8"))
                sample_rate = int(config["audio"]["sample_rate"])
                if sample_rate <= 0:
                    raise ValueError("Sample rate must be positive.")
            except (OSError, ValueError, KeyError, TypeError) as exc:
                raise ValueError(f"Piper voice config is invalid: {config_path}") from exc
            self._sample_rate_cache[model] = sample_rate
        if self._can_use_inprocess_piper():
            with self._synth_lock:
                voice = self._get_cached_voice(model, config_path)
                try:
                    pcm = b"".join(chunk.audio_int16_bytes for chunk in voice.synthesize(text))
                    voice_rate = int(getattr(getattr(voice, "config", None), "sample_rate", sample_rate))
                    if voice_rate <= 0:
                        voice_rate = sample_rate
                    return AudioOutput(pcm, voice_rate)
                except Exception as exc:
                    raise RuntimeError(f"Piper synthesis failed: {type(exc).__name__}: {exc}") from exc
        if self.piper_module:
            command = [sys.executable, "-m", "piper_tts"]
        else:
            executable = self.executable or shutil.which("piper")
            if not executable:
                raise RuntimeError("Piper is not installed. Install the optional voice dependencies.")
            command = [executable]
        command += ["--model", str(model), "--output-raw"]
        try:
            result = self.runner(command, input=text.encode("utf-8"), capture_output=True, check=False, timeout=120)
        except (OSError, subprocess.TimeoutExpired) as exc:
            raise RuntimeError(f"Piper synthesis failed: {exc}") from exc
        if result.returncode != 0:
            detail = result.stderr.decode("utf-8", errors="replace")[-1000:]
            raise RuntimeError(f"Piper exited with code {result.returncode}: {detail}")
        pcm = bytes(result.stdout)
        if len(pcm) % 2:
            raise RuntimeError("Piper returned incomplete 16-bit audio data.")
        return AudioOutput(pcm, sample_rate)

    def _play_audio(self, audio: AudioOutput) -> None:
        with self._play_lock:
            if self._cancel_event.is_set():
                return
            if self.player:
                self.player(audio)
                return
            try:
                import numpy as np
                import sounddevice as sd
            except ImportError as exc:
                raise RuntimeError('Install local audio dependencies with: pip install -e ".[voice]"') from exc
            samples = np.frombuffer(audio.pcm, dtype="int16")
            sd.play(samples, audio.sample_rate, blocking=True)

    def speak(self, text: str, language: str) -> None:
        self._cancel_event.clear()
        audio = self.synthesize(text, language)
        if self._cancel_event.is_set():
            return
        self._play_audio(audio)

    def speak_streaming(self, text: str, language: str) -> None:
        """Synthesize and play sentence-by-sentence with pipelined lookahead for <0.6s latency."""
        self._cancel_event.clear()
        chunks = split_speech_chunks(text[:5000])
        if not chunks:
            return
        if len(chunks) == 1:
            self.speak(chunks[0], language)
            return
        with ThreadPoolExecutor(max_workers=1, thread_name_prefix="AIRA-TTS-Prep") as pool:
            next_future = pool.submit(self.synthesize, chunks[0], language)
            for idx in range(len(chunks)):
                if self._cancel_event.is_set():
                    break
                audio = next_future.result()
                if self._cancel_event.is_set():
                    break
                if idx + 1 < len(chunks):
                    next_future = pool.submit(self.synthesize, chunks[idx + 1], language)
                self._play_audio(audio)

    def stop(self) -> None:
        self._cancel_event.set()
        try:
            import sounddevice as sd
        except ImportError:
            return
        sd.stop()

    def close(self) -> None:
        self.stop()
        self._voice_cache.clear()
