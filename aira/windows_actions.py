from __future__ import annotations

import ctypes
import os
import re
import subprocess
import sys
import time
from collections.abc import Mapping
from pathlib import Path
from typing import Any

from .agent.registry import Risk
from .tools import within_roots

WINDOWS_ACTIONS: dict[str, dict[str, Any]] = {
    "open_settings": {"risk": Risk.R0, "description": "Open Windows Settings.", "verification": "launch_requested"},
    "volume_up": {"risk": Risk.R0, "description": "Raise system volume by one step.", "verification": "media_key_sent"},
    "volume_down": {"risk": Risk.R0, "description": "Lower system volume by one step.", "verification": "media_key_sent"},
    "volume_mute": {"risk": Risk.R0, "description": "Toggle system volume mute.", "verification": "media_key_sent"},
    "media_play_pause": {"risk": Risk.R0, "description": "Toggle media play/pause.", "verification": "media_key_sent"},
    "lock": {"risk": Risk.R3, "description": "Lock the current Windows session.", "verification": "windows_api_accepted"},
    "sleep": {"risk": Risk.R3, "description": "Put the computer to sleep.", "verification": "windows_api_accepted"},
    "restart": {"risk": Risk.R3, "description": "Restart Windows.", "verification": "windows_api_accepted"},
    "shutdown": {"risk": Risk.R3, "description": "Shut down Windows.", "verification": "windows_api_accepted"},
}

_MEDIA_KEYS = {"volume_up": 0xAF, "volume_down": 0xAE, "volume_mute": 0xAD, "media_play_pause": 0xB3}


class _LUID(ctypes.Structure):
    _fields_ = [("LowPart", ctypes.c_uint32), ("HighPart", ctypes.c_int32)]


class _LUID_AND_ATTRIBUTES(ctypes.Structure):
    _fields_ = [("Luid", _LUID), ("Attributes", ctypes.c_uint32)]


class _TOKEN_PRIVILEGES(ctypes.Structure):
    _fields_ = [("PrivilegeCount", ctypes.c_uint32), ("Privileges", _LUID_AND_ATTRIBUTES * 1)]


def _enable_shutdown_privilege() -> None:
    """Enable SE_SHUTDOWN_NAME on the current process token before ExitWindowsEx."""
    if sys.platform != "win32":
        return
    kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
    advapi32 = ctypes.WinDLL("advapi32", use_last_error=True)
    kernel32.GetCurrentProcess.restype = ctypes.c_void_p
    kernel32.CloseHandle.argtypes = [ctypes.c_void_p]
    kernel32.CloseHandle.restype = ctypes.c_int
    advapi32.OpenProcessToken.argtypes = [ctypes.c_void_p, ctypes.c_uint32, ctypes.POINTER(ctypes.c_void_p)]
    advapi32.OpenProcessToken.restype = ctypes.c_int
    advapi32.LookupPrivilegeValueW.argtypes = [ctypes.c_wchar_p, ctypes.c_wchar_p, ctypes.POINTER(_LUID)]
    advapi32.LookupPrivilegeValueW.restype = ctypes.c_int
    advapi32.AdjustTokenPrivileges.argtypes = [
        ctypes.c_void_p, ctypes.c_int, ctypes.POINTER(_TOKEN_PRIVILEGES),
        ctypes.c_uint32, ctypes.c_void_p, ctypes.c_void_p,
    ]
    advapi32.AdjustTokenPrivileges.restype = ctypes.c_int

    token = ctypes.c_void_p()
    TOKEN_ADJUST_PRIVILEGES = 0x0020
    TOKEN_QUERY = 0x0008
    SE_PRIVILEGE_ENABLED = 0x00000002
    if not advapi32.OpenProcessToken(kernel32.GetCurrentProcess(), TOKEN_ADJUST_PRIVILEGES | TOKEN_QUERY, ctypes.byref(token)):
        raise OSError("Windows denied access to the process token for shutdown privileges.")
    try:
        luid = _LUID()
        if not advapi32.LookupPrivilegeValueW(None, "SeShutdownPrivilege", ctypes.byref(luid)):
            raise OSError("Could not look up SeShutdownPrivilege.")
        tp = _TOKEN_PRIVILEGES()
        tp.PrivilegeCount = 1
        tp.Privileges[0].Luid = luid
        tp.Privileges[0].Attributes = SE_PRIVILEGE_ENABLED
        if not advapi32.AdjustTokenPrivileges(token, False, ctypes.byref(tp), 0, None, None):
            raise OSError("Windows rejected SeShutdownPrivilege elevation.")
        if ctypes.get_last_error() == 1300:  # ERROR_NOT_ALL_ASSIGNED
            raise OSError("Current user does not hold SeShutdownPrivilege.")
    finally:
        kernel32.CloseHandle(token)


