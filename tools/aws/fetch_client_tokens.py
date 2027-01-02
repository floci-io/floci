#!/usr/bin/env python3
"""Vendor what AWS says of a request repeated with its client token into tools/aws/sources/client-tokens.json, which the
operations that use ClientTokens follow.

RULES names each rule, its page, how its first sentence starts and how many sentences it has. The script copies them as
they stand. A page without them is refused, so a reworded rule fails rather than leaving the code following one AWS no
longer states.

Run from anywhere in the repo:
    python3 tools/aws/fetch_client_tokens.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_client_tokens.py --verify  # online: the pages still say what the file does
"""
from __future__ import annotations

import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from vendored_sources import fetch_url, sentences_from

ATHENA = "https://docs.aws.amazon.com/athena/latest/APIReference/API_StartQueryExecution.html"
# What a rule is about: the page, the start of its first sentence, the number of sentences.
RULES = {
    "athenaStartQueryExecution": (ATHENA, "A unique case-sensitive string used to ensure the request to create", 4),
    "athenaTokenOfTheSdks": (ATHENA, "This token is listed as not required because AWS SDKs", 1),
}
FIELDS = tuple(RULES)
SOURCES = tuple(dict.fromkeys(page for page, _, _ in RULES.values()))
OUTPUT = vendored_sources.REPO_ROOT / "tools/aws/sources/client-tokens.json"


def build(fetch) -> dict:
    pages = {url: fetch(url) for url in SOURCES}
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": str(Path(__file__).resolve().relative_to(vendored_sources.REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "What a request repeated with its client token does, copied as the pages say it.",
        },
        **{name: sentences_from(pages[url], url, opening, count) for name, (url, opening, count) in RULES.items()},
    }


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "the AWS pages on client tokens", None,
                                lambda built: f"{sum(len(built[field]['sentences']) for field in FIELDS)} sentences")


if __name__ == "__main__":
    sys.exit(main())
