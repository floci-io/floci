#!/usr/bin/env python3
"""Tests for regen_aps_cloudwatch_metrics.py, on a page in the AMP user guide's markup."""
from __future__ import annotations

import json

import pytest

import regen_aps_cloudwatch_metrics as r

HEADER = ('<thead><tr><th>CloudWatch metric name</th><th>Resource name</th><th>CloudWatch namespace</th>'
          '<th>Description</th></tr></thead>')
USAGE = ('<tr><td tabindex="-1"><p>ResourceCount<sup>*</sup></p></td><td tabindex="-1"><p>GetSeriesTPS</p></td>'
         '<td tabindex="-1"><p><code class="code">AWS/Usage</code></p></td><td tabindex="-1"><p>The maximum number of '
         '<code class="code">GetSeries</code> API\n operations per second, per workspace</p></td></tr>')
DETECTORS = ('<tr><td><p>AnomalyDetectors</p></td><td><p>WorkspaceId</p></td><td><p><code class="code">AWS/Prometheus'
             '</code></p></td><td><p>Total number of anomaly detectors for a given workspace</p><p>Units: Count</p>'
             '<p>Valid Statistics: Average, Minimum, Maximum</p></td></tr>')
EVALUATIONS = ('<tr><td><p>AnomalyDetectorEvaluations</p></td><td><p>WorkspaceId, AnomalyDetectorId</p></td><td><p>'
               '<code class="code">AWS/Prometheus</code></p></td><td><p>Total number of anomaly detector evaluations'
               '</p><p>Units: Count</p><p>Valid Statistics: Average, Minimum, Maximum, Sum</p></td></tr>')
MISSED = EVALUATIONS.replace("AnomalyDetectorEvaluations", "AnomalyDetectorMissedEvaluations").replace(
    "Total number of anomaly detector evaluations", "Number of missed anomaly detector evaluations in the interval")
DISCARDED = ('<tr><td><p>DiscardedSamples<sup>**</sup></p></td><td><p> -</p></td><td><p><code class="code">'
             'AWS/Prometheus</code></p></td><td><p>Number of discarded samples by reason</p><p>Units: Count</p>'
             '<p>Valid Statistics: Sum</p></td></tr>')
AGE = ('<tr><td><p>OutOfOrderSampleAge</p></td><td><p>-</p></td><td><p><code class="code">AWS/Prometheus</code></p>'
       '</td><td><p>How old the sample is when ingested.</p><p>Units: Seconds</p></td></tr>')
ENRICHMENT = {"namespaces": {"AWS/Prometheus": {"scope": "cloudwatch.aws/aps", "resources": [
    {"resource": "AWS::APS::AnomalyDetector", "resourceId": True, "tags": False, "metrics": [
        {"metric": "AnomalyDetectorEvaluations", "instrument": "Sum",
         "dimensionSets": [["AnomalyDetectorId", "Workspace"]]}]},
    {"resource": "AWS::APS::Workspace", "resourceId": True, "tags": True, "metrics": [
        {"metric": "DiscardedSamples", "instrument": "Sum", "dimensionSets": [["Reason", "Workspace"]]}]}]}}}


def page(rows: str = USAGE + DETECTORS + EVALUATIONS + MISSED + DISCARDED + AGE, header: str = HEADER,
         footnote: str = "<p><sup>*</sup>TPS metrics are generated every minute.</p>") -> str:
    return ('<html><body><div id="main-col-body"><h1 id="AMP-CW-usage-metrics">Use CloudWatch metrics</h1>'
            f'<div class="table-container"><table id="d0e1">{header}{rows}</table></div>{footnote}'
            '<p><sup>**</sup>Some of the reasons that cause samples to be discarded\n are as follows.</p>'
            '<table id="d0e2"><thead><tr><th>Reason</th><th>Meaning</th></tr></thead><tr><td><p>rate_limited</p></td>'
            '<td><p>Ingestion rate limited.</p></td></tr></table>'
            '<table id="d0e3"><thead><tr><th>Percentile</th><th>Description</th></tr></thead><tr><td><p>p50</p></td>'
            '<td><p>The 50th percentile age.</p></td></tr></table>'
            '<div class="awsdocs-note"><div class="awsdocs-note-title">'
            '<div class="awsdocs-block-title">Note</div></div>'
            '<div class="awsdocs-note-text"><p>A metric not existing or missing is the same as the value of that '
            'metric being\n 0.</p></div></div>'
            '</div><div id="main-col-footer"></div></body></html>')


