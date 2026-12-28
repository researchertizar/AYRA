from __future__ import annotations

import base64
import ctypes
import json
import math
import re
import sys
import time
from dataclasses import dataclass
from typing import Any

from .windows_actions import (
    clean_window_title,
    find_target_window,
    focus_window_hwnd,
    get_window_rect,
)

_SRCCOPY = 0x00CC0020
_CAPTUREBLT = 0x40000000
_DIB_RGB_COLORS = 0
_MAX_BASE64_BYTES = 350_000
_THINK_RE = re.compile(r"<think>[\s\S]*?</think>", re.IGNORECASE)
_FENCE_RE = re.compile(r"```(?:json)?\s*([\s\S]*?)```", re.IGNORECASE)


@dataclass(frozen=True)
class ScreenCapture:
    jpeg_base64: str
    bounds: tuple[int, int, int, int]  # (left, top, width, height) in physical screen pixels
    window_title: str
    hwnd: int
    scope: str  # "window" | "screen"
    image_width: int
    image_height: int


class _BITMAPINFOHEADER(ctypes.Structure):
    _fields_ = [
        ("biSize", ctypes.c_uint32),
        ("biWidth", ctypes.c_int32),
        ("biHeight", ctypes.c_int32),
        ("biPlanes", ctypes.c_uint16),
        ("biBitCount", ctypes.c_uint16),
        ("biCompression", ctypes.c_uint32),
        ("biSizeImage", ctypes.c_uint32),
        ("biXPelsPerMeter", ctypes.c_int32),
        ("biYPelsPerMeter", ctypes.c_int32),
        ("biClrUsed", ctypes.c_uint32),
        ("biClrImportant", ctypes.c_uint32),
    ]


class _BITMAPINFO(ctypes.Structure):
    _fields_ = [
        ("bmiHeader", _BITMAPINFOHEADER),
        ("bmiColors", ctypes.c_uint32 * 3),
    ]


def map_normalized_point(
    nx: float,
    ny: float,
    bounds: tuple[int, int, int, int],
) -> tuple[int, int]:
    """Convert normalized [0..1000] coordinates into physical screen (x, y) inside bounds."""
    left, top, width, height = bounds
    if width < 4 or height < 4:
        raise ValueError("Capture bounds are too small to map coordinates.")
    if not (math.isfinite(nx) and math.isfinite(ny)):
        raise ValueError("Vision coordinates must be finite numbers.")
    if nx < -50.0 or nx > 1050.0 or ny < -50.0 or ny > 1050.0:
        raise ValueError(f"Vision coordinates ({nx}, {ny}) are outside [0, 1000].")
    cx = max(0.0, min(1000.0, float(nx)))
    cy = max(0.0, min(1000.0, float(ny)))
    px = left + round((cx / 1000.0) * width)
    py = top + round((cy / 1000.0) * height)
    px = max(left + 1, min(left + width - 2, px))
    py = max(top + 1, min(top + height - 2, py))
    return (int(px), int(py))


def parse_grounding_response(raw: str) -> tuple[bool, float, float, str]:
    """Parse a strict JSON grounding response: (found, nx, ny, label). Fail-closed on error."""
    if not isinstance(raw, str) or not raw.strip():
        return (False, 0.0, 0.0, "empty vision response")
    cleaned = _THINK_RE.sub("", raw).strip()
    fence_match = _FENCE_RE.search(cleaned)
    if fence_match:
        cleaned = fence_match.group(1).strip()
    start, end = cleaned.find("{"), cleaned.rfind("}")
    if start < 0 or end <= start:
        return (False, 0.0, 0.0, "non-JSON vision response")
    try:
        data = json.loads(cleaned[start : end + 1])
    except ValueError:
        return (False, 0.0, 0.0, "malformed JSON vision response")
    if not isinstance(data, dict):
        return (False, 0.0, 0.0, "unexpected JSON shape")
    found = data.get("found")
    if not isinstance(found, bool):
        return (False, 0.0, 0.0, "missing found flag")
    label = str(data.get("label") or data.get("reason") or "").strip()[:120]
    if not found:
        return (False, 0.0, 0.0, label or "not visible on screen")
    rx, ry = data.get("x"), data.get("y")
    if isinstance(rx, bool) or isinstance(ry, bool):
        return (False, 0.0, 0.0, "invalid coordinate type")
    try:
        nx = float(rx)
        ny = float(ry)
    except (TypeError, ValueError):
        return (False, 0.0, 0.0, "missing numeric coordinates")
    if not (math.isfinite(nx) and math.isfinite(ny)):
        return (False, 0.0, 0.0, "non-finite coordinates")
    # Handle models that mistakenly output normalized [0.0..1.0] fractions.
    if (
        0.0 <= nx <= 1.0
        and 0.0 <= ny <= 1.0
        and (isinstance(rx, float) or isinstance(ry, float))
        and (0.0 < nx < 1.0 or 0.0 < ny < 1.0)
    ):
        nx *= 1000.0
        ny *= 1000.0
    if nx < 0.0 or nx > 1000.0 or ny < 0.0 or ny > 1000.0:
        return (False, 0.0, 0.0, "coordinates out of range")
    return (True, nx, ny, label)


