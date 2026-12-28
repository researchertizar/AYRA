import ctypes
import tempfile
import unittest
from pathlib import Path
from unittest.mock import Mock, patch

from aira.agent.registry import Risk
from aira.assistant import Assistant
from aira.config import Settings
from aira.store import Store
from aira.windows_actions import (
    _SHFILEOPSTRUCTW,
    WINDOWS_ACTIONS,
    perform_windows_action,
    recycle_file,
)


class WindowsActionTests(unittest.TestCase):
    def test_only_allowlisted_windows_actions_exist(self):
        self.assertEqual(set(WINDOWS_ACTIONS), {
            "open_settings", "volume_up", "volume_down", "volume_mute", "media_play_pause",
            "lock", "sleep", "restart", "shutdown",
        })
        self.assertEqual(WINDOWS_ACTIONS["shutdown"]["risk"], Risk.R3)
        self.assertEqual(WINDOWS_ACTIONS["volume_up"]["risk"], Risk.R0)

    def test_media_actions_send_only_fixed_virtual_key_events(self):
        api = Mock()
        self.assertEqual(perform_windows_action("volume_up", api=api)["message"], "Volume raised.")
        self.assertEqual([call.args[0] for call in api.keybd_event.call_args_list], [0xAF, 0xAF])
        self.assertEqual(api.keybd_event.call_args_list[1].args[2], 2)

    def test_shutdown_fails_closed_if_second_native_confirmation_not_given(self):
        with tempfile.TemporaryDirectory() as directory:
            store = Store(Path(directory) / "aira.sqlite3")
            try:
                assistant = Assistant(Settings(), store)
                self.assertIn("not approved", assistant.ask("shut down the computer").casefold())
                self.assertEqual(store.tasks(1)[0][1], "denied")
            finally:
                store.close()

    def test_critical_commands_are_routed_to_registered_tools(self):
        self.assertEqual(Assistant.direct_action("AIRA, restart the laptop"), ("windows.restart", {}))
        self.assertEqual(Assistant.direct_action("AYRA, open Windows Settings"), ("windows.open_settings", {}))
        self.assertEqual(Assistant.direct_action("Hey AYRA, open Windows Settings"), ("windows.open_settings", {}))
        self.assertEqual(Assistant.direct_action("shutdown computer"), ("windows.shutdown", {}))
        self.assertEqual(Assistant.direct_action("open Windows Settings"), ("windows.open_settings", {}))
        self.assertEqual(Assistant.direct_action("wake the laptop from sleep"), None)

    def test_unknown_action_never_reaches_windows(self):
        with self.assertRaisesRegex(ValueError, "not allowlisted"):
            perform_windows_action("run_shell", api=Mock())

    def test_power_action_runs_only_after_matching_confirmation_token(self):
        with tempfile.TemporaryDirectory() as directory:
            store = Store(Path(directory) / "aira.sqlite3")
            try:
                assistant = Assistant(Settings(), store)
                with patch("aira.assistant.perform_windows_action", return_value={"message": "Restart requested."}) as action:
                    denied = assistant.ask("restart computer")
                    self.assertIn("not approved", denied)
                    action.assert_not_called()
                    answer = assistant.ask("restart computer", approved_actions={"windows.restart"})
                    self.assertEqual(answer, "Restart requested.")
                    action.assert_called_once_with("restart")
            finally:
                store.close()

    def test_recycle_bin_operation_is_confined_and_requests_undoable_delete(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory) / "approved"
            root.mkdir()
            target = root / "remove.txt"
            target.write_text("data", encoding="utf-8")
            captured = {}

            class Shell:
                def SHFileOperationW(self, pointer):
                    operation = ctypes.cast(pointer, ctypes.POINTER(_SHFILEOPSTRUCTW)).contents
                    captured["flags"] = operation.fFlags
                    captured["path"] = operation.pFrom
                    return 0

            result = recycle_file(target, [str(root)], shell=Shell())
            self.assertEqual(captured["path"].split("\0")[0], str(target))
            self.assertTrue(captured["flags"] & 0x0040)
            self.assertEqual(result["path"], str(target))

            outside = Path(directory) / "outside.txt"
            outside.write_text("keep", encoding="utf-8")
            with self.assertRaises(PermissionError):
                recycle_file(outside, [str(root)], shell=Shell())


if __name__ == "__main__":
    unittest.main()
