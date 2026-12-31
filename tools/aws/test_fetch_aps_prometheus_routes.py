#!/usr/bin/env python3
"""Tests for fetch_aps_prometheus_routes.py, on pages in the Service Authorization Reference's and the AMP user guide's
markup, and on the vendored file against the vendored API table."""
from __future__ import annotations

import json

import pytest

import fetch_aps_prometheus_routes as f
import vendored_sources

GUIDE = f.GUIDE
API_REFERENCE = "https://docs.aws.amazon.com/prometheus/latest/APIReference/"
QUERY_PAGE = GUIDE + "AMP-APIReference-QueryMetrics.html"
WRITE_PAGE = GUIDE + "AMP-APIReference-RemoteWrite.html"
# The reference's link for aps:DeleteAlertManagerSilence, a page the guide does not have, and the API's own page.
MISSING_PAGE = GUIDE + "AMP-APIReference-DeleteAlertManagerSilence.html"
SILENCE_PAGE = GUIDE + "AMP-APIReference-DeleteSilence.html"
SIGNED = ('<p>API requests for Amazon Managed Service for Prometheus must be signed with <a '
          'href="https://docs.aws.amazon.com/general/latest/gr/signature-version-4.html">SigV4</a>. You can use <a '
          'href="https://github.com/okigan/awscurl" rel="noopener noreferrer" target="_blank"><span>awscurl</span></a> '
          'to simplify the querying process.</p>')
WORKSPACE = '/workspaces/<code class="replaceable">Workspace-id</code>'


def row(action: str, href: str | None, name: str | None = None) -> str:
    """An action's row of the actions table, its name linked to `href`, as `name` if given."""
    cell = f'<a href="{href}">{name or action}</a>' if href else action
    return (f'<tr><td rowspan="1" tabindex="-1"><p><span id="list_amp-action-{action}"></span>{cell}</p></td>'
            f'<td rowspan="1" tabindex="-1"><p>Grants permission to call {action}</p></td>'
            f'<td tabindex="-1"><p><a href="#list_amp-resource-workspace">workspace*</a></p></td>'
            f'<td tabindex="-1"></td><td rowspan="1" tabindex="-1"><p>Write</p></td></tr>')


ROWS = (row("CreateWorkspace", API_REFERENCE + "API_CreateWorkspace.html"),
        row("DeleteAlertManagerSilence", MISSING_PAGE),
        row("QueryMetrics", QUERY_PAGE),
        row("RemoteWrite", WRITE_PAGE),
        row("TagResource", None))


def reference(*rows: str, prefix: str = "aps", heading: str = "Resource types (*required)") -> str:
    return (f'<html><body><p>Amazon Managed Service for Prometheus (service prefix: <code class="code">{prefix}'
            f'</code>) provides the following actions.</p><table id="w1"><thead><tr><th>Actions</th>'
            f'<th>Description</th><th>{heading}</th><th>Condition keys</th><th>Access level</th></tr></thead>'
            + "".join(rows or ROWS) + "</table></body></html>")


def example(prefix: str = "aps-workspaces", path: str = WORKSPACE + "/api/v1/query", service: str = "aps") -> str:
    """An awscurl example of the guide's querying page, querying `path` on the endpoint `prefix`."""
    return ('<pre class="programlisting"><code class="nohighlight"><code class="prompt" copy="false">$ </code>'
            f'export AMP_QUERY_ENDPOINT=https://{prefix}.<code class="replaceable">Region</code>.amazonaws.com{path}\n'
            '<code class="prompt" copy="false">$ </code>awscurl -X POST --region &lt;Region&gt; \\\n'
            f'                  --service {service} "$AMP_QUERY_ENDPOINT?query=&lt;QUERY&gt;"</code></pre>')


def signing(*examples: str, said: str = SIGNED) -> str:
    return "<html><body>" + said + "".join(examples or (example(), example())) + "</body></html>"


def api(name: str, page: str, *routes: tuple[str, str]) -> dict:
    return {"name": name, "page": page, "routes": [{"method": method, "path": path} for method, path in routes]}


APIS = [api("QueryMetrics", QUERY_PAGE, ("GET", "/workspaces/{workspaceId}/api/v1/query"),
            ("POST", "/workspaces/{workspaceId}/api/v1/query")),
        api("RemoteWrite", WRITE_PAGE, ("POST", "/workspaces/{workspaceId}/api/v1/remote_write")),
        api("DeleteAlertManagerSilence", SILENCE_PAGE,
            ("DELETE", "/workspaces/{workspaceId}/alertmanager/api/v2/silence/{silenceID}"))]


def pages(**changed: str) -> dict[str, str]:
    return {f.REFERENCE: changed.get("reference", reference()), f.SIGNING: changed.get("signing", signing())}


def test_each_api_is_authorized_as_the_action_linking_its_page_and_what_no_link_joins_is_copied_apart():
    built = f.build(pages().__getitem__, APIS)

    # Only the links into the user guide: CreateWorkspace's is to the API reference, TagResource has none.
    assert built["links"] == {"aps:DeleteAlertManagerSilence": MISSING_PAGE, "aps:QueryMetrics": QUERY_PAGE,
                              "aps:RemoteWrite": WRITE_PAGE}
    assert built["authorized"] == {"apis": [
        {"name": "QueryMetrics", "page": QUERY_PAGE, "action": "aps:QueryMetrics", "routes": APIS[0]["routes"]},
        {"name": "RemoteWrite", "page": WRITE_PAGE, "action": "aps:RemoteWrite", "routes": APIS[1]["routes"]}]}
    # The API whose page no action links to, with its routes, and the action whose link is no API's page.
    assert built["unlinked"] == {"apis": [APIS[2]], "actions": {"aps:DeleteAlertManagerSilence": MISSING_PAGE}}
    assert built["endpoint"] == {
        "sentence": "API requests for Amazon Managed Service for Prometheus must be signed with SigV4.",
        "endpointPrefix": "aps-workspaces", "signingName": "aps", "path": "",
        "exampleRoute": "/workspaces/{workspaceId}/api/v1/query"}


