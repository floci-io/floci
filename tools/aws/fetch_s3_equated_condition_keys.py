#!/usr/bin/env python3
"""Vendor the S3 user guide's sentences equating an S3 condition key with a global condition key into
tools/aws/sources/s3-equated-condition-keys.json, a source of the S3 Control tag condition key table.

AWS's Service Reference lists `s3:ResourceAccount` on S3's actions ("Filters access by the resource owner AWS account
ID") without saying what value it takes. The S3 user guide does, by naming it beside the global key that holds the
account owning the resource, as two keys a policy can use for the same thing:

    You can use either the aws:ResourceAccount or s3:ResourceAccount condition key to write IAM or virtual private
    cloud (VPC) endpoint policies that restrict user, role, or application access to the Amazon S3 buckets that are
    owned by a specific AWS account ID.

    To specify the AWS account ID of the resource being accessed, you can use either the aws:ResourceAccount or the
    s3:ResourceAccount key in your IAM policy.

    https://docs.aws.amazon.com/AmazonS3/latest/userguide/amazon-s3-policy-keys.html
    https://docs.aws.amazon.com/AmazonS3/latest/userguide/privatelink-interface-endpoints.html

These are the guide's pages saying so: its PDF has no other sentence naming a global key and an S3 key as either of
two. This script copies every sentence of the pages' paragraphs that does, with the S3 key, the global key and the
page, as it stands. regen_s3control_tag_condition_keys.py reads it. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_s3_equated_condition_keys.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_s3_equated_condition_keys.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

from fetch_eks_conditions import fetch_url, text

REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/s3-equated-condition-keys.json"
GUIDE = "https://docs.aws.amazon.com/AmazonS3/latest/userguide/"
# The pages, in the order `stale` takes them.
PAGES = (GUIDE + "amazon-s3-policy-keys.html", GUIDE + "privatelink-interface-endpoints.html")

KEY = r"[a-z0-9-]+:[A-Za-z]+"
# A sentence naming two keys a policy can use for the same thing: "you can use either the A or [the] B [condition] key".
EITHER_RE = re.compile(rf"\byou can use either the (?P<first>{KEY}) or (?:the )?(?P<second>{KEY}) "
                       rf"(?:condition )?keys?\b", re.IGNORECASE)
# The prefix of a global condition key, which every service's requests may carry.
GLOBAL_PREFIX = "aws:"


def sentences(page: str) -> list[str]:
    """Each sentence of the page's paragraphs, as text."""
    return [sentence for paragraph in re.findall(r"<p>(.*?)</p>", page, re.S)
            for sentence in re.split(r"(?<=\.)\s+(?=[A-Z])", text(paragraph))]


def service_and_global(found: re.Match) -> tuple[str, str] | None:
    """The service key and the global key of the two keys a match names in its `first` and `second` groups, in either
    order, or None unless exactly one of them is global."""
    pair = (found.group("first"), found.group("second"))
    globals_ = [key for key in pair if key.startswith(GLOBAL_PREFIX)]
    if len(globals_) != 1:
        return None
    return next(key for key in pair if not key.startswith(GLOBAL_PREFIX)), globals_[0]


def equated(sentence: str) -> tuple[str, str] | None:
    """The service key and the global key a sentence says a policy can use either of, or None where it names no such
    pair."""
    found = EITHER_RE.search(sentence)
    return None if found is None else service_and_global(found)


def build(fetch) -> dict:
    keys: dict[tuple[str, str], list[dict]] = {}
    for url in PAGES:
        found = [(pair, sentence) for sentence in sentences(fetch(url)) if (pair := equated(sentence)) is not None]
        if not found:
            raise ValueError(f"{url} names no S3 key beside a global key as either of two a policy can use: its layout "
                             f"changed")
        for pair, sentence in found:
            keys.setdefault(pair, []).append({"page": url, "sentence": sentence})
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each S3 key the S3 user guide names beside a global key as either of two a policy can use for the "
                    "same thing, with the global key and the sentences saying so, copied as they stand.",
        },
        "keys": [{"key": key, "equals": equals, "sentences": found}
                 for (key, equals), found in sorted(keys.items())],
    }


def stale(vendored: dict, *pages: str) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    by_url = dict(zip(PAGES, pages))
    return vendored.get("keys") != build(lambda url: by_url[url])["keys"]


def problems(pages: list[str]) -> list[str]:
    """Where the vendored file no longer says what the pages, as read, do."""
    if stale(json.loads(OUTPUT.read_text(encoding="utf-8")), *pages):
        return [f"{OUTPUT.relative_to(REPO_ROOT)} no longer says what the S3 user guide does: run "
                f"tools/aws/fetch_s3_equated_condition_keys.py and then make s3control-tag-condition-keys-sync"]
    return []


def read_pages(fetch=fetch_url) -> list[str]:
    """The pages as they stand, in `PAGES`' order; OSError where one cannot be read."""
    return [fetch(url) for url in PAGES]


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the pages")
    args = parser.parse_args(argv)
    try:
        pages = read_pages(fetch)
    except OSError as e:
        print(f"error: could not read the S3 user guide ({e})", file=sys.stderr)
        return 2
    if args.verify:
        found = problems(pages)
        for problem in found:
            print(f"error: {problem}", file=sys.stderr)
        if not found:
            print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the S3 user guide")
        return 1 if found else 0
    built = build(lambda url: pages[PAGES.index(url)])
    OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(built['keys'])} keys)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
