import unittest
from pathlib import Path

from aira.lifecycle import SingleInstanceGuard, build_startup_command


class LifecycleTests(unittest.TestCase):
    def test_startup_command_uses_pythonw_and_quotes_source_path(self):
        command = build_startup_command(Path("C:/Python/python.exe"), Path("C:/Apps/AIRA Personal/main.py"))
        self.assertIn("pythonw.exe", command)
        self.assertIn('"C:\\Apps\\AIRA Personal\\main.py"', command)

    def test_single_instance_guard_detects_existing_mutex(self):
        class Api:
            ERROR_ALREADY_EXISTS = 183
            def CreateMutexW(self, _security, _owner, _name): return 7
            def GetLastError(self): return 183
            def CloseHandle(self, _handle): self.closed = True

        api = Api()
        guard = SingleInstanceGuard(api=api, platform="win32")
        self.assertFalse(guard.acquire())
        self.assertTrue(api.closed)

    def test_single_instance_guard_returns_false_on_access_denied(self):
        class Api:
            def CreateMutexW(self, _security, _owner, _name): return 0
            def GetLastError(self): return 5
            def CloseHandle(self, _handle): pass

        guard = SingleInstanceGuard(api=Api(), platform="win32")
        self.assertFalse(guard.acquire())


if __name__ == "__main__":
    unittest.main()
