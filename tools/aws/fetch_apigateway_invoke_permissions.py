#!/usr/bin/env python3
"""Vendor what Amazon API Gateway's developer guide says calling an API under IAM authorization needs into
tools/aws/sources/apigateway-invoke-permissions.json, a source of the authorized-actions table.

Calling a deployed API is no operation of botocore's: API Gateway serves it on each API's own endpoint, and the Service
Reference lists the execute-api actions as permissions only. Four pages of the developer guide say what a call is
checked for, in passages this script copies as they stand:

- "Control access to a REST API with IAM permissions", its permissions model for invoking an API: the paragraph saying
  a caller needs IAM policies to invoke a method whose authorizationType asks for the user's credentials, and the
  paragraph naming the actions such a policy's Action element holds:

      To allow an API caller to invoke the API or refresh its caching, you must create IAM policies that permit a
      specified API caller to invoke the API method for which user authentication is enabled. The API developer sets
      the method's authorizationType property to AWS_IAM to require that the caller submit the user's credentials to
      be authenticated.

      These actions include execute-api:Invoke or execute-api:InvalidateCache, where execute-api designates the
      underlying API execution component of API Gateway.
      https://docs.aws.amazon.com/apigateway/latest/developerguide/permissions.html

- "Control access for invoking an API", its action format: what each of those actions is used for:

      Invoke, used to invoke an API upon a client request.
      InvalidateCache, used to invalidate API cache upon a client request.
      https://docs.aws.amazon.com/apigateway/latest/developerguide/api-gateway-control-access-using-iam-policies-to-invoke-api.html

- "Control access to HTTP APIs with IAM authorization": that a route under IAM authorization is invoked only for a
  client with the namespace's permission, and that an HTTP API takes no resource policy:

      API Gateway invokes your API route only if the client has execute-api permission for the route.
      Resource policies aren't currently supported for HTTP APIs.
      https://docs.aws.amazon.com/apigateway/latest/developerguide/http-api-access-control-iam.html

- "Control access to WebSocket APIs with IAM authorization": that it is similar to a REST API's, and each exception it
  lists: the actions, the ARN format of a route, which its placeholders keep, and that of the @connections API, with
  its note that a request under IAM authorization is signed:

      IAM authorization in WebSocket APIs is similar to that for REST APIs, with the following exceptions:
      The execute-api action supports ManageConnections in addition to existing actions (Invoke, InvalidateCache).
      WebSocket routes use a different ARN format: arn:aws:execute-api:region:account-id:api-id/stage-name/route-key
      https://docs.aws.amazon.com/apigateway/latest/developerguide/apigateway-websocket-control-access-iam.html

A section, a sentence or a list whose layout changed is refused rather than read short, so a refresh never drops a
check. Nothing in the output is written by hand: tools/aws/regen_iam_authorized_actions.py reads it against the
Service Reference's actions (`executeApiInvocation`).

Run from anywhere in the repo:
    python3 tools/aws/fetch_apigateway_invoke_permissions.py           # rewrite the vendored file
    python3 tools/aws/fetch_apigateway_invoke_permissions.py --verify  # online: the file still says it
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

GUIDE = "https://docs.aws.amazon.com/apigateway/latest/developerguide/"
REST_PAGE = GUIDE + "permissions.html"
FORMAT_PAGE = GUIDE + "api-gateway-control-access-using-iam-policies-to-invoke-api.html"
HTTP_PAGE = GUIDE + "http-api-access-control-iam.html"
WEBSOCKET_PAGE = GUIDE + "apigateway-websocket-control-access-iam.html"
PAGES = (REST_PAGE, FORMAT_PAGE, HTTP_PAGE, WEBSOCKET_PAGE)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/apigateway-invoke-permissions.json"
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))

# The REST page's section on invoking an API, up to the next section.
REST_SECTION_RE = re.compile(r'<h2 id="api-gateway-control-access-iam-permissions-model-for-calling-api">.*?</h2>'
                             r'(?P<body>.*?)(?=<h2 |\Z)', re.S)
# The paragraph saying what invoking a method under user authentication needs, with the verb it gives the call and
# the authorization type that asks for the user's credentials.
AUTHENTICATED_RE = re.compile(r"you must create IAM policies that permit a specified API caller to (?P<verb>[a-z]+) "
                              r"the API method for which user authentication is enabled\. The API developer sets the "
                              r"method's authorizationType property to (?P<type>[A-Z_]+) to require that the caller "
                              r"submit the user's credentials to be authenticated\.")
# The paragraph naming the actions a policy's Action element holds, up to the clause after the list, so a list in
# another form is no match rather than read short.
ACTIONS_RE = re.compile(r"These actions include (?P<actions>[a-z0-9-]+:[A-Za-z]+(?: or [a-z0-9-]+:[A-Za-z]+)*), "
                        r"where ")
# The format page's list of actions, up to the next section.
FORMAT_SECTION_RE = re.compile(r'<h3 id="api-gateway-iam-policy-action-format-for-executing-api">.*?</h3>'
                               r'(?P<body>.*?)(?=<h3 |<h2 |\Z)', re.S)
LIST_RE = re.compile(r'<ul class="itemizedlist">(?P<items>.*?)</ul>', re.S)
# Every item of the list, whatever its tag's attributes, so an item whose markup changed is refused, never skipped.
LIST_ITEM_RE = re.compile(r"<li\b[^>]*>(?P<item>.*?)</li>", re.S)
FORMAT_ITEM_RE = re.compile(r"^\s*<p>\s*<b>(?P<action>[A-Za-z]+|\*)</b>, (?P<use>.*?)</p>\s*$", re.S)
# The HTTP page's sentence naming the permission a route under IAM authorization needs, and its note on policies.
ROUTE_RE = re.compile(r"API Gateway invokes your API route only if the client has (?P<namespace>[a-z0-9-]+) "
                      r"permission for the route\.")
NO_POLICY_RE = re.compile(r"Resource policies aren't currently supported for HTTP APIs\.")
# The WebSocket page's opening, naming the kind of API whose IAM authorization a WebSocket API's is like, before the
# list of exceptions.
SIMILAR_RE = re.compile(r"IAM authorization in WebSocket APIs is similar to that for (?P<like>[A-Za-z]+ APIs), with the "
                        r"following exceptions:")
# The exception naming the actions: the one the namespace adds and its existing ones, in a list of the form given, so
# a list in another form is no match rather than read short.
WEBSOCKET_ACTIONS_RE = re.compile(r"The (?P<namespace>[a-z0-9-]+) action supports (?P<added>[A-Za-z]+) in addition to "
                                  r"existing actions \((?P<existing>[A-Za-z]+(?:, [A-Za-z]+)*)\)\. (?P=added) controls "
                                  r"access to the @connections API\.")
# The exceptions giving an ARN format, each before the format it gives.
ROUTE_FORMAT_RE = re.compile(r"WebSocket routes use a different ARN format:")
CONNECTIONS_FORMAT_RE = re.compile(r"The @connections API uses the same ARN format as REST APIs:")
SIGNED_RE = re.compile(r"When you use IAM authorization, you must sign requests with Signature Version 4 \(SigV4\)\.")
PRE_RE = re.compile(r"<pre\b[^>]*>(?P<code>.*?)</pre>", re.S)
REPLACEABLE_RE = re.compile(r'<code class="replaceable">(?P<name>[^<]*)</code>')


def text(fragment: str) -> str:
    """A fragment of a page as text: tags dropped, spaces collapsed, and none left before a stop or inside
    parentheses."""
    plain = re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", " ", fragment))).strip()
    return re.sub(r"\( ", "(", re.sub(r" ([.,)])", r"\1", plain))


def body(page: str) -> str:
    """The page's own content, its navigation left out."""
    match = re.search(r'<div id="main-col-body">(?P<body>.*?)(?:<div class="prev-next"|$)', page, re.S)
    return match.group("body") if match else page


