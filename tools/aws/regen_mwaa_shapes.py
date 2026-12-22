#!/usr/bin/env python3
"""Vendor the Amazon MWAA request constraints from botocore's Apache-2.0 service model.

MwaaRequestShapes checks the operations listed here through RequestConstraintCheck using the model's types,
required members, bounds, patterns and enums.

Run from anywhere in the repo:
    python3 tools/aws/regen_mwaa_shapes.py
    python3 tools/aws/regen_mwaa_shapes.py --check
"""
from __future__ import annotations

import sys
from pathlib import Path

import request_shapes

OUTPUT = request_shapes.REPO_ROOT / "src/main/resources/aws/mwaa-request-shapes.json"
MODEL = Path("mwaa/2020-07-01")

OPERATIONS = (
    "CreateEnvironment",
    "ListEnvironments",
    "UpdateEnvironment",
)


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT,
                               description=__doc__, operations=OPERATIONS,
                               prepare=request_shapes.widen_partition_and_region)


if __name__ == "__main__":
    sys.exit(main())
