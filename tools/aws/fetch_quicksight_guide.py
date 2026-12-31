#!/usr/bin/env python3
"""Vendor the Amazon Quick Sight Developer Guide into tools/aws/sources/quicksight-guide.json, a source of the IAM
authorized actions table, with the permissions it grants a user on a dashboard.

The guide is read whole, every page its table of contents lists (`guide_corpus`), and this is derived from it:

- `dashboardGrant`: the actions the guide's example of UpdateDashboardPermissions grants a user on a dashboard, the
  one code block of the operation's section led by

      Following is an example AWS CLI command for this operation. (aws quicksight update-dashboard-permissions ...
      --grant-permissions Principal=...:user/default/USERNAME,Actions=quicksight:DescribeDashboard,
      quicksight:QueryDashboard,quicksight:ListDashboardVersions)

It is read from a sentence and a command the guide words exactly so, and a guide that words them otherwise, or gives
them more than once or nowhere, is refused, so a reworded guide fails rather than giving a grant. Nothing in the
output is written by hand.

Source:
    https://docs.aws.amazon.com/quicksight/latest/developerguide/toc-contents.json

Run from anywhere in the repo:
    python3 tools/aws/fetch_quicksight_guide.py           # rewrite the vendored file
    python3 tools/aws/fetch_quicksight_guide.py --verify  # online: the file still says what the guide does
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from collections.abc import Callable, Mapping
from datetime import datetime, timezone
from pathlib import Path

import guide_corpus
from vendored_sources import fetch_url

GUIDE = "https://docs.aws.amazon.com/quicksight/latest/developerguide/"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/quicksight-guide.json"
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
# What a refresh compares: the guide and what is read of it, not the date.
FIELDS = ("dashboardGrant", "corpus")

# The sentence the guide leads an operation's example command with, the command granting a dashboard's permissions,
# and the grant it gives.
EXAMPLE_LEAD = "Following is an example AWS CLI command for this operation."
DASHBOARD_GRANT_COMMAND = "aws quicksight update-dashboard-permissions"
GRANT_RE = re.compile(r"--grant-permissions Principal=(?P<principal>\S+?),Actions=(?P<actions>\S+)")


def dashboard_grant(corpus: dict) -> dict:
    """What the guide's example of UpdateDashboardPermissions grants a user on a dashboard: its page, the lead, the
    command, the principal the example names, and the actions it grants; none, several, or a grant naming no action,
    is a reworded guide."""
    found = [block for block in guide_corpus.blocks_led(corpus, EXAMPLE_LEAD)
             if block["text"].lstrip().startswith(DASHBOARD_GRANT_COMMAND)]
    grants = [match for block in found for match in GRANT_RE.finditer(block["text"])]
    if len(found) != 1 or len(grants) != 1:
        raise ValueError(f"the guide gives {len(found)} examples of {DASHBOARD_GRANT_COMMAND} with {len(grants)} "
                         f"grants, not one: it was reworded")
    actions = grants[0].group("actions").split(",")
    if not all(re.fullmatch(r"quicksight:[A-Za-z]+", action) for action in actions):
        raise ValueError(f"{found[0]['page']} grants {actions}, not actions: it was reworded")
    return {"page": found[0]["page"], "lead": EXAMPLE_LEAD, "command": DASHBOARD_GRANT_COMMAND,
            "principal": grants[0].group("principal"), "actions": actions}


def build(pages: Mapping[str, str]) -> dict:
    corpus = guide_corpus.corpus(pages)
    return {
        "_source": {
            "pages": [GUIDE + "toc-contents.json"],
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Every page of the Amazon Quick Sight Developer Guide, its statements, led lists, code blocks and "
                    "tables copied as they stand (corpus), and the actions its example of UpdateDashboardPermissions "
                    "grants a user on a dashboard.",
        },
        "dashboardGrant": dashboard_grant(corpus),
        "corpus": corpus,
    }


def fetch_all(fetch: Callable[[str], str] = fetch_url) -> dict[str, str]:
    """Every page of the guide, by URL, in its table of contents' order."""
    return guide_corpus.fetch_guide(GUIDE, fetch)


def stale(vendored: Mapping, pages: Mapping[str, str]) -> bool:
    """Whether the guide now gives something other than the vendored file, its date aside."""
    built = build(pages)
    return any(vendored.get(field) != built[field] for field in FIELDS)


def main(argv: list[str] | None = None, fetch: Callable[[str], str] = fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the guide")
    args = parser.parse_args(argv)
    try:
        pages = fetch_all(fetch)
    except OSError as e:
        print(f"error: could not read the Amazon Quick Sight Developer Guide ({e})", file=sys.stderr)
        return 2
    if args.verify:
        if stale(json.loads(OUTPUT.read_text(encoding="utf-8")), pages):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the guide does: run "
                  f"tools/aws/fetch_quicksight_guide.py and then make iam-authorized-actions-sync", file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the Amazon Quick Sight Developer Guide")
        return 0
    built = build(pages)
    OUTPUT.write_text(guide_corpus.dumps(built), encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(pages)} pages)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
