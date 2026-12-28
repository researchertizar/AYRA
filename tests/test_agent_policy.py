import unittest

from aira.agent.registry import Risk, ToolRegistry, ToolSpec


class ToolRegistryTests(unittest.TestCase):
    def setUp(self):
        self.registry = ToolRegistry()
        self.registry.register(ToolSpec(
            tool_id="files.move",
            argument_types={"source": str, "destination": str},
            required={"source", "destination"},
            risk=Risk.R2,
            handler=lambda source, destination: {"moved": [source, destination]},
        ))

    def test_rejects_unregistered_tool(self):
        with self.assertRaises(KeyError):
            self.registry.invoke("os.shell", {})

    def test_validates_arguments_before_handler(self):
        with self.assertRaises(ValueError):
            self.registry.invoke("files.move", {"source": "a", "destination": "b", "extra": True}, approve=lambda *_: True)
        with self.assertRaises(TypeError):
            self.registry.invoke("files.move", {"source": 3, "destination": "b"}, approve=lambda *_: True)

    def test_protected_action_fails_closed_without_approval(self):
        with self.assertRaises(PermissionError):
            self.registry.invoke("files.move", {"source": "a", "destination": "b"})
        result = self.registry.invoke("files.move", {"source": "a", "destination": "b"}, approve=lambda spec, args: False)
        self.assertEqual(result.status, "denied")
        self.assertEqual(result.data, {})

    def test_approved_tool_returns_authoritative_result(self):
        result = self.registry.invoke("files.move", {"source": "a", "destination": "b"}, approve=lambda *_: True)
        self.assertEqual(result.status, "completed")
        self.assertEqual(result.data["moved"], ["a", "b"])
        self.assertEqual(result.verification, "handler_returned")


if __name__ == "__main__":
    unittest.main()
