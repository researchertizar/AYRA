from __future__ import annotations

import json
import os
import tempfile
import time
from dataclasses import asdict, dataclass, field
from pathlib import Path

GRANTABLE_PERMISSIONS: tuple[str, ...] = (
    "keyboard",
    "mouse",
    "close_apps",
    "web_fetch",
    "vision",
)
_GRANTABLE_PERMISSIONS_SET = frozenset(GRANTABLE_PERMISSIONS)


def data_directory() -> Path:
    base = os.environ.get("LOCALAPPDATA") if os.name == "nt" else None
    return Path(base or Path.home() / ".local" / "share") / "AIRA"


@dataclass
class Settings:
    schema_version: int = 3
    approved_roots: list[str] = field(default_factory=list)
    start_with_windows: bool = True
    close_to_tray: bool = False
    wake_word_enabled: bool = True
    language: str = "auto"
    custom_apps: list[dict[str, str]] = field(default_factory=list)
    stt_model_directory: str = ""
    microphone_device: int | None = None
    speech_language: str = "en"
    tts_model_english: str = ""
    speak_responses: bool = False
    openai_model: str = ""
    cloud_provider: str = "openrouter"
    cloud_model: str = ""
    local_llm_url: str = "http://127.0.0.1:8080/v1/chat/completions"
    local_llm_model: str = "Qwen3.5-0.8B-Q4_0.gguf"
    local_llm_enabled: bool = True
    llama_server_executable: str = ""
    local_model_file: str = ""
    local_mmproj_file: str = ""
    freellmapi_endpoint: str = "http://127.0.0.1:3001/v1"
    wake_model_aira: str = ""
    wake_model_hey_aira: str = ""
    wake_model_manifest: str = ""
    cloud_consent_mode: str = "ask"  # "ask" | "seamless_chat"
    hud_hotkey: str = "Alt+Space"
    assistant_persona: str = "jarvis"
    live_follow_up_enabled: bool = True
    granted_permissions: list[str] = field(default_factory=list)

    @classmethod
    def load(cls, path: Path) -> Settings:
        if not path.exists():
            return cls()
        try:
            raw = path.read_text(encoding="utf-8")
            value = json.loads(raw)
            if not isinstance(value, dict):
                raise TypeError("Settings root must be a JSON object.")
            defaults = asdict(cls())
            cleaned: dict[str, object] = {}
            for key, default_val in defaults.items():
                if key not in value:
                    continue
                raw_val = value[key]
                if key == "approved_roots":
                    cleaned[key] = [str(r) for r in raw_val if isinstance(r, str) and r.strip()] if isinstance(raw_val, list) else []
                elif key == "granted_permissions":
                    if isinstance(raw_val, list):
                        seen: set[str] = set()
                        valid_perms: list[str] = []
                        for item in raw_val:
                            if isinstance(item, str) and item in _GRANTABLE_PERMISSIONS_SET and item not in seen:
                                seen.add(item)
                                valid_perms.append(item)
                        cleaned[key] = valid_perms
                    else:
                        cleaned[key] = []
                elif key == "custom_apps":
                    if isinstance(raw_val, list):
                        cleaned[key] = [
                            {str(k): str(v) for k, v in item.items() if isinstance(k, str) and isinstance(v, str)}
                            for item in raw_val
                            if isinstance(item, dict) and isinstance(item.get("name"), str) and isinstance(item.get("target"), str)
                        ]
                    else:
                        cleaned[key] = []
                elif key == "microphone_device":
                    cleaned[key] = raw_val if (raw_val is None or (isinstance(raw_val, int) and not isinstance(raw_val, bool))) else None
                elif isinstance(default_val, bool):
                    cleaned[key] = raw_val if isinstance(raw_val, bool) else default_val
                elif isinstance(default_val, int):
                    cleaned[key] = raw_val if (isinstance(raw_val, int) and not isinstance(raw_val, bool)) else default_val
                elif isinstance(default_val, str):
                    cleaned[key] = raw_val if isinstance(raw_val, str) else default_val
            cleaned["schema_version"] = 3
            cleaned["speech_language"] = "en"
            return cls(**cleaned)  # type: ignore[arg-type]
        except (ValueError, TypeError):
            # Preserve corrupt settings file for inspection rather than silently wiping it.
            try:
                corrupt_copy = path.with_suffix(".corrupt.json")
                if not corrupt_copy.exists():
                    corrupt_copy.write_bytes(path.read_bytes())
            except OSError:
                pass
            return cls()
        except OSError:
            return cls()

    def save(self, path: Path) -> None:
        path.parent.mkdir(parents=True, exist_ok=True)
        payload = json.dumps(asdict(self), indent=2)
        fd, temp_name = tempfile.mkstemp(dir=path.parent, prefix=f".{path.stem}-", suffix=".tmp")
        temp = Path(temp_name)
        try:
            with os.fdopen(fd, "w", encoding="utf-8") as handle:
                handle.write(payload)
            for attempt, delay in enumerate((0.05, 0.15, 0.30)):
                try:
                    os.replace(temp, path)
                    return
                except PermissionError:
                    if attempt == 2:
                        raise
                    time.sleep(delay)
        except Exception:
            temp.unlink(missing_ok=True)
            raise