def test_an_example_writing_its_region_and_workspace_as_bracketed_inputs_gives_the_same_endpoint():
    bracketed = example(path="/workspaces/&lt;Workspace_ID&gt;/api/v1/query").replace(
        '<code class="replaceable">Region</code>', "&lt;Region&gt;")
    built = f.build(pages(signing=signing(example(), bracketed)).__getitem__, APIS)

    assert built["endpoint"]["endpointPrefix"] == "aps-workspaces"
    assert built["endpoint"]["exampleRoute"] == "/workspaces/{workspaceId}/api/v1/query"


@pytest.mark.parametrize(("changed", "message"), [
    ({"reference": reference(prefix="")}, r"service prefixes \[\], not one"),
    ({"reference": reference(heading="Resource types")}, "no table headed"),
    ({"reference": reference(row("QueryMetrics", API_REFERENCE + "QueryMetrics.html"))},
     "links no action to the AMP user guide"),
    ({"reference": reference(row("RemoteWrite", WRITE_PAGE, "RemoteWrites"))}, "links RemoteWrite as 'RemoteWrites'"),
    # Two actions linked to one API's page: which its routes are authorized as is not said.
    ({"reference": reference(*ROWS, row("GetSeries", QUERY_PAGE))},
     r"links \['aps:GetSeries', 'aps:QueryMetrics'\] to .*QueryMetrics.html, the page of one API"),
    ({"signing": signing(said="<p>Sign your requests.</p>")}, "no longer says"),
    ({"signing": signing(example(service="aps --service other"))}, "not one name for a route of an API"),
    ({"signing": signing(example(path=WORKSPACE + "/api/v1/unknown"))}, "not one name for a route of an API"),
    ({"signing": signing(example(), example(prefix="aps-query"))}, "gives 2 endpoints"),
    ({"signing": "<html><body>" + SIGNED + "</body></html>"}, "gives 0 endpoints"),
])
def test_a_page_whose_layout_or_wording_changed_is_refused(changed, message):
    with pytest.raises(ValueError, match=message):
        f.build(pages(**changed).__getitem__, APIS)


def test_the_file_is_stale_when_the_pages_say_something_else():
    vendored = f.build(pages().__getitem__, APIS)
    assert not f.stale(vendored, pages(), APIS)
    # The reference links the silence's action to the page the guide has.
    linked = reference(*[each.replace(MISSING_PAGE, SILENCE_PAGE) for each in ROWS])
    assert f.stale(vendored, pages(reference=linked), APIS)
    # The guide moves a route.
    moved = [APIS[0], api("RemoteWrite", WRITE_PAGE, ("POST", "/workspaces/{workspaceId}/api/v1/write")), APIS[2]]
    assert f.stale(vendored, pages(), moved)
    # The date it was read on alone is no change.
    vendored["_source"]["retrieved"] = "2000-01-01"
    assert not f.stale(vendored, pages(), APIS)


def test_verify_fails_on_a_stale_file_and_cannot_run_without_the_pages(tmp_path, monkeypatch, capsys):
    pages_now = pages()
    table = tmp_path / "aps-prometheus-apis.json"
    table.write_text(json.dumps({"apis": APIS}), encoding="utf-8")
    output = tmp_path / "aps-prometheus-routes.json"
    monkeypatch.setattr(f, "APIS", table)
    monkeypatch.setattr(f, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f, "OUTPUT", output)
    monkeypatch.setattr(vendored_sources, "REPO_ROOT", tmp_path)
    assert f.main([], fetch=pages_now.__getitem__) == 0
    assert json.loads(output.read_text(encoding="utf-8"))["authorized"]["apis"][1]["action"] == "aps:RemoteWrite"
    assert f.main(["--verify"], fetch=pages_now.__getitem__) == 0
    pages_now[f.REFERENCE] = reference(*[each.replace(WRITE_PAGE, QUERY_PAGE.replace("Query", "Write"))
                                         for each in ROWS])
    assert f.main(["--verify"], fetch=pages_now.__getitem__) == 1

    def unreachable(url: str) -> str:
        raise OSError("unreachable")
    assert f.main(["--verify"], fetch=unreachable) == 2
    assert "could not read the Service Authorization Reference and the AMP user guide" in capsys.readouterr().err


def test_the_vendored_file_joins_the_vendored_api_table_as_it_says():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    apis = json.loads(f.APIS.read_text(encoding="utf-8"))["apis"]

    # Offline: the links it copied, joined again to the API table as it stands, give what it holds, so a table
    # regenerated without this file following fails here rather than leaving a route unauthorized.
    assert f.join(apis, vendored["links"]) == (vendored["authorized"], vendored["unlinked"])
    assert {route["path"] for api in apis for route in api["routes"]} >= {vendored["endpoint"]["exampleRoute"]}
