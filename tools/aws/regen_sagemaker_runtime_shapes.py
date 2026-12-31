#!/usr/bin/env python3
"""Vendor SageMaker Runtime request constraints from botocore's Apache-2.0 service model.

SageMakerRequestShapes checks InvokeEndpointAsync through RequestConstraintCheck using the model's
types, required members, bounds and patterns, header members included.

Run from anywhere in the repo:
    python3 tools/aws/regen_sagemaker_runtime_shapes.py
    python3 tools/aws/regen_sagemaker_runtime_shapes.py --check
"""
from __future__ import annotations

import sys
from pathlib import Path

import request_shapes

OUTPUT = request_shapes.REPO_ROOT / "src/main/resources/aws/sagemaker-runtime-request-shapes.json"
MODEL = Path("sagemaker-runtime/2017-05-13")
OPERATIONS = ("InvokeEndpointAsync",)


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT,
                               description=__doc__, operations=OPERATIONS, sensitive=True)


if __name__ == "__main__":
    sys.exit(main())
