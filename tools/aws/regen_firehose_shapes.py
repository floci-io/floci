#!/usr/bin/env python3
"""Vendor the Firehose HTTP endpoint destination request constraints from botocore's Apache-2.0 service model.

`FirehoseRequestShapes` checks the HTTP endpoint destination of CreateDeliveryStream and UpdateDestination
through the shared `RequestConstraintCheck`: member types, required members, lengths and counts, patterns,
ranges and enum values, as the model states them.

Run from anywhere in the repo:
    python3 tools/aws/regen_firehose_shapes.py            # rewrite the vendored file in place
    python3 tools/aws/regen_firehose_shapes.py --check    # exit 1 when the vendored file is stale
"""
from __future__ import annotations

import sys
from pathlib import Path

import request_shapes
from request_shapes import REPO_ROOT

OUTPUT = REPO_ROOT / "src/main/resources/aws/firehose-request-shapes.json"
MODEL = Path("firehose/2015-08-04")
OPERATIONS = ("CreateDeliveryStream", "UpdateDestination")


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT,
                               description=__doc__, operations=OPERATIONS, sensitive=True)


if __name__ == "__main__":
    sys.exit(main())
