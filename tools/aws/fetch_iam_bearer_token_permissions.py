#!/usr/bin/env python3
"""Vendor what the Amazon Bedrock guide says using an API key needs into
tools/aws/sources/iam-bearer-token-permissions.json, a source of the IAM tables.

An Amazon Bedrock API key is a bearer token: a client sends it in the Authorization header in place of a SigV4
signature, and Bedrock authenticates the caller from it. Using one is no operation of botocore's, and the Service
Reference lists its action as a permission only, with a condition key and no resource type. The guide's page on
controlling API keys says what a call made with one is checked for, in places this script copies as they stand:

- The sentence pairing each action that controls the use of a key with its condition key:

      Use bedrock:bearerTokenType with bedrock:CallWithBearerToken and bedrock-mantle:bearerTokenType with
      bedrock-mantle:CallWithBearerToken.

- The sentences giving the values that condition key takes, one for each kind of key:

      SHORT_TERM - Specifies short-term Amazon Bedrock API keys in the condition.

      LONG_TERM - Specifies long-term Amazon Bedrock API keys in the condition.

      https://docs.aws.amazon.com/bedrock/latest/userguide/api-keys-permissions.html

A page whose wording changed is refused rather than read short, so a refresh never drops a check. Nothing in the output
is written by hand: tools/aws/regen_iam_authorized_actions.py reads each action against the Service Reference's actions
of its namespace and each condition key against the keys the reference lists for that action.

Run from anywhere in the repo:
    python3 tools/aws/fetch_iam_bearer_token_permissions.py           # rewrite the vendored file
    python3 tools/aws/fetch_iam_bearer_token_permissions.py --verify  # online: the file still says it
"""
from __future__ import annotations

import html
import re
import sys
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources

# Each page that says what using a bearer token of a namespace needs.
PAGES = (
    "https://docs.aws.amazon.com/bedrock/latest/userguide/api-keys-permissions.html",
)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/iam-bearer-token-permissions.json"
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
# What the pages say, the fields a refresh compares; the date it was read on is no change.
FIELDS = ("bearerTokens",)

NAME = r"[a-z0-9-]+:[A-Za-z]+"
# The paragraph pairing each action with its condition key, after the sentence introducing the keys.
PAIRS_INTRO = ("Each action has a corresponding bearerTokenType condition key that you can use with string condition "
               "operators to specify the type of bearer token for which to apply the permission.")
PAIRS_RE = re.compile(rf"Use (?P<pairs>{NAME} with {NAME}(?: and {NAME} with {NAME})*)\.")
PAIR_RE = re.compile(rf"(?P<key>{NAME}) with (?P<action>{NAME})")
# A sentence giving one value of the condition key, for the kind of key it names.
VALUE_RE = re.compile(r"(?P<value>[A-Z][A-Z_]*) – Specifies (?P<term>short-term|long-term) .+ in the condition\.")


def text(fragment: str) -> str:
    """A fragment of the page as text: tags dropped, spaces collapsed and none left before a stop."""
    plain = re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", " ", fragment))).strip()
    return re.sub(r" ([.,])", r"\1", plain)


def paragraphs(page: str) -> list[str]:
    """The page's paragraphs as text."""
    return [text(paragraph) for paragraph in re.findall(r"<p>(.*?)</p>", page, re.S)]


def pairs(page: str, url: str) -> dict:
    """The sentence pairing each action that controls the use of a key with its condition key, with those pairs."""
    found = [match for paragraph in paragraphs(page) if PAIRS_INTRO in paragraph
             for match in PAIRS_RE.finditer(paragraph)]
    if len(found) != 1:
        raise ValueError(f"{url} pairs the actions that control the use of an API key with their condition keys in "
                         f"{len(found)} sentences, not one: its wording changed")
    named = [{"action": match.group("action"), "conditionKey": match.group("key")}
             for match in PAIR_RE.finditer(found[0].group("pairs"))]
    for pair in named:
        if pair["action"].split(":", 1)[0] != pair["conditionKey"].split(":", 1)[0]:
            raise ValueError(f"{url} pairs {pair['action']} with {pair['conditionKey']}, a key of another namespace")
    if len({pair["action"] for pair in named}) != len(named):
        raise ValueError(f"{url} pairs one action with two condition keys: its wording changed")
    return {"sentence": found[0].group(0), "pairs": named}


def values(page: str, url: str) -> list[dict]:
    """The sentences giving the values the condition key takes, each with its value and the kind of key it names, one
    for short-term keys and one for long-term keys."""
    found = [{"sentence": match.group(0), "value": match.group("value"), "term": match.group("term")}
             for paragraph in paragraphs(page) for match in [VALUE_RE.fullmatch(paragraph)] if match]
    if sorted(entry["term"] for entry in found) != ["long-term", "short-term"] \
            or len({entry["value"] for entry in found}) != len(found):
        raise ValueError(f"{url} gives the condition key's values for {[entry['term'] for entry in found]}, not one "
                         f"for short-term keys and one for long-term keys: its wording changed")
    return found


def build(fetch) -> dict:
    entries = []
    for url in PAGES:
        page = fetch(url)
        entries.append({"page": url, **pairs(page, url), "values": values(page, url)})
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "For each page saying what using a bearer token needs, its sentence pairing each action that "
                    "controls the use of a key with its condition key, and its sentences giving the values that "
                    "condition key takes for short-term and long-term keys, copied as they stand.",
        },
        "bearerTokens": entries,
    }


def fetch_url(url: str) -> str:
    request = urllib.request.Request(url, headers={"User-Agent": "floci-tools"})
    with urllib.request.urlopen(request, timeout=60) as response:
        return response.read().decode("utf-8")


def stale(vendored: dict, fetch=fetch_url) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(fetch), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, PAGES, FIELDS, fetch, build,
                                "the Amazon Bedrock guide", "iam-authorized-actions-sync",
                                lambda built: f"{sum(len(entry['pairs']) for entry in built['bearerTokens'])} "
                                              f"actions")


if __name__ == "__main__":
    sys.exit(main())
