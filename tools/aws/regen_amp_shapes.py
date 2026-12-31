#!/usr/bin/env python3
"""Vendor every Amazon Managed Service for Prometheus operation's request constraints from botocore's Apache-2.0
service model.

ApsRequestShapes checks each request through RequestConstraintCheck using the model's types, required members,
bounds, patterns, enums and unions. The file also names the members each operation carries in the query string.

Run from anywhere in the repo:
    python3 tools/aws/regen_amp_shapes.py
    python3 tools/aws/regen_amp_shapes.py --check
"""
from __future__ import annotations

import sys
from pathlib import Path

import request_shapes

OUTPUT = request_shapes.REPO_ROOT / "src/main/resources/aws/amp-request-shapes.json"
MODEL = Path("amp/2020-08-01")


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT,
                               description=__doc__, constraints=True, query=True, union=True)


if __name__ == "__main__":
    sys.exit(main())
