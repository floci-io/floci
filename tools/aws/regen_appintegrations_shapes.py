#!/usr/bin/env python3
"""Vendor AppIntegrations request constraints from botocore's Apache-2.0 service model.

AppIntegrationsRequestShapes checks the operations listed here through RequestConstraintCheck using the
model's types, required members, bounds, patterns and enums.

Run from anywhere in the repo:
    python3 tools/aws/regen_appintegrations_shapes.py
    python3 tools/aws/regen_appintegrations_shapes.py --check
"""
from __future__ import annotations

import sys
from pathlib import Path

import request_shapes

OUTPUT = request_shapes.REPO_ROOT / "src/main/resources/aws/appintegrations-request-shapes.json"
MODEL = Path("appintegrations/2020-07-29")

OPERATIONS = (
    "CreateApplication",
    "CreateDataIntegrationAssociation",
    "DeleteApplication",
    "GetApplication",
    "ListApplicationAssociations",
    "ListApplications",
    "ListDataIntegrationAssociations",
    "UpdateApplication",
    "UpdateDataIntegrationAssociation",
)


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT,
                               description=__doc__, operations=OPERATIONS,
                               prepare=request_shapes.widen_partition_and_region)


if __name__ == "__main__":
    sys.exit(main())
