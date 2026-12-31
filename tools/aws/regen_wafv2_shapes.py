#!/usr/bin/env python3
"""Regenerate src/main/resources/aws/wafv2-request-shapes.json from botocore's WAFv2 model.

The check (`WafV2RequestShapes`) holds the `EntityName` members of the operations Floci serves to the model's
length and pattern. `prepare` leaves every other member out of those operations' inputs, so the check reads
nothing else of a request.

Run from anywhere in the repo:
    python3 tools/aws/regen_wafv2_shapes.py            # rewrite the vendored file in place
    python3 tools/aws/regen_wafv2_shapes.py --check    # exit 1 when the vendored file is stale
"""
from __future__ import annotations

import sys
from pathlib import Path

import request_shapes
from request_shapes import REPO_ROOT

OUTPUT = REPO_ROOT / "src/main/resources/aws/wafv2-request-shapes.json"
MODEL = Path("wafv2/2019-07-29")
OPERATIONS = tuple(verb + entity
                   for entity in ("WebACL", "IPSet", "RegexPatternSet", "RuleGroup")
                   for verb in ("Create", "Get", "Update", "Delete"))


def prepare(model: dict) -> dict:
    """The model with each operation's input reduced to its `EntityName` members, none of them required."""
    for name in OPERATIONS:
        shape = model["shapes"][model["operations"][name]["input"]["shape"]]
        shape["members"] = {k: v for k, v in shape["members"].items() if v["shape"] == "EntityName"}
        shape.pop("required", None)
    return model


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT,
                               description=__doc__, operations=OPERATIONS, prepare=prepare)


if __name__ == "__main__":
    sys.exit(main())
