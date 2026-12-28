#!/usr/bin/env python3
"""Vendor CodeBuild request constraints from botocore's Apache-2.0 service model.

CodeBuildRequestShapes checks the operations listed here through RequestConstraintCheck using the model's types,
required members, bounds, patterns and enums. The file regen_codebuild_shapes.py writes keeps the types alone, of every
operation.

AWS lists a project's visibilities in another order than the model: "Member must satisfy enum value set: [PRIVATE,
PUBLIC_READ]" is recorded of UpdateProjectVisibility.

Run from anywhere in the repo:
    python3 tools/aws/regen_codebuild_constraint_shapes.py
    python3 tools/aws/regen_codebuild_constraint_shapes.py --check
"""
from __future__ import annotations

import sys
from pathlib import Path

import request_shapes

OUTPUT = request_shapes.REPO_ROOT / "src/main/resources/aws/codebuild-request-constraints.json"
MODEL = Path("codebuild/2016-10-06")

OPERATIONS = (
    "BatchDeleteBuilds",
    "CreateWebhook",
    "DeleteResourcePolicy",
    "DeleteWebhook",
    "GetResourcePolicy",
    "InvalidateProjectCache",
    "PutResourcePolicy",
    "UpdateProjectVisibility",
    "UpdateWebhook",
)

ENUM_ORDER = {"ProjectVisibilityType": ["PRIVATE", "PUBLIC_READ"]}


def prepare(model: dict) -> dict:
    request_shapes.order_enum_values(model, ENUM_ORDER, ENUM_ORDER)
    return model


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT,
                               description=__doc__, operations=OPERATIONS, prepare=prepare)


if __name__ == "__main__":
    sys.exit(main())
