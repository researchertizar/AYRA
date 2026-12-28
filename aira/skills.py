from __future__ import annotations

import ctypes
import re
import shutil
import sys
import threading
import time
import uuid
from collections.abc import Callable
from dataclasses import dataclass
from pathlib import Path


@dataclass(frozen=True)
class SystemVitals:
    ram_total_gb: float | None
    ram_used_gb: float | None
    ram_avail_gb: float | None
    ram_percent: int | None
    battery_percent: int | None
    ac_plugged: bool | None
    disk_free_gb: float | None
    disk_total_gb: float | None
    cpu_percent: int | None

    def summary(self) -> str:
        parts: list[str] = []
        if self.cpu_percent is not None:
            parts.append(f"CPU {self.cpu_percent}%")
        if self.ram_percent is not None and self.ram_avail_gb is not None:
            parts.append(f"RAM {self.ram_percent}% used ({self.ram_avail_gb:.1f} GB free)")
        if self.battery_percent is not None:
            plug = "plugged in" if self.ac_plugged else "on battery"
            parts.append(f"Battery {self.battery_percent}% ({plug})")
        if self.disk_free_gb is not None and self.disk_total_gb is not None:
            parts.append(f"Drive {self.disk_free_gb:.0f} GB free of {self.disk_total_gb:.0f} GB")
        return " · ".join(parts) if parts else "System telemetry is unavailable on this platform."


_last_cpu_times: tuple[int, int, int] | None = None
_last_cpu_percent: int | None = None
_last_cpu_sample_at: float = 0.0
_cpu_lock = threading.Lock()


def _sample_cpu_percent() -> int | None:
    """Non-blocking delta CPU usage via Win32 GetSystemTimes (zero external deps)."""
    global _last_cpu_times, _last_cpu_percent, _last_cpu_sample_at
    if sys.platform != "win32":
        return None
    now = time.monotonic()
    with _cpu_lock:
        if _last_cpu_percent is not None and (now - _last_cpu_sample_at) < 0.8:
            return _last_cpu_percent

    class _FILETIME(ctypes.Structure):
        _fields_ = [("dwLowDateTime", ctypes.c_uint32), ("dwHighDateTime", ctypes.c_uint32)]

    idle, kernel, user = _FILETIME(), _FILETIME(), _FILETIME()
    kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
    kernel32.GetSystemTimes.argtypes = [
        ctypes.POINTER(_FILETIME), ctypes.POINTER(_FILETIME), ctypes.POINTER(_FILETIME),
    ]
    kernel32.GetSystemTimes.restype = ctypes.c_int
    if not kernel32.GetSystemTimes(ctypes.byref(idle), ctypes.byref(kernel), ctypes.byref(user)):
        return None
    i_val = (idle.dwHighDateTime << 32) | idle.dwLowDateTime
    k_val = (kernel.dwHighDateTime << 32) | kernel.dwLowDateTime
    u_val = (user.dwHighDateTime << 32) | user.dwLowDateTime
    with _cpu_lock:
        prev = _last_cpu_times
        _last_cpu_times = (i_val, k_val, u_val)
        _last_cpu_sample_at = now
        if prev is None:
            return None
        d_idle = i_val - prev[0]
        d_total = (k_val - prev[1]) + (u_val - prev[2])
        if d_total <= 0:
            return _last_cpu_percent if _last_cpu_percent is not None else 0
        busy = max(0.0, min(100.0, (1.0 - d_idle / d_total) * 100.0))
        _last_cpu_percent = round(busy)
        return _last_cpu_percent


