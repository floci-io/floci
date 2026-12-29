#!/usr/bin/env python3
"""Vendor the Route 53 CIDR collection request constraints from botocore's Apache-2.0 service model.

Route53RequestShapes reads the XML bodies of CreateCidrCollection and ChangeCidrCollection by these shapes and checks
the identifiers and query parameters of the other CIDR operations. Beside the constraints, each list names the element
its items are sent in and each input names the members sent outside the body.

Run from anywhere in the repo:
    python3 tools/aws/regen_route53_shapes.py
    python3 tools/aws/regen_route53_shapes.py --check
"""
from __future__ import annotations

import sys
from pathlib import Path

import request_shapes

OUTPUT = request_shapes.REPO_ROOT / "src/main/resources/aws/route53-request-shapes.json"
MODEL = Path("route53/2013-04-01")

OPERATIONS = (
    "ChangeCidrCollection",
    "CreateCidrCollection",
    "DeleteCidrCollection",
    "ListCidrBlocks",
    "ListCidrCollections",
    "ListCidrLocations",
    "ListTagsForResources",
)


def add_xml_names(model: dict, document: dict) -> None:
    """Names the element of each list's items, and the members of each input sent outside the body."""
    for name, kept in document["shapes"].items():
        shape = model["shapes"][name]
        if shape["type"] == "list":
            kept["element"] = shape["member"].get("locationName", "member")
        located = [member for member, spec in shape.get("members", {}).items() if "location" in spec]
        if located:
            kept["located"] = located


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT, description=__doc__,
                               operations=OPERATIONS, extend=add_xml_names)


if __name__ == "__main__":
    sys.exit(main())
