#!/usr/bin/env python3
"""Vendor what the ElastiCache and MemoryDB guides say an IAM authentication token needs to connect into
tools/aws/sources/iam-auth-token-permissions.json, a source of the IAM tables.

A cache or cluster user whose authentication mode is IAM signs in with a short-lived token instead of a password: a
SigV4 presigned request its client builds from its credentials and hands over in the Valkey or Redis OSS AUTH or HELLO
command. The connection is no operation of botocore's, and the Service Reference lists its action as a permission only.
Each guide's "Authenticating with IAM" page says what the connection is checked for, in two places this script copies
as they stand:

- The sentence naming the action and what it is granted on:

      The IAM identity needs an associated policy to grant the elasticache:Connect action to the ElastiCache cache and
      ElastiCache user.

      The IAM identity needs an associated policy to grant the memorydb:Connect action to the MemoryDB cluster and
      MemoryDB user.

- The setup's example identity policy, whose statement grants that action on a cache or cluster and a user by ARN.

- The sentences listing the global condition keys a token connection to each kind of resource carries, where the page
  lists them (the MemoryDB guide lists none):

      When using IAM authentication with replication groups, aws:SourceIp and aws:ResourceTag/%s (from associated
      replication groups and users) are supported.

      https://docs.aws.amazon.com/AmazonElastiCache/latest/dg/auth-iam.html
      https://docs.aws.amazon.com/memorydb/latest/devguide/auth-iam.html

A page, a sentence or an example whose layout changed is refused rather than read short, so a refresh never drops a
check. Nothing in the output is written by hand: tools/aws/regen_iam_authorized_actions.py reads each page's action
against the Service Reference's actions of its namespace, its example's resources against the ARN formats of the
resource types the reference lists for that action, and the resources each condition-key sentence names against the
names of those types.

Run from anywhere in the repo:
    python3 tools/aws/fetch_iam_auth_token_permissions.py           # rewrite the vendored file
    python3 tools/aws/fetch_iam_auth_token_permissions.py --verify  # online: the file still says it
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

# Each namespace whose guide says what its IAM authentication tokens need, with that guide's page.
PAGES = {
    "elasticache": "https://docs.aws.amazon.com/AmazonElastiCache/latest/dg/auth-iam.html",
    "memorydb": "https://docs.aws.amazon.com/memorydb/latest/devguide/auth-iam.html",
}
SOURCES = tuple(PAGES.values())
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/iam-auth-token-permissions.json"
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
# What the pages say, the fields a refresh compares; the date it was read on is no change.
FIELDS = ("namespaces",)

GRANT_RE = re.compile(r"The IAM identity needs an associated policy to grant the (?P<action>[a-z0-9-]+:[A-Za-z]+) "
                      r"action to the (?P<resources>[A-Za-z]+(?: [A-Za-z]+)* and [A-Za-z]+(?: [A-Za-z]+)*)\.")
EXAMPLE_RE = re.compile(r'<pre class="programlisting"[^>]*>(?P<example>.*?)</pre>', re.S)
# The sentences listing the global condition keys a token connection to a kind of resource carries, after the one
# introducing them.
CONTEXT_INTRO = "IAM authentication supports the following global condition context keys"
CONTEXT_LEAD = "When using IAM authentication with "
CONTEXT_RE = re.compile(r"When using IAM authentication with (?P<resources>[^,]+), (?P<keys>.+) \(from associated "
                        r"[^)]+\) are supported\.")
KEY = r"aws:[A-Za-z]+(?:/%s)?"
KEYS_RE = re.compile(rf"{KEY}(?:(?:,| and|, and) {KEY})*")


def text(fragment: str) -> str:
    """A fragment of the page as text: tags dropped, spaces collapsed and none left before a stop."""
    plain = re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", " ", fragment))).strip()
    return re.sub(r" ([.,])", r"\1", plain)


def grant(page: str, namespace: str) -> dict:
    """The sentence naming the action a token connection needs and what it is granted on, with that action."""
    found = []
    for paragraph in re.findall(r"<p>(.*?)</p>", page, re.S):
        for match in GRANT_RE.finditer(text(paragraph)):
            found.append({"sentence": match.group(0), "action": match.group("action")})
    if len(found) != 1:
        raise ValueError(f"{PAGES[namespace]} names the action an IAM authentication token needs in {len(found)} "
                         f"sentences, not one: its wording changed")
    if found[0]["action"].split(":", 1)[0] != namespace:
        raise ValueError(f"{PAGES[namespace]} names {found[0]['action']}, which is no {namespace}: action")
    return found[0]


def actions_of(statement: dict) -> list[str]:
    """The actions a statement names, one or a list."""
    action = statement.get("Action")
    return [action] if isinstance(action, str) else action if isinstance(action, list) else []


def example(page: str, namespace: str, action: str) -> list[dict]:
    """The statements of the page's example identity policy that grant `action`, letter case aside, as the page gives
    them. The page's other examples (a trust policy, CLI calls, client code) are no such policy."""
    found = []
    for match in EXAMPLE_RE.finditer(page):
        code = re.sub(r'<div class="code-btn-container">.*?</div></div>', "", match.group("example"), flags=re.S)
        code = re.sub(r"<!--.*?-->", "", code, flags=re.S)
        try:
            policy = json.loads(html.unescape(re.sub(r"<[^>]+>", "", code)))
        except json.JSONDecodeError:
            continue
        statements = policy.get("Statement") if isinstance(policy, dict) else None
        if isinstance(statements, dict):
            statements = [statements]
        if not isinstance(statements, list):
            continue
        granting = [statement for statement in statements if isinstance(statement, dict)
                    and any(named.lower() == action.lower() for named in actions_of(statement))]
        if granting:
            found.append(granting)
    if len(found) != 1:
        raise ValueError(f"{PAGES[namespace]} gives {len(found)} example policies granting {action}, not one: its "
                         f"layout changed")
    for statement in found[0]:
        resources = statement.get("Resource")
        if statement.get("Effect") != "Allow" or not isinstance(resources, list) or not resources \
                or not all(isinstance(resource, str) and resource.startswith("arn:") for resource in resources):
            raise ValueError(f"{PAGES[namespace]} gives an example granting {action} that does not allow it on "
                             f"resources by ARN: its layout changed")
    return found[0]