_BLOCKED_AGENT_HOTKEYS = frozenset({
    "alt+f4",
    "ctrl+alt+delete",
    "ctrl+alt+del",
    "win+l",
    "ctrl+shift+esc",
})


def _normalize_agent_xy(raw_x: Any, raw_y: Any) -> tuple[float, float] | None:
    if isinstance(raw_x, bool) or isinstance(raw_y, bool):
        return None
    try:
        nx = float(raw_x)
        ny = float(raw_y)
    except (TypeError, ValueError):
        return None
    if not (math.isfinite(nx) and math.isfinite(ny)):
        return None
    if (
        0.0 <= nx <= 1.0
        and 0.0 <= ny <= 1.0
        and (isinstance(raw_x, float) or isinstance(raw_y, float))
        and (0.0 < nx < 1.0 or 0.0 < ny < 1.0)
    ):
        nx *= 1000.0
        ny *= 1000.0
    if nx < 0.0 or nx > 1000.0 or ny < 0.0 or ny > 1000.0:
        return None
    return (nx, ny)


def parse_agent_step_response(raw: str) -> dict[str, Any]:
    """Parse one bounded UI-agent step JSON response. Fail-closed to ask_user on any error."""
    fallback = {
        "action": "ask_user",
        "message": "I couldn't clearly determine the next step on screen.",
    }
    if not isinstance(raw, str) or not raw.strip():
        return fallback
    cleaned = _THINK_RE.sub("", raw).strip()
    fence_match = _FENCE_RE.search(cleaned)
    if fence_match:
        cleaned = fence_match.group(1).strip()
    start, end = cleaned.find("{"), cleaned.rfind("}")
    if start < 0 or end <= start:
        return fallback
    try:
        data = json.loads(cleaned[start : end + 1])
    except ValueError:
        return fallback
    if not isinstance(data, dict):
        return fallback
    action = str(data.get("action", "")).strip().casefold()
    label = str(data.get("label", "")).strip()[:80]
    if action in {"done", "ask_user"}:
        msg = str(
            data.get("message")
            or data.get("summary")
            or data.get("question")
            or data.get("reason")
            or ("Done." if action == "done" else fallback["message"])
        ).strip()[:300]
        return {"action": action, "message": msg}
    if action in {"click", "click_and_type"}:
        xy = _normalize_agent_xy(data.get("x"), data.get("y"))
        if xy is None:
            return fallback
        btn = str(data.get("button", "left")).strip().casefold()
        if btn not in {"left", "right", "double"}:
            btn = "left"
        out: dict[str, Any] = {
            "action": action,
            "x": xy[0],
            "y": xy[1],
            "button": btn,
            "label": label,
        }
        if action == "click_and_type":
            text = data.get("text")
            if not isinstance(text, str) or not text:
                return fallback
            out["text"] = text[:500]
            out["press_enter"] = bool(data.get("press_enter", False))
        return out
    if action == "hotkey":
        keys = str(data.get("keys", "")).strip()
        if not keys:
            return fallback
        norm = "+".join(p.strip().casefold() for p in keys.split("+") if p.strip())
        if not norm or norm in _BLOCKED_AGENT_HOTKEYS:
            return {
                "action": "ask_user",
                "message": f"I stopped before pressing '{keys}' because it needs manual confirmation.",
            }
        return {"action": "hotkey", "keys": norm, "label": label}
    if action == "scroll":
        direction = str(data.get("direction", "down")).strip().casefold()
        if direction not in {"up", "down"}:
            return fallback
        try:
            clicks = max(1, min(10, int(data.get("clicks", 4))))
        except (TypeError, ValueError):
            clicks = 4
        return {"action": "scroll", "direction": direction, "clicks": clicks, "label": label}
    return fallback


