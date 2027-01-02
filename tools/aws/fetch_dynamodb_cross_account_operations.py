#!/usr/bin/env python3
"""Vendor what the Amazon DynamoDB Developer Guide says another account can be granted on a table into
tools/aws/sources/dynamodb-cross-account-operations.json, a source of the request resources IAM reads.

The guide's page on cross-account access says a table ARN names another account's table, and a table name the
caller's:

    The table name parameter in the DynamoDB data plane and control plane APIs accept complete Amazon Resource Name
    (ARN) of the table to support cross-account operations. If you only provide the table name parameter instead of a
    complete ARN, the API operation will be performed on the table in the account to which the requestor belongs.

    https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/rbac-cross-account-access.html

and its page on the API operations resource-based policies support gives, in one table for each group of operations,
whether each operation supports cross-account access:

    | Data Plane - Tables/indexes APIs | Resource-based policy support | Cross-account support |
    |  [GetItem](https://docs.aws.amazon.com/amazondynamodb/latest/APIReference/API_GetItem.html)  | Yes | Yes |
    ...
    | Control Plane - Tables APIs | Resource-based policy support | Cross-account support |
    |  [CreateTable](https://docs.aws.amazon.com/amazondynamodb/latest/APIReference/API_CreateTable.html)  | No | No |

    https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/rbac-iam-actions.html

The tables name each operation without its namespace. The guide's example policies name actions with it:

    "Action": "dynamodb:GetItem"

    https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/rbac-examples.html

This script copies the two sentences, every row of every table with the section it is in, the `namespace` of the
policies' actions, the operations whose row says Yes to cross-account support (`operations`: those a table's policy can
grant another account, as the other namespaces' sources give them) and those whose row says No
(`sameAccountOperations`). A page without either sentence, with no table, a table of other columns, a row of another
form or a value other than Yes and No, an operation in two rows, or policies not naming actions of one namespace is
refused, so a reworded page fails rather than leaving a row out. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_dynamodb_cross_account_operations.py           # rewrite the vendored file
    python3 tools/aws/fetch_dynamodb_cross_account_operations.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_eks_conditions import fetch_url

GUIDE = "https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/"
CROSS_ACCOUNT = GUIDE + "rbac-cross-account-access.md"
OPERATIONS = GUIDE + "rbac-iam-actions.md"
EXAMPLES = GUIDE + "rbac-examples.md"
SOURCES = (CROSS_ACCOUNT, OPERATIONS, EXAMPLES)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/dynamodb-cross-account-operations.json"
# What --verify compares, the file's date aside.
FIELDS = ("grants", "quote", "namespace", "rows", "operations", "sameAccountOperations")

GRANTS_RE = re.compile(r"The table name parameter in the DynamoDB data plane and control plane APIs accept complete "
                       r"Amazon Resource Name \(ARN\) of the table to support cross-account operations\. If you only "
                       r"provide the table name parameter instead of a complete ARN, the API operation will be "
                       r"performed on the table in the account to which the requestor belongs\.")
QUOTE_RE = re.compile(r"The DynamoDB data plane and control plane APIs that support cross-account access also support "
                      r"table name overloading[^.]*\.")
SECTION_RE = re.compile(r"^## (?P<title>[^\n]+)\n(?P<section>.*?)(?=^## |\Z)", re.S | re.M)
HEADER_RE = re.compile(r"^\| (?P<first>[^|]+?) \| Resource-based policy support \| Cross-account support \| *$", re.M)
TABLE_LINE_RE = re.compile(r"^\|.*$", re.M)
ROW_RE = re.compile(r"^\| +\[(?P<operation>[A-Z][A-Za-z]+)\]\(https://docs\.aws\.amazon\.com/amazondynamodb/latest/"
                    r"APIReference/API_(?:streams_)?(?P=operation)\.html\) +\| (?P<policy>\w+) \| (?P<cross>\w+) \| *$")
DIVIDER_RE = re.compile(r"^\| --- \| --- \| --- \| *$")
ANSWERS = {"Yes": True, "No": False}
# What a policy's statement gives as its action, one or a list of them, and each action in it.
STATEMENT_ACTION_RE = re.compile(r'"Action"\s*:\s*("[^"]*"|\[[^\]]*\])')
ACTION_RE = re.compile(r'"([^"]*)"')


def namespace(page: str) -> str:
    """The one namespace of the actions the page's policies name."""
    actions = {action for given in STATEMENT_ACTION_RE.findall(page) for action in ACTION_RE.findall(given)}
    found = {action.rpartition(":")[0] for action in actions}
    if len(found) != 1 or "" in found:
        raise ValueError(f"{EXAMPLES} has policies naming {sorted(actions)}, not actions of one namespace: its examples "
                         "changed")
    return found.pop()


