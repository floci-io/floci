#!/usr/bin/env python3
"""Vendor where each AWS Lambda condition key on what a request specifies, or on what a resource is configured with,
takes its value from into tools/aws/sources/lambda-condition-keys.json, a source of the request condition key table.

AWS's Service Reference gives CreateWebFunction, CreateWebFunctionEndpoint and UpdateWebFunctionEndpoint the key
`lambda:Request/WebFunctionAuthType`, and the web function endpoint resource `lambda:Resource/WebFunctionAuthType`,
without saying where either takes its value from, and botocore does not say it either. The Service Authorization
Reference's table of the keys Lambda defines does:

    lambda:Request/WebFunctionAuthType   Filters access by the auth type specified in the request. Available during
                                         CreateWebFunction, CreateWebFunctionEndpoint, and UpdateWebFunctionEndpoint
                                         operations
    lambda:Resource/WebFunctionAuthType  Filters access by the auth type configured on the web function endpoint
                                         resource. Available during InvokeWebFunctionEndpoint, ...

    https://docs.aws.amazon.com/service-authorization/latest/reference/list_awslambda.html

This script copies the row of each key the table gives in one of those two forms, as it stands, with the operations it
names:

- "the <words> specified in the request", with the member those words name: the words joined in camel case
  (`auth type`, a request's `authType`), which regen_request_condition_keys.py reads, letter case aside, as the one
  member of that name each operation's request carries, at any depth.
- "the <words> configured on the <resource> resource", with the resource, whose stored value the key is.

A row in neither form is not read here. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_lambda_conditions.py           # rewrite the vendored file from the page
    python3 tools/aws/fetch_lambda_conditions.py --verify  # online: the file still says what the page does
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

from fetch_eks_conditions import fetch_url, key_rows

PAGE = "https://docs.aws.amazon.com/service-authorization/latest/reference/list_awslambda.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/lambda-condition-keys.json"

WORDS = r"[a-z]+(?: [a-z]+)*"
# A row giving the key's value as what the request specifies, in the operations it names.
REQUEST_RE = re.compile(rf"^Filters access by the (?P<named>{WORDS}) specified in the request\. Available during "
                        rf"(?P<operations>.+) operations$")
# A row giving the key's value as what a resource is configured with, in the operations it names.
STORED_RE = re.compile(rf"^Filters access by the (?P<named>{WORDS}) configured on the (?P<resource>{WORDS}) "
                       rf"resource\. Available during (?P<operations>.+) operations$")
# The separators of a list of operations: "A, B, and C".
SEPARATOR_RE = re.compile(r",? and |, ")
KEY_RE = re.compile(r"^lambda:[A-Za-z/]+$")
OPERATION_RE = re.compile(r"^[A-Z][A-Za-z]+$")


def camel_case(words: str) -> str:
    """Words joined in camel case: `auth type` as `authType`."""
    first, *rest = words.split()
    return first + "".join(word[:1].upper() + word[1:] for word in rest)


def build(fetch) -> dict:
    keys = []
    for key, row in key_rows(fetch(PAGE), KEY_RE, PAGE):
        requested, stored = REQUEST_RE.match(row), STORED_RE.match(row)
        found = requested or stored
        if found is None:
            continue
        operations = SEPARATOR_RE.split(found.group("operations"))
        if not all(OPERATION_RE.match(operation) for operation in operations):
            raise ValueError(f"{PAGE} names {key}'s operations as '{found.group('operations')}': its layout changed")
        entry = {"key": key, "operations": operations}
        if requested:
            entry["member"] = camel_case(requested.group("named"))
        else:
            entry["stored"] = stored.group("resource")
        keys.append({**entry, "row": row})
    if not keys:
        raise ValueError(f"{PAGE} gives no key on what a request specifies nor on what a resource is configured "
                         f"with: its layout changed")
    return {
        "_source": {
            "page": PAGE,
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each Lambda key whose row of the page's table of condition keys filters on what the request "
                    "specifies, with the member its words name, or on what a resource is configured with, with the "
                    "resource, each with the operations the row names and the row, copied as it stands.",
        },
        "keys": sorted(keys, key=lambda entry: entry["key"]),
    }


def stale(vendored: dict, page: str) -> bool:
    """Whether the page now gives something other than the vendored file, its date aside."""
    return vendored.get("keys") != build(lambda url: page)["keys"]


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the page")
    args = parser.parse_args(argv)
    try:
        page = fetch(PAGE)
    except OSError as e:
        print(f"error: could not read the Service Authorization Reference ({e})", file=sys.stderr)
        return 2
    if args.verify:
        vendored = json.loads(OUTPUT.read_text(encoding="utf-8"))
        if stale(vendored, page):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the Service Authorization Reference "
                  f"does: run tools/aws/fetch_lambda_conditions.py and then make request-condition-keys-sync",
                  file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the Service Authorization Reference")
        return 0
    built = build(lambda url: page)
    OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(built['keys'])} keys)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
