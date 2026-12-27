#!/usr/bin/env python3
"""Regenerate src/main/resources/aws/aps-prometheus-apis.json, the Prometheus-compatible APIs of Amazon Managed Service
for Prometheus, from the AMP user guide's table of contents and the page of each API it lists.

The APIs are not in botocore: AMP serves them on a workspace's prometheusEndpoint, and the user guide documents each
on a page of its own. Its table of contents lists every page of the guide:

    https://docs.aws.amazon.com/prometheus/latest/userguide/toc-contents.json

and a page documenting an API gives the methods it is served on, and most the URIs:

    Valid HTTP verbs:  GET, POST
    Valid URIs:        /workspaces/workspaceId/api/v1/query  This URI evaluates an instant query ...
                       /workspaces/workspaceId/api/v1/query_range  This URI evaluates an instant query ...

Every page the table of contents lists is read, and each giving its HTTP verbs is an API, named as the table lists
it: the sixteen the "Prometheus-compatible APIs" page lists under its Topics, and PreviewAnomalyDetector, which the
guide documents with anomaly detection. A page titled other than that name, or that name followed by "API", is
refused, as is an API the Topics list that the table of contents does not list by the same name:

    https://docs.aws.amazon.com/prometheus/latest/userguide/AMP-APIReference-Prometheus-Compatible-Apis.html

A URI's placeholders are marked up as replaceable text and are copied as {name}. ListAlerts' page alone writes the
workspace id as plain text, which reads as the same placeholder. A URI the page restricts ("This URI supports only GET
requests.") is copied with those methods; any other wording about methods next to a URI is refused. A page giving no
URI gives its route by its sample request, on each of its verbs: PreviewAnomalyDetector's

    POST /workspaces/workspace-id/anomalydetectors/preview

whose workspace is marked up as the user's input, copied as {workspaceId} as every other page names it. A sample
request of a method the page does not list, or giving any other input, is refused. So a reworded page fails rather than
widening or dropping a route. Nothing in the output is written by hand.

Every page the table of contents lists is read, so a new API is picked up by the next run. The pages are live rather
than a pinned dependency, so `--check` is offline and reads the vendored file's shape, and `--verify` reads the pages
again.

Run from anywhere in the repo:
    python3 tools/aws/regen_aps_prometheus_apis.py           # rewrite the vendored file (online)
    python3 tools/aws/regen_aps_prometheus_apis.py --check   # offline: the vendored file is well formed
    python3 tools/aws/regen_aps_prometheus_apis.py --verify  # online: the file still says what the pages do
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

REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "src/main/resources/aws/aps-prometheus-apis.json"
GUIDE = "https://docs.aws.amazon.com/prometheus/latest/userguide/"
INDEX_PAGE = GUIDE + "AMP-APIReference-Prometheus-Compatible-Apis.html"
CONTENTS_PAGE = GUIDE + "toc-contents.json"
FETCH_TIMEOUT_SECONDS = 60

API_NAME_RE = re.compile(r"^[A-Z][A-Za-z0-9]+$")
API_LINK_RE = re.compile(r'<a href="\./(?P<page>AMP-APIReference-[A-Za-z0-9-]+\.html)">(?P<name>[^<]+)</a>')
PAGE_RE = re.compile(r"^" + re.escape(GUIDE) + r"[A-Za-z0-9_.-]+\.html$")
# A page the table of contents links, relative to the guide.
CONTENTS_HREF_RE = re.compile(r"^[A-Za-z0-9_.-]+\.html$")
# A path as the file gives it: under a workspace, a literal or a {placeholder} to a segment.
PATH_RE = re.compile(r"^/workspaces/\{workspaceId\}(?:/(?:[A-Za-z0-9_.-]+|\{[A-Za-z][A-Za-z0-9-]*\}))+$")
VERBS_TERM_RE = re.compile(r"^Valid HTTP verbs?:?$")
URIS_TERM_RE = re.compile(r"^Valid URIs?:?$")
# The term marking a page as an API's, as `terms` reads it.
VERBS_RE = re.compile(r'<dt><span class="term">\s*Valid HTTP verbs?:?\s*</span></dt>')
# A method as the pages write one, an uppercase token.
METHOD_RE = re.compile(r"^[A-Z]+$")
ONE_METHOD_RE = re.compile(r'^<code class="code">(?P<method>[A-Z]+)</code>$')
REPLACEABLE_RE = re.compile(r'<code class="replaceable">(?P<name>[^<]+)</code>')
# A URI paragraph: the URI, one code span holding replaceable spans, then what the page says of it.
URI_PARAGRAPH_RE = re.compile(r'^<code class="code">(?P<uri>(?:[^<]|<code class="replaceable">[^<]+</code>)+)</code>'
                              r'(?P<note>.*)$', re.S)
USER_INPUT_RE = re.compile(r'<code class="userinput">(?P<value>[^<]+)</code>')
SAMPLE_RE = re.compile(r'<p>\s*<b>Sample request</b>\s*</p>\s*<pre class="programlisting">(?P<code>.*?)</pre>', re.S)
REQUEST_LINE_RE = re.compile(r"^(?P<method>[A-Z]+) (?P<path>/[^\s?]*)(?:\?\S*)?(?: HTTP/1\.1)?$")
# The sample request's workspace, the one input it gives, as read: its first path segment after /workspaces.
SAMPLE_WORKSPACE_RE = re.compile(r"^/workspaces/\{input\}(?=/)")
ONLY_RE = re.compile(r"^This URI supports only (?P<methods>[A-Z]+(?:(?:, | and | or )[A-Z]+)*) requests?\.$")


def text(fragment: str) -> str:
    """A fragment of a page as text, spaces collapsed."""
    return re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", " ", fragment))).strip()


def inline_text(markup: str) -> str:
    """The markup's text, its tags taken off where they stand and its runs of white space made one space."""
    return re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", "", markup))).strip()


