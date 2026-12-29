#!/usr/bin/env python3
"""Vendor what the S3 User Guide says turning on server access logging for a vector bucket needs into
tools/aws/sources/s3vectors-server-logs.json, a source of the IAM tables.

Neither the Service Reference nor botocore says which permissions of the bucket the logs go to the caller of
PutVectorBucketLogging needs, or as whom S3 Vectors writes them. The guide's page on server access logging does:

    On the vector bucket, you need s3vectors:PutVectorBucketLogging to turn logging on or off, and
    s3vectors:GetVectorBucketLogging to view the logging configuration.
    On the destination bucket, you need s3:ListBucket, s3:GetBucketLocation, s3:GetEncryptionConfiguration, and
    s3:GetBucketObjectLockConfiguration. S3 Vectors uses these permissions to check the destination bucket requirements
    when you turn on logging.

    https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-vectors-server-logs.html

and it gives the bucket policy the destination bucket needs, with the service principal it grants and the action.

This script copies each such sentence with the bucket and the actions it names, and every statement of the page's
policies that allows a service principal, with the sentence before it. A page giving none of either is refused, so a
reworded page fails rather than dropping a check. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_s3vectors_server_logs.py           # rewrite the vendored file
    python3 tools/aws/fetch_s3vectors_server_logs.py --verify  # online: the file still says what the page does
"""
from __future__ import annotations

import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_elbv2_access_log_delivery import ITEM_RE, body, fetch_url, policies, text

PAGE = "https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-vectors-server-logs.html"
PAGES = (PAGE,)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/s3vectors-server-logs.json"
FIELDS = ("permissions", "policies")

NEEDED_RE = re.compile(r"\byou (?:also )?need ")
BUCKET_RE = re.compile(r"\bon the (?P<bucket>[a-z]+) bucket\b", re.IGNORECASE)
ACTION_RE = re.compile(r"\b[a-z0-9-]+:[A-Z][A-Za-z]+")


def permissions(content: str) -> list[dict]:
    """Each list item saying which actions are needed on a bucket, with the bucket and the actions it names: those the
    console alone needs included."""
    found = []
    for item in ITEM_RE.finditer(content):
        sentence = text(item.group("item"))
        bucket = BUCKET_RE.search(sentence)
        actions = ACTION_RE.findall(sentence)
        if NEEDED_RE.search(sentence) and bucket and actions:
            found.append({"bucket": bucket.group("bucket").lower(), "sentence": sentence, "actions": actions})
    if not found:
        raise ValueError(f"{PAGE} does not say which permissions server access logging needs: its wording changed")
    return found


def build(fetch) -> dict:
    content = body(fetch(PAGE))
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each sentence of the S3 User Guide's page on server access logging for S3 Vectors saying what is "
                    "needed on a bucket, with the actions it names, and each statement of its policies that allows a "
                    "service principal, with the sentence before the policy.",
        },
        "permissions": permissions(content),
        "policies": policies(content, PAGE),
    }


def stale(vendored: dict, page: str) -> bool:
    """Whether the page now gives something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build({PAGE: page}.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, PAGES, FIELDS, fetch, build, "the S3 User Guide",
                                "iam-authorized-actions-sync",
                                lambda built: f"{len(built['permissions'])} permission sentences, "
                                              f"{len(built['policies'])} policy statements")


if __name__ == "__main__":
    sys.exit(main())
