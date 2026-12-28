from __future__ import annotations

import http.client
import json
import re
import time
from collections.abc import Callable, Mapping
from typing import Any, ClassVar
from urllib.parse import urlsplit

from ..privacy.gateway import PrivacyGateway

_MAX_RESPONSE_BYTES = 2 * 1024 * 1024
_MAX_IMAGE_BASE64_CHARS = 600_000
_ALLOWED_IMAGE_MIMES = frozenset({"image/jpeg", "image/png", "image/webp"})
_DEFAULT_SYSTEM_PROMPT = (
    "You are AIRA, a sharp, calm, JARVIS-inspired Windows personal assistant. "
    "Reply in clear, concise, spoken-friendly English unless asked for detail. "
    "Do not claim to have executed computer actions."
)


def _extract_image_attachment(payload: Mapping[str, Any]) -> tuple[str, str] | None:
    raw = payload.get("image_base64")
    if not isinstance(raw, str) or not raw.strip():
        return None
    cleaned = raw.strip()
    if len(cleaned) > _MAX_IMAGE_BASE64_CHARS:
        raise ValueError("Image payload exceeds the maximum allowed size.")
    mime_raw = payload.get("image_mime")
    mime = mime_raw.strip().casefold() if isinstance(mime_raw, str) and mime_raw.strip() else "image/jpeg"
    if mime not in _ALLOWED_IMAGE_MIMES:
        raise ValueError(f"Unsupported image MIME type: {mime!r}.")
    return (cleaned, mime)

CLOUD_MODEL_PRESETS: dict[str, tuple[str, ...]] = {
    "gemini": (
        "gemini-2.5-flash",
        "gemini-2.5-flash-lite",
        "gemini-2.5-pro",
        "gemini-2.0-flash",
    ),
    "openrouter": (
        "google/gemini-2.5-flash",
        "openai/gpt-4o-mini",
        "anthropic/claude-3.5-haiku",
        "meta-llama/llama-3.3-70b-instruct:free",
    ),
    "nvidia": (
        "meta/llama-3.3-70b-instruct",
        "nvidia/llama-3.1-nemotron-70b-instruct",
        "qwen/qwen2.5-72b-instruct",
    ),
    "freellmapi": ("auto",),
}

_API_KEY_PREFIXES = ("aiza", "sk-", "aq.", "nvapi-", "gsk_", "xai-", "hf_")


def looks_like_api_key(value: str) -> bool:
    """Detect when a user accidentally pasted an API key into a model ID field."""
    cleaned = value.strip() if isinstance(value, str) else ""
    if not cleaned:
        return False
    low = cleaned.casefold()
    if low.startswith(_API_KEY_PREFIXES):
        return True
    return len(cleaned) > 60 and "/" not in cleaned and " " not in cleaned


def _format_http_error(provider_id: str, status: int, raw: bytes) -> str:
    hints = {
        400: "Bad request — check the selected model ID",
        401: "Invalid or unauthorized API key",
        403: "API key lacks permission or billing/region access",
        404: "Model not found — choose a valid model from the dropdown",
        429: "Rate limit or quota exceeded",
        500: "Provider server error",
        503: "Provider temporarily unavailable",
    }
    detail = ""
    try:
        parsed = json.loads(raw.decode("utf-8", errors="replace"))
        if isinstance(parsed, Mapping):
            err = parsed.get("error")
            if isinstance(err, Mapping) and isinstance(err.get("message"), str):
                detail = err["message"]
            elif isinstance(err, str):
                detail = err
            elif isinstance(parsed.get("message"), str):
                detail = parsed["message"]
            elif isinstance(parsed.get("detail"), str):
                detail = parsed["detail"]
    except (ValueError, UnicodeError):
        detail = ""
    if detail:
        detail = PrivacyGateway.redact(" ".join(detail.split()))[:140]
        return f"{provider_id} returned HTTP {status}: {detail}"
    hint = hints.get(status, "request rejected")
    return f"{provider_id} returned HTTP {status} ({hint})."


def probe_cloud_connection(provider: Any) -> tuple[bool, str, int]:
    """Run a tiny connectivity check and return (ok, detail, latency_ms)."""
    started = time.perf_counter()
    try:
        reply = provider.complete({"content": "Reply with OK only."})
    except Exception as exc:  # noqa: BLE001 - diagnostic helper returns structured status
        elapsed = int((time.perf_counter() - started) * 1000)
        return False, str(exc), elapsed
    elapsed = int((time.perf_counter() - started) * 1000)
    preview = " ".join(reply.split())[:60]
    return True, f"Connected ({preview})", elapsed