def body(page: str, url: str) -> str:
    """The page's main column, without its footer."""
    if '<div id="main-col-body">' not in page:
        raise ValueError(f"{url} has no main column: its layout changed")
    return page.split('<div id="main-col-body">', 1)[1].split('<div id="main-col-footer"', 1)[0]


def read_index(page: str) -> list[tuple[str, str]]:
    """Each API the index page lists under its Topics, as its name and its page's URL, in the order listed."""
    topics = re.search(r'<div class="highlights">(?P<list>.*?)</div>', body(page, INDEX_PAGE), re.S)
    if topics is None:
        raise ValueError(f"{INDEX_PAGE} has no Topics list: its layout changed")
    items = re.findall(r"<li>(.*?)</li>", topics.group("list"), re.S)
    listed = []
    for item in items:
        link = API_LINK_RE.search(item)
        name = text(link.group("name")) if link else None
        if name is None or not API_NAME_RE.match(name):
            raise ValueError(f"{INDEX_PAGE} lists '{text(item)}' under its Topics, which is not an API's page: its "
                             f"layout changed")
        listed.append((name, GUIDE + link.group("page")))
    if not listed:
        raise ValueError(f"{INDEX_PAGE} lists no API: its layout changed")
    names = [name for name, _ in listed]
    if len(set(names)) != len(names):
        raise ValueError(f"{INDEX_PAGE} lists an API twice: its layout changed")
    return listed


def read_contents(contents: str) -> list[tuple[str, str]]:
    """Each page the table of contents lists, as its title there and its URL, in the order listed. A link to another
    site is no page of the guide."""
    try:
        entries = json.loads(contents)["contents"]
    except (ValueError, KeyError, TypeError) as e:
        raise ValueError(f"{CONTENTS_PAGE} is no table of contents: its layout changed ({e})") from e
    listed: list[tuple[str, str]] = []

    def walk(entry) -> None:
        if not isinstance(entry, dict) or not isinstance(entry.get("contents", []), list):
            raise ValueError(f"{CONTENTS_PAGE} lists '{entry}', which is not an entry: its layout changed")
        href = entry.get("href")
        if isinstance(href, str) and "://" not in href:
            if not CONTENTS_HREF_RE.match(href) or not isinstance(entry.get("title"), str):
                raise ValueError(f"{CONTENTS_PAGE} lists '{href}', which is not a page of the guide with its title: "
                                 f"its layout changed")
            if all(url != GUIDE + href for _, url in listed):
                listed.append((text(entry["title"]), GUIDE + href))
        for child in entry.get("contents", []):
            walk(child)

    for entry in entries if isinstance(entries, list) else [entries]:
        walk(entry)
    if not listed:
        raise ValueError(f"{CONTENTS_PAGE} lists no page: its layout changed")
    return listed


