#!/usr/bin/env python3
"""Vendor the Step Functions request constraints from botocore's Apache-2.0 service model.

StepFunctionsRequestShapes words the constraints a start request breaks through RequestConstraintCheck.

Run from anywhere in the repo:
    python3 tools/aws/regen_stepfunctions_shapes.py
    python3 tools/aws/regen_stepfunctions_shapes.py --check
"""
from __future__ import annotations

import sys
from pathlib import Path

import request_shapes

OUTPUT = request_shapes.REPO_ROOT / "src/main/resources/aws/stepfunctions-request-shapes.json"
MODEL = Path("stepfunctions/2016-11-23")


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT,
                               description=__doc__, constraints=True, sensitive=True)


if __name__ == "__main__":
    sys.exit(main())
