#!/usr/bin/env python3
"""Vendor the EventBridge Scheduler request constraints from botocore's Apache-2.0 service model.

SchedulerRequestShapes words the constraints a schedule's target parameters break through RequestConstraintCheck.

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


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT,
                               description=__doc__, constraints=True)


if __name__ == "__main__":
    sys.exit(main())