def _read_bounded(response: Any, provider_id: str) -> bytes:
    try:
        raw = response.read(_MAX_RESPONSE_BYTES + 1)
    except TypeError:
        raw = response.read()
    if len(raw) > _MAX_RESPONSE_BYTES:
        raise RuntimeError(f"{provider_id} returned an oversized response.")
    return raw


def _validate_api_key(api_key: str) -> str:
    cleaned = api_key.strip() if isinstance(api_key, str) else ""
    if not cleaned or any(ord(ch) < 33 or ord(ch) > 126 for ch in cleaned):
        raise ValueError("A valid API credential is required.")
    return cleaned


class OpenAICompatibleChatProvider:
    """Chat-completions adapter for fixed providers and a loopback gateway."""

    PROVIDERS: ClassVar[dict[str, tuple[str, str, str]]] = {
        "openrouter": ("OpenRouter", "openrouter.ai", "/api/v1/chat/completions"),
        "nvidia": ("NVIDIA NIM", "integrate.api.nvidia.com", "/v1/chat/completions"),
    }

    def __init__(self, provider: str, api_key: str, model: str, *, base_url: str = "",
                 timeout: float = 60.0,
                 connection_factory: Callable[..., Any] | None = None):
        key = provider.strip().casefold()
        if key == "freellmapi":
            parsed = urlsplit(base_url)
            if (
                parsed.scheme != "http"
                or parsed.hostname not in {"127.0.0.1", "localhost", "::1"}
                or parsed.username or parsed.password or parsed.query or parsed.fragment
            ):
                raise ValueError("FreeLLMAPI must be self-hosted on this computer over loopback HTTP.")
            try:
                port = parsed.port or 80
            except ValueError as exc:
                raise ValueError("FreeLLMAPI endpoint has an invalid port.") from exc
            norm_path = parsed.path.rstrip("/")
            if ".." in norm_path.split("/") or not norm_path.endswith("/v1"):
                raise ValueError("Enter the local FreeLLMAPI /v1 endpoint, for example http://127.0.0.1:3001/v1.")
            self.provider_id = "FreeLLMAPI (self-hosted; routed provider may vary)"
            self.host = parsed.hostname
            self.port = port
            self.path = norm_path + "/chat/completions"
            self.local_gateway = True
        elif key in self.PROVIDERS:
            self.provider_id, self.host, self.path = self.PROVIDERS[key]
            self.port = None
            self.local_gateway = False
        else:
            raise ValueError("Choose a supported OpenAI-compatible cloud provider.")
        self.api_key = _validate_api_key(api_key)
        if not model or not model.strip():
            raise ValueError("Choose a provider model ID in Settings.")
        if looks_like_api_key(model):
            raise ValueError("That looks like an API key, not a model ID. Paste your key in the API Key field and choose a model from the Model dropdown.")
        self.model = model.strip()
        self.timeout = timeout
        self.connection_factory = connection_factory

    def complete(self, payload: Mapping[str, Any]) -> str:
        content = payload.get("content")
        if not isinstance(content, str) or not content.strip():
            raise ValueError("Provider input must be non-empty text.")
        system_prompt = payload.get("system")
        if not isinstance(system_prompt, str) or not system_prompt.strip():
            system_prompt = _DEFAULT_SYSTEM_PROMPT
        attachment = _extract_image_attachment(payload)
        if attachment is not None:
            image_b64, image_mime = attachment
            user_content: str | list[dict[str, Any]] = [
                {"type": "text", "text": content},
                {
                    "type": "image_url",
                    "image_url": {
                        "url": f"data:{image_mime};base64,{image_b64}",
                        "detail": "auto",
                    },
                },
            ]
        else:
            user_content = content
        body = json.dumps({
            "model": self.model,
            "messages": [
                {"role": "system", "content": system_prompt},
                {"role": "user", "content": user_content},
            ],
            "temperature": 0.3,
        }, ensure_ascii=False).encode("utf-8")
        if self.local_gateway:
            factory = self.connection_factory or http.client.HTTPConnection
            connection = factory(self.host, self.port, timeout=self.timeout)
        else:
            factory = self.connection_factory or http.client.HTTPSConnection
            connection = factory(self.host, timeout=self.timeout)
        headers = {
            "Authorization": f"Bearer {self.api_key}",
            "Content-Type": "application/json",
            "Accept": "application/json",
            "User-Agent": "AIRA-Assistant/0.1",
        }
        if self.host == "openrouter.ai":
            headers["HTTP-Referer"] = "https://github.com/aira-local/aira"
            headers["X-Title"] = "AIRA Personal Assistant"
        try:
            connection.request("POST", self.path, body=body, headers=headers)
            response = connection.getresponse()
            raw = _read_bounded(response, self.provider_id)
            if not 200 <= response.status < 300:
                raise RuntimeError(_format_http_error(self.provider_id, response.status, raw))
            data = json.loads(raw.decode("utf-8"))
            if isinstance(data, Mapping) and data.get("error"):
                raise RuntimeError(_format_http_error(self.provider_id, response.status, raw))
            choices = data.get("choices") if isinstance(data, Mapping) else None
            first = choices[0] if isinstance(choices, list) and choices and isinstance(choices[0], Mapping) else None
            message = first.get("message") if first else None
            raw_content = message.get("content") if isinstance(message, Mapping) else None
            if isinstance(raw_content, list):
                text = "\n".join(
                    part.get("text", "")
                    for part in raw_content
                    if isinstance(part, Mapping) and isinstance(part.get("text"), str)
                )
            else:
                text = raw_content
            if not isinstance(text, str) or not text.strip():
                raise RuntimeError(f"{self.provider_id} returned no text response.")
            return text.strip()
        except (OSError, TimeoutError, http.client.HTTPException) as exc:
            raise RuntimeError(f"{self.provider_id} connection failed ({type(exc).__name__}).") from exc
        except (UnicodeError, ValueError) as exc:
            raise RuntimeError(f"{self.provider_id} returned an invalid response.") from exc
        finally:
            connection.close()


