#!/usr/bin/env python3
"""Vendor Lambda's request-body constraints from the pinned botocore service model, every operation's.

URI, query and header members are transport inputs, outside the JSON body the checks read:
LambdaEventSourceMappingRequestShapes, an event source mapping's members, and LambdaLayerPolicyService, the members of
a layer version's permission, among them the one action it may grant.
"""
from __future__ import annotations

import sys
from pathlib import Path

import request_shapes

OUTPUT = request_shapes.REPO_ROOT / "src/main/resources/aws/lambda-request-shapes.json"
MODEL = Path("lambda/2015-03-31")


def body_members(model: dict) -> dict:
    """The model with every operation's input reduced to the members carried in the JSON body."""
    return request_shapes.body_members(tuple(model["operations"]))(model)


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT, description=__doc__,
                               constraints=True, prepare=body_members)


if __name__ == "__main__":
    sys.exit(main())