def context_keys(page: str, namespace: str) -> list[dict]:
    """The sentences listing the global condition keys a token connection to each kind of resource carries, each with
    the resources it names and the keys it lists, as they stand; none where the page introduces none."""
    found = []
    introduced = False
    for paragraph in re.findall(r"<p>(.*?)</p>", page, re.S):
        sentence = text(paragraph)
        introduced = introduced or CONTEXT_INTRO in sentence
        if not sentence.startswith(CONTEXT_LEAD):
            continue
        match = CONTEXT_RE.fullmatch(sentence)
        if match is None or not KEYS_RE.fullmatch(match.group("keys")):
            raise ValueError(f"{PAGES[namespace]} lists the condition keys of an IAM authentication token connection "
                             f"in a sentence whose wording changed: {sentence}")
        found.append({"sentence": sentence, "resources": match.group("resources"),
                      "keys": re.findall(KEY, match.group("keys"))})
    if introduced and not found:
        raise ValueError(f"{PAGES[namespace]} introduces the condition keys of an IAM authentication token connection "
                         f"but lists them in no sentence this script reads: its wording changed")
    return found


def build(fetch) -> dict:
    entries = []
    for namespace, url in PAGES.items():
        page = fetch(url)
        granted = grant(page, namespace)
        entries.append({"namespace": namespace, "page": url, "sentence": granted["sentence"],
                        "action": granted["action"], "example": example(page, namespace, granted["action"]),
                        "contextKeys": context_keys(page, namespace)})
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "For each namespace whose users sign in with an IAM authentication token, its guide's sentence "
                    "naming the action the connection needs and what it is granted on, its example identity policy's "
                    "statements granting that action, and its sentences listing the global condition keys a "
                    "connection to each kind of resource carries, copied as they stand.",
        },
        "namespaces": entries,
    }


def fetch_url(url: str) -> str:
    request = urllib.request.Request(url, headers={"User-Agent": "floci-tools"})
    with urllib.request.urlopen(request, timeout=60) as response:
        return response.read().decode("utf-8")


def stale(vendored: dict, fetch=fetch_url) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(fetch), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "the ElastiCache and MemoryDB guides", "iam-authorized-actions-sync",
                                lambda built: f"{len(built['namespaces'])} namespaces")


if __name__ == "__main__":
    sys.exit(main())
