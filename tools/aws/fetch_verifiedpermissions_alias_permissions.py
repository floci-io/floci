#!/usr/bin/env python3
"""Vendor what the Verified Permissions User Guide says a policy store alias is authorized as, when a request names
its policy store by it, into tools/aws/sources/verifiedpermissions-alias-permissions.json, a source of the IAM tables.

botocore's requests name a policy store by its `policyStoreId`, which may be an alias name instead of the store's id
("To specify a policy store, use its ID or alias name"). The guide's page on controlling access to policy store
aliases says what such a request is authorized as:

    You can use a policy store alias to reference a policy store in any operation that accepts a policyStoreId field
    as input. When you do, Amazon Verified Permissions authorizes verifiedpermissions:GetPolicyStoreAlias against the
    policy store alias and the requested operation against the associated policy store.

    https://docs.aws.amazon.com/verifiedpermissions/latest/userguide/policy-store-aliases-control-access.html, its
    section alias-access-limiting

This script copies that sentence as it stands, with what it names: the member, the alias and the resource it names,
and the action authorized against the alias. A section saying it otherwise is refused, so a reworded page fails rather
than dropping a check. Nothing in the output is written by hand, and the generator reads it against the Service
Reference's actions and resource types.

Run from anywhere in the repo:
    python3 tools/aws/fetch_verifiedpermissions_alias_permissions.py           # rewrite the vendored file
    python3 tools/aws/fetch_verifiedpermissions_alias_permissions.py --verify  # online: the file says what the page does
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

from fetch_eks_conditions import fetch_url
from fetch_iam_identifiers import sentences

PAGE = "https://docs.aws.amazon.com/verifiedpermissions/latest/userguide/policy-store-aliases-control-access.html"
# The section of the page saying what a request naming a policy store by its alias is authorized as.
SECTION = "alias-access-limiting"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/verifiedpermissions-alias-permissions.json"

# "You can use a policy store alias to reference a policy store in any operation that accepts a policyStoreId field as
# input."
USE_RE = re.compile(r"You can use an? (?P<alias>[a-z ]+?) to reference an? (?P<resource>[a-z ]+?) in any operation "
                    r"that accepts an? (?P<member>[A-Za-z]+) field as input\.")
# "When you do, Amazon Verified Permissions authorizes verifiedpermissions:GetPolicyStoreAlias against the policy store
# alias and the requested operation against the associated policy store."
AUTHORIZES_RE = re.compile(r"When you do, Amazon Verified Permissions authorizes (?P<action>verifiedpermissions:"
                           r"[A-Za-z]+) against the (?P<alias>[a-z ]+?) and the requested operation against the "
                           r"associated (?P<resource>[a-z ]+?)\.")


def section(page: str) -> str:
    """The section's markup, up to the next heading."""
    found = re.search(r'<h(?P<level>[1-6])[^>]*\bid="' + re.escape(SECTION) + r'"[^>]*>(?P<body>.*?)(?=<h[1-6]\b|$)',
                      page, re.S)
    if found is None:
        raise ValueError(f"{PAGE} has no section {SECTION}: its layout changed")
    return found.group("body")


def build(page: str) -> dict:
    said = sentences(section(page))
    uses = [(sentence, match) for sentence in said if (match := USE_RE.fullmatch(sentence))]
    authorizes = [(sentence, match) for sentence in said if (match := AUTHORIZES_RE.fullmatch(sentence))]
    if len(uses) != 1 or len(authorizes) != 1:
        raise ValueError(f"{PAGE} says {len(uses)} times what may name a resource by its alias and {len(authorizes)} "
                         f"times what that is authorized as in its section {SECTION}, not once each: its wording "
                         f"changed")
    (use_sentence, use), (authorizes_sentence, authorized) = uses[0], authorizes[0]
    if (use["alias"], use["resource"]) != (authorized["alias"], authorized["resource"]):
        raise ValueError(f"{PAGE} names the {use['alias']} of a {use['resource']} and then authorizes the "
                         f"{authorized['alias']} of a {authorized['resource']}: its wording changed")
    return {
        "_source": {
            "pages": [f"{PAGE}#{SECTION}"],
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The Verified Permissions User Guide's sentences on what a request naming a policy store by its "
                    "alias is authorized as, copied as they stand, with the member, the alias, the resource it names "
                    "and the action authorized against the alias.",
        },
        "aliases": [{
            "member": use["member"],
            "alias": use["alias"],
            "resource": use["resource"],
            "action": authorized["action"],
            "sentences": [use_sentence, authorizes_sentence],
        }],
    }


def fetch_all(fetch=fetch_url) -> tuple[str]:
    """The Verified Permissions User Guide's page on controlling access to policy store aliases."""
    return (fetch(PAGE),)


def stale(vendored: dict, page: str) -> bool:
    """Whether the page now gives something other than the vendored file, its date aside."""
    built = build(page)
    return any(vendored.get(key) != built[key] for key in built if key != "_source")


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the page")
    args = parser.parse_args(argv)
    try:
        (page,) = fetch_all(fetch)
    except OSError as e:
        print(f"error: could not read the Verified Permissions User Guide ({e})", file=sys.stderr)
        return 2
    if args.verify:
        vendored = json.loads(OUTPUT.read_text(encoding="utf-8"))
        if stale(vendored, page):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the Verified Permissions User Guide "
                  f"does: run tools/aws/fetch_verifiedpermissions_alias_permissions.py and then make "
                  f"iam-request-resources-sync", file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the Verified Permissions User Guide")
        return 0
    built = build(page)
    OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(built['aliases'])} rows)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
