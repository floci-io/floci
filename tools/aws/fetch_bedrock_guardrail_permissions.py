#!/usr/bin/env python3
"""Vendor what the Amazon Bedrock user guide says a model invocation applying a guardrail needs beside its own action
into tools/aws/sources/bedrock-guardrail-permissions.json, a source of the IAM tables.

The guide's prerequisites for model inference give the actions, in their list of what each action is required for:

    bedrock:GetGuardrail – Required to use a guardrail during model invocation.
    bedrock:ApplyGuardrail – Required to apply a guardrail during model invocation.

    https://docs.aws.amazon.com/bedrock/latest/userguide/inference-prereq.html

This script copies each action and its sentence. A sentence in other words, or two of one wording, is refused, so a
reworded page fails rather than leaving a guardrail unchecked. Nothing in the output is written by hand. The generator
reads it against tools/aws/sources/bedrock-guardrail-condition-keys.json, for the operations applying a guardrail and
the guardrail each of their requests names, and against the Service Reference, for the actions' resource types.

Run from anywhere in the repo:
    python3 tools/aws/fetch_bedrock_guardrail_permissions.py           # rewrite the vendored file from the page
    python3 tools/aws/fetch_bedrock_guardrail_permissions.py --verify  # online: the file still says what it does
"""
from __future__ import annotations

import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_bedrock_guardrail_conditions import inline
from fetch_bedrock_reranking_permissions import PARAGRAPH_RE, sentences
from fetch_eks_conditions import fetch_url

PREREQUISITES = "https://docs.aws.amazon.com/bedrock/latest/userguide/inference-prereq.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
OUTPUT = REPO_ROOT / "tools/aws/sources/bedrock-guardrail-permissions.json"
# What --verify compares, the file's date aside.
FIELDS = ("actions",)

# What each action the prerequisites give is required for during model invocation.
REQUIRED_FOR = ("apply", "use")
REQUIRED_RE = re.compile(r"^(?P<action>bedrock:[A-Z][A-Za-z]+) – Required to (?P<use>apply|use) a guardrail during "
                         r"model invocation\.$")


def actions(page: str) -> list[dict]:
    """The action the prerequisites give as required to apply a guardrail during model invocation and the one they give
    as required to use one, each with their sentence."""
    # Read by paragraph: the list's first item opens inside the item introducing it, so an item would run into it.
    found = [match for paragraph in PARAGRAPH_RE.findall(page) for sentence in sentences(inline(paragraph))
             if (match := REQUIRED_RE.match(sentence)) is not None]
    copied = []
    for use in REQUIRED_FOR:
        given = [match for match in found if match.group("use") == use]
        if len(given) != 1:
            raise ValueError(f"{PREREQUISITES} gives {len(given)} actions required to {use} a guardrail during model "
                             f"invocation, not one: its wording changed")
        copied.append({"action": given[0].group("action"), "sentence": given[0].group(0)})
    return copied


def build(fetch) -> dict:
    return {
        "_source": {
            "pages": [PREREQUISITES],
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The actions the prerequisites for model inference give as required to apply and to use a "
                    "guardrail during model invocation, each with their sentence.",
        },
        "actions": actions(fetch(PREREQUISITES)),
    }


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    """Whether the page now gives something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(pages.__getitem__), FIELDS)


def fetch_all(fetch=fetch_url) -> dict[str, str]:
    """The prerequisites page, by URL."""
    return {PREREQUISITES: fetch(PREREQUISITES)}


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, (PREREQUISITES,), FIELDS, fetch, build,
                                "the Amazon Bedrock user guide", "iam-authorized-actions-sync",
                                lambda built: ", ".join(each["action"] for each in built["actions"]))


if __name__ == "__main__":
    sys.exit(main())
