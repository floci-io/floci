#!/usr/bin/env python3
"""Vendor the action each route of Amazon Managed Service for Prometheus's Prometheus-compatible APIs is authorized as,
and the endpoint they are served on, into tools/aws/sources/aps-prometheus-routes.json, a source of the REST routes and
the request resources IAM reads.

No botocore model has these routes. The AMP user guide documents each API on a page of its own, which
src/main/resources/aws/aps-prometheus-apis.json holds with the routes the page gives (tools/aws/
regen_aps_prometheus_apis.py). The Service Authorization Reference's actions table links each action to the page
documenting it, those of these APIs to the user guide's:

    RemoteWrite   Grants permission to perform a remote write operation to initiate the streaming of metrics to AMP
                  workspace   workspace*

    https://docs.aws.amazon.com/service-authorization/latest/reference/list_amp.html

so each API's routes are authorized as the action whose link is its page, under the service prefix the reference
gives (`authorized`). An API whose page no action links to, and an action whose link is the page of no API, are copied
apart (`unlinked`), the API with its routes and the action with its link: the reference links
aps:DeleteAlertManagerSilence to AMP-APIReference-DeleteAlertManagerSilence.html and aps:PreviewAnomalyDetector to
AMP-APIReference-PreviewAnomalyDetector.html, pages the guide does not have, which AWS answers with the guide's first
page. What those are authorized as is measured where the routes are read (tools/aws/regen_rest_routes.py), not here.

The APIs are served on a workspace's prometheusEndpoint, another endpoint than the one botocore's amp model serves. The
user guide's page on querying with awscurl gives it, and the name requests to it are signed for:

    API requests for Amazon Managed Service for Prometheus must be signed with SigV4.

    export AMP_QUERY_ENDPOINT=https://aps-workspaces.Region.amazonaws.com/workspaces/Workspace-id/api/v1/query
    awscurl -X POST --region Region --service aps "${AMP_QUERY_ENDPOINT}" -d 'query=QUERY' ...

    https://docs.aws.amazon.com/prometheus/latest/userguide/AMP-compatible-APIs.html

This script copies the endpoint prefix and the signing name its examples give, and the base path of the endpoint: what
the URL gives before the route of an API it names (QueryMetrics' /workspaces/{workspaceId}/api/v1/query), the URL's
workspace being its first segment after /workspaces. Examples giving different ones, a URL naming no route of an API, a
page that no longer says the requests are signed, or an action linked to the page of another, are refused, so a
reworded page fails rather than authorizing a route as another action. Nothing in the output is written by hand. The
generators read it against botocore's amp model, which signs for the same name.

Run from anywhere in the repo:
    python3 tools/aws/fetch_aps_prometheus_routes.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_aps_prometheus_routes.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_bedrock_guardrail_conditions import inline
from fetch_bedrock_reranking_permissions import PARAGRAPH_RE, sentences
from fetch_eks_conditions import fetch_url
from fetch_required_resource_types import ACTION_RE, REQUIRED_HEADING, ROW_RE, TABLE_RE, text
from regen_aps_prometheus_apis import GUIDE
from regen_aps_prometheus_apis import OUTPUT as APIS

REFERENCE = "https://docs.aws.amazon.com/service-authorization/latest/reference/list_amp.html"
SIGNING = GUIDE + "AMP-compatible-APIs.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
OUTPUT = REPO_ROOT / "tools/aws/sources/aps-prometheus-routes.json"
# What --verify compares, the file's date aside.
FIELDS = ("endpoint", "links", "authorized", "unlinked")

PREFIX_RE = re.compile(r'service prefix: <code class="code">(?P<prefix>[a-z][a-z0-9-]*)</code>')
# The link of an action's cell, to the page documenting it.
LINK_RE = re.compile(r'<a href="(?P<url>https://[^"#]+)">(?P<name>[A-Za-z0-9]+)</a>')
SIGNED = "API requests for Amazon Managed Service for Prometheus must be signed with SigV4."
EXAMPLE_RE = re.compile(r'<pre class="programlisting">(?P<code>.*?)</pre>', re.S)
# An example's endpoint, its Region an input written Region or <Region>.
ENDPOINT_RE = re.compile(r"\bAMP_QUERY_ENDPOINT=https://(?P<prefix>[a-z][a-z0-9-]*)\.<?Region>?\.amazonaws\.com"
                         r"(?P<path>/\S*)")
SERVICE_RE = re.compile(r"--service (?P<name>[a-z][a-z0-9-]*)(?=\s|$)")
WORKSPACE_RE = re.compile(r"^/workspaces/[^/]+(?=/)")


def service_prefix(reference: str) -> str:
    """The service prefix the reference gives its actions under."""
    found = {match.group("prefix") for match in PREFIX_RE.finditer(reference)}
    if len(found) != 1:
        raise ValueError(f"{REFERENCE} gives the service prefixes {sorted(found)}, not one: its layout changed")
    return found.pop()


def action_links(reference: str, url: str, namespace: str) -> dict[str, str]:
    """Each action of the actions table of the reference page at `url` with the page its cell links to."""
    for table in TABLE_RE.finditer(reference):
        headings = [text(heading) for heading in re.findall(r"<th[^>]*>(.*?)</th>", table.group(1), re.S)]
        if REQUIRED_HEADING not in headings:
            continue
        links = {}
        for row in ROW_RE.findall(table.group(2)):
            started = ACTION_RE.search(row)
            if started is None:
                continue
            cell = re.search(r"<td[^>]*>(.*?)</td>", row, re.S).group(1)
            link = LINK_RE.search(cell)
            if link is not None and link.group("name") != started.group(1):
                raise ValueError(f"{url} links {started.group(1)} as '{link.group('name')}': its layout changed")
            if link is not None:
                links[f"{namespace}:{started.group(1)}"] = link.group("url")
        return links
    raise ValueError(f"{url} gives no table headed '{REQUIRED_HEADING}': its layout changed")


def guide_links(reference: str, namespace: str) -> dict[str, str]:
    """Each action of the reference's actions table linked to a page of the user guide, with that page."""
    links = {action: url for action, url in action_links(reference, REFERENCE, namespace).items()
             if url.startswith(GUIDE)}
    if not links:
        raise ValueError(f"{REFERENCE} links no action to the AMP user guide: its layout changed")
    return links


