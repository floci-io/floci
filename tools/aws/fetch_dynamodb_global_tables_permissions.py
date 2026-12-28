#!/usr/bin/env python3
"""Vendor what the Amazon DynamoDB developer guide's global tables security pages say each operation on a global table
needs permission for, and where, into tools/aws/sources/dynamodb-global-tables-permissions.json, a source of the IAM
tables.

The Service Reference authorizes UpdateTable by the actions a replica it adds needs, but not where they are needed, and
botocore names only the one each kind of replica update invokes ("A new replica to be added to an existing regional
table or global table. This request invokes the CreateTableReplica action in the destination Region."). The pages
give each sentence before the actions it lists:

    You must have the following permissions on the table resource in the Regions for the replicas to be added:
      dynamodb:CreateTable, dynamodb:CreateTableReplica, dynamodb:Query, ... (each an item of its own)

    https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/globaltables-security.html
    https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/globaltables_MA_security.html

The legacy (2017.11.29) version's page gives what CreateGlobalTable and UpdateGlobalTable need the same way, its whole
page under its title on IAM:

    To create and maintain global tables in DynamoDB, you must have the dynamodb:CreateGlobalTable permission to access
    each of the following: ...

    https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/gt_IAM.html

This script copies each sentence of the pages' section on IAM that names an action as code or ends a paragraph a list
of actions follows, with the heading it is under, the names it sets as code and the actions of that list, as they
stand, and, for one ending a paragraph, the paragraph's sentences before it, which may name what the list is for:

    Global tables require cross-Region replication, which DynamoDB manages through the
    AWSServiceRoleForDynamoDBReplication service-linked role (SLR). The following permission allows DynamoDB to
    create this role automatically when you create a global table for the first time:
      iam:CreateServiceLinkedRole
 Nothing in the output is written by hand, and the generator reads it against botocore's requests.

Run from anywhere in the repo:
    python3 tools/aws/fetch_dynamodb_global_tables_permissions.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_dynamodb_global_tables_permissions.py --verify  # online: the file still says what they do
"""
from __future__ import annotations

import re
import sys
from datetime import datetime, timezone
from html.parser import HTMLParser
from pathlib import Path

import vendored_sources
from fetch_dynamodb_permissions import fetch_url

SOURCES = (
    "https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/globaltables-security.html",
    "https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/globaltables_MA_security.html",
    "https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/gt_IAM.html",
)
REPO_ROOT = Path(__file__).resolve().parents[2]
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
OUTPUT = REPO_ROOT / "tools/aws/sources/dynamodb-global-tables-permissions.json"
FIELDS = ("pages",)
# The heading of each page's section on the permissions its operations need, as the tag and the text it has: the
# current version's pages give it a section, the legacy version's page the whole page under its title.
SECTION = ("h2", "How global tables use AWS IAM")
SECTIONS = {SOURCES[0]: SECTION, SOURCES[1]: SECTION, SOURCES[2]: ("h1", "Using IAM with global tables")}
# An IAM action as a page sets it as code.
ACTION_RE = re.compile(r"^[a-z0-9-]+:[A-Za-z0-9]+$")
EMPTY_TAGS = {"area", "base", "br", "col", "embed", "hr", "img", "input", "link", "meta", "source", "track", "wbr"}
# Where a name set as code starts and ends in a paragraph's text, so each sentence keeps the names it sets.
CODE_START, CODE_END = "\x02", "\x03"
MARKED_RE = re.compile(CODE_START + "(.*?)" + CODE_END, re.S)


class _Element:
    def __init__(self, tag: str, attrs: list[tuple[str, str | None]], parent: _Element | None):
        self.tag, self.attrs, self.parent = tag, dict(attrs), parent
        self.children: list[_Element | str] = []

    def elements(self) -> list[_Element]:
        return [child for child in self.children if isinstance(child, _Element)]

    def walk(self):
        for child in self.elements():
            yield child
            yield from child.walk()

    def marked(self) -> str:
        """The element's text, spaces collapsed, each name it sets as code between `CODE_START` and `CODE_END`."""
        def part(child: _Element | str) -> str:
            if isinstance(child, str):
                return child
            inner = child.marked()
            return " " + (CODE_START + MARKED_RE.sub(r"\1", inner) + CODE_END if child.tag == "code" else inner) + " "
        joined = re.sub(r"\s+", " ", "".join(part(child) for child in self.children)).strip()
        joined = re.sub(r"\s+" + CODE_END, CODE_END, joined)
        joined = re.sub(r"(" + CODE_START + r"|\()\s+", r"\1", joined)
        return re.sub(r"\s+([.,:)])", r"\1", joined)

    def text(self) -> str:
        return MARKED_RE.sub(r"\1", self.marked())

    def codes(self) -> list[str]:
        return MARKED_RE.findall(self.marked())

    def sentences(self) -> list[dict]:
        """The element's text sentence by sentence, each with the names it sets as code, in order."""
        return [{"text": MARKED_RE.sub(r"\1", part), "code": MARKED_RE.findall(part)}
                for part in re.split(r"(?<=\.)\s+(?=[A-Z" + CODE_START + "])", self.marked()) if part]


