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

What the role needs on each kind of target the guide's page on the roles EventBridge assumes gives, in a table of the
target types and a section of statements for several:

    Target type             Permission requirement
    EventBridge event bus   EventBridge event bus targets must have an IAM role that grants events:PutEvents on the
                            target event bus. When the target event bus is in another account, the target bus's
                            resource-based policy must allow the sender account.

    Kinesis streams
    If the target is a Kinesis stream, the role used to send event data to that target must include a policy with the
    following statement:
    - Effect: Allow
    - Action: kinesis:PutRecord
    - Resource: *

    https://docs.aws.amazon.com/eventbridge/latest/userguide/eb-events-iam-roles.html

This script copies from the targets page every sentence of its Permissions section naming RoleARN, and from the
resource-based policies page each section's anchor and title, with the service principals and actions of every
statement of its policy listings that has a service principal. From the roles page's section on the permissions
EventBridge needs to reach targets as a role, it copies each row of the table of target types, with the actions its
requirement names in code (`targetTypes`), and every statement the section gives a role, as a list of its elements or
as a policy listing, with the anchor and title of the subsection it is in and its actions, resources and conditions
(`roleStatements`). A targets page naming no RoleARN in its Permissions section, a resource-based policies page giving
no section such a statement, or a roles page without that section, its table or a statement, is refused, so a reworded
page fails rather than dropping a check. Nothing in the output is written by hand.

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
from datetime import datetime, timezone
from pathlib import Path
from typing import Callable, Iterator

import vendored_sources
from vendored_sources import fetch_url

GUIDE = "https://docs.aws.amazon.com/eventbridge/latest/userguide/"
TARGETS = GUIDE + "eb-targets.html"
RESOURCE_BASED = GUIDE + "eb-use-resource-based.html"
ROLES = GUIDE + "eb-events-iam-roles.html"
SOURCES = (TARGETS, RESOURCE_BASED, ROLES)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/eventbridge-rule-target-permissions.json"
FIELDS = ("roles", "resourcePolicies", "targetTypes", "roleStatements")

PERMISSIONS_ID = "targets-permissions"
# The roles page's section on what EventBridge needs to reach targets as a role.
TARGET_ROLES_ID = "eb-target-permissions"
SECTION_RE = re.compile(r'<h2 id="(?P<id>[^"]+)">(?P<title>.*?)</h2>', re.S)
SUBSECTION_RE = re.compile(r'<h3 id="(?P<id>[^"]+)">(?P<title>.*?)</h3>', re.S)
TABLE_RE = re.compile(r"<table\b.*?</table>", re.S)
ROW_RE = re.compile(r"<tr>(?P<row>.*?)</tr>", re.S)
CELL_RE = re.compile(r"<td[^>]*>(?P<cell>.*?)</td>", re.S)
LIST_TAG_RE = re.compile(r"<(?P<close>/?)(?P<tag>ul|li)\b[^>]*>")
# An element of a statement given as a list, as the page marks it: "<b>Action</b>: ...".
ELEMENT_RE = re.compile(r"^\s*<p><b>(?P<name>[A-Za-z]+)</b>:(?P<value>.*)$", re.S)
# The code an action is named in: a namespace and an operation-like name, as the Service Reference spells actions.
ACTION_CODE_RE = re.compile(r"^[a-z0-9-]+:[A-Z][A-Za-z0-9]*$")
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


def _text(markup: str) -> str:
    """The markup as text, a replaceable value kept as the page spells it."""
    return " ".join(html.unescape(re.sub(r"<!--.*?-->|<[^>]+>", "", COPY_RE.sub("", markup), flags=re.S)).split())


def _balanced(content: str, tag: str) -> list[tuple[int, int]]:
    """The start and end of each outermost element `tag` of the content, those nested in it kept inside it."""
    found, depth, start = [], 0, 0
    for each in LIST_TAG_RE.finditer(content):
        if each.group("tag") != tag:
            continue
        if not each.group("close"):
            if depth == 0:
                start = each.start()
            depth += 1
        elif depth:
            depth -= 1
            if depth == 0:
                found.append((start, each.end()))
    return found


def _inner(element: str) -> str:
    """An element's content, its own tags left out."""
    return element[element.index(">") + 1:element.rindex("<")]


def _listed_statement(items: list[str]) -> dict | None:
    """A statement the page gives as a list of its elements, one item each: "Effect: Allow", "Action: ...",
    "Resource: ..." or "Resources:" with a list of them, and "Condition:" with its operators as a listing. None for a
    list that is no statement."""
    elements: dict[str, str] = {}
    for item in items:
        match = ELEMENT_RE.match(_inner(item))
        if match is None:
            return None
        elements[match.group("name")] = match.group("value")
    if set(elements) - {"Effect", "Action", "Resource", "Resources", "Condition"} or "Action" not in elements:
        return None
    if _text(elements.get("Effect", "")) != "Allow":
        raise ValueError(f"{ROLES} gives a role a statement whose effect is {_text(elements.get('Effect', ''))!r}")
    listed = elements.get("Resources")
    resources = [_text(elements.get("Resource", ""))]
    if listed is not None:
        resources = []
        for outer_start, outer_end in _balanced(listed, "ul"):
            inner = _inner(listed[outer_start:outer_end])
            resources += [_text(inner[start:end]) for start, end in _balanced(inner, "li")]
    conditions = {}
    if "Condition" in elements:
        listing = PRE_RE.search(elements["Condition"])
        if listing is None:
            raise ValueError(f"{ROLES} gives a statement a condition that is no listing")
        conditions = json.loads("{" + _text(listing.group("listing")) + "}")
    return {"actions": [_text(elements["Action"])], "resources": [each for each in resources if each],
            "conditions": conditions}


