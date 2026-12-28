from __future__ import annotations

import re
from collections.abc import Callable, Mapping
from dataclasses import dataclass
from typing import Any, Protocol


@dataclass(frozen=True)
class CloudRequest:
    purpose: str
    content: str
    data_categories: tuple[str, ...]
    web_search: bool = False
    image_base64: str = ""
    image_mime: str = "image/jpeg"
    system: str = ""


class CloudProvider(Protocol):
    provider_id: str

    def complete(self, payload: Mapping[str, Any]) -> str: ...


Consent = Callable[[str, CloudRequest], bool]


class PrivacyGateway:
    """The only supported route to a cloud provider; approval is per call and fail-closed."""

    _secret_pattern = re.compile(
        r"(?i)([\"']?)\b([A-Za-z0-9_]*?(?:api[_-]?key|password|passwd|secret|access[_-]?token|auth[_-]?token|private[_-]?key|bearer))\b\1"
        r"\s*[:=]\s*(?:\"[^\"]*\"|'[^']*'|[^\s,;}\]]+)"
    )
    _auth_header_pattern = re.compile(r"(?i)\b(Bearer|Basic)\s+([A-Za-z0-9._~+/=-]{8,})")
    _uri_cred_pattern = re.compile(r"([A-Za-z][A-Za-z0-9+.-]*://[^:\s/@]+:)([^@\s/]+)(@)")
    _pem_pattern = re.compile(
        r"-----BEGIN [A-Z0-9 ]*PRIVATE KEY(?: BLOCK)?-----[\s\S]*?-----END [A-Z0-9 ]*PRIVATE KEY(?: BLOCK)?-----"
    )
    _opaque_token_pattern = re.compile(
        r"(?i)\b(?:"
        r"sk-[A-Za-z0-9_-]{20,}"
        r"|AIza[A-Za-z0-9_-]{16,}"
        r"|gsk_[A-Za-z0-9_-]{16,}"
        r"|xai-[A-Za-z0-9_-]{16,}"
        r"|AQ\.[A-Za-z0-9_-]{16,}"
        r"|github_pat_[A-Za-z0-9_]{20,}"
        r"|gh[pousr]_[A-Za-z0-9]{20,}"
        r"|glpat-[A-Za-z0-9_-]{16,}"
        r"|xox[baprs]-[A-Za-z0-9-]{16,}"
        r"|nvapi-[A-Za-z0-9_-]{16,}"
        r"|hf_[A-Za-z0-9]{16,}"
        r"|AKIA[0-9A-Z]{16}"
        r"|eyJ[A-Za-z0-9_-]{10,}\.eyJ[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}"
        r")\b"
    )

    @classmethod
    def redact(cls, content: str) -> str:
        without_pem = cls._pem_pattern.sub("[REDACTED_PRIVATE_KEY]", content)
        without_uri = cls._uri_cred_pattern.sub(r"\1[REDACTED]\3", without_pem)
        labelled = cls._secret_pattern.sub(lambda m: f"{m.group(2)}=[REDACTED]", without_uri)
        auth = cls._auth_header_pattern.sub(lambda m: f"{m.group(1)} [REDACTED]", labelled)
        return cls._opaque_token_pattern.sub("[REDACTED_TOKEN]", auth)

    def submit(self, request: CloudRequest, provider: CloudProvider, *, approve: Consent | None = None) -> str:
        if approve is None:
            raise PermissionError("Cloud consent is required for every request.")
        if not request.purpose.strip() or not request.data_categories:
            raise ValueError("Cloud request must explain its purpose and data categories.")
        safe_system = self.redact(request.system) if request.system else ""
        safe_request = CloudRequest(
            request.purpose,
            self.redact(request.content),
            request.data_categories,
            request.web_search,
            request.image_base64,
            request.image_mime,
            safe_system,
        )
        if approve(provider.provider_id, safe_request) is not True:
            raise PermissionError("Cloud request was denied or dismissed; no data was sent.")
        payload: dict[str, Any] = {
            "purpose": safe_request.purpose,
            "content": safe_request.content,
            "data_categories": list(safe_request.data_categories),
            "web_search": request.web_search,
        }
        if safe_system:
            payload["system"] = safe_system
        if request.image_base64:
            payload["image_base64"] = request.image_base64
            payload["image_mime"] = request.image_mime or "image/jpeg"
        return provider.complete(payload)
