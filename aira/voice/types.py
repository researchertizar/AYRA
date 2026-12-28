from __future__ import annotations

from dataclasses import dataclass, field


@dataclass(frozen=True)
class TranscriptSegment:
    text: str
    start: float | None = None
    end: float | None = None


@dataclass(frozen=True)
class TranscriptResult:
    text: str
    detected_language: str | None
    confidence: float | None
    segments: tuple[TranscriptSegment, ...] = ()
    engine_id: str = "unknown"
    model_id: str = "unknown"
    warnings: tuple[str, ...] = field(default_factory=tuple)
