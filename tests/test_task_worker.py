import unittest
from types import SimpleNamespace

from aira.qt_app import TaskWorker


class _Runtime:
    def __init__(self):
        self._running = False
        self.starts = 0

    @property
    def running(self):
        return self._running

    def start(self, *_args, **_kwargs):
        self.starts += 1
        self._running = True
        return "ready"


class _Assistant:
    def __init__(self, needs_model):
        self.settings = SimpleNamespace(local_llm_enabled=True, local_llm_url="http://127.0.0.1:8080/v1/chat/completions")
        self.local_provider = None
        self.local_model_error = ""
        self._needs_model = needs_model
        self.answer = "handled"

    def needs_local_model(self, _prompt):
        return self._needs_model

    def ask(self, _prompt, **_kwargs):
        return self.answer


class TaskWorkerTests(unittest.TestCase):
    def test_simple_command_does_not_start_the_model(self):
        runtime = _Runtime()
        worker = TaskWorker(_Assistant(False), "hello", False, runtime, "llama-server.exe", "tiny.gguf")
        received = []
        worker.done.connect(lambda *args: received.append(args))
        worker.run()
        self.assertEqual(runtime.starts, 0)
        self.assertEqual(received, [("handled", "", False)])

    def test_local_chat_loads_model_once_and_reports_usage(self):
        runtime = _Runtime()
        worker = TaskWorker(_Assistant(True), "explain photosynthesis", False, runtime,
                            "llama-server.exe", "tiny.gguf")
        received = []
        states = []
        worker.done.connect(lambda *args: received.append(args))
        worker.model_state.connect(states.append)
        worker.run()
        self.assertEqual(runtime.starts, 1)
        self.assertTrue(received[0][2])
        self.assertTrue(any("Loading local model" in state for state in states))


if __name__ == "__main__":
    unittest.main()
