#!/usr/bin/env python3
"""Vendor the routes the Amazon Bedrock user guide gives the Responses API on the bedrock-runtime endpoint, and the
action each stored-response route is authorized as, into tools/aws/sources/bedrock-responses-routes.json, a source of
the REST routes and the request resources IAM reads.

No botocore model has these routes: the guide's page on the Responses API gives them, as a base URL and a list of the
paths it serves:

    Set your base URL to https://bedrock-runtime.region.amazonaws.com/openai/v1.

    GET /openai/v1/responses/{id} – retrieve a stored response.

and says which action each is authorized as, and on what:

    Retrieving, canceling, and deleting a stored response authorize bedrock:GetInvoke, bedrock:CancelInvoke, and
    bedrock:DeleteInvoke respectively, each on the project.

the project of the sentence before it, "your account's default project", the one project the endpoint takes: "Only
the default project is supported. The OpenAI-Project header is accepted only as default or as your own default
project ARN; any other value is rejected."

    https://docs.aws.amazon.com/bedrock/latest/userguide/inference-responses-api.html

This script copies the base URL's endpoint prefix and path, every route of the list with what it does, and the
sentences. It pairs each verb of the authorizing sentence (`retrieving`) with the one route whose list item starts with
the verb it is the -ing form of (`retrieve`), and each with the action the sentence names in the same place. A verb no
route or more than one route starts with, a route outside the base URL's path, as many verbs as actions or not, or a
sentence in other words are refused, so a reworded page fails rather than authorizing a route as another action.
Nothing in the output is written by hand: the route creating a response is copied with the rest and paired with no
action here, as the sentence authorizing it names other resources than a project. The generators read the file
against botocore's bedrock-runtime model, which signs for the credential scope, and the Service Reference's actions.

Run from anywhere in the repo:
    python3 tools/aws/fetch_bedrock_responses_routes.py           # rewrite the vendored file from the page
    python3 tools/aws/fetch_bedrock_responses_routes.py --verify  # online: the file still says what the page does
"""
from __future__ import annotations

import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_bedrock_guardrail_conditions import inline
from fetch_bedrock_reranking_permissions import ITEM_RE, PARAGRAPH_RE, sentences
from fetch_eks_conditions import fetch_url

PAGE = "https://docs.aws.amazon.com/bedrock/latest/userguide/inference-responses-api.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
OUTPUT = REPO_ROOT / "tools/aws/sources/bedrock-responses-routes.json"
# What --verify compares, the file's date aside.
FIELDS = ("endpoint", "routes", "authorized", "project")

BASE_RE = re.compile(r"^Set your base URL to https://(?P<prefix>[a-z][a-z0-9-]*)\.region\.amazonaws\.com"
                     r"(?P<path>(?:/[a-z0-9]+)+)\.$")
ROUTE_RE = re.compile(r"^(?P<method>GET|POST|PUT|PATCH|DELETE) (?P<path>/[A-Za-z0-9_/{}.-]*) – (?P<said>[a-z].*\.)$")
# A list item giving a route of the endpoint in other words: a method and a path under it.
ROUTE_GUARD_RE = re.compile(r"^[A-Z]+ /")
AUTHORIZED_RE = re.compile(r"^(?P<verbs>[A-Z][a-z]+ing(?:, [a-z]+ing)*,? and [a-z]+ing) a stored response authorize "
                           r"(?P<actions>bedrock:[A-Z][A-Za-z]+(?:, bedrock:[A-Z][A-Za-z]+)*,? and "
                           r"bedrock:[A-Z][A-Za-z]+) respectively, each on the (?P<on>[a-z][a-z-]*)\.$")
AUTHORIZED_GUARD_RE = re.compile(r"\bstored response authorizes?\b")
# The sentence before the authorizing one, saying which project it is on.
DEFAULT_RE = re.compile(r"^Creating a response authorizes two resources: .*\band bedrock:InvokeModel on your "
                        r"account's default project\.$")
SUPPORTED = "Only the default project is supported."
HEADER_RE = re.compile(r"^The OpenAI-Project header is accepted only as (?P<id>[a-z][a-z0-9-]*) or as your own "
                       r"default project ARN; any other value is rejected\.$")


def page_sentences(page: str) -> list[str]:
    """Every sentence of the page's paragraphs and list items, in the page's order of each kind."""
    return [sentence for block in PARAGRAPH_RE.findall(page) + ITEM_RE.findall(page)
            for sentence in sentences(inline(block))]


