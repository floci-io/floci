#!/usr/bin/env python3
"""Vendor Cognito user pools request constraints from botocore's Apache-2.0 service model.

CognitoRequestShapes checks the operations listed here through RequestConstraintCheck using the model's
types, required members, bounds, patterns and enums.

Run from anywhere in the repo:
    python3 tools/aws/regen_cognito_shapes.py
    python3 tools/aws/regen_cognito_shapes.py --check
"""
from __future__ import annotations

import sys
from pathlib import Path

import request_shapes

OUTPUT = request_shapes.REPO_ROOT / "src/main/resources/aws/cognito-request-shapes.json"
MODEL = Path("cognito-idp/2016-04-18")

OPERATIONS = (
    "CreateTerms",
    "DeleteTerms",
    "DescribeRiskConfiguration",
    "DescribeTerms",
    "DescribeTermsByClient",
    "GetUICustomization",
    "ListTerms",
    "SetRiskConfiguration",
    "SetUICustomization",
    "UpdateTerms",
)

# AWS's recorded refusal of an unlisted language (aws-emulator-evaluation-suite,
# check_create_terms_unknown_language_link_key_rejected) quotes the model's languages in another order.
QUOTED_PATTERNS = {
    "LanguageIdType": "^cognito:(default|english|french|spanish|german|bahasa-indonesia|italian|japanese|korean|"
                      "portuguese-brazil|chinese-(simplified|traditional)|dutch)$",
}


def prepare(model: dict) -> dict:
    """The model without its blobs, which the service decodes itself, and with the patterns AWS quotes."""
    model = request_shapes.drop_blob_and_timestamp_members(model)
    shapes = dict(model["shapes"])
    for name, pattern in QUOTED_PATTERNS.items():
        shapes[name] = {**shapes[name], "quotedPattern": pattern}
    return {**model, "shapes": shapes}


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT,
                               description=__doc__, operations=OPERATIONS, prepare=prepare)


if __name__ == "__main__":
    sys.exit(main())