def rows(page: str) -> list[dict]:
    """Every row of every table of the page, in page order, with the title of the section it is in."""
    found = []
    for section in SECTION_RE.finditer(page):
        lines = TABLE_LINE_RE.findall(section["section"])
        if not lines:
            continue
        if not HEADER_RE.fullmatch(lines[0]) or len(lines) < 2 or not DIVIDER_RE.fullmatch(lines[1]):
            raise ValueError(f"{OPERATIONS} has a table under '{section['title']}' of other columns than an "
                             "operation's resource-based policy and cross-account support: its layout changed")
        for line in lines[2:]:
            row = ROW_RE.fullmatch(line)
            if row is None or row["policy"] not in ANSWERS or row["cross"] not in ANSWERS:
                raise ValueError(f"{OPERATIONS} has the row '{line}' under '{section['title']}', no operation "
                                 "answered Yes or No: its layout changed")
            found.append({"section": section["title"], "operation": row["operation"],
                          "resourcePolicy": ANSWERS[row["policy"]], "crossAccount": ANSWERS[row["cross"]]})
    if not found:
        raise ValueError(f"{OPERATIONS} has no table of operations: its layout changed")
    named = [row["operation"] for row in found]
    twice = sorted({operation for operation in named if named.count(operation) > 1})
    if twice:
        raise ValueError(f"{OPERATIONS} gives {twice} in two rows")
    return found


def build(fetch) -> dict:
    grants = GRANTS_RE.search(fetch(CROSS_ACCOUNT))
    if grants is None:
        raise ValueError(f"{CROSS_ACCOUNT} no longer says a table ARN names another account's table: its wording "
                         "changed")
    page = fetch(OPERATIONS)
    quote = QUOTE_RE.search(page)
    if quote is None:
        raise ValueError(f"{OPERATIONS} no longer says which operations take another account's table ARN: its wording "
                         "changed")
    found = rows(page)
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "What the Amazon DynamoDB Developer Guide says about another account's tables: the sentence saying "
                    "a table ARN names another account's table, the sentence on operations taking one, every row of "
                    "its tables of API operations, the namespace of the actions its example policies name, and the "
                    "operations a row gives cross-account support (`operations`) or none (`sameAccountOperations`).",
        },
        "grants": grants.group(0),
        "quote": quote.group(0),
        "namespace": namespace(fetch(EXAMPLES)),
        "rows": found,
        "operations": sorted(row["operation"] for row in found if row["crossAccount"]),
        "sameAccountOperations": sorted(row["operation"] for row in found if not row["crossAccount"]),
    }


def fetch_all(fetch=fetch_url) -> dict[str, str]:
    """Each of the sources, by URL."""
    return {url: fetch(url) for url in SOURCES}


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(pages.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "the Amazon DynamoDB Developer Guide", "iam-request-resources-sync",
                                lambda built: f"{len(built['operations'])} cross-account operations, "
                                              f"{len(built['sameAccountOperations'])} of the account only")


if __name__ == "__main__":
    sys.exit(main())
