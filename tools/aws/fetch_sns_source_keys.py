#!/usr/bin/env python3
"""Vendor what the Amazon SNS developer guide says the source keys of a service publishing to a topic hold, and every
policy statement of the guide granting a service under a condition on one of them, into
tools/aws/sources/sns-source-keys.json, a source of the SNS source owner table.

The guide's access control examples give the two keys a service may set when it publishes to a topic, and what they
hold:

    The aws:SourceAccount and aws:SourceOwner condition keys are each set by some AWS services when they publish to
    an Amazon SNS topic. When supported, the value will be the 12-digit AWS account ID on whose behalf the service is
    publishing data. Some services support one, and some support the other.

    https://docs.aws.amazon.com/sns/latest/dg/sns-access-policy-use-cases.html

and grant a service under them by its principal:

    "Principal": { "Service": "ses.amazonaws.com" },
    "Action": "sns:Publish",
    "Resource": "arn:aws:sns:us-east-2:444455556666:MyTopic",
    "Condition": { "StringEquals": { "aws:SourceOwner": "111122223333" } }

This script copies that paragraph, as its text reads, with the keys it names, and reads every page the guide's table of
contents lists for each statement allowing a service principal an action under a condition on one of those keys, which
it copies as the JSON it is; a statement denying one grants it nothing. A page no longer saying what the keys hold, or a
guide granting no service under them, is refused, so a reworked guide fails rather than leaving the table without a
source. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_sns_source_keys.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_sns_source_keys.py --verify  # online: the file still says what they do
"""
from __future__ import annotations

import html
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_bedrock_reranking_permissions import Pages
from fetch_eks_conditions import fetch_url, text
from fetch_service_principal_grants import _statements

GUIDE = "https://docs.aws.amazon.com/sns/latest/dg/"
TOC_PAGE = GUIDE + "toc-contents.json"
KEYS_PAGE = GUIDE + "sns-access-policy-use-cases.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
OUTPUT = REPO_ROOT / "tools/aws/sources/sns-source-keys.json"
# What --verify compares, the file's date aside.
FIELDS = ("keys", "statements")

# The words of the paragraph saying what the keys hold, which the paragraph names in code.
HOLDS = ("condition keys are each set by some AWS services when they publish to an Amazon SNS topic. When supported, "
         "the value will be the 12-digit AWS account ID on whose behalf the service is publishing data.")
PARAGRAPH_RE = re.compile(r"<p>(.*?)</p>", re.S)
CODE_RE = re.compile(r'<code class="code">([^<]+)</code>')
CODE_BLOCK_RE = re.compile(r'<pre class="programlisting"[^>]*>(.*?)</pre>', re.S)
TAG_RE = re.compile(r"<[^>]+>")


def guide_pages(toc: str, guide: str = GUIDE) -> list[str]:
    """Every page the table of contents of the guide at `guide` lists, in its order, each once."""
    found = []
    pending = [json.loads(toc)]
    while pending:
        node = pending.pop(0)
        if isinstance(node, dict):
            href = node.get("href")
            if isinstance(href, str) and href.endswith(".html") and "/" not in href and guide + href not in found:
                found.append(guide + href)
            pending.extend(node.get("contents") or [])
        elif isinstance(node, list):
            pending.extend(node)
    if not found:
        raise ValueError(f"{guide}toc-contents.json lists no page: its layout changed")
    return found


def code_text(block: str) -> str:
    """A code block of a guide's page as its text reads, markup dropped."""
    return html.unescape(TAG_RE.sub("", block)).strip()


def source_keys(page: str) -> dict:
    """The paragraph saying what the keys a service publishing to a topic sets hold, as its text reads, with the keys
    it names in code, in its order."""
    said = next((found.group(1) for found in PARAGRAPH_RE.finditer(page) if HOLDS in text(found.group(1))), None)
    if said is None:
        raise ValueError(f"{KEYS_PAGE} no longer says the keys a publishing service sets '{HOLDS}': it was reworded")
    keys = [html.unescape(key) for key in CODE_RE.findall(said)]
    if len(keys) < 2:
        raise ValueError(f"{KEYS_PAGE} names {keys} in '{text(said)}', not the keys it says hold one value")
    return {"page": KEYS_PAGE, "sentence": text(said), "keys": keys}


def conditioned_on(statement: dict, keys: list[str]) -> list[str]:
    """The keys of `keys` the statement's condition compares, by any operator, letter case aside."""
    condition = statement.get("Condition")
    named = {key.lower() for compared in (condition or {}).values() if isinstance(compared, dict)
             for key in compared} if isinstance(condition, dict) else set()
    return [key for key in keys if key.lower() in named]


def page_statements(url: str, page: str, keys: list[str]) -> list[dict]:
    """Each statement of a page's policies allowing a service principal an action under a condition on one of
    `keys`."""
    found = []
    for block in CODE_BLOCK_RE.findall(page):
        try:
            document = json.loads(code_text(block), strict=False)
        except json.JSONDecodeError:
            continue
        for statement in _statements(document):
            principal = statement.get("Principal")
            if (statement.get("Effect") == "Allow" and isinstance(principal, dict) and "Service" in principal
                    and conditioned_on(statement, keys)):
                found.append({"page": url, "statement": statement})
    return found


def build(fetch) -> dict:
    keys = source_keys(fetch(KEYS_PAGE))
    granted = [found for url in guide_pages(fetch(TOC_PAGE))
               for found in page_statements(url, fetch(url), keys["keys"])]
    if not granted:
        raise ValueError(f"no page {TOC_PAGE} lists grants a service under {', '.join(keys['keys'])}: the guide's "
                         f"examples changed")
    return {
        "_source": {
            "pages": [KEYS_PAGE, TOC_PAGE],
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The Amazon SNS developer guide's paragraph saying what the keys a service publishing to a topic "
                    "sets hold, with the keys it names, and each policy statement of a page the guide's table of "
                    "contents lists allowing a service principal an action under a condition on one of them, as they "
                    "stand.",
        },
        "keys": keys,
        "statements": granted,
    }


def fetch_all(fetch=fetch_url) -> dict[str, str]:
    """The guide's table of contents, every page it lists and the page saying what the keys hold, by URL."""
    pages = Pages(fetch)
    build(pages)
    return pages.read


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, fetch_all, FIELDS, fetch, build,
                                "the Amazon SNS developer guide", "sns-source-owner-sync",
                                lambda built: f"{len(built['statements'])} statements")


if __name__ == "__main__":
    sys.exit(main())
