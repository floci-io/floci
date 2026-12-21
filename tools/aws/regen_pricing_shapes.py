#!/usr/bin/env python3
"""Vendor the Price List Service request constraints from botocore's Apache-2.0 service model.

PricingRequestShapes reads each operation's modeled MaxResults range from it, which bounds a request's page.

Run from anywhere in the repo:
    python3 tools/aws/regen_pricing_shapes.py
    python3 tools/aws/regen_pricing_shapes.py --check
"""
from __future__ import annotations

import sys
from pathlib import Path

import request_shapes

OUTPUT = request_shapes.REPO_ROOT / "src/main/resources/aws/pricing-request-shapes.json"
MODEL = Path("pricing/2017-10-15")


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT,
                               description=__doc__, constraints=True)


if __name__ == "__main__":
    sys.exit(main())