def paragraphs(fragment: str) -> list[str]:
    """Each paragraph of a fragment, as text."""
    return [text(paragraph) for paragraph in re.findall(r"<p>(.*?)</p>", fragment, re.S)]


def one(found: list, what: str, page: str):
    """The one match of `what` on `page`; none or several means the page's wording changed."""
    if len(found) != 1:
        raise ValueError(f"{page} gives {what} {len(found)} times, not once: its wording changed")
    return found[0]


def read_rest(page: str) -> dict:
    """The REST page's paragraph on invoking a method under user authentication, with its verb and authorization type,
    and the paragraph naming the actions a policy holds, with those actions."""
    section = REST_SECTION_RE.search(body(page))
    if section is None:
        raise ValueError(f"{REST_PAGE} has no section on invoking an API: its layout changed")
    said = paragraphs(section.group("body"))
    authenticated = one([(words, match) for words in said if (match := AUTHENTICATED_RE.search(words))],
                        "the paragraph on invoking a method under user authentication", REST_PAGE)
    actions = one([(words, match) for words in said if (match := ACTIONS_RE.search(words))],
                  "the paragraph naming a policy's actions", REST_PAGE)
    return {"page": REST_PAGE, "paragraph": authenticated[0], "verb": authenticated[1].group("verb"),
            "authorizationType": authenticated[1].group("type"), "actionsParagraph": actions[0],
            "actions": actions[1].group("actions").split(" or ")}