def endpoint(page: str, routes: set[str]) -> dict:
    """The endpoint prefix, signing name and base path every example of the page gives, with its sentence."""
    said = [sentence for block in PARAGRAPH_RE.findall(page) for sentence in sentences(inline(block))]
    if SIGNED not in said:
        raise ValueError(f"{SIGNING} no longer says '{SIGNED}': its wording changed")
    found = set()
    for example in EXAMPLE_RE.findall(page):
        code = inline(example.replace("\n", " \n "))
        url = ENDPOINT_RE.search(code)
        if url is None:
            continue
        signing = SERVICE_RE.findall(code)
        route = WORKSPACE_RE.sub("/workspaces/{workspaceId}", url.group("path"))
        named = [path for path in routes if route.endswith(path)]
        if len(set(signing)) != 1 or len(named) != 1:
            raise ValueError(f"{SIGNING} gives an example signing {signing} for {url.group(0)}, not one name for a "
                             f"route of an API: its wording changed")
        found.add((url.group("prefix"), signing[0], route.removesuffix(named[0]), named[0]))
    if len(found) != 1:
        raise ValueError(f"{SIGNING} gives {len(found)} endpoints in its examples, not one: its wording changed")
    prefix, signing_name, path, route = found.pop()
    return {"sentence": SIGNED, "endpointPrefix": prefix, "signingName": signing_name, "path": path,
            "exampleRoute": route}


def join(apis: list[dict], links: dict[str, str]) -> tuple[dict, dict]:
    """Each API with the action whose link is its page, and the APIs and actions the links leave apart."""
    pages = {api["page"] for api in apis}
    by_page: dict[str, list[str]] = {}
    for action, page in links.items():
        by_page.setdefault(page, []).append(action)
    for page, actions in by_page.items():
        if page in pages and len(actions) > 1:
            raise ValueError(f"{REFERENCE} links {actions} to {page}, the page of one API")
    linked = [{"name": api["name"], "page": api["page"], "action": by_page[api["page"]][0], "routes": api["routes"]}
              for api in apis if api["page"] in by_page]
    unlinked = {"apis": [api for api in apis if api["page"] not in by_page],
                "actions": {action: page for action, page in sorted(links.items()) if page not in pages}}
    return {"apis": linked}, unlinked


def build(fetch, apis: list[dict] | None = None) -> dict:
    reference, signing = fetch(REFERENCE), fetch(SIGNING)
    apis = json.loads(APIS.read_text(encoding="utf-8"))["apis"] if apis is None else apis
    links = dict(sorted(guide_links(reference, service_prefix(reference)).items()))
    authorized, unlinked = join(apis, links)
    return {
        "_source": {
            "page": REFERENCE,
            "also": [SIGNING, str(APIS.relative_to(REPO_ROOT))],
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The endpoint prefix, signing name and base path the user guide's awscurl examples give the "
                    "Prometheus-compatible APIs' endpoint; each action the Service Authorization Reference links to a "
                    "page of the user guide, with that page; each API the vendored table lists with its routes and "
                    "the action whose link is its page; and the APIs whose page no action links to, with their "
                    "routes, and the actions whose link is no API's page.",
        },
        "endpoint": endpoint(signing, {route["path"] for api in apis for route in api["routes"]}),
        "links": links,
        "authorized": authorized,
        "unlinked": unlinked,
    }


def fetch_all(fetch=fetch_url) -> dict[str, str]:
    """The pages, by URL."""
    return {url: fetch(url) for url in (REFERENCE, SIGNING)}


def stale(vendored: dict, pages: dict[str, str], apis: list[dict] | None = None) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(pages.__getitem__, apis), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, fetch_all, FIELDS, fetch, build,
                                "the Service Authorization Reference and the AMP user guide", "documented-routes-sync",
                                lambda built: f"{len(built['authorized']['apis'])} APIs authorized, "
                                              f"{len(built['unlinked']['apis'])} APIs and "
                                              f"{len(built['unlinked']['actions'])} actions unlinked")


if __name__ == "__main__":
    sys.exit(main())
