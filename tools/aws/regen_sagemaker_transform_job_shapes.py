#!/usr/bin/env python3
"""Vendor the request constraints of SageMaker's transform job operations from botocore.

SageMakerRequestShapes checks those requests through RequestConstraintCheck, from botocore's
Apache-2.0 service model. ListTransformJobs' timestamps are read by SageMakerTransformService.

Run from anywhere in the repo:
    python3 tools/aws/regen_sagemaker_transform_job_shapes.py
    python3 tools/aws/regen_sagemaker_transform_job_shapes.py --check
"""
from __future__ import annotations

import sys
from pathlib import Path

import request_shapes

OUTPUT = request_shapes.REPO_ROOT / "src/main/resources/aws/sagemaker-transform-job-request-shapes.json"
MODEL = Path("sagemaker/2017-07-24")
OPERATIONS = ("CreateTransformJob", "DescribeTransformJob", "ListTransformJobs", "StopTransformJob")


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT,
                               description=__doc__, operations=OPERATIONS,
                               prepare=request_shapes.drop_timestamp_members)


if __name__ == "__main__":
    sys.exit(main())
