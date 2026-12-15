#!/usr/bin/env python3
"""Vendor what the S3 User Guide says about the tags `s3tables:TableBucketTag` acts on when a table bucket is created into
tools/aws/sources/s3tables-tag-keys.json, a source of the IAM tag-on-create table.

The Service Reference gives CreateTableBucket the key `s3tables:TableBucketTag/${TagKey}`, which, for every other action,
is the tags of the table bucket the request acts on, without saying what it holds for a bucket that does not exist yet.
The S3 User Guide's page on tagging table buckets says, under the key:

    This condition key acts, on the most part, on the tags assigned to the table bucket for all S3 tables actions. Even
    when you create a table with tags, this condition key acts on the tags applied to the table bucket that contains
    that table. The exceptions are:

    When you create a table bucket with tags, this condition key acts on the tags in the request.

and, under `aws:RequestTag/key-name`, which operation creates a table bucket with tags:

    This condition key applies when tag keys are passed in a TagResource or CreateTableBucket API operation request, or
    when tagging or creating a table bucket with tags using the Amazon S3 Console, the AWS Command Line Interface (CLI),
    or the AWS SDKs.

    https://docs.aws.amazon.com/AmazonS3/latest/userguide/table-bucket-tagging.html

This script copies both sentences as they stand, with what they name: the key the first section is headed with, and the
operation the second pairs with "creating" the resource the first sentence names, the one after "or" as "creating" comes
after "or". A page that words either otherwise, or names a different resource in each, is refused, so a reworded page
fails rather than giving a key. Nothing in the output is written by hand, and the generator takes the key and the
operation as they stand, for S3 Tables alone, when the Service Reference gives the operation's action the key.

Run from anywhere in the repo:
    python3 tools/aws/fetch_s3tables_tag_keys.py           # rewrite the vendored file
    python3 tools/aws/fetch_s3tables_tag_keys.py --verify  # online: the file still says what the page does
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

PAGE = "https://docs.aws.amazon.com/AmazonS3/latest/userguide/table-bucket-tagging.html"
# The section of the page on the key, and the one on aws:RequestTag.
KEY_SECTION = "table-bucket-condition-key"
REQUEST_TAG_SECTION = "table-bucket-condition-key-request-tag"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/s3tables-tag-keys.json"

# The key's section heading, the key with `tag-key` for its tag key.
KEY_RE = re.compile(r"^(?P<key>s3tables:[A-Za-z]+Tag/)tag-key$")
# The sentence saying the key acts on the request's tags when the resource it names is created.
ON_CREATE_RE = re.compile(r"^When you create an? (?P<resource>[a-z ]+) with tags, this condition key acts on the tags "
                          r"in the request\.$")
# The sentence naming the operations that pass tag keys, tagging and creating the resource in that order.
CREATED_BY_RE = re.compile(r"^This condition key applies when tag keys are passed in an? (?P<tagging>[A-Z][A-Za-z]+) or "
                           r"(?P<operation>[A-Z][A-Za-z]+) API operation request, or when tagging or creating an? "
                           r"(?P<resource>[a-z ]+) with tags\b")


def lines(page: str, section: str) -> list[str]:
    """The section's text as lines, its heading, each list item, paragraph and block on its own, up to the next
    section."""
    found = re.search(r'<h(?P<level>[1-6])[^>]*\bid="' + re.escape(section) + r'"[^>]*>(?P<body>.*?)(?=<h[1-6]\b|$)',
                      page, re.S)
    if found is None:
        raise ValueError(f"{PAGE} has no section {section}: its layout changed")
    marked = re.sub(r"<(?:li|p|div|pre|/h[1-6])\b[^>]*>", "\0", found.group("body"))
    text = re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", "", marked)))
    return [line for line in (raw.strip() for raw in text.split("\0")) if line]


def _one(pattern: re.Pattern, text: list[str], what: str) -> re.Match:
    found = [match for match in map(pattern.match, text) if match is not None]
    if len(found) != 1:
        raise ValueError(f"{PAGE} no longer says in one sentence {what}: its wording changed")
    return found[0]


def build(page: str) -> dict:
    key_text = lines(page, KEY_SECTION)
    key = KEY_RE.match(key_text[0])
    if key is None:
        raise ValueError(f"{PAGE} heads section {KEY_SECTION} '{key_text[0]}', which is no S3 Tables tag key")
    on_create = _one(ON_CREATE_RE, key_text, "what the key acts on when a resource is created with tags")
    created_by = _one(CREATED_BY_RE, lines(page, REQUEST_TAG_SECTION), "which operation creates a resource with tags")
    if created_by.group("resource") != on_create.group("resource"):
        raise ValueError(f"{PAGE} says the key acts on the request's tags when a {on_create.group('resource')} is "
                         f"created, and names the operation creating a {created_by.group('resource')}")
    return {
        "_source": {
            "pages": [f"{PAGE}#{KEY_SECTION}", f"{PAGE}#{REQUEST_TAG_SECTION}"],
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The S3 User Guide's sentence saying a key acts on the request's tags when a resource is created "
                    "with tags, and its sentence naming the operation that creates one, copied as they stand.",
        },
        "keys": [{"key": key.group("key"), "operation": created_by.group("operation"),
                  "sentence": on_create.group(0), "operationSentence": created_by.string}],
    }


def fetch_url(url: str) -> str:
    request = urllib.request.Request(url, headers={"User-Agent": "floci-tools"})
    with urllib.request.urlopen(request, timeout=60) as response:
        return response.read().decode("utf-8")


def fetch_all(fetch=fetch_url) -> tuple[str]:
    """The S3 User Guide's page on tagging table buckets."""
    return (fetch(PAGE),)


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
        print(f"error: could not read the S3 User Guide ({e})", file=sys.stderr)
        return 2
    if args.verify:
        vendored = json.loads(OUTPUT.read_text(encoding="utf-8"))
        if stale(vendored, page):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the S3 User Guide does: run "
                  f"tools/aws/fetch_s3tables_tag_keys.py and then make iam-tag-on-create-sync", file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the S3 User Guide")
        return 0
    built = build(page)
    OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(built['keys'])} key(s))")
    return 0


if __name__ == "__main__":
    sys.exit(main())
