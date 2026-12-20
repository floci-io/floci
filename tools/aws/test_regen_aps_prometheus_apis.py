#!/usr/bin/env python3
"""Tests for regen_aps_prometheus_apis.py, on pages in the AMP user guide's markup."""
from __future__ import annotations

import json

import pytest

import regen_aps_prometheus_apis as r

QUERY_URL = r.GUIDE + "AMP-APIReference-QueryMetrics.html"
LABELS_URL = r.GUIDE + "AMP-APIReference-GetLabels.html"
ALERTS_URL = r.GUIDE + "AMP-APIReference-ListAlerts.html"
WORKSPACE = '<code class="replaceable">workspaceId</code>'


def wrap(markup: str) -> str:
    return (f'<html><body><div id="main-col-body">{markup}</div><div id="main-col-footer">'
            f'<a href="./AMP-APIReference-Other.html">Other</a></div></body></html>')


def index(*links: tuple[str, str]) -> str:
    items = "".join(f'<li><p><a href="./{page}">{name}</a></p></li>' for name, page in links)
    return wrap('<h1 class="topictitle" id="AMP-APIReference-Prometheus-Compatible-Apis">Prometheus-compatible APIs'
                '</h1><p>Amazon Managed Service for Prometheus supports the following Prometheus-compatible APIs.</p>'
                f'<div class="highlights"><h2 class="awsdocs-topiclist-title">Topics</h2><ul>{items}</ul></div>')


def api(title: str, verbs: str, *uris: str) -> str:
    paragraphs = "".join(f"<p>{uri}</p>" for uri in uris)
    return wrap(f'<h1 class="topictitle" id="x">{title}</h1><p>The operation.</p><div class="variablelist"><dl>'
                f'<dt><span class="term">Valid HTTP verbs:</span></dt><dd><p>{verbs}</p></dd>'
                f'<dt><span class="term">Valid URIs:</span></dt><dd>{paragraphs}</dd>'
                '<dt><span class="term">URL query parameters:</span></dt><dd><p><code class="code">query=&lt;string'
                '&gt;</code> A query, sent by GET or POST.</p></dd></dl></div>')


def uri(path: str, note: str = "") -> str:
    return f'<code class="code">{path}</code>{note}'


GET_POST = '<code class="code">GET</code>, <code class="code">POST</code>'
GET = '<code class="code">GET</code>'
QUERY = api("QueryMetrics", GET_POST,
            uri(f"/workspaces/{WORKSPACE}/api/v1/query", "\n  This URI evaluates an instant query."),
            uri(f"/workspaces/{WORKSPACE}/api/v1/query_range", " This URI evaluates a query over a range."))
LABELS = api("GetLabels", GET_POST,
             uri(f"/workspaces/{WORKSPACE}/api/v1/labels"),
             uri(f'/workspaces/{WORKSPACE}/api/v1/label/<code class="replaceable">label-name</code>/values',
                 " This URI supports only GET requests."))
ALERTS = api("ListAlerts", GET, uri("/workspaces/workspaceId/api/v1/alerts"))
LINKS = (("QueryMetrics", "AMP-APIReference-QueryMetrics.html"), ("GetLabels", "AMP-APIReference-GetLabels.html"),
         ("ListAlerts", "AMP-APIReference-ListAlerts.html"))


def pages(**replaced: str) -> dict[str, str]:
    found = {QUERY_URL: QUERY, LABELS_URL: LABELS, ALERTS_URL: ALERTS}
    found.update({r.GUIDE + f"AMP-APIReference-{name}.html": page for name, page in replaced.items()})
    return found


def test_every_listed_api_is_read_with_each_uri_and_method_in_page_order():
    built = r.build(index(*LINKS), pages())
    assert built["_source"]["page"] == r.INDEX_PAGE
    assert built["apis"] == [
        {"name": "QueryMetrics", "page": QUERY_URL, "routes": [
            {"method": "GET", "path": "/workspaces/{workspaceId}/api/v1/query"},
            {"method": "POST", "path": "/workspaces/{workspaceId}/api/v1/query"},
            {"method": "GET", "path": "/workspaces/{workspaceId}/api/v1/query_range"},
            {"method": "POST", "path": "/workspaces/{workspaceId}/api/v1/query_range"}]},
        {"name": "GetLabels", "page": LABELS_URL, "routes": [
            {"method": "GET", "path": "/workspaces/{workspaceId}/api/v1/labels"},
            {"method": "POST", "path": "/workspaces/{workspaceId}/api/v1/labels"},
            {"method": "GET", "path": "/workspaces/{workspaceId}/api/v1/label/{label-name}/values"}]},
        {"name": "ListAlerts", "page": ALERTS_URL, "routes": [
            {"method": "GET", "path": "/workspaces/{workspaceId}/api/v1/alerts"}]},
    ]


