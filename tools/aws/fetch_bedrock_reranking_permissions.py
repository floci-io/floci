#!/usr/bin/env python3
"""Vendor what the Amazon Bedrock user guide says a request using a reranker model needs beside its own action, and the
member of each Agents for Amazon Bedrock Runtime request naming each model it is checked on, into
tools/aws/sources/bedrock-reranking-permissions.json, a source of the IAM tables.

The guide's page on reranking permissions sums up the permissions each use of a reranker model needs, the user's and
the knowledge base service role's, in a table:

    Use case                                         User permissions needed
    Use reranking independently                      bedrock:Rerank
                                                     bedrock:InvokeModel, optionally scoped to the reranking models
    Use reranking in a Retrieve workflow             bedrock:Retrieve
    Use reranking in a RetrieveAndGenerate workflow  bedrock:RetrieveAndGenerate
                                                     bedrock:Rerank
                                                     bedrock:InvokeModel, optionally scoped to the reranking models
                                                     and to the models to use for generating responses.

    https://docs.aws.amazon.com/bedrock/latest/userguide/rerank-prereq.html

and says, linking the operation's API reference page, which operation a use of reranking on its own is:

    To use Rerank directly with a list of sources, the user role needs permissions to use both the bedrock:Rerank and
    bedrock:InvokeModel actions.

The API reference gives the member naming each of those models in each request, in the member's own sentence: "The ARN
of the reranker model." (Rerank's), "The ARN of the reranker model to use." (a knowledge base's vector search), "The ARN
of the Bedrock reranking model." (its managed search), and "The ARN of the foundation model or inference profile used to
generate a response." (RetrieveAndGenerate's knowledge base).

This script copies each row of the table as it stands, with the operation the use is of, the actions each permission
names and the models it scopes each to, by the page's words ("the reranking models", "the models to use for generating
responses"), for the user and for the service role alike. It then reads the API reference's list of the client's
operations and walks the request of each, from its page through the page of every object a member of it is, and copies
the path of each string member whose sentence names one of those models, with the model and the sentence. A row of
another use case, a permission scoped in other words, a use of reranking on its own naming no operation, a member
naming a reranker model or the model generating the response in another wording, or one that is no string, is refused,
so a reworded page fails rather than leaving a model unchecked or checking another. Nothing in the output is written by
hand, and the generator reads it against the Service Reference's actions and botocore's request shapes.

Run from anywhere in the repo:
    python3 tools/aws/fetch_bedrock_reranking_permissions.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_bedrock_reranking_permissions.py --verify  # online: the file still says what they do
"""
from __future__ import annotations

import re
import sys
from collections.abc import Iterator
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_bedrock_guardrail_conditions import first_sentence, inline
from fetch_eks_conditions import fetch_url

PAGE = "https://docs.aws.amazon.com/bedrock/latest/userguide/rerank-prereq.html"
API = "https://docs.aws.amazon.com/bedrock/latest/APIReference/"
CLIENT = "agent-runtime"
OPERATIONS_PAGE = f"{API}API_Operations_Agents_for_Amazon_Bedrock_Runtime.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
OUTPUT = REPO_ROOT / "tools/aws/sources/bedrock-reranking-permissions.json"
# What --verify compares, the file's date aside.
FIELDS = ("uses", "members")

ACTION = r"bedrock:[A-Z][A-Za-z]+"
TABLE_RE = re.compile(r"<table\b.*?</table>", re.S)
ROW_RE = re.compile(r"<tr>(?P<row>.*?)</tr>", re.S)
CELL_RE = re.compile(r"<t[dh][^>]*>(?P<cell>.*?)</t[dh]>", re.S)
ITEM_RE = re.compile(r"<li\b[^>]*>(?P<item>.*?)</li>", re.S)
PARAGRAPH_RE = re.compile(r"<p>(?P<paragraph>.*?)</p>", re.S)
SENTENCE_RE = re.compile(r"(?<=\.)\s+(?=[A-Z])")
HEADER = ["Use case", "User permissions needed", "Amazon Bedrock Knowledge Bases service role permissions needed"]
# A use of reranking within an operation names the operation; one on its own names none, and the sentence below does.
WORKFLOW_RE = re.compile(r"^Use reranking in a (?P<operation>[A-Z][A-Za-z]+) workflow$")
INDEPENDENT = "Use reranking independently"
DIRECTLY_RE = re.compile(rf"^To use (?P<operation>[A-Z][A-Za-z]+) directly with a list of sources, the user role needs "
                         rf"permissions to use both the (?P<first>{ACTION}) and (?P<second>{ACTION}) actions\.$")
