#!/usr/bin/env python3
"""Vendor BCM Pricing Calculator request constraints from botocore's Apache-2.0 service model.

BcmPricingCalculatorRequestShapes checks the operations listed here through RequestConstraintCheck using the model's
types, required members, bounds, patterns and enums. BcmPricingCalculatorJsonHandler reads the timestamps.

Run from anywhere in the repo:
    python3 tools/aws/regen_bcm_pricing_calculator_shapes.py
    python3 tools/aws/regen_bcm_pricing_calculator_shapes.py --check
"""
from __future__ import annotations

import sys
from pathlib import Path

import request_shapes

OUTPUT = request_shapes.REPO_ROOT / "src/main/resources/aws/bcm-pricing-calculator-request-shapes.json"
MODEL = Path("bcm-pricing-calculator/2024-06-19")

OPERATIONS = (
    "BatchCreateWorkloadEstimateUsage",
    "BatchDeleteWorkloadEstimateUsage",
    "BatchUpdateWorkloadEstimateUsage",
    "CreateWorkloadEstimate",
    "DeleteWorkloadEstimate",
    "GetPreferences",
    "GetWorkloadEstimate",
    "ListTagsForResource",
    "ListWorkloadEstimateUsage",
    "ListWorkloadEstimates",
    "TagResource",
    "UntagResource",
    "UpdatePreferences",
    "UpdateWorkloadEstimate",
)


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT,
                               description=__doc__, operations=OPERATIONS,
                               prepare=request_shapes.drop_timestamp_members)


if __name__ == "__main__":
    sys.exit(main())
