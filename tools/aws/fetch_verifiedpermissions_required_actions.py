#!/usr/bin/env python3
"""Vendor what the Verified Permissions API reference says each operation with no IAM permission of its own is
authorized as into tools/aws/sources/verifiedpermissions-required-actions.json, a source of the IAM tables.

The Service Reference lists BatchIsAuthorized, BatchIsAuthorizedWithToken and BatchGetPolicy among Verified
Permissions' operations, with no action of their own name and no action authorizing them. Each operation's page in the
API reference says which action does, in a note of its own:

    The BatchIsAuthorized operation doesn't have its own IAM permission. To authorize this operation for AWS
    principals, include the permission verifiedpermissions:IsAuthorized in their IAM policies.

    https://docs.aws.amazon.com/verifiedpermissions/latest/apireference/API_BatchIsAuthorized.html

This script reads the Service Reference for the operations of the namespace that it lists with no authorized action
and no action of their own name, and copies each one's two sentences as they stand, with the action the second names.
A page giving no such note, or one in any other wording, is refused, so a reworded page fails rather than leaving the
operation checked as an action AWS does not publish. Nothing in the output is written by hand, and the generators read
it against the Service Reference's actions.

Run from anywhere in the repo:
    python3 tools/aws/fetch_verifiedpermissions_required_actions.py           # rewrite the vendored file
    python3 tools/aws/fetch_verifiedpermissions_required_actions.py --verify  # online: the file still says it
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

from fetch_bedrock_runtime_required_actions import body
from fetch_eks_conditions import fetch_url
from fetch_iam_identifiers import sentences

REFERENCE = "https://servicereference.us-east-1.amazonaws.com/v1/verifiedpermissions/verifiedpermissions.json"
API_PAGE = "https://docs.aws.amazon.com/verifiedpermissions/latest/apireference/API_{operation}.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/verifiedpermissions-required-actions.json"

# "The BatchIsAuthorized operation doesn't have its own IAM permission."
OWN_RE = re.compile(r"The (?P<operation>[A-Za-z]+) operation doesn't have its own IAM permission\.")
# "To authorize this operation for AWS principals, include the permission verifiedpermissions:IsAuthorized in their
# IAM policies."
INCLUDE_RE = re.compile(r"To authorize this operation for AWS principals, include the permission "
                        r"(?P<action>verifiedpermissions:[A-Za-z]+) in their IAM policies\.")


def operations(reference: dict) -> list[str]:
    """The operations the Service Reference lists with no authorized action and no action of their own name."""
    own = {action["Name"].lower() for action in reference.get("Actions", [])}
    return sorted(operation["Name"] for operation in reference.get("Operations", [])
                  if not operation.get("AuthorizedActions") and operation["Name"].lower() not in own)


def read_required(operation: str, page: str) -> dict:
    """The operation's note saying it has no IAM permission of its own and which one authorizes it, and that one."""
    said = sentences(body(page))
    notes = [at for at, sentence in enumerate(said) if (match := OWN_RE.fullmatch(sentence))
             and match["operation"] == operation]
    if len(notes) != 1 or notes[0] + 1 >= len(said) or not INCLUDE_RE.fullmatch(said[notes[0] + 1]):
        raise ValueError(f"{API_PAGE.format(operation=operation)} says {len(notes)} times that the operation has no "
                         f"IAM permission of its own, not once followed by the permission that authorizes it: its "
                         f"wording changed")
    own, include = said[notes[0]], said[notes[0] + 1]
    return {"operation": operation, "sentences": [own, include], "action": INCLUDE_RE.fullmatch(include)["action"]}


def build(reference: dict, pages: dict[str, str]) -> dict:
    return {
        "_source": {
            "pages": [REFERENCE] + [API_PAGE.format(operation=operation) for operation in sorted(pages)],
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The Verified Permissions API reference's note on each operation the Service Reference lists with "
                    "no authorized action and no action of its own name, copied as it stands, with the action it says "
                    "authorizes the operation.",
        },
        "required": [read_required(operation, pages[operation]) for operation in operations(reference)],
    }


def fetch_all(fetch=fetch_url) -> tuple[dict, dict[str, str]]:
    """The Service Reference and the page of each operation `operations` keeps."""
    reference = json.loads(fetch(REFERENCE))
    return reference, {operation: fetch(API_PAGE.format(operation=operation)) for operation in operations(reference)}


def stale(vendored: dict, reference: dict, pages: dict[str, str]) -> bool:
    """Whether the reference and the pages now give something other than the vendored file, its date aside."""
    built = build(reference, pages)
    return any(vendored.get(key) != built[key] for key in built if key != "_source")


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the pages")
    args = parser.parse_args(argv)
    try:
        reference, pages = fetch_all(fetch)
    except OSError as e:
        print(f"error: could not read the Verified Permissions API reference ({e})", file=sys.stderr)
        return 2
    if args.verify:
        vendored = json.loads(OUTPUT.read_text(encoding="utf-8"))
        if stale(vendored, reference, pages):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the Verified Permissions API reference "
                  f"does: run tools/aws/fetch_verifiedpermissions_required_actions.py and then make "
                  f"iam-authorized-actions-sync and iam-request-resources-sync", file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the Verified Permissions API reference")
        return 0
    built = build(reference, pages)
    OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(built['required'])} operations)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
