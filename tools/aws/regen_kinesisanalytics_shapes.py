#!/usr/bin/env python3
"""Vendor Managed Service for Apache Flink request constraints from botocore's Apache-2.0 service model.

KinesisAnalyticsRequestShapes checks the operations listed here through RequestConstraintCheck using
the model's types, required members, bounds and patterns. CreateApplication and UpdateApplication are
vendored in part: only the members of their logging options, VPC configurations and conditional token.

Run from anywhere in the repo:
    python3 tools/aws/regen_kinesisanalytics_shapes.py
    python3 tools/aws/regen_kinesisanalytics_shapes.py --check
"""
from __future__ import annotations

import sys
from pathlib import Path

import request_shapes

OUTPUT = request_shapes.REPO_ROOT / "src/main/resources/aws/kinesisanalytics-request-shapes.json"
MODEL = Path("kinesisanalyticsv2/2018-05-23")

OPERATIONS = (
    "AddApplicationCloudWatchLoggingOption",
    "AddApplicationVpcConfiguration",
    "CreateApplication",
    "DeleteApplicationCloudWatchLoggingOption",
    "DeleteApplicationVpcConfiguration",
    "DescribeApplicationVersion",
    "ListApplicationVersions",
    "UpdateApplication",
    "UpdateApplicationMaintenanceConfiguration",
)

# The members kept of the structures vendored in part.
KEPT = {
    "CreateApplicationRequest": ("ApplicationConfiguration", "CloudWatchLoggingOptions"),
    "ApplicationConfiguration": ("VpcConfigurations",),
    "UpdateApplicationRequest": ("ApplicationConfigurationUpdate", "CloudWatchLoggingOptionUpdates",
                                 "ConditionalToken"),
    "ApplicationConfigurationUpdate": ("VpcConfigurationUpdates",),
}


def prepare(model: dict) -> dict:
    for name, kept in KEPT.items():
        shape = model["shapes"][name]
        shape["members"] = {member: shape["members"][member] for member in kept}
        shape["required"] = [member for member in shape.get("required", []) if member in kept]
    return model


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT,
                               description=__doc__, operations=OPERATIONS, prepare=prepare)


if __name__ == "__main__":
    sys.exit(main())
