#!/usr/bin/env python3
"""Vendor the EventBridge Scheduler request constraints from botocore's Apache-2.0 service model.

SchedulerRequestShapes checks a schedule against them through RequestShapeCheck and RequestConstraintCheck. The order of
every enum's values and of every structure's members is the order AWS answers in, which the model does not give.

Run from anywhere in the repo:
    python3 tools/aws/regen_scheduler_shapes.py
    python3 tools/aws/regen_scheduler_shapes.py --check
"""
from __future__ import annotations

import sys
from pathlib import Path

import request_shapes

OUTPUT = request_shapes.REPO_ROOT / "src/main/resources/aws/scheduler-request-shapes.json"
MODEL = Path("scheduler/2021-06-30")

# The order AWS lists the values of a violated enum in. It follows no rule, so each is measured.
ENUM_ORDER = {
    "ActionAfterCompletion": ["DELETE", "NONE"],
    "AssignPublicIp": ["ENABLED", "DISABLED"],
    "FlexibleTimeWindowMode": ["FLEXIBLE", "OFF"],
    "LaunchType": ["FARGATE", "EXTERNAL", "EC2"],
    "PlacementConstraintType": ["memberOf", "distinctInstance"],
    "PlacementStrategyType": ["binpack", "random", "spread"],
    "PropagateTags": ["TASK_DEFINITION"],
    "ScheduleState": ["ENABLED", "DISABLED"],
}

# The members AWS names before the others of their HashMap bucket, as measured.
FIRST_IN_BUCKET = ("ScheduleExpression", "ScheduleExpressionTimezone", "SqsParameters")


def prepare(model: dict) -> dict:
    """The model with each enum's values and each structure's members in the order AWS answers in."""
    request_shapes.order_enum_values(model, ENUM_ORDER, request_shapes.reachable(model, model["operations"]))
    request_shapes.order_members_as_hash_map(model, first=FIRST_IN_BUCKET)
    return model


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT,
                               description=__doc__, constraints=True, prepare=prepare)


if __name__ == "__main__":
    sys.exit(main())