def read_format(page: str) -> dict:
    """Each action the format page lists, with what it says the action is used for. An item that does not give its
    action and use as the others do is refused, so a page whose layout changed for one action does not lose it."""
    section = FORMAT_SECTION_RE.search(body(page))
    listed = LIST_RE.search(section.group("body")) if section else None
    if listed is None:
        raise ValueError(f"{FORMAT_PAGE} has no list of the actions' format: its layout changed")
    items = list(LIST_ITEM_RE.finditer(listed.group("items")))
    if len(items) != len(re.findall(r"<li\b", listed.group("items"))):
        raise ValueError(f"{FORMAT_PAGE} lists an action in an item it does not close: its layout changed")
    actions = []
    for item in items:
        read = FORMAT_ITEM_RE.match(item.group("item"))
        if read is None:
            raise ValueError(f"{FORMAT_PAGE} lists an action as {text(item.group('item'))!r}, which gives no action "
                             f"and use: its layout changed")
        actions.append({"action": read.group("action"), "use": text(read.group("use"))})
    if not any(entry["action"] != "*" for entry in actions):
        raise ValueError(f"{FORMAT_PAGE} lists no action: its layout changed")
    return {"page": FORMAT_PAGE, "actions": actions}


def read_http(page: str) -> dict:
    """The HTTP page's sentence naming the permission a route under IAM authorization needs, with its namespace, and
    its note that an HTTP API takes no resource policy."""
    said = paragraphs(body(page))
    route = one([match for words in said if (match := ROUTE_RE.search(words))],
                "the sentence naming a route's permission", HTTP_PAGE)
    policies = one([match for words in said if (match := NO_POLICY_RE.search(words))],
                   "the note on resource policies", HTTP_PAGE)
    return {"page": HTTP_PAGE, "sentence": route.group(0), "namespace": route.group("namespace"),
            "resourcePolicies": policies.group(0)}


def arn_format(item: str) -> str:
    """The one ARN format a list item gives, each placeholder of it in braces as the page marks it replaceable
    ({region}), so the format keeps which of its parts a caller fills."""
    blocks = PRE_RE.findall(item)
    if len(blocks) != 1:
        raise ValueError(f"{WEBSOCKET_PAGE} gives an ARN format in {len(blocks)} blocks, not one: its layout changed")
    marked = REPLACEABLE_RE.sub(lambda found: "{" + found.group("name") + "}", re.sub(r"<!--.*?-->", "", blocks[0],
                                                                                    flags=re.S))
    written = text(marked)
    if not re.fullmatch(r"arn:\S+", written):
        raise ValueError(f"{WEBSOCKET_PAGE} gives the ARN format {written!r}: its layout changed")
    return written


