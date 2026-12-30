#!/usr/bin/env python3
"""Vendor the constraints of the WAFv2 API key requests from botocore's Apache-2.0 service model.

WafV2ApiKeyRequestShapes checks the operations listed here through RequestConstraintCheck using the model's types,
required members, bounds, patterns and enums.

Run from anywhere in the repo:
    python3 tools/aws/regen_wafv2_api_key_shapes.py
    python3 tools/aws/regen_wafv2_api_key_shapes.py --check
"""
from __future__ import annotations

import sys
from pathlib import Path

import request_shapes

OUTPUT = request_shapes.REPO_ROOT / "src/main/resources/aws/wafv2-api-key-request-shapes.json"
MODEL = Path("wafv2/2019-07-29")

OPERATIONS = (
    "CreateAPIKey",
    "DeleteAPIKey",
    "GetDecryptedAPIKey",
    "ListAPIKeys",
)


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT,
                               description=__doc__, operations=OPERATIONS)


if __name__ == "__main__":
    sys.exit(main())
