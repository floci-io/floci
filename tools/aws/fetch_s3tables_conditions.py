#!/usr/bin/env python3
"""Vendor which request member carries each Amazon S3 Tables condition key AWS names by a member of the table it
filters on into tools/aws/sources/s3tables-condition-keys.json, a source of the request condition key table.

AWS's Service Reference gives the table operations the key `s3tables:tableName` without saying where a request
carries it, and no member of their requests is named as the key is. The Service Authorization Reference's table of
the keys S3 Tables defines says what it holds, in the words of the member:

    s3tables:tableName  Filters access by the name of the tables in the table bucket

    https://docs.aws.amazon.com/service-authorization/latest/reference/list_amazons3tables.html

botocore's S3 Tables model gives each table operation's request the table's name as its `name` ("The name of the
table."). This script copies the row of each key that filters on a member of the tables so, as it stands, with the
member it names. Nothing in the output is written by hand; regen_request_condition_keys.py reads it to give the table
that member, where botocore says the request carries one.

Run from anywhere in the repo:
    python3 tools/aws/fetch_s3tables_conditions.py           # rewrite the vendored file from the page
    python3 tools/aws/fetch_s3tables_conditions.py --verify  # online: the file still says what the page does
"""
from __future__ import annotations

import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_eks_conditions import fetch_url, key_rows

PAGE = "https://docs.aws.amazon.com/service-authorization/latest/reference/list_amazons3tables.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/s3tables-condition-keys.json"
# What the file is built from, read before anything is built.
SOURCES = (PAGE,)
# What --verify compares, the file's date aside.
FIELDS = ("keys",)

KEY_RE = re.compile(r"^s3tables:[A-Za-z]+$")
# A row naming the member of the tables it filters on.
ROW_RE = re.compile(r"^Filters access by the (?P<member>[a-z][A-Za-z0-9]*) of the tables in the table bucket$")


def build(fetch) -> dict:
    keys = [{"key": key, "member": found.group("member"), "row": row}
            for key, row in key_rows(fetch(PAGE), KEY_RE, PAGE)
            for found in [ROW_RE.match(row)] if found is not None]
    if not keys:
        raise ValueError(f"{PAGE} names no key by a member of the tables: its layout changed")
    return {
        "_source": {
            "page": PAGE,
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each S3 Tables key whose row of the page's table of condition keys filters on a member of the "
                    "tables in the table bucket, with the member the row names and the row, copied as it stands.",
        },
        "keys": sorted(keys, key=lambda entry: entry["key"]),
    }


def stale(vendored: dict, page: str) -> bool:
    """Whether the page now gives something other than the vendored file, its date aside: what
    regen_request_condition_keys.py --verify asks of every condition source."""
    return vendored_sources.stale(vendored, build(lambda url: page), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "the Service Authorization Reference", "request-condition-keys-sync",
                                lambda built: f"{len(built['keys'])} keys")


if __name__ == "__main__":
    sys.exit(main())