def _listing_statements(content: str) -> list[tuple[int, dict]]:
    """Each statement naming no principal of the content's policy listings, with where its listing starts."""
    found = []
    for listing in PRE_RE.finditer(content):
        text = html.unescape(re.sub(r"<!--.*?-->|<[^>]+>", "", COPY_RE.sub("", listing.group("listing")), flags=re.S))
        try:
            policy = json.loads(text)
        except ValueError:
            continue
        for statement in policy.get("Statement", []) if isinstance(policy, dict) else []:
            if isinstance(statement, dict) and "Principal" not in statement and statement.get("Effect") == "Allow":
                found.append((listing.start(), {"actions": _listed(statement.get("Action")),
                                                "resources": _listed(statement.get("Resource")),
                                                "conditions": statement.get("Condition") or {}}))
    return found


def _introduced(content: str, at: int) -> str:
    """The last paragraph of the content before `at`, as text: the sentence introducing what follows."""
    paragraphs = list(PARAGRAPH_RE.finditer(content[:at]))
    return _text(paragraphs[-1].group("paragraph")) if paragraphs else ""


def _target_roles_section(page: str) -> str:
    content = [content for anchor, _, content in sections(page) if anchor == TARGET_ROLES_ID]
    if len(content) != 1:
        raise ValueError(f"{ROLES} has no section {TARGET_ROLES_ID}: its layout changed")
    return content[0]


def target_types(page: str) -> list[dict]:
    """Each row of the table of target types of the roles page's section on reaching targets as a role: the target
    type and the requirement as they stand, and each action the requirement names in code."""
    tables = TABLE_RE.findall(_target_roles_section(page))
    if len(tables) != 1:
        raise ValueError(f"{ROLES} gives {len(tables)} tables of target types, not one")
    found = []
    for row in ROW_RE.finditer(tables[0]):
        cells = CELL_RE.findall(row.group("row"))
        if not cells:
            continue
        if len(cells) != 2:
            raise ValueError(f"{ROLES} has a row of target types of {len(cells)} cells, not two")
        actions = [code for code in (_text(each) for each in CODE_RE.findall(cells[1])) if ACTION_CODE_RE.match(code)]
        found.append({"targetType": _text(cells[0]), "requirement": _text(cells[1]), "actions": actions})
    if not found:
        raise ValueError(f"{ROLES} gives no row of target types")
    return found


def role_statements(page: str) -> list[dict]:
    """Every statement the roles page's section on reaching targets as a role gives a role, as a list of its elements
    or in a policy listing, in the page's order, with the anchor and title of the subsection it is in and the sentence
    introducing it."""
    section = _target_roles_section(page)
    found = []
    heads = list(SUBSECTION_RE.finditer(section))
    for index, head in enumerate(heads):
        content = section[head.end():heads[index + 1].start() if index + 1 < len(heads) else len(section)]
        title = " ".join(html.unescape(re.sub(r"<[^>]+>", "", head.group("title"))).split())
        given = []
        for start, end in _balanced(content, "ul"):
            listed = _inner(content[start:end])
            statement = _listed_statement([listed[item_start:item_end]
                                           for item_start, item_end in _balanced(listed, "li")])
            if statement is not None:
                given.append((start, statement))
        given += _listing_statements(content)
        found += [{"section": head.group("id"), "title": title, "sentence": _introduced(content, at), **statement}
                  for at, statement in sorted(given, key=lambda each: each[0])]
    if not found:
        raise ValueError(f"{ROLES} gives no statement for a role in its section {TARGET_ROLES_ID}: its layout changed")
    return found


def build(fetch: Callable[[str], str]) -> dict:
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Every sentence of the EventBridge user guide's targets page's Permissions section naming RoleARN, "
                    "and each section of its resource-based policies page, with the service principals and actions "
                    "of every statement of its policy listings that has a service principal; and each row of the "
                    "table of target types of its roles page's section on reaching targets as a role, with the "
                    "actions its requirement names in code, and every statement that section gives a role, with its "
                    "subsection, actions, resources and conditions.",
        },
        "roles": roles(fetch(TARGETS)),
        "resourcePolicies": resource_policies(fetch(RESOURCE_BASED)),
        "targetTypes": target_types(fetch(ROLES)),
        "roleStatements": role_statements(fetch(ROLES)),
    }


def stale(vendored: dict, fetch: Callable[[str], str] = fetch_url) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(fetch), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "the EventBridge user guide", "iam-authorized-actions-sync",
                                lambda built: f"{len(built['roles'])} role sentences, "
                                              f"{len(built['resourcePolicies'])} resource-based policy sections, "
                                              f"{len(built['targetTypes'])} target types, "
                                              f"{len(built['roleStatements'])} role statements")


if __name__ == "__main__":
    sys.exit(main())