def _grab_bgra_win32(left: int, top: int, width: int, height: int) -> bytes:
    """Capture a desktop rectangle via Win32 GDI BitBlt into raw 32-bit BGRA bytes (thread-safe)."""
    user32 = ctypes.WinDLL("user32", use_last_error=True)
    gdi32 = ctypes.WinDLL("gdi32", use_last_error=True)

    user32.GetDC.argtypes = [ctypes.c_void_p]
    user32.GetDC.restype = ctypes.c_void_p
    user32.ReleaseDC.argtypes = [ctypes.c_void_p, ctypes.c_void_p]
    user32.ReleaseDC.restype = ctypes.c_int

    gdi32.CreateCompatibleDC.argtypes = [ctypes.c_void_p]
    gdi32.CreateCompatibleDC.restype = ctypes.c_void_p
    gdi32.DeleteDC.argtypes = [ctypes.c_void_p]
    gdi32.DeleteDC.restype = ctypes.c_int
    gdi32.CreateDIBSection.argtypes = [
        ctypes.c_void_p,
        ctypes.POINTER(_BITMAPINFO),
        ctypes.c_uint32,
        ctypes.POINTER(ctypes.c_void_p),
        ctypes.c_void_p,
        ctypes.c_uint32,
    ]
    gdi32.CreateDIBSection.restype = ctypes.c_void_p
    gdi32.SelectObject.argtypes = [ctypes.c_void_p, ctypes.c_void_p]
    gdi32.SelectObject.restype = ctypes.c_void_p
    gdi32.DeleteObject.argtypes = [ctypes.c_void_p]
    gdi32.DeleteObject.restype = ctypes.c_int
    gdi32.BitBlt.argtypes = [
        ctypes.c_void_p, ctypes.c_int, ctypes.c_int, ctypes.c_int, ctypes.c_int,
        ctypes.c_void_p, ctypes.c_int, ctypes.c_int, ctypes.c_uint32,
    ]
    gdi32.BitBlt.restype = ctypes.c_int

    screen_dc = user32.GetDC(None)
    if not screen_dc:
        raise OSError("Windows denied access to the desktop device context.")
    mem_dc = None
    dib = None
    old_obj = None
    try:
        mem_dc = gdi32.CreateCompatibleDC(screen_dc)
        if not mem_dc:
            raise OSError("Could not create compatible GDI memory context.")
        bmi = _BITMAPINFO()
        bmi.bmiHeader.biSize = ctypes.sizeof(_BITMAPINFOHEADER)
        bmi.bmiHeader.biWidth = width
        bmi.bmiHeader.biHeight = -height  # top-down DIB
        bmi.bmiHeader.biPlanes = 1
        bmi.bmiHeader.biBitCount = 32
        bmi.bmiHeader.biCompression = _DIB_RGB_COLORS

        bits_ptr = ctypes.c_void_p()
        dib = gdi32.CreateDIBSection(
            mem_dc, ctypes.byref(bmi), _DIB_RGB_COLORS, ctypes.byref(bits_ptr), None, 0
        )
        if not dib or not bits_ptr.value:
            raise OSError("Could not allocate in-memory screen bitmap.")
        old_obj = gdi32.SelectObject(mem_dc, dib)
        ok = gdi32.BitBlt(
            mem_dc, 0, 0, width, height, screen_dc, left, top, _SRCCOPY | _CAPTUREBLT
        )
        if not ok:
            ok = gdi32.BitBlt(mem_dc, 0, 0, width, height, screen_dc, left, top, _SRCCOPY)
        if not ok:
            raise OSError("Windows BitBlt failed to capture the requested screen region.")
        byte_count = width * height * 4
        return ctypes.string_at(bits_ptr.value, byte_count)
    finally:
        if old_obj and mem_dc:
            gdi32.SelectObject(mem_dc, old_obj)
        if dib:
            gdi32.DeleteObject(dib)
        if mem_dc:
            gdi32.DeleteDC(mem_dc)
        user32.ReleaseDC(None, screen_dc)


