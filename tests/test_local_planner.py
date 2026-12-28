import json
import tempfile
import unittest
from pathlib import Path

from aira.assistant import Assistant
from aira.config import Settings
from aira.store import Store


class _Planner:
    def __init__(self, output):
        self.output = output
        self.payload = None

    def complete(self, payload):
        self.payload = payload
        return self.output


class LocalPlannerTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        root = Path(self.temp.name)
        (root / "astronomy-notes.md").write_text("Stars and planets", encoding="utf-8")
        self.store = Store(root / "aira.sqlite3")
        self.assistant = Assistant(Settings(approved_roots=[str(root)]), self.store)
        self.assistant.local_provider = _Planner(json.dumps({
            "tool": "filesystem.search", "arguments": {"query": "astronomy"}, "reply": ""
        }))

    def tearDown(self):
        self.store.close()
        self.temp.cleanup()

    def test_common_file_search_is_fast_and_does_not_start_the_model(self):
        answer = self.assistant.ask("Could you look for my astronomy notes?")
        self.assertIn("astronomy-notes.md", answer)
        self.assertIsNone(self.assistant.local_provider.payload)

    def test_unknown_model_tool_is_rejected_without_execution(self):
        self.assistant.local_provider.output = json.dumps({
            "tool": "run_shell", "arguments": {"command": "format"}, "reply": "done"
        })
        plan = self.assistant._local_plan("please locate something")
        self.assertIsNone(plan)
        self.assertFalse(any("format" in str(item) for item in self.store.tasks()))

    def test_model_can_reply_without_selecting_a_tool(self):
        self.assistant.local_provider.output = json.dumps({
            "reply": "Hello!"
        })
        self.assertEqual(self.assistant.ask("How are you?"), "Hello!")

    def test_local_chat_accepts_common_safe_response_shapes(self):
        self.assistant.local_provider.output = json.dumps({
            "role": "AIRA", "action": "reply_naturally_briefly", "message": "Hello there!"
        })
        self.assertEqual(self.assistant.ask("How are you?"), "Hello there!")

    def test_local_chat_accepts_response_field_from_small_models(self):
        self.assistant.local_provider.output = json.dumps({
            "error": "No specific request", "response": "I can help you search approved folders."
        })
        self.assertEqual(self.assistant.ask("How are you?"), "I can help you search approved folders.")

    def test_local_chat_renders_misused_action_field_as_plain_text_only(self):
        self.assistant.local_provider.output = json.dumps({
            "action": "I am ready to help."
        })
        self.assertEqual(self.assistant.ask("How are you?"), "I am ready to help.")

    def test_local_chat_never_treats_tool_response_as_plain_chat(self):
        self.assistant.local_provider.output = json.dumps({
            "tool": "run_shell", "arguments": {"command": "format"}, "reply": "done"
        })
        answer = self.assistant.ask("hello")
        self.assertNotEqual(answer, "done")

    def test_lightweight_routes_do_not_require_llm_startup(self):
        self.assertFalse(self.assistant.needs_local_model("hello"))
        self.assertFalse(self.assistant.needs_local_model("Could you search my astronomy notes?"))
        self.assertFalse(self.assistant.needs_local_model("what is the latest weather today"))
        self.assertTrue(self.assistant.needs_local_model("Explain how photosynthesis works"))
        self.assistant.settings.local_llm_enabled = False
        self.assertFalse(self.assistant.needs_local_model("Explain photosynthesis"))

    def test_current_information_is_routed_to_approved_online_search(self):
        self.assertEqual(Assistant.online_query("What is the latest weather in Kochi?"),
                         "What is the latest weather in Kochi?")
        self.assertEqual(Assistant.online_query("AIRA, search the web current exchange rate"),
                         "current exchange rate")

    def test_explicit_reversible_file_commands_use_registered_tools(self):
        self.assertEqual(Assistant.direct_action('create an empty file "C:/safe/notes.txt"'),
                         ("filesystem.create", {"path": "C:/safe/notes.txt", "content": ""}))
        self.assertEqual(Assistant.direct_action('rename file "C:/safe/old.txt" to "new.txt"'),
                         ("filesystem.rename", {"path": "C:/safe/old.txt", "name": "new.txt"}))
        self.assertEqual(Assistant.direct_action('move file "C:/safe/a.txt" to "C:/safe/b.txt"'),
                         ("filesystem.move", {"source": "C:/safe/a.txt", "destination": "C:/safe/b.txt"}))

    def test_file_operations_run_locally_and_undo_the_latest_operation(self):
        root = Path(self.assistant.settings.approved_roots[0])
        created = root / "created.txt"
        renamed = root / "renamed.txt"
        moved = root / "sub" / "moved.txt"
        self.assertIn("Created", self.assistant.ask(f'create an empty file "{created}"'))
        self.assertTrue(created.exists())
        self.assertIn("Renamed", self.assistant.ask(f'rename file "{created}" to "renamed.txt"'))
        self.assertTrue(renamed.exists())
        self.assertIn("Moved", self.assistant.ask(f'move file "{renamed}" to "{moved}"'))
        self.assertTrue(moved.exists())
        self.assertIn("move", self.assistant.ask("undo the last file change"))
        self.assertTrue(renamed.exists())
        self.assertFalse(moved.exists())


if __name__ == "__main__":
    unittest.main()
