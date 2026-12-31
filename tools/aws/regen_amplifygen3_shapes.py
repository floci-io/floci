#!/usr/bin/env python3
"""Vendor the AWS Amplify Gen 3 request constraints from botocore's Apache-2.0 service model.

AmplifyGen3RequestShapes checks every request through RequestConstraintCheck using the model's types,
required members, bounds, patterns, enums and unions.

Run from anywhere in the repo:
    python3 tools/aws/regen_amplifygen3_shapes.py
    python3 tools/aws/regen_amplifygen3_shapes.py --check
"""
from __future__ import annotations

import sys
from pathlib import Path

import request_shapes

OUTPUT = request_shapes.REPO_ROOT / "src/main/resources/aws/amplifygen3-request-shapes.json"
MODEL = Path("amplifygen3/2025-09-18")
# The order AWS's recorded refusals list these values in, which the model does not. The other enums have no recording
# and keep the model's.
ENUM_ORDER = {
    "EnvironmentRolePermissionMode": ["FULL", "SCOPED"],
    "PlanTier": ["PRO", "BASIC"],
}


def prepare(model: dict) -> dict:
    request_shapes.order_enum_values(model, ENUM_ORDER, ENUM_ORDER)
    return model


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT, description=__doc__,
                               constraints=True, union=True, prepare=prepare)


if __name__ == "__main__":
    sys.exit(main())
