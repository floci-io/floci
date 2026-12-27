#!/usr/bin/env python3
"""Vendor what the Amazon S3 User Guide says about the tags its resources are controlled by into
tools/aws/sources/s3-tag-inheritance.json, a source of the IAM tables.

S3 controls access to its resources by their bucket's tags, once ABAC is enabled on the bucket:

    In your IAM policies, you can control access to S3 resources based on the bucket's tags by using condition keys.
    https://docs.aws.amazon.com/AmazonS3/latest/userguide/tagging.html

    S3 evaluates this condition key only after you enable ABAC on your bucket.
    https://docs.aws.amazon.com/AmazonS3/latest/userguide/buckets-tagging.html

and that page's example bucket policy conditions s3:GetObject on its objects, arn:aws:s3:::aws-s3-demo/*, on
aws:ResourceTag/project, the bucket's project tag.

This script copies those sentences and the example's object resource and condition key as they stand. It reads no
type from the first sentence's words: the generator gives as the parent the type the Service Reference's formats say
the example's object lies in, its bucket. A page that words any of them otherwise is refused, so a reworded page fails
rather than giving a parent. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_s3_tag_inheritance.py           # rewrite the vendored file
    python3 tools/aws/fetch_s3_tag_inheritance.py --verify  # online: the file still says what the pages do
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

TAGGING = "https://docs.aws.amazon.com/AmazonS3/latest/userguide/tagging.html"
BUCKETS_TAGGING = "https://docs.aws.amazon.com/AmazonS3/latest/userguide/buckets-tagging.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/s3-tag-inheritance.json"

# The sentence saying S3's resources are controlled by a parent's tags.
PARENT_RE = re.compile(r"^In your IAM policies, you can control access to S3 resources based on the \w+'s tags by using "
                       r"condition keys\.$")
# Bucket tags count only once ABAC is enabled on the bucket.
ABAC = "S3 evaluates this condition key only after you enable ABAC on your bucket."
# The example policy conditioning an object operation on the bucket's tag.
OBJECT_RESOURCE = "arn:aws:s3:::aws-s3-demo/*"
RESOURCE_TAG_RE = re.compile(r"^aws:ResourceTag/\w+$")


def lines(page: str, url: str) -> list[str]:
    """The page's body as lines of text, each list item, paragraph, block and code listing on its own."""
    body = re.search(r'<div id="main-col-body">(.*?)(?:<div class="prev-next"|$)', page, re.S)
    if body is None:
        raise ValueError(f"{url} has no body: its layout changed")
    marked = re.sub(r"<(?:li|p|div|pre|h\d)\b[^>]*>", "\0", body.group(1))
    text = re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", "", marked)))
    return [line for line in (raw.strip() for raw in text.split("\0")) if line]


def parent_of(page: str) -> dict:
    """The sentence of the tagging page saying S3's resources are controlled by a parent's tags."""
    for line in lines(page, TAGGING):
        if PARENT_RE.match(line) is not None:
            return {"sentence": line}
    raise ValueError(f"{TAGGING} no longer says S3 controls access to its resources by a parent's tags: its wording "
                     f"changed")


def abac_and_example(page: str) -> tuple[str, dict]:
    """The bucket tagging page's sentence on ABAC, and its example conditioning an object operation on a tag."""
    text = lines(page, BUCKETS_TAGGING)
    if not any(ABAC in line for line in text):
        raise ValueError(f"{BUCKETS_TAGGING} no longer says '{ABAC}': its wording changed")
    for line in text:
        if not line.startswith("{") or OBJECT_RESOURCE not in line:
            continue
        policy = json.loads(line)
        for statement in policy.get("Statement", []):
            keys = [key for operator in statement.get("Condition", {}).values() for key in operator]
            if statement.get("Resource") == OBJECT_RESOURCE and any(RESOURCE_TAG_RE.match(key) for key in keys):
                return ABAC, {"actions": statement.get("Action"), "resource": OBJECT_RESOURCE,
                              "conditionKeys": sorted(keys)}
    raise ValueError(f"{BUCKETS_TAGGING} no longer conditions an object operation on aws:ResourceTag in its "
                     f"example: its wording changed")


def build(tagging: str, buckets_tagging: str) -> dict:
    parent = parent_of(tagging)
    abac, example = abac_and_example(buckets_tagging)
    return {
        "_source": {
            "pages": [TAGGING, BUCKETS_TAGGING],
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The User Guide's sentence saying S3's resources are controlled by a parent's tags, its sentence "
                    "on ABAC, and its example conditioning an object operation on aws:ResourceTag, copied as they "
                    "stand; the parent is the type the example's object lies in.",
        },
        "parents": [parent],
        "abac": abac,
        "objectExample": example,
    }


def fetch_url(url: str) -> str:
    request = urllib.request.Request(url, headers={"User-Agent": "floci-tools"})
    with urllib.request.urlopen(request, timeout=60) as response:
        return response.read().decode("utf-8")


def fetch_all(fetch=fetch_url) -> tuple[str, str]:
    """The User Guide's tagging overview and its page on tagging general purpose buckets."""
    return fetch(TAGGING), fetch(BUCKETS_TAGGING)


def stale(vendored: dict, tagging: str, buckets_tagging: str) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    built = build(tagging, buckets_tagging)
    return any(vendored.get(key) != built[key] for key in built if key != "_source")


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the pages")
    args = parser.parse_args(argv)
    try:
        tagging, buckets_tagging = fetch_all(fetch)
    except OSError as e:
        print(f"error: could not read the Amazon S3 User Guide ({e})", file=sys.stderr)
        return 2
    if args.verify:
        vendored = json.loads(OUTPUT.read_text(encoding="utf-8"))
        if stale(vendored, tagging, buckets_tagging):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the Amazon S3 User Guide does: run "
                  f"tools/aws/fetch_s3_tag_inheritance.py and then make iam-request-resources-sync", file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the Amazon S3 User Guide")
        return 0
    built = build(tagging, buckets_tagging)
    OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} (example {built['objectExample']['resource']})")
    return 0


if __name__ == "__main__":
    sys.exit(main())