def is_api(page: str, url: str) -> bool:
    """Whether the page documents an API: gives the HTTP verbs it is served on."""
    return VERBS_RE.search(body(page, url)) is not None


def terms(markup: str, url: str) -> dict[str, str]:
    """Each term of the page's definition lists with the markup of its definition."""
    found = {}
    for term, definition in re.findall(r'<dt><span class="term">(.*?)</span></dt>\s*<dd>(.*?)</dd>', markup, re.S):
        name = text(term)
        if name in found:
            raise ValueError(f"{url} defines {name} twice: its layout changed")
        found[name] = definition
    return found


def one(defined: dict[str, str], term_re: re.Pattern, what: str, url: str) -> str:
    matching = [definition for term, definition in defined.items() if term_re.match(term)]
    if len(matching) != 1:
        raise ValueError(f"{url} does not give its {what} once: its layout changed")
    return matching[0]


def read_methods(definition: str, url: str) -> list[str]:
    """The methods a page's verbs paragraph lists, as code separated by commas."""
    paragraphs = re.findall(r"<p>(.*?)</p>", definition, re.S)
    cells = [cell.strip() for cell in paragraphs[0].split(",")] if len(paragraphs) == 1 else []
    methods = [found.group("method") for cell in cells for found in [ONE_METHOD_RE.match(cell)] if found]
    if not methods or len(methods) != len(cells) or len(set(methods)) != len(methods):
        raise ValueError(f"{url} gives '{text(definition)}' as its HTTP verbs, which are not methods: its layout "
                         f"changed")
    return methods


def read_uri(paragraph: str, methods: list[str], url: str) -> tuple[str, list[str]]:
    """A URI paragraph's path, its placeholders as {name}, and the methods it is served on."""
    found = URI_PARAGRAPH_RE.match(paragraph.strip())
    if found is None:
        raise ValueError(f"{url} gives '{text(paragraph)}' as a URI, which does not start with one: its layout changed")
    path = html.unescape(REPLACEABLE_RE.sub(lambda name: "{" + name.group("name") + "}", found.group("uri")))
    # ListAlerts' page writes the workspace id as plain text; every other page marks it up as replaceable.
    path = re.sub(r"^/workspaces/workspaceId(?=/)", "/workspaces/{workspaceId}", path)
    if not PATH_RE.match(path):
        raise ValueError(f"{url} gives {path} as a URI, which is not a path under a workspace: its layout changed")
    note = text(found.group("note"))
    only = ONLY_RE.match(note)
    if only:
        restricted = re.split(r", | and | or ", only.group("methods"))
        if not set(restricted) <= set(methods):
            raise ValueError(f"{url} restricts {path} to {restricted}, which the page does not list among its verbs "
                             f"{methods}: its layout changed")
        return path, [method for method in methods if method in restricted]
    if re.search(r"\b(?:" + "|".join(methods) + r")\b", note):
        raise ValueError(f"{url} says '{note}' of {path}, which names a method in a way this script does not read: "
                         f"its layout changed")
    return path, list(methods)


