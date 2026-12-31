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

The same table gives a key a few values, in parentheses after what it holds, and other keys only what they hold:

    ec2:PlacementGroupStrategy    Filters access by the instance placement strategy used by the placement group
                                  (cluster, spread, or partition)
    ec2:VolumeSize                Filters access by the size of the volume, in GiB

This script copies those too, as they stand:

- "<what> (<value>, <value>, or <value>)", with the values, other than an alias row's: the key holds one of them,
  which regen_iam_request_resources.py reads, where no member of a resource's botocore shape is named as the key,
  from the one member whose enum holds every value (a placement group's `Strategy`).
- "the <what>", any other row ("the the" where the page doubles the article), with what the key holds past the
  article: regen_iam_request_resources.py reads it, where no member of a resource's botocore shape is named as the key
  and the row ends with the resource's type ("of the volume, in GiB"), from the one member whose documentation's head
  is the row's (a volume's `Size`, "The size of the volume, in GiBs").

A row in none of these forms is not read here.

The same page's table of actions says, of an action launching from launch templates, under which action EC2 checks
the resources those templates give:

    CreateFleet  Grants permission to launch an EC2 Fleet. Resource-level permissions for this action do not include
                 the resources specified in a launch template. To specify resource-level permissions for resources
                 specified in a launch template, you must include the resources in the RunInstances action statement

This script copies each action whose description says so in that wording, with the thing and the action it names:
regen_iam_request_resources.py checks the resources each launch of the action's request takes from such a thing as
that action. A description that starts the same way in other words is refused, its wording having changed.

