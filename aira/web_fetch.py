from __future__ import annotations

import ipaddress
import re
import socket
import ssl
import urllib.error
import urllib.request
from html.parser import HTMLParser
from typing import Any
from urllib.parse import urljoin, urlsplit

_DEFAULT_TIMEOUT = 10.0
_DEFAULT_MAX_BYTES = 262_144  # 256 KB safety cap
_MAX_TEXT_CHARS = 8_000
_SKIP_TAGS = frozenset({"script", "style", "noscript", "svg", "template"})
_USER_AGENT = "AIRA-Local-Assistant/1.0"


def _is_disallowed_ip(addr: ipaddress.IPv4Address | ipaddress.IPv6Address) -> bool:
    return (
        addr.is_private
        or addr.is_loopback
        or addr.is_link_local
        or addr.is_multicast
        or addr.is_reserved
        or addr.is_unspecified
    )


def _assert_safe_public_url(url: str) -> str:
    """Validate http/https scheme and refuse private, loopback, link-local, or reserved IPs (SSRF guard)."""
    cleaned = url.strip().strip('"\'')
    if not cleaned:
        raise ValueError("URL must not be empty.")
    if not re.match(r"^[a-zA-Z][a-zA-Z0-9+.-]*://", cleaned):
        if re.fullmatch(r"[a-zA-Z0-9-]+(?:\.[a-zA-Z0-9-]+)+(?:/[^\s]*)?", cleaned):
            cleaned = "https://" + cleaned
        else:
            raise ValueError("Only valid http:// or https:// URLs are allowed.")
    parsed = urlsplit(cleaned)
    if parsed.scheme.lower() not in {"http", "https"}:
        raise ValueError("Only http:// and https:// URLs are allowed.")
    host = parsed.hostname
    if not host:
        raise ValueError("URL must include a hostname.")
    if host.casefold() in {"localhost", "localhost.localdomain"} or host.casefold().endswith(".local"):
        raise PermissionError("Local or internal hostnames are blocked for security.")
    port = parsed.port or (443 if parsed.scheme.lower() == "https" else 80)

    # Check literal IPs directly before DNS resolution.
    try:
        literal_ip = ipaddress.ip_address(host)
    except ValueError:
        literal_ip = None
    if literal_ip is not None:
        if _is_disallowed_ip(literal_ip):
            raise PermissionError(f"Access to non-public IP address {literal_ip} is blocked.")
        return cleaned

    try:
        infos = socket.getaddrinfo(host, port, type=socket.SOCK_STREAM)
    except OSError as exc:
        raise OSError(f"Could not resolve hostname '{host}': {exc}") from exc
    if not infos:
        raise OSError(f"Hostname '{host}' did not resolve to any address.")
    for info in infos:
        raw_ip = info[4][0]
        # Strip IPv6 zone index if present (e.g. fe80::1%eth0)
        ip_str = raw_ip.split("%", 1)[0]
        addr = ipaddress.ip_address(ip_str)
        if _is_disallowed_ip(addr):
            raise PermissionError(f"Access to non-public IP address {addr} is blocked.")
    return cleaned


class _SafeRedirectHandler(urllib.request.HTTPRedirectHandler):
    """Re-validate every HTTP redirect target against the SSRF guard."""

    def redirect_request(self, req: urllib.request.Request, fp: Any, code: int, msg: str, headers: Any, newurl: str) -> urllib.request.Request | None:
        absolute_target = urljoin(req.full_url, newurl)
        _assert_safe_public_url(absolute_target)
        return super().redirect_request(req, fp, code, msg, headers, absolute_target)


class _TextExtractor(HTMLParser):
    """Minimal stdlib HTML -> readable text parser that strips scripts/styles."""

    def __init__(self) -> None:
        super().__init__(convert_charrefs=True)
        self._skip_depth = 0
        self._in_title = False
        self.title_parts: list[str] = []
        self.text_parts: list[str] = []

    def handle_starttag(self, tag: str, attrs: list[tuple[str, str | None]]) -> None:
        low = tag.lower()
        if low in _SKIP_TAGS:
            self._skip_depth += 1
        elif low == "title" and self._skip_depth == 0:
            self._in_title = True
        elif low in {"p", "br", "div", "li", "h1", "h2", "h3", "h4", "tr", "section", "article"} and self._skip_depth == 0:
            self.text_parts.append("\n")

    def handle_endtag(self, tag: str) -> None:
        low = tag.lower()
        if low in _SKIP_TAGS and self._skip_depth > 0:
            self._skip_depth -= 1
        elif low == "title":
            self._in_title = False

    def handle_data(self, data: str) -> None:
        if self._skip_depth > 0:
            return
        if self._in_title:
            self.title_parts.append(data)
        else:
            self.text_parts.append(data)

    def result(self) -> tuple[str, str]:
        title = " ".join(" ".join(self.title_parts).split()).strip()
        raw_text = "".join(self.text_parts)
        lines = [" ".join(line.split()) for line in raw_text.splitlines()]
        clean = "\n".join(line for line in lines if line)
        return title, clean


def extract_html_text(html_body: str) -> tuple[str, str]:
    parser = _TextExtractor()
    parser.feed(html_body)
    parser.close()
    return parser.result()


def fetch_webpage_text(
    url: str,
    *,
    timeout: float = _DEFAULT_TIMEOUT,
    max_bytes: int = _DEFAULT_MAX_BYTES,
    opener: Any | None = None,
) -> dict[str, str]:
    """Fetch and extract readable text from a public http/https webpage with SSRF and TLS enforcement."""
    safe_url = _assert_safe_public_url(url)
    req = urllib.request.Request(
        safe_url,
        headers={"User-Agent": _USER_AGENT, "Accept": "text/html,text/plain;q=0.9,*/*;q=0.1"},
        method="GET",
    )
    if opener is None:
        ssl_context = ssl.create_default_context()
        https_handler = urllib.request.HTTPSHandler(context=ssl_context)
        http_opener = urllib.request.build_opener(_SafeRedirectHandler(), https_handler)
    else:
        http_opener = opener

    with http_opener.open(req, timeout=timeout) as response:
        final_url = getattr(response, "geturl", lambda: safe_url)() or safe_url
        _assert_safe_public_url(final_url)
        raw_bytes = response.read(max_bytes + 1)
        truncated = len(raw_bytes) > max_bytes
        if truncated:
            raw_bytes = raw_bytes[:max_bytes]
        headers = getattr(response, "headers", None)
        content_type = str(headers.get("Content-Type", "")) if headers is not None else ""
        charset = "utf-8"
        m = re.search(r"charset=([a-zA-Z0-9._-]+)", content_type, re.IGNORECASE)
        if m:
            charset = m.group(1)

    decoded = raw_bytes.decode(charset, errors="replace")
    if "text/plain" in content_type.casefold() and "<html" not in decoded[:200].casefold():
        title = ""
        clean_text = "\n".join(" ".join(line.split()) for line in decoded.splitlines() if line.strip())
    else:
        title, clean_text = extract_html_text(decoded)

    if len(clean_text) > _MAX_TEXT_CHARS:
        clean_text = clean_text[:_MAX_TEXT_CHARS].rsplit(" ", 1)[0] + "…"
    return {
        "kind": "webpage",
        "url": final_url,
        "title": title or final_url,
        "text": clean_text,
    }
