from __future__ import annotations

from collections.abc import Callable, Mapping
from dataclasses import dataclass, field
from enum import IntEnum
from typing import Any


class Risk(IntEnum):
    """Action impact aligned with the project policy's R0-R3 classes."""

    R0 = 0  # read-only local
    R1 = 1  # reversible local change with an undo/audit path
    R2 = 2  # sensitive or consequential action
    R3 = 3  # irreversible/high impact


@dataclass(frozen=True)
class ToolSpec:
    tool_id: str
    argument_types: Mapping[str, type]
    required: set[str]
    risk: Risk
    handler: Callable[..., Mapping[str, Any]]
    description: str = ""
    timeout_seconds: float = 30.0
    verification: str = "handler_returned"

    def __post_init__(self) -> None:
        if not self.tool_id or not self.tool_id.strip():
            raise ValueError("Tool ID must not be empty.")
        if not self.required.issubset(self.argument_types):
            raise ValueError("Required fields must be declared in argument_types.")
        if self.timeout_seconds <= 0:
            raise ValueError("Tool timeout must be positive.")


@dataclass(frozen=True)
class ToolResult:
    tool_id: str
    status: str
    data: Mapping[str, Any] = field(default_factory=dict)
    error: str = ""
    verification: str = "unverified"


Approval = Callable[[ToolSpec, Mapping[str, Any]], bool]


class ToolRegistry:
    """Finite registry: callers cannot invoke OS actions outside registered tools."""

    def __init__(self) -> None:
        self._tools: dict[str, ToolSpec] = {}

    def register(self, spec: ToolSpec) -> None:
        if spec.tool_id in self._tools:
            raise ValueError(f"Tool already registered: {spec.tool_id}")
        self._tools[spec.tool_id] = spec

    def describe(self) -> tuple[ToolSpec, ...]:
        return tuple(self._tools.values())

    def invoke(self, tool_id: str, arguments: Mapping[str, Any], *, approve: Approval | None = None) -> ToolResult:
        try:
            spec = self._tools[tool_id]
        except KeyError:
            raise KeyError(f"Tool is not registered: {tool_id}") from None

        if not isinstance(arguments, Mapping):
            raise TypeError("Tool arguments must be an object.")
        keys = set(arguments)
        extra = keys.difference(spec.argument_types)
        missing = spec.required.difference(keys)
        if extra:
            raise ValueError(f"Unexpected argument(s): {', '.join(sorted(extra))}")
        if missing:
            raise ValueError(f"Missing required argument(s): {', '.join(sorted(missing))}")
        for name, value in arguments.items():
            expected = spec.argument_types[name]
            if type(value) is not expected:
                raise TypeError(f"Argument '{name}' must be {expected.__name__}.")

        args = dict(arguments)
        if spec.risk >= Risk.R2:
            if approve is None:
                raise PermissionError(f"Approval required for {tool_id}.")
            if approve(spec, args) is not True:
                return ToolResult(tool_id, "denied", error="User denied or dismissed the action.")

        try:
            result = spec.handler(**args)
        except Exception as exc:  # noqa: BLE001 - isolate arbitrary registered tool handler failures
            return ToolResult(tool_id, "failed", error=f"{type(exc).__name__}: {exc}")
        if not isinstance(result, Mapping):
            return ToolResult(tool_id, "failed", error="Tool returned an invalid result object.")
        return ToolResult(tool_id, "completed", dict(result), verification=spec.verification)
