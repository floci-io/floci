#!/usr/bin/env python3
"""Vendor the actions the Amazon Bedrock user guide says the resource-based policy of a guardrail and of a guardrail
profile may allow into tools/aws/sources/bedrock-guardrail-policies.json, a source of the IAM tables.

The guide's page on those policies says both under its unsupported features, "RBPs" being resource-based policies:

    Guardrails only supports the bedrock:ApplyGuardrail and bedrock:GetGuardrail actions in RBPs. For
    guardrail-profile resources, only ApplyGuardrail is supported.

    https://docs.aws.amazon.com/bedrock/latest/userguide/guardrails-resource-based-policies.html

This script copies the actions and both sentences. A page saying either in other words fails, so a reworded page never
leaves a policy accepting any action. Nothing in the output is written by hand. The generator reads it against the
Service Reference, for the resource types and the actions' own.

Run from anywhere in the repo:
    python3 tools/aws/fetch_bedrock_guardrail_policies.py           # rewrite the vendored file from the page
    python3 tools/aws/fetch_bedrock_guardrail_policies.py --verify  # online: the file still says what it does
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

PAGE = "https://docs.aws.amazon.com/bedrock/latest/userguide/guardrails-resource-based-policies.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
OUTPUT = REPO_ROOT / "tools/aws/sources/bedrock-guardrail-policies.json"
# What --verify compares, the file's date aside.
FIELDS = ("policies",)

SUPPORTED_RE = re.compile(r"^(?P<type>[A-Z][a-z]+)s only supports the (?P<actions>.+) actions in RBPs\.$")
ONLY_RE = re.compile(r"^For (?P<type>[a-z][a-z-]+) resources, only (?P<actions>.+) (?:is|are) supported\.$")
ACTION_RE = re.compile(r"(?:(?P<namespace>[a-z][a-z0-9-]*):)?(?P<name>[A-Z][A-Za-z]+)")


def named(words: str, namespace: str | None) -> list[str]:
    """The actions `words` lists ("bedrock:ApplyGuardrail and bedrock:GetGuardrail"), one without its namespace being
    of `namespace`."""
    actions = []
    for word in re.split(r", (?:and )?| and ", words):
        action = ACTION_RE.fullmatch(word)
        if action is None or (action["namespace"] or namespace) is None:
            raise ValueError(f"{PAGE} lists '{word}' among the actions a policy supports, which is no action")
        actions.append(f"{action['namespace'] or namespace}:{action['name']}")
    return actions


def policies(page: str) -> list[dict]:
    """The type each of the two sentences speaks of, the actions it says a policy of it may allow, and the sentence."""
    said = [sentence for paragraph in PARAGRAPH_RE.findall(page) for sentence in sentences(inline(paragraph))]
    supported = [match for sentence in said if (match := SUPPORTED_RE.match(sentence)) is not None]
    only = [match for sentence in said if (match := ONLY_RE.match(sentence)) is not None]
    if len(supported) != 1 or len(only) != 1:
        raise ValueError(f"{PAGE} gives {len(supported)} lists of the actions a policy supports and {len(only)} of "
                         f"those another type's does, not one of each: its wording changed")
    actions = named(supported[0]["actions"], None)
    namespaces = {action.split(":", 1)[0] for action in actions}
    if len(namespaces) != 1:
        raise ValueError(f"{PAGE} gives a guardrail's policy the actions of {sorted(namespaces)}, not of one service")
    return [{"type": supported[0]["type"].lower(), "actions": actions, "sentence": supported[0].group(0)},
            {"type": only[0]["type"], "actions": named(only[0]["actions"], namespaces.pop()),
             "sentence": only[0].group(0)}]


def build(fetch) -> dict:
    return {
        "_source": {
            "pages": [PAGE],
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The actions the guide says the resource-based policy of a guardrail and of a guardrail profile "
                    "may allow, each with its sentence.",
        },
        "policies": policies(fetch(PAGE)),
    }


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    """Whether the page now gives something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(pages.__getitem__), FIELDS)


def fetch_all(fetch=fetch_url) -> dict[str, str]:
    """The page, by URL."""
    return {PAGE: fetch(PAGE)}


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, (PAGE,), FIELDS, fetch, build,
                                "the Amazon Bedrock user guide", "iam-authorized-actions-sync",
                                lambda built: ", ".join(f"{each['type']}: {' '.join(each['actions'])}"
                                                        for each in built["policies"]))


if __name__ == "__main__":
    sys.exit(main())
