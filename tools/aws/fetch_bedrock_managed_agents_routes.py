#!/usr/bin/env python3
"""Vendor the routes the Claude Managed Agents for Amazon Bedrock REST API reference gives, and the action each is
authorized as, into tools/aws/sources/bedrock-managed-agents-routes.json, a source of the REST routes and the request
resources IAM reads.

No botocore model has these routes: the API reference gives them, as a base URL and an operations table of the method
and path of each, relative to it:

    The base URL is https://bedrock.region.amazonaws.com/anthropic/v1.

    Create an agent       POST /agents
    List an agent's versions   GET /agents/{id}/versions

and says how their actions are named and on what they are authorized:

    Each operation is authorized as its own IAM action, named bedrock:VerbAnthropicNoun, such as
    bedrock:CreateAnthropicSession. An operation on a resource is authorized on that resource's ARN. The list operations
    are authorized on the project ARN, and the creates on project-arn/anthropic-type/*.

with the project a request is on in a header: "The Amazon Bedrock project, as a project ID such as default or proj_...,
or a project ARN. Without it, the request goes to the default project."

    https://docs.aws.amazon.com/bedrock/latest/userguide/claude-managed-agents-bedrock-api-reference.html

The default project's ID is the one the user guide's Responses API page accepts for it, which this script reads as
tools/aws/fetch_bedrock_responses_routes.py does: "The OpenAI-Project header is accepted only as default or as your own
default project ARN".

The page names an operation in words ("List an agent's versions"), not as its action, so this script pairs each row
with the one action of the Service Authorization Reference's Bedrock page the naming sentence's word (`Anthropic`)
marks, whose description says what it grants ("Grants permission to list the versions of an Anthropic managed agent"):

    https://docs.aws.amazon.com/service-authorization/latest/reference/list_amazonbedrock.html

A row's route given with its action in a table of the page ("GET /bedrock/encryption_configuration
bedrock:GetAnthropicEncryptionConfiguration") is that action. Each other row is paired in steps, each pairing only a
row one action is left for, until none pairs:

    1. the row's verb is the action's or its description's, and the action's words after `Anthropic` are the last
       words of the row's path, a collection followed by an ID singular, or the row's own words after its verb;
    2. the row's verb is the action's or its description's, and each of the action's words is the path's or the row's;
    3. each of the action's words is the path's or the row's, among the actions left.

A path's words are its segments split at `_`, without its labels, the route's verb or `stream` ending it, or the
`bedrock` segment the page puts Bedrock's own routes under; an action's are its name's after `Anthropic`, without
`WithResponseStream`. A row left unpaired, an action of the word left without a row unless the page names it beside
the table, or a page in other words are refused, so a reworded page fails rather than authorizing a route as another
action.

The tag rows, each giving a route for every type that takes tags, are copied apart, with the sentence naming the shared
tagging actions they use ("The tag operations use the shared actions bedrock:TagResource, bedrock:UntagResource, and
bedrock:ListTagsForResource"). Each is paired with its action by the security page's table of the tag routes, which
gives each request with the types it is made on:

    Or set them later with its tag routes, where <type> is agents, memory_stores, or sessions:

    POST /<type>/{id}/tags with {"tags": {"team": "blue"}}    bedrock:TagResource

    https://docs.aws.amazon.com/bedrock/latest/userguide/claude-managed-agents-bedrock-security.html

A row of several routes the table gives as no request, or as the routes of two, a request of the table no row gives
the routes of, and actions other than the ones the sentence names are refused. Nothing in the output is written by
hand; the generators read it against botocore's bedrock model, which signs for the credential scope, and the Service
Reference's actions and types.

Run from anywhere in the repo:
    python3 tools/aws/fetch_bedrock_managed_agents_routes.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_bedrock_managed_agents_routes.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import fetch_bedrock_responses_routes
import vendored_sources
from fetch_bedrock_guardrail_conditions import inline
from fetch_bedrock_reranking_permissions import CELL_RE, ROW_RE, TABLE_RE
from fetch_bedrock_responses_routes import one, page_sentences
from fetch_eks_conditions import fetch_url
from fetch_required_resource_types import ACTION_RE

PAGE = "https://docs.aws.amazon.com/bedrock/latest/userguide/claude-managed-agents-bedrock-api-reference.html"
REFERENCE = "https://docs.aws.amazon.com/service-authorization/latest/reference/list_amazonbedrock.html"
RESPONSES = fetch_bedrock_responses_routes.PAGE
SECURITY = "https://docs.aws.amazon.com/bedrock/latest/userguide/claude-managed-agents-bedrock-security.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
OUTPUT = REPO_ROOT / "tools/aws/sources/bedrock-managed-agents-routes.json"
# What --verify compares, the file's date aside.
FIELDS = ("endpoint", "naming", "project", "actions", "authorized", "unrouted", "tags")

BASE_RE = re.compile(r"^The base URL is https://(?P<prefix>[a-z][a-z0-9-]*)\.region\.amazonaws\.com"
                     r"(?P<path>(?:/[a-z0-9]+)+)\.$")
SIGNING_RE = re.compile(r"^Sign every request with SigV4, with the signing service name (?P<name>[a-z][a-z0-9-]*) "
                        r"and the endpoint's Region\.$")
NAMING_RE = re.compile(r"^Each operation is authorized as its own IAM action, named (?P<namespace>[a-z][a-z0-9-]*):"
                       r"Verb(?P<word>[A-Z][a-z]+)Noun, such as (?P=namespace):[A-Z][A-Za-z]+\.$")
ON_RE = re.compile(r"^The list operations are authorized on the (?P<lists>[a-z][a-z-]*) ARN, and the creates on "
                   r"(?P=lists)-arn/(?P<word>[a-z]+)-type/(?P<creates>\*)\.$")
OWN = "An operation on a resource is authorized on that resource's ARN."
TAGS_RE = re.compile(r"^The tag operations use the shared actions "
                     r"(?P<actions>[a-z]+:[A-Za-z]+(?:, [a-z]+:[A-Za-z]+)*,? and [a-z]+:[A-Za-z]+), "
                     r"which [a-z]+:\*[A-Za-z]+\* does not grant\.$")
TYPES_RE = re.compile(r"^Or set them later with its tag routes, where <type> is "
                      r"(?P<types>[a-z_]+(?:, [a-z_]+)*,? or [a-z_]+):$")
REQUEST_RE = re.compile(r"^(?P<method>GET|POST|PUT|PATCH|DELETE) (?P<path>/<type>(?:/[A-Za-z0-9_{}]+)+)"
                        r"(?: with \S.*)?$")
HEADER_RE = re.compile(r"^The Amazon Bedrock project, as a project ID such as [a-z]+ or proj_\.\.\., "
                       r"or a project ARN\. Without it, the request goes to the default project\.")
ROUTE_RE = re.compile(r"^(?P<method>GET|POST|PUT|PATCH|DELETE) (?P<path>/[A-Za-z0-9_/{}.-]*)$")
NAMED_RE = re.compile(r"^(?P<action>[a-z][a-z0-9-]*:[A-Z][A-Za-z]+)(?:,? and .+)?$")
DESCRIPTION_RE = re.compile(r"^Grants permission to (?P<verb>[a-z]+) ")
LABEL_RE = re.compile(r"\{[a-z_]+\}")
WORD_RE = re.compile(r"[A-Z][a-z]+")
# The words of a row's name that name nothing: its articles.
ARTICLES = ("a", "an", "the")


def matched(said: list[str], pattern: re.Pattern, what: str) -> re.Match:
    """The one sentence of the page's `said` that `pattern` matches."""
    return one([match for sentence in said if (match := pattern.match(sentence))], what, PAGE)


