#!/usr/bin/env python3
"""Vendor the Control Catalog request constraints from botocore's Apache-2.0 service model.

ControlCatalogRequestShapes checks the requests of the operations listing the catalog's domains, objectives and common
controls through RequestConstraintCheck, using the model's types, bounds and patterns.

Run from anywhere in the repo:
    python3 tools/aws/regen_control_catalog_shapes.py
    python3 tools/aws/regen_control_catalog_shapes.py --check
"""
from __future__ import annotations

import sys
from pathlib import Path

import request_shapes

OUTPUT = request_shapes.REPO_ROOT / "src/main/resources/aws/control-catalog-request-shapes.json"
MODEL = Path("controlcatalog/2018-05-10")

OPERATIONS = (
    "GetControl",
    "ListCommonControls",
    "ListControlMappings",
    "ListControls",
    "ListDomains",
    "ListObjectives",
)

# The order AWS lists the values of the violated enum in, from the answer recorded in
# github.com/aws/aws-emulator-evaluation-suite, behavioral/controlcatalog.
ENUM_ORDER = {"MappingType": ["RELATED_CONTROL", "COMMON_CONTROL", "FRAMEWORK"]}


def prepare(model: dict) -> dict:
    request_shapes.order_enum_values(model, ENUM_ORDER, ENUM_ORDER)
    return model


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT, description=__doc__,
                               operations=OPERATIONS, prepare=prepare)


if __name__ == "__main__":
    sys.exit(main())
