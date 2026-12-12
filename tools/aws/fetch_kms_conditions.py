#!/usr/bin/env python3
"""Vendor what the Service Authorization Reference says each KMS condition key holds into
tools/aws/sources/kms-condition-keys.json, a source of the request condition key table.

AWS's Service Reference lists the keys each KMS action takes, and botocore models each request, but neither says what
a key holds when no request member is named as it is. The Service Authorization Reference's table of the keys KMS
defines says it in words:

    kms:CallerAccount  Filters access to specified AWS KMS operations based on the AWS account ID of the caller. You
    can use this condition key to allow or deny access to all IAM users and roles in an AWS account in a single policy
    statement

    kms:EncryptionContext:${EncryptionContextKey}  Filters access to a symmetric AWS KMS key based on the encryption
    context in a cryptographic operation. This condition evaluates the key and value in each key-value encryption
    context pair

    kms:EncryptionContextKeys  Filters access to a symmetric AWS KMS key based on the encryption context in a
    cryptographic operation. This condition key evaluates only the key in each key-value encryption context pair

    https://docs.aws.amazon.com/service-authorization/latest/reference/list_kms.html

This script copies every row of the page's table of condition keys as it stands (`rows`), and what a row says its key
holds where no request member is named as the key (`keys`): a key "based on the AWS account ID of the caller" holds the
caller's account (`callerAccount`), and a key that "evaluates only the key in each key-value <pair> pair" holds the key
of each pair the key whose row says it "evaluates the key and value in each key-value <pair> pair" is read from
(`keysOf`). Nothing in the output is written by hand; regen_request_condition_keys.py reads it.

Run from anywhere in the repo:
    python3 tools/aws/fetch_kms_conditions.py           # rewrite the vendored file from the page
    python3 tools/aws/fetch_kms_conditions.py --verify  # online: the file still says what the page does
"""
from __future__ import annotations

import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_eks_conditions import fetch_url, key_rows

PAGE = "https://docs.aws.amazon.com/service-authorization/latest/reference/list_kms.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/kms-condition-keys.json"
# What --verify compares, the file's date aside.
FIELDS = ("keys", "rows")

KEY_RE = re.compile(r"^kms:\S+$")
# The section of the page holding its table of condition keys, after the tables of its actions and resource types.
KEYS_SECTION_RE = re.compile(r'<h2 id="[^"]*-policy-keys">')
CALLER_RE = re.compile(r"\bbased on the AWS account ID of the caller\b")
KEYS_ONLY_RE = re.compile(r"\bevaluates only the key in each key-value (?P<pair>[a-z]+(?: [a-z]+)*) pair\b")
KEY_AND_VALUE = r"\bevaluates the key and value in each key-value {pair} pair\b"


def keys_section(page: str) -> str:
    """The page from the heading of its table of condition keys on."""
    found = KEYS_SECTION_RE.search(page)
    if found is None:
        raise ValueError(f"{PAGE} has no section of condition keys: its layout changed")
    return page[found.start():]


def build(fetch) -> dict:
    rows = key_rows(keys_section(fetch(PAGE)), KEY_RE, PAGE)
    keys = []
    for key, row in rows:
        caller = CALLER_RE.search(row)
        if caller is not None:
            keys.append({"key": key, "callerAccount": True, "row": row})
        keys_only = KEYS_ONLY_RE.search(row)
        if keys_only is None:
            continue
        paired = [other for other, other_row in rows
                  if re.search(KEY_AND_VALUE.format(pair=re.escape(keys_only.group("pair"))), other_row)]
        if len(paired) != 1:
            raise ValueError(f"{PAGE} gives {key} the key of each {keys_only.group('pair')} pair, and {len(paired)} "
                             f"keys the key and value of each such pair: its wording changed")
        keys.append({"key": key, "keysOf": paired[0], "row": row,
                     "pairedRow": next(other_row for other, other_row in rows if other == paired[0])})
    if not any(entry.get("callerAccount") for entry in keys):
        raise ValueError(f"{PAGE} gives no key the caller's account: its wording changed")
    if not any("keysOf" in entry for entry in keys):
        raise ValueError(f"{PAGE} gives no key the key of each pair another key holds: its wording changed")
    return {
        "_source": {
            "page": PAGE,
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Every row of the page's table of KMS condition keys, copied as it stands, and each key whose row "
                    "says it holds the caller's account, or the key of each pair another key's row says it holds "
                    "the key and value of, with that key.",
        },
        "keys": sorted(keys, key=lambda entry: entry["key"]),
        "rows": [{"key": key, "row": row} for key, row in sorted(rows)],
    }


def stale(vendored: dict, page: str) -> bool:
    """Whether the page now gives something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(lambda url: page), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, (PAGE,), FIELDS, fetch, build,
                                "the Service Authorization Reference", "request-condition-keys-sync",
                                lambda built: f"{len(built['keys'])} keys, {len(built['rows'])} rows")


if __name__ == "__main__":
    sys.exit(main())
