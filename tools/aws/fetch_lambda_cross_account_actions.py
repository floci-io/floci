#!/usr/bin/env python3
"""Vendor what the AWS Lambda Developer Guide says other accounts can be granted on a function into
tools/aws/sources/lambda-cross-account-actions.json, a source of the request resources IAM reads.

The guide's page on resource-based policies opens with who such a policy grants access to:

    With resource-based permissions policies, you can grant other AWS accounts, users, organizations, and AWS services
    access to your Lambda Event Functions.

    https://docs.aws.amazon.com/lambda/latest/dg/access-control-resource-based.html

and lists, under "Supported API actions", what one can grant, each item an operation linked to its page of the API
reference, or an action that is no operation of its own:

    The following Lambda API actions support resource-based policies:
    + [CreateAlias](https://docs.aws.amazon.com/lambda/latest/api/API_CreateAlias.html)
    ...
    + [InvokeFunctionUrl](urls-auth.md) (permission only)

This script copies the two sentences and the whole list: `operations`, those with a page in the API reference, and
`permissions`, those the page calls permission only. A page without either sentence, without the section, with no
operation in its list, or with an item in neither form is refused, so a reworded page fails rather than leaving an
operation out. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_lambda_cross_account_actions.py           # rewrite the vendored file
    python3 tools/aws/fetch_lambda_cross_account_actions.py --verify  # online: the file still says what the page does
"""
from __future__ import annotations

import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_eks_conditions import fetch_url

PAGE = "https://docs.aws.amazon.com/lambda/latest/dg/access-control-resource-based.md"
SOURCES = (PAGE,)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/lambda-cross-account-actions.json"
# What --verify compares, the file's date aside.
FIELDS = ("grants", "quote", "operations", "permissions")

GRANTS_RE = re.compile(r"With resource-based permissions policies, you can grant other AWS accounts[^.]*\.")
SECTION_RE = re.compile(r"^## Supported API actions\n(?P<section>.*?)(?=^## |\Z)", re.S | re.M)
SENTENCE_RE = re.compile(r"^The following Lambda API actions support resource-based policies(?=:$)", re.M)
ITEM_RE = re.compile(r"^\+ (?P<item>.*)$", re.M)
OPERATION_RE = re.compile(r"\[(?P<name>[A-Z][A-Za-z]+)\]\(https://docs\.aws\.amazon\.com/lambda/latest/api/"
                          r"API_(?P=name)\.html\)")
PERMISSION_RE = re.compile(r"\[(?P<name>[A-Z][A-Za-z]+)\]\([^)]+\) \(permission only\)")


def listed(page: str) -> dict:
    """The sentence introducing the page's list, the operations it lists and the actions it calls permission only."""
    section = SECTION_RE.search(page)
    if section is None:
        raise ValueError(f"{PAGE} has no section \"Supported API actions\": its layout changed")
    sentence = SENTENCE_RE.search(section["section"])
    if sentence is None:
        raise ValueError(f"{PAGE} no longer says which actions support resource-based policies: its wording changed")
    operations, permissions = set(), set()
    for item in ITEM_RE.findall(section["section"], sentence.end()):
        operation, permission = OPERATION_RE.fullmatch(item), PERMISSION_RE.fullmatch(item)
        if operation is not None:
            operations.add(operation["name"])
        elif permission is not None:
            permissions.add(permission["name"])
        else:
            raise ValueError(f"{PAGE} lists '{item}', neither an operation of the API reference nor an action it "
                             "calls permission only: its layout changed")
    if not operations:
        raise ValueError(f"{PAGE} lists no operation after '{sentence.group(0)}': its layout changed")
    return {"quote": sentence.group(0), "operations": sorted(operations), "permissions": sorted(permissions)}


def build(fetch) -> dict:
    page = fetch(PAGE)
    grants = GRANTS_RE.search(page)
    if grants is None:
        raise ValueError(f"{PAGE} no longer says a resource-based policy grants other accounts: its wording changed")
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "What the Lambda Developer Guide says a function's resource-based policy can grant another "
                    "account: the sentence saying it grants other accounts, the one introducing its list, the API "
                    "operations it lists, and the actions it lists as permission only.",
        },
        "grants": grants.group(0),
        **listed(page),
    }


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "the AWS Lambda Developer Guide", "iam-request-resources-sync",
                                lambda built: f"{len(built['operations'])} operations, "
                                              f"{len(built['permissions'])} permission only")


if __name__ == "__main__":
    sys.exit(main())
