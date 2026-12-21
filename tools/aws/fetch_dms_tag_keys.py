#!/usr/bin/env python3
"""Vendor what the AWS DMS User Guide says about the condition keys it names a resource's own tags under into
tools/aws/sources/dms-tag-keys.json, a source of the IAM tables.

The User Guide's page on fine-grained access control says, under "Using tags to control access", how DMS names a key
for a tag a resource carries, and what such a key matches:

    These tags are matched by using IAM "Conditional" statements in policies, and are referenced using a specific
    conditional tag. The tag keys are prefixed with "dms", the resource type, and the "tag" prefix. The following shows
    the tag format.

        dms:{resource type}-tag/{tag key}={tag value}

    For example, suppose that you want to define a policy that only allows an API call to succeed for a replication
    instance that contains the tag "stage=production". The following conditional statement matches a resource with
    the given tag.

    In addition to tags already assigned to AWS DMS resources, policies can also be written to limit the tag keys and
    values that can be applied to a given resource. In this case, the tag prefix is "req".

    https://docs.aws.amazon.com/dms/latest/userguide/CHAP_Security.FineGrainedAccess.html#CHAP_Security.FineGrainedAccess.Tags

The Service Reference lists each such key on the one resource type it names (`dms:rep-tag/${TagKey}` on a replication
instance), and `dms:req-tag/${TagKey}` on none.

This script copies those sentences and the format as they stand, with what they name: the namespace and the part of
the format before and after the resource type, the key's name for a resource's own tags, and the word that takes the
resource type's place in a key naming the tags of a request. A page that words any of them otherwise is refused, so a
reworded page fails rather than giving a key. Nothing in the output is written by hand, and the generator takes the
format as it stands, for DMS alone.

Run from anywhere in the repo:
    python3 tools/aws/fetch_dms_tag_keys.py           # rewrite the vendored file
    python3 tools/aws/fetch_dms_tag_keys.py --verify  # online: the file still says what the page does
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

PAGE = "https://docs.aws.amazon.com/dms/latest/userguide/CHAP_Security.FineGrainedAccess.html"
SECTION = "CHAP_Security.FineGrainedAccess.Tags"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/dms-tag-keys.json"

# The sentence saying what a key for a resource's tag is made of, and the listing of its format that follows it.
PREFIXED_RE = re.compile(r'^The tag keys are prefixed with "(?P<namespace>[a-z0-9-]+)", the resource type, and the '
                         r'"(?P<tag>[a-z]+)" prefix\.$')
FORMAT_RE = re.compile(r"^(?P<namespace>[a-z0-9-]+):\{resource type}-(?P<tag>[a-z]+)/\{tag key}=\{tag value}$")
# The sentence saying what such a key matches.
MATCHES = "The following conditional statement matches a resource with the given tag."
# The sentences naming the word that takes the resource type's place in a key for the tags of a request.
REQUEST_LIMITS = ("In addition to tags already assigned to AWS DMS resources, policies can also be written to limit "
                  "the tag keys and values that can be applied to a given resource.")
REQUEST_RE = re.compile(r'^In this case, the tag prefix is "(?P<request>[a-z]+)"\.$')


def lines(page: str) -> list[str]:
    """The section's body as lines of text, each list item, paragraph, block and code listing on its own."""
    body = re.search(r'<h2 id="' + re.escape(SECTION) + r'">.*?</h2>(?P<body>.*?)(?=<h2\b|<div class="prev-next"|$)',
                     page, re.S)
    if body is None:
        raise ValueError(f"{PAGE} has no section {SECTION}: its layout changed")
    marked = re.sub(r"<(?:li|p|div|pre|h\d)\b[^>]*>", "\0", body.group("body"))
    text = re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", "", marked)))
    return [line for line in (raw.strip() for raw in text.split("\0")) if line]


def _sentences(line: str) -> list[str]:
    return [sentence for sentence in re.split(r"(?<=\.)\s+", line) if sentence]


def _one(found: list, what: str):
    if len(found) != 1:
        raise ValueError(f"{PAGE} no longer says in one sentence {what}: its wording changed")
    return found[0]


def build(page: str) -> dict:
    text = lines(page)
    sentences = [sentence for line in text for sentence in _sentences(line)]
    prefixed = _one([match for match in map(PREFIXED_RE.match, sentences) if match],
                    "what a key for a resource's tag is prefixed with")
    listing = _one([match for match in map(FORMAT_RE.match, text) if match], "the format of a key for a resource's tag")
    if (listing.group("namespace"), listing.group("tag")) != (prefixed.group("namespace"), prefixed.group("tag")):
        raise ValueError(f"{PAGE} prefixes a key with {prefixed.group('namespace')} and {prefixed.group('tag')} but "
                         f"lists the format {listing.group(0)}: its wording changed")
    _one([sentence for sentence in sentences if sentence == MATCHES], "what a key for a resource's tag matches")
    _one([sentence for sentence in sentences if sentence == REQUEST_LIMITS],
         "that a policy can limit the tags a request applies")
    request = _one([match for match in map(REQUEST_RE.match, sentences) if match],
                   "the prefix of a key for the tags of a request")
    return {
        "_source": {
            "pages": [f"{PAGE}#{SECTION}"],
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The User Guide's sentence saying what DMS prefixes a key for a resource's tag with, the format it "
                    "lists, its sentence saying what such a key matches, and its sentences naming the prefix of a key "
                    "for the tags of a request, copied as they stand.",
        },
        "namespace": prefixed.group("namespace"),
        "sentence": prefixed.group(0),
        "format": listing.group(0),
        "prefix": f"{listing.group('namespace')}:",
        "suffix": f"-{listing.group('tag')}/",
        "matches": MATCHES,
        "request": {"type": request.group("request"), "sentences": [REQUEST_LIMITS, request.group(0)]},
    }


def fetch_url(url: str) -> str:
    request = urllib.request.Request(url, headers={"User-Agent": "floci-tools"})
    with urllib.request.urlopen(request, timeout=60) as response:
        return response.read().decode("utf-8")


def fetch_all(fetch=fetch_url) -> tuple[str]:
    """The User Guide's page on fine-grained access control."""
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
        print(f"error: could not read the AWS DMS User Guide ({e})", file=sys.stderr)
        return 2
    if args.verify:
        vendored = json.loads(OUTPUT.read_text(encoding="utf-8"))
        if stale(vendored, page):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the AWS DMS User Guide does: run "
                  f"tools/aws/fetch_dms_tag_keys.py and then make iam-request-resources-sync", file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the AWS DMS User Guide")
        return 0
    built = build(page)
    OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({built['format']})")
    return 0


if __name__ == "__main__":
    sys.exit(main())
