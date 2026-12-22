#!/usr/bin/env python3
"""Tests for regen_aps_prometheus_apis.py, on pages in the AMP user guide's markup."""
from __future__ import annotations

import json

import pytest

import regen_aps_prometheus_apis as r

QUERY_URL = r.GUIDE + "AMP-APIReference-QueryMetrics.html"
LABELS_URL = r.GUIDE + "AMP-APIReference-GetLabels.html"
ALERTS_URL = r.GUIDE + "AMP-APIReference-ListAlerts.html"
PREVIEW_URL = r.GUIDE + "anomaly-detection-api.html"
GUIDE_URL = r.GUIDE + "what-is-Amazon-Managed-Service-Prometheus.html"
SECTION_URL = r.GUIDE + "AMP-APIReference.html"
WORKSPACE = '<code class="replaceable">workspaceId</code>'


def wrap(markup: str) -> str:
    return (f'<html><body><div id="main-col-body">{markup}</div><div id="main-col-footer">'
            f'<a href="./AMP-APIReference-Other.html">Other</a></div></body></html>')


def index(*links: tuple[str, str]) -> str:
    items = "".join(f'<li><p><a href="./{page}">{name}</a></p></li>' for name, page in links)
    return wrap('<h1 class="topictitle" id="AMP-APIReference-Prometheus-Compatible-Apis">Prometheus-compatible APIs'
                '</h1><p>Amazon Managed Service for Prometheus supports the following Prometheus-compatible APIs.</p>'
                f'<div class="highlights"><h2 class="awsdocs-topiclist-title">Topics</h2><ul>{items}</ul></div>')


def contents(*entries: tuple[str, str], nested: bool = True) -> str:
    """The table of contents: the guide's first page, then each entry, under a section when `nested`."""
    pages = [{"title": title, "href": href} for title, href in entries]
    section = [{"title": "API Reference", "href": "AMP-APIReference.html", "contents": pages}] if nested else pages
    return json.dumps({"contents": [{"title": "What is Amazon Managed Service for Prometheus?",
                                     "href": "what-is-Amazon-Managed-Service-Prometheus.html"}, *section]})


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
GUIDE_PAGE = wrap('<h1 class="topictitle" id="what-is">What is Amazon Managed Service for Prometheus?</h1>'
                  '<p>A service.</p><dl><dt><span class="term">Workspace</span></dt><dd><p>A space.</p></dd></dl>')


def preview(title: str = "PreviewAnomalyDetector API", verbs: str = "Valid HTTP verbs", methods: str = GET_POST,
            request: str = 'POST /workspaces/<code class="userinput">workspace-id</code>/anomalydetectors/preview',
            samples: int = 1) -> str:
    """PreviewAnomalyDetector's page, which gives its verbs and a sample request but no URI."""
    sample = ('<p>\n<b>Sample request</b>\n</p>\n<pre class="programlisting"><div class="code-btn-container"><div '
              'class="btn-copy-code" title="Copy"><awsui-icon name="copy"></awsui-icon></div></div><!--DEBUG: cli ()-->'
              f'<code class="nohighlight">{request}\nContent-Type: application/x-www-form-urlencoded\n\n'
              'query=RCF%28avg%28vector%28time%28%29%29%29%29&amp;step=1m</code></pre>')
    return wrap(f'<h1 class="topictitle" id="anomaly-detection-api">{title}</h1><p>Use the <code class="code">'
                'PreviewAnomalyDetector</code> operation.</p><div class="variablelist"><dl>'
                f'<dt><span class="term">{verbs}</span></dt><dd><p>{methods}</p></dd>'
                '<dt><span class="term">Supported parameters</span></dt><dd><p><code class="code">query=&lt;string&gt;'
                '</code> A query.</p></dd></dl></div>' + sample * samples)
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
CONTENTS = contents(*LINKS)


def pages(**replaced: str) -> dict[str, str]:
    found = {GUIDE_URL: GUIDE_PAGE, SECTION_URL: GUIDE_PAGE, QUERY_URL: QUERY, LABELS_URL: LABELS, ALERTS_URL: ALERTS,
             PREVIEW_URL: preview()}
    found.update({r.GUIDE + f"AMP-APIReference-{name}.html": page for name, page in replaced.items()})
    return found


