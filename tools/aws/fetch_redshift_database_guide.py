#!/usr/bin/env python3
"""Vendor the Amazon Redshift Database Developer Guide into tools/aws/sources/redshift-database-guide.json, a source
of the IAM authorized actions table, with the policy it gives the role a federated query reads its database's secret
as.

The guide is read whole, every page its table of contents lists (`guide_corpus`), and this is derived from it:

- `federatedSecretPolicy`: the statements of the policy the guide has the role of a federated query's external schema
  carry to read the secret of the database it queries, the one code block of the section saying so:

      Create a policy with JSON similar to the following. (secretsmanager:GetResourcePolicy, GetSecretValue,
      DescribeSecret and ListSecretVersionIds on the secret, GetRandomPassword and ListSecrets on no resource)

      To retrieve the secret, you need list and read actions.

It is read from sentences the guide words exactly so, and a guide that words them otherwise, or gives them more than
once or nowhere, is refused, so a reworded guide fails rather than giving a policy. Nothing in the output is written by
hand.

Source:
    https://docs.aws.amazon.com/redshift/latest/dg/toc-contents.json

Run from anywhere in the repo:
    python3 tools/aws/fetch_redshift_database_guide.py           # rewrite the vendored file
    python3 tools/aws/fetch_redshift_database_guide.py --verify  # online: the file still says what the guide does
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

GUIDE = "https://docs.aws.amazon.com/redshift/latest/dg/"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/redshift-database-guide.json"
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
# What a refresh compares: the guide and what is read of it, not the date.
FIELDS = ("federatedSecretPolicy", "corpus")

# The sentence of the section giving the policy a federated query's role reads its secret with, and the one leading the
# policy there.
FEDERATED_SECRET_RE = re.compile(r"^To retrieve the secret, you need list and read actions\.")
FEDERATED_SECRET_LEAD = "Create a policy with JSON similar to the following."


def federated_secret_policy(corpus: dict) -> dict:
    """The policy the guide gives the role a federated query reads its database's secret as: its page, its lead, the
    sentence of its section saying what it is for, and each statement it allows with its actions and resources."""
    said = [statement for statement in corpus["statements"] if FEDERATED_SECRET_RE.search(statement["text"])]
    if len(said) != 1:
        raise ValueError(f"the guide says what a federated query's role reads its secret with in {len(said)} places, "
                         f"not one: it was reworded")
    blocks = [found for found in guide_corpus.blocks_led(corpus, FEDERATED_SECRET_LEAD)
              if found["page"] == said[0]["page"] and found["section"] == said[0]["section"]]
    if len(blocks) != 1:
        raise ValueError(f"the section saying what a federated query's role reads its secret with leads {len(blocks)} "
                         f"policies with {FEDERATED_SECRET_LEAD!r}, not one: it was reworded")
    return {"page": blocks[0]["page"], "lead": FEDERATED_SECRET_LEAD,
            "sentence": FEDERATED_SECRET_RE.search(said[0]["text"]).group(0),
            "statements": guide_corpus.policy(blocks[0])}


def build(pages: Mapping[str, str]) -> dict:
    corpus = guide_corpus.corpus(pages)
    return {
        "_source": {
            "pages": [GUIDE + "toc-contents.json"],
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Every page of the Amazon Redshift Database Developer Guide, its statements, led lists, code "
                    "blocks and tables copied as they stand (corpus), and the policy it gives the role a federated "
                    "query reads its database's secret as, each statement with its actions and resources.",
        },
        "federatedSecretPolicy": federated_secret_policy(corpus),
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
        print(f"error: could not read the Amazon Redshift Database Developer Guide ({e})", file=sys.stderr)
        return 2
    if args.verify:
        if stale(json.loads(OUTPUT.read_text(encoding="utf-8")), pages):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the guide does: run "
                  f"tools/aws/fetch_redshift_database_guide.py and then make iam-authorized-actions-sync",
                  file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the Amazon Redshift Database Developer Guide")
        return 0
    built = build(pages)
    OUTPUT.write_text(guide_corpus.dumps(built), encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(pages)} pages)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