def one(found: list[re.Match], what: str, page: str = PAGE) -> re.Match:
    """The one sentence of `page` matched, which a list item holding a paragraph gives twice."""
    said = {match.group(0) for match in found}
    if len(said) != 1:
        raise ValueError(f"{page} gives {len(said)} {what}, not one: its wording changed")
    return found[0]


def endpoint(said: list[str]) -> dict:
    """The endpoint prefix and the path of the base URL the page gives, with its sentence."""
    match = one([match for sentence in said if (match := BASE_RE.match(sentence))], "base URLs of the endpoint")
    return {"sentence": match.group(0), "endpointPrefix": match.group("prefix"), "path": match.group("path")}


def routes(page: str, base: str) -> list[dict]:
    """Every route the page's list gives, with what it does."""
    found = []
    for item in ITEM_RE.findall(page):
        text = inline(item)
        if ROUTE_GUARD_RE.match(text) is None:
            continue
        match = ROUTE_RE.match(text)
        if match is None or not match.group("path").startswith(base + "/"):
            raise ValueError(f"{PAGE} gives the route '{text}' in a wording this script does not read, or outside "
                             f"{base}")
        found.append({"method": match.group("method"), "path": match.group("path"), "said": match.group("said")})
    if not found:
        raise ValueError(f"{PAGE} lists no route of the endpoint: its layout changed")
    return found


def stem(gerund: str) -> list[str]:
    """The verbs a word ending in -ing is the -ing form of: `retrieving` of retrieve, `canceling` of cancel."""
    root = gerund.lower().removesuffix("ing")
    return [root, root + "e"]


def authorized(said: list[str], listed: list[dict]) -> dict:
    """Each route the authorizing sentence names by its verb, with the action it names in the same place."""
    if not any(DEFAULT_RE.match(sentence) for sentence in said):
        raise ValueError(f"{PAGE} no longer says the project creating a response is authorized on is the account's "
                         f"default one: its wording changed")
    guarded = [sentence for sentence in said if AUTHORIZED_GUARD_RE.search(sentence)]
    match = one([match for sentence in said if (match := AUTHORIZED_RE.match(sentence))],
                "sentences authorizing the stored-response routes")
    if len(set(guarded)) != 1:
        raise ValueError(f"{PAGE} says what a stored-response route is authorized as in a wording this script does "
                         f"not read")
    verbs = re.split(r",? and |, ", match.group("verbs"))
    actions = re.split(r",? and |, ", match.group("actions"))
    if len(verbs) != len(actions):
        raise ValueError(f"{PAGE} names {len(verbs)} routes and {len(actions)} actions authorizing them respectively")
    paired = []
    for verb, action in zip(verbs, actions):
        named = [route for route in listed if route["said"].split(" ", 1)[0] in stem(verb)]
        if len(named) != 1:
            raise ValueError(f"{PAGE} authorizes '{verb}' a stored response as {action}, which {len(named)} of its "
                             f"routes do, not one")
        paired.append({"method": named[0]["method"], "path": named[0]["path"], "action": action})
    return {"sentence": match.group(0), "on": match.group("on"), "routes": paired}


def project(said: list[str]) -> dict:
    """The project the endpoint takes, by the ID its header names it with, with the sentences."""
    if SUPPORTED not in said:
        raise ValueError(f"{PAGE} no longer says only the default project is supported: its wording changed")
    match = one([match for sentence in said if (match := HEADER_RE.match(sentence))],
                "sentences on the project header")
    return {"sentences": [SUPPORTED, match.group(0)], "id": match.group("id")}


def build(fetch) -> dict:
    page = fetch(PAGE)
    said = page_sentences(page)
    found = endpoint(said)
    listed = routes(page, found["path"])
    return {
        "_source": {
            "page": PAGE,
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The endpoint prefix and path of the base URL the user guide's Responses API page gives the "
                    "bedrock-runtime endpoint, every route of its list with what it does, the routes its sentence "
                    "authorizing stored responses names by verb, each with the action it names in the same place and "
                    "the resource type it says they are on, and the ID of the one project the endpoint takes.",
        },
        "endpoint": found,
        "routes": listed,
        "authorized": authorized(said, listed),
        "project": project(said),
    }


def fetch_all(fetch=fetch_url) -> dict[str, str]:
    """The page, by URL."""
    return {PAGE: fetch(PAGE)}


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    """Whether the page now gives something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(pages.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, fetch_all, FIELDS, fetch, build,
                                "the Amazon Bedrock user guide", "documented-routes-sync",
                                lambda built: f"{len(built['routes'])} routes, "
                                              f"{len(built['authorized']['routes'])} authorized")


if __name__ == "__main__":
    sys.exit(main())
