from __future__ import annotations

import ctypes
import sys
from pathlib import Path
from typing import Any


def _quote_win_arg(arg: str) -> str:
    if any(ch in arg for ch in (' ', '\t', '&', '^', '%', '"')):
        return '"' + arg.replace('"', '\\"') + '"'
    return arg


def build_startup_command(executable: Path, script: Path, *, packaged: bool = False) -> str:
    # Keep virtualenv symlinks intact (e.g. uv/venv) instead of .resolve() dereferencing to global Python.
    exe_path = executable.expanduser()
    if not exe_path.is_absolute():
        exe_path = Path.cwd() / exe_path
    if packaged:
        arguments = [str(exe_path)]
    else:
        if exe_path.name.casefold() == "python.exe":
            exe_path = exe_path.with_name("pythonw.exe")
        arguments = [str(exe_path), str(script.expanduser().resolve(strict=False))]
    return " ".join(_quote_win_arg(a) for a in arguments)


class SingleInstanceGuard:
    """Named Windows mutex guarding the desktop process lifetime."""

    def __init__(self, *, api: Any | None = None, platform: str | None = None,
                 mutex_name: str = r"Local\AIRA-Personal-Assistant"):
        self.api = api
        self.platform = platform or sys.platform
        self.mutex_name = mutex_name
        self.handle: Any | None = None

    def acquire(self) -> bool:
        if self.platform != "win32":
            return True
        using_win32 = self.api is None
        if using_win32:
            api: Any = ctypes.WinDLL("kernel32", use_last_error=True)
            api.CreateMutexW.argtypes = [ctypes.c_void_p, ctypes.c_int, ctypes.c_wchar_p]
            api.CreateMutexW.restype = ctypes.c_void_p
            api.CloseHandle.argtypes = [ctypes.c_void_p]
            api.CloseHandle.restype = ctypes.c_int
        else:
            api = self.api
        handle = api.CreateMutexW(None, False, self.mutex_name)
        last_error = ctypes.get_last_error() if using_win32 else api.GetLastError()
        if not handle:
            if last_error == 5:  # ERROR_ACCESS_DENIED (elevated instance already holds mutex)
                return False
            raise OSError("Could not create AIRA single-instance mutex.")
        if last_error == getattr(api, "ERROR_ALREADY_EXISTS", 183):
            api.CloseHandle(handle)
            return False
        self.api = api
        self.handle = handle
        return True

    def close(self) -> None:
        if self.handle is not None:
            self.api.CloseHandle(self.handle)
            self.handle = None


class WindowsStartupManager:
    RUN_KEY = r"Software\Microsoft\Windows\CurrentVersion\Run"

    @staticmethod
    def command(executable: Path, script: Path, *, packaged: bool = False) -> str:
        exe_path = executable.expanduser()
        if not exe_path.is_absolute():
            exe_path = Path.cwd() / exe_path
        command = build_startup_command(exe_path, script, packaged=packaged)
        if not packaged and exe_path.name.casefold() == "python.exe":
            windowless = exe_path.with_name("pythonw.exe")
            if not windowless.exists():
                command = " ".join(_quote_win_arg(a) for a in (str(exe_path), str(script.expanduser().resolve(strict=False))))
        return command

    def set_enabled(self, enabled: bool, executable: Path, script: Path, *, packaged: bool = False) -> None:
        if sys.platform != "win32":
            raise OSError("Windows startup registration is available only on Windows.")
        import winreg
        with winreg.CreateKeyEx(winreg.HKEY_CURRENT_USER, self.RUN_KEY, 0, winreg.KEY_SET_VALUE) as key:
            if enabled:
                command = self.command(executable, script, packaged=packaged)
                winreg.SetValueEx(key, "AIRA", 0, winreg.REG_SZ, command)
            else:
                try:
                    winreg.DeleteValue(key, "AIRA")
                except FileNotFoundError:
                    pass
