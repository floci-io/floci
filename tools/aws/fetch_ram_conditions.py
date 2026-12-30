#!/usr/bin/env python3
"""Vendor what the AWS RAM condition keys of a resource share hold, where no member is named as the key, into
tools/aws/sources/ram-condition-keys.json, a source of the request-resources table.

AWS's Service Reference gives the resource share and resource share invitation types `ram:ResourceShareName`, without
saying what it holds, and botocore's `ResourceShare` has no member named so. The Service Authorization Reference's table
of the keys RAM defines does:

    ram:ResourceShareName  Filters access by a resource share with the specified name

    https://docs.aws.amazon.com/service-authorization/latest/reference/list_ram.html

This script copies the row of each key the table gives in that form, "a <thing> with the specified <what>", with the
thing and what of it the key holds, as it stands: regen_iam_request_resources.py reads such a key, on a resource of
that thing's type where no member of its botocore shape is named as the key, from the one member documented as that
of the thing (a resource share's `name`, "The name of the resource share"). A row in no such form is not read here,
and a page with none is refused. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_ram_conditions.py           # rewrite the vendored file from the page
    python3 tools/aws/fetch_ram_conditions.py --verify  # online: the file still says what the page does
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

from fetch_eks_conditions import fetch_url, key_rows

PAGE = "https://docs.aws.amazon.com/service-authorization/latest/reference/list_ram.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/ram-condition-keys.json"

WORDS = r"[a-z]+(?: [a-z]+)*"
KEY_RE = re.compile(r"^ram:[A-Za-z/${}]+$")
# A row giving the key's value as what of one thing of a kind it holds: "a resource share with the specified name".
SPECIFIED_RE = re.compile(rf"^Filters access by an? (?P<thing>{WORDS}) with the specified (?P<what>{WORDS})$")


def build(fetch) -> dict:
    keys = [{"key": key, "thing": specified.group("thing"), "specified": specified.group("what"), "row": row}
            for key, row in key_rows(fetch(PAGE), KEY_RE, PAGE)
            if (specified := SPECIFIED_RE.match(row))]
    if not keys:
        raise ValueError(f"{PAGE} gives no key holding what of a thing is specified: its layout changed")
    return {
        "_source": {
            "pages": [PAGE],
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each RAM key whose row of the page's table of condition keys filters on a thing with the "
                    "specified something, with the thing and what of it, each with the row, copied as it stands.",
        },
        "keys": sorted(keys, key=lambda entry: entry["key"]),
    }


def stale(vendored: dict, page: str) -> bool:
    """Whether the page now gives something other than the vendored file, its date aside."""
    return vendored.get("keys") != build(lambda url: page)["keys"]


def fetch_all(fetch=None) -> tuple[str]:
    """The page, as `stale` takes it after the vendored file."""
    return ((fetch or fetch_url)(PAGE),)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the page")
    args = parser.parse_args(argv)
    try:
        page, = fetch_all(fetch)
    except OSError as e:
        print(f"error: could not read the Service Authorization Reference ({e})", file=sys.stderr)
        return 2
    if args.verify:
        vendored = json.loads(OUTPUT.read_text(encoding="utf-8"))
        if stale(vendored, page):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the Service Authorization Reference "
                  f"does: run tools/aws/fetch_ram_conditions.py and then make iam-request-resources-sync",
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