def read_sample(markup: str, methods: list[str], url: str) -> str:
    """The path of the page's one sample request, its workspace, the one input it gives, as {workspaceId}."""
    samples = SAMPLE_RE.findall(markup)
    if len(samples) != 1:
        raise ValueError(f"{url} gives no URI and not one sample request: its layout changed")
    inputs = USER_INPUT_RE.findall(samples[0])
    code = html.unescape(re.sub(r"<[^>]+>", "", USER_INPUT_RE.sub("{input}", samples[0])))
    line = next((line.strip() for line in code.splitlines() if line.strip()), "")
    request = REQUEST_LINE_RE.match(line)
    if request is None or request.group("method") not in methods:
        raise ValueError(f"{url} gives '{line}' as its sample request, which is no request of the methods it lists "
                         f"{methods}: its layout changed")
    path = SAMPLE_WORKSPACE_RE.sub("/workspaces/{workspaceId}", request.group("path"))
    if len(inputs) != 1 or "{input}" in path or not PATH_RE.match(path):
        raise ValueError(f"{url} gives {request.group('path')} as its sample request's path, with the input "
                         f"{inputs}, which is no path under the workspace it names: its layout changed")
    return path


def read_api(name: str, url: str, page: str) -> dict:
    """An API's routes, a method and path to a route, from its page: each URI it gives, or, giving none, its sample
    request's path, on each of its verbs."""
    markup = body(page, url)
    title = re.search(r'<h1 class="topictitle"[^>]*>(.*?)</h1>', markup, re.S)
    if title is None or text(title.group(1)) not in (name, name + " API"):
        raise ValueError(f"{url} is titled '{text(title.group(1)) if title else ''}', not {name} as the table of "
                         f"contents lists it: its layout changed")
    defined = terms(markup, url)
    methods = read_methods(one(defined, VERBS_TERM_RE, "HTTP verbs", url), url)
    if not any(URIS_TERM_RE.match(term) for term in defined):
        return {"name": name, "page": url,
                "routes": [{"method": method, "path": read_sample(markup, methods, url)} for method in methods]}
    paragraphs = re.findall(r"<p>(.*?)</p>", one(defined, URIS_TERM_RE, "URIs", url), re.S)
    if not paragraphs:
        raise ValueError(f"{url} lists no URI: its layout changed")
    routes = []
    for paragraph in paragraphs:
        path, served = read_uri(paragraph, methods, url)
        routes.extend({"method": method, "path": path} for method in served)
    return {"name": name, "page": url, "routes": routes}


def build(contents: str, index: str, pages: dict[str, str]) -> dict:
    apis = []
    for name, url in read_contents(contents):
        if is_api(pages[url], url):
            if not API_NAME_RE.match(name):
                raise ValueError(f"{CONTENTS_PAGE} lists the API page {url} as '{name}', which is not an API's name: "
                                 f"its layout changed")
            apis.append(read_api(name, url, pages[url]))
    found = {api["page"]: api["name"] for api in apis}
    for name, url in read_index(index):
        if found.get(url) != name:
            raise ValueError(f"{INDEX_PAGE} lists {name}, which the table of contents does not list as an API by that "
                             f"name: its layout changed")
    names = [api["name"] for api in apis]
    if len(set(names)) != len(names):
        raise ValueError(f"{CONTENTS_PAGE} lists an API twice: its layout changed")
    problems = duplicate_routes(apis)
    if problems:
        raise ValueError(f"the AMP user guide's APIs share a route: {problems[0]}")
    return {
        "_source": {
            "page": CONTENTS_PAGE,
            "generator": "tools/aws/regen_aps_prometheus_apis.py",
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each API the user guide's table of contents lists a page for, a page giving its HTTP verbs, in "
                    "its order, with the page and its routes: each URI the page gives, its placeholders as {name}, "
                    "or, giving none, its sample request's path, with each method the page serves it on, copied as "
                    "the pages give them.",
        },
        "apis": apis,
    }


def duplicate_routes(apis: list) -> list[str]:
    seen: dict[tuple[str, str], str] = {}
    problems = []
    for api in apis:
        for route in api.get("routes", []) if isinstance(api, dict) else []:
            if not isinstance(route, dict):
                continue
            key = (route.get("method"), route.get("path"))
            if key in seen:
                problems.append(f"{key[0]} {key[1]} is a route of both {seen[key]} and {api.get('name')}")
            seen[key] = api.get("name")
    return problems


