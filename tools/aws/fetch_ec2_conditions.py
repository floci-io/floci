#!/usr/bin/env python3
"""Vendor what the EC2 condition keys on a launch template take their values from into
tools/aws/sources/ec2-condition-keys.json, a source of the request-resources table.

botocore says a launch names a launch template whose parameters it takes where it gives none of its own (RunInstances'
`LaunchTemplate`: "Any additional parameters that you specify for the new instance overwrite the corresponding
parameters included in the launch template"), and the Service Reference gives the resources such a launch acts on the
keys `ec2:LaunchTemplate` and `ec2:IsLaunchTemplateResource`, without saying what either holds. The Service
Authorization Reference's table of the keys EC2 defines does:

    ec2:IsLaunchTemplateResource  Filters access by whether users are able to override resources that are specified
                                  in the launch template
    ec2:LaunchTemplate            Filters access by the ARN of a launch template

    https://docs.aws.amazon.com/service-authorization/latest/reference/list_amazonec2.html

This script copies the row of each key the table gives in one of those two forms, as it stands:

- "the ARN of a <thing>" (or "an"), with the thing: the key holds the ARN of the one such thing a request uses, which
  regen_iam_request_resources.py gives every resource a request using that thing is checked on.
- "whether users are able to override resources that are specified in the <thing>", with the thing: the key is true
  on a resource the thing gives the request, and false on one the request gives in its place.

A row in neither form is not read here. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_ec2_conditions.py           # rewrite the vendored file from the page
    python3 tools/aws/fetch_ec2_conditions.py --verify  # online: the file still says what the page does
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

from fetch_eks_conditions import fetch_url, key_rows

PAGE = "https://docs.aws.amazon.com/service-authorization/latest/reference/list_amazonec2.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/ec2-condition-keys.json"

WORDS = r"[a-z]+(?: [a-z]+)*"
# A row giving the key's value as the ARN of the one thing of a kind the request uses.
ARN_OF_RE = re.compile(rf"^Filters access by the ARN of an? (?P<thing>{WORDS})$")
# A row giving the key's value as whether the resource is one the thing specifies, not one the request overrides it
# with.
OVERRIDE_RE = re.compile(rf"^Filters access by whether users are able to override resources that are specified in "
                         rf"the (?P<thing>{WORDS})$")
KEY_RE = re.compile(r"^ec2:[A-Za-z/${}]+$")


def build(fetch) -> dict:
    keys = []
    for key, row in key_rows(fetch(PAGE), KEY_RE, PAGE):
        arn_of, overridden = ARN_OF_RE.match(row), OVERRIDE_RE.match(row)
        if arn_of:
            keys.append({"key": key, "arnOf": arn_of.group("thing"), "row": row})
        elif overridden:
            keys.append({"key": key, "specifiedIn": overridden.group("thing"), "row": row})
    if not any("arnOf" in entry for entry in keys) or not any("specifiedIn" in entry for entry in keys):
        raise ValueError(f"{PAGE} gives no key on the ARN of a thing a request uses, or none on whether a resource is "
                         f"one a thing specifies: its layout changed")
    return {
        "_source": {
            "pages": [PAGE],
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each EC2 key whose row of the page's table of condition keys filters on the ARN of a thing a "
                    "request uses, with the thing, or on whether users are able to override resources a thing "
                    "specifies, with the thing, each with the row, copied as it stands.",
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
                  f"does: run tools/aws/fetch_ec2_conditions.py and then make iam-request-resources-sync",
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
