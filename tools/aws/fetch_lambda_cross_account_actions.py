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

The list names each operation without its namespace. The page's example policies name actions with it:

    "Action": "lambda:InvokeFunction"

This script copies the two sentences and every operation of the list, those with a page in the API reference, with the
`namespace` of the policies' actions. An action the page calls permission only is no operation given an ARN, so it is not
copied, and has to be one of those a function URL needs, which tools/aws/fetch_lambda_function_url_permissions.py
vendors. A page without either sentence, without the section, with no operation in its list, with an item in neither
form, or whose policies do not name actions of one namespace is refused, so a reworded page fails rather than leaving an
item out. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_lambda_cross_account_actions.py           # rewrite the vendored file
    python3 tools/aws/fetch_lambda_cross_account_actions.py --verify  # online: the file still says what the page does
"""
from __future__ import annotations

import json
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
# What invoking a function URL needs, which tools/aws/fetch_lambda_function_url_permissions.py vendors.
FUNCTION_URL_PERMISSIONS = REPO_ROOT / "tools/aws/sources/lambda-function-url-permissions.json"
# What --verify compares, the file's date aside.
FIELDS = ("grants", "namespace", "quote", "operations")

GRANTS_RE = re.compile(r"With resource-based permissions policies, you can grant other AWS accounts[^.]*\.")
SECTION_RE = re.compile(r"^## Supported API actions\n(?P<section>.*?)(?=^## |\Z)", re.S | re.M)
SENTENCE_RE = re.compile(r"^The following Lambda API actions support resource-based policies(?=:$)", re.M)
ITEM_RE = re.compile(r"^\+ (?P<item>.*)$", re.M)
OPERATION_RE = re.compile(r"\[(?P<name>[A-Z][A-Za-z]+)\]\(https://docs\.aws\.amazon\.com/lambda/latest/api/"
                          r"API_(?P=name)\.html\)")
PERMISSION_RE = re.compile(r"\[(?P<name>[A-Z][A-Za-z]+)\]\([^)]+\) \(permission only\)")
# What a policy's statement gives as its action, one or a list of them, and each action in it.
STATEMENT_ACTION_RE = re.compile(r'"Action"\s*:\s*("[^"]*"|\[[^\]]*\])')
ACTION_RE = re.compile(r'"([^"]*)"')


def namespace(page: str) -> str:
    """The one namespace of the actions the page's policies name."""
    actions = {action for given in STATEMENT_ACTION_RE.findall(page) for action in ACTION_RE.findall(given)}
    found = {action.rpartition(":")[0] for action in actions}
    if len(found) != 1 or "" in found:
        raise ValueError(f"{PAGE} has policies naming {sorted(actions)}, not actions of one namespace: its examples "
                         "changed")
    return found.pop()


def function_url_actions() -> set[str]:
    """The names of the actions invoking a function URL needs (`FUNCTION_URL_PERMISSIONS`)."""
    types = json.loads(FUNCTION_URL_PERMISSIONS.read_text(encoding="utf-8"))["authTypes"]
    return {action.rpartition(":")[2] for each in types for action in each["required"]["actions"]}


def listed(page: str) -> dict:
    """The sentence introducing the page's list, and the operations it lists."""
    section = SECTION_RE.search(page)
    if section is None:
        raise ValueError(f"{PAGE} has no section \"Supported API actions\": its layout changed")
    sentence = SENTENCE_RE.search(section["section"])
    if sentence is None:
        raise ValueError(f"{PAGE} no longer says which actions support resource-based policies: its wording changed")
    operations = set()
    for item in ITEM_RE.findall(section["section"], sentence.end()):
        operation, permission = OPERATION_RE.fullmatch(item), PERMISSION_RE.fullmatch(item)
        if operation is not None:
            operations.add(operation["name"])
        elif permission is not None:
            if permission["name"] not in function_url_actions():
                raise ValueError(f"{PAGE} lists {permission['name']} as a permission only, which is none of the "
                                 "actions a function URL needs: it has no source yet")
        else:
            raise ValueError(f"{PAGE} lists '{item}', neither an operation of the API reference nor an action it "
                             "calls permission only: its layout changed")
    if not operations:
        raise ValueError(f"{PAGE} lists no operation after '{sentence.group(0)}': its layout changed")
    return {"quote": sentence.group(0), "operations": sorted(operations)}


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
                    "account: the sentence saying it grants other accounts, the namespace of the actions its "
                    "policies name, the sentence introducing its list, and the API operations it lists.",
        },
        "grants": grants.group(0),
        "namespace": namespace(page),
        **listed(page),
    }


def fetch_all(fetch=fetch_url) -> dict[str, str]:
    """Each of the sources, by URL."""
    return {url: fetch(url) for url in SOURCES}


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    """Whether the page now gives something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(pages.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "the AWS Lambda Developer Guide", "iam-request-resources-sync",
                                lambda built: f"{len(built['operations'])} operations")


if __name__ == "__main__":
    sys.exit(main())
