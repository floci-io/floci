#!/usr/bin/env python3
"""Tests for fetch_cloudwatch_dataset_events.py, on pages in the Amazon CloudWatch user guide's markup."""
from __future__ import annotations

import pytest

import fetch_cloudwatch_dataset_events as f


def row(event: str, resource_type: str, qualifier: str = "") -> str:
    return (f'<tr><td tabindex="-1"><p><code class="code">{event}</code>{qualifier}</p></td>'
            f'<td tabindex="-1"><p><code class="code">{resource_type}</code></p></td></tr>')


OTLP = " (metrics sent through the OpenTelemetry Protocol (OTLP) endpoint)"
ROWS = [row("PutMetricData", "AWS::CloudWatch::Metric"),
        row("PutMetricData", "AWS::CloudWatch::Dataset", OTLP),
        row("QueryMetrics", "AWS::CloudWatch::Dataset"),
        row("PutOtelProfiles", "AWS::CloudWatch::Dataset",
            " (profile data sent through the OpenTelemetry Protocol (OTLP) endpoint)")]
NOTE = ('<div class="awsdocs-note"><div class="awsdocs-note-text"><p>CloudTrail records OTLP metric requests as '
        '<code class="code">PutMetricData</code> events under the <code class="code">AWS::CloudWatch::Dataset</code> '
        'resource type.</p></div></div>')
EXAMPLE_EVENT = ('<span>{</span>"eventName": "PutMetricData", '
                 '"additionalEventData": <span>{</span>"protocol": "OTLP"}, '
                 '"resources": [<span>{</span>"type": "AWS::CloudWatch::Dataset", '
                 '"ARN": "arn:aws:cloudwatch:us-east-1:111122223333:dataset/default"}]}')


def example(event: str = EXAMPLE_EVENT, operation: str = "PutMetricData") -> str:
    return (f'<p>The following is an example of a CloudTrail event for a <code class="code">{operation}</code> '
            f'operation for metrics that were sent using the OpenTelemetry Protocol (OTLP).</p>'
            f'<pre class="programlisting"><div class="code-btn-container"></div><!--DEBUG: cli (json)-->'
            f'<code class="json ">{event}</code></pre>')


def events_page(rows: list[str] = ROWS, headers: tuple[str, ...] = ("Data event", "Data resource type"),
                note: str = NOTE, sample: str | None = None) -> str:
    return (f'<h2 id="CloudWatch-data-plane-events">CloudWatch data events in CloudTrail</h2>'
            f'<p>CloudTrail logs each data event under one of two CloudWatch data resource types.</p>'
            f'<table id="d0e1"><thead><tr>{"".join(f"<th>{header}</th>" for header in headers)}</tr></thead>'
            f'{"".join(rows)}</table>{note}{example() if sample is None else sample}'
            f'<h2 id="cw_recommendations_info_in_ct">CloudWatch Recommendations information in CloudTrail</h2>'
            f'<div class="awsdocs-note"><div class="awsdocs-note-text"><p>Another section.</p></div></div>')


def placeholder(name: str) -> str:
    return f'<code class="replaceable"><span>{{</span>{name}}}</code>'


ARN_FORMAT = (f'<p><code class="code">arn:{placeholder("partition")}:cloudwatch:{placeholder("region")}:'
              f'{placeholder("account-id")}:dataset/default</code></p>')
ONLY = ('<p>OTel metrics are stored in a resource called a Dataset. The <code class="code">default</code> dataset is '
        'the only supported dataset. You can\'t create additional datasets.</p>')


def dataset_page(only: str = ONLY, arn_format: str = ARN_FORMAT) -> str:
    return (f'<h2 id="cmk-encryption-dataset-overview">What is a CloudWatch Dataset</h2>{only}'
            f'<p>The dataset ARN has the following format:</p>{arn_format}<h2 id="next">Options</h2>{arn_format}')


