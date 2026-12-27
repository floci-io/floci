#!/usr/bin/env python3
"""Vendor every DynamoDB Streams operation's request shapes and constraints from botocore.

Every Streams operation checks the JSON types of its members before anything else, and GetShardIterator checks
its members' constraints through RequestConstraintCheck. Each enum lists its values in the order AWS answers in.
Run with --check to verify the vendored model without rewriting it.
"""
from __future__ import annotations

import sys
from pathlib import Path

import request_shapes

OUTPUT = request_shapes.REPO_ROOT / "src/main/resources/aws/dynamodbstreams-request-shapes.json"
MODEL = Path("dynamodbstreams/2012-08-10")

# The order AWS lists the values of a violated enum in, measured in us-east-1. It is not the model's.
ENUM_ORDER = {
    "ShardIteratorType": ["AFTER_SEQUENCE_NUMBER", "LATEST", "AT_TIMESTAMP", "AT_SEQUENCE_NUMBER", "TRIM_HORIZON"],
}


def prepare(model: dict) -> dict:
    """The model with the values of each enum in ENUM_ORDER in the order AWS answers in."""
    for name, order in ENUM_ORDER.items():
        shape = model["shapes"][name]
        if sorted(order) != sorted(shape["enum"]):
            raise SystemExit(f"error: the model's values of {name} are {shape['enum']}, not the measured {order}")
        shape["enum"] = list(order)
    return model


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT, description=__doc__,
                               constraints=True, prepare=prepare)


if __name__ == "__main__":
    sys.exit(main())
