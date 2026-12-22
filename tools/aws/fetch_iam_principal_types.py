#!/usr/bin/env python3
"""Vendor the principal types a policy's Principal or NotPrincipal may name into
tools/aws/sources/iam-principal-types.json, the source of src/main/resources/aws/iam-principal-types.json.

Neither the Service Reference nor botocore lists them. The IAM User Guide's grammar of the JSON policy language does,
in the rule for an entry of a principal map:

    <principal_map_entry> = ("AWS" | "Federated" | "Service" | "CanonicalUser") :
        [<principal_id_string>, <principal_id_string>, ...]

    https://docs.aws.amazon.com/IAM/latest/UserGuide/reference_policies_grammar.html

This script copies that rule with the types it names, in its order. A rule in any other form, or given other than
once, is refused, so a reworded page fails rather than dropping a type. Nothing in the output is written by hand.
regen_iam_principal_types.py generates the file the policy checks read from it.

Run from anywhere in the repo:
    python3 tools/aws/fetch_iam_principal_types.py           # rewrite the vendored file
    python3 tools/aws/fetch_iam_principal_types.py --verify  # online: the file still says what the page does
"""
from __future__ import annotations

import html
import re
import sys
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources

PAGE = "https://docs.aws.amazon.com/IAM/latest/UserGuide/reference_policies_grammar.html"
PAGES = (PAGE,)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/iam-principal-types.json"
FIELDS = ("principalTypes",)

RULE_RE = re.compile(r'<principal_map_entry> = \((?P<types>"\w+"(?: \| "\w+")*)\) :')
TYPE_RE = re.compile(r'"(\w+)"')


def text(page: str) -> str:
    """The page's text, its markup taken out and its white space one space, as a reader reads it."""
    return " ".join(html.unescape(re.sub(r"<[^>]+>", "", page)).split())


def build(fetch) -> dict:
    found = list(RULE_RE.finditer(text(fetch(PAGE))))
    if len(found) != 1:
        raise ValueError(f"{PAGE} gives the rule for a principal map entry {len(found)} times, not once: "
                         "its wording changed")
    rule = found[0]
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The principal types a policy's Principal or NotPrincipal may name, in the order the IAM User "
                    "Guide's policy grammar gives them, with its rule for an entry of a principal map.",
        },
        "principalTypes": {"types": TYPE_RE.findall(rule.group("types")), "rule": rule.group(0)},
    }


def fetch_url(url: str) -> str:
    request = urllib.request.Request(url, headers={"User-Agent": "floci-tools"})
    with urllib.request.urlopen(request, timeout=60) as response:
        return response.read().decode("utf-8")


def stale(vendored: dict, page: str) -> bool:
    """Whether the page now gives something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build({PAGE: page}.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, PAGES, FIELDS, fetch, build,
                                "the IAM User Guide's policy grammar", "iam-principal-types-sync",
                                lambda built: f"{len(built['principalTypes']['types'])} principal types")


if __name__ == "__main__":
    sys.exit(main())
