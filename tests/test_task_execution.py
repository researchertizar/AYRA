import unittest

from aira.agent.registry import Risk, ToolRegistry, ToolSpec
from aira.agent.tasks import Task, TaskExecutor, TaskStep


class TaskExecutionTests(unittest.TestCase):
    def setUp(self):
        self.registry = ToolRegistry()
        self.registry.register(ToolSpec("read.one", {}, set(), Risk.R0, lambda: {"value": 1}))
        self.registry.register(ToolSpec("change.two", {}, set(), Risk.R2, lambda: {"changed": True}))

    def test_records_successfully_completed_steps(self):
        task = Task("t1", "do safe read", [TaskStep("read.one", {})])
        result = TaskExecutor(self.registry).run(task)
        self.assertEqual(result.status, "completed")
        self.assertEqual(result.steps[0].status, "completed")
        self.assertEqual(result.steps[0].result.data["value"], 1)

    def test_denial_after_a_completed_step_marks_task_partial(self):
        task = Task("t2", "read then change", [TaskStep("read.one", {}), TaskStep("change.two", {})])
        result = TaskExecutor(self.registry, approve=lambda *_: False).run(task)
        self.assertEqual(result.status, "partial")
        self.assertEqual([s.status for s in result.steps], ["completed", "denied"])

    def test_missing_approval_fails_closed_and_marks_task_failed(self):
        task = Task("t3", "change", [TaskStep("change.two", {})])
        result = TaskExecutor(self.registry).run(task)
        self.assertEqual(result.status, "failed")
        self.assertIn("Approval required", result.steps[0].error)

    def test_cancelled_task_does_not_start_any_step(self):
        task = Task("t4", "cancel", [TaskStep("read.one", {})])
        result = TaskExecutor(self.registry).run(task, cancelled=lambda: True)
        self.assertEqual(result.status, "cancelled")
        self.assertEqual(result.steps[0].status, "cancelled")


if __name__ == "__main__":
    unittest.main()
