#!/usr/bin/env python3
"""Vendor the AWS Amplify request constraints from botocore's Apache-2.0 service model.

AmplifyRequestShapes checks every Amplify request through RequestConstraintCheck using the model's types, required
members, bounds, patterns and enums. The shapes the model marks `sensitive` keep that mark, so a violation does not
quote their value. Two enums are written in the order AWS lists them in a violation (`ENUM_ORDERS`).

Run from anywhere in the repo:
    python3 tools/aws/regen_amplify_shapes.py
    python3 tools/aws/regen_amplify_shapes.py --check
"""
from __future__ import annotations

import sys
from pathlib import Path

import request_shapes

OUTPUT = request_shapes.REPO_ROOT / "src/main/resources/aws/amplify-request-shapes.json"
MODEL = Path("amplify/2017-07-25")

# AWS's answers as recorded by aws/aws-emulator-evaluation-suite: `Platform` in
# wire/amplify/afs-traj-create-app-request-mistakes.json, `Stage` in
# wire/amplify/afs-traj-branch-before-deploy-and-retry.json. An enum with no recording keeps the model's order.
ENUM_ORDERS = {
    "Platform": ["WEB_COMPUTE", "WEB_DYNAMIC", "WEB"],
    "Stage": ["EXPERIMENTAL", "BETA", "PULL_REQUEST", "PRODUCTION", "DEVELOPMENT"],
}


def prepare(model: dict) -> dict:
    """The model for every partition, with the enums of `ENUM_ORDERS` in the order AWS lists them."""
    model = request_shapes.widen_partition_and_region(model)
    for name, order in ENUM_ORDERS.items():
        declared = model["shapes"][name]["enum"]
        if sorted(declared) != sorted(order):
            raise SystemExit(f"{name} declares {declared}, not the values of {order}: its recorded order is stale")
        model["shapes"][name]["enum"] = order
    return model


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT, description=__doc__,
                               constraints=True, sensitive=True, prepare=prepare)


if __name__ == "__main__":
    sys.exit(main())
