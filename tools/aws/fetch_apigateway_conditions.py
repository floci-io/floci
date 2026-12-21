#!/usr/bin/env python3
"""Vendor the operations each Amazon API Gateway condition key is available during into
tools/aws/sources/apigateway-condition-keys.json, a source of the request condition key table.

AWS's Service Reference lists API Gateway's own keys (`apigateway:Request/ApiName`, `apigateway:Resource/ApiName`) on
the resource types its actions act on, not on the actions: an action is an HTTP method (`apigateway:POST`), which
every operation creating a resource of any type is authorized as, so the reference does not say which operation's
request carries a key. The Service Authorization Reference's table of the keys API Gateway defines does, on each of
the namespace's two pages, for the SDK client its actions are listed for:

    apigateway:Request/ApiName  Filters access by API name. Available during the CreateRestApi and UpdateRestApi
                                operations
    apigateway:Request/ApiKeyRequired  Filters access by the requirement of API. Available during the CreateRoute
                                and UpdateRoute operations. Also available as a collection during import and reimport

    https://docs.aws.amazon.com/service-authorization/latest/reference/list_apigateway.html
    https://docs.aws.amazon.com/service-authorization/latest/reference/list_apigatewayv2.html

This script copies the row of every `Request/` and `Resource/` key of both pages, as it stands, with the page's SDK
client and the operations it says the key is available during, none for a row naming none ("a Portal's Display Name
that is passed in the request"). regen_request_condition_keys.py reads it. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_apigateway_conditions.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_apigateway_conditions.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

from fetch_apigateway_authorization import ACTION_PAGES
from fetch_eks_conditions import SEPARATOR_RE, fetch_url, key_rows

REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/apigateway-condition-keys.json"
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
# The pages, in the order `stale` takes them.
PAGES = tuple(entry["page"] for entry in ACTION_PAGES)

KEY_RE = re.compile(r"^apigateway:(?:Request|Resource)/[A-Za-z]+$")
OPERATION = r"[A-Z][A-Za-z]+"
# The operations a row says its key is available during: "Available during [the] A, B, and C [operations]".
AVAILABLE_RE = re.compile(rf"\bAvailable during (?:the )?(?P<operations>{OPERATION}(?:(?:,? and |, ){OPERATION})*)"
                          rf"(?: operations?)?(?=[. ]|$)")


def operations(key: str, row: str, page: str) -> list[str]:
    """The operations a row says its key is available during, none where it names none."""
    if "Available during" not in row:
        return []
    found = list(AVAILABLE_RE.finditer(row))
    if len(found) != 1 or row.count("Available during") != 1:
        raise ValueError(f"{page} names {key}'s operations as '{row}', which this fetcher cannot read: its layout "
                         f"changed")
    return SEPARATOR_RE.split(found[0].group("operations"))


def build(fetch) -> dict:
    keys = []
    for entry in ACTION_PAGES:
        page = entry["page"]
        rows = key_rows(fetch(page), KEY_RE, page)
        for key, row in rows:
            keys.append({"model": entry["model"], "key": key, "operations": operations(key, row, page), "row": row})
        if not any(key.startswith("apigateway:Request/") for key, _ in rows):
            raise ValueError(f"{page} gives no key on what a request carries: its layout changed")
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each API Gateway Request/ and Resource/ key of the two pages' tables of condition keys, with the "
                    "SDK client the page's actions are listed for and the operations its row says it is available "
                    "during, and the row, copied as it stands.",
        },
        "keys": sorted(keys, key=lambda entry: (entry["model"], entry["key"])),
    }


def stale(vendored: dict, *pages: str) -> bool:
    """Whether the pages (`PAGES`, in order) now give something other than the vendored file, its date aside."""
    return vendored.get("keys") != build(dict(zip(PAGES, pages)).__getitem__)["keys"]


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the pages")
    args = parser.parse_args(argv)
    try:
        pages = {page: fetch(page) for page in PAGES}
    except OSError as e:
        print(f"error: could not read the Service Authorization Reference ({e})", file=sys.stderr)
        return 2
    if args.verify:
        vendored = json.loads(OUTPUT.read_text(encoding="utf-8"))
        if stale(vendored, *pages.values()):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the Service Authorization Reference "
                  f"does: run tools/aws/fetch_apigateway_conditions.py and then make request-condition-keys-sync",
                  file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the Service Authorization Reference")
        return 0
    built = build(pages.__getitem__)
    OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(built['keys'])} keys)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
