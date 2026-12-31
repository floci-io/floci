#!/usr/bin/env python3
"""Vendor the Cognito Identity constraints of the operations on identities from botocore's Apache-2.0 service model.

CognitoIdentityRequestShapes checks the operations listed here through RequestConstraintCheck using the model's
types, required members, bounds and patterns.

Run from anywhere in the repo:
    python3 tools/aws/regen_cognito_identity_shapes.py
    python3 tools/aws/regen_cognito_identity_shapes.py --check
"""
from __future__ import annotations

import sys
from pathlib import Path

import request_shapes

OUTPUT = request_shapes.REPO_ROOT / "src/main/resources/aws/cognito-identity-request-shapes.json"
MODEL = Path("cognito-identity/2014-06-30")

OPERATIONS = (
    "DeleteIdentities",
    "DescribeIdentity",
    "GetCredentialsForIdentity",
    "GetOpenIdToken",
    "ListIdentities",
    "LookupDeveloperIdentity",
    "MergeDeveloperIdentities",
    "UnlinkDeveloperIdentity",
    "UnlinkIdentity",
)


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT,
                               description=__doc__, operations=OPERATIONS)


if __name__ == "__main__":
    sys.exit(main())