The Amazon EC2 Auto Scaling User Guide's page on launch template permissions, which says the same of a group's launches
("To specify resource-level permissions for resources specified in a launch template, you must include the resources
in the RunInstances action statement"), lists what those resources are, in two of its example policies:

    It also gives users access to the resources specified in a launch template: AMIs, instance types, volumes, key
    pairs, network interfaces, and security groups.
    It also gives users access to the resources specified in a launch template: network interfaces, key pairs, and
    volumes.

    https://docs.aws.amazon.com/autoscaling/ec2/userguide/ec2-auto-scaling-launch-template-permissions.html

This script copies each such list, with the thing and the resources as the page names them:
regen_iam_request_resources.py checks a launch, as the action its resources are checked under, on each resource of a
type that action uses that a list names (the network interface a launch makes, the volumes it makes, the security group
it takes), beside those it takes from the thing. A list in other words is refused. Nothing in the output is written by
hand.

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
LISTING_PAGE = "https://docs.aws.amazon.com/autoscaling/ec2/userguide/ec2-auto-scaling-launch-template-permissions.html"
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
# A row giving the key's value as one of a few values, in parentheses after what it holds: "the type of volume (gp2,
# gp3, io1, io2, st1, sc1, or standard)", "whether tokens are required ... (optional or required)".
VALUES_RE = re.compile(r"^Filters access by [^()]+ \((?P<values>[^()]+?),? or (?P<last>[^()]+)\)$")
# A row giving what the key holds, past the article the page may double: "the size of the volume, in GiB".
DESCRIBES_RE = re.compile(r"^Filters access by (?:the )+(?P<what>.+)$")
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
# A sentence listing the resources a thing specifies, in any wording, and the wording that lists them.
LISTS_RE = re.compile(r"\bthe resources specified in an? [a-z ]+:")
_ITEM = r"[A-Za-z]+(?: [a-z]+)*"
SPECIFIED_RE = re.compile(rf"the resources specified in an? (?P<thing>{WORDS}): (?P<resources>{_ITEM}"
                          rf"(?:, (?:and )?{_ITEM})*)\.")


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


def specified_rows(page: str) -> list[dict]:
    """Each sentence of the page listing the resources a thing specifies, with the thing, the resources as it names them
    and the sentence; refused where it lists them in other words."""
    body = text(page)
    rows = []
    for listing in LISTS_RE.finditer(body):
        found = SPECIFIED_RE.match(body, listing.start())
        if found is None:
            raise ValueError(f"{LISTING_PAGE} lists the resources specified in a thing as "
                             f"'{body[listing.start():listing.start() + 160]}', in no wording it used: its wording "
                             f"changed")
        sentence = body[body.rfind(". ", 0, listing.start()) + 2:found.end()]
        rows.append({"thing": found.group("thing"), "resources": re.split(r", (?:and )?", found.group("resources")),
                     "row": sentence})
    return rows


def build(fetch) -> dict:
    page = fetch(PAGE)
    keys = []
    for key, row in key_rows(page, KEY_RE, PAGE):
        arn_of, overridden, aliases = ARN_OF_RE.match(row), OVERRIDE_RE.match(row), ALIASES_RE.match(row)
        values, describes = VALUES_RE.match(row), DESCRIBES_RE.match(row)
        if arn_of:
            keys.append({"key": key, "arnOf": arn_of.group("thing"), "row": row})
        elif overridden:
            keys.append({"key": key, "specifiedIn": overridden.group("thing"), "row": row})
        elif aliases:
            keys.append({"key": key, "aliases": aliases.group("aliases").split(", "), "row": row})
        elif values:
            keys.append({"key": key, "values": [*values.group("values").split(", "), values.group("last")],
                         "row": row})
        elif describes:
            keys.append({"key": key, "describes": describes.group("what"), "row": row})
    if not all(any(form in entry for entry in keys)
               for form in ("arnOf", "specifiedIn", "aliases", "values", "describes")):
        raise ValueError(f"{PAGE} gives no key on the ARN of a thing a request uses, none on whether a resource is "
                         f"one a thing specifies, none holding an alias or an account, none of a few values or none "
                         f"holding what a thing has: its layout changed")
    actions = checked_as_rows(page)
    if not actions:
        raise ValueError(f"{PAGE} gives no action whose resources a thing specifies are checked under another action's "
                         f"statement: its layout changed")
    specified = specified_rows(fetch(LISTING_PAGE))
    if not specified:
        raise ValueError(f"{LISTING_PAGE} lists no resources a thing specifies: its layout changed")
    return {
        "_source": {
            "pages": [PAGE, LISTING_PAGE],
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each EC2 key whose row of the page's table of condition keys filters on the ARN of a thing a "
                    "request uses, with the thing, on whether users are able to override resources a thing "
                    "specifies, with the thing, on one of a few aliases or an AWS account ID, with the aliases, on "
                    "one of a few values, with the values, or on what it describes, with that past the article, "
                    "each with the row; and each action whose description in the page's table of actions says the "
                    "resources a thing specifies are checked under another action's statement, with the thing and "
                    "that action, each with the description; and each sentence of the second page listing the "
                    "resources a thing specifies, with the thing and the resources, each with the sentence; copied as "
                    "they stand.",
        },
        "keys": sorted(keys, key=lambda entry: entry["key"]),
        "actions": sorted(actions, key=lambda entry: entry["action"]),
        "specified": sorted(specified, key=lambda entry: (entry["thing"], entry["row"])),
    }


def stale(vendored: dict, page: str, listing: str) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    built = build(lambda url: listing if url == LISTING_PAGE else page)
    return any(vendored.get(part) != built[part] for part in ("keys", "actions", "specified"))


def fetch_all(fetch=None) -> tuple[str, str]:
    """The two pages, as `stale` takes them after the vendored file."""
    return (fetch or fetch_url)(PAGE), (fetch or fetch_url)(LISTING_PAGE)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the page")
    args = parser.parse_args(argv)
    try:
        page, listing = fetch_all(fetch)
    except OSError as e:
        print(f"error: could not read the Service Authorization Reference or the Auto Scaling guide ({e})",
              file=sys.stderr)
        return 2
    if args.verify:
        vendored = json.loads(OUTPUT.read_text(encoding="utf-8"))
        if stale(vendored, page, listing):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the Service Authorization Reference "
                  f"and the Auto Scaling guide do: run tools/aws/fetch_ec2_conditions.py and then make "
                  f"iam-request-resources-sync", file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the Service Authorization Reference and the Auto Scaling guide")
        return 0
    built = build(lambda url: listing if url == LISTING_PAGE else page)
    OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(built['keys'])} keys, {len(built['actions'])} actions, "
          f"{len(built['specified'])} lists)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
