#!/usr/bin/env python3
"""Vendor Auto Scaling request constraints from botocore's Apache-2.0 service model.

AutoScalingRequestShapes checks the operations listed here through QueryConstraintCheck using the
model's required members, bounds and patterns. Timestamps are left to the handler, which reads them.

Run from anywhere in the repo:
    python3 tools/aws/regen_autoscaling_shapes.py
    python3 tools/aws/regen_autoscaling_shapes.py --check
"""
from __future__ import annotations

import sys
from pathlib import Path

import request_shapes

OUTPUT = request_shapes.REPO_ROOT / "src/main/resources/aws/autoscaling-request-shapes.json"
MODEL = Path("autoscaling/2011-01-01")

OPERATIONS = (
    "BatchDeleteScheduledAction",
    "BatchPutScheduledUpdateGroupAction",
    "CancelInstanceRefresh",
    "DeleteNotificationConfiguration",
    "DescribeAccountSettings",
    "DescribeNotificationConfigurations",
    "ExecutePolicy",
    "GetPredictiveScalingForecast",
    "LaunchInstances",
    "PutAccountSetting",
    "PutNotificationConfiguration",
    "PutScalingPolicy",
    "RollbackInstanceRefresh",
)


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT,
                               description=__doc__, operations=OPERATIONS,
                               prepare=request_shapes.drop_blob_and_timestamp_members)


if __name__ == "__main__":
    sys.exit(main())
