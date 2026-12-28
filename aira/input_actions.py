from __future__ import annotations

import ctypes
import sys
import time
from collections.abc import Mapping
from typing import Any

from .agent.registry import Risk
from .windows_actions import find_target_window, focus_window_hwnd

INPUT_ACTIONS: dict[str, dict[str, Any]] = {
    "hotkey": {
        "risk": Risk.R3,
        "description": "Press a keyboard shortcut on your behalf.",
        "verification": "sendinput_accepted",
    },
    "type_text": {
        "risk": Risk.R3,
        "description": "Type text into the currently focused window.",
        "verification": "sendinput_accepted",
    },
    "scroll": {
        "risk": Risk.R3,
        "description": "Scroll the mouse wheel in the active window.",
        "verification": "sendinput_accepted",
    },
    "click": {
        "risk": Risk.R3,
        "description": "Click the mouse at the current cursor position.",
        "verification": "sendinput_accepted",
    },
}

_MAX_HOTKEY_KEYS = 4
_MAX_TYPE_CHARS = 500
_WHEEL_DELTA = 120

_VK_MAP: dict[str, int] = {
    "ctrl": 0x11,
    "control": 0x11,
    "alt": 0x12,
    "shift": 0x10,
    "win": 0x5B,
    "windows": 0x5B,
    "tab": 0x09,
    "enter": 0x0D,
    "return": 0x0D,
    "esc": 0x1B,
    "escape": 0x1B,
    "space": 0x20,
    "backspace": 0x08,
    "delete": 0x2E,
    "del": 0x2E,
    "up": 0x26,
    "down": 0x28,
    "left": 0x25,
    "right": 0x27,
    "home": 0x24,
    "end": 0x23,
    "pgup": 0x21,
    "pageup": 0x21,
    "pgdn": 0x22,
    "pagedown": 0x22,
    "printscreen": 0x2C,
    "prtsc": 0x2C,
}
for _i in range(1, 13):
    _VK_MAP[f"f{_i}"] = 0x70 + (_i - 1)
for _c in "abcdefghijklmnopqrstuvwxyz":
    _VK_MAP[_c] = ord(_c.upper())
for _d in "0123456789":
    _VK_MAP[_d] = ord(_d)

_INPUT_MOUSE = 0
_INPUT_KEYBOARD = 1
_KEYEVENTF_KEYUP = 0x0002
_KEYEVENTF_UNICODE = 0x0004
_MOUSEEVENTF_LEFTDOWN = 0x0002
_MOUSEEVENTF_LEFTUP = 0x0004
_MOUSEEVENTF_RIGHTDOWN = 0x0008
_MOUSEEVENTF_RIGHTUP = 0x0010
_MOUSEEVENTF_WHEEL = 0x0800

_ALLOWED_BUTTONS = frozenset({"left", "right", "double"})
_ALLOWED_DIRECTIONS = frozenset({"up", "down"})


class _MOUSEINPUT(ctypes.Structure):
    _fields_ = [
        ("dx", ctypes.c_long),
        ("dy", ctypes.c_long),
        ("mouseData", ctypes.c_ulong),
        ("dwFlags", ctypes.c_ulong),
        ("time", ctypes.c_ulong),
        ("dwExtraInfo", ctypes.POINTER(ctypes.c_ulong)),
    ]


class _KEYBDINPUT(ctypes.Structure):
    _fields_ = [
        ("wVk", ctypes.c_ushort),
        ("wScan", ctypes.c_ushort),
        ("dwFlags", ctypes.c_ulong),
        ("time", ctypes.c_ulong),
        ("dwExtraInfo", ctypes.POINTER(ctypes.c_ulong)),
    ]


class _HARDWAREINPUT(ctypes.Structure):
    _fields_ = [
        ("uMsg", ctypes.c_ulong),
        ("wParamL", ctypes.c_ushort),
        ("wParamH", ctypes.c_ushort),
    ]


class _INPUT_UNION(ctypes.Union):
    _fields_ = [
        ("mi", _MOUSEINPUT),
        ("ki", _KEYBDINPUT),
        ("hi", _HARDWAREINPUT),
    ]


class _INPUT(ctypes.Structure):
    _fields_ = [
        ("type", ctypes.c_ulong),
        ("union", _INPUT_UNION),
    ]