def test_every_listed_api_is_read_with_each_uri_and_method_in_page_order():
    built = r.build(CONTENTS, index(*LINKS), pages())
    assert built["_source"]["page"] == r.CONTENTS_PAGE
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


def test_every_page_of_the_contents_is_fetched_and_each_api_read():
    fetched = []
    write = api("RemoteWrite", '<code class="code">POST</code>', uri(f"/workspaces/{WORKSPACE}/api/v1/remote_write"))
    sources = dict(pages(), **{r.CONTENTS_PAGE: contents(*LINKS, ("RemoteWrite", "AMP-APIReference-RemoteWrite.html")),
                               r.INDEX_PAGE: index(*LINKS), r.GUIDE + "AMP-APIReference-RemoteWrite.html": write})

    def fetch(url: str) -> str:
        fetched.append(url)
        return sources[url]

    found_contents, found_index, found_pages = r.fetch_all(fetch)
    assert fetched == [r.CONTENTS_PAGE, r.INDEX_PAGE, GUIDE_URL, SECTION_URL, QUERY_URL, LABELS_URL, ALERTS_URL,
                       r.GUIDE + "AMP-APIReference-RemoteWrite.html"]
    built = r.build(found_contents, found_index, found_pages)
    assert [entry["name"] for entry in built["apis"]] == ["QueryMetrics", "GetLabels", "ListAlerts", "RemoteWrite"]


def test_an_api_the_index_does_not_list_is_read_from_its_sample_request():
    built = r.build(contents(("PreviewAnomalyDetector", "anomaly-detection-api.html"), *LINKS, nested=False),
                    index(*LINKS), pages())
    assert built["apis"][0] == {"name": "PreviewAnomalyDetector", "page": PREVIEW_URL, "routes": [
        {"method": "GET", "path": "/workspaces/{workspaceId}/anomalydetectors/preview"},
        {"method": "POST", "path": "/workspaces/{workspaceId}/anomalydetectors/preview"}]}
    assert [entry["name"] for entry in built["apis"][1:]] == ["QueryMetrics", "GetLabels", "ListAlerts"]
    assert r.check(built) == []


@pytest.mark.parametrize("page, problem", [
    (preview(title="PreviewAnomalyDetector API reference"), "not PreviewAnomalyDetector as the table of contents"),
    (preview(methods=GET), "which is no request of the methods it lists"),
    (preview(request="POST /workspaces/ws-1/anomalydetectors/preview"), "with the input \\[\\]"),
    (preview(request='POST /workspaces/<code class="userinput">workspace-id</code>/anomalydetectors/<code '
                     'class="userinput">detector</code>'), "which is no path under the workspace"),
    (preview(request='POST /anomalydetectors/<code class="userinput">workspace-id</code>/preview'),
     "which is no path under the workspace"),
    (preview(samples=2), "not one sample request"),
    (preview(samples=0), "not one sample request"),
])
def test_a_reworded_sample_request_is_refused(page, problem):
    found = dict(pages(), **{PREVIEW_URL: page})
    with pytest.raises(ValueError, match=problem):
        r.build(contents(("PreviewAnomalyDetector", "anomaly-detection-api.html"), *LINKS), index(*LINKS), found)


@pytest.mark.parametrize("table, problem", [
    ("[]", "is no table of contents"),
    ('{"pages": []}', "is no table of contents"),
    ('{"contents": []}', "lists no page"),
    (json.dumps({"contents": [{"title": "Quotas", "href": "quotas/index.html"}]}), "which is not a page of the guide"),
    (json.dumps({"contents": [{"href": "AMP-APIReference-QueryMetrics.html"}]}), "which is not a page of the guide"),
    (contents(*LINKS[:2]), "lists ListAlerts, which the table of contents does not list as an API by that name"),
    (contents(*LINKS[:2], ("List alerts", "AMP-APIReference-ListAlerts.html")), "which is not an API's name"),
    (contents(*LINKS[:2], ("ListAlertManagerAlerts", "AMP-APIReference-ListAlerts.html")),
     "not ListAlertManagerAlerts as the table of contents lists it"),
    (contents(*LINKS, ("QueryMetrics", "AMP-APIReference-RemoteWrite.html")), "lists an API twice"),
])
def test_a_reworded_table_of_contents_is_refused(table, problem):
    twice = api("QueryMetrics", '<code class="code">POST</code>', uri(f"/workspaces/{WORKSPACE}/api/v1/remote_write"))
    with pytest.raises(ValueError, match=problem):
        r.build(table, index(*LINKS), pages(RemoteWrite=twice))