def tables(page: str, heading: list[str]) -> list[list[list[str]]]:
    """The rows of each of the page's tables whose header row is `heading`, as text, the header row apart."""
    found = []
    for table in TABLE_RE.findall(page):
        rows = [[inline(cell) for cell in CELL_RE.findall(row)] for row in ROW_RE.findall(table)]
        if rows and rows[0] == heading:
            found.append(rows[1:])
    return found


def endpoint(said: list[str]) -> dict:
    """The endpoint prefix and the path of the base URL the page gives, and the name requests are signed with."""
    base = matched(said, BASE_RE, "base URLs of the endpoint")
    signing = matched(said, SIGNING_RE, "signing names")
    return {"sentence": base.group(0), "endpointPrefix": base.group("prefix"), "path": base.group("path"),
            "signing": signing.group(0), "signingName": signing.group("name")}


def naming(said: list[str]) -> dict:
    """The namespace and the word naming the operations' actions, and what an operation on a resource, the lists and
    the creates are authorized on."""
    named = matched(said, NAMING_RE, "sentences naming the operations' actions")
    if OWN not in said:
        raise ValueError(f"{PAGE} no longer says an operation on a resource is authorized on its ARN: its wording "
                         f"changed")
    on = matched(said, ON_RE, "sentences saying what the lists and creates are authorized on")
    if on.group("word") != named.group("word").lower():
        raise ValueError(f"{PAGE} names its actions with '{named.group('word')}' and its created resources' types with "
                         f"'{on.group('word')}'")
    return {"sentence": named.group(0), "namespace": named.group("namespace"), "word": named.group("word"),
            "on": {"sentences": [OWN, on.group(0)], "lists": on.group("lists"), "creates": on.group("creates")}}


