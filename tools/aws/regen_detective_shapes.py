#!/usr/bin/env python3
"""Vendor Detective request constraints from botocore's Apache-2.0 service model.

DetectiveRequestShapes checks the operations listed here through RequestConstraintCheck using the
model's types, required members, bounds and patterns.

Run from anywhere in the repo:
    python3 tools/aws/regen_detective_shapes.py
    python3 tools/aws/regen_detective_shapes.py --check
"""
from __future__ import annotations

import sys
from pathlib import Path

import request_shapes

OUTPUT = request_shapes.REPO_ROOT / "src/main/resources/aws/detective-request-shapes.json"
MODEL = Path("detective/2018-10-26")

OPERATIONS = (
    "CreateGraph",
    "DeleteGraph",
    "ListTagsForResource",
    "TagResource",
    "UntagResource",
)


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT,
                               description=__doc__, operations=OPERATIONS,
                               prepare=request_shapes.widen_partition_and_region)


if __name__ == "__main__":
    sys.exit(main())