def perform_windows_action(action: str, *, api: Any | None = None) -> Mapping[str, str]:
    """Perform one fixed Windows operation. No command line or model text is executed."""
    if action not in WINDOWS_ACTIONS:
        raise ValueError("Windows action is not allowlisted.")
    if sys.platform != "win32" and api is None:
        raise OSError("Windows controls are available only on Windows.")

    if action == "open_settings":
        if api is not None:
            api.open_settings()
        else:
            os.startfile("ms-settings:")  # type: ignore[attr-defined]
        return {"message": "Windows Settings opened."}

    if api is None:
        user32 = ctypes.WinDLL("user32", use_last_error=True)
        user32.keybd_event.argtypes = [ctypes.c_ubyte, ctypes.c_ubyte, ctypes.c_uint32, ctypes.c_void_p]
        user32.LockWorkStation.restype = ctypes.c_int
        user32.ExitWindowsEx.argtypes = [ctypes.c_uint32, ctypes.c_uint32]
        user32.ExitWindowsEx.restype = ctypes.c_int
        native: Any = user32
    else:
        native = api

    if action in _MEDIA_KEYS:
        key = _MEDIA_KEYS[action]
        native.keybd_event(key, 0, 0, 0)
        native.keybd_event(key, 0, 2, 0)
        return {"message": {
            "volume_up": "Volume raised.", "volume_down": "Volume lowered.",
            "volume_mute": "Mute toggled.", "media_play_pause": "Media play/pause toggled.",
        }[action]}

    if action == "lock":
        if not native.LockWorkStation():
            raise OSError("Windows could not lock the session.")
        return {"message": "Windows session locked."}
    if action == "sleep":
        if api is None:
            power: Any = ctypes.WinDLL("powrprof", use_last_error=True)
            power.SetSuspendState.argtypes = [ctypes.c_ubyte, ctypes.c_ubyte, ctypes.c_ubyte]
            power.SetSuspendState.restype = ctypes.c_ubyte
        else:
            power = api
        if not power.SetSuspendState(False, False, False):
            raise OSError("Windows could not enter sleep. Check power policy and device support.")
        return {"message": "Sleep request accepted by Windows."}
    if api is None:
        _enable_shutdown_privilege()
    flags = 0x00000008 if action == "shutdown" else 0x00000002
    planned = 0x80000000
    if not native.ExitWindowsEx(flags, planned):
        raise OSError("Windows rejected the power request. Check user permissions and active applications.")
    return {"message": "Shutdown request accepted by Windows." if action == "shutdown" else "Restart request accepted by Windows."}


def _is_fixed_local_drive(target: Path) -> bool:
    """Return True only when target resides on a local fixed NTFS/FAT drive that supports Recycle Bin."""
    drive = target.drive
    if not drive or drive.startswith("\\\\"):
        return False
    if sys.platform != "win32":
        return True
    try:
        kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
        kernel32.GetDriveTypeW.argtypes = [ctypes.c_wchar_p]
        kernel32.GetDriveTypeW.restype = ctypes.c_uint
        # DRIVE_FIXED == 3; refuse removable (2), remote/SMB (4), CDROM (5), RAMDISK (6)
        return int(kernel32.GetDriveTypeW(drive.rstrip("\\") + "\\")) == 3
    except OSError:
        return False