def check(vendored: dict) -> list[str]:
    """What is wrong with the vendored file's shape, offline."""
    apis = vendored.get("apis")
    if not isinstance(apis, list) or not apis:
        return ["the file lists no API"]
    problems = []
    for api in apis:
        if not isinstance(api, dict) or set(api) != {"name", "page", "routes"} \
                or not isinstance(api["name"], str) or not API_NAME_RE.match(api["name"]) \
                or not isinstance(api["page"], str) or not PAGE_RE.match(api["page"]) \
                or not isinstance(api["routes"], list) or not api["routes"] \
                or not all(isinstance(route, dict) and set(route) == {"method", "path"}
                           and isinstance(route["method"], str) and METHOD_RE.match(route["method"])
                           and isinstance(route["path"], str) and PATH_RE.match(route["path"])
                           for route in api["routes"]):
            name = api.get("name") if isinstance(api, dict) else api
            problems.append(f"{name} is not an API with its page and its routes")
    names = [api.get("name") for api in apis if isinstance(api, dict)]
    if len(set(names)) != len(names):
        problems.append("the file lists an API twice")
    return problems + duplicate_routes(apis)


def stale(vendored: dict, contents: str, index: str, pages: dict[str, str]) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    built = build(contents, index, pages)
    return any(vendored.get(key) != built[key] for key in built if key != "_source")


def render(document: dict) -> str:
    """The file as JSON, an API to a line so a page change reads as the API it changed."""
    source = json.dumps(document["_source"], indent=2).replace("\n", "\n  ")
    lines = ["{", f'  "_source": {source},', '  "apis": [']
    apis = document["apis"]
    lines.extend(f"    {json.dumps(api)}{',' if a + 1 < len(apis) else ''}" for a, api in enumerate(apis))
    lines.extend(["  ]", "}"])
    return "\n".join(lines) + "\n"


def fetch_url(url: str) -> str:
    request = urllib.request.Request(url, headers={"User-Agent": "floci-tools"})
    with urllib.request.urlopen(request, timeout=FETCH_TIMEOUT_SECONDS) as response:
        return response.read().decode("utf-8")


def fetch_all(fetch) -> tuple[str, str, dict[str, str]]:
    """The table of contents, the Prometheus-compatible APIs' index page, and every page the table lists."""
    contents = fetch(CONTENTS_PAGE)
    return contents, fetch(INDEX_PAGE), {url: fetch(url) for _, url in read_contents(contents)}


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--check", action="store_true", help="offline: the vendored file is well formed")
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the pages")
    parser.add_argument("--output", type=Path, default=OUTPUT, help=argparse.SUPPRESS)
    args = parser.parse_args(argv)
    try:
        if args.check:
            vendored = json.loads(args.output.read_text(encoding="utf-8"))
            problems = check(vendored)
            for problem in problems:
                print(f"error: {problem}", file=sys.stderr)
            if problems:
                return 1
            print(f"{args.output.name}: {len(vendored['apis'])} APIs are well formed")
            return 0
        contents, index, pages = fetch_all(fetch)
        if args.verify:
            vendored = json.loads(args.output.read_text(encoding="utf-8"))
            if stale(vendored, contents, index, pages):
                print(f"error: {args.output.name} no longer says what the AMP user guide does: run "
                      f"make aps-prometheus-apis-sync", file=sys.stderr)
                return 1
            print(f"{args.output.name} matches the AMP user guide")
            return 0
        built = build(contents, index, pages)
    except OSError as e:
        print(f"error: could not read a source ({e})", file=sys.stderr)
        return 2
    except ValueError as e:
        print(f"error: {e}", file=sys.stderr)
        return 1
    args.output.write_text(render(built), encoding="utf-8")
    shown = args.output.relative_to(REPO_ROOT) if args.output.is_relative_to(REPO_ROOT) else args.output
    routes = sum(len(api["routes"]) for api in built["apis"])
    print(f"wrote {shown} ({len(built['apis'])} APIs, {routes} routes) from {CONTENTS_PAGE} and the pages it lists")
    return 0


if __name__ == "__main__":
    sys.exit(main())
