import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from aira.local_runtime import LlamaServerRuntime


class LocalRuntimeSafetyTests(unittest.TestCase):
    def test_low_memory_stops_model_start_before_process_creation(self):
        with tempfile.TemporaryDirectory() as directory:
            executable = Path(directory) / "llama-server.exe"
            model = Path(directory) / "tiny.gguf"
            executable.write_bytes(b"stub")
            model.write_bytes(b"weights")
            runtime = LlamaServerRuntime()
            with patch.object(runtime, "available_memory_bytes", return_value=1_000_000_000), \
                 patch("aira.local_runtime.subprocess.Popen") as popen:
                with self.assertRaisesRegex(MemoryError, "Not enough free memory"):
                    runtime.start(executable, model)
                popen.assert_not_called()
            self.assertFalse(runtime.running)

    def test_small_model_limit_remains_enforced_before_memory_check(self):
        with tempfile.TemporaryDirectory() as directory:
            executable = Path(directory) / "llama-server.exe"
            model = Path(directory) / "large.gguf"
            executable.touch()
            with model.open("wb") as stream:
                stream.truncate(750_000_001)
            runtime = LlamaServerRuntime()
            with (
                patch.object(runtime, "available_memory_bytes", return_value=8_000_000_000),
                self.assertRaisesRegex(ValueError, "750 MB"),
            ):
                runtime.start(executable, model)


if __name__ == "__main__":
    unittest.main()
