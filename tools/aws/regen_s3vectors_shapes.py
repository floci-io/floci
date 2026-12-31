#!/usr/bin/env python3
"""Vendor the S3 Vectors request constraints of the operations taking an encryption configuration, an index mode, a
logging status, a metadata configuration or a query from botocore's Apache-2.0 service model.

S3VectorsRequestShapes checks those members through RequestConstraintCheck using the model's types, bounds, patterns
and enums.

Run from anywhere in the repo:
    python3 tools/aws/regen_s3vectors_shapes.py
    python3 tools/aws/regen_s3vectors_shapes.py --check
"""
from __future__ import annotations

import sys
from pathlib import Path

import request_shapes

OUTPUT = request_shapes.REPO_ROOT / "src/main/resources/aws/s3vectors-request-shapes.json"
MODEL = Path("s3vectors/2025-07-15")

OPERATIONS = (
    "CreateIndex",
    "CreateVectorBucket",
    "PutVectorBucketDefaultIndexMode",
    "PutVectorBucketLogging",
    "QueryVectors",
    "UpdateIndexMode",
    "UpdateMetadataConfiguration",
)


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT,
                               description=__doc__, operations=OPERATIONS)


if __name__ == "__main__":
    sys.exit(main())