ENDPOINT_URL = 'https://monitoring.<code class="replaceable">region</code>.amazonaws.com/v1/metrics'
PERMISSION = ('<p>The identity sending metrics needs the <code class="code">cloudwatch:PutMetricData</code> '
              'permission.\n      For SigV4 authentication, attach the following policy:</p>')


def endpoint_page(url: str = ENDPOINT_URL, permission: str = PERMISSION) -> str:
    return (f'<h2 id="metrics-otel-send-endpoint">CloudWatch OTLP endpoint</h2>'
            f'<p>Send metrics to the CloudWatch OTLP endpoint in your Region:</p>'
            f'<pre class="programlisting"><code class="nohighlight">{url}</code></pre>'
            f'<h2 id="metrics-otel-send-quickstart">Quick start</h2>'
            f'<h2 id="metrics-otel-send-iam">IAM permissions required</h2>{permission}'
            f'<h2 id="metrics-otel-send-verify">Verify metrics are arriving</h2>')


def test_every_row_of_the_table_is_copied_with_what_it_is_sent_through_where_the_page_qualifies_it():
    built = f.build(events_page(), dataset_page(), endpoint_page())
    assert built["events"] == [
        {"event": "PutMetricData", "resourceType": "AWS::CloudWatch::Metric"},
        {"event": "PutMetricData", "sent": "metrics", "through": "OTLP endpoint",
         "resourceType": "AWS::CloudWatch::Dataset"},
        {"event": "QueryMetrics", "resourceType": "AWS::CloudWatch::Dataset"},
        {"event": "PutOtelProfiles", "sent": "profile data", "through": "OTLP endpoint",
         "resourceType": "AWS::CloudWatch::Dataset"}]
    # The notes of the section alone, not the next one's.
    assert built["notes"] == ["CloudTrail records OTLP metric requests as PutMetricData events under the "
                              "AWS::CloudWatch::Dataset resource type."]


def test_the_example_event_of_metrics_sent_through_the_otlp_endpoint_gives_the_dataset_it_records():
    assert f.build(events_page(), dataset_page(), endpoint_page())["example"] == {
        "sentence": "The following is an example of a CloudTrail event for a PutMetricData operation for metrics "
                    "that were sent using the OpenTelemetry Protocol (OTLP).",
        "eventName": "PutMetricData", "additionalEventData": {"protocol": "OTLP"},
        "resources": [{"type": "AWS::CloudWatch::Dataset",
                       "ARN": "arn:aws:cloudwatch:us-east-1:111122223333:dataset/default"}]}


def test_the_one_supported_dataset_and_the_otlp_endpoint_are_read_as_the_pages_give_them():
    built = f.build(events_page(), dataset_page(), endpoint_page())
    assert built["dataset"] == {
        "sentence": "OTel metrics are stored in a resource called a Dataset. The default dataset is the only "
                    "supported dataset. You can't create additional datasets.",
        "id": "default", "arnFormat": "arn:{partition}:cloudwatch:{region}:{account-id}:dataset/default"}
    assert built["endpoint"] == {
        "sentence": "Send metrics to the CloudWatch OTLP endpoint in your Region:",
        "url": "https://monitoring.{region}.amazonaws.com/v1/metrics", "endpointPrefix": "monitoring",
        "path": "/v1/metrics", "sent": "metrics",
        "permission": "The identity sending metrics needs the cloudwatch:PutMetricData permission.",
        "action": "cloudwatch:PutMetricData"}


def test_a_table_whose_layout_or_wording_changed_is_refused():
    with pytest.raises(ValueError, match="has no section"):
        f.build(events_page().replace("CloudWatch data events in CloudTrail", "Data events"), dataset_page(),
                endpoint_page())
    with pytest.raises(ValueError, match="columns are"):
        f.build(events_page(headers=("Event", "Type")), dataset_page(), endpoint_page())
    with pytest.raises(ValueError, match="which is not an event and a CloudWatch resource type"):
        f.build(events_page([row("QueryMetrics", "AWS::Logs::LogGroup")]), dataset_page(), endpoint_page())
    with pytest.raises(ValueError, match="which says nothing is sent through the OTLP endpoint"):
        f.build(events_page([row("PutMetricData", "AWS::CloudWatch::Dataset", " (metrics sent by the agent)")]),
                dataset_page(), endpoint_page())
    with pytest.raises(ValueError, match="gives no rows"):
        f.build(events_page([]), dataset_page(), endpoint_page())
    with pytest.raises(ValueError, match="gives no note"):
        f.build(events_page(note=""), dataset_page(), endpoint_page())


