#!/usr/bin/env python3
"""Vendor Marketplace Reporting request constraints from botocore's Apache-2.0 service model.

MarketplaceReportingRequestShapes checks the data subscription operations listed here through
RequestConstraintCheck using the model's types, required members, bounds, patterns and enums.

Run from anywhere in the repo:
    python3 tools/aws/regen_marketplace_reporting_shapes.py
    python3 tools/aws/regen_marketplace_reporting_shapes.py --check
"""
from __future__ import annotations

import sys
from pathlib import Path

import request_shapes

OUTPUT = request_shapes.REPO_ROOT / "src/main/resources/aws/marketplace-reporting-request-shapes.json"
MODEL = Path("marketplace-reporting/2018-05-10")

OPERATIONS = (
    "CreateDataSubscription",
    "DeleteDataSubscription",
    "GetDataSubscription",
    "ListDataSubscriptions",
    "ListTagsForResource",
    "TagResource",
    "UntagResource",
)


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT,
                               description=__doc__, operations=OPERATIONS)


if __name__ == "__main__":
    sys.exit(main())