def read_websocket(page: str) -> dict:
    """The WebSocket page's opening, naming the kind of API its IAM authorization is like, each exception it lists (the
    actions, the ARN format of a route and that of the @connections API) and its note on signing. An exception the page
    does not give as one of these is refused, so a new one is never dropped."""
    content = body(page)
    said = paragraphs(content)
    similar = one([(words, match) for words in said if (match := SIMILAR_RE.search(words))],
                  "the opening on IAM authorization", WEBSOCKET_PAGE)
    listed = LIST_RE.search(content)
    if listed is None:
        raise ValueError(f"{WEBSOCKET_PAGE} has no list of exceptions: its layout changed")
    items = list(LIST_ITEM_RE.finditer(listed.group("items")))
    if len(items) != len(re.findall(r"<li\b", listed.group("items"))):
        raise ValueError(f"{WEBSOCKET_PAGE} lists an exception in an item it does not close: its layout changed")
    read: dict = {}
    for item in items:
        words = " ".join(paragraphs(item.group("item")))
        if actions := WEBSOCKET_ACTIONS_RE.fullmatch(words):
            key, value = "actions", {"item": words, "namespace": actions.group("namespace"),
                                     "added": actions.group("added"),
                                     "existing": actions.group("existing").split(", ")}
        elif ROUTE_FORMAT_RE.fullmatch(words):
            key, value = "routeFormat", {"item": words, "format": arn_format(item.group("item"))}
        elif CONNECTIONS_FORMAT_RE.fullmatch(words):
            key, value = "connectionsFormat", {"item": words, "format": arn_format(item.group("item"))}
        else:
            raise ValueError(f"{WEBSOCKET_PAGE} lists the exception {words!r}, which this fetcher does not read: its "
                             f"layout changed")
        if key in read:
            raise ValueError(f"{WEBSOCKET_PAGE} lists the exception {words!r} twice: its layout changed")
        read[key] = value
    for key in ("actions", "routeFormat", "connectionsFormat"):
        if key not in read:
            raise ValueError(f"{WEBSOCKET_PAGE} lists no exception giving {key}: its layout changed")
    signing = one([match for words in said if (match := SIGNED_RE.search(words))], "the note on signing",
                  WEBSOCKET_PAGE)
    return {"page": WEBSOCKET_PAGE, "paragraph": similar[0], "like": similar[1].group("like"), **read,
            "signing": signing.group(0)}


def build(rest_page: str, format_page: str, http_page: str, websocket_page: str) -> dict:
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "What invoking a REST API method under user authentication needs and the actions its policies "
                    "hold, what each such action is used for, what invoking an HTTP API route under IAM "
                    "authorization needs, and how a WebSocket API's IAM authorization differs from a REST API's, "
                    "copied as the guide's pages give them.",
        },
        "rest": read_rest(rest_page),
        "actionFormat": read_format(format_page),
        "http": read_http(http_page),
        "webSocket": read_websocket(websocket_page),
    }


def fetch_url(url: str) -> str:
    request = urllib.request.Request(url, headers={"User-Agent": "floci-tools"})
    with urllib.request.urlopen(request, timeout=60) as response:
        return response.read().decode("utf-8")


def fetch_all(fetch=fetch_url) -> tuple[str, str, str, str]:
    """The REST page, the format page, the HTTP page and the WebSocket page."""
    return fetch(REST_PAGE), fetch(FORMAT_PAGE), fetch(HTTP_PAGE), fetch(WEBSOCKET_PAGE)


def stale(vendored: dict, rest_page: str, format_page: str, http_page: str, websocket_page: str) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    built = build(rest_page, format_page, http_page, websocket_page)
    return any(vendored.get(section) != built[section] for section in ("rest", "actionFormat", "http", "webSocket")) \
        or vendored.get("_source", {}).get("pages") != built["_source"]["pages"]


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the pages")
    args = parser.parse_args(argv)
    try:
        pages = fetch_all(fetch)
    except OSError as e:
        print(f"error: could not read the Amazon API Gateway developer guide ({e})", file=sys.stderr)
        return 2
    if args.verify:
        vendored = json.loads(OUTPUT.read_text(encoding="utf-8"))
        if stale(vendored, *pages):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the Amazon API Gateway developer guide "
                  f"does: run tools/aws/fetch_apigateway_invoke_permissions.py and then make "
                  f"iam-authorized-actions-sync", file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the Amazon API Gateway developer guide")
        return 0
    built = build(*pages)
    OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(built['actionFormat']['actions'])} listed actions)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