def project(page: str, responses: str) -> dict:
    """The header naming the project a request is on, with what the page says of it, and the ID of the default project
    it goes to without one, as the Responses API page accepts it."""
    rows = [row for found in tables(page, ["Header", "Required", "Description"]) for row in found
            if HEADER_RE.match(row[2])]
    if len(rows) != 1:
        raise ValueError(f"{PAGE} gives {len(rows)} headers naming the project, not one: its wording changed")
    default = fetch_bedrock_responses_routes.project(page_sentences(responses))
    return {"header": rows[0][0], "sentence": HEADER_RE.match(rows[0][2]).group(0),
            "default": {"page": RESPONSES, **default}}


def routes(cell: str, base: str) -> list[tuple[str, str]]:
    """Each method and path a cell of the operations table gives, under the base URL's path."""
    found = []
    for route in cell.split(", "):
        match = ROUTE_RE.match(route.strip())
        if match is None:
            raise ValueError(f"{PAGE} gives the route '{route}' in a wording this script does not read")
        found.append((match.group("method"), base + match.group("path")))
    return found


def operations(page: str, base: str) -> list[dict]:
    """Each row of the operations table: its name and the routes it gives."""
    found = tables(page, ["Operation", "Method and path", "Successful response"])
    if len(found) != 1 or not found[0]:
        raise ValueError(f"{PAGE} gives {len(found)} operations tables, not one: its layout changed")
    return [{"name": name, "routes": [{"method": method, "path": path} for method, path in routes(cell, base)]}
            for name, cell, _ in found[0]]


def actions(reference: str, word: str) -> dict[str, str]:
    """The description of each action of the Service Authorization Reference's page whose name holds the word, from
    the first cell of its row after its name."""
    found = {}
    for row in ROW_RE.findall(reference):
        started = ACTION_RE.search(row)
        if started is None or word not in started.group(1):
            continue
        cells = [inline(cell) for cell in CELL_RE.findall(row)]
        if len(cells) < 2 or DESCRIPTION_RE.match(cells[1]) is None:
            raise ValueError(f"{REFERENCE} describes {started.group(1)} in a wording this script does not read")
        found[started.group(1)] = cells[1]
    if not found:
        raise ValueError(f"{REFERENCE} lists no action named with '{word}': its layout changed")
    return dict(sorted(found.items()))


def named_routes(page: str, base: str) -> dict[tuple[str, str], str]:
    """The action each route of a table giving routes with their actions names, first in its cell."""
    found = {}
    for rows in tables(page, ["Operation", "IAM action", "Resource"]):
        for route, action, _ in rows:
            (method, path), = routes(route, base)
            match = NAMED_RE.match(action)
            if match is None:
                raise ValueError(f"{PAGE} gives {route} the action '{action}' in a wording this script does not read")
            found[(method, path)] = match.group("action")
    return found


def single(word: str) -> str:
    """The singular of a collection's word: `memories` of memory, `agents` of agent."""
    return word[:-3] + "y" if word.endswith("ies") else word[:-1] if word.endswith("s") else word


