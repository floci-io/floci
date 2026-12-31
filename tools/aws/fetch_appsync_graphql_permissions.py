#!/usr/bin/env python3
"""Vendor the policies the AWS AppSync developer guide gives a caller of a GraphQL API under AWS_IAM authorization into
tools/aws/sources/appsync-graphql-permissions.json, a source of the IAM tables.

The guide's "AWS_IAM authorization" section gives each policy after the sentence saying what it allows:

    If you want a role that has access to perform all data operations:
        appsync:GraphQL on arn:aws:appsync:us-west-2:123456789012:apis/YourGraphQLApiId/*
    If you want to restrict access to just certain GraphQL operations, you can do this for the root Query, Mutation,
    and Subscription fields.
        appsync:GraphQL on arn:aws:appsync:us-west-2:123456789012:apis/YourGraphQLApiId/types/Query/fields/<Field-1>

    https://docs.aws.amazon.com/appsync/latest/devguide/security-authz.html

This script copies every policy of that section, its actions and resources, with the sentence before it. A section with
no policy, or a policy that is no JSON or allows nothing, fails. Nothing in the output is written by hand. The
generator reads it against the Service Reference's ARN formats.

Run from anywhere in the repo:
    python3 tools/aws/fetch_appsync_graphql_permissions.py           # rewrite the vendored file from the page
    python3 tools/aws/fetch_appsync_graphql_permissions.py --verify  # online: the file still says what it does
"""
from __future__ import annotations

import html
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_bedrock_guardrail_conditions import inline
from fetch_eks_conditions import fetch_url

PAGE = "https://docs.aws.amazon.com/appsync/latest/devguide/security-authz.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
OUTPUT = REPO_ROOT / "tools/aws/sources/appsync-graphql-permissions.json"
# What --verify compares, the file's date aside.
FIELDS = ("policies",)

SECTION_RE = re.compile(r"<h2\b[^>]*>AWS_IAM authorization</h2>(?P<section>.*?)(?:<h2\b|\Z)", re.S)
BLOCK_RE = re.compile(r"<p\b[^>]*>(?P<paragraph>.*?)</p>|<pre\b[^>]*>(?P<code>.*?)</pre>", re.S)


def listed(value: object) -> list[str]:
    return value if isinstance(value, list) else [value]


def policies(page: str) -> list[dict]:
    """Each policy of the section, with the sentence of the paragraph before it."""
    sections = [match["section"] for match in SECTION_RE.finditer(page)]
    if len(sections) != 1:
        raise ValueError(f"{PAGE} has {len(sections)} AWS_IAM authorization sections, not one: its layout changed")
    copied, said = [], None
    for block in BLOCK_RE.finditer(sections[0]):
        if block["paragraph"] is not None:
            said = inline(block["paragraph"])
            continue
        code = html.unescape(re.sub(r"<!--.*?-->|<[^>]+>", "", block["code"], flags=re.S)).strip()
        if '"Statement"' not in code:
            continue
        try:
            statements = listed(json.loads(code)["Statement"])
        except ValueError as e:
            raise ValueError(f"{PAGE} gives a policy after '{said}' that is no JSON: {e}") from e
        for statement in statements:
            if statement.get("Effect") != "Allow" or "Action" not in statement or "Resource" not in statement:
                raise ValueError(f"{PAGE} gives the statement {statement} after '{said}', which allows nothing")
            copied.append({"sentence": said, "actions": listed(statement["Action"]),
                           "resources": listed(statement["Resource"])})
    if not copied:
        raise ValueError(f"{PAGE} gives a caller under AWS_IAM authorization no policy: its layout changed")
    return copied


def build(fetch) -> dict:
    return {
        "_source": {
            "pages": [PAGE],
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The policies the guide's AWS_IAM authorization section gives a caller of a GraphQL API, each with "
                    "the sentence before it.",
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
                                "the AWS AppSync developer guide", "iam-authorized-actions-sync",
                                lambda built: f"{len(built['policies'])} policies")


if __name__ == "__main__":
    sys.exit(main())
