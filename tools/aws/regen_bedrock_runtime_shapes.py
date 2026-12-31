#!/usr/bin/env python3
"""Vendor the Bedrock Runtime ApplyGuardrail and InvokeModel requests' constraints from botocore's Apache-2.0 service
model.

ApplyGuardrailService checks ApplyGuardrail, with the identifier and version its path binds, through
RequestConstraintCheck using the model's types, required members, bounds, patterns, enums and unions.
InvokeModelRequestShapes checks the trace header of InvokeModel and InvokeModelWithResponseStream the same way.

Run from anywhere in the repo:
    python3 tools/aws/regen_bedrock_runtime_shapes.py
    python3 tools/aws/regen_bedrock_runtime_shapes.py --check
"""
from __future__ import annotations

import sys
from pathlib import Path

import request_shapes

OUTPUT = request_shapes.REPO_ROOT / "src/main/resources/aws/bedrock-runtime-request-shapes.json"
MODEL = Path("bedrock-runtime/2023-09-30")
OPERATIONS = ("ApplyGuardrail", "InvokeModel", "InvokeModelWithResponseStream")

# The order AWS lists the values of a violated enum in. It is not the model's (aws-emulator-evaluation-suite check
# invoke-model-with-response-stream-trace-value-outside-enum-rejected).
ENUM_ORDER = {
    "Trace": ["ENABLED", "ENABLED_FULL", "DISABLED"],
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
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT,
                               description=__doc__, operations=OPERATIONS, sensitive=True, union=True,
                               prepare=prepare)


if __name__ == "__main__":
    sys.exit(main())
