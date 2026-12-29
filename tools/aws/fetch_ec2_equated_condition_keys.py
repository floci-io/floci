#!/usr/bin/env python3
"""Vendor the EC2 user guide's sentences equating an EC2 condition key with a global condition key into
tools/aws/sources/ec2-equated-condition-keys.json, a source of the request condition key table.

AWS's Service Reference lists `ec2:Region` on every EC2 action ("Filters access by the name of the AWS Region")
without saying which Region it names. The EC2 user guide does, by naming it beside the global key holding the Region
a request is made in, as two keys every EC2 action supports, and as the one a policy can use in its place:

    All Amazon EC2 actions support the aws:RequestedRegion and ec2:Region condition keys.

    https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/iam-policies-for-amazon-ec2.html

    It uses the global condition key aws:RequestedRegion, which is supported by all Amazon EC2 API actions.
    Alternatively, you can use the condition key ec2:Region, which is specific to Amazon EC2 and is supported by all
    Amazon EC2 API actions.

    https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/ExamplePolicies_EC2.html

This script reads every page the guide's table of contents lists, and copies every sentence naming an EC2 key and a
global key as two every EC2 action supports, and every sentence naming an EC2 key a policy can use instead of the
global key the sentence before it names, with the EC2 key, the global key and the page, as it stands. A guide whose
table of contents lists no page, or none of whose pages equates a key, is refused, so a reworked guide fails rather
than leaving the table without one. regen_request_condition_keys.py reads it. Nothing in the output is written by
hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_ec2_equated_condition_keys.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_ec2_equated_condition_keys.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_bedrock_reranking_permissions import Pages
from fetch_s3_equated_condition_keys import GLOBAL_PREFIX, KEY, sentences, service_and_global
from fetch_sns_source_keys import guide_pages
from vendored_sources import fetch_url

REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/ec2-equated-condition-keys.json"
GUIDE = "https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/"
TOC_PAGE = GUIDE + "toc-contents.json"
# What --verify compares, the file's date aside.
FIELDS = ("keys",)

# A sentence naming two keys every EC2 action supports: "All Amazon EC2 actions support the A and B condition keys".
BOTH_RE = re.compile(rf"\ball amazon ec2 (?:api )?actions support the (?P<first>{KEY}) and (?:the )?(?P<second>{KEY}) "
                     rf"condition keys\b", re.IGNORECASE)
# A sentence naming the global key a policy uses: "It uses the global condition key A".
USES_RE = re.compile(rf"\buses the global condition key (?P<key>{KEY})\b", re.IGNORECASE)
# A sentence naming the key a policy can use in place of the one the sentence before it names: "Alternatively, you
# can use the condition key B".
INSTEAD_RE = re.compile(rf"^alternatively, you can use the condition key (?P<key>{KEY})\b", re.IGNORECASE)
# The space a page's markup leaves before punctuation following an inline element: `<code>ec2:Region</code>, which`.
MARKUP_SPACE_RE = re.compile(r" (?=[,.;:)])")


def both(sentence: str) -> tuple[str, str] | None:
    """The EC2 key and the global key a sentence says every EC2 action supports, or None where it names no such
    pair."""
    found = BOTH_RE.search(sentence)
    return None if found is None else service_and_global(found)


def instead(sentence: str, before: str | None) -> tuple[str, str] | None:
    """The EC2 key a sentence says a policy can use in place of the global key the sentence `before` it names, with
    that key, or None where it names no such pair."""
    found = INSTEAD_RE.search(sentence)
    if found is None:
        return None
    used = USES_RE.search(before or "")
    if used is None or not used.group("key").startswith(GLOBAL_PREFIX) \
            or found.group("key").startswith(GLOBAL_PREFIX):
        raise ValueError(f"the sentence {sentence!r} names a key to use instead of one the sentence before it does not "
                         f"name as a global key: the page's wording changed")
    return found.group("key"), used.group("key")


def equated(page: str) -> list[tuple[tuple[str, str], str, str | None]]:
    """Each pair of keys the page equates, with the sentence equating them and, for a key to use instead of another,
    the sentence before it naming that one."""
    found = []
    said = [MARKUP_SPACE_RE.sub("", sentence) for sentence in sentences(page)]
    for index, sentence in enumerate(said):
        before = said[index - 1] if index else None
        if (pair := both(sentence)) is not None:
            found.append((pair, sentence, None))
        elif (pair := instead(sentence, before)) is not None:
            found.append((pair, sentence, before))
    return found


def build(fetch) -> dict:
    keys: dict[tuple[str, str], list[dict]] = {}
    for url in guide_pages(fetch(TOC_PAGE), GUIDE):
        for pair, sentence, before in equated(fetch(url)):
            said = {"page": url, "sentence": sentence}
            if before is not None:
                said["after"] = before
            keys.setdefault(pair, []).append(said)
    if not keys:
        raise ValueError(f"no page {TOC_PAGE} lists names an EC2 key beside a global key as two every EC2 action "
                         f"supports, or as one to use instead of it: the guide's wording changed")
    return {
        "_source": {
            "pages": [TOC_PAGE],
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each EC2 key a page the EC2 user guide's table of contents lists names beside a global key as two "
                    "every EC2 action supports, or as the one a policy can use in place of the global key the sentence "
                    "before it names (after), with the global key and the sentences saying so, copied as they stand.",
        },
        "keys": [{"key": key, "equals": equals, "sentences": found}
                 for (key, equals), found in sorted(keys.items())],
    }


def fetch_all(fetch=fetch_url) -> tuple[dict[str, str]]:
    """The guide's table of contents and every page it lists, by URL."""
    pages = Pages(fetch)
    build(pages)
    return (pages.read,)


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(pages.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, lambda read: fetch_all(read)[0], FIELDS, fetch,
                                build, "the EC2 user guide", "request-condition-keys-sync",
                                lambda built: f"{len(built['keys'])} keys")


if __name__ == "__main__":
    sys.exit(main())
