#!/usr/bin/env python3
"""Vendor what the EC2 condition keys on a launch template, and those holding an owner's alias, take their values from,
and the action EC2 checks the resources a launch template gives under, into tools/aws/sources/ec2-condition-keys.json,
a source of the request-resources table.

botocore says a launch names a launch template whose parameters it takes where it gives none of its own (RunInstances'
`LaunchTemplate`: "Any additional parameters that you specify for the new instance overwrite the corresponding
parameters included in the launch template"), and the Service Reference gives the resources such a launch acts on the
keys `ec2:LaunchTemplate` and `ec2:IsLaunchTemplateResource`, without saying what either holds. The Service
Authorization Reference's table of the keys EC2 defines does:

    ec2:IsLaunchTemplateResource  Filters access by whether users are able to override resources that are specified
                                  in the launch template
    ec2:LaunchTemplate            Filters access by the ARN of a launch template

    https://docs.aws.amazon.com/service-authorization/latest/reference/list_amazonec2.html

The same table gives a key holding the owner of a resource as one of a few aliases or an account:

    ec2:Owner                     Filters access by the owner of the resource (amazon, aws-marketplace, or an AWS
                                  account ID)

This script copies the row of each key the table gives in one of those three forms, as it stands:

- "the ARN of a <thing>" (or "an"), with the thing: the key holds the ARN of the one such thing a request uses, which
  regen_iam_request_resources.py gives every resource a request using that thing is checked on.
- "whether users are able to override resources that are specified in the <thing>", with the thing: the key is true
  on a resource the thing gives the request, and false on one the request gives in its place.
- "the <what> of the <thing> (<alias>, <alias>, or an AWS account ID)", with the aliases: the key holds the alias where
  the resource has one, and the account's ID where it has none, which regen_iam_request_resources.py reads from the
  member of the resource's botocore shape documented as holding those aliases (an image's `ImageOwnerAlias`, "The owner
  alias (amazon | aws-backup-vault | aws-marketplace)").

A row in none of these forms is not read here.

The same page's table of actions says, of an action launching from launch templates, under which action EC2 checks
the resources those templates give:

    CreateFleet  Grants permission to launch an EC2 Fleet. Resource-level permissions for this action do not include
                 the resources specified in a launch template. To specify resource-level permissions for resources
                 specified in a launch template, you must include the resources in the RunInstances action statement

This script copies each action whose description says so in that wording, with the thing and the action it names:
regen_iam_request_resources.py checks the resources each launch of the action's request takes from such a thing as
that action. A description that starts the same way in other words is refused, its wording having changed. Nothing in
the output is written by hand.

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

from fetch_eks_conditions import fetch_url, key_rows, text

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
# A row giving the key's value as one of a few aliases, or an account's ID where the resource has none; the thing's
# words may be capitalized ("the VPC endpoint service").
NAMED = r"[A-Za-z]+(?: [A-Za-z]+)*"
ALIASES_RE = re.compile(rf"^Filters access by the {NAMED} of the {NAMED} \((?P<aliases>[a-z-]+(?:, [a-z-]+)*), or an "
                        rf"AWS account ID\)$")
KEY_RE = re.compile(r"^ec2:[A-Za-z/${}]+$")
# An action of the page's table of actions, by the anchor its row starts with.
ACTION_RE = re.compile(r'<span id="list_ec2-action-(?P<action>[A-Za-z0-9]+)"></span>')
CELL_RE = re.compile(r"<td[^>]*>(.*?)</td>", re.S)
# A description saying the action's resource-level permissions leave out the resources a thing specifies, in any
# wording.
LEAVES_OUT_RE = re.compile(r"\bResource-level permissions for this action do not include\b")
# The wording that says so and names the action whose statement those resources are checked under.
CHECKED_AS_RE = re.compile(rf"\bResource-level permissions for this action do not include the resources specified in "
                           rf"an? (?P<thing>{WORDS})\. To specify resource-level permissions for resources specified in "
                           rf"an? (?P=thing), you must include the resources in the (?P<checkedAs>[A-Z][A-Za-z0-9]*) "
                           rf"action statement\.?$")


def checked_as_rows(page: str) -> list[dict]:
    """Each action of the page's table of actions whose description says the resources a thing specifies are checked
    under another action's statement, with the thing, that action and the description; refused where a description
    says the first part in other words."""
    rows = []
    for row in re.findall(r"<tr>(.*?)</tr>", page, re.S):
        started = ACTION_RE.search(row)
        cells = CELL_RE.findall(row)
        if started is None or len(cells) < 2:
            continue
        description = text(cells[1])
        if not LEAVES_OUT_RE.search(description):
            continue
        checked = CHECKED_AS_RE.search(description)
        if checked is None:
            raise ValueError(f"{PAGE} says of {started.group('action')} '{description}', which gives the action its "
                             f"resources are checked under in no wording it used: its wording changed")
        rows.append({"action": started.group("action"), "thing": checked.group("thing"),
                     "checkedAs": checked.group("checkedAs"), "row": description})
    return rows


def build(fetch) -> dict:
    page = fetch(PAGE)
    keys = []
    for key, row in key_rows(page, KEY_RE, PAGE):
        arn_of, overridden, aliases = ARN_OF_RE.match(row), OVERRIDE_RE.match(row), ALIASES_RE.match(row)
        if arn_of:
            keys.append({"key": key, "arnOf": arn_of.group("thing"), "row": row})
        elif overridden:
            keys.append({"key": key, "specifiedIn": overridden.group("thing"), "row": row})
        elif aliases:
            keys.append({"key": key, "aliases": aliases.group("aliases").split(", "), "row": row})
    if not all(any(form in entry for entry in keys) for form in ("arnOf", "specifiedIn", "aliases")):
        raise ValueError(f"{PAGE} gives no key on the ARN of a thing a request uses, none on whether a resource is "
                         f"one a thing specifies, or none holding an alias or an account: its layout changed")
    actions = checked_as_rows(page)
    if not actions:
        raise ValueError(f"{PAGE} gives no action whose resources a thing specifies are checked under another action's "
                         f"statement: its layout changed")
    return {
        "_source": {
            "pages": [PAGE],
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each EC2 key whose row of the page's table of condition keys filters on the ARN of a thing a "
                    "request uses, with the thing, on whether users are able to override resources a thing "
                    "specifies, with the thing, or on one of a few aliases or an AWS account ID, with the aliases, "
                    "each with the row; and each action whose description in the page's table of actions says the "
                    "resources a thing specifies are checked under another action's statement, with the thing and "
                    "that action, each with the description; copied as they stand.",
        },
        "keys": sorted(keys, key=lambda entry: entry["key"]),
        "actions": sorted(actions, key=lambda entry: entry["action"]),
    }


def stale(vendored: dict, page: str) -> bool:
    """Whether the page now gives something other than the vendored file, its date aside."""
    built = build(lambda url: page)
    return vendored.get("keys") != built["keys"] or vendored.get("actions") != built["actions"]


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
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(built['keys'])} keys, {len(built['actions'])} actions)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
