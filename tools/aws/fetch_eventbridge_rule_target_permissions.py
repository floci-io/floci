#!/usr/bin/env python3
"""Vendor what the EventBridge user guide says a rule needs to reach its targets into
tools/aws/sources/eventbridge-rule-target-permissions.json, a source of the IAM tables.

A rule reaches a target either through the target's resource-based policy or as the IAM role in the target's RoleArn,
and neither the Service Reference nor botocore says which for which target. The guide's page on targets says a rule's
permissions are a role's:

    To make API calls on the resources that you own, EventBridge needs appropriate permissions. Specify an IAM
    execution role using the EventBridge console, or by setting the RoleARN parameter in PutTargets.

    https://docs.aws.amazon.com/eventbridge/latest/userguide/eb-targets.html

and its page on resource-based policies gives a section for each kind of target EventBridge reaches through one, with
the policy statement granting it:

    "Action": "lambda:InvokeFunction", "Principal": {"Service": "events.amazonaws.com"}

    https://docs.aws.amazon.com/eventbridge/latest/userguide/eb-use-resource-based.html

This script copies from the targets page every sentence of its Permissions section naming RoleARN, and from the
resource-based policies page each section's anchor and title, with the service principals and actions of every
statement of its policy listings that has a service principal. A targets page naming no RoleARN in its Permissions
section, or a resource-based policies page giving no section such a statement, is refused, so a reworded page fails
rather than dropping a check. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_eventbridge_rule_target_permissions.py           # rewrite the vendored file
    python3 tools/aws/fetch_eventbridge_rule_target_permissions.py --verify  # online: the file still says what the
                                                                             # pages do
"""
from __future__ import annotations

import html
import json
import re
import sys
import urllib.request
from datetime import datetime, timezone
from pathlib import Path
from typing import Callable, Iterator

import vendored_sources

GUIDE = "https://docs.aws.amazon.com/eventbridge/latest/userguide/"
TARGETS = GUIDE + "eb-targets.html"
RESOURCE_BASED = GUIDE + "eb-use-resource-based.html"
SOURCES = (TARGETS, RESOURCE_BASED)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/eventbridge-rule-target-permissions.json"
FIELDS = ("roles", "resourcePolicies")

PERMISSIONS_ID = "targets-permissions"
SECTION_RE = re.compile(r'<h2 id="(?P<id>[^"]+)">(?P<title>.*?)</h2>', re.S)
PRE_RE = re.compile(r"<pre[^>]*>(?P<listing>.*?)</pre>", re.S)
# The copy button a listing opens with, which is no part of its text.
COPY_RE = re.compile(r'<div class="code-btn-container">.*?</div></div>', re.S)
PARAGRAPH_RE = re.compile(r"<p>(?P<paragraph>(?:(?!<p>).)*?)</p>", re.S)
CODE_RE = re.compile(r'<code class="code">(?P<code>[^<]*)</code>')
# The code of a sentence is marked, so the member it names is told from the words around it.
OPEN, CLOSE = "\x00", "\x01"
SENTENCE_END_RE = re.compile(f"(?<=\\.)\\s+(?={OPEN}?[A-Z])")
ROLE_MEMBER = f"{OPEN}RoleARN{CLOSE}"


def body(page: str) -> str:
    """The page's own content, its navigation left out."""
    match = re.search(r'<div id="main-col-body">(?P<body>.*?)(?:<div class="prev-next"|$)', page, re.S)
    return match.group("body") if match else page


def sections(page: str) -> list[tuple[str, str, str]]:
    """Each second-level section of the page's content: its anchor, its title as text and its markup."""
    content = body(page)
    found = list(SECTION_RE.finditer(content))
    return [(each.group("id"), " ".join(html.unescape(re.sub(r"<[^>]+>", "", each.group("title"))).split()),
             content[each.end():found[index + 1].start() if index + 1 < len(found) else len(content)])
            for index, each in enumerate(found)]


def sentences(content: str) -> list[str]:
    """Each sentence of the content's paragraphs as text, its code marked."""
    found = []
    for paragraph in PARAGRAPH_RE.finditer(PRE_RE.sub("", content)):
        marked = CODE_RE.sub(lambda code: f"{OPEN}{code.group('code')}{CLOSE}", paragraph.group("paragraph"))
        flat = " ".join(html.unescape(re.sub(r"<[^>]+>", "", marked)).split())
        found += [each for each in SENTENCE_END_RE.split(flat) if each]
    return found


def plain(sentence: str) -> str:
    return sentence.replace(OPEN, "").replace(CLOSE, "")


def roles(page: str) -> list[dict]:
    """Each sentence of the targets page's Permissions section naming RoleARN."""
    found = [{"sentence": plain(sentence)} for anchor, _, content in sections(page) if anchor == PERMISSIONS_ID
             for sentence in sentences(content) if ROLE_MEMBER in sentence]
    if not found:
        raise ValueError(f"{TARGETS} names no RoleARN in its Permissions section: its wording changed")
    return found


def _listed(value) -> list[str]:
    """A policy element as the list of strings it gives, a lone string being a list of one."""
    if isinstance(value, str):
        return [value]
    return [each for each in value if isinstance(each, str)] if isinstance(value, list) else []


def _statements(node) -> Iterator[dict]:
    """Every statement of a policy listing, at any depth: an object with an Action and a Principal."""
    if isinstance(node, dict):
        if "Action" in node and "Principal" in node:
            yield node
        for value in node.values():
            yield from _statements(value)
    elif isinstance(node, list):
        for value in node:
            yield from _statements(value)


def statements(content: str) -> list[dict]:
    """The service principals and actions of each statement of the section's policy listings that has a service
    principal. A listing that is no JSON, such as a command, is no policy."""
    found = []
    for listing in PRE_RE.finditer(content):
        text = html.unescape(re.sub(r"<!--.*?-->|<[^>]+>", "", COPY_RE.sub("", listing.group("listing")), flags=re.S))
        try:
            policy = json.loads(text)
        except ValueError:
            continue
        for statement in _statements(policy):
            principal = statement["Principal"]
            principals = _listed(principal.get("Service")) if isinstance(principal, dict) else []
            if principals:
                found.append({"principals": principals, "actions": _listed(statement["Action"])})
    return found


def resource_policies(page: str) -> list[dict]:
    """Each section of the resource-based policies page whose listings give a statement with a service principal."""
    found = [{"section": anchor, "title": title, "statements": given} for anchor, title, content in sections(page)
             if (given := statements(content))]
    if not found:
        raise ValueError(f"{RESOURCE_BASED} gives no section a policy statement with a service principal: its "
                         f"layout changed")
    return found


def build(fetch: Callable[[str], str]) -> dict:
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Every sentence of the EventBridge user guide's targets page's Permissions section naming RoleARN, "
                    "and each section of its resource-based policies page, with the service principals and actions "
                    "of every statement of its policy listings that has a service principal.",
        },
        "roles": roles(fetch(TARGETS)),
        "resourcePolicies": resource_policies(fetch(RESOURCE_BASED)),
    }


def fetch_url(url: str) -> str:
    request = urllib.request.Request(url, headers={"User-Agent": "floci-tools"})
    with urllib.request.urlopen(request, timeout=60) as response:
        return response.read().decode("utf-8")


def stale(vendored: dict, fetch: Callable[[str], str] = fetch_url) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(fetch), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "the EventBridge user guide", "iam-authorized-actions-sync",
                                lambda built: f"{len(built['roles'])} role sentences, "
                                              f"{len(built['resourcePolicies'])} resource-based policy sections")


if __name__ == "__main__":
    sys.exit(main())
