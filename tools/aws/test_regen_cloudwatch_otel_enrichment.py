#!/usr/bin/env python3
"""Tests for regen_cloudwatch_otel_enrichment.py, on pages in the CloudWatch user guide's markup."""
from __future__ import annotations

import json

import pytest

import regen_cloudwatch_otel_enrichment as r

SCOPE = ('<p>The <code class="code">AWS/SQS</code> namespace is published under the OpenTelemetry instrumentation scope '
         '<code class="code">cloudwatch.aws/sqs</code>. All enriched instruments use Delta temporality.</p>')
SUPPORT = ('<div class="itemizedlist"><ul class="itemizedlist"><li class="listitem"><p><code class="code">'
           'cloud.resource_id</code> enrichment: Supported</p></li><li class="listitem"><p><code class="code">tag.*'
           '</code> enrichment: Not supported</p></li></ul></div>')
HEAD = ('<thead><tr><th>Metric</th><th>OpenTelemetry metric</th><th>Instrument type</th>'
        '<th>Data point attributes</th></tr></thead>')
SENT = ('<tr><td tabindex="-1"><code class="code">NumberOfMessagesSent</code></td><td tabindex="-1"><code class="code">'
        'NumberOfMessagesSent</code></td><td tabindex="-1">Sum</td><td tabindex="-1"><code class="code">QueueName'
        '</code></td></tr>')
# A metric the page renames, listed with several dimension sets.
RENAMED = ('<tr><td tabindex="-1"><code class="code">4XXError</code></td><td tabindex="-1"><code class="code">'
           '4XXErrorByMethod</code></td><td tabindex="-1">Histogram</td><td tabindex="-1"><div class="itemizedlist">'
           '<ul class="itemizedlist"><li class="listitem"><p><code class="code">ApiName</code>, <code class="code">'
           'Stage</code></p></li><li class="listitem"><p><code class="code">ApiName</code></p></li></ul></div></td>'
           '</tr>')
# A name the page splits with a bare span, and an empty cell: the set of no dimension.
SPLIT = ('<tr><td tabindex="-1"><code class="code">ReadThrottleEventsByIn<span>d</span>ex</code></td><td tabindex="-1">'
         '<code class="code">ReadThrottleEventsByIn<span>d</span>ex</code></td><td tabindex="-1">Sum</td>'
         '<td tabindex="-1"></td></tr>')


def resource(*rows: str, support: str = SUPPORT, head: str = HEAD, name: str = "AWS::SQS::Queue") -> str:
    return (f'<h3 id="otel-enrichment-aws-sqs-queue">{name}</h3>{support}<div class="table-container"><table id="d0e1">'
            f'{head}{"".join(rows)}</table></div>')


def page(*resources: str, scope: str = SCOPE, section: str = "otel-enrichment-ns-aws-sqs") -> str:
    body = "".join(resources) if resources else resource(SENT)
    return (f'<div id="main-col-body"><h1>Supported resources and metrics</h1><h2 id="{section}">AWS/SQS</h2>{scope}'
            f'{body}</div><div id="main-col-footer"><h2 id="otel-enrichment-ns-footer">Footer</h2></div>')


def test_each_section_is_copied_with_its_scope_resources_and_rows():
    assert r.build(page(resource(SENT, RENAMED, SPLIT)))["namespaces"] == {"AWS/SQS": {
        "scope": "cloudwatch.aws/sqs",
        "resources": [{"resource": "AWS::SQS::Queue", "resourceId": True, "tags": False, "metrics": [
            {"metric": "NumberOfMessagesSent", "instrument": "Sum", "dimensionSets": [["QueueName"]]},
            {"metric": "4XXError", "otelName": "4XXErrorByMethod", "instrument": "Histogram",
             "dimensionSets": [["ApiName", "Stage"], ["ApiName"]]},
            {"metric": "ReadThrottleEventsByIndex", "instrument": "Sum", "dimensionSets": [[]]}]}]}}


def test_every_resource_of_a_namespace_is_read():
    second = resource(SENT, name="AWS::SNS::Topic")
    assert [entry["resource"] for entry in r.build(page(resource(SENT), second))["namespaces"]["AWS/SQS"]
            ["resources"]] == ["AWS::SQS::Queue", "AWS::SNS::Topic"]


@pytest.mark.parametrize("built, problem", [
    (page(section="otel-enrichment-sqs"), "has no namespace sections"),
    (page(scope=SCOPE.replace("All enriched", "Enriched")), "instrumentation scope as it did"),
    (page(scope=SCOPE.replace("AWS/SQS", "AWS/SNS")), "instrumentation scope as it did"),
    (page("<p>No resources.</p>"), "lists no resource"),
    (page(resource(SENT, support=SUPPORT.replace("Not supported", "Partly"))), "which is not whether"),
    (page(resource(SENT, support=SUPPORT.replace("tag.*", "cloud.resource_id"))), "which is not whether"),
    (page(resource(SENT, support="")), "whether AWS/SQS AWS::SQS::Queue's ARN and tags"),
    (page(resource(SENT, head=HEAD.replace("Instrument type", "Type"))), "heads AWS/SQS"),
    (page(resource(SENT.replace(">Sum<", ">Gauge<"))), "a Sum or Histogram"),
    (page(resource(SENT.replace('<code class="code">NumberOfMessagesSent</code></td><td',
                                'NumberOfMessagesSent</td><td', 1))), "a Sum or Histogram"),
    (page(resource(SENT.replace('<code class="code">QueueName</code>', "QueueName"))),
     "which are not dimension names"),
    (page(resource()), "lists no metric"),
    (page(resource(SENT).replace("<table", "<div")), "has no metric table"),
    (page(resource(SENT) + '<div class="table-container"><table id="d0e2">' + HEAD + RENAMED + "</table></div>"),
     "has 2 metric tables for AWS/SQS AWS::SQS::Queue, not one"),
])
def test_a_reworded_page_is_refused(built, problem):
    with pytest.raises(ValueError, match=problem):
        r.build(built)


def test_stale_compares_everything_but_the_date():
    built = r.build(page())
    assert not r.stale(dict(built, _source={"retrieved": "2000-01-01"}), page())
    assert r.stale(built, page(resource(SENT.replace(">Sum<", ">Histogram<"))))


def test_check_names_a_metric_without_its_instrument_or_dimension_sets():
    built = r.build(page())
    assert r.check(built) == []
    built["namespaces"]["AWS/SQS"]["resources"][0]["metrics"][0]["dimensionSets"] = []
    assert r.check(built) == ["AWS/SQS AWS::SQS::Queue has a metric without its instrument type or dimension sets"]
    assert r.check({"namespaces": {}}) == ["the file lists no namespace"]


def test_the_rendered_file_reads_back_as_built():
    built = r.build(page(resource(SENT, RENAMED, SPLIT)))
    assert json.loads(r.render(built)) == built


def test_the_vendored_file_is_what_its_generator_writes():
    vendored = json.loads(r.OUTPUT.read_text(encoding="utf-8"))
    assert r.check(vendored) == []
    assert r.render(vendored) == r.OUTPUT.read_text(encoding="utf-8")
    assert vendored["_source"]["generator"] == "tools/aws/regen_cloudwatch_otel_enrichment.py"
    sqs = vendored["namespaces"]["AWS/SQS"]
    assert sqs["scope"] == "cloudwatch.aws/sqs"
    assert {"metric": "NumberOfMessagesSent", "instrument": "Sum", "dimensionSets": [["QueueName"]]} in \
        sqs["resources"][0]["metrics"]
