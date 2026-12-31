#!/usr/bin/env python3
"""Tests for regen_aps_quotas.py, on a page in the AMP user guide's markup."""
from __future__ import annotations

import json

import pytest

import regen_aps_quotas as r

HEAD = "<tr><th>Name</th><th>Default</th><th>Adjustable</th><th>Description</th></tr>"


def adjustable(code: str) -> str:
    return (f'<a href="https://console.aws.amazon.com/servicequotas/home/services/aps/quotas/{code}" '
            'rel="noopener noreferrer" target="_blank"><span>Yes</span></a>')


def row(name: str, default: str, adjustable_cell: str, description: str) -> str:
    return (f'<tr><td tabindex="-1">{name}</td><td tabindex="-1">{default}</td>'
            f'<td tabindex="-1">{adjustable_cell}</td><td tabindex="-1">{description}</td></tr>')


LABELS = row("Labels per metric series", "Each supported Region: 150", adjustable("L-CDA4AB0F"),
             "Number of labels per metric series.")
DEFINITION = row("Alert manager definition file size", "Each supported Region: 1,000,000", "No",
                 "The maximum size of an alert manager definition file, in bytes.")
LIMITS = ('<ul class="itemizedlist"><li class="listitem"><p>Metric samples older than 1 hour are refused from being\n'
          '  ingested.</p></li><li class="listitem"><p>Every sample and metadata must have a metric name.</p></li>'
          '</ul>')


def page(*rows: str, limits: str = LIMITS) -> str:
    return (f'<html><body><div id="main-col-body"><h2 id="AMP-series-label-limits">Service quotas</h2>'
            f'<div class="table-container"><table>{HEAD}{"".join(rows)}</table></div>'
            f'<h2 id="AMP-ingest-limits">Additional limits on ingested data</h2><p>These are not adjustable.</p>'
            f'<div class="itemizedlist">{limits}</div></div><div id="main-col-footer"></div></body></html>')


def test_every_row_is_read_in_page_order_with_its_code_and_every_ingest_limit():
    built = r.build(page(LABELS, DEFINITION))
    assert built["quotas"] == [
        {"name": "Labels per metric series", "value": 150, "adjustable": True, "quotaCode": "L-CDA4AB0F",
         "description": "Number of labels per metric series."},
        {"name": "Alert manager definition file size", "value": 1000000, "adjustable": False, "quotaCode": None,
         "description": "The maximum size of an alert manager definition file, in bytes."},
    ]
    assert built["ingestLimits"] == ["Metric samples older than 1 hour are refused from being ingested.",
                                     "Every sample and metadata must have a metric name."]


@pytest.mark.parametrize("rows, limits, problem", [
    ((row("Labels per metric series", "us-east-1: 150, other Regions: 100", adjustable("L-CDA4AB0F"), "Labels."),),
     LIMITS, "gives the quota 'Labels per metric series'"),
    ((row("Labels per metric series", "Each supported Region: 150", "Yes", "Labels."),), LIMITS,
     "gives the quota 'Labels per metric series'"),
    ((row("Labels per metric series", "Each supported Region: 150", "Maybe", "Labels."),), LIMITS,
     "gives the quota 'Labels per metric series'"),
    (('<tr><td>Labels per metric series</td><td>Each supported Region: 150</td></tr>',), LIMITS,
     "gives a row of its table"),
    ((LABELS, LABELS), LIMITS, "lists a quota twice"),
    ((), LIMITS, "lists no quota"),
    ((LABELS,), "<p>None.</p>", r"lists its additional limits on ingested data as \[\]"),
])
def test_a_reworded_page_is_refused(rows, limits, problem):
    with pytest.raises(ValueError, match=problem):
        r.build(page(*rows, limits=limits))


def test_a_page_without_the_table_is_refused():
    with pytest.raises(ValueError, match="has no table of quotas"):
        r.build(page(LABELS).replace("<th>Adjustable</th>", "<th>Changeable</th>"))


def test_stale_compares_everything_but_the_date():
    built = r.build(page(LABELS, DEFINITION))
    assert not r.stale(dict(built, _source={"retrieved": "2000-01-01"}), page(LABELS, DEFINITION))
    assert r.stale(built, page(LABELS.replace("150", "200"), DEFINITION))
    assert r.stale(built, page(LABELS, DEFINITION, limits=LIMITS.replace("1 hour", "2 hours")))


def test_check_names_a_quota_without_its_default_code_or_description():
    built = r.build(page(LABELS, DEFINITION))
    assert r.check(built) == []
    built["quotas"][0]["quotaCode"] = None
    assert r.check(built) == ["Labels per metric series is not a quota with its default, adjustability, code and "
                              "description"]
    coded = r.build(page(LABELS, DEFINITION))
    coded["quotas"][1]["quotaCode"] = "L-00000000"
    assert r.check(coded) == ["Alert manager definition file size is not a quota with its default, adjustability, "
                              "code and description"]
    assert r.check({"quotas": [], "ingestLimits": ["A limit."]}) == ["the file lists no quota"]
    twice = r.build(page(LABELS))
    twice["quotas"].append(twice["quotas"][0])
    assert r.check(twice) == ["the file lists a quota twice"]
    limitless = r.build(page(LABELS))
    limitless["ingestLimits"] = []
    assert r.check(limitless) == ["the file lists no additional limit on ingested data, one sentence each"]


def test_the_rendered_file_reads_back_as_built():
    built = r.build(page(LABELS, DEFINITION))
    assert json.loads(r.render(built)) == built


def test_the_vendored_file_is_what_its_generator_writes():
    vendored = json.loads(r.OUTPUT.read_text(encoding="utf-8"))
    assert r.check(vendored) == []
    assert r.render(vendored) == r.OUTPUT.read_text(encoding="utf-8")
    assert vendored["_source"]["generator"] == "tools/aws/regen_aps_quotas.py"
    names = [quota["name"] for quota in vendored["quotas"]]
    assert "Ingestion rate per workspace" in names and "Labels per metric series" in names
