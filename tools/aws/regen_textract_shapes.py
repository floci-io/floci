#!/usr/bin/env python3
"""Vendor Textract request constraints from botocore's Apache-2.0 service model.

TextractRequestShapes checks the adapter and tag operations listed here through RequestConstraintCheck using the model's
types, required members, bounds, patterns and enums.

Run from anywhere in the repo:
    python3 tools/aws/regen_textract_shapes.py
    python3 tools/aws/regen_textract_shapes.py --check
"""
from __future__ import annotations

import sys
from pathlib import Path

import request_shapes

OUTPUT = request_shapes.REPO_ROOT / "src/main/resources/aws/textract-request-shapes.json"
MODEL = Path("textract/2018-06-27")

OPERATIONS = (
    "CreateAdapter",
    "DeleteAdapter",
    "GetAdapter",
    "ListAdapters",
    "ListTagsForResource",
    "TagResource",
    "UntagResource",
    "UpdateAdapter",
)


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT,
                               description=__doc__, operations=OPERATIONS,
                               prepare=request_shapes.drop_timestamp_members)


if __name__ == "__main__":
    sys.exit(main())