def parse_hotkey_keys(keys: str) -> list[tuple[str, int]]:
    """Validate and resolve a '+'-separated hotkey string into (canonical_name, vk_code) pairs."""
    raw_parts = [part.strip().casefold() for part in keys.split("+") if part.strip()]
    if not raw_parts:
        raise ValueError("Specify at least one key for the shortcut.")
    if len(raw_parts) > _MAX_HOTKEY_KEYS:
        raise ValueError(f"Keyboard shortcuts are limited to {_MAX_HOTKEY_KEYS} keys.")
    resolved: list[tuple[str, int]] = []
    seen_vk: set[int] = set()
    for part in raw_parts:
        vk = _VK_MAP.get(part)
        if vk is None:
            raise ValueError(f"Unsupported or disallowed key: {part!r}.")
        if vk not in seen_vk:
            seen_vk.add(vk)
            resolved.append((part, vk))
    return resolved


def validate_type_text(text: str) -> str:
    """Ensure typed text is bounded and contains only printable characters plus newline/tab."""
    if not isinstance(text, str) or not text:
        raise ValueError("Text to type must not be empty.")
    if len(text) > _MAX_TYPE_CHARS:
        raise ValueError(f"Text to type is limited to {_MAX_TYPE_CHARS} characters.")
    for ch in text:
        if ch in ("\n", "\t"):
            continue
        code = ord(ch)
        if code < 0x20 or code == 0x7F:
            raise ValueError("Control characters cannot be typed automatically.")
    return text


def describe_input_action(tool_id: str, arguments: Mapping[str, Any]) -> str:
    """Human-readable confirmation prompt for Risk.R3 keyboard/mouse actions."""
    if tool_id == "input.hotkey":
        keys = str(arguments.get("keys", "")).strip()
        return f"Press the keyboard shortcut:\n\n{keys.upper()}"
    if tool_id == "input.type_text":
        text = str(arguments.get("text", ""))
        preview = text[:300] + ("…" if len(text) > 300 else "")
        return f"Type the following text into the currently focused window:\n\n{preview}"
    if tool_id == "input.scroll":
        direction = str(arguments.get("direction", "down")).casefold()
        clicks = arguments.get("clicks", 3)
        return f"Scroll {direction} by {clicks} notch(es) in the active window?"
    if tool_id == "input.click":
        button = str(arguments.get("button", "left")).casefold()
        return f"Perform a {button} mouse click at the current cursor position?"
    return "Perform an approved keyboard or mouse action?"


def _send_win32_inputs(inputs: list[_INPUT]) -> None:
    if sys.platform != "win32":
        raise OSError("Keyboard and mouse control is available only on Windows.")
    if not inputs:
        return
    arr = (_INPUT * len(inputs))(*inputs)
    user32 = ctypes.WinDLL("user32", use_last_error=True)
    user32.SendInput.argtypes = [ctypes.c_uint, ctypes.POINTER(_INPUT), ctypes.c_int]
    user32.SendInput.restype = ctypes.c_uint
    sent = user32.SendInput(len(inputs), arr, ctypes.sizeof(_INPUT))
    if sent != len(inputs):
        raise OSError(f"Windows SendInput sent {sent} of {len(inputs)} event(s).")


def _make_vk_input(vk: int, key_up: bool = False) -> _INPUT:
    inp = _INPUT(type=_INPUT_KEYBOARD)
    inp.union.ki = _KEYBDINPUT(
        wVk=vk,
        wScan=0,
        dwFlags=_KEYEVENTF_KEYUP if key_up else 0,
        time=0,
        dwExtraInfo=None,
    )
    return inp


def _make_unicode_input(code_unit: int, key_up: bool = False) -> _INPUT:
    inp = _INPUT(type=_INPUT_KEYBOARD)
    flags = _KEYEVENTF_UNICODE | (_KEYEVENTF_KEYUP if key_up else 0)
    inp.union.ki = _KEYBDINPUT(
        wVk=0,
        wScan=code_unit,
        dwFlags=flags,
        time=0,
        dwExtraInfo=None,
    )
    return inp


def _make_mouse_input(flags: int, mouse_data: int = 0) -> _INPUT:
    inp = _INPUT(type=_INPUT_MOUSE)
    inp.union.mi = _MOUSEINPUT(
        dx=0,
        dy=0,
        mouseData=ctypes.c_ulong(mouse_data & 0xFFFFFFFF).value,
        dwFlags=flags,
        time=0,
        dwExtraInfo=None,
    )
    return inp


_GLOBAL_HOTKEYS = frozenset({"WIN+D", "WIN+SHIFT+S", "ALT+TAB", "WIN+TAB", "CTRL+ALT+DELETE"})


