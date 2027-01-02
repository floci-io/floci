#!/usr/bin/env python3
"""Vendor the AWS AppSync GraphQL Developer Guide into tools/aws/sources/appsync-guide.json, a source of the IAM
authorized actions table, with the policies it gives the role a data source is accessed as.

The guide is read whole, every page its table of contents lists (`guide_corpus`), and this is derived from it:

- `dataSourceRolePolicies`: the policy of each page's code block the guide leads with the role a data source is
  accessed as, the statements it allows with their actions and resources:

      After choosing your Lambda function, you can either create a new AWS Identity and Access Management (IAM) role
      (for which AWS AppSync assigns the appropriate permissions) or choose an existing role that has the following
      inline policy: (lambda:InvokeFunction on the function)

      For the role, you can either have AWS AppSync create a new role or create one with a policy similar to the one
      below: (rds-data:ExecuteStatement on the cluster, secretsmanager:GetSecretValue on the secret)

  A lead the guide gives on several pages gives one policy, each page's alike.

Each is read from a sentence the guide words exactly so, and a guide that words one otherwise, or gives it nowhere, is
refused, so a reworded guide fails rather than giving a policy. Nothing in the output is written by hand.

Source:
    https://docs.aws.amazon.com/appsync/latest/devguide/toc-contents.json

Run from anywhere in the repo:
    python3 tools/aws/fetch_appsync_guide.py           # rewrite the vendored file
    python3 tools/aws/fetch_appsync_guide.py --verify  # online: the file still says what the guide does
"""
from __future__ import annotations

import argparse
import json
import sys
from collections.abc import Callable, Mapping
from datetime import datetime, timezone
from pathlib import Path

import guide_corpus
from vendored_sources import fetch_url

GUIDE = "https://docs.aws.amazon.com/appsync/latest/devguide/"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/appsync-guide.json"
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
# What a refresh compares: the guide and what is read of it, not the date.
FIELDS = ("dataSourceRolePolicies", "corpus")

# The sentences the guide leads the policy of a data source's role with.
ROLE_LEADS = (
    "After choosing your Lambda function, you can either create a new AWS Identity and Access Management (IAM) role "
    "(for which AWS AppSync assigns the appropriate permissions) or choose an existing role that has the following "
    "inline policy:",
    "For the role, you can either have AWS AppSync create a new role or create one with a policy similar to the one "
    "below:",
)


def data_source_role_policies(corpus: dict) -> list[dict]:
    """The policy each lead gives the role a data source is accessed as: its pages, and each statement it allows with
    its actions and resources."""
    found = []
    for lead in ROLE_LEADS:
        blocks = guide_corpus.blocks_led(corpus, lead)
        if not blocks:
            raise ValueError(f"the guide leads no policy with {lead!r}: it was reworded")
        policies = [guide_corpus.policy(block) for block in blocks]
        if any(policy != policies[0] for policy in policies):
            raise ValueError(f"the pages leading a policy with {lead!r} give it differently")
        found.append({"pages": sorted({block["page"] for block in blocks}), "lead": lead, "statements": policies[0]})
    return found


def build(pages: Mapping[str, str]) -> dict:
    corpus = guide_corpus.corpus(pages)
    return {
        "_source": {
            "pages": [GUIDE + "toc-contents.json"],
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Every page of the AWS AppSync GraphQL Developer Guide, its statements, led lists, code blocks and "
                    "tables copied as they stand (corpus), and the policies it gives the role a data source is "
                    "accessed as, each statement with its actions and resources.",
        },
        "dataSourceRolePolicies": data_source_role_policies(corpus),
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
        print(f"error: could not read the AWS AppSync GraphQL Developer Guide ({e})", file=sys.stderr)
        return 2
    if args.verify:
        if stale(json.loads(OUTPUT.read_text(encoding="utf-8")), pages):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the guide does: run "
                  f"tools/aws/fetch_appsync_guide.py and then make iam-authorized-actions-sync", file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the AWS AppSync GraphQL Developer Guide")
        return 0
    built = build(pages)
    OUTPUT.write_text(guide_corpus.dumps(built), encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(pages)} pages)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
