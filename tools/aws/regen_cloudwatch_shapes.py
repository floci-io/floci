#!/usr/bin/env python3
"""Vendor the request constraints of CloudWatch's anomaly detector operations and of a Contributor Insights rule's
definition and tags from botocore's Apache-2.0 service model.

CloudWatchRequestShapes checks the operations listed here through RequestConstraintCheck. The file also names the type of
every integer, boolean and timestamp member of the detector and rule operations, which is what the Query protocol, whose
values are all text, needs to read a request and write an answer.

Run from anywhere in the repo:
    python3 tools/aws/regen_cloudwatch_shapes.py
    python3 tools/aws/regen_cloudwatch_shapes.py --check
"""
from __future__ import annotations

import sys
from pathlib import Path

import request_shapes

OUTPUT = request_shapes.REPO_ROOT / "src/main/resources/aws/cloudwatch-request-shapes.json"
MODEL = Path("cloudwatch/2010-08-01")

OPERATIONS = ("DeleteAnomalyDetector", "DescribeAnomalyDetectors", "PutAnomalyDetector", "PutInsightRule")
# Contributor Insights answers for the members of these operations in its own words, so only their types are read.
TYPED_ONLY = ("DeleteInsightRules", "DescribeInsightRules", "DisableInsightRules", "EnableInsightRules")
# The members of PutInsightRule that Contributor Insights answers for in its own words, as it does for a required one that
# is missing, from the answers recorded in github.com/aws/aws-emulator-evaluation-suite, wire/cloudwatch. Only their type
# is checked here.
ANSWERED_BY_SERVICE = ("RuleName", "RuleState")
TYPES = {"integer", "boolean", "timestamp"}

# The order AWS lists the values of a violated enum in, from the same recordings.
ENUM_ORDER = {"AnomalyDetectorAdaptationSpeed": ["SLOW", "NORMAL", "FAST"]}


def prepare(model: dict) -> dict:
    # Read first: the timestamp members are dropped from the shapes below.
    types = member_types(model)
    shapes = dict(model["shapes"])
    name = model["operations"]["PutInsightRule"]["input"]["shape"]
    rule = shapes[name]
    shapes[name] = {**rule, "required": []}
    for member in ANSWERED_BY_SERVICE:
        shape = rule["members"][member]["shape"]
        shapes[shape] = {"type": shapes[shape]["type"]}
    prepared = {**model, "shapes": shapes, "memberTypes": types}
    request_shapes.order_enum_values(prepared, ENUM_ORDER, ENUM_ORDER)
    return request_shapes.drop_timestamp_members(prepared)


def member_types(model: dict) -> dict[str, str]:
    """The type of each integer, boolean and timestamp member the operations' requests and answers hold, by name."""
    shapes = model["shapes"]
    roots = [model["operations"][operation][side]["shape"]
             for operation in (*OPERATIONS, *TYPED_ONLY) for side in ("input", "output")]
    found: dict[str, str] = {}
    for name in request_shapes.reached(roots, lambda shape: request_shapes.referred(shapes[shape])):
        for member, spec in shapes[name].get("members", {}).items():
            kind = shapes[spec["shape"]]["type"]
            if kind not in TYPES:
                kind = "other"
            if found.setdefault(member, kind) != kind:
                raise SystemExit(f"{member} is a {found[member]} in one shape and a {kind} in another")
    return {member: kind for member, kind in sorted(found.items()) if kind in TYPES}


def readings(model: dict, document: dict) -> None:
    document["memberTypes"] = model["memberTypes"]


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT, description=__doc__,
                               operations=OPERATIONS, prepare=prepare, extend=readings)


if __name__ == "__main__":
    sys.exit(main())