class GeminiChatProvider:
    """Gemini generateContent adapter using Google's fixed HTTPS endpoint."""

    provider_id = "Google Gemini"
    supports_web_search = True
    host = "generativelanguage.googleapis.com"

    def __init__(self, api_key: str, model: str, *, timeout: float = 60.0,
                 connection_factory: Callable[..., Any] = http.client.HTTPSConnection):
        self.api_key = _validate_api_key(api_key)
        if not model or not model.strip():
            raise ValueError("Choose a Gemini model ID in Settings.")
        if looks_like_api_key(model):
            raise ValueError("That looks like an API key, not a Gemini model ID. Paste your key in the API Key field and select e.g. gemini-2.5-flash.")
        self.model = model.strip().removeprefix("models/")
        if not re.fullmatch(r"[A-Za-z0-9._-]+", self.model):
            raise ValueError("Gemini model IDs may contain only letters, numbers, dots, underscores and hyphens.")
        self.timeout = timeout
        self.connection_factory = connection_factory

    def complete(self, payload: Mapping[str, Any]) -> str:
        content = payload.get("content")
        if not isinstance(content, str) or not content.strip():
            raise ValueError("Provider input must be non-empty text.")
        system_prompt = payload.get("system")
        if not isinstance(system_prompt, str) or not system_prompt.strip():
            system_prompt = _DEFAULT_SYSTEM_PROMPT
        user_parts: list[dict[str, Any]] = [{"text": content}]
        attachment = _extract_image_attachment(payload)
        if attachment is not None:
            image_b64, image_mime = attachment
            user_parts.append({"inlineData": {"mimeType": image_mime, "data": image_b64}})
        body_data: dict[str, Any] = {
            "system_instruction": {"parts": [{"text": system_prompt}]},
            "contents": [{"parts": user_parts}],
        }
        if payload.get("web_search") is True:
            body_data["tools"] = [{"google_search": {}}]
        body = json.dumps(body_data, ensure_ascii=False).encode("utf-8")
        path = f"/v1beta/models/{self.model}:generateContent"
        connection = self.connection_factory(self.host, timeout=self.timeout)
        try:
            connection.request("POST", path, body=body, headers={
                "x-goog-api-key": self.api_key,
                "Content-Type": "application/json",
                "Accept": "application/json",
            })
            response = connection.getresponse()
            raw = _read_bounded(response, self.provider_id)
            if not 200 <= response.status < 300:
                raise RuntimeError(_format_http_error(self.provider_id, response.status, raw))
            data = json.loads(raw.decode("utf-8"))
            candidates = data.get("candidates") if isinstance(data, Mapping) else None
            candidate = candidates[0] if isinstance(candidates, list) and candidates and isinstance(candidates[0], Mapping) else {}
            content_obj = candidate.get("content")
            parts = content_obj.get("parts", []) if isinstance(content_obj, Mapping) else []
            text = "\n".join(p["text"] for p in parts if isinstance(p, Mapping) and isinstance(p.get("text"), str))
            if not text.strip():
                raise RuntimeError(f"{self.provider_id} returned no text response.")
            if payload.get("web_search") is True:
                metadata = candidate.get("groundingMetadata", {})
                chunks = metadata.get("groundingChunks", []) if isinstance(metadata, Mapping) else []
                sources = []
                for chunk in chunks:
                    web = chunk.get("web", {}) if isinstance(chunk, Mapping) else {}
                    uri, title = web.get("uri"), web.get("title", "Source")
                    if isinstance(uri, str) and uri.startswith("https://"):
                        sources.append((title, uri))
                if sources:
                    text += "\n\nSources:\n" + "\n".join(f"- {title}: {uri}" for title, uri in sources[:8])
                else:
                    text += "\n\nGoogle Search grounding returned no source links for this response."
            return text.strip()
        except (OSError, TimeoutError, http.client.HTTPException) as exc:
            raise RuntimeError(f"{self.provider_id} connection failed ({type(exc).__name__}).") from exc
        except (UnicodeError, ValueError) as exc:
            raise RuntimeError(f"{self.provider_id} returned an invalid response.") from exc
        finally:
            connection.close()