def path_words(path: str, base: str, verb: str) -> list[str]:
    """The words of a path after the base URL's: each segment's, split at `_`, a collection's singular where an ID
    follows it, without its labels, the `bedrock` segment, or a last segment that is the verb or `stream`."""
    segments = path.removeprefix(base).strip("/").split("/")
    words = []
    for at, segment in enumerate(segments):
        if LABEL_RE.fullmatch(segment) or segment == "bedrock":
            continue
        parts = segment.split("_")
        if at + 1 < len(segments) and LABEL_RE.fullmatch(segments[at + 1]):
            parts[-1] = single(parts[-1])
        words += parts
    return words[:-1] if words and words[-1] in (verb, "stream") else words


def name_words(name: str) -> list[str]:
    """The words of a row's name after its verb, without articles or a possessive's `'s`."""
    return [word.lower().removesuffix("'s") for word in name.split()[1:] if word.lower() not in ARTICLES]


def action_words(action: str, word: str) -> tuple[str, list[str]]:
    """An action's verb, before the word, and its words after it, without `WithResponseStream`."""
    verb, noun = action.split(word, 1)
    return verb.lower(), [part.lower() for part in WORD_RE.findall(noun.removesuffix("WithResponseStream"))]


def pair(rows: list[dict], described: dict[str, str], explicit: dict[tuple[str, str], str], base: str,
         word: str, namespace: str) -> list[dict]:
    """Each row's route with the action it is authorized as, and the step that paired it."""
    paired: dict[tuple[str, str], tuple[str, str]] = {}
    left = []
    for row in rows:
        (method, path), = [(route["method"], route["path"]) for route in row["routes"]]
        if (method, path) in explicit:
            paired[(method, path)] = (explicit[(method, path)].split(":", 1)[1], "table")
        else:
            left.append((row["name"], method, path))
    for step in (1, 2, 3):
        changed = True
        while changed:
            changed = False
            for name, method, path in list(left):
                verb = name.split()[0].lower()
                words, own = path_words(path, base, verb), name_words(name)
                taken = {action for action, _ in paired.values()}
                candidates = []
                for action in sorted(set(described) - taken):
                    by, nouns = action_words(action, word)
                    says = verb in (by, DESCRIPTION_RE.match(described[action]).group("verb"))
                    if step == 1 and says and (words[-len(nouns):] == nouns or own == nouns) \
                            or step == 2 and says and all(noun in words + own for noun in nouns) \
                            or step == 3 and all(noun in words + own for noun in nouns):
                        candidates.append(action)
                if len(candidates) == 1:
                    paired[(method, path)] = (candidates[0], f"step {step}")
                    left.remove((name, method, path))
                    changed = True
    if left:
        raise ValueError(f"{PAGE} gives operations no one action of {REFERENCE} is left for: "
                         + ", ".join(f"{name} ({method} {path})" for name, method, path in left))
    return [{"method": method, "path": path, "action": f"{namespace}:{action}", "by": by}
            for (method, path), (action, by) in paired.items()]


def unrouted(said: list[str], described: dict[str, str], paired: list[dict], namespace: str) -> list[dict]:
    """Each action of the word no row is paired with, with the page's sentence naming it beside the table."""
    found = []
    for action in sorted(set(described) - {route["action"].split(":", 1)[1] for route in paired}):
        naming = sorted({sentence for sentence in said if f"{namespace}:{action} " in sentence})
        if len(naming) != 1:
            raise ValueError(f"{REFERENCE} lists {namespace}:{action}, which no row of {PAGE} is paired with and "
                             f"{len(naming)} of its sentences name, not one")
        found.append({"action": f"{namespace}:{action}", "sentence": naming[0]})
    return found


