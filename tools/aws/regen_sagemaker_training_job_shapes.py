#!/usr/bin/env python3
"""Vendor the constraints of a SageMaker training job's Environment from botocore.

SageMakerRequestShapes checks that member of CreateTrainingJob through RequestConstraintCheck,
from botocore's Apache-2.0 service model. The other members keep the checks SageMakerService makes.

Run from anywhere in the repo:
    python3 tools/aws/regen_sagemaker_training_job_shapes.py
    python3 tools/aws/regen_sagemaker_training_job_shapes.py --check
"""
from __future__ import annotations

import sys
from pathlib import Path

import request_shapes

OUTPUT = request_shapes.REPO_ROOT / "src/main/resources/aws/sagemaker-training-job-request-shapes.json"
MODEL = Path("sagemaker/2017-07-24")
OPERATIONS = ("CreateTrainingJob",)
PREPARE = request_shapes.only_member("CreateTrainingJob", "Environment")


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT,
                               description=__doc__, operations=OPERATIONS,
                               prepare=PREPARE)


if __name__ == "__main__":
    sys.exit(main())