class LocalLlamaServer:
    """Local llama.cpp server adapter. Only loopback HTTP endpoints are accepted."""

    provider_id = "Local model (llama.cpp)"

    def __init__(self, endpoint: str, model: str, *, timeout: float = 120.0,
                 api_key: str = "",
                 connection_factory: Callable[..., Any] | None = None):
        parsed = urlsplit(endpoint)
        if (
            parsed.scheme != "http"
            or parsed.hostname not in {"127.0.0.1", "localhost", "::1"}
            or parsed.username or parsed.password or parsed.query or parsed.fragment
        ):
            raise ValueError("The local model endpoint must use HTTP on this device (localhost).")
        try:
            port = parsed.port or 80
        except ValueError as exc:
            raise ValueError("The local model endpoint has an invalid port.") from exc
        if not model or not model.strip():
            raise ValueError("Set the local GGUF model name in Settings.")
        self.host = parsed.hostname
        self.port = port
        path = parsed.path or "/v1/chat/completions"
        if ".." in path.split("/"):
            raise ValueError("The local model endpoint path is invalid.")
        self.path = path
        self.model = model.strip()
        self.timeout = timeout
        self.api_key = api_key.strip()
        self.connection_factory = connection_factory

    def complete(self, payload: Mapping[str, Any]) -> str:
        content = payload.get("content")
        if not isinstance(content, str) or not content.strip():
            raise ValueError("Local model input must be non-empty text.")
        system = payload.get("system")
        if not isinstance(system, str) or not system.strip():
            system = "You are AIRA, a helpful local assistant. You cannot claim to execute computer actions."
        attachment = _extract_image_attachment(payload)
        if attachment is not None:
            image_b64, image_mime = attachment
            user_content: str | list[dict[str, Any]] = [
                {"type": "text", "text": content},
                {
                    "type": "image_url",
                    "image_url": {"url": f"data:{image_mime};base64,{image_b64}"},
                },
            ]
        else:
            user_content = content
        req_body: dict[str, Any] = {
            "model": self.model,
            "messages": [
                {"role": "system", "content": system},
                {"role": "user", "content": user_content},
            ],
            "temperature": 0.3,
            "max_tokens": 512,
        }
        plain_text = payload.get("plain_text") is True
        force_json = payload.get("force_json") is True
        if not plain_text and (attachment is None or force_json):
            req_body["response_format"] = {"type": "json_object"}
        body = json.dumps(req_body, ensure_ascii=False).encode("utf-8")
        factory = self.connection_factory or http.client.HTTPConnection
        connection = factory(self.host, self.port, timeout=self.timeout)
        headers = {"Content-Type": "application/json", "Accept": "application/json"}
        if self.api_key:
            headers["Authorization"] = f"Bearer {self.api_key}"
        try:
            connection.request("POST", self.path, body=body, headers=headers)
            response = connection.getresponse()
            raw = _read_bounded(response, self.provider_id)
            if not 200 <= response.status < 300:
                raise RuntimeError(f"Local model server returned HTTP {response.status}.")
            data = json.loads(raw.decode("utf-8"))
            choices = data.get("choices") if isinstance(data, Mapping) else None
            first = choices[0] if isinstance(choices, list) and choices and isinstance(choices[0], Mapping) else None
            message = first.get("message") if first else None
            text = message.get("content") if isinstance(message, Mapping) else None
            if not isinstance(text, str) or not text.strip():
                raise RuntimeError("Local model returned no text response.")
            return text.strip()
        except (OSError, TimeoutError, http.client.HTTPException) as exc:
            raise RuntimeError(f"Local model server connection failed ({type(exc).__name__}).") from exc
        except (UnicodeError, ValueError) as exc:
            raise RuntimeError("Local model returned an invalid response.") from exc
        finally:
            connection.close()
