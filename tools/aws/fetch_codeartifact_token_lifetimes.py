#!/usr/bin/env python3
"""Vendor how long the AWS CodeArtifact user guide says an authorization token lasts when its request asks for no
duration, and the lifetimes a request can give it, from the guide's page on tokens.

botocore's model gives `GetAuthorizationToken`'s `durationSeconds` the values it takes, each with the period it is:

    Valid values are 0 and any number between 900 (15 minutes) and 43200 (12 hours).

but not the one a request leaving it out gets. The guide's page on tokens says so, in sentences this copies as
written:

    CodeArtifact authorization tokens are valid for a default period of 12 hours. Tokens can be configured with a
    lifetime between 15 minutes and 12 hours.

    https://docs.aws.amazon.com/codeartifact/latest/ug/tokens-authentication.html

Run from anywhere in the repo:
    python3 tools/aws/fetch_codeartifact_token_lifetimes.py            # rewrite the vendored file in place
    python3 tools/aws/fetch_codeartifact_token_lifetimes.py --verify   # exit 1 when the page no longer says what it holds
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

from fetch_iam_identifiers import sentences
from fetch_sqs_redrive_permissions import fetch_url

PAGE = "https://docs.aws.amazon.com/codeartifact/latest/ug/tokens-authentication.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/codeartifact-token-lifetimes.json"
PERIOD = r"\d+ (?:minutes|hours)"
DEFAULT_RE = re.compile(rf"^CodeArtifact authorization tokens are valid for a default period of (?P<period>{PERIOD})\.$")
LIFETIMES_RE = re.compile(rf"^Tokens can be configured with a lifetime between (?P<shortest>{PERIOD}) and "
                          rf"(?P<longest>{PERIOD})\.$")


def one(pattern: re.Pattern, said: list[str], what: str) -> re.Match:
    """The one sentence of the page `pattern` matches. Refused when none or several do: the page's wording changed."""
    found = [hit for hit in map(pattern.match, said) if hit]
    if len(found) != 1:
        raise ValueError(f"{PAGE} gives {len(found)} sentences on {what}, not one: its wording changed")
    return found[0]


def lifetimes(page: str) -> dict:
    """The period a token lasts when its request gives no duration, the shortest and longest a request can give it,
    and the sentences saying so."""
    said = sentences(page)
    default = one(DEFAULT_RE, said, "the period a token lasts by default")
    bounds = one(LIFETIMES_RE, said, "the lifetimes a token can be given")
    return {"default": default.group("period"), "shortest": bounds.group("shortest"),
            "longest": bounds.group("longest"), "sentences": [default.group(0), bounds.group(0)]}


def build(page: str) -> dict:
    return {"_source": {"page": PAGE,
                        "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
                        "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
                        "note": "The period an authorization token lasts when its request gives no duration, and the "
                                "shortest and longest a request can give it, with the sentences saying so, copied as "
                                "written."},
            "lifetimes": lifetimes(page)}


def stale(vendored: dict, page: str) -> bool:
    return vendored.get("lifetimes") != build(page)["lifetimes"]


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true")
    args = parser.parse_args(argv)
    try:
        page = fetch(PAGE)
        built = build(page)
    except (OSError, ValueError) as error:
        print(f"error: {error}", file=sys.stderr)
        return 2
    if args.verify:
        if stale(json.loads(OUTPUT.read_text(encoding="utf-8")), page):
            print(f"error: {OUTPUT} differs from the CodeArtifact user guide", file=sys.stderr)
            return 1
    else:
        OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    return 0


if __name__ == "__main__":
    sys.exit(main())
