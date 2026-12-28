#!/usr/bin/env python3
"""Vendor the constraints of SES v2's multi-region endpoint requests from botocore's Apache-2.0 service model.

SesMultiRegionEndpointRequestShapes checks the operations listed here through RequestConstraintCheck using the
model's required members, bounds and patterns. ListMultiRegionEndpoints is left to SesListPaging, as every SES list is.

Run from anywhere in the repo:
    python3 tools/aws/regen_sesv2_multi_region_endpoint_shapes.py
    python3 tools/aws/regen_sesv2_multi_region_endpoint_shapes.py --check
"""
from __future__ import annotations

import sys
from pathlib import Path

import request_shapes

OUTPUT = request_shapes.REPO_ROOT / "src/main/resources/aws/sesv2-multi-region-endpoint-request-shapes.json"
MODEL = Path("sesv2/2019-09-27")

OPERATIONS = (
    "CreateMultiRegionEndpoint",
    "DeleteMultiRegionEndpoint",
    "GetMultiRegionEndpoint",
)


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT,
                               description=__doc__, operations=OPERATIONS)


if __name__ == "__main__":
    sys.exit(main())
