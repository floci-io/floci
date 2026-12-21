#!/usr/bin/env python3
"""Vendor what the Aurora user guide says an Amazon RDS Data API request needs of AWS Secrets Manager into
tools/aws/sources/rds-data-secret-permissions.json, a source of the IAM tables.

A Data API request names a secret holding the database's credentials, which Data API reads for the caller. Neither the
Service Reference nor botocore says with which permission. The Aurora user guide's page on authorizing access to the
Data API does, in a sentence and in the minimum policy it gives a user:

    Data API transparently calls Secrets Manager, which allows (or denies) the user's request for the secret.

    For example, the following policy shows an example of the minimum required permissions for a user to access Data
    API for the DB cluster identified by its ARN.

    https://docs.aws.amazon.com/AmazonRDS/latest/AuroraUserGuide/data-api.access.html

and, of a policy using tags, which secret that is: "It then calls Secrets Manager to retrieve the value of the user's
secret in the request."

This script copies those sentences and the minimum policy's statements, each with its actions and resources. A sentence
or a policy in any other form is refused, so a reworded page fails rather than dropping a check. Nothing in the output
is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_rds_data_secret_permissions.py           # rewrite the vendored file
    python3 tools/aws/fetch_rds_data_secret_permissions.py --verify  # online: the file still says what the page does
"""
from __future__ import annotations

import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_eks_conditions import fetch_url

PAGE = "https://docs.aws.amazon.com/AmazonRDS/latest/AuroraUserGuide/data-api.access.md"
SOURCES = (PAGE,)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/rds-data-secret-permissions.json"
# What --verify compares, the file's date aside.
FIELDS = ("calls", "secret", "minimumPolicy")

CALLS_RE = re.compile(r"Data API transparently calls (?P<service>[A-Z][A-Za-z ]+), which allows \(or denies\) the "
                      r"user's request for the secret\.")
SECRET_RE = re.compile(r"It then calls (?P<service>[A-Z][A-Za-z ]+) to retrieve the value of the user's secret in the "
                       r"request\.")
MINIMUM_RE = re.compile(r"For example, the following policy shows an example of the minimum required permissions for a "
                        r"user to access Data API for the DB cluster identified by its ARN\.")
JSON_BLOCK_RE = re.compile(r"```json\n(?P<body>.*?)\n```", re.S)
PLACEHOLDER_RE = re.compile(r"\{\{+([^{}]*)\}\}+")


def sentence(pattern: re.Pattern, page: str) -> re.Match:
    """The one place the page says what `pattern` reads."""
    found = list(pattern.finditer(page))
    if len(found) != 1:
        raise ValueError(f"{PAGE} says '{pattern.pattern}' {len(found)} times, not once: its wording changed")
    return found[0]


def minimum_policy(page: str, after: int) -> list[dict]:
    """The statements of the first policy after the sentence giving the minimum required permissions, each with its
    actions and its resources, a placeholder as its text."""
    block = JSON_BLOCK_RE.search(page, after)
    if block is None:
        raise ValueError(f"{PAGE} gives no policy after its minimum required permissions: its layout changed")
    try:
        policy = json.loads(PLACEHOLDER_RE.sub(lambda match: match.group(1), block.group("body")))
    except json.JSONDecodeError as error:
        raise ValueError(f"{PAGE} gives a minimum policy that is not JSON ({error})") from error
    found = []
    for statement in policy.get("Statement") or []:
        actions, resources = statement.get("Action"), statement.get("Resource")
        if statement.get("Effect") != "Allow" or not actions or not resources or statement.get("Condition"):
            raise ValueError(f"{PAGE} gives a minimum policy statement {statement} that does not allow actions on "
                             f"resources unconditionally")
        found.append({"actions": [actions] if isinstance(actions, str) else list(actions),
                      "resources": [resources] if isinstance(resources, str) else list(resources)})
    if len(found) < 2:
        raise ValueError(f"{PAGE} gives a minimum policy of {len(found)} statements, not the Data API's and the "
                         f"secret's")
    return found


def build(fetch) -> dict:
    page = fetch(PAGE)
    calls = sentence(CALLS_RE, page)
    secret = sentence(SECRET_RE, page)
    minimum = sentence(MINIMUM_RE, page)
    if secret.group("service") != calls.group("service"):
        raise ValueError(f"{PAGE} says Data API calls {calls.group('service')} and reads the user's secret from "
                         f"{secret.group('service')}")
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "That the Data API calls Secrets Manager for the secret a request names, as its caller, and the "
                    "minimum policy a user needs for it, from the Aurora user guide.",
        },
        "calls": {"service": calls.group("service"), "sentence": calls.group(0)},
        "secret": {"sentence": secret.group(0)},
        "minimumPolicy": {"sentence": minimum.group(0), "statements": minimum_policy(page, minimum.end())},
    }


def fetch_all(fetch=fetch_url) -> dict[str, str]:
    """The page, by URL."""
    return {url: fetch(url) for url in SOURCES}


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    """Whether the page now gives something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(pages.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "the Aurora user guide", "iam-authorized-actions-sync",
                                lambda built: f"{len(built['minimumPolicy']['statements'])} minimum policy statements")


if __name__ == "__main__":
    sys.exit(main())
