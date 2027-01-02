#!/usr/bin/env python3
"""Vendor the permissions IAM gives the owner of a temporary delegation request without a policy into
src/main/resources/aws/iam-delegation-owner-permissions.json, which DelegationOwnerPermissions reads.

- The IAM User Guide's page on temporary delegation gives a table of the permissions on delegation requests, and a note
  saying which an owner has:

      iam:GetDelegationRequest     View details of a delegation request
      iam:AcceptDelegationRequest  Approve a delegation request
      ...
      By default, IAM principals who initiate a delegation request are automatically granted permissions to manage that
      specific request. They can associate it with their account, view request details, reject a request, forward it to
      an administrator for approval, release the exchange token to the product provider after admin approval, and list
      delegation requests that they own.

      https://docs.aws.amazon.com/IAM/latest/UserGuide/access_policies-temporary-delegation.html

  Each thing the note says an owner can do is the permission whose description begins with the same verb. Its note on
  durations says the longest the root user may approve:

      The maximum duration for delegated access is 12 hours. However, root users can only approve delegation requests
      with a duration of 4 hours or less.

- The API Reference ties one operation to another's permission:

      These rules are identical to GetDelegationRequest API behavior, such that a party who has permissions to call
      GetDelegationRequest for a given delegation request will always be able to retrieve the human readable summary for
      that request.

      https://docs.aws.amazon.com/IAM/latest/APIReference/API_GetHumanReadableSummary.html

- The Service Reference says which of the actions are on a delegation request, and the condition key holding the owner
  of the ones that are on no resource:

      https://servicereference.us-east-1.amazonaws.com/v1/iam/iam.json

A page that no longer gives what is read of it is refused. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_iam_delegation_owner_permissions.py           # rewrite the vendored file
    python3 tools/aws/fetch_iam_delegation_owner_permissions.py --verify  # online: the file still says what AWS does
"""
from __future__ import annotations

import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_eks_conditions import fetch_url, text

GUIDE = "https://docs.aws.amazon.com/IAM/latest/UserGuide/access_policies-temporary-delegation.html"
SUMMARY = "https://docs.aws.amazon.com/IAM/latest/APIReference/API_GetHumanReadableSummary.html"
REFERENCE = "https://servicereference.us-east-1.amazonaws.com/v1/iam/iam.json"
PAGES = (GUIDE, SUMMARY, REFERENCE)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "src/main/resources/aws/iam-delegation-owner-permissions.json"
FIELDS = ("resourceType", "onRequest", "onOwner", "rootApprovalMaximum")

PERMISSION_RE = re.compile(r"<tr>\s*<td\b[^>]*>(.*?)</td>\s*<td\b[^>]*>(.*?)</td>\s*</tr>", re.S)
OWNER_RE = re.compile(r"By default, IAM principals who initiate a delegation request are automatically granted "
                      r"permissions to manage that specific request\. They can (?P<can>[^.]+)\.")
SUMMARY_RE = re.compile(r"a party who has permissions to call (?P<with>\w+) for a given delegation request will always "
                        r"be able to retrieve the human readable summary for that request")
ROOT_APPROVAL_RE = re.compile(r"root users can only approve delegation requests with a duration of (?P<hours>\d+) "
                              r"hours or less")
TITLE_RE = re.compile(r"<h1\b[^>]*>(.*?)</h1>", re.S)


def verb(words: str) -> str:
    return words.split()[0].lower()


def owner_permissions(page: str) -> list[str]:
    """The permission of each thing the guide's note says an owner can do; refused for one that is no one row's."""
    by_verb: dict[str, list[str]] = {}
    for permission, description in PERMISSION_RE.findall(page):
        if text(permission).startswith("iam:"):
            by_verb.setdefault(verb(text(description)), []).append(text(permission))
    note = OWNER_RE.search(text(page))
    if note is None:
        raise ValueError(f"{GUIDE} no longer says what the owner of a delegation request can do")
    granted = []
    for ability in re.split(r", (?:and )?", note.group("can")):
        found = by_verb.get(verb(ability), [])
        if len(found) != 1:
            raise ValueError(f"{GUIDE} says an owner can {ability!r}, which begins the description of {found}, not of "
                             "one permission")
        granted.append(found[0])
    return granted


def root_approval_maximum(page: str) -> int:
    """The longest delegation, in seconds, the guide's note says the root user may approve."""
    said = ROOT_APPROVAL_RE.search(text(page))
    if said is None:
        raise ValueError(f"{GUIDE} no longer says the longest delegation the root user may approve")
    return int(said.group("hours")) * 3600


def summary_permission(page: str) -> tuple[str, str]:
    """The operation the API Reference's page is of, and the one whose permission it is given with."""
    given = SUMMARY_RE.search(text(page))
    title = TITLE_RE.search(page)
    if given is None or title is None:
        raise ValueError(f"{SUMMARY} no longer says whose permission gives the summary of a delegation request")
    return "iam:" + text(title.group(1)), "iam:" + given.group("with")


def build(fetch) -> dict:
    granted = owner_permissions(fetch(GUIDE))
    root_maximum = root_approval_maximum(fetch(GUIDE))
    summary, given_with = summary_permission(fetch(SUMMARY))
    if given_with not in granted:
        raise ValueError(f"{SUMMARY} gives {summary} with {given_with}, which {GUIDE} does not give an owner")
    reference = json.loads(fetch(REFERENCE))
    actions = {f"iam:{action['Name']}": action for action in reference["Actions"]}
    kinds = {key["Name"]: key["Types"] for key in reference["ConditionKeys"]}
    types: set[str] = set()
    on_request: list[str] = []
    on_owner: dict[str, str] = {}
    for name in sorted({*granted, summary}):
        if name not in actions:
            raise ValueError(f"{REFERENCE} has no action {name}")
        resources = [resource["Name"] for resource in actions[name].get("Resources", [])]
        keys = actions[name].get("ActionConditionKeys", [])
        if resources:
            types.update(resources)
            on_request.append(name)
        elif len(keys) == 1 and kinds.get(keys[0]) == ["ARN"]:
            on_owner[name] = keys[0]
        else:
            raise ValueError(f"{REFERENCE} gives {name} no resource type and the condition keys {keys}, not one that "
                             "holds an ARN")
    if len(types) != 1:
        raise ValueError(f"{REFERENCE} gives an owner's actions the resource types {sorted(types)}, not one")
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "What IAM lets the owner of a temporary delegation request do without a policy: `onRequest`, the "
                    "actions on a request of theirs, a resource of `resourceType`; `onOwner`, each action on no "
                    "resource with the condition key that holds the owner it is asked for; `rootApprovalMaximum`, the "
                    "longest delegation in seconds the root user may approve, as the guide's note gives it in hours.",
        },
        "resourceType": types.pop(),
        "onRequest": on_request,
        "onOwner": on_owner,
        "rootApprovalMaximum": root_maximum,
    }


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, PAGES, FIELDS, fetch, build,
                                "the IAM guide, API Reference and Service Reference", None,
                                lambda built: f"{len(built['onRequest']) + len(built['onOwner'])} actions")


if __name__ == "__main__":
    sys.exit(main())