def get_system_vitals(drive_path: Path | None = None) -> SystemVitals:
    """Read local RAM, battery, CPU, and disk vitals with zero external dependencies."""
    ram_total_gb = ram_used_gb = ram_avail_gb = None
    ram_percent = None
    battery_percent = None
    ac_plugged = None
    cpu_percent = _sample_cpu_percent()

    if sys.platform == "win32":
        class _MemoryStatus(ctypes.Structure):
            _fields_ = [
                ("dwLength", ctypes.c_ulong), ("dwMemoryLoad", ctypes.c_ulong),
                ("ullTotalPhys", ctypes.c_ulonglong), ("ullAvailPhys", ctypes.c_ulonglong),
                ("ullTotalPageFile", ctypes.c_ulonglong), ("ullAvailPageFile", ctypes.c_ulonglong),
                ("ullTotalVirtual", ctypes.c_ulonglong), ("ullAvailVirtual", ctypes.c_ulonglong),
                ("ullAvailExtendedVirtual", ctypes.c_ulonglong),
            ]

        class _PowerStatus(ctypes.Structure):
            _fields_ = [
                ("ACLineStatus", ctypes.c_ubyte),
                ("BatteryFlag", ctypes.c_ubyte),
                ("BatteryLifePercent", ctypes.c_ubyte),
                ("SystemStatusFlag", ctypes.c_ubyte),
                ("BatteryLifeTime", ctypes.c_ulong),
                ("BatteryFullLifeTime", ctypes.c_ulong),
            ]

        kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
        mem = _MemoryStatus()
        mem.dwLength = ctypes.sizeof(mem)
        kernel32.GlobalMemoryStatusEx.argtypes = [ctypes.POINTER(_MemoryStatus)]
        kernel32.GlobalMemoryStatusEx.restype = ctypes.c_int
        if kernel32.GlobalMemoryStatusEx(ctypes.byref(mem)):
            gb = 1024.0 ** 3
            ram_total_gb = mem.ullTotalPhys / gb
            ram_avail_gb = mem.ullAvailPhys / gb
            ram_used_gb = max(0.0, ram_total_gb - ram_avail_gb)
            ram_percent = int(mem.dwMemoryLoad)

        pwr = _PowerStatus()
        kernel32.GetSystemPowerStatus.argtypes = [ctypes.POINTER(_PowerStatus)]
        kernel32.GetSystemPowerStatus.restype = ctypes.c_int
        if kernel32.GetSystemPowerStatus(ctypes.byref(pwr)):
            if pwr.BatteryLifePercent <= 100 and (pwr.BatteryFlag & 128) == 0:
                battery_percent = int(pwr.BatteryLifePercent)
            if pwr.ACLineStatus in (0, 1):
                ac_plugged = bool(pwr.ACLineStatus == 1)

    disk_free_gb = disk_total_gb = None
    try:
        usage = shutil.disk_usage(drive_path or Path.home())
        gb = 1024.0 ** 3
        disk_free_gb = usage.free / gb
        disk_total_gb = usage.total / gb
    except OSError:
        pass

    return SystemVitals(
        ram_total_gb=ram_total_gb,
        ram_used_gb=ram_used_gb,
        ram_avail_gb=ram_avail_gb,
        ram_percent=ram_percent,
        battery_percent=battery_percent,
        ac_plugged=ac_plugged,
        disk_free_gb=disk_free_gb,
        disk_total_gb=disk_total_gb,
        cpu_percent=cpu_percent,
    )


_DURATION_PART_RE = re.compile(
    r"(\d+(?:\.\d+)?)\s*(hours?|hrs?|hr|h|minutes?|mins?|min|m|seconds?|secs?|sec|s)\b",
    re.IGNORECASE,
)


def parse_duration_seconds(text: str) -> int | None:
    """Parse natural English durations like '5 minutes', '1 hour 15 mins', or '30s'."""
    total = 0.0
    matched = False
    for amount_str, unit in _DURATION_PART_RE.findall(text):
        matched = True
        amount = float(amount_str)
        u = unit.casefold()
        if u.startswith("h"):
            total += amount * 3600.0
        elif u.startswith("m"):
            total += amount * 60.0
        else:
            total += amount
    if not matched or total <= 0:
        return None
    return max(1, min(round(total), 24 * 3600))


def format_duration(seconds: int) -> str:
    seconds = max(0, int(seconds))
    hours, rem = divmod(seconds, 3600)
    minutes, secs = divmod(rem, 60)
    parts: list[str] = []
    if hours:
        parts.append(f"{hours}h")
    if minutes:
        parts.append(f"{minutes}m")
    if secs or not parts:
        parts.append(f"{secs}s")
    return " ".join(parts)


@dataclass
class ActiveTimer:
    timer_id: str
    label: str
    duration_seconds: int
    due_monotonic: float
    _handle: threading.Timer


class TimerManager:
    """In-memory local timer and reminder scheduler with zero background polling."""

    def __init__(self, on_fire: Callable[[str, str], None] | None = None):
        self.on_fire = on_fire
        self._lock = threading.RLock()
        self._timers: dict[str, ActiveTimer] = {}

    def add(self, seconds: int, label: str = "Timer") -> ActiveTimer:
        if not 1 <= seconds <= 24 * 3600:
            raise ValueError("Timer duration must be between 1 second and 24 hours.")
        clean_label = label.strip() or "Timer"
        timer_id = uuid.uuid4().hex[:8]
        due = time.monotonic() + seconds

        def _trigger() -> None:
            with self._lock:
                entry = self._timers.pop(timer_id, None)
            if entry is not None and self.on_fire is not None:
                self.on_fire(entry.timer_id, entry.label)

        handle = threading.Timer(seconds, _trigger)
        handle.daemon = True
        entry = ActiveTimer(timer_id, clean_label, seconds, due, handle)
        with self._lock:
            self._timers[timer_id] = entry
        handle.start()
        return entry

    def active(self) -> list[dict[str, object]]:
        now = time.monotonic()
        with self._lock:
            items = [
                {
                    "timer_id": t.timer_id,
                    "label": t.label,
                    "remaining_seconds": max(0, round(t.due_monotonic - now)),
                }
                for t in self._timers.values()
            ]
        return sorted(items, key=lambda item: int(item["remaining_seconds"]))

    def cancel_all(self) -> int:
        with self._lock:
            entries = list(self._timers.values())
            self._timers.clear()
        for entry in entries:
            entry._handle.cancel()
        return len(entries)

    def cancel_latest(self) -> str | None:
        with self._lock:
            if not self._timers:
                return None
            last_key = next(reversed(self._timers))
            entry = self._timers.pop(last_key)
        entry._handle.cancel()
        return entry.label
