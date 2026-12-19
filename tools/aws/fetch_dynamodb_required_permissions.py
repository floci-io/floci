#!/usr/bin/env python3
"""Vendor the notes of the DynamoDB API reference naming the IAM actions a request member needs into
tools/aws/sources/dynamodb-required-permissions.json, a source of the IAM tables."""
from __future__ import annotations

import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_dynamodb_permissions import fetch_url, text

API_PAGE = "https://docs.aws.amazon.com/amazondynamodb/latest/APIReference/API_{operation}.html"
OPERATIONS = ("CreateTable",)
SOURCES = tuple(API_PAGE.format(operation=operation) for operation in OPERATIONS)
REPO_ROOT = Path(__file__).resolve().parents[2]
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
OUTPUT = REPO_ROOT / "tools/aws/sources/dynamodb-required-permissions.json"
FIELDS = ("required",)
NOTE_RE = re.compile(r"You need to specify the (?P<own>[A-Za-z]+) and (?P<action>[A-Za-z]+) IAM actions for "
                     r"authorizing a user to [^.]+\.")
MENTION_RE = re.compile(r"\bIAM\b|\bpermissions?\b|\bdynamodb:[A-Z]")


def members(operation: str, page: str) -> list[tuple[str, str]]:
    """Each request member of the operation and the HTML of its description."""
    found = [(match.group("member"), match.group("body")) for match in re.finditer(
        rf'<dt id="DDB-{operation}-request-(?P<member>[A-Za-z][A-Za-z0-9]*)">.*?</dt>\s*<dd>(?P<body>.*?)</dd>',
        page, re.S)]
    if not found:
        raise ValueError(f"{operation} lists no request members: its layout changed")
    return found


def read_required(operation: str, page: str) -> dict:
    """The IAM actions the notes on the operation's request members name, with the member each is for."""
    permissions = []
    for member, body in members(operation, page):
        for paragraph in re.findall(r"<p>(.*?)</p>", body, re.S):
            for sentence in re.split(r"(?<=\.)\s+(?=[A-Z])", text(paragraph)):
                note = NOTE_RE.fullmatch(sentence)
                if note:
                    if note.group("own") != operation:
                        raise ValueError(f"{operation}'s {member} says '{sentence}', naming another operation as "
                                         f"its own")
                    permissions.append({"action": f"dynamodb:{note.group('action')}", "member": member})
                elif MENTION_RE.search(sentence):
                    raise ValueError(f"{operation}'s {member} says '{sentence}', in a wording this script does not "
                                     f"read: its wording changed")
    if not permissions:
        raise ValueError(f"{operation} names no IAM actions for a request member: its layout changed")
    return {"operation": operation, "permissions": permissions}


def build(fetch) -> dict:
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The notes of each operation's request members naming the IAM actions the member needs, parsed "
                    "into the action and the member.",
        },
        "required": [read_required(operation, fetch(API_PAGE.format(operation=operation)))
                     for operation in OPERATIONS],
    }


def fetch_all(fetch=fetch_url) -> dict[str, str]:
    """Each API reference page of the operations, by URL."""
    return {url: fetch(url) for url in SOURCES}


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(pages.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "the Amazon DynamoDB API reference", "iam-authorized-actions-sync",
                                lambda built: f"{len(built['required'])} operations")


if __name__ == "__main__":
    sys.exit(main())
