#!/usr/bin/env python3
"""Vendor each condition key the Amazon S3 user guide says grants permissions to the data in, or reached via, a
resource by that resource's tags into tools/aws/sources/s3-typed-tag-keys.json, a source of the request resources
table.

AWS's Service Reference lists S3's `s3:BucketTag/${TagKey}`, S3 Tables' `s3tables:TableBucketTag/${TagKey}` and the
like on several resource types without saying whose tags they hold. Each page of the guide on tagging a kind of
resource gives such a key a bullet, opening with the same sentence:

    s3:BucketTag/tag-key - Use this condition key to grant permissions to specific data in buckets using tags.
    https://docs.aws.amazon.com/AmazonS3/latest/userguide/buckets-tagging.html

    s3tables:TableBucketTag/tag-key - Use this condition key to grant permissions to specific data in table buckets
    using tags. This condition key acts, on the most part, on the tags assigned to the table bucket for all S3 tables
    actions. Even when you create a table with tags, this condition key acts on the tags applied to the table bucket
    that contains that table.
    https://docs.aws.amazon.com/AmazonS3/latest/userguide/table-bucket-tagging.html

    s3vectors:VectorBucketTag/tag-key - Use this condition key to grant permissions to specific data in vector buckets
    using tags. ... When accessing indexes, this condition references tags associated with the vector bucket
    containing that index, while the aws:ResourceTag/tag-key will reference the tags of the index itself.
    https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-vectors-tags.html

This script reads the guide's table of contents and every page it lists whose title begins with "Tagging", and copies
each such bullet's key, the start of its name before its placeholder, its opening sentence and the whole paragraph it
opens as they stand, so a change to what the later sentences say of whose tags the key holds is seen, and the pages
giving it. A key two pages give in other words, a page whose bullets and the paragraphs they open do not pair one to
one, or a guide giving no such key, fails the run. Nothing in the output is
written by hand; regen_iam_request_resources.py reads it to give each key the tags of the resource that the other
resources the Service Reference lists it on lie in.

Run from anywhere in the repo:
    python3 tools/aws/fetch_s3_typed_tag_keys.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_s3_typed_tag_keys.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_bedrock_reranking_permissions import Pages
from fetch_eks_conditions import fetch_url, text

GUIDE = "https://docs.aws.amazon.com/AmazonS3/latest/userguide/"
TOC_PAGE = GUIDE + "toc-contents.json"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/s3-typed-tag-keys.json"
# What --verify compares, the file's date aside.
FIELDS = ("keys",)

# The pages the table of contents lists on tagging a kind of resource, by the start of their title.
TAGGING_TITLE = "Tagging"
# A bullet giving a key the tags of the resource the data a policy grants lies in, or is reached via, the key's
# placeholder for a tag's key written `tag-key`.
SENTENCE = r"Use this condition key to grant permissions to specific data (?:in|via) [a-z -]+? using tags\."
BULLET_RE = re.compile(rf"(?P<key>(?P<prefix>[a-z0-9-]+:[A-Za-z]+/) ?tag-key) (?P<sentence>{SENTENCE})")
# A paragraph of a page, in its markup.
PARAGRAPH_RE = re.compile(r"<p(?:\s[^>]*)?>(?P<body>.*?)</p>", re.S)


def bullets(page: str, url: str) -> list[tuple[re.Match, str]]:
    """Each bullet of the page with the whole paragraph its sentence opens, as text: the k-th bullet's sentence opens
    the k-th paragraph that one opens. A page whose bullets and those paragraphs do not pair one to one is refused."""
    found = list(BULLET_RE.finditer(text(page)))
    opened = [said for said in (text(paragraph.group("body")) for paragraph in PARAGRAPH_RE.finditer(page))
              if re.match(SENTENCE, said)]
    if len(found) != len(opened) or any(not paragraph.startswith(bullet.group("sentence"))
                                        for bullet, paragraph in zip(found, opened)):
        raise ValueError(f"{url} gives {len(found)} keys granting permissions to the data in a resource by its tags, "
                         f"and {len(opened)} paragraphs opening with their sentences: its layout changed")
    return list(zip(found, opened))


def tagging_pages(toc: str) -> list[str]:
    """Every page the table of contents lists whose title begins with TAGGING_TITLE, in its order, each once."""
    found = []
    pending = [json.loads(toc)]
    while pending:
        node = pending.pop(0)
        if isinstance(node, dict):
            href, title = node.get("href"), node.get("title")
            if isinstance(href, str) and href.endswith(".html") and "/" not in href \
                    and isinstance(title, str) and title.startswith(TAGGING_TITLE + " ") and GUIDE + href not in found:
                found.append(GUIDE + href)
            pending.extend(node.get("contents") or [])
        elif isinstance(node, list):
            pending.extend(node)
    if not found:
        raise ValueError(f"{TOC_PAGE} lists no page titled {TAGGING_TITLE}: its layout changed")
    return found


def build(fetch) -> dict:
    keys: dict[str, dict] = {}
    pages = tagging_pages(fetch(TOC_PAGE))
    for url in pages:
        for bullet, paragraph in bullets(fetch(url), url):
            prefix, sentence = bullet.group("prefix"), bullet.group("sentence")
            entry = keys.setdefault(prefix, {"prefix": prefix, "key": bullet.group("key").replace(" ", ""),
                                             "sentence": sentence, "paragraph": paragraph, "pages": []})
            if entry["sentence"] != sentence or entry["paragraph"] != paragraph:
                raise ValueError(f"{' and '.join(entry['pages'])} and {url} give {prefix} in other words")
            if url not in entry["pages"]:
                entry["pages"].append(url)
    if not keys:
        raise ValueError(f"no page {TOC_PAGE} lists as {TAGGING_TITLE} gives a key granting permissions to the data "
                         f"in a resource by its tags: their layout changed")
    return {
        "_source": {
            "pages": [TOC_PAGE, *pages],
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each condition key a page of the S3 user guide on tagging a kind of resource says grants "
                    "permissions to specific data in, or via, such a resource using tags, with the start of its name "
                    "before its placeholder, the sentence saying so and the whole paragraph it opens as they stand, "
                    "and the pages giving it.",
        },
        "keys": [keys[prefix] for prefix in sorted(keys)],
    }


def fetch_all(fetch=fetch_url) -> tuple[dict[str, str]]:
    """The table of contents and every page on tagging it lists, by URL."""
    pages = Pages(fetch)
    build(pages)
    return (pages.read,)


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(pages.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, lambda read: fetch_all(read)[0], FIELDS, fetch,
                                build, "the S3 user guide's pages on tagging", "iam-request-resources-sync",
                                lambda built: f"{len(built['keys'])} keys")


if __name__ == "__main__":
    sys.exit(main())
