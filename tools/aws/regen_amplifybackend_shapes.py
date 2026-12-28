#!/usr/bin/env python3
"""Vendor the AWS Amplify Backend request constraints from botocore's Apache-2.0 service model.

AmplifyBackendRequestShapes checks every request through RequestConstraintCheck using the model's types,
required members, bounds, patterns and enums.

Run from anywhere in the repo:
    python3 tools/aws/regen_amplifybackend_shapes.py
    python3 tools/aws/regen_amplifybackend_shapes.py --check
"""
from __future__ import annotations

import sys
from pathlib import Path

import request_shapes

OUTPUT = request_shapes.REPO_ROOT / "src/main/resources/aws/amplifybackend-request-shapes.json"
MODEL = Path("amplifybackend/2020-08-11")


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT, description=__doc__,
                               constraints=True, prepare=request_shapes.name_members_as_sent)


if __name__ == "__main__":
    sys.exit(main())