def test_an_example_event_that_changed_is_refused():
    with pytest.raises(ValueError, match="gives no example event"):
        f.build(events_page(sample="<p>No example.</p>"), dataset_page(), endpoint_page())
    with pytest.raises(ValueError, match="is not JSON"):
        f.build(events_page(sample=example("{not json")), dataset_page(), endpoint_page())
    with pytest.raises(ValueError, match="names no PutMetricData event with resources"):
        f.build(events_page(sample=example(EXAMPLE_EVENT.replace('"resources": [', '"resource": ['))),
                dataset_page(), endpoint_page())
    with pytest.raises(ValueError, match="names no QueryMetrics event with resources"):
        f.build(events_page(sample=example(operation="QueryMetrics")), dataset_page(), endpoint_page())


def test_a_dataset_page_that_says_otherwise_is_refused():
    with pytest.raises(ValueError, match="which one dataset is supported"):
        f.build(events_page(), dataset_page(only="<p>Datasets hold OTel metrics.</p>"), endpoint_page())
    # The ARN's format naming another dataset than the one said to be supported.
    with pytest.raises(ValueError, match="which one dataset is supported"):
        f.build(events_page(), dataset_page(arn_format=ARN_FORMAT.replace("dataset/default", "dataset/main")),
                endpoint_page())


def test_an_endpoint_page_that_says_otherwise_is_refused():
    with pytest.raises(ValueError, match="the one OTLP endpoint metrics are sent to"):
        f.build(events_page(), dataset_page(), endpoint_page(url="https://example.com/v1/metrics"))
    with pytest.raises(ValueError, match="which permission sending metrics needs"):
        f.build(events_page(), dataset_page(), endpoint_page(permission="<p>Attach a policy.</p>"))
    with pytest.raises(ValueError, match="which permission sending metrics needs"):
        f.build(events_page(), dataset_page(), endpoint_page(permission=PERMISSION.replace("metrics", "logs")))


def test_the_file_is_stale_when_a_page_says_something_else():
    vendored = f.build(events_page(), dataset_page(), endpoint_page())
    assert not f.stale(vendored, events_page(), dataset_page(), endpoint_page())
    assert f.stale(vendored, events_page(ROWS[:2]), dataset_page(), endpoint_page())
    assert f.stale(vendored, events_page(), dataset_page(), endpoint_page(
        url=ENDPOINT_URL.replace("/v1/metrics", "/v2/metrics")))
    # The date it was read on alone is no change.
    vendored["_source"]["retrieved"] = "2000-01-01"
    assert not f.stale(vendored, events_page(), dataset_page(), endpoint_page())


def test_verify_fails_on_a_stale_file_and_cannot_run_without_the_guide(tmp_path, monkeypatch, capsys):
    served = {f.EVENTS_PAGE: events_page(), f.DATASET_PAGE: dataset_page(), f.ENDPOINT_PAGE: endpoint_page()}
    output = tmp_path / "cloudwatch-dataset-events.json"
    monkeypatch.setattr(f, "OUTPUT", output)
    monkeypatch.setattr(f, "REPO_ROOT", tmp_path)
    assert f.main([], fetch=served.__getitem__) == 0
    assert f.main(["--verify"], fetch=served.__getitem__) == 0
    served[f.EVENTS_PAGE] = events_page(ROWS[:2])
    assert f.main(["--verify"], fetch=served.__getitem__) == 1

    def unreachable(url: str) -> str:
        raise OSError("unreachable")
    assert f.main(["--verify"], fetch=unreachable) == 2
    assert "could not read the Amazon CloudWatch user guide" in capsys.readouterr().err
