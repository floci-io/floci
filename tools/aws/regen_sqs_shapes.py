#!/usr/bin/env python3
"""Regenerate SQS request shapes from botocore for JSON deserialization checks.

GetQueueUrl checks its modeled string members before interpreting queue names or owners.
Run with --check to verify the vendored model without rewriting it.
"""
from __future__ import annotations

import sys
from pathlib import Path

import request_shapes

OUTPUT = request_shapes.REPO_ROOT / "src/main/resources/aws/sqs-request-shapes.json"
MODEL = Path("sqs/2012-11-05")


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT, description=__doc__)


if __name__ == "__main__":
    sys.exit(main())
