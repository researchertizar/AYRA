from __future__ import annotations

from collections.abc import Callable, Mapping
from dataclasses import dataclass, field
from datetime import UTC, datetime
from typing import Any

from .registry import Approval, ToolRegistry, ToolResult


@dataclass
class TaskStep:
    tool_id: str
    arguments: Mapping[str, Any]
    expected_result: str = ""
    status: str = "pending"
    result: ToolResult | None = None
    error: str = ""


@dataclass
class Task:
    task_id: str
    user_request: str
    steps: list[TaskStep]
    status: str = "planned"
    created_at: str = field(default_factory=lambda: datetime.now(UTC).isoformat())

    def __post_init__(self) -> None:
        if not self.task_id or not self.user_request.strip():
            raise ValueError("Task ID and user request are required.")
        if not self.steps:
            raise ValueError("A task must contain at least one step.")


class TaskExecutor:
    """Runs a finite plan in order and records partial/failed/cancelled outcomes."""

    def __init__(self, registry: ToolRegistry, *, approve: Approval | None = None):
        self.registry = registry
        self.approve = approve

    def run(self, task: Task, *, cancelled: Callable[[], bool] | None = None) -> Task:
        if task.status != "planned":
            raise ValueError("Only a planned task can be executed.")
        task.status = "running"
        completed = 0
        for step in task.steps:
            if cancelled is not None and cancelled():
                step.status = "cancelled"
                task.status = "partial" if completed else "cancelled"
                return task
            step.status = "running"
            try:
                result = self.registry.invoke(step.tool_id, step.arguments, approve=self.approve)
            except Exception as exc:  # noqa: BLE001 - never leave task stuck in running
                step.status = "failed"
                step.error = str(exc) or type(exc).__name__
                task.status = "partial" if completed else "failed"
                return task
            step.result = result
            if result.status == "completed":
                step.status = "completed"
                completed += 1
                continue
            if result.status == "denied":
                step.status = "denied"
                step.error = result.error
                task.status = "partial" if completed else "denied"
            else:
                step.status = "failed"
                step.error = result.error or "Tool failed without an error description."
                task.status = "partial" if completed else "failed"
            return task
        task.status = "completed"
        return task