def test_each_row_is_copied_with_its_mark_resource_namespace_unit_and_statistics():
    document = r.build(page(), ENRICHMENT)
    assert document["metrics"][0] == {
        "metric": "ResourceCount", "footnote": "*", "resource": ["GetSeriesTPS"], "namespace": "AWS/Usage",
        "description": "The maximum number of GetSeries API operations per second, per workspace", "unit": None,
        "statistics": [], "dimensions": None}
    assert document["metrics"][2] == {
        "metric": "AnomalyDetectorEvaluations", "footnote": None, "resource": ["WorkspaceId", "AnomalyDetectorId"],
        "namespace": "AWS/Prometheus", "description": "Total number of anomaly detector evaluations", "unit": "Count",
        "statistics": ["Average", "Minimum", "Maximum", "Sum"], "dimensions": ["AnomalyDetectorId", "Workspace"]}
    assert document["footnotes"] == {"*": "TPS metrics are generated every minute.",
                                     "**": "Some of the reasons that cause samples to be discarded are as follows."}
    assert document["discardReasons"] == [{"reason": "rate_limited", "meaning": "Ingestion rate limited."}]
    assert document["percentiles"] == [{"percentile": "p50", "description": "The 50th percentile age."}]
    assert document["notes"] == ["A metric not existing or missing is the same as the value of that metric being 0."]


def test_a_metric_the_enrichment_table_does_not_list_reads_its_resource_names_as_that_table_reads_them():
    metrics = {metric["metric"]: metric for metric in r.build(page(), ENRICHMENT)["metrics"]}
    assert metrics["AnomalyDetectors"]["dimensions"] == ["Workspace"]
    assert metrics["AnomalyDetectorMissedEvaluations"]["dimensions"] == ["Workspace", "AnomalyDetectorId"]
    assert metrics["DiscardedSamples"]["resource"] == []
    assert metrics["DiscardedSamples"]["dimensions"] == ["Reason", "Workspace"]
    assert metrics["OutOfOrderSampleAge"]["dimensions"] is None


def test_names_the_enrichment_table_reads_two_ways_are_refused():
    other = json.loads(json.dumps(ENRICHMENT))
    other["namespaces"]["AWS/Prometheus"]["resources"][0]["metrics"].append(
        {"metric": "AnomalyDetectorMissedEvaluations", "instrument": "Sum",
         "dimensionSets": [["AnomalyDetectorId", "WorkspaceName"]]})
    with pytest.raises(ValueError, match="gives the resource name WorkspaceId the dimensions Workspace and "
                                         "WorkspaceName"):
        r.build(page(), other)


@pytest.mark.parametrize("markup, problem", [
    (page(header=HEADER.replace("Resource name", "Dimensions")), "has 0 tables headed"),
    (page(rows=DETECTORS.replace("<p>Units: Count</p>", "<p>Units: Count</p><p>Since 2025.</p>")),
     "the metric AnomalyDetectors with a paragraph it does not read: Since 2025."),
    (page(rows=DETECTORS.replace("<p>Total number of anomaly detectors for a given workspace</p>", "")),
     "the metric AnomalyDetectors without a description"),
    (page(rows=DETECTORS.replace("AWS/Prometheus", "Prometheus")), "lists a metric without a name"),
    (page(footnote=""), "marks the metric ResourceCount \\* without a footnote"),
    (page(rows=DETECTORS.replace("</td></tr>", "</td><td>extra</td></tr>")), "a row of other cells"),
])
def test_a_reworded_page_is_refused(markup, problem):
    with pytest.raises(ValueError, match=problem):
        r.build(markup, ENRICHMENT)


def test_check_names_what_is_malformed():
    assert r.check(r.build(page(), ENRICHMENT), ENRICHMENT) == []
    assert r.check({}, ENRICHMENT) == ["metrics lists no metric", "discardReasons is not a list of reason and meaning",
                           "percentiles is not a list of percentile and description", "notes is not a list of notes"]
    document = r.build(page(), ENRICHMENT)
    document["metrics"][1]["dimensions"] = "Workspace"
    document["metrics"][2]["unit"] = ""
    document["metrics"].append(dict(document["metrics"][3]))
    document["footnotes"] = {}
    assert r.check(document, ENRICHMENT) == [
        "the metric ResourceCount is marked * without a footnote",
        "the metric AnomalyDetectors has dimensions that are not a list of names",
        "the metric AnomalyDetectorEvaluations has a unit that is not a name",
        "the metric DiscardedSamples is marked ** without a footnote",
        "metrics lists the metric AnomalyDetectorMissedEvaluations of WorkspaceId AnomalyDetectorId twice"]


