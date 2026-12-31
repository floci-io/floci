#!/usr/bin/env python3
"""Generate src/main/resources/aws/codeartifact-request-shapes.json, the constraints of the AWS CodeArtifact requests
Floci reads the values of, from botocore's CodeArtifact model.

Beside them, `parameterWindows` gives, by operation and member, the values CodeArtifact takes where the member's
documentation gives fewer than its range: the number it takes alone, the numbers it takes between, and the one it reads
when a request gives none. botocore's model gives `GetAuthorizationToken`'s `durationSeconds` a range of 0 to 43200,
and its documentation the values within it, each number with the period it is:

    Valid values are <code>0</code> and any number between <code>900</code> (15 minutes) and <code>43200</code>
    (12 hours).

The period a token lasts when its request gives none is the user guide's, from the sentences
`tools/aws/fetch_codeartifact_token_lifetimes.py` vendors, and the number it reads is the one the documentation pairs
with that period:

    CodeArtifact authorization tokens are valid for a default period of 12 hours. Tokens can be configured with a
    lifetime between 15 minutes and 12 hours.

Run from anywhere in the repo:
    python3 tools/aws/regen_codeartifact_shapes.py            # rewrite the vendored file in place
    python3 tools/aws/regen_codeartifact_shapes.py --check    # exit 1 when the vendored file is stale
"""
from __future__ import annotations

import json
import re
import sys
from pathlib import Path

import fetch_codeartifact_token_lifetimes
import request_shapes
from fetch_codeartifact_token_lifetimes import PERIOD
from fetch_iam_identifiers import text
from request_shapes import REPO_ROOT, input_members

OUTPUT = REPO_ROOT / "src/main/resources/aws/codeartifact-request-shapes.json"
MODEL = Path("codeartifact/2018-09-22")
# The operations whose requests Floci reads a windowed value of.
OPERATIONS = ("GetAuthorizationToken",)
# A member documenting the one number it takes alone and the numbers it takes between, each with its period.
WINDOW_RE = re.compile(rf"Valid values are (?P<alone>\d+) and any number between "
                       rf"(?P<min>\d+) \((?P<shortest>{PERIOD})\) and (?P<max>\d+) \((?P<longest>{PERIOD})\)\.")


def documented_windows(model: dict):
    """Each member of each operation's input whose documentation gives the values it takes, as (operation, member,
    member's shape, match), operations in name order."""
    for name, member, spec in input_members(model):
        found = WINDOW_RE.search(text(spec.get("documentation", "")))
        if found is not None:
            yield name, member, model["shapes"][spec["shape"]], found


def parameter_windows(model: dict, document: dict, lifetimes: dict) -> None:
    """Adds `parameterWindows` to `document`. Refused when no member documents its values, when one does in an
    operation `OPERATIONS` leaves out, when the values fall outside the member's range, when the guide's lifetimes are
    not the periods the documentation gives its bounds, or when the guide's default is a period the documentation pairs
    no number with."""
    found: dict[str, dict] = {}
    for name, member, shape, window in documented_windows(model):
        if name not in document["operations"]:
            raise ValueError(f"botocore's CodeArtifact {name}.{member} documents the values it takes, but "
                             f"{name} is not one of the operations kept")
        alone, low, high = int(window["alone"]), int(window["min"]), int(window["max"])
        bottom, top = shape.get("min", min(alone, low)), shape.get("max", max(alone, high))
        if not (bottom <= alone <= top and bottom <= low <= high <= top):
            raise ValueError(f"{name}.{member} takes {alone} and {low} to {high}, outside its range")
        if (window["shortest"], window["longest"]) != (lifetimes["shortest"], lifetimes["longest"]):
            raise ValueError(f"{name}.{member} takes {window['shortest']} to {window['longest']}, the user guide "
                             f"{lifetimes['shortest']} to {lifetimes['longest']}")
        periods = {window["shortest"]: low, window["longest"]: high}
        if lifetimes["default"] not in periods:
            raise ValueError(f"{name}.{member} pairs no number with the user guide's default of "
                             f"{lifetimes['default']}")
        found.setdefault(name, {})[member] = {"alone": [alone], "min": low, "max": high,
                                              "default": periods[lifetimes["default"]]}
    if not found:
        raise ValueError("botocore's CodeArtifact model documents no member's values: its wording changed")
    document["parameterWindows"] = found


def readings(model: dict, document: dict) -> None:
    """Adds the `parameterWindows` of the model and of the vendored user guide to `document`."""
    vendored = json.loads(fetch_codeartifact_token_lifetimes.OUTPUT.read_text(encoding="utf-8"))
    parameter_windows(model, document, vendored["lifetimes"])


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT, description=__doc__,
                               operations=OPERATIONS, extend=readings)


if __name__ == "__main__":
    sys.exit(main())