DIRECTLY_LINK_RE = re.compile(r'^To use <a href="(?P<href>[^"]+)">(?P<operation>[A-Z][A-Za-z]+)</a> directly\b')
PERMISSION_RE = re.compile(rf"^(?P<action>{ACTION})(?:, optionally scoped to (?P<scope>.+?))?\.?$")
# The models a permission is scoped to, by the page's words for each, and the words of a member naming one.
SCOPE_RE = re.compile(r"^the reranking models(?P<generating> and to the models to use for generating responses)?$")
RERANKING = "reranking"
GENERATING = "generating"
MODEL_MEMBERS = {
    RERANKING: re.compile(r"^The ARN of the (?:Bedrock )?rerank(?:er|ing) model(?: to use)?\.$"),
    GENERATING: re.compile(r"^The ARN of the foundation model or inference profile used to generate a response\.$"),
}
# A member saying it holds the ARN of a reranker model, or of the model generating a response, in other words.
MODEL_MEMBER_GUARD_RE = re.compile(r"\bARN\b.*\b(?:rerank(?:er|ing) model|used to generate)\b")
MEMBER_RE = re.compile(r'<dt id="bedrock-(?P<owner>[A-Za-z_-]+?)-(?P<name>[A-Za-z0-9]+)">(?P<term>.*?)</dt>\s*'
                       r'<dd>(?P<said>.*?)</dd>', re.S)
OBJECT_RE = re.compile(r'<p>Type: (?P<array>Array of )?<a href="\./(?P<page>API_[A-Za-z_-]+\.html)">[A-Za-z]+</a> '
                       r'objects?</p>')
STRING_RE = re.compile(r"<p>Type: String</p>")


def sentences(text: str) -> list[str]:
    return [sentence.strip() for sentence in SENTENCE_RE.split(text) if sentence.strip()]


def api_page(operation_or_object: str, client: str = CLIENT) -> str:
    return f"{API}API_{client}_{operation_or_object}.html"


def permission(item: str, page: str) -> dict:
    """One permission of a cell, as the page gives it: the action, and the models it is scoped to, where it is."""
    said = inline(item)
    match = PERMISSION_RE.match(said)
    if match is None:
        raise ValueError(f"{page} gives the permission '{said}' in a wording this script does not read")
    found = {"action": match.group("action"), "permission": said}
    if match.group("scope") is not None:
        scope = SCOPE_RE.match(match.group("scope"))
        if scope is None:
            raise ValueError(f"{page} scopes {match.group('action')} to '{match.group('scope')}', which names no "
                             f"models this script reads")
        found["models"] = [RERANKING] + ([GENERATING] if scope.group("generating") else [])
    return found


def permissions(cell: str, page: str) -> list[dict]:
    """The permissions of a cell, one for each item of its list; none for one saying N/A."""
    if inline(cell) == "N/A":
        return []
    items = ITEM_RE.findall(cell)
    if not items:
        raise ValueError(f"{page} gives the permissions '{inline(cell)}' as no list: its layout changed")
    return [permission(item, page) for item in items]


def independent_operation(page: str) -> tuple[str, str, list[str]]:
    """The operation a use of reranking on its own is, as the page's sentence names it and links its API reference
    page, with the sentence and the actions it says the user needs."""
    found = []
    for paragraph in PARAGRAPH_RE.findall(page):
        linked = DIRECTLY_LINK_RE.match(paragraph.strip())
        for sentence in sentences(inline(paragraph)):
            match = DIRECTLY_RE.match(sentence)
            if match is None:
                continue
            if linked is None or linked.group("operation") != match.group("operation") \
                    or linked.group("href") != api_page(match.group("operation")):
                raise ValueError(f"{page} says '{sentence}' without linking that operation's API reference page")
            found.append((match.group("operation"), sentence, [match.group("first"), match.group("second")]))
    if len(found) != 1:
        raise ValueError(f"{page} gives {len(found)} sentences saying which operation uses reranking on its own, "
                         f"not one: its wording changed")
    return found[0]


def uses(page: str) -> list[dict]:
    """Each row of the page's table, with the operation its use of reranking is of."""
    tables = [table for table in TABLE_RE.findall(page)
              if [inline(cell) for cell in CELL_RE.findall((ROW_RE.findall(table) or [""])[0])] == HEADER]
    if len(tables) != 1:
        raise ValueError(f"{PAGE} gives {len(tables)} tables of reranking permissions, not one: its layout changed")
    directly, sentence, said = independent_operation(page)
    found = []
    for row in ROW_RE.findall(tables[0])[1:]:
        cells = CELL_RE.findall(row)
        if len(cells) != 3:
            raise ValueError(f"{PAGE} gives a row of {len(cells)} cells in its table, not 3: its layout changed")
        use_case = inline(cells[0])
        workflow = WORKFLOW_RE.match(use_case)
        if workflow is None and use_case != INDEPENDENT:
            raise ValueError(f"{PAGE} gives the use case '{use_case}', which names no operation this script reads")
        entry = {"useCase": use_case, "operation": workflow.group("operation") if workflow else directly,
                 "user": permissions(cells[1], PAGE), "serviceRole": permissions(cells[2], PAGE)}
        if workflow is None:
            if [each["action"] for each in entry["user"]] != said:
                raise ValueError(f"{PAGE} says '{sentence}', but its table gives the use of reranking on its own "
                                 f"{[each['action'] for each in entry['user']]}")
            entry["sentence"] = sentence
        found.append(entry)
    if not found:
        raise ValueError(f"{PAGE} gives no use of reranking in its table: its layout changed")
    return found


