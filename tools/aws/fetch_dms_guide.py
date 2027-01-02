#!/usr/bin/env python3
"""Vendor the AWS Database Migration Service User Guide into tools/aws/sources/dms-guide.json, a source of the IAM
authorized actions table, with the policy it gives the role AWS DMS reads an endpoint's secret as.

The guide is read whole, every page its table of contents lists (`guide_corpus`), and this is derived from it:

- `secretAccessRolePolicy`: the statements of the policy the guide gives the role of an endpoint's
  `SecretsManagerAccessRoleArn`, in the example naming the secret and its key:

      Here, secret_arn is the ARN of your secret, which you can get from either SecretsManagerSecretId or
      SecretsManagerOracleAsmSecretId as appropriate, and kms_key_arn is the ARN of the AWS KMS key that you are using
      to encrypt your secret, as in the following example. (secretsmanager:GetSecretValue on the secret, kms:Decrypt
      and kms:DescribeKey on the key)

It is read from a sentence the guide words exactly so, and a guide that words it otherwise, or gives it more than once
or nowhere, is refused, so a reworded guide fails rather than giving a policy. Nothing in the output is written by hand.

Source:
    https://docs.aws.amazon.com/dms/latest/userguide/toc-contents.json

Run from anywhere in the repo:
    python3 tools/aws/fetch_dms_guide.py           # rewrite the vendored file
    python3 tools/aws/fetch_dms_guide.py --verify  # online: the file still says what the guide does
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

GUIDE = "https://docs.aws.amazon.com/dms/latest/userguide/"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/dms-guide.json"
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
# What a refresh compares: the guide and what is read of it, not the date.
FIELDS = ("secretAccessRolePolicy", "corpus")

# The sentence the guide leads the example of the policy of the role reading an endpoint's secret with.
SECRET_ROLE_LEAD = ("Here, secret_arn is the ARN of your secret, which you can get from either SecretsManagerSecretId "
                    "or SecretsManagerOracleAsmSecretId as appropriate, and kms_key_arn is the ARN of the AWS KMS key "
                    "that you are using to encrypt your secret, as in the following example.")


def secret_access_role_policy(corpus: dict) -> dict:
    """The policy the guide gives the role AWS DMS reads an endpoint's secret as: its page, its lead, and each statement
    it allows with its actions and resources."""
    found = guide_corpus.block(corpus, SECRET_ROLE_LEAD, "the policy of the role reading an endpoint's secret")
    return {"page": found["page"], "lead": SECRET_ROLE_LEAD, "statements": guide_corpus.policy(found)}


def build(pages: Mapping[str, str]) -> dict:
    corpus = guide_corpus.corpus(pages)
    return {
        "_source": {
            "pages": [GUIDE + "toc-contents.json"],
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Every page of the AWS Database Migration Service User Guide, its statements, led lists, code "
                    "blocks and tables copied as they stand (corpus), and the policy it gives the role AWS DMS reads "
                    "an endpoint's secret as, each statement with its actions and resources.",
        },
        "secretAccessRolePolicy": secret_access_role_policy(corpus),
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
        print(f"error: could not read the AWS Database Migration Service User Guide ({e})", file=sys.stderr)
        return 2
    if args.verify:
        if stale(json.loads(OUTPUT.read_text(encoding="utf-8")), pages):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the guide does: run "
                  f"tools/aws/fetch_dms_guide.py and then make iam-authorized-actions-sync", file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the AWS Database Migration Service User Guide")
        return 0
    built = build(pages)
    OUTPUT.write_text(guide_corpus.dumps(built), encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(pages)} pages)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
