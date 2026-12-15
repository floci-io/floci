#!/usr/bin/env python3
"""Vendor what AWS's user guides say an operation needs beside its own action, where neither botocore nor the Service
Reference says it, into tools/aws/sources/required-together-permissions.json, a source of the IAM tables.

The AWS CodeArtifact user guide says getting an authorization token needs an action of STS as well as CodeArtifact's
own, in sentences this script copies as they stand:

    Both the sts:GetServiceBearerToken and the codeartifact:GetAuthorizationToken permissions are required to call the
    CodeArtifact GetAuthorizationToken API.

    https://docs.aws.amazon.com/codeartifact/latest/ug/tokens-authentication.html

    The codeartifact:GetAuthorizationToken and sts:GetServiceBearerToken permissions are required to call the
    GetAuthorizationToken API.

    https://docs.aws.amazon.com/codeartifact/latest/ug/security_iam_id-based-policy-examples.html

The Service Reference lists only `codeartifact:GetAuthorizationToken` for the operation, and no dependent action. Its
`sts:GetServiceBearerToken` takes no resource type and two condition keys, `sts:AWSServiceName` and
`sts:DurationSeconds`, whose values neither source gives. The example policies of the second page grant the action
only under a condition naming them:

    "Condition": {"StringEquals": {"sts:AWSServiceName": "codeartifact.amazonaws.com"}}

This script copies each statement of those example policies granting an action such a sentence names, with its
condition, so the generator can read what a request carries in each key. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_required_together_permissions.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_required_together_permissions.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import html
import json
import re
import sys
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources

# Each page saying an operation needs an action beside its own, or giving example policies granting such an action.
PAGES = (
    "https://docs.aws.amazon.com/codeartifact/latest/ug/tokens-authentication.html",
    "https://docs.aws.amazon.com/codeartifact/latest/ug/security_iam_id-based-policy-examples.html",
)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/required-together-permissions.json"
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
# What the pages say, the fields a refresh compares; the date it was read on is no change.
FIELDS = ("requiredTogether", "examples")

NAME = r"[a-z0-9-]+:[A-Z][A-Za-z]+"
# A sentence saying two permissions are required to call an operation, with or without its service's name.
TOGETHER_RE = re.compile(rf"^(?:Both the|The) (?P<first>{NAME}) and (?:the )?(?P<second>{NAME}) permissions are "
                         rf"required to call the (?:[A-Z][A-Za-z]+ )?(?P<operation>[A-Z][A-Za-z]+) API\.$")


def text(fragment: str) -> str:
    """A fragment of the page as text: tags dropped, spaces collapsed and none left before a stop."""
    plain = re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", " ", fragment))).strip()
    return re.sub(r" ([.,])", r"\1", plain)


def code(fragment: str) -> str:
    """A code block as the text it shows, the page's copy button left out and nothing put between its parts."""
    fragment = re.sub(r'<div class="code-btn-container">.*?</div></div>', "", fragment, flags=re.S)
    return html.unescape(re.sub(r"<[^>]+>", "", re.sub(r"<!--.*?-->", "", fragment, flags=re.S))).strip()


def sentences(page: str, url: str) -> list[dict]:
    """Each sentence of the page saying two permissions are required to call an operation, with the operation and the
    two actions, as the page names them."""
    found = []
    for paragraph in re.findall(r"<p>(.*?)</p>", page, re.S):
        sentence = text(paragraph)
        match = TOGETHER_RE.match(sentence)
        if match is None:
            continue
        actions = [match.group("first"), match.group("second")]
        if len(set(actions)) != 2:
            raise ValueError(f"{url} says '{sentence}', which names one permission twice: its wording changed")
        found.append({"page": url, "sentence": sentence, "operation": match.group("operation"), "actions": actions})
    return found


def examples(page: str, url: str, actions: set[str]) -> list[dict]:
    """Each statement of the page's example policies granting one of `actions` by its name, with that action and the
    statement's condition, none where it has none. A code block that is no JSON policy is no example."""
    found = []
    for block in re.findall(r"<pre[^>]*>(.*?)</pre>", page, re.S):
        try:
            policy = json.loads(code(block))
        except ValueError:
            continue
        statements = policy.get("Statement") if isinstance(policy, dict) else None
        for statement in statements if isinstance(statements, list) else []:
            named = statement.get("Action") if isinstance(statement, dict) else None
            named = [named] if isinstance(named, str) else named if isinstance(named, list) else []
            for action in sorted(actions & set(named)):
                if statement.get("Effect") == "Allow":
                    found.append({"page": url, "action": action, "condition": statement.get("Condition")})
    return found


def build(fetch) -> dict:
    read = {url: fetch(url) for url in PAGES}
    together = [entry for url, page in read.items() for entry in sentences(page, url)]
    if not together:
        raise ValueError(f"none of {list(PAGES)} says two permissions are required to call an operation: their "
                         f"wording changed")
    named = {action for entry in together for action in entry["actions"]}
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each sentence of the pages saying two permissions are required to call an operation, copied as "
                    "it stands, with the operation and the two actions; and each statement of their example policies "
                    "granting one of those actions by name, with the action and the statement's condition.",
        },
        "requiredTogether": together,
        "examples": [example for url, page in read.items() for example in examples(page, url, named)],
    }


def fetch_url(url: str) -> str:
    request = urllib.request.Request(url, headers={"User-Agent": "floci-tools"})
    with urllib.request.urlopen(request, timeout=60) as response:
        return response.read().decode("utf-8")


def stale(vendored: dict, fetch=fetch_url) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(fetch), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, PAGES, FIELDS, fetch, build,
                                "the user guides", "iam-authorized-actions-sync",
                                lambda built: f"{len(built['requiredTogether'])} sentences, "
                                              f"{len(built['examples'])} example statements")


if __name__ == "__main__":
    sys.exit(main())
