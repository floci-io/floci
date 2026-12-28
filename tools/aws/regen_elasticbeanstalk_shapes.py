#!/usr/bin/env python3
"""Vendor Elastic Beanstalk request constraints from botocore's Apache-2.0 service model.

ElasticBeanstalkRequestShapes checks the operations listed here through QueryConstraintCheck using the
model's required members, bounds and patterns.

Run from anywhere in the repo:
    python3 tools/aws/regen_elasticbeanstalk_shapes.py
    python3 tools/aws/regen_elasticbeanstalk_shapes.py --check
"""
from __future__ import annotations

import sys
from pathlib import Path

import request_shapes

OUTPUT = request_shapes.REPO_ROOT / "src/main/resources/aws/elasticbeanstalk-request-shapes.json"
MODEL = Path("elasticbeanstalk/2010-12-01")

OPERATIONS = (
    "CreateConfigurationTemplate",
    "DeleteConfigurationTemplate",
    "ListTagsForResource",
    "UpdateApplicationResourceLifecycle",
    "UpdateApplicationVersion",
    "UpdateConfigurationTemplate",
    "UpdateTagsForResource",
)


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT,
                               description=__doc__, operations=OPERATIONS)


if __name__ == "__main__":
    sys.exit(main())
