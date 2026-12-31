#!/usr/bin/env python3
"""Vendor which request member carries the Amazon Bedrock condition key naming an inline agent into
tools/aws/sources/bedrock-inline-agent-condition-keys.json, a source of the request condition key table.

AWS's Service Reference gives InvokeInlineAgent the key `bedrock:InlineAgentName` without saying where a request
carries it, and no member of its request is named as the key is. The Service Authorization Reference's table of the
keys Amazon Bedrock defines says what the key holds, and in which operation:

    bedrock:InlineAgentName  Filters access by the Inline Agent Names, this will be used in InvokeInlineAgent API
                             names

    https://docs.aws.amazon.com/service-authorization/latest/reference/list_bedrock.html

and the Agents for Amazon Bedrock Runtime API reference's page on that operation says what it invokes, and gives the
member of its request naming it:

    Invokes an inline Amazon Bedrock agent using the configurations you provide with the request.
    agentName  The name for the agent.

    https://docs.aws.amazon.com/bedrock/latest/APIReference/API_agent-runtime_InvokeInlineAgent.html

A collaborator the request names carries an `agentName` of its own, a member of the collaborator's object rather than
of the request, which the page does not give as the agent's name. This script copies, for each key whose row gives it
as the names of a kind of agent in an operation's requests, where the operation's page says it invokes an agent of
that kind, the path of the one top-level member of its request the page gives as the name for the agent, with the
row, the page's first sentence and the member's sentence, as they stand. A page saying any of it in other words, a
row naming an operation whose page is not `API_PAGE`, or a request with not one such member, is refused. Nothing in
the output is written by hand; regen_request_condition_keys.py reads it in the bedrock-agent-runtime model to read the
key from that member at the request's top level alone.

Run from anywhere in the repo:
    python3 tools/aws/fetch_bedrock_inline_agent_conditions.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_bedrock_inline_agent_conditions.py --verify  # online: the file still says what they do
"""
from __future__ import annotations

import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_bedrock_conditions import words
from fetch_bedrock_guardrail_conditions import first_sentence, inline
from fetch_eks_conditions import fetch_url, key_rows

PAGE = "https://docs.aws.amazon.com/service-authorization/latest/reference/list_bedrock.html"
# The API reference page of the operation the row names, read before the file is built; a row naming another
# operation is refused.
API_PAGE = "https://docs.aws.amazon.com/bedrock/latest/APIReference/API_agent-runtime_InvokeInlineAgent.html"
PAGES = (PAGE, API_PAGE)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/bedrock-inline-agent-condition-keys.json"
# What --verify compares, the file's date aside.
FIELDS = ("keys",)

KEY_RE = re.compile(r"^bedrock:[A-Za-z]+$")
# A row giving the key as the names of a kind of agent, in the operation it names.
ROW_RE = re.compile(r"^Filters access by the (?P<kind>[A-Z][a-z]+(?: [A-Z][a-z]+)*) Names, this will be used in "
                    r"(?P<operation>[A-Z][A-Za-z]+) API names$")
# The page's title, which names its operation, and its first sentence, which says what the operation invokes.
TITLE_RE = re.compile(r'<h1 class="topictitle" id="API_agent-runtime_(?P<operation>[A-Za-z]+)">')
FIRST_RE = re.compile(r"<p>(?P<first>.*?)</p>", re.S)
INVOKES_RE = re.compile(r"^Invokes an? (?P<kind>[a-z]+(?: [a-z]+)*) Amazon Bedrock (?P<thing>[a-z]+)\b")
# Each top-level request member of the page, by the operation and the name it gives, with what it says of it.
MEMBER_RE = re.compile(r'<dt id="bedrock-agent-runtime_(?P<operation>[A-Za-z]+)-request-(?P<name>[A-Za-z]+)">.*?</dt>'
                       r"\s*<dd>(?P<said>.*?)</dd>", re.S)


def build(fetch) -> dict:
    api_page = fetch(API_PAGE)
    title = TITLE_RE.search(api_page)
    first = FIRST_RE.search(api_page, title.end()) if title else None
    invokes = INVOKES_RE.match(inline(first.group("first"))) if first else None
    if invokes is None:
        raise ValueError(f"{API_PAGE} says no kind of agent its operation invokes: its layout changed")
    operation = title.group("operation")
    keys = []
    for key, row in key_rows(fetch(PAGE), KEY_RE, PAGE):
        found = ROW_RE.match(row)
        if found is None:
            continue
        if found.group("operation") != operation:
            raise ValueError(f"{PAGE} gives {key} in {found.group('operation')}, whose page is not {API_PAGE}: point "
                             f"API_PAGE at it")
        kind = f"{invokes.group('kind')} {invokes.group('thing')}"
        if words(found.group("kind")) != kind:
            raise ValueError(f"{PAGE} gives {key} as the names of the {found.group('kind')}, and {API_PAGE} says "
                             f"{operation} invokes an {kind}: their layout changed")
        named = [(match.group("name"), first_sentence(match.group("said"))) for match in MEMBER_RE.finditer(api_page)
                 if match.group("operation") == operation
                 and first_sentence(match.group("said")) == f"The name for the {invokes.group('thing')}."]
        if len(named) != 1:
            raise ValueError(f"{API_PAGE} gives {len(named)} members of {operation}'s request as the name for the "
                             f"{invokes.group('thing')}, not one: its layout changed")
        keys.append({"key": key, "operation": operation, "path": named[0][0], "row": row,
                     "operationSentence": inline(first.group("first")), "memberSentence": named[0][1]})
    if not keys:
        raise ValueError(f"{PAGE} gives no key as the names of a kind of agent in an operation: its layout changed")
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each Bedrock key whose row of the Service Authorization Reference's table of condition keys gives "
                    "it as the names of a kind of agent in an operation, where the API reference's page on that "
                    "operation says it invokes an agent of that kind: the operation and the path of the top-level "
                    "request member the page gives as the name for the agent, with the row, the page's first sentence "
                    "and the member's sentence, each copied as it stands.",
        },
        "keys": sorted(keys, key=lambda entry: entry["key"]),
    }


def stale(vendored: dict, page: str, api_page: str) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside: what
    regen_request_condition_keys.py --verify asks of every condition source."""
    return vendored_sources.stale(vendored, build({PAGE: page, API_PAGE: api_page}.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, PAGES, FIELDS, fetch, build,
                                "the Service Authorization Reference and the Amazon Bedrock API reference",
                                "request-condition-keys-sync", lambda built: f"{len(built['keys'])} keys")


if __name__ == "__main__":
    sys.exit(main())
