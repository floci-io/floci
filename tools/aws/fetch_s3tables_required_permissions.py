#!/usr/bin/env python3
"""Vendor the Permissions bullets of the S3 Tables CreateTable and CreateTableBucket API pages."""
from __future__ import annotations

import argparse
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

from fetch_s3_api_permissions import ITEM_RE, body, fetch_url, text

API_PAGE = "https://docs.aws.amazon.com/AmazonS3/latest/API/API_s3Buckets_{operation}.html"
OPERATIONS = ("CreateTable", "CreateTableBucket")
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/s3tables-required-permissions.json"
SECTION_RE = re.compile(r'<dt>\s*<span class="term">Permissions</span>\s*</dt>\s*<dd>(.*?)</dd>', re.S)
ACTION = r"s3tables:[A-Za-z][A-Za-z0-9]*"
OWN_RE = re.compile(rf"You must have the (?P<action>{ACTION}) permission to use this operation\.")
MEMBER_RE = re.compile(rf"If you use this operation with the (?:optional )?"
                       rf"(?P<member>[A-Za-z][A-Za-z0-9]*) (?:request )?parameter,? "
                       rf"you must have the (?P<action>{ACTION}) permission\.")
TAGS_RE = re.compile(rf"To create a table(?: bucket)? with (?P<member>tags), you must have the "
                     rf"(?P<action>{ACTION}) permission in addition to (?P<own>{ACTION}) permission\.")


def read_required(operation: str, page: str) -> dict:
    section = SECTION_RE.search(body(page))
    bullets = [text(match.group("item")) for match in ITEM_RE.finditer(section[1])] if section else []
    permissions = []
    own = f"s3tables:{operation}"
    for bullet in bullets:
        required = OWN_RE.fullmatch(bullet)
        member = MEMBER_RE.fullmatch(bullet)
        tags = TAGS_RE.fullmatch(bullet)
        if required and required["action"] == own:
            permissions.append(required.groupdict())
        elif member:
            permissions.append({"action": member["action"], "member": member["member"]})
        elif tags and tags["own"] == own:
            permissions.append({"action": tags["action"], "member": tags["member"]})
        else:
            raise ValueError(f"{operation} has an unrecognized Permissions bullet: {bullet}")
    if {"action": own} not in permissions or not any("member" in entry for entry in permissions):
        raise ValueError(f"{operation} is missing its required or conditional Permissions bullets")
    return {"operation": operation, "permissions": permissions}


def fetch_all(fetch=fetch_url) -> dict[str, str]:
    return {operation: fetch(API_PAGE.format(operation=operation)) for operation in OPERATIONS}


def build(pages: dict[str, str]) -> dict:
    return {
        "_source": {
            "pages": [API_PAGE.format(operation=operation) for operation in OPERATIONS],
            "fetcher": Path(__file__).resolve().relative_to(REPO_ROOT).as_posix(),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Permissions bullets from the S3 Tables API reference, parsed into actions and request members.",
        },
        "required": [read_required(operation, pages[operation]) for operation in OPERATIONS],
    }


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    return vendored.get("required") != build(pages)["required"]


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the API reference")
    args = parser.parse_args(argv)
    try:
        pages = fetch_all(fetch)
        if args.verify:
            if stale(json.loads(OUTPUT.read_text(encoding="utf-8")), pages):
                print(f"error: {OUTPUT.relative_to(REPO_ROOT)} differs from the S3 Tables API reference", file=sys.stderr)
                return 1
            print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the S3 Tables API reference")
        else:
            OUTPUT.write_text(json.dumps(build(pages), indent=2) + "\n", encoding="utf-8")
            print(f"wrote {OUTPUT.relative_to(REPO_ROOT)}")
    except (OSError, ValueError) as error:
        print(f"error: {error}", file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    sys.exit(main())