def operations(page: str, client: str = CLIENT, listing: str = OPERATIONS_PAGE) -> list[str]:
    """The operations the API reference's list `listing` gives for the client, each linking its page."""
    found = sorted(set(re.findall(rf'href="\./API_{re.escape(client)}_([A-Z][A-Za-z]+)\.html"', page)))
    if not found:
        raise ValueError(f"{listing} lists no operation of the client: its layout changed")
    return found


def request_members(fetch, client: str, operation: str) -> Iterator[tuple[str, str]]:
    """Each member of the operation's request in the API reference of `client`, walking the page of every object a
    member of its body is, with what the reference says of it: a label of its URI as `/label`, one of its body as the
    path to it, `*` stepping into a list's elements. Each is given before the walk reads what it leads to, so a caller
    refusing one reads no further."""

    def walk(page: str, owner: str, path: list[str], seen: frozenset[str]) -> Iterator[tuple[str, str]]:
        for member in MEMBER_RE.finditer(page):
            label = not path and member.group("owner") == f"{owner}-uri"
            if member.group("owner") != owner and not label:
                continue
            said = member.group("said")
            if label:
                yield "/" + member.group("name"), said
                continue
            where = [*path, member.group("name")]
            yield ".".join(where), said
            nested = OBJECT_RE.search(said)
            if nested is not None and nested.group("page") not in seen:
                child = nested.group("page")[len(f"API_{client}_"):-len(".html")]
                # A list's members are each element's, a step into every one of them as the table's paths write it.
                yield from walk(fetch(API + nested.group("page")), f"Type-{client}_{child}",
                                [*where, "*"] if nested.group("array") else where, seen | {nested.group("page")})

    # The operation's own page names the members of its response too, under another owner, which are not walked.
    yield from walk(fetch(api_page(operation, client)), f"{client}_{operation}-request", [], frozenset())


def model_members(fetch, operation: str) -> list[dict]:
    """The path of each string member of the operation's request whose sentence names a model the page's permissions
    are scoped to, with the model and the sentence."""
    found = []
    for path, said in request_members(fetch, CLIENT, operation):
        sentence = (sentences(first_sentence(said)) or [""])[0]
        named = [model for model, member_re in MODEL_MEMBERS.items() if member_re.match(sentence)]
        if named or MODEL_MEMBER_GUARD_RE.search(sentence):
            if not named or STRING_RE.search(said) is None:
                raise ValueError(f"{api_page(operation)} gives {path} as '{sentence}', in a wording or of a type this "
                                 f"script does not read")
            found.append({"operation": operation, "path": path, "model": named[0], "sentence": sentence})
    return found


def build(fetch) -> dict:
    page = fetch(PAGE)
    members = [member for operation in operations(fetch(OPERATIONS_PAGE))
               for member in model_members(fetch, operation)]
    return {
        "_source": {
            "pages": [PAGE, OPERATIONS_PAGE],
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each row of the reranking permissions page's table, as it stands: the operation the use of "
                    "reranking is of (the one its use case names, or the one the page's sentence on using reranking "
                    "on its own names), and the user's and the knowledge base service role's permissions, each with "
                    "its action and the models the page scopes it to. And the path of each string member of each "
                    "request of the client whose sentence in the API reference names one of those models, with the "
                    "model and the sentence; a step into a list is `*`, into each of its elements.",
        },
        "uses": uses(page),
        "members": sorted(members, key=lambda entry: (entry["operation"], entry["path"])),
    }


class Pages:
    """Each page read once, by URL, in the order first asked for."""

    def __init__(self, fetch):
        self.fetch = fetch
        self.read: dict[str, str] = {}

    def __call__(self, url: str) -> str:
        if url not in self.read:
            self.read[url] = self.fetch(url)
        return self.read[url]


def fetch_all(fetch=fetch_url) -> dict[str, str]:
    """The reranking permissions page, the client's list of operations and every page its requests lead to, by URL."""
    pages = Pages(fetch)
    build(pages)
    return pages.read


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(pages.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, fetch_all, FIELDS, fetch, build,
                                "the Amazon Bedrock user guide and API reference", "iam-authorized-actions-sync",
                                lambda built: f"{len(built['uses'])} uses, {len(built['members'])} members")


if __name__ == "__main__":
    sys.exit(main())