def requests(security: str, base: str) -> tuple[dict, list[dict]]:
    """The sentence of the security page listing the types the tag routes are made on, with those types, and each
    request of its table of the tag routes, with its action and its route under each of those types."""
    typed = one([match for sentence in page_sentences(security) if (match := TYPES_RE.match(sentence))],
                "sentences listing the types of the tag routes", SECURITY)
    kinds = re.split(r",? or |, ", typed.group("types"))
    found = tables(security, ["Request", "IAM action"])
    if len(found) != 1:
        raise ValueError(f"{SECURITY} gives {len(found)} tables of the tag routes' requests, not one")
    given = []
    for request, action in found[0]:
        route = REQUEST_RE.match(request)
        if not route or not re.fullmatch(r"[a-z][a-z0-9-]*:[A-Z][A-Za-z]+", action):
            raise ValueError(f"{SECURITY} gives the tag request {request!r} the action {action!r}, not in the "
                             f"wording this script reads")
        given.append({"request": request, "action": action,
                      "routes": sorted((route.group("method"), base + route.group("path").replace("<type>", kind))
                                       for kind in kinds)})
    return {"page": SECURITY, "sentence": typed.group(0), "types": kinds}, given


def tags(said: list[str], rows: list[dict], security: str, base: str) -> dict:
    """The tag rows, apart, with the sentence naming the shared actions they use: each row giving several routes,
    paired with the action of the one request of the security page's table whose routes they are, each request of
    that table the one of a row, and each action the sentence names the one of a row."""
    match = matched(said, TAGS_RE, "sentences naming the tag operations' actions")
    actions = re.split(r",? and |, ", match.group("actions"))
    typed, given = requests(security, base)
    tagged = []
    for row in rows:
        if len(row["routes"]) < 2:
            continue
        routes = sorted((route["method"], route["path"]) for route in row["routes"])
        paired = [request for request in given if request["routes"] == routes]
        if len(paired) != 1:
            raise ValueError(f"{PAGE} gives the operation '{row['name']}' several routes, the routes of "
                             f"{len(paired)} requests of {SECURITY}'s tag routes, not one")
        tagged.append({"name": row["name"], "action": paired[0]["action"], "request": paired[0]["request"],
                       "routes": row["routes"]})
    unpaired = [request["request"] for request in given if request["request"] not in
                [row["request"] for row in tagged]]
    if unpaired:
        raise ValueError(f"{SECURITY} gives the tag requests {unpaired}, whose routes no row of {PAGE} gives")
    if sorted(row["action"] for row in tagged) != sorted(actions):
        raise ValueError(f"{PAGE} gives tag operations of the actions {[row['action'] for row in tagged]} and names "
                         f"{actions} as the shared actions they use")
    return {"sentence": match.group(0), "actions": actions, "types": typed, "rows": tagged}


def build(fetch) -> dict:
    page, reference, responses, security = fetch(PAGE), fetch(REFERENCE), fetch(RESPONSES), fetch(SECURITY)
    said = page_sentences(page)
    found = endpoint(said)
    named = naming(said)
    rows = operations(page, found["path"])
    described = actions(reference, named["word"])
    paired = pair([row for row in rows if len(row["routes"]) == 1], described, named_routes(page, found["path"]),
                  found["path"], named["word"], named["namespace"])
    return {
        "_source": {
            "page": PAGE,
            "also": [REFERENCE, RESPONSES, SECURITY],
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The endpoint prefix, path and signing name of the base URL the Claude Managed Agents REST API "
                    "reference gives, the sentences naming its operations' actions and what they are authorized on, "
                    "the header naming a request's project and the default project's ID, the description of each "
                    "action the Service Authorization Reference names with the word, each route of the operations "
                    "table with the action it is paired with and the step pairing it, each action no route is paired "
                    "with by the sentence naming it, and the tag rows apart with the shared actions they use, each "
                    "with the action of the request of the security page's table of the tag routes whose routes it "
                    "gives.",
        },
        "endpoint": found,
        "naming": named,
        "project": project(page, responses),
        "actions": described,
        "authorized": {"routes": paired},
        "unrouted": unrouted(said, described, paired, named["namespace"]),
        "tags": tags(said, rows, security, found["path"]),
    }


def fetch_all(fetch=fetch_url) -> dict[str, str]:
    """The pages, by URL."""
    return {url: fetch(url) for url in (PAGE, REFERENCE, RESPONSES, SECURITY)}


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(pages.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, fetch_all, FIELDS, fetch, build,
                                "the Claude Managed Agents API reference", "documented-routes-sync",
                                lambda built: f"{len(built['authorized']['routes'])} routes paired, "
                                              f"{len(built['unrouted'])} actions without one")


if __name__ == "__main__":
    sys.exit(main())
