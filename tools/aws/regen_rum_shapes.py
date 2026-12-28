#!/usr/bin/env python3
"""Vendor CloudWatch RUM request constraints from botocore's Apache-2.0 service model.

RumRequestShapes checks the operations listed here through RequestConstraintCheck using the model's
types, required members, bounds, patterns and enums.

Run from anywhere in the repo:
    python3 tools/aws/regen_rum_shapes.py
    python3 tools/aws/regen_rum_shapes.py --check
"""
from __future__ import annotations

import sys
from pathlib import Path

import request_shapes

OUTPUT = request_shapes.REPO_ROOT / "src/main/resources/aws/rum-request-shapes.json"
MODEL = Path("rum/2018-05-10")

OPERATIONS = (
    "BatchCreateRumMetricDefinitions",
    "BatchDeleteRumMetricDefinitions",
    "BatchGetRumMetricDefinitions",
    "DeleteRumMetricsDestination",
    "GetAppMonitorData",
    "ListRumMetricsDestinations",
    "PutResourcePolicy",
    "PutRumEvents",
    "PutRumMetricsDestination",
    "UpdateRumMetricDefinition",
)


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT,
                               description=__doc__, operations=OPERATIONS,
                               prepare=request_shapes.drop_blob_and_timestamp_members)


if __name__ == "__main__":
    sys.exit(main())