class _Tree(HTMLParser):
    """A page as a tree of its elements, enough to read a section's paragraphs and the lists that follow them."""

    def __init__(self, page: str):
        super().__init__(convert_charrefs=True)
        self.root = self.at = _Element("root", [], None)
        self.feed(page)
        self.close()

    def handle_starttag(self, tag, attrs):
        element = _Element(tag, attrs, self.at)
        self.at.children.append(element)
        if tag not in EMPTY_TAGS:
            self.at = element

    def handle_endtag(self, tag):
        open_element = self.at
        while open_element.parent is not None and open_element.tag != tag:
            open_element = open_element.parent
        if open_element.parent is not None:
            self.at = open_element.parent

    def handle_data(self, data):
        self.at.children.append(data)


def listed_actions(element: _Element | None) -> list[str]:
    """The actions of a list each of whose items starts with one, as the pages list them; none for anything else."""
    if element is None or "itemizedlist" not in (element.attrs.get("class") or ""):
        return []
    lists = [found for found in ([element] if element.tag == "ul" else element.elements()) if found.tag == "ul"]
    items = [item for found in lists for item in found.elements() if item.tag == "li"]
    actions = [(item.codes() or [""])[0] for item in items]
    return actions if items and all(ACTION_RE.match(action) for action in actions) else []


def read_page(page: str, url: str) -> dict:
    """Each sentence of the page's section on IAM (`SECTIONS`) naming an action as code or ending a paragraph a list of
    actions follows: the heading it is under, its text, the names it sets as code, and the actions of that list. The
    section runs to the next heading of its level or above, and a heading below its level heads what follows it."""
    tag, title = SECTIONS[url]
    level = int(tag[1])
    above = {f"h{number}" for number in range(1, level + 1)}
    below = {f"h{number}" for number in range(level + 1, 5)}
    headings = [element for element in _Tree(page).root.walk() if element.tag == tag and element.text() == title]
    if len(headings) != 1:
        raise ValueError(f"{url} has {len(headings)} sections headed '{title}', not one: its layout changed")
    siblings = headings[0].parent.elements()
    after = siblings[siblings.index(headings[0]) + 1:]
    section = after[:next((index for index, element in enumerate(after) if element.tag in above), len(after))]
    requirements: list[dict] = []
    heading = [title]

    def visit(elements: list[_Element]) -> None:
        listed: set[int] = set()
        for index, element in enumerate(elements):
            if index in listed or element.tag == "pre":
                continue
            if element.tag in below:
                heading[0] = element.text()
            elif element.tag == "p":
                actions = listed_actions(elements[index + 1] if index + 1 < len(elements) else None)
                if actions:
                    listed.add(index + 1)
                said = element.sentences()
                for place, found in enumerate(said):
                    ending = actions if place == len(said) - 1 else []
                    if ending or any(ACTION_RE.match(code) for code in found["code"]):
                        lead = [before["text"] for before in said[:place]] if ending else []
                        requirements.append({"section": heading[0], **found, "actions": ending,
                                             **({"lead": lead} if lead else {})})
            else:
                visit(element.elements())

    visit(section)
    if not requirements:
        raise ValueError(f"{url}'s section '{title}' names no permission: its layout changed")
    return {"page": url, "requirements": requirements}


def build(fetch) -> dict:
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each sentence of the pages' section on IAM that names an action as code or ends a paragraph a "
                    "list of actions follows, with the heading it is under, the names it sets as code and the "
                    "actions of that list, copied as they stand; for one ending a paragraph, the paragraph's "
                    "sentences before it (`lead`).",
        },
        "pages": [read_page(fetch(url), url) for url in SOURCES],
    }


def fetch_all(fetch=fetch_url) -> dict[str, str]:
    """Each global tables security page, the legacy version's included, by URL."""
    return {url: fetch(url) for url in SOURCES}


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(pages.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "the Amazon DynamoDB developer guide", "iam-authorized-actions-sync",
                                lambda built: f"{sum(len(page['requirements']) for page in built['pages'])} "
                                              f"requirements")


if __name__ == "__main__":
    sys.exit(main())