def _move_cursor(x: int, y: int) -> None:
    if sys.platform != "win32":
        return
    user32 = ctypes.WinDLL("user32", use_last_error=True)
    user32.SetCursorPos.argtypes = [ctypes.c_int, ctypes.c_int]
    user32.SetCursorPos.restype = ctypes.c_int
    user32.SetCursorPos(int(x), int(y))


def _focus_target_behind_aira() -> tuple[str, tuple[int, int] | None]:
    target = find_target_window("")
    if target is None:
        return ("", None)
    hwnd, title = target
    center = focus_window_hwnd(hwnd)
    return (title, center)


def _virtual_screen_bounds() -> tuple[int, int, int, int]:
    """Return (left, top, width, height) of the virtual desktop across all monitors."""
    if sys.platform != "win32":
        return (0, 0, 1920, 1080)
    user32 = ctypes.WinDLL("user32", use_last_error=True)
    user32.GetSystemMetrics.argtypes = [ctypes.c_int]
    user32.GetSystemMetrics.restype = ctypes.c_int
    left = int(user32.GetSystemMetrics(76))   # SM_XVIRTUALSCREEN
    top = int(user32.GetSystemMetrics(77))    # SM_YVIRTUALSCREEN
    width = int(user32.GetSystemMetrics(78))  # SM_CXVIRTUALSCREEN
    height = int(user32.GetSystemMetrics(79)) # SM_CYVIRTUALSCREEN
    if width <= 0 or height <= 0:
        return (0, 0, max(1, int(user32.GetSystemMetrics(0))), max(1, int(user32.GetSystemMetrics(1))))
    return (left, top, width, height)


def _mouse_click_events(btn: str) -> list[_INPUT]:
    if btn == "right":
        return [_make_mouse_input(_MOUSEEVENTF_RIGHTDOWN), _make_mouse_input(_MOUSEEVENTF_RIGHTUP)]
    if btn == "double":
        return [
            _make_mouse_input(_MOUSEEVENTF_LEFTDOWN),
            _make_mouse_input(_MOUSEEVENTF_LEFTUP),
            _make_mouse_input(_MOUSEEVENTF_LEFTDOWN),
            _make_mouse_input(_MOUSEEVENTF_LEFTUP),
        ]
    return [_make_mouse_input(_MOUSEEVENTF_LEFTDOWN), _make_mouse_input(_MOUSEEVENTF_LEFTUP)]


def _text_to_key_events(clean: str) -> list[_INPUT]:
    events: list[_INPUT] = []
    for ch in clean:
        if ch == "\n":
            events.append(_make_vk_input(0x0D, key_up=False))
            events.append(_make_vk_input(0x0D, key_up=True))
        elif ch == "\t":
            events.append(_make_vk_input(0x09, key_up=False))
            events.append(_make_vk_input(0x09, key_up=True))
        else:
            raw_u16 = ch.encode("utf-16-le")
            for idx in range(0, len(raw_u16), 2):
                unit = int.from_bytes(raw_u16[idx:idx + 2], "little")
                events.append(_make_unicode_input(unit, key_up=False))
                events.append(_make_unicode_input(unit, key_up=True))
    return events


def send_hotkey(keys: str, *, api: Any | None = None) -> dict[str, str]:
    """Validate and press a bounded keyboard shortcut via SendInput."""
    resolved = parse_hotkey_keys(keys)
    label = "+".join(name for name, _vk in resolved).upper()
    if api is not None:
        api.send_hotkey([vk for _name, vk in resolved])
        return {"kind": "hotkey_sent", "keys": label, "message": f"Pressed {label}."}
    target_title = ""
    if label not in _GLOBAL_HOTKEYS:
        target_title, _center = _focus_target_behind_aira()
    events = [_make_vk_input(vk, key_up=False) for _name, vk in resolved]
    events.extend(_make_vk_input(vk, key_up=True) for _name, vk in reversed(resolved))
    _send_win32_inputs(events)
    return {"kind": "hotkey_sent", "keys": label, "target": target_title, "message": f"Pressed {label}."}


def type_text(text: str, *, api: Any | None = None) -> dict[str, str]:
    """Validate and type bounded Unicode text via SendInput (layout-independent)."""
    clean = validate_type_text(text)
    if api is not None:
        api.type_text(clean)
        return {"kind": "text_typed", "length": str(len(clean)), "message": "Typed."}
    target_title, _center = _focus_target_behind_aira()
    _send_win32_inputs(_text_to_key_events(clean))
    return {"kind": "text_typed", "length": str(len(clean)), "target": target_title, "message": "Typed."}


