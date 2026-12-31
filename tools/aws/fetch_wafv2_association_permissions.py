#!/usr/bin/env python3
"""Vendor what AWS's guides say associating a web ACL with a resource needs into
tools/aws/sources/wafv2-association-permissions.json, a source of the IAM tables.

The AWS WAF developer guide lists, under "Actions that require additional permissions settings", the policy statements
each of four operations needs for each type of resource a web ACL protects:

    #### Permissions for `AssociateWebACL`

    **AWS Amplify Gen 3 application**
    Requires permission to call the `amplifygen3:AssociateWebACL` action on the application and to call AWS WAF
    `AssociateWebACL`, `GetPermissionPolicy`, and `PutPermissionPolicy` on a protection pack (web ACL) [...]

    https://docs.aws.amazon.com/waf/latest/developerguide/security_iam_service-with-iam.html

Two of the types have an "Old Permission Setting" and a "New Permission Setting", each of them statements of its own.
The guide leaves out the apps of Amplify Hosting, whose own user guide lists what they need:

    The following IAM permissions are required for associating a web ACL to an Amplify app.

    https://docs.aws.amazon.com/amplify/hosting/userguide/amplify-waf-configuration.html

This script copies every section, type, setting and statement of the first page and the list of the second. A page in
any other layout is refused, so a reworded page fails rather than dropping a check. Nothing in the output is written by
hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_wafv2_association_permissions.py           # rewrite the vendored file
    python3 tools/aws/fetch_wafv2_association_permissions.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_eks_conditions import fetch_url

WAF_PAGE = "https://docs.aws.amazon.com/waf/latest/developerguide/security_iam_service-with-iam.md"
HOSTING_PAGE = "https://docs.aws.amazon.com/amplify/hosting/userguide/amplify-waf-configuration.md"
SOURCES = (WAF_PAGE, HOSTING_PAGE)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/wafv2-association-permissions.json"
# What --verify compares, the file's date aside.
FIELDS = ("operations", "association")

ACTION_RE = re.compile(r"[a-z0-9][a-z0-9-]*:[A-Za-z0-9]+")
SECTION_RE = re.compile(r"^#### Permissions for `(?P<operation>[A-Za-z0-9]+)`\s*$(?P<body>.*?)(?=^#{1,4} |\Z)",
                        re.M | re.S)
# A type's name, a setting's or a block of statements, in the order the page has them. The heading of a note is none.
PART_RE = re.compile(r"^ *\*\*(?!Note\*)(?P<name>[^*\n]+)\*\* *$|^```(?:json)?\n(?P<statements>.*?)^```",
                     re.M | re.S | re.I)
SETTING_RE = re.compile(r"(?:Old|New) Permission Setting")
ASSOCIATION_RE = re.compile(r"The following IAM permissions are required for associating a web ACL to an Amplify app"
                            r"\.\n(?P<actions>(?:\+ \S+ *(?:\n|\Z))+)")


def statements(text: str, where: str) -> list[dict]:
    """The actions and resources of each statement of a block, which holds them without the list around them."""
    found = []
    for statement in json.loads(f"[{text}]"):
        actions, resources = ([value] if isinstance(value, str) else value
                              for value in (statement["Action"], statement["Resource"]))
        if statement.get("Effect") != "Allow" or not actions or not resources \
                or not all(ACTION_RE.fullmatch(action) for action in actions):
            raise ValueError(f"{where} has a statement this script does not read: {statement}")
        found.append({"actions": actions, "resources": resources})
    return found


def section(operation: str, body: str) -> list[dict]:
    """The types of resource of an operation's section, each with its settings."""
    types: list[dict] = []
    for part in PART_RE.finditer(body):
        name, block = part.group("name"), part.group("statements")
        where = f"{WAF_PAGE}, {operation}, {types[-1]['type'] if types else 'its start'}"
        if name and SETTING_RE.fullmatch(name.strip()):
            if not types or any("setting" not in setting for setting in types[-1]["settings"]):
                raise ValueError(f"{where} has a setting of no type")
            types[-1]["settings"].append({"setting": name.strip(), "statements": []})
        elif name:
            types.append({"type": name.strip(), "settings": []})
        else:
            if not types:
                raise ValueError(f"{where} has statements of no type")
            settings = types[-1]["settings"]
            if not settings:
                settings.append({"statements": []})
            if settings[-1]["statements"]:
                raise ValueError(f"{where} has two blocks of statements for one setting")
            settings[-1]["statements"] = statements(block, where)
    if not types or not all(each["settings"] and all(setting["statements"] for setting in each["settings"])
                            for each in types):
        raise ValueError(f"{WAF_PAGE} gives {operation} a type of resource without statements")
    return types


def build(fetch) -> dict:
    operations = {found.group("operation"): section(found.group("operation"), found.group("body"))
                  for found in SECTION_RE.finditer(fetch(WAF_PAGE))}
    if not operations:
        raise ValueError(f"{WAF_PAGE} has no section of the permissions of an operation: its layout changed")
    listed = list(ASSOCIATION_RE.finditer(fetch(HOSTING_PAGE)))
    if len(listed) != 1:
        raise ValueError(f"{HOSTING_PAGE} lists the permissions of an association {len(listed)} times, not once")
    actions = [line.removeprefix("+ ").strip() for line in listed[0].group("actions").strip().splitlines()]
    if not all(ACTION_RE.fullmatch(action) for action in actions):
        raise ValueError(f"{HOSTING_PAGE} lists something other than actions: {actions}")
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The policy statements AWS WAF's operations on the association of a web ACL need for each type of "
                    "resource, from the AWS WAF developer guide, and the actions the association with an app of "
                    "Amplify Hosting needs, from its user guide.",
        },
        "operations": operations,
        "association": {"page": HOSTING_PAGE, "actions": actions},
    }


def fetch_all(fetch=fetch_url) -> dict[str, str]:
    """The pages, by URL."""
    return {url: fetch(url) for url in SOURCES}


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(pages.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "the AWS WAF developer guide and the Amplify Hosting user guide",
                                "iam-authorized-actions-sync",
                                lambda built: f"{len(built['operations'])} operations")


if __name__ == "__main__":
    sys.exit(main())
