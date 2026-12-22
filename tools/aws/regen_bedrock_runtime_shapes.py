#!/usr/bin/env python3
"""Vendor the Bedrock Runtime ApplyGuardrail request's constraints from botocore's Apache-2.0 service model.

ApplyGuardrailService checks ApplyGuardrail, with the identifier and version its path binds, through
RequestConstraintCheck using the model's types, required members, bounds, patterns, enums and unions.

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
OPERATIONS = ("ApplyGuardrail",)


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT,
                               description=__doc__, operations=OPERATIONS, sensitive=True, union=True)


if __name__ == "__main__":
    sys.exit(main())