def _encode_jpeg_base64(
    bgra: bytes,
    width: int,
    height: int,
    *,
    max_width: int,
    max_height: int,
    quality: int,
) -> tuple[str, int, int]:
    from PySide6.QtCore import QBuffer, QByteArray, QIODevice, Qt
    from PySide6.QtGui import QImage

    # Retain bgra alive while QImage wraps it; .copy() ensures memory independence on scale/save.
    image = QImage(bgra, width, height, width * 4, QImage.Format.Format_ARGB32)
    if width > max_width or height > max_height:
        image = image.scaled(
            max_width,
            max_height,
            Qt.AspectRatioMode.KeepAspectRatio,
            Qt.TransformationMode.SmoothTransformation,
        )
    else:
        image = image.copy()
    out_w, out_h = int(image.width()), int(image.height())

    for q in (quality, 55, 40):
        buf = QByteArray()
        qbuffer = QBuffer(buf)
        if not qbuffer.open(QIODevice.OpenModeFlag.WriteOnly):
            raise RuntimeError("Could not open in-memory image buffer.")
        try:
            saved = image.save(qbuffer, "JPEG", q)
        finally:
            qbuffer.close()
        if not saved:
            raise RuntimeError("In-memory JPEG encoding is unavailable (missing qjpeg plugin).")
        encoded = base64.b64encode(bytes(buf.data())).decode("ascii")
        if len(encoded) <= _MAX_BASE64_BYTES or q == 40:
            return (encoded, out_w, out_h)
    raise RuntimeError("Failed to compress screenshot within size limit.")


def capture_screen(
    scope: str = "window",
    *,
    max_width: int = 1280,
    max_height: int = 720,
    quality: int = 75,
) -> ScreenCapture:
    """Capture active target window (or primary screen) entirely in memory as JPEG base64."""
    if sys.platform != "win32":
        raise OSError("Screen capture is available only on Windows.")
    req_scope = scope.strip().casefold() if isinstance(scope, str) else "window"
    if req_scope not in {"window", "screen"}:
        req_scope = "window"

    hwnd = 0
    title = ""
    bounds: tuple[int, int, int, int] | None = None
    actual_scope = req_scope

    if req_scope == "window":
        target = find_target_window("")
        if target is not None:
            hwnd, raw_title = target
            title = clean_window_title(raw_title)
            focus_window_hwnd(hwnd)
            time.sleep(0.08)
            bounds = get_window_rect(hwnd)
        if bounds is None:
            actual_scope = "screen"
            hwnd = 0
            title = "Primary screen"

    if bounds is None:
        user32 = ctypes.WinDLL("user32", use_last_error=True)
        user32.GetSystemMetrics.argtypes = [ctypes.c_int]
        user32.GetSystemMetrics.restype = ctypes.c_int
        mon_w = max(1, int(user32.GetSystemMetrics(0)))
        mon_h = max(1, int(user32.GetSystemMetrics(1)))
        bounds = (0, 0, mon_w, mon_h)
        if not title:
            title = "Primary screen"

    left, top, width, height = bounds
    bgra = _grab_bgra_win32(left, top, width, height)
    b64, img_w, img_h = _encode_jpeg_base64(
        bgra, width, height, max_width=max_width, max_height=max_height, quality=quality
    )
    return ScreenCapture(
        jpeg_base64=b64,
        bounds=bounds,
        window_title=title,
        hwnd=hwnd,
        scope=actual_scope,
        image_width=img_w,
        image_height=img_h,
    )
