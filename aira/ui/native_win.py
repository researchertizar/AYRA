from __future__ import annotations

import ctypes
import sys
from collections.abc import Callable

from PySide6.QtCore import QAbstractNativeEventFilter


def apply_native_window_chrome(widget) -> None:
    """Apply Windows 10/11 dark immersive titlebar and rounded corners via DWM (no-op elsewhere)."""
    if sys.platform != "win32":
        return
    try:
        hwnd = int(widget.winId())
        if not hwnd:
            return
        dwmapi = ctypes.WinDLL("dwmapi", use_last_error=True)
        dwmapi.DwmSetWindowAttribute.argtypes = [ctypes.c_void_p, ctypes.c_uint32, ctypes.c_void_p, ctypes.c_uint32]
        dwmapi.DwmSetWindowAttribute.restype = ctypes.c_long
        # DWMWA_USE_IMMERSIVE_DARK_MODE (20)
        dark = ctypes.c_int(1)
        dwmapi.DwmSetWindowAttribute(hwnd, 20, ctypes.byref(dark), ctypes.sizeof(dark))
        # DWMWA_WINDOW_CORNER_PREFERENCE (33) = DWMWCP_ROUND (2)
        round_pref = ctypes.c_int(2)
        dwmapi.DwmSetWindowAttribute(hwnd, 33, ctypes.byref(round_pref), ctypes.sizeof(round_pref))
    except Exception:  # noqa: BLE001 - best-effort OS chrome polish
        return


class _MSG(ctypes.Structure):
    _fields_ = [
        ("hwnd", ctypes.c_void_p),
        ("message", ctypes.c_uint32),
        ("wParam", ctypes.c_size_t),
        ("lParam", ctypes.c_ssize_t),
        ("time", ctypes.c_uint32),
        ("pt_x", ctypes.c_long),
        ("pt_y", ctypes.c_long),
    ]


_HOTKEY_PRESETS: dict[str, tuple[int, int]] = {
    "alt+space": (0x0001 | 0x4000, 0x20),   # MOD_ALT | MOD_NOREPEAT, VK_SPACE
    "ctrl+space": (0x0002 | 0x4000, 0x20),  # MOD_CONTROL | MOD_NOREPEAT, VK_SPACE
    "alt+a": (0x0001 | 0x4000, 0x41),       # MOD_ALT | MOD_NOREPEAT, 'A'
}


class GlobalHotkeyFilter(QAbstractNativeEventFilter):
    """Native Windows global hotkey using user32.RegisterHotKey."""

    WM_HOTKEY = 0x0312
    MOD_ALT = 0x0001
    MOD_NOREPEAT = 0x4000
    VK_SPACE = 0x20

    def __init__(self, callback: Callable[[], None], hotkey_id: int = 0xA12A, hotkey: str = "Alt+Space"):
        super().__init__()
        self._callback = callback
        self._hotkey_id = hotkey_id
        self._hotkey = hotkey
        self._registered = False

    def register(self, hotkey: str | None = None) -> bool:
        if hotkey is not None:
            self._hotkey = hotkey
        if sys.platform != "win32":
            return False
        if self._registered:
            self.unregister()
        spec = _HOTKEY_PRESETS.get(self._hotkey.strip().casefold())
        if spec is None:
            return False
        mods, vk = spec
        try:
            user32 = ctypes.WinDLL("user32", use_last_error=True)
            user32.RegisterHotKey.argtypes = [ctypes.c_void_p, ctypes.c_int, ctypes.c_uint32, ctypes.c_uint32]
            user32.RegisterHotKey.restype = ctypes.c_int
            ok = bool(user32.RegisterHotKey(None, self._hotkey_id, mods, vk))
            self._registered = ok
            return ok
        except Exception:  # noqa: BLE001
            return False

    def unregister(self) -> None:
        if sys.platform != "win32" or not self._registered:
            return
        try:
            user32 = ctypes.WinDLL("user32", use_last_error=True)
            user32.UnregisterHotKey.argtypes = [ctypes.c_void_p, ctypes.c_int]
            user32.UnregisterHotKey.restype = ctypes.c_int
            user32.UnregisterHotKey(None, self._hotkey_id)
        except OSError:
            pass
        finally:
            self._registered = False

    def nativeEventFilter(self, event_type, message):
        if sys.platform == "win32" and event_type in (b"windows_generic_MSG", b"windows_dispatcher_MSG"):
            try:
                msg = _MSG.from_address(int(message))
                if msg.message == self.WM_HOTKEY and msg.wParam == self._hotkey_id:
                    self._callback()
                    return True, 0
            except Exception:  # noqa: BLE001
                return False, 0
        return False, 0
