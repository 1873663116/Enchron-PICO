from __future__ import annotations

import sys
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Mapping

REPOSITORY_ROOT = Path(__file__).resolve().parents[2]
VERIFICATION_DIR = REPOSITORY_ROOT / "scripts/verification"
SCRIPTS_DIR = REPOSITORY_ROOT / "scripts"
for _p in (SCRIPTS_DIR, VERIFICATION_DIR):
    if str(_p) not in sys.path:
        sys.path.insert(0, str(_p))

from regression.core.digest import canonical_digest
from regression.core.ids import Digest
from regression_operation_adapter import (
    OperationContext,
    OperationInvocation,
    RegressionOperationAdapter,
)

IMPLEMENTATION_LOCATOR = "scripts/verification/regression_preparation_adapter.py"


@dataclass(frozen=True)
class PreparationExecutionResult:
    preparation_id: str
    lane: str
    succeeded: bool
    transcript_digest: Digest
    invocations: tuple[OperationInvocation, ...]
    detail: str = ""


class RegressionPreparationAdapter:
    def __init__(self, operation_adapter: RegressionOperationAdapter | None = None) -> None:
        self._operations = operation_adapter or RegressionOperationAdapter()

    def execute_sequence(
        self,
        preparation_id: str,
        calls: list[tuple[str, Mapping[str, Any]]],
        context: OperationContext,
    ) -> PreparationExecutionResult:
        invocations: list[OperationInvocation] = []
        transcript: list[dict[str, Any]] = []
        for op_id, args in calls:
            inv = self._operations.invoke(op_id, args, context)
            invocations.append(inv)
            transcript.append({"operation": op_id, "arguments": dict(args), "result": dict(inv.result)})
            if inv.result.get("succeeded") is not True:
                digest = canonical_digest({"preparation": preparation_id, "calls": transcript})
                return PreparationExecutionResult(
                    preparation_id=preparation_id,
                    lane=context.lane,
                    succeeded=False,
                    transcript_digest=digest,
                    invocations=tuple(invocations),
                    detail=str(inv.result.get("reason", "preparation call failed")),
                )
        digest = canonical_digest({"preparation": preparation_id, "calls": transcript})
        return PreparationExecutionResult(
            preparation_id=preparation_id,
            lane=context.lane,
            succeeded=True,
            transcript_digest=digest,
            invocations=tuple(invocations),
        )
