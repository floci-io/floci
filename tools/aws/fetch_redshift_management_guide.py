#!/usr/bin/env python3
"""Vendor the Amazon Redshift Management Guide into tools/aws/sources/redshift-management-guide.json, a source of the
IAM authorized actions table, with what it has the policy of a caller of the Data API allow to authenticate with a
secret.

The guide is read whole, every page its table of contents lists (`guide_corpus`), and this is derived from it:

- `dataApiSecretRequirement`: the item of the list the guide leads what the policy of a user of the Data API has to
  allow with that is for authenticating with a secret, its text and the actions it names:

      Consider the following requirements of the IAM policy associated with the user:
      If you use AWS Secrets Manager to authenticate, confirm the policy allows use of the
      secretsmanager:GetSecretValue action to retrieve the secret tagged with the key RedshiftDataFullAccess.

It is read from sentences the guide words exactly so, and a guide that words them otherwise, or gives them more than
once or nowhere, is refused, so a reworded guide fails rather than giving a requirement. Nothing in the output is
written by hand.

Source:
    https://docs.aws.amazon.com/redshift/latest/mgmt/toc-contents.json

Run from anywhere in the repo:
    python3 tools/aws/fetch_redshift_management_guide.py           # rewrite the vendored file
    python3 tools/aws/fetch_redshift_management_guide.py --verify  # online: the file still says what the guide does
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

GUIDE = "https://docs.aws.amazon.com/redshift/latest/mgmt/"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/redshift-management-guide.json"
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
# What a refresh compares: the guide and what is read of it, not the date.
FIELDS = ("dataApiSecretRequirement", "corpus")

# The sentence the guide leads what the policy of a user of the Data API has to allow with, and the words the item of
# it for authenticating with a secret opens with.
DATA_API_USER_LEAD = "Consider the following requirements of the IAM policy associated with the user:"
SECRET_REQUIREMENT_OPENING = "If you use AWS Secrets Manager to authenticate, "


def data_api_secret_requirement(corpus: dict) -> dict:
    """What the guide has the policy of a user of the Data API allow to authenticate with a secret: the list's page, its
    lead, and the text of its one item for a secret with the actions it names; none, several, or one naming no action
    is a reworded guide."""
    found = guide_corpus.led(corpus, DATA_API_USER_LEAD, "what a Data API user's policy allows")
    items = [item for item in found["items"] if item["text"].startswith(SECRET_REQUIREMENT_OPENING)]
    if len(items) != 1 or not items[0]["actions"]:
        raise ValueError(f"{found['page']} gives {len(items)} requirements of a Data API user's policy for a secret, "
                         f"not one naming its actions: it was reworded")
    return {"page": found["page"], "lead": DATA_API_USER_LEAD, "text": items[0]["text"],
            "actions": items[0]["actions"]}


def build(pages: Mapping[str, str]) -> dict:
    corpus = guide_corpus.corpus(pages)
    return {
        "_source": {
            "pages": [GUIDE + "toc-contents.json"],
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Every page of the Amazon Redshift Management Guide, its statements, led lists, code blocks and "
                    "tables copied as they stand (corpus), and what it has the policy of a user of the Data API "
                    "allow to authenticate with a secret, with the actions it names.",
        },
        "dataApiSecretRequirement": data_api_secret_requirement(corpus),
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
        print(f"error: could not read the Amazon Redshift Management Guide ({e})", file=sys.stderr)
        return 2
    if args.verify:
        if stale(json.loads(OUTPUT.read_text(encoding="utf-8")), pages):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the guide does: run "
                  f"tools/aws/fetch_redshift_management_guide.py and then make iam-authorized-actions-sync",
                  file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the Amazon Redshift Management Guide")
        return 0
    built = build(pages)
    OUTPUT.write_text(guide_corpus.dumps(built), encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(pages)} pages)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
