#!/usr/bin/env python3
"""Vendor API Gateway CreateStage request constraints from botocore's service model.

The body-only API Gateway shape file keeps member types and drops enums. UpdateStage carries a
stage's cache size as a patch value, so it reads the `CacheClusterSize` enum from CreateStage's
`cacheClusterSize` here, the sizes AWS offers.
"""
from __future__ import annotations

import sys
from pathlib import Path

import request_shapes

OUTPUT = request_shapes.REPO_ROOT / "src/main/resources/aws/apigateway-stage-request-shapes.json"
MODEL = Path("apigateway/2015-07-09")
OPERATIONS = ("CreateStage",)


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT,
                               description=__doc__, operations=OPERATIONS)


if __name__ == "__main__":
    sys.exit(main())
