#!/usr/bin/env python3
"""Regenerate src/main/resources/aws/events-request-shapes.json from botocore's EventBridge model.

`EventBridgeRequestShapes` checks a PutEvents request against its input shape through the shared
`RequestShapeCheck` before the operation reads it, so an entry's `Source` or `DetailType` given as a
structure or a list fails the request where it was read as an empty string, which no IAM condition
key carried. That check needs the body shapes, so this script keeps only what it reads: the input
shape of every operation and, for every shape reachable from one, its type and the shapes of its
members, list elements or map values.

The model is botocore's `events/2015-10-07/service-2.json` (Apache-2.0,
https://github.com/boto/botocore). It is located, in order, at `--botocore-data`, the
`local/aws/botocore` checkout, then the installed `botocore` package, which `requirements.txt`
pins so CI regenerates the same bytes.

Run from anywhere in the repo:
    python3 tools/aws/regen_events_shapes.py            # rewrite the vendored file in place
    python3 tools/aws/regen_events_shapes.py --check    # exit 1 when the vendored file is stale
"""
from __future__ import annotations

import sys
from pathlib import Path

import request_shapes

OUTPUT = request_shapes.REPO_ROOT / "src/main/resources/aws/events-request-shapes.json"
MODEL = Path("events/2015-10-07")


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT, description=__doc__)


if __name__ == "__main__":
    sys.exit(main())
