#!/usr/bin/env python3
"""Vendor the Amazon Aurora DSQL User Guide into tools/aws/sources/dsql-guide.json, a source of the IAM authorized
actions table, with what it says a cluster's resource-based policy may not deny the principal attaching it.

The guide is read whole, every page its table of contents lists (`guide_corpus`), and this is derived from it:

- `policyLockout`: the actions a policy may not deny its caller all of, from the requirement the guide's "Adding and
  editing resource-based policies for clusters" page lists ("When you attach a policy or create a cluster with one, the
  policy must meet these requirements: ... It doesn't deny you both dsql:PutClusterPolicy and
  dsql:DeleteClusterPolicy."), and the member attaching such a policy anyway ("To attach a policy that denies you both
  actions anyway, set bypassPolicyLockoutSafetyCheck to true").

Each is read from a sentence the guide words exactly so, and a guide that words one otherwise is refused, so a reworded
guide fails rather than giving a requirement. Nothing in the output is written by hand.

Source:
    https://docs.aws.amazon.com/aurora-dsql/latest/userguide/toc-contents.json

Run from anywhere in the repo:
    python3 tools/aws/fetch_dsql_guide.py           # rewrite the vendored file
    python3 tools/aws/fetch_dsql_guide.py --verify  # online: the file still says what the guide does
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

GUIDE = "https://docs.aws.amazon.com/aurora-dsql/latest/userguide/"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/dsql-guide.json"
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
# What a refresh compares: the guide and what is read of it, not the date.
FIELDS = ("policyLockout", "corpus")

# The lead of the list of what a policy being attached must meet, and the one item of it naming actions.
REQUIREMENTS = "When you attach a policy or create a cluster with one, the policy must meet these requirements:"
LOCKOUT_RE = re.compile(r"^It doesn't deny you both (?P<first>[a-z0-9-]+:[A-Za-z]+) and "
                        r"(?P<second>[a-z0-9-]+:[A-Za-z]+)\.$")
BYPASS_RE = re.compile(r"\bTo attach a policy that denies you both actions anyway, set (?P<member>[a-z][A-Za-z]+) to "
                       r"true\b")


def _plain(said: str) -> str:
    return said.replace("\u2019", "'")


def policy_lockout(corpus: dict) -> dict:
    """The actions a policy being attached may not deny its caller all of, the member attaching one anyway, and the
    page and sentence saying so."""
    listed = guide_corpus.led(corpus, REQUIREMENTS, "what a policy being attached must meet")
    named = [(item, match) for item in listed["items"] for match in [LOCKOUT_RE.match(_plain(item["text"]))] if match]
    if len(named) != 1 or named[0][0]["actions"] != [named[0][1].group("first"), named[0][1].group("second")]:
        raise ValueError(f"the guide's requirements of a policy being attached name the actions it may not deny in "
                         f"{len(named)} items, not one in code: it was reworded")
    item, match = named[0]
    bypass = guide_corpus.one(BYPASS_RE, [_plain(statement["text"]) for statement in corpus["statements"]
                                          if statement["page"] == listed["page"]],
                              "the member attaching a policy that denies both actions")
    return {"page": listed["page"], "sentence": item["text"], "actions": item["actions"],
            "bypass": bypass.group("member")}


def build(pages: Mapping[str, str]) -> dict:
    corpus = guide_corpus.corpus(pages)
    return {
        "_source": {
            "pages": [GUIDE + "toc-contents.json"],
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Every page of the Amazon Aurora DSQL User Guide, its statements, led lists, code blocks and "
                    "tables copied as they stand (corpus), and the actions its requirements of a cluster's policy "
                    "say the policy may not deny the principal attaching it, with the member attaching one anyway.",
        },
        "policyLockout": policy_lockout(corpus),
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
        print(f"error: could not read the Amazon Aurora DSQL User Guide ({e})", file=sys.stderr)
        return 2
    if args.verify:
        if stale(json.loads(OUTPUT.read_text(encoding="utf-8")), pages):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the guide does: run "
                  f"tools/aws/fetch_dsql_guide.py and then make iam-authorized-actions-sync", file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the Amazon Aurora DSQL User Guide")
        return 0
    built = build(pages)
    OUTPUT.write_text(guide_corpus.dumps(built), encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(pages)} pages)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
