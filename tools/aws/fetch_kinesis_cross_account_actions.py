#!/usr/bin/env python3
"""Vendor what the Amazon Kinesis Data Streams Developer Guide says another account can be granted on a stream or a
consumer into tools/aws/sources/kinesis-cross-account-actions.json, a source of the request resources IAM reads.

The guide's page on access control lists, under "Enable cross-account access", the actions a resource-based policy can
share, each with the resource it acts on:

    Kinesis Data Streams actions that can be shared:

    | Action | Level of access |
    | --- | --- |
    | [DescribeStreamConsumer](https://docs.aws.amazon.com/kinesis/latest/APIReference/\
API_DescribeStreamConsumer.html) | Consumer |
    | [GetRecords](https://docs.aws.amazon.com/kinesis/latest/APIReference/API_GetRecords.html) | Data stream |
    ...

and says a cross-account action names the other account's resource by its ARN:

    To perform a cross-account action, you must specify the stream ARN for data stream access, the queue ARN for queue
    access, and the consumer ARN for registered consumer access.

    https://docs.aws.amazon.com/streams/latest/dev/controlling-access.html

The table names each action without its namespace. The section's example policies name actions with it:

    "Action": [
        "kinesis:DescribeStreamSummary",

This script copies the two sentences, every row of the table with its level of access, the `namespace` of the section's
policies' actions, and the actions the table lists (`actions`: those a policy can grant another account, as the other
namespaces' sources give them). A page without either sentence, without the table after the first, with a table of
other columns, a row of another form or another level of access, an action in two rows, or policies in the section not
naming actions of one namespace is refused, so a reworded page fails rather than leaving a row out. Nothing in the
output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_kinesis_cross_account_actions.py           # rewrite the vendored file
    python3 tools/aws/fetch_kinesis_cross_account_actions.py --verify  # online: the file still says what the page does
"""
from __future__ import annotations

import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_eks_conditions import fetch_url

PAGE = "https://docs.aws.amazon.com/streams/latest/dev/controlling-access.md"
SOURCES = (PAGE,)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/kinesis-cross-account-actions.json"
# What --verify compares, the file's date aside.
FIELDS = ("grants", "quote", "namespace", "rows", "actions")

GRANTS_RE = re.compile(r"To perform a cross-account action, you must specify the stream ARN for data stream access[^.]*"
                       r"\.")
QUOTE_RE = re.compile(r"^Kinesis Data Streams actions that can be shared(?=:$)", re.M)
TABLE_RE = re.compile(r"\s*(?P<table>(?:\|[^\n]*\n?)+)")
HEADER_RE = re.compile(r"^\| Action \| Level of access \| *$")
DIVIDER_RE = re.compile(r"^\| --- \| --- \| *$")
ROW_RE = re.compile(r"^\| \[(?P<action>[A-Z][A-Za-z]+)\]\(https://docs\.aws\.amazon\.com/kinesis/latest/APIReference/"
                    r"API_(?P=action)\.html\) \| (?P<level>[^|]+?) \| *$")
LEVELS = ("Consumer", "Data stream")
EXAMPLES_RE = re.compile(r"^### Example resource-based policies for Kinesis data streams\n"
                         r"(?P<section>.*?)(?=^#{2,3} |\Z)", re.S | re.M)
# What a policy's statement gives as its action, one or a list of them, and each action in it.
STATEMENT_ACTION_RE = re.compile(r'"Action"\s*:\s*("[^"]*"|\[[^\]]*\])')
ACTION_RE = re.compile(r'"([^"]*)"')


def namespace(page: str) -> str:
    """The one namespace of the actions the policies of the page's section of example resource-based policies name."""
    section = EXAMPLES_RE.search(page)
    if section is None:
        raise ValueError(f"{PAGE} has no section \"Example resource-based policies for Kinesis data streams\": its "
                         "layout changed")
    actions = {action for given in STATEMENT_ACTION_RE.findall(section["section"])
               for action in ACTION_RE.findall(given)}
    found = {action.rpartition(":")[0] for action in actions}
    if len(found) != 1 or "" in found:
        raise ValueError(f"{PAGE} has resource-based policies naming {sorted(actions)}, not actions of one "
                         "namespace: its examples changed")
    return found.pop()


def rows(page: str, after: int) -> list[dict]:
    """Every row of the table that follows the sentence introducing it, in page order."""
    table = TABLE_RE.match(page, after)
    if table is None:
        raise ValueError(f"{PAGE} has no table after the sentence on the actions that can be shared: its layout "
                         "changed")
    lines = table["table"].strip("\n").split("\n")
    if not HEADER_RE.fullmatch(lines[0]) or len(lines) < 2 or not DIVIDER_RE.fullmatch(lines[1]):
        raise ValueError(f"{PAGE} has a table of other columns than an action and its level of access: its layout "
                         "changed")
    found = []
    for line in lines[2:]:
        row = ROW_RE.fullmatch(line)
        if row is None or row["level"] not in LEVELS:
            raise ValueError(f"{PAGE} has the row '{line}', no action of the API reference with a level of access "
                             f"of {list(LEVELS)}: its layout changed")
        found.append({"action": row["action"], "level": row["level"]})
    if not found:
        raise ValueError(f"{PAGE} has no action in its table of the actions that can be shared: its layout changed")
    named = [row["action"] for row in found]
    twice = sorted({action for action in named if named.count(action) > 1})
    if twice:
        raise ValueError(f"{PAGE} gives {twice} in two rows")
    return found


def build(fetch) -> dict:
    page = fetch(PAGE)
    grants = GRANTS_RE.search(page)
    if grants is None:
        raise ValueError(f"{PAGE} no longer says a cross-account action names the stream by its ARN: its wording "
                         "changed")
    quote = QUOTE_RE.search(page)
    if quote is None:
        raise ValueError(f"{PAGE} no longer says which actions can be shared: its wording changed")
    found = rows(page, quote.end() + 1)
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "What the Amazon Kinesis Data Streams Developer Guide says about sharing a stream or a consumer "
                    "with another account: the sentence saying a cross-account action names it by its ARN, the "
                    "sentence introducing its table, every row of the table, the namespace of the actions its example "
                    "resource-based policies name, and the actions the table lists (`actions`).",
        },
        "grants": grants.group(0),
        "quote": quote.group(0),
        "namespace": namespace(page),
        "rows": found,
        "actions": sorted(row["action"] for row in found),
    }


def fetch_all(fetch=fetch_url) -> dict[str, str]:
    """Each of the sources, by URL."""
    return {url: fetch(url) for url in SOURCES}


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    """Whether the page now gives something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(pages.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "the Amazon Kinesis Data Streams Developer Guide", "iam-request-resources-sync",
                                lambda built: f"{len(built['actions'])} actions that can be shared")


if __name__ == "__main__":
    sys.exit(main())
