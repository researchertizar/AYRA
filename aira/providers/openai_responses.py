from __future__ import annotations

import http.client
import json
from collections.abc import Callable, Mapping
from typing import Any

_MAX_RESPONSE_BYTES = 2 * 1024 * 1024


class OpenAIResponsesProvider:
    """Minimal HTTPS adapter for OpenAI's Responses API; only called through PrivacyGateway."""

    provider_id = "OpenAI API"

    def __init__(self, api_key: str, model: str, *, timeout: float = 45.0,
                 connection_factory: Callable[..., Any] = http.client.HTTPSConnection):
        cleaned_key = api_key.strip() if isinstance(api_key, str) else ""
        if not cleaned_key or any(ord(ch) < 33 or ord(ch) > 126 for ch in cleaned_key):
            raise ValueError("A valid API credential is required.")
        if not model or not model.strip():
            raise ValueError("Choose a model name in Settings.")
        self._api_key = cleaned_key
        self.model = model.strip()
        self.timeout = timeout
        self.connection_factory = connection_factory

    def complete(self, payload: Mapping[str, Any]) -> str:
        content = payload.get("content")
        if not isinstance(content, str) or not content.strip():
            raise ValueError("Provider input must be non-empty text.")
        body = json.dumps({"model": self.model, "input": content, "store": False}, ensure_ascii=False).encode("utf-8")
        connection = self.connection_factory("api.openai.com", timeout=self.timeout)
        try:
            connection.request("POST", "/v1/responses", body=body, headers={
                "Authorization": f"Bearer {self._api_key}",
                "Content-Type": "application/json",
                "Accept": "application/json",
            })
            response = connection.getresponse()
            try:
                raw = response.read(_MAX_RESPONSE_BYTES + 1)
            except TypeError:
                raw = response.read()
            if len(raw) > _MAX_RESPONSE_BYTES:
                raise RuntimeError("OpenAI API returned an oversized response.")
            if not 200 <= response.status < 300:
                raise RuntimeError(f"OpenAI API returned HTTP {response.status}; response details were omitted.")
            try:
                data = json.loads(raw.decode("utf-8"))
            except (UnicodeError, ValueError) as exc:
                raise RuntimeError("OpenAI API returned invalid JSON.") from exc
            if not isinstance(data, Mapping):
                raise RuntimeError("OpenAI API returned an invalid response structure.")  # noqa: TRY004
            return self._output_text(data)
        except (OSError, TimeoutError, http.client.HTTPException) as exc:
            raise RuntimeError(f"OpenAI API connection failed ({type(exc).__name__}).") from exc
        finally:
            connection.close()

    @staticmethod
    def _output_text(data: Mapping[str, Any]) -> str:
        text = data.get("output_text")
        if isinstance(text, str) and text.strip():
            return text
        output = data.get("output", [])
        pieces: list[str] = []
        if isinstance(output, list):
            for item in output:
                if not isinstance(item, Mapping) or item.get("type") != "message":
                    continue
                content_parts = item.get("content")
                if not isinstance(content_parts, list):
                    continue
                for part in content_parts:
                    if isinstance(part, Mapping) and part.get("type") == "output_text" and isinstance(part.get("text"), str):
                        pieces.append(part["text"])
        if not pieces:
            raise RuntimeError("OpenAI API response contained no output text.")
        return "".join(pieces)
