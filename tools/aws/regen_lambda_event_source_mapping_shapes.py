#!/usr/bin/env python3
"""Vendor Lambda event source mapping request-body constraints from the pinned botocore service model.

URI, query and header members are transport inputs, outside the JSON body checked by
LambdaEventSourceMappingRequestShapes. The modeled body constraints of the two operations stay in
the generated resource.
"""
from __future__ import annotations

import sys
from pathlib import Path

import request_shapes

OUTPUT = request_shapes.REPO_ROOT / "src/main/resources/aws/lambda-event-source-mapping-request-shapes.json"
MODEL = Path("lambda/2015-03-31")
OPERATIONS = ("CreateEventSourceMapping", "UpdateEventSourceMapping")


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT, description=__doc__,
                               operations=OPERATIONS, prepare=request_shapes.body_members(OPERATIONS))


if __name__ == "__main__":
    sys.exit(main())
