#!/usr/bin/env python3
"""Regenerate src/main/resources/aws/ssm-request-shapes.json from botocore's Systems Manager model.

Systems Manager's deserializer refuses a request body member of the wrong JSON type before the operation reads it.
The Java side (`SsmJsonHandler`) needs the body shapes to do the same, so this script keeps only what that check
reads: the input shape of every operation and, for every shape reachable from one, its type and the shapes of its
members, list elements or map values. A parameter read's `WithDecryption`, `Recursive` and a write's `Overwrite` are
booleans there, which is what keeps a number from reaching Parameter Store as `true` while the IAM condition keys of
the same members carry no value.

Beside the shapes, `sessionTags` gives the tags Session Manager applies to a session, as the user guide's sentences
tools/aws/fetch_ssm_conditions.py vendors say: each with the member of a session holding its value ("the ID of the
managed node", the member botocore documents as the managed node the session connected to) or the policy variable it
matches (`aws:userid`), and the pattern an ID has to match "for the system tags to be applied".

The model is botocore's `ssm/2014-11-06/service-2.json` (Apache-2.0, https://github.com/boto/botocore). It is
located, in order, at `--botocore-data`, the `local/aws/botocore` checkout, then the installed `botocore` package,
which `requirements.txt` pins so CI regenerates the same bytes.

Run from anywhere in the repo:
    python3 tools/aws/regen_ssm_shapes.py            # rewrite the vendored file in place
    python3 tools/aws/regen_ssm_shapes.py --check    # exit 1 when the vendored file is stale
"""
from __future__ import annotations

import json
import re
import sys
from pathlib import Path

import fetch_ssm_conditions
import request_shapes

OUTPUT = request_shapes.REPO_ROOT / "src/main/resources/aws/ssm-request-shapes.json"
MODEL = Path("ssm/2014-11-06")
# The user guide's words for characters it does not write as themselves, as a Java and Python pattern has them.
CHARACTER_CLASSES = {"Unicode letters": r"\p{L}", "0-9": "0-9", "space": " "}


def character_pattern(characters: list[str]) -> str:
    """The pattern of a text of the characters the user guide lists. One it lists in words this does not know is
    refused, so a page reworded leaves none out unseen."""
    listed = []
    for character in characters:
        if character not in CHARACTER_CLASSES and len(character) != 1:
            raise ValueError(f"the vendored user guide lists the characters {character!r}, which name no one character")
        listed.append(CHARACTER_CLASSES.get(character) or re.sub(r"([\\\]\[^&-])", r"\\\1", character))
    return f"[{''.join(listed)}]*"


def session_tags(model: dict, document: dict, vendored: dict) -> None:
    """Adds `sessionTags` to `document`: the `idPattern` and, by tag key, the `member` of a session or the
    `policyVariable` each tag's value is. Refused where botocore documents no one member of a session, which a request
    starting one gives, as the thing the guide says a tag holds the ID of."""
    shapes = model["shapes"]
    started = shapes[model["operations"]["StartSession"]["input"]["shape"]]["members"]
    tags = {}
    for tag in vendored["tags"]:
        if "policyVariable" in tag:
            tags[tag["tag"]] = {"policyVariable": tag["policyVariable"]}
            continue
        members = [name for name, spec in shapes["Session"]["members"].items()
                   if name in started and f"the {tag['idOf']} " in _words(spec).lower()]
        if len(members) != 1:
            raise ValueError(f"botocore documents {members or 'no member'} of a session as the {tag['idOf']} "
                             f"{tag['tag']} holds the ID of")
        tags[tag["tag"]] = {"member": members[0]}
    document["sessionTags"] = {"idPattern": character_pattern(vendored["characters"]), "tags": tags}


def _words(spec: dict) -> str:
    """A member's documentation as text."""
    return " ".join(re.sub(r"<[^>]+>", " ", spec.get("documentation", "")).split())


def readings(model: dict, document: dict) -> None:
    """Adds what the vendored user guide says of a session to `document` (`session_tags`)."""
    vendored = json.loads(fetch_ssm_conditions.OUTPUT.read_text(encoding="utf-8"))
    session_tags(model, document, vendored["sessionTags"])


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT, description=__doc__,
                               extend=readings)


if __name__ == "__main__":
    sys.exit(main())