def scroll_wheel(direction: str = "down", clicks: int = 3, *, api: Any | None = None) -> dict[str, str]:
    """Scroll the mouse wheel up or down by 1..10 notches inside the active target window."""
    dir_clean = direction.strip().casefold()
    if dir_clean not in _ALLOWED_DIRECTIONS:
        raise ValueError("Scroll direction must be 'up' or 'down'.")
    clamped = max(1, min(10, int(clicks)))
    step_delta = _WHEEL_DELTA if dir_clean == "up" else -_WHEEL_DELTA
    if api is not None:
        api.scroll(dir_clean, clamped)
        return {"kind": "scrolled", "direction": dir_clean, "clicks": str(clamped), "message": f"Scrolled {dir_clean}."}
    target_title, center = _focus_target_behind_aira()
    if center is not None:
        _move_cursor(center[0], center[1])
        time.sleep(0.03)
    for idx in range(clamped):
        _send_win32_inputs([_make_mouse_input(_MOUSEEVENTF_WHEEL, mouse_data=step_delta)])
        if idx + 1 < clamped:
            time.sleep(0.02)
    return {
        "kind": "scrolled",
        "direction": dir_clean,
        "clicks": str(clamped),
        "target": target_title,
        "message": f"Scrolled {dir_clean}.",
    }


def mouse_click(button: str = "left", *, api: Any | None = None) -> dict[str, str]:
    """Click the mouse at the current cursor position."""
    btn = button.strip().casefold()
    if btn not in _ALLOWED_BUTTONS:
        raise ValueError("Mouse button must be 'left', 'right', or 'double'.")
    if api is not None:
        api.click(btn)
        return {"kind": "clicked", "button": btn, "message": "Clicked."}
    _send_win32_inputs(_mouse_click_events(btn))
    return {"kind": "clicked", "button": btn, "message": "Clicked."}


def click_at(
    x: int,
    y: int,
    button: str = "left",
    *,
    focus_hwnd: int | None = None,
    bounds: tuple[int, int, int, int] | None = None,
    api: Any | None = None,
) -> dict[str, str]:
    """Move cursor to validated screen coordinates (x, y) and click."""
    btn = button.strip().casefold()
    if btn not in _ALLOWED_BUTTONS:
        raise ValueError("Mouse button must be 'left', 'right', or 'double'.")
    px, py = int(x), int(y)
    left, top, width, height = bounds if bounds is not None else _virtual_screen_bounds()
    if not (left <= px < left + width and top <= py < top + height):
        raise ValueError(f"Click coordinates ({px}, {py}) are outside screen bounds.")
    if api is not None:
        api.click_at(px, py, btn)
        return {"kind": "clicked", "button": btn, "x": str(px), "y": str(py), "message": "Clicked."}
    if focus_hwnd:
        focus_window_hwnd(focus_hwnd)
    _move_cursor(px, py)
    time.sleep(0.04)
    _send_win32_inputs(_mouse_click_events(btn))
    return {"kind": "clicked", "button": btn, "x": str(px), "y": str(py), "message": "Clicked."}


def click_and_type(
    x: int,
    y: int,
    text: str,
    press_enter: bool = False,
    *,
    button: str = "left",
    focus_hwnd: int | None = None,
    bounds: tuple[int, int, int, int] | None = None,
    api: Any | None = None,
) -> dict[str, str]:
    """Click a validated coordinate (x, y), wait briefly for focus, and type bounded text."""
    clean = validate_type_text(text)
    click_at(x, y, button=button, focus_hwnd=focus_hwnd, bounds=bounds, api=api)
    if api is not None:
        api.type_text(clean)
        if press_enter:
            api.send_hotkey([0x0D])
        return {"kind": "clicked_and_typed", "x": str(int(x)), "y": str(int(y)), "length": str(len(clean)), "message": "Done."}
    time.sleep(0.06)
    events = _text_to_key_events(clean)
    if press_enter:
        events.append(_make_vk_input(0x0D, key_up=False))
        events.append(_make_vk_input(0x0D, key_up=True))
    _send_win32_inputs(events)
    return {"kind": "clicked_and_typed", "x": str(int(x)), "y": str(int(y)), "length": str(len(clean)), "message": "Done."}