def recycle_file(path: Path, roots: list[str], *, shell: Any | None = None) -> dict[str, str]:
    """Move a single approved regular file into the Windows Recycle Bin (fail-closed)."""
    original = path.expanduser()
    if original.is_symlink():
        raise PermissionError("Symbolic links cannot be deleted by AIRA.")
    target = original.resolve(strict=True)
    if not within_roots(target, roots):
        raise PermissionError("The file is outside AIRA's approved folders.")
    if not target.is_file():
        raise ValueError("Only one regular file can be sent to the Recycle Bin.")
    if sys.platform != "win32" and shell is None:
        raise OSError("Recycle Bin deletion is available only on Windows.")
    raw_target = str(target).removeprefix("\\\\?\\")
    if shell is None and (not _is_fixed_local_drive(Path(raw_target)) or len(raw_target) >= 260):
        raise PermissionError(
            "Recycle Bin deletion is refused for network/removable drives or paths >= 260 characters to prevent permanent deletion."
        )
    if shell is None:
        api = ctypes.WinDLL("shell32", use_last_error=True)
        api.SHFileOperationW.argtypes = [ctypes.POINTER(_SHFILEOPSTRUCTW)]
        api.SHFileOperationW.restype = ctypes.c_int
    else:
        api = shell
    operation = _SHFILEOPSTRUCTW()
    operation.hwnd = None
    operation.wFunc = 3  # FO_DELETE
    operation.pFrom = raw_target + "\0\0"
    operation.pTo = None
    # FOF_ALLOWUNDO | FOF_NOCONFIRMATION | FOF_NOERRORUI | FOF_WANTNUKEWARNING (0x4000)
    operation.fFlags = 0x0040 | 0x0010 | 0x0400 | 0x4000
    operation.fAnyOperationsAborted = False
    operation.hNameMappings = None
    operation.lpszProgressTitle = None
    result = api.SHFileOperationW(ctypes.byref(operation))
    if result != 0 or operation.fAnyOperationsAborted:
        raise OSError(f"Windows could not move the file to the Recycle Bin (code {result}).")
    return {"message": f"Sent {target.name} to the Windows Recycle Bin.", "path": str(target)}


class _SHFILEOPSTRUCTW(ctypes.Structure):
    if ctypes.sizeof(ctypes.c_void_p) == 4:
        _pack_ = 1
    _fields_ = [
        ("hwnd", ctypes.c_void_p), ("wFunc", ctypes.c_uint), ("pFrom", ctypes.c_wchar_p),
        ("pTo", ctypes.c_wchar_p), ("fFlags", ctypes.c_ushort),
        ("fAnyOperationsAborted", ctypes.c_int), ("hNameMappings", ctypes.c_void_p),
        ("lpszProgressTitle", ctypes.c_wchar_p),
    ]


_PROTECTED_PROCESSES = frozenset({
    "explorer.exe",
    "csrss.exe",
    "winlogon.exe",
    "lsass.exe",
    "svchost.exe",
    "dwm.exe",
    "services.exe",
    "system",
    "smss.exe",
    "wininit.exe",
})

_FRIENDLY_APP_IMAGES: dict[str, str] = {
    "chrome": "chrome.exe",
    "google chrome": "chrome.exe",
    "browser": "chrome.exe",
    "the browser": "chrome.exe",
    "edge": "msedge.exe",
    "microsoft edge": "msedge.exe",
    "firefox": "firefox.exe",
    "notepad": "notepad.exe",
    "vlc": "vlc.exe",
    "vlc media player": "vlc.exe",
    "vscode": "Code.exe",
    "vs code": "Code.exe",
    "code": "Code.exe",
    "calculator": "CalculatorApp.exe",
    "calc": "CalculatorApp.exe",
    "paint": "mspaint.exe",
    "wordpad": "wordpad.exe",
    "spotify": "Spotify.exe",
    "discord": "Discord.exe",
    "explorer": "explorer.exe",
    "file explorer": "explorer.exe",
}


