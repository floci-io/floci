#!/usr/bin/env python3
"""Vendor IAM request constraints from botocore's Apache-2.0 service model, with what AWS's evaluation suite records IAM
answering a member breaking one.

`IamRequestShapes` checks every operation the model gives a request against the vendored file through the shared
`QueryConstraintCheck`: required members, lengths, patterns and enum values, as the model states them. What IAM answers
a member breaking one is read from src/main/resources/aws/iam-validation-answers.json (tools/aws/validation_answers.py):
the order it lists an enum's values in and the pattern text it quotes, in the shapes; and, under `answers`, that it
answers a list of scalars as a whole, the lists whose members it holds not null, whether each operation it is recorded
answering writes the value beside the member, the sentence each operation answers a member breaking its pattern with,
where it has one, and what each operation answers a list sent empty with, where it answers one in its own error. Under
`outputBounds`, the bounds the model declares on each operation's top-level output members, which IAM holds what it
answers to.

Run from anywhere in the repo:
    python3 tools/aws/regen_iam_shapes.py            # rewrite the vendored file in place
    python3 tools/aws/regen_iam_shapes.py --check    # exit 1 when the vendored file is stale
"""
from __future__ import annotations

import sys
from pathlib import Path

import request_shapes
import validation_answers
from request_shapes import REPO_ROOT

OUTPUT = REPO_ROOT / "src/main/resources/aws/iam-request-shapes.json"
MODEL = Path("iam/2010-05-08")
SERVICE = "iam"


def prepare(model: dict) -> dict:
    """`model` with each enum in the order IAM lists it in and each pattern in the text IAM quotes it in."""
    answers = validation_answers.recorded(SERVICE)
    return validation_answers.quoted_patterns(validation_answers.enum_orders(model, answers), answers)


def answered(model: dict, document: dict) -> None:
    """Adds `answers` to `document`: how IAM answers a list of scalars, whether each operation it is recorded answering
    writes the value beside the member, the sentence each operation answers a member breaking its pattern with, and
    what each operation answers a list sent empty with in its own error."""
    answers = validation_answers.recorded(SERVICE)
    document["answers"] = {**validation_answers.whole_lists(model, answers),
                           "quoted": validation_answers.quoting(model, answers),
                           "sentences": validation_answers.sentences(model, answers),
                           "emptyLists": validation_answers.empty_lists(model, answers)}


def readings(model: dict, document: dict) -> None:
    """Adds what IAM answers a member breaking a constraint with, and the bounds of what it answers."""
    answered(model, document)
    request_shapes.output_bounds(model, document)


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT, description=__doc__,
                               constraints=True, prepare=prepare, extend=readings)


if __name__ == "__main__":
    sys.exit(main())
