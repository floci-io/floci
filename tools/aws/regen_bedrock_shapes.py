#!/usr/bin/env python3
"""Vendor the Bedrock guardrail write and batch inference requests' constraints from botocore's Apache-2.0 service model.

BedrockRequestShapes checks CreateGuardrail and UpdateGuardrail, the update with the identifier its path binds, and
the model invocation job requests through RequestConstraintCheck using the model's types, required members, bounds, patterns and enums. The shapes
the model marks `sensitive` keep that mark, so a list of structures is quoted without their values.

Run from anywhere in the repo:
    python3 tools/aws/regen_bedrock_shapes.py
    python3 tools/aws/regen_bedrock_shapes.py --check
"""
from __future__ import annotations

import sys
from pathlib import Path

import request_shapes

OUTPUT = request_shapes.REPO_ROOT / "src/main/resources/aws/bedrock-request-shapes.json"
MODEL = Path("bedrock/2023-04-20")
OPERATIONS = ("CreateGuardrail", "UpdateGuardrail", "CreateModelInvocationJob", "GetModelInvocationJob",
              "ListModelInvocationJobs", "StopModelInvocationJob")


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT,
                               description=__doc__, operations=OPERATIONS, sensitive=True)


if __name__ == "__main__":
    sys.exit(main())