def test_a_new_api_on_the_index_is_fetched_and_read():
    fetched = []
    write = api("RemoteWrite", '<code class="code">POST</code>', uri(f"/workspaces/{WORKSPACE}/api/v1/remote_write"))
    sources = dict(pages(), **{r.INDEX_PAGE: index(*LINKS, ("RemoteWrite", "AMP-APIReference-RemoteWrite.html")),
                               r.GUIDE + "AMP-APIReference-RemoteWrite.html": write})

    def fetch(url: str) -> str:
        fetched.append(url)
        return sources[url]

    found_index, found_pages = r.fetch_all(fetch)
    assert fetched == [r.INDEX_PAGE, QUERY_URL, LABELS_URL, ALERTS_URL, r.GUIDE + "AMP-APIReference-RemoteWrite.html"]
    assert [entry["name"] for entry in r.build(found_index, found_pages)["apis"]][-1] == "RemoteWrite"


@pytest.mark.parametrize("index_page, replaced, problem", [
    (index(), {}, "has no Topics list|lists no API"),
    (index(*LINKS, ("QueryMetrics", "AMP-APIReference-QueryMetrics.html")), {}, "lists an API twice"),
    (index(*LINKS[:2], ("List alerts", "AMP-APIReference-ListAlerts.html")), {}, "which is not an API's page"),
    (index(*LINKS), {"ListAlerts": api("ListAlertManagerAlerts", GET, uri("/workspaces/workspaceId/api/v1/alerts"))},
     "not ListAlerts as the index links it"),
    (index(*LINKS), {"ListAlerts": api("ListAlerts", "GET and POST", uri("/workspaces/workspaceId/api/v1/alerts"))},
     "which are not methods"),
    (index(*LINKS), {"ListAlerts": api("ListAlerts", '<code class="code">get</code>',
                                       uri("/workspaces/workspaceId/api/v1/alerts"))}, "which are not methods"),
    (index(*LINKS), {"ListAlerts": api("ListAlerts", GET, "/workspaces/workspaceId/api/v1/alerts")},
     "which does not start with one"),
    (index(*LINKS), {"ListAlerts": api("ListAlerts", GET, uri("/api/v1/alerts"))}, "not a path under a workspace"),
    (index(*LINKS), {"GetLabels": api("GetLabels", GET_POST, uri(f"/workspaces/{WORKSPACE}/api/v1/labels",
                                                                 " This URI supports only PUT requests."))},
     "does not list among its verbs"),
    (index(*LINKS), {"GetLabels": api("GetLabels", GET_POST, uri(f"/workspaces/{WORKSPACE}/api/v1/labels",
                                                                 " Send it by GET only."))},
     "names a method in a way this script does not read"),
    (index(*LINKS), {"GetLabels": api("ListAlerts", GET, uri("/workspaces/workspaceId/api/v1/alerts"))},
     "not GetLabels as the index links it"),
])
def test_a_reworded_page_is_refused(index_page, replaced, problem):
    with pytest.raises(ValueError, match=problem):
        r.build(index_page, pages(**replaced))


def test_two_apis_sharing_a_route_are_refused():
    shared = api("GetLabels", GET, uri(f"/workspaces/{WORKSPACE}/api/v1/query"))
    with pytest.raises(ValueError, match="GET /workspaces/{workspaceId}/api/v1/query is a route of both QueryMetrics "
                                         "and GetLabels"):
        r.build(index(*LINKS), pages(GetLabels=shared))


def test_stale_compares_everything_but_the_date():
    built = r.build(index(*LINKS), pages())
    assert not r.stale(dict(built, _source={"retrieved": "2000-01-01"}), index(*LINKS), pages())
    assert r.stale(built, index(*LINKS), pages(ListAlerts=api("ListAlerts", GET_POST,
                                                              uri("/workspaces/workspaceId/api/v1/alerts"))))
    assert r.stale(built, index(*LINKS[:2]), pages())


def test_check_names_an_api_without_its_page_or_routes():
    built = r.build(index(*LINKS), pages())
    assert r.check(built) == []
    built["apis"][0]["routes"][0]["method"] = "get"
    assert r.check(built) == ["QueryMetrics is not an API with its page and its routes"]
    assert r.check({"apis": []}) == ["the file lists no API"]
    moved = r.build(index(*LINKS), pages())
    moved["apis"][2]["routes"][0]["path"] = "/api/v1/alerts"
    assert r.check(moved) == ["ListAlerts is not an API with its page and its routes"]
    twice = r.build(index(*LINKS), pages())
    twice["apis"].append(twice["apis"][2])
    assert r.check(twice) == ["the file lists an API twice",
                              "GET /workspaces/{workspaceId}/api/v1/alerts is a route of both ListAlerts and "
                              "ListAlerts"]


def test_the_rendered_file_reads_back_as_built():
    built = r.build(index(*LINKS), pages())
    assert json.loads(r.render(built)) == built


def test_the_vendored_file_is_what_its_generator_writes():
    vendored = json.loads(r.OUTPUT.read_text(encoding="utf-8"))
    assert r.check(vendored) == []
    assert r.render(vendored) == r.OUTPUT.read_text(encoding="utf-8")
    assert vendored["_source"]["generator"] == "tools/aws/regen_aps_prometheus_apis.py"
    names = [entry["name"] for entry in vendored["apis"]]
    assert "RemoteWrite" in names and "QueryMetrics" in names and "PutAlertManagerSilences" in names
    labels = next(entry for entry in vendored["apis"] if entry["name"] == "GetLabels")
    assert {"method": "POST", "path": "/workspaces/{workspaceId}/api/v1/label/{label-name}/values"} \
        not in labels["routes"]
