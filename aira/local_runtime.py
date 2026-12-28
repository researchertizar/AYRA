from __future__ import annotations

import atexit
import ctypes
import http.client
import logging
import secrets
import socket
import subprocess
import sys
import threading
import time
from pathlib import Path
from typing import Any

_logger = logging.getLogger("aira")


def _assign_kill_on_close_job(pid: int) -> int | None:
    """Attach child process to a Windows Job Object with KILL_ON_JOB_CLOSE so it cannot be orphaned."""
    if sys.platform != "win32":
        return None
    try:
        kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
        kernel32.CreateJobObjectW.argtypes = [ctypes.c_void_p, ctypes.c_wchar_p]
        kernel32.CreateJobObjectW.restype = ctypes.c_void_p
        kernel32.SetInformationJobObject.argtypes = [ctypes.c_void_p, ctypes.c_int, ctypes.c_void_p, ctypes.c_uint32]
        kernel32.SetInformationJobObject.restype = ctypes.c_int
        kernel32.OpenProcess.argtypes = [ctypes.c_uint32, ctypes.c_int, ctypes.c_uint32]
        kernel32.OpenProcess.restype = ctypes.c_void_p
        kernel32.AssignProcessToJobObject.argtypes = [ctypes.c_void_p, ctypes.c_void_p]
        kernel32.AssignProcessToJobObject.restype = ctypes.c_int
        kernel32.CloseHandle.argtypes = [ctypes.c_void_p]
        kernel32.CloseHandle.restype = ctypes.c_int

        class _IO_COUNTERS(ctypes.Structure):
            _fields_ = [(name, ctypes.c_uint64) for name in (
                "ReadOperationCount", "WriteOperationCount", "OtherOperationCount",
                "ReadTransferCount", "WriteTransferCount", "OtherTransferCount",
            )]

        class _JOBOBJECT_BASIC_LIMIT_INFORMATION(ctypes.Structure):
            _fields_ = [
                ("PerProcessUserTimeLimit", ctypes.c_int64),
                ("PerJobUserTimeLimit", ctypes.c_int64),
                ("LimitFlags", ctypes.c_uint32),
                ("MinimumWorkingSetSize", ctypes.c_size_t),
                ("MaximumWorkingSetSize", ctypes.c_size_t),
                ("ActiveProcessLimit", ctypes.c_uint32),
                ("Affinity", ctypes.c_size_t),
                ("PriorityClass", ctypes.c_uint32),
                ("SchedulingClass", ctypes.c_uint32),
            ]

        class _JOBOBJECT_EXTENDED_LIMIT_INFORMATION(ctypes.Structure):
            _fields_ = [
                ("BasicLimitInformation", _JOBOBJECT_BASIC_LIMIT_INFORMATION),
                ("IoInfo", _IO_COUNTERS),
                ("ProcessMemoryLimit", ctypes.c_size_t),
                ("JobMemoryLimit", ctypes.c_size_t),
                ("PeakProcessMemoryUsed", ctypes.c_size_t),
                ("PeakJobMemoryUsed", ctypes.c_size_t),
            ]

        job = kernel32.CreateJobObjectW(None, None)
        if not job:
            return None
        info = _JOBOBJECT_EXTENDED_LIMIT_INFORMATION()
        info.BasicLimitInformation.LimitFlags = 0x2000  # JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE
        if not kernel32.SetInformationJobObject(job, 9, ctypes.byref(info), ctypes.sizeof(info)):
            kernel32.CloseHandle(job)
            return None
        PROCESS_SET_QUOTA = 0x0100
        PROCESS_TERMINATE = 0x0001
        proc_handle = kernel32.OpenProcess(PROCESS_SET_QUOTA | PROCESS_TERMINATE, False, pid)
        if not proc_handle:
            kernel32.CloseHandle(job)
            return None
        try:
            if not kernel32.AssignProcessToJobObject(job, proc_handle):
                kernel32.CloseHandle(job)
                return None
        finally:
            kernel32.CloseHandle(proc_handle)
        return int(job)
    except Exception:  # noqa: BLE001 - best-effort OS safeguard
        return None


def _is_loopback_port_in_use(port: int) -> bool:
    try:
        with socket.create_connection(("127.0.0.1", port), timeout=0.15):
            return True
    except OSError:
        return False