def resolve_close_image(app_name: str) -> str:
    """Resolve a user-friendly app name to a non-protected Windows image filename."""
    clean = app_name.strip().strip('"\'').strip(" .?!")
    for prefix in ("the ", "my ", "app ", "application "):
        if clean.casefold().startswith(prefix):
            clean = clean[len(prefix):].strip()
    low = clean.casefold()
    if not low:
        raise ValueError("Specify which application to close.")
    image = _FRIENDLY_APP_IMAGES.get(low)
    if image is None:
        candidate = clean if low.endswith(".exe") else f"{clean}.exe"
        if not all(ch.isalnum() or ch in "._- " for ch in candidate):
            raise ValueError(f"Unsupported application name: {app_name!r}.")
        image = candidate
    if image.casefold() in _PROTECTED_PROCESSES:
        raise PermissionError(f"Refusing to close protected Windows system process '{image}'.")
    return image


def close_application(app_name: str, *, runner: Any = subprocess.run) -> dict[str, str]:
    """Send a graceful WM_CLOSE request (taskkill /IM, no /F) to a non-protected app."""
    image = resolve_close_image(app_name)
    if sys.platform != "win32" and runner is subprocess.run:
        raise OSError("Closing Windows applications is available only on Windows.")
    result = runner(
        ["taskkill", "/IM", image],
        capture_output=True,
        text=True,
        timeout=10,
        check=False,
        shell=False,
        creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
    )
    if result.returncode == 0:
        return {"kind": "app_closed", "image": image, "message": f"Sent a close request to {image}."}
    stderr = (result.stderr or result.stdout or "").strip()
    if "not found" in stderr.casefold():
        return {"kind": "not_running", "image": image, "message": f"{image} is not currently running."}
    raise OSError(f"Could not close {image}: {stderr or f'exit code {result.returncode}'}")


_IGNORED_WINDOW_TITLES = frozenset({
    "aira",
    "program manager",
    "default ime",
    "msctfime ui",
    "windows input experience",
})


def _window_title(user32: Any, hwnd: int) -> str:
    length = user32.GetWindowTextLengthW(hwnd)
    if length <= 0:
        return ""
    buf = ctypes.create_unicode_buffer(length + 1)
    user32.GetWindowTextW(hwnd, buf, length + 1)
    return buf.value.strip()


def _window_pid(user32: Any, hwnd: int) -> int:
    pid = ctypes.c_ulong(0)
    user32.GetWindowThreadProcessId(hwnd, ctypes.byref(pid))
    return int(pid.value)


def find_target_window(app_query: str = "") -> tuple[int, str] | None:
    """Return (hwnd, title) of the matching or topmost visible non-AIRA user window."""
    if sys.platform != "win32":
        return None
    user32 = ctypes.WinDLL("user32", use_last_error=True)
    user32.GetForegroundWindow.restype = ctypes.c_void_p
    user32.GetWindowTextLengthW.argtypes = [ctypes.c_void_p]
    user32.GetWindowTextLengthW.restype = ctypes.c_int
    user32.GetWindowTextW.argtypes = [ctypes.c_void_p, ctypes.c_wchar_p, ctypes.c_int]
    user32.GetWindowTextW.restype = ctypes.c_int
    user32.GetWindowThreadProcessId.argtypes = [ctypes.c_void_p, ctypes.POINTER(ctypes.c_ulong)]
    user32.GetWindowThreadProcessId.restype = ctypes.c_ulong
    user32.IsWindowVisible.argtypes = [ctypes.c_void_p]
    user32.IsWindowVisible.restype = ctypes.c_int

    own_pid = os.getpid()
    needle = app_query.strip().casefold()

    if not needle:
        hwnd = user32.GetForegroundWindow()
        if hwnd:
            title = _window_title(user32, hwnd)
            pid = _window_pid(user32, hwnd)
            if title and pid != own_pid and title.casefold() not in _IGNORED_WINDOW_TITLES:
                return (int(hwnd), title)

    found: list[tuple[int, str]] = []
    enum_proc_type = ctypes.WINFUNCTYPE(ctypes.c_int, ctypes.c_void_p, ctypes.c_void_p)
    user32.EnumWindows.argtypes = [enum_proc_type, ctypes.c_void_p]
    user32.EnumWindows.restype = ctypes.c_int

    def _callback(win_hwnd: int, _lparam: int) -> int:
        if not user32.IsWindowVisible(win_hwnd):
            return 1
        win_pid = _window_pid(user32, win_hwnd)
        if win_pid == own_pid:
            return 1
        win_title = _window_title(user32, win_hwnd)
        if not win_title or win_title.casefold() in _IGNORED_WINDOW_TITLES:
            return 1
        if needle and needle not in win_title.casefold():
            return 1
        found.append((int(win_hwnd), win_title))
        return 0

    user32.EnumWindows(enum_proc_type(_callback), None)
    return found[0] if found else None


