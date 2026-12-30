#!/usr/bin/env python3
"""Vendor the Cloud Control API constraints of the request tracking operations and UpdateResource from botocore's Apache-2.0 service model.

CloudControlRequestShapes checks the operations listed here through RequestConstraintCheck using the model's
types, required members, bounds, patterns and enums.

Run from anywhere in the repo:
    python3 tools/aws/regen_cloudcontrol_shapes.py
    python3 tools/aws/regen_cloudcontrol_shapes.py --check
"""
from __future__ import annotations

import sys
from pathlib import Path

import request_shapes

OUTPUT = request_shapes.REPO_ROOT / "src/main/resources/aws/cloudcontrol-request-shapes.json"
MODEL = Path("cloudcontrol/2021-09-30")

OPERATIONS = (
    "CancelResourceRequest",
    "GetResourceRequestStatus",
    "ListResourceRequests",
    "UpdateResource",
)

# The order AWS lists the values of a violated enum in, from the answers recorded in
# github.com/aws/aws-emulator-evaluation-suite, wire/cloudcontrol.
ENUM_ORDER = {
    "Operation": ["UPDATE", "DELETE", "CREATE"],
    "OperationStatus": ["CANCEL_IN_PROGRESS", "SUCCESS", "IN_PROGRESS", "PENDING", "FAILED", "CANCEL_COMPLETE"],
}


def prepare(model: dict) -> dict:
    request_shapes.order_enum_values(model, ENUM_ORDER, request_shapes.reachable(model, OPERATIONS))
    return model


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT,
                               description=__doc__, operations=OPERATIONS, prepare=prepare, sensitive=True)


if __name__ == "__main__":
    sys.exit(main())