def test_a_page_the_contents_lists_twice_is_read_once():
    table = contents(*LINKS, ("ListAlerts again", "AMP-APIReference-ListAlerts.html"))
    assert [name for name, _ in r.read_contents(table)][-1] == "ListAlerts"


def test_a_link_to_another_site_is_no_page_of_the_guide():
    table = json.loads(CONTENTS)
    table["contents"].append({"title": "API Reference",
                              "href": "https://docs.aws.amazon.com/prometheus/latest/APIReference/"})
    assert r.read_contents(json.dumps(table))[-1] == ("ListAlerts", ALERTS_URL)


@pytest.mark.parametrize("index_page, replaced, problem", [
    (index(), {}, "has no Topics list|lists no API"),
    (index(*LINKS, ("QueryMetrics", "AMP-APIReference-QueryMetrics.html")), {}, "lists an API twice"),
    (index(*LINKS[:2], ("List alerts", "AMP-APIReference-ListAlerts.html")), {}, "which is not an API's page"),
    (index(*LINKS), {"ListAlerts": api("ListAlertManagerAlerts", GET, uri("/workspaces/workspaceId/api/v1/alerts"))},
     "not ListAlerts as the table of contents lists it"),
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
     "not GetLabels as the table of contents lists it"),
])
def test_a_reworded_page_is_refused(index_page, replaced, problem):
    with pytest.raises(ValueError, match=problem):
        r.build(CONTENTS, index_page, pages(**replaced))


def test_a_page_titled_its_name_and_api_is_that_api():
    built = r.build(CONTENTS, index(*LINKS), pages(ListAlerts=api("ListAlerts API", GET,
                                                                  uri("/workspaces/workspaceId/api/v1/alerts"))))
    assert built["apis"][2]["name"] == "ListAlerts"


def test_two_apis_sharing_a_route_are_refused():
    shared = api("GetLabels", GET, uri(f"/workspaces/{WORKSPACE}/api/v1/query"))
    with pytest.raises(ValueError, match="GET /workspaces/{workspaceId}/api/v1/query is a route of both QueryMetrics "
                                         "and GetLabels"):
        r.build(CONTENTS, index(*LINKS), pages(GetLabels=shared))


def test_stale_compares_everything_but_the_date():
    built = r.build(CONTENTS, index(*LINKS), pages())
    assert not r.stale(dict(built, _source={"retrieved": "2000-01-01"}), CONTENTS, index(*LINKS), pages())
    assert r.stale(built, CONTENTS, index(*LINKS), pages(ListAlerts=api("ListAlerts", GET_POST,
                                                                        uri("/workspaces/workspaceId/api/v1/alerts"))))
    assert r.stale(built, contents(*LINKS, ("PreviewAnomalyDetector", "anomaly-detection-api.html")), index(*LINKS),
                   pages())


def test_check_names_an_api_without_its_page_or_routes():
    built = r.build(CONTENTS, index(*LINKS), pages())
    assert r.check(built) == []
    built["apis"][0]["routes"][0]["method"] = "get"
    assert r.check(built) == ["QueryMetrics is not an API with its page and its routes"]
    assert r.check({"apis": []}) == ["the file lists no API"]
    moved = r.build(CONTENTS, index(*LINKS), pages())
    moved["apis"][2]["routes"][0]["path"] = "/api/v1/alerts"
    assert r.check(moved) == ["ListAlerts is not an API with its page and its routes"]
    twice = r.build(CONTENTS, index(*LINKS), pages())
    twice["apis"].append(twice["apis"][2])
    assert r.check(twice) == ["the file lists an API twice",
                              "GET /workspaces/{workspaceId}/api/v1/alerts is a route of both ListAlerts and "
                              "ListAlerts"]


def test_the_rendered_file_reads_back_as_built():
    built = r.build(CONTENTS, index(*LINKS), pages())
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
    previewed = next(entry for entry in vendored["apis"] if entry["name"] == "PreviewAnomalyDetector")
    assert previewed["routes"] == [{"method": method, "path": "/workspaces/{workspaceId}/anomalydetectors/preview"}
                                   for method in ("GET", "POST")]