class _RECT(ctypes.Structure):
    _fields_ = [
        ("left", ctypes.c_long),
        ("top", ctypes.c_long),
        ("right", ctypes.c_long),
        ("bottom", ctypes.c_long),
    ]


def focus_window_hwnd(hwnd: int) -> tuple[int, int] | None:
    """Restore/focus hwnd cleanly and return its (center_x, center_y) viewport point."""
    if sys.platform != "win32" or not hwnd:
        return None
    user32 = ctypes.WinDLL("user32", use_last_error=True)
    kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
    user32.IsIconic.argtypes = [ctypes.c_void_p]
    user32.IsIconic.restype = ctypes.c_int
    user32.ShowWindow.argtypes = [ctypes.c_void_p, ctypes.c_int]
    user32.ShowWindow.restype = ctypes.c_int
    user32.GetForegroundWindow.restype = ctypes.c_void_p
    user32.GetWindowThreadProcessId.argtypes = [ctypes.c_void_p, ctypes.POINTER(ctypes.c_ulong)]
    user32.GetWindowThreadProcessId.restype = ctypes.c_ulong
    user32.AttachThreadInput.argtypes = [ctypes.c_ulong, ctypes.c_ulong, ctypes.c_int]
    user32.AttachThreadInput.restype = ctypes.c_int
    user32.SetForegroundWindow.argtypes = [ctypes.c_void_p]
    user32.SetForegroundWindow.restype = ctypes.c_int
    user32.BringWindowToTop.argtypes = [ctypes.c_void_p]
    user32.BringWindowToTop.restype = ctypes.c_int
    user32.GetWindowRect.argtypes = [ctypes.c_void_p, ctypes.POINTER(_RECT)]
    user32.GetWindowRect.restype = ctypes.c_int
    kernel32.GetCurrentThreadId.restype = ctypes.c_ulong

    target = ctypes.c_void_p(hwnd)
    if user32.IsIconic(target):
        user32.ShowWindow(target, 9)  # SW_RESTORE

    fg_hwnd = user32.GetForegroundWindow()
    cur_tid = kernel32.GetCurrentThreadId()
    fg_tid = user32.GetWindowThreadProcessId(fg_hwnd, None) if fg_hwnd else 0
    attached = False
    try:
        if fg_tid and fg_tid != cur_tid:
            attached = bool(user32.AttachThreadInput(cur_tid, fg_tid, 1))
        user32.BringWindowToTop(target)
        user32.SetForegroundWindow(target)
    except OSError:
        pass
    finally:
        if attached:
            user32.AttachThreadInput(cur_tid, fg_tid, 0)

    time.sleep(0.06)
    rect = _RECT()
    if user32.GetWindowRect(target, ctypes.byref(rect)):
        width = rect.right - rect.left
        height = rect.bottom - rect.top
        if width > 40 and height > 40:
            return (rect.left + width // 2, rect.top + height // 2)
    return None


def focus_application(app_query: str = "") -> dict[str, str]:
    """Focus an open user window matching app_query (or the topmost non-AIRA window)."""
    match = find_target_window(app_query)
    if match is None:
        return {
            "kind": "not_found",
            "title": "",
            "message": f"I couldn't find an open window matching '{app_query}'." if app_query else "No other open window was found.",
        }
    hwnd, title = match
    focus_window_hwnd(hwnd)
    return {
        "kind": "window_focused",
        "title": title,
        "message": f"Switched to {title}.",
    }


_UNREAD_BADGE_RE = re.compile(r"^\s*(?:\(\d+\+?\)|\[\d+\+?])\s*")
_BROWSER_SUFFIXES: tuple[tuple[str, str], ...] = (
    (" - Google Chrome", " on Google Chrome"),
    (" - Microsoft\u200b Edge", " on Microsoft Edge"),
    (" - Microsoft Edge", " on Microsoft Edge"),
    (" - Mozilla Firefox", " on Firefox"),
    (" - Brave", " on Brave"),
    (" - Opera", " on Opera"),
)


def clean_window_title(title: str) -> str:
    """Strip unread notification counts like '(293) ' and normalize browser suffixes for speech."""
    raw = title.strip()
    if not raw:
        return ""
    cleaned = _UNREAD_BADGE_RE.sub("", raw).strip()
    for suffix, replacement in _BROWSER_SUFFIXES:
        if cleaned.endswith(suffix) and len(cleaned) > len(suffix):
            cleaned = cleaned[: -len(suffix)].rstrip() + replacement
            break
    return cleaned or raw


def get_window_rect(hwnd: int) -> tuple[int, int, int, int] | None:
    """Return (left, top, width, height) in physical pixels, or None if unavailable/too small."""
    if sys.platform != "win32" or not hwnd:
        return None
    user32 = ctypes.WinDLL("user32", use_last_error=True)
    user32.GetWindowRect.argtypes = [ctypes.c_void_p, ctypes.POINTER(_RECT)]
    user32.GetWindowRect.restype = ctypes.c_int
    rect = _RECT()
    if not user32.GetWindowRect(ctypes.c_void_p(hwnd), ctypes.byref(rect)):
        return None
    width = int(rect.right - rect.left)
    height = int(rect.bottom - rect.top)
    if width < 40 or height < 40:
        return None
    return (int(rect.left), int(rect.top), width, height)


def get_active_window_title(*, clean: bool = True, api: Any | None = None) -> str:
    """Return the title of the active user window behind AIRA using Win32 (read-only)."""
    if api is not None:
        raw = str(api.get_active_window_title()).strip()
        return clean_window_title(raw) if clean else raw
    match = find_target_window("")
    if match is None:
        return ""
    return clean_window_title(match[1]) if clean else match[1]


def list_open_windows(limit: int = 12) -> list[str]:
    """Return cleaned titles of visible non-AIRA user windows in Z-order (read-only)."""
    if sys.platform != "win32" or limit <= 0:
        return []
    user32 = ctypes.WinDLL("user32", use_last_error=True)
    user32.GetWindowTextLengthW.argtypes = [ctypes.c_void_p]
    user32.GetWindowTextLengthW.restype = ctypes.c_int
    user32.GetWindowTextW.argtypes = [ctypes.c_void_p, ctypes.c_wchar_p, ctypes.c_int]
    user32.GetWindowTextW.restype = ctypes.c_int
    user32.GetWindowThreadProcessId.argtypes = [ctypes.c_void_p, ctypes.POINTER(ctypes.c_ulong)]
    user32.GetWindowThreadProcessId.restype = ctypes.c_ulong
    user32.IsWindowVisible.argtypes = [ctypes.c_void_p]
    user32.IsWindowVisible.restype = ctypes.c_int
    own_pid = os.getpid()
    seen: set[str] = set()
    titles: list[str] = []
    enum_proc_type = ctypes.WINFUNCTYPE(ctypes.c_int, ctypes.c_void_p, ctypes.c_void_p)
    user32.EnumWindows.argtypes = [enum_proc_type, ctypes.c_void_p]
    user32.EnumWindows.restype = ctypes.c_int

    def _callback(win_hwnd: int, _lparam: int) -> int:
        if not user32.IsWindowVisible(win_hwnd):
            return 1
        if _window_pid(user32, win_hwnd) == own_pid:
            return 1
        raw_title = _window_title(user32, win_hwnd)
        if not raw_title or raw_title.casefold() in _IGNORED_WINDOW_TITLES:
            return 1
        cleaned = clean_window_title(raw_title)
        key = cleaned.casefold()
        if cleaned and key not in seen:
            seen.add(key)
            titles.append(cleaned)
            if len(titles) >= limit:
                return 0
        return 1

    user32.EnumWindows(enum_proc_type(_callback), None)
    return titles