# Catches: a vendored file missing a metric's unit or dimensions, or giving it none or other dimensions than the
# enrichment table does, passing the offline check while the publisher, which needs both, cannot start.
@pytest.mark.parametrize("change, problem", [
    (lambda metric: metric.pop("unit"), "the metric AnomalyDetectorEvaluations has a unit that is not a name"),
    (lambda metric: metric.update(unit=None),
     "the metric AnomalyDetectorEvaluations has dimensions but no unit, so it cannot be published"),
    (lambda metric: metric.pop("dimensions"),
     "the metric AnomalyDetectorEvaluations has dimensions that are not a list of names"),
    (lambda metric: metric.update(dimensions=[]),
     "the metric AnomalyDetectorEvaluations has dimensions that are not a list of names"),
    (lambda metric: metric.update(dimensions=None),
     "the metric AnomalyDetectorEvaluations has the dimensions None, where cloudwatch-otel-enrichment.json and its "
     "Resource name give ['AnomalyDetectorId', 'Workspace']"),
    (lambda metric: metric.update(dimensions=["Workspace"]),
     "the metric AnomalyDetectorEvaluations has the dimensions ['Workspace'], where cloudwatch-otel-enrichment.json "
     "and its Resource name give ['AnomalyDetectorId', 'Workspace']"),
])
def test_check_refuses_a_metric_without_the_unit_or_the_dimensions_its_sources_give(change, problem):
    document = r.build(page(), ENRICHMENT)
    change(next(metric for metric in document["metrics"] if metric["metric"] == "AnomalyDetectorEvaluations"))
    assert r.check(document, ENRICHMENT) == [problem]


def test_the_command_writes_and_verifies_the_file(tmp_path):
    output = tmp_path / "aps-cloudwatch-metrics.json"
    enrichment = tmp_path / "cloudwatch-otel-enrichment.json"
    enrichment.write_text(json.dumps(ENRICHMENT), encoding="utf-8")
    fetch = lambda url: page()
    assert r.main(["--output", str(output)], fetch=fetch, enrichment=enrichment) == 0
    assert json.loads(output.read_text(encoding="utf-8"))["metrics"][1]["dimensions"] == ["Workspace"]
    assert r.main(["--output", str(output), "--check"], enrichment=enrichment) == 0
    assert r.main(["--output", str(output), "--verify"], fetch=fetch, enrichment=enrichment) == 0
    renamed = lambda url: page(rows=USAGE + DETECTORS.replace("Units: Count", "Units: None"))
    assert r.main(["--output", str(output), "--verify"], fetch=renamed, enrichment=enrichment) == 1


def test_stale_compares_the_metrics_only():
    document = r.build(page(), ENRICHMENT)
    assert not r.stale(dict(document, _source={"retrieved": "2000-01-01"}), r.build(page(), ENRICHMENT))
    assert r.stale(document, r.build(page(rows=USAGE + DETECTORS), ENRICHMENT))


def test_the_rendered_file_reads_back_as_built():
    document = r.build(page(), ENRICHMENT)
    assert json.loads(r.render(document)) == document


def test_the_vendored_file_is_what_its_generator_writes():
    vendored = json.loads(r.OUTPUT.read_text(encoding="utf-8"))
    assert r.check(vendored, json.loads(r.ENRICHMENT.read_text(encoding="utf-8"))) == []
    assert r.render(vendored) == r.OUTPUT.read_text(encoding="utf-8")
    assert vendored["_source"]["generator"] == "tools/aws/regen_aps_cloudwatch_metrics.py"
    detectors = {metric["metric"]: metric for metric in vendored["metrics"] if metric["metric"].startswith("Anomaly")}
    assert set(detectors) == {"AnomalyDetectors", "AnomalyDetectorEvaluations", "AnomalyDetectorEvaluationFailures",
                              "AnomalyDetectorLastEvaluationDuration", "AnomalyDetectorMissedEvaluations"}
    assert all(metric["dimensions"] for metric in detectors.values())
