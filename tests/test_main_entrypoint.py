import sys
import types
import unittest
from unittest.mock import patch

import main


class MainEntrypointTests(unittest.TestCase):
    def test_normal_start_launches_desktop_once(self):
        calls = []
        fake_qt = types.ModuleType("aira.qt_app")
        fake_qt.run = lambda: calls.append("run")

        with patch.dict(sys.modules, {"aira.qt_app": fake_qt}), patch.object(sys, "argv", ["main.py"]):
            result = main.main([])

        self.assertEqual(result, 0)
        self.assertEqual(calls, ["run"])

    def test_core_packaged_self_test_is_selectable(self):
        with patch.object(main, "_self_test_core", return_value=0) as self_test:
            self.assertEqual(main.main(["--self-test-core"]), 0)
        self_test.assert_called_once_with()


if __name__ == "__main__":
    unittest.main()