class LlamaServerRuntime:
    """Start a user-selected llama.cpp server with fixed loopback-only arguments."""

    def __init__(self, *, log_path: Path | None = None):
        self.process: subprocess.Popen | None = None
        self._job_handle: int | None = None
        self._log_handle: Any | None = None
        self.log_path = log_path
        self.api_key: str = ""
        self.mmproj_loaded: bool = False
        self._lock = threading.RLock()
        self._cancel_start = threading.Event()
        atexit.register(self.stop)

    @staticmethod
    def available_memory_bytes() -> int | None:
        if sys.platform != "win32":
            return None

        class _MemoryStatus(ctypes.Structure):
            _fields_ = [("dwLength", ctypes.c_ulong), ("dwMemoryLoad", ctypes.c_ulong),
                        ("ullTotalPhys", ctypes.c_ulonglong), ("ullAvailPhys", ctypes.c_ulonglong),
                        ("ullTotalPageFile", ctypes.c_ulonglong), ("ullAvailPageFile", ctypes.c_ulonglong),
                        ("ullTotalVirtual", ctypes.c_ulonglong), ("ullAvailVirtual", ctypes.c_ulonglong),
                        ("ullAvailExtendedVirtual", ctypes.c_ulonglong)]

        status = _MemoryStatus()
        status.dwLength = ctypes.sizeof(status)
        kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
        kernel32.GlobalMemoryStatusEx.argtypes = [ctypes.POINTER(_MemoryStatus)]
        kernel32.GlobalMemoryStatusEx.restype = ctypes.c_int
        if not kernel32.GlobalMemoryStatusEx(ctypes.byref(status)):
            return None
        return int(status.ullAvailPhys)

    @property
    def running(self) -> bool:
        # Lock-free read prevents blocking the Qt GUI thread while start() polls readiness.
        proc = self.process
        return proc is not None and proc.poll() is None

    def cancel_startup(self) -> None:
        self._cancel_start.set()

    def start(self, executable: Path, model: Path, *, mmproj: Path | None = None,
              port: int = 8080, threads: int = 2, startup_timeout: float = 90) -> str:
        with self._lock:
            self._cancel_start.clear()
            if self.process is not None and self.process.poll() is None:
                return "Local model server is already running."
            exe = executable.expanduser().resolve(strict=True)
            weights = model.expanduser().resolve(strict=True)
            if exe.name.casefold() not in {"llama-server.exe", "llama-server"} or not exe.is_file():
                raise ValueError("Select the official llama.cpp llama-server executable.")
            if weights.suffix.casefold() != ".gguf" or not weights.is_file():
                raise ValueError("Select a local GGUF model file.")
            if weights.stat().st_size > (2_600_000_000 if mmproj is not None and str(mmproj).strip() else 750_000_000):
                if mmproj is not None and str(mmproj).strip():
                    raise ValueError("AIRA supports compact local vision models up to 2.6 GB on 8 GB RAM laptops.")
                raise ValueError("AIRA v1 is tuned for small models up to 750 MB. Select the Qwen 0.8B model to limit memory use.")
            mmproj_resolved: Path | None = None
            if mmproj is not None and str(mmproj).strip():
                candidate = mmproj.expanduser().resolve(strict=True)
                if candidate.suffix.casefold() != ".gguf" or not candidate.is_file():
                    raise ValueError("Select a valid local GGUF mmproj vision projector file.")
                if candidate.stat().st_size > 1_200_000_000:
                    raise ValueError("Vision projector (mmproj) file exceeds the 1.2 GB safety limit.")
                mmproj_resolved = candidate
            available = self.available_memory_bytes()
            if available is not None and available < 1_500_000_000:
                raise MemoryError("Not enough free memory to load the local model safely. Close other apps or use fast local commands without AI.")
            if not 1024 <= port <= 65535 or not 1 <= threads <= 4:
                raise ValueError("Port or CPU thread count is outside the supported range.")
            if _is_loopback_port_in_use(port):
                _logger.warning("[runtime] Port %d on 127.0.0.1 is already in use", port)
                raise RuntimeError(f"Port {port} on 127.0.0.1 is already in use by another process.")
            session_key = secrets.token_hex(16)
            self.api_key = session_key
            log_handle: Any = None
            out_stream: Any = subprocess.DEVNULL
            if self.log_path is not None:
                try:
                    self.log_path.parent.mkdir(parents=True, exist_ok=True)
                    log_handle = self.log_path.open("w", encoding="utf-8", errors="replace")
                    out_stream = log_handle
                except OSError:
                    log_handle = None
                    out_stream = subprocess.DEVNULL
            _logger.info(
                "[runtime] Starting llama-server port=%d threads=%d model=%s mmproj=%s avail_mb=%s",
                port, threads, weights.name,
                mmproj_resolved.name if mmproj_resolved is not None else "none",
                round(available / (1024 * 1024)) if available is not None else "unknown",
            )
            cmd = [
                str(exe), "--host", "127.0.0.1", "--port", str(port), "--model", str(weights),
                "--api-key", session_key,
                "--threads", str(threads), "--ctx-size", "1536", "--cache-type-k", "q8_0",
                "--cache-type-v", "q8_0", "--reasoning", "off",
            ]
            if mmproj_resolved is not None:
                cmd.extend(["--mmproj", str(mmproj_resolved)])
            try:
                proc = subprocess.Popen(
                    cmd,
                    cwd=str(exe.parent), stdin=subprocess.DEVNULL, stdout=out_stream,
                    stderr=subprocess.STDOUT if out_stream is not subprocess.DEVNULL else subprocess.DEVNULL,
                    shell=False,
                    creationflags=(getattr(subprocess, "CREATE_NO_WINDOW", 0)
                                   | getattr(subprocess, "BELOW_NORMAL_PRIORITY_CLASS", 0)),
                )
            finally:
                # Child inherits its own duplicated handle; close parent handle immediately to prevent leaks.
                if log_handle is not None:
                    try:
                        log_handle.close()
                    except OSError:
                        pass
            self.process = proc
            self.mmproj_loaded = mmproj_resolved is not None
            self._job_handle = _assign_kill_on_close_job(proc.pid)
            if sys.platform == "win32" and self._job_handle is None:
                _logger.warning("[runtime] Could not bind Win32 kill-on-close Job Object for llama-server pid=%d", proc.pid)

        # Poll readiness OUTSIDE self._lock so UI/stop/running checks never freeze.
        deadline = time.monotonic() + startup_timeout
        try:
            while time.monotonic() < deadline:
                if self._cancel_start.is_set():
                    self.stop()
                    _logger.info("[runtime] Local model startup cancelled")
                    raise RuntimeError("Local model startup was cancelled.")
                if proc.poll() is not None:
                    code = proc.returncode
                    self.stop()
                    _logger.error("[runtime] llama-server exited early with code=%s", code)
                    raise RuntimeError(f"llama-server exited during startup (code {code}). Check llama-server.log in Diagnostics.")
                connection = http.client.HTTPConnection("127.0.0.1", port, timeout=0.5)
                try:
                    # Probe authenticated /v1/models first to prove our session_key matches our own server.
                    connection.request("GET", "/v1/models", headers={"Authorization": f"Bearer {session_key}"})
                    response = connection.getresponse()
                    response.read(4096)
                    if response.status == 200 and proc.poll() is None:
                        _logger.info("[runtime] Local llama.cpp server ready on 127.0.0.1:%d", port)
                        return f"Local llama.cpp server is ready at http://127.0.0.1:{port}."
                    if response.status == 404:
                        connection.close()
                        connection = http.client.HTTPConnection("127.0.0.1", port, timeout=0.5)
                        connection.request("GET", "/health", headers={"Authorization": f"Bearer {session_key}"})
                        response = connection.getresponse()
                        response.read(4096)
                        if response.status == 200 and proc.poll() is None:
                            _logger.info("[runtime] Local llama.cpp server ready on 127.0.0.1:%d", port)
                            return f"Local llama.cpp server is ready at http://127.0.0.1:{port}."
                except (OSError, http.client.HTTPException):
                    time.sleep(0.25)
                    continue
                finally:
                    connection.close()
                time.sleep(0.35)
            self.stop()
            _logger.error("[runtime] llama-server startup timed out after %.0fs", startup_timeout)
            raise TimeoutError("The local model did not become healthy in time. Check llama.cpp compatibility and available memory.")
        except Exception:
            if proc.poll() is None:
                self.stop()
            raise

    def stop(self) -> None:
        self._cancel_start.set()
        with self._lock:
            self._stop_locked()

    def _stop_locked(self) -> None:
        process = self.process
        self.process = None
        self.api_key = ""
        self.mmproj_loaded = False
        if process is not None and process.poll() is None:
            process.terminate()
            try:
                process.wait(timeout=5)
            except subprocess.TimeoutExpired:
                process.kill()
                try:
                    process.wait(timeout=2)
                except subprocess.TimeoutExpired:
                    pass
        if self._log_handle is not None:
            try:
                self._log_handle.close()
            except OSError:
                pass
            self._log_handle = None
        if self._job_handle is not None and sys.platform == "win32":
            try:
                kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
                kernel32.CloseHandle.argtypes = [ctypes.c_void_p]
                kernel32.CloseHandle(self._job_handle)
            except OSError:
                pass
            self._job_handle = None
