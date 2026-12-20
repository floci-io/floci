#!/usr/bin/env python3
"""Vendor what the Aurora User Guide says about the tagging actions a create that tags what it makes needs into
tools/aws/sources/rds-tag-actions.json, a source of the IAM tables.

The Service Reference lists two tagging actions among CreateDataGroup's authorized actions, rds:AddTagsToDataGroup and
rds:AddTagsToResource, without saying whether the tags a create carries need one of them or both. The guide's
prerequisites for data groups say:

    To create, view, modify, and delete data groups, grant rds:CreateDataGroup, rds:DescribeDataGroups,
    rds:ModifyDataGroup, and rds:DeleteDataGroup on the DB cluster that contains the data groups.

    To add tags when you create a data group, grant rds:AddTagsToResource and rds:AddTagsToDataGroup on *.

    https://docs.aws.amazon.com/AmazonRDS/latest/AuroraUserGuide/aurora-data-groups-prereqs.html#dg-prereq-iam

This script copies both sentences as they stand, the actions the second grants as the tagging actions the create the
first grants needs, all of them, and the resource it grants them on, `*`, where the same section grants adding tags to a
data group that exists "on data-group:*". A page that words either otherwise, or grants the operation's own action in no
sentence on creating, is refused, so a reworded page fails rather than giving tagging actions. Nothing in the output is
written by hand, and the generator takes the actions and the resource as they stand, for RDS alone, when they are the
ones the Service Reference lists for the operation.

Run from anywhere in the repo:
    python3 tools/aws/fetch_rds_tag_actions.py           # rewrite the vendored file
    python3 tools/aws/fetch_rds_tag_actions.py --verify  # online: the file still says what the page does
"""
from __future__ import annotations

import argparse
import html
import json
import re
import sys
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

PREREQUISITES = "https://docs.aws.amazon.com/AmazonRDS/latest/AuroraUserGuide/aurora-data-groups-prereqs.html"
# The section of the page listing the permissions each data group operation needs.
IAM_SECTION = "dg-prereq-iam"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/rds-tag-actions.json"

# Each create the page says the tagging actions of, with the page's words for what it creates.
CREATES = {"CreateDataGroup": "data group"}
# The sentence granting the tagging actions a create's tags need, and the resource it grants them on: any (`*`).
TAGS_RE = re.compile(r"^To add tags when you create an? (?P<resource>[\w ]+), grant (?P<actions>.+) on (?P<on>\*)\.$")
# The actions a sentence grants: one, two joined by "and", or a list ending in ", and".
ACTION = r"rds:[A-Za-z]+"
ACTIONS_RE = re.compile(rf"^{ACTION}(?:(?:, {ACTION})*,? and {ACTION})?$")


def lines(page: str, url: str, section: str) -> list[str]:
    """The section's text as lines, each list item, paragraph and block on its own, up to the next section."""
    found = re.search(r'<h(?P<level>[1-6])[^>]*\bid="' + re.escape(section) + r'"[^>]*>(?P<body>.*?)(?=<h[1-6]\b|$)',
                      page, re.S)
    if found is None:
        raise ValueError(f"{url} has no section {section}: its layout changed")
    marked = re.sub(r"<(?:li|p|div|pre)\b[^>]*>", "\0", found.group("body"))
    text = re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", "", marked)))
    return [line for line in (raw.strip() for raw in text.split("\0")) if line]


def actions_of(granted: str, sentence: str) -> list[str]:
    """The actions a sentence grants, as it lists them; a list worded otherwise is refused."""
    if ACTIONS_RE.match(granted) is None:
        raise ValueError(f"{PREREQUISITES} grants '{granted}' in '{sentence}', which is no list of RDS actions: its "
                         f"wording changed")
    return re.findall(ACTION, granted)


def read_create(text: list[str], operation: str, resource: str) -> dict:
    """The sentences granting the create's own action and the tagging actions its tags need."""
    own = f"rds:{operation}"
    granting = [line for line in text if line.startswith("To create")
                and own in re.findall(ACTION, line)]
    if len(granting) != 1:
        raise ValueError(f"{PREREQUISITES} no longer grants {own} in one sentence on creating: its wording changed")
    tagging = [(line, found) for line in text for found in [TAGS_RE.match(line)]
               if found is not None and found.group("resource") == resource]
    if len(tagging) != 1:
        raise ValueError(f"{PREREQUISITES} no longer says in one sentence what adding tags when you create a "
                         f"{resource} needs: its wording changed")
    sentence, found = tagging[0]
    return {"operation": operation, "tagging": actions_of(found.group("actions"), sentence),
            "grantedOn": found.group("on"), "sentence": sentence, "operationSentence": granting[0]}


def build(page: str) -> dict:
    text = lines(page, PREREQUISITES, IAM_SECTION)
    return {
        "_source": {
            "pages": [f"{PREREQUISITES}#{IAM_SECTION}"],
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The Aurora User Guide's sentences granting each create's own action and the tagging actions "
                    "the tags it carries need, all of them, and the resource it grants those on, copied as they "
                    "stand.",
        },
        "operations": [read_create(text, operation, resource) for operation, resource in CREATES.items()],
    }


def fetch_url(url: str) -> str:
    request = urllib.request.Request(url, headers={"User-Agent": "floci-tools"})
    with urllib.request.urlopen(request, timeout=60) as response:
        return response.read().decode("utf-8")


def fetch_all(fetch=fetch_url) -> tuple[str]:
    """The Aurora User Guide's prerequisites for data groups."""
    return (fetch(PREREQUISITES),)


def stale(vendored: dict, page: str) -> bool:
    """Whether the page now gives something other than the vendored file, its date aside."""
    built = build(page)
    return any(vendored.get(key) != built[key] for key in built if key != "_source")


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the page")
    args = parser.parse_args(argv)
    try:
        page, = fetch_all(fetch)
    except OSError as e:
        print(f"error: could not read the Aurora User Guide ({e})", file=sys.stderr)
        return 2
    if args.verify:
        vendored = json.loads(OUTPUT.read_text(encoding="utf-8"))
        if stale(vendored, page):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the Aurora User Guide does: run "
                  f"tools/aws/fetch_rds_tag_actions.py and then make iam-tag-on-create-sync", file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the Aurora User Guide")
        return 0
    built = build(page)
    OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(built['operations'])} operation(s))")
    return 0


if __name__ == "__main__":
    sys.exit(main())
