#!/usr/bin/env python3
"""Vendor what AWS's documentation says a Parameter Store read of a Secrets Manager secret needs into
tools/aws/sources/ssm-secret-references.json, a source of the IAM tables.

A Parameter Store parameter can reference a Secrets Manager secret, which Parameter Store reads for the caller. Neither
the Service Reference nor botocore says with which permission. The Systems Manager user guide's page on referencing
Secrets Manager secrets gives the name such a parameter has, the operations reading one and that the caller's
permission on the secret decides the read:

    When you reference a Secrets Manager secret, the name must begin with the following reserved path:
    /aws/reference/secretsmanager/.

    You can only retrieve Secrets Manager secrets by using the GetParameter and GetParameters API operations.

    If you reference a Secrets Manager secret in a Parameter Store parameter, and you don't have permission to access
    that secret, then the reference fails.

    https://docs.aws.amazon.com/systems-manager/latest/userguide/integration-ps-secretsmanager.html

and the Amazon ECS developer guide's page on the task execution role names that permission:

    secretsmanager:GetSecretValue \u2014 Required if you are referencing a Secrets Manager secret either directly or if
    your Systems Manager Parameter Store parameter is referencing a Secrets Manager secret in a task definition.

    https://docs.aws.amazon.com/AmazonECS/latest/developerguide/task_execution_IAM_role.html

This script copies each of those sentences with what it names. A sentence in any other form is refused, so a reworded
page fails rather than dropping a check. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_ssm_secret_references.py           # rewrite the vendored file
    python3 tools/aws/fetch_ssm_secret_references.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import html
import re
import sys
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources

PAGE = "https://docs.aws.amazon.com/systems-manager/latest/userguide/integration-ps-secretsmanager.html"
ECS = "https://docs.aws.amazon.com/AmazonECS/latest/developerguide/task_execution_IAM_role.html"
PAGES = (PAGE, ECS)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/ssm-secret-references.json"
FIELDS = ("path", "operations", "refusal", "permission")

PATH_RE = re.compile(r"\bWhen you reference a Secrets Manager secret, the name must begin with the following "
                     r"reserved path: (?P<path>/[\w/-]+/)\.")
OPERATIONS_RE = re.compile(r"\bYou can only retrieve Secrets Manager secrets by using the (?P<first>[A-Z]\w+) and "
                           r"(?P<second>[A-Z]\w+) API operations\.")
REFUSAL_RE = re.compile(r"\bIf you reference a Secrets Manager secret in a Parameter Store parameter, and you don't "
                        r"have permission to access that secret, then the reference fails\.")
PERMISSION_RE = re.compile(r"\b(?P<action>secretsmanager:[A-Z]\w+) \u2014 Required if you are referencing a Secrets "
                           r"Manager secret either directly or if your Systems Manager Parameter Store parameter is "
                           r"referencing a Secrets Manager secret in a task definition\.")


def text(page: str) -> str:
    """The page's text, its markup taken out and its white space one space, as a reader reads it."""
    return " ".join(html.unescape(re.sub(r"<[^>]+>", "", page)).split())


def one(page: str, url: str, pattern: re.Pattern, what: str) -> re.Match:
    found = list(pattern.finditer(text(page)))
    if len(found) != 1:
        raise ValueError(f"{url} says {what} {len(found)} times, not once: its wording changed")
    return found[0]


def build(fetch) -> dict:
    path = one(fetch(PAGE), PAGE, PATH_RE, "the name of a parameter referencing a secret")
    operations = one(fetch(PAGE), PAGE, OPERATIONS_RE, "the operations reading a secret")
    refusal = one(fetch(PAGE), PAGE, REFUSAL_RE, "that a reference to a secret the caller may not read fails")
    permission = one(fetch(ECS), ECS, PERMISSION_RE, "the permission a parameter referencing a secret needs")
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The reserved path of a parameter referencing a Secrets Manager secret, the operations reading one "
                    "and that the caller's permission on the secret decides the read, from the Systems Manager user "
                    "guide, and the permission that is, from the Amazon ECS developer guide, each with its sentence.",
        },
        "path": {"path": path.group("path"), "sentence": path.group(0)},
        "operations": {"operations": [operations.group("first"), operations.group("second")],
                       "sentence": operations.group(0)},
        "refusal": {"sentence": refusal.group(0)},
        "permission": {"action": permission.group("action"), "sentence": permission.group(0)},
    }


def fetch_url(url: str) -> str:
    request = urllib.request.Request(url, headers={"User-Agent": "floci-tools"})
    with urllib.request.urlopen(request, timeout=60) as response:
        return response.read().decode("utf-8")


def stale(vendored: dict, page: str, ecs: str) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build({PAGE: page, ECS: ecs}.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, PAGES, FIELDS, fetch, build,
                                "the Systems Manager user guide and the Amazon ECS developer guide",
                                "iam-authorized-actions-sync",
                                lambda built: f"{len(built['operations']['operations'])} operations")


if __name__ == "__main__":
    sys.exit(main())
