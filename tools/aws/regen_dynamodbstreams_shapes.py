#!/usr/bin/env python3
"""Regenerate DynamoDB Streams request shapes from botocore for JSON deserialization checks.

Every Streams operation checks the JSON types of its members before anything else.
Run with --check to verify the vendored model without rewriting it.
"""
from __future__ import annotations

import sys
from pathlib import Path

import request_shapes

OUTPUT = request_shapes.REPO_ROOT / "src/main/resources/aws/dynamodbstreams-request-shapes.json"
MODEL = Path("dynamodbstreams/2012-08-10")


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT, description=__doc__)


if __name__ == "__main__":
    sys.exit(main())
