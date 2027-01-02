#!/usr/bin/env python3
"""Vendor the constraints of a SageMaker endpoint configuration's AsyncInferenceConfig from botocore.

SageMakerRequestShapes checks that member of CreateEndpointConfig through RequestConstraintCheck,
from botocore's Apache-2.0 service model. The other members keep the checks SageMakerService makes.

Run from anywhere in the repo:
    python3 tools/aws/regen_sagemaker_endpoint_config_shapes.py
    python3 tools/aws/regen_sagemaker_endpoint_config_shapes.py --check
"""
from __future__ import annotations

import sys
from pathlib import Path

import request_shapes

OUTPUT = request_shapes.REPO_ROOT / "src/main/resources/aws/sagemaker-endpoint-config-request-shapes.json"
MODEL = Path("sagemaker/2017-07-24")
OPERATIONS = ("CreateEndpointConfig",)
PREPARE = request_shapes.only_member("CreateEndpointConfig", "AsyncInferenceConfig")


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT,
                               description=__doc__, operations=OPERATIONS,
                               prepare=PREPARE)


if __name__ == "__main__":
    sys.exit(main())
