#!/usr/bin/env python3
"""Tests for regen_elasticache_otel_metrics.py, on pages in the ElastiCache user guide's markup."""
from __future__ import annotations

import json

import pytest

import regen_elasticache_otel_metrics as r

NONE = "\u2014"
SCOPE_HEAD = "<thead><tr><th>PromQL label</th><th>Example value</th><th>Description</th></tr></thead>"
SCOPE_ROWS = ('<tr><td tabindex="-1"><code class="code">@instrumentation.@name</code></td><td tabindex="-1"><code '
              'class="code">cloudwatch.aws/elasticache</code></td><td tabindex="-1">The name.</td></tr>'
              '<tr><td tabindex="-1"><code class="code">@instrumentation.@version</code></td><td tabindex="-1"><code '
              'class="code">1.0.0</code></td><td tabindex="-1">The version.</td></tr>'
              '<tr><td tabindex="-1"><code class="code">@instrumentation.cloudwatch.solution</code></td><td '
              'tabindex="-1"><code class="code">vended</code> | <code class="code">detailed</code></td><td '
              'tabindex="-1">The tier.</td></tr>')
ENGINE_HEAD = ("<thead><tr><th>Metric</th><th>Tier</th><th>Type</th><th>Unit</th><th>INFO field</th>"
               "<th>Additional attributes</th><th>Description</th></tr></thead>")
HOST_HEAD = ("<thead><tr><th>Metric</th><th>Tier</th><th>Type</th><th>Unit</th><th>Additional attributes</th>"
             "<th>Description</th></tr></thead>")
CONNECTED = ('<tr><td tabindex="-1"><code class="code">valkey.clients.connected</code></td><td tabindex="-1">Vended'
             '</td><td tabindex="-1">UpDownCounter</td><td tabindex="-1"><code class="code"><span>{</span>client}'
             '</code></td><td tabindex="-1"><code class="code">connected_clients</code></td><td tabindex="-1">'
             f'{NONE}</td><td tabindex="-1">The clients.</td></tr>')
CALLS = ('<tr><td tabindex="-1"><code class="code">valkey.command.calls</code></td><td tabindex="-1">Detailed only'
         '</td><td tabindex="-1">Counter</td><td tabindex="-1"><code class="code"><span>{</span>call}</code></td><td '
         'tabindex="-1"><code class="code">cmdstat_&lt;command&gt;: calls</code></td><td tabindex="-1"><code '
         'class="code">valkey.command</code>, <code class="code">valkey.command.type</code></td><td tabindex="-1">'
         'The calls.</td></tr>')
THROTTLED = ('<tr><td tabindex="-1"><code class="code">valkey.throttling.active</code></td><td tabindex="-1">Vended'
             '</td><td tabindex="-1">Gauge</td><td tabindex="-1"><code class="code"><span>{</span>state}</code></td>'
             f'<td tabindex="-1">{NONE}</td><td tabindex="-1">{NONE}</td><td tabindex="-1">Throttled.</td></tr>')
MEMORY = ('<tr><td tabindex="-1"><code class="code">system.memory.usage</code></td><td tabindex="-1">Vended</td><td '
          'tabindex="-1">UpDownCounter</td><td tabindex="-1"><code class="code">By</code></td><td tabindex="-1"><code '
          'class="code">system.memory.state</code> = <code class="code">free</code></td><td tabindex="-1">Memory.</td>'
          '</tr>')
TYPES = ('<thead><tr><th>Attribute</th><th>Values</th><th>Description</th></tr></thead><tr><td tabindex="-1"><code '
         'class="code">valkey.command.type</code></td><td tabindex="-1"><code class="code">read</code> | <code '
         'class="code">write</code></td><td tabindex="-1">Reads or writes.</td></tr><tr><td tabindex="-1"><code '
         'class="code">valkey.command.category</code></td><td tabindex="-1"><code class="code">string</code>, <code '
         'class="code">sortedset</code></td><td tabindex="-1">The group.</td></tr>')
REASONS = ('<p>The <code class="code">valkey.acl.denied.reason</code> attribute takes one of the following values.</p>'
           '<table id="d0e3"><thead><tr><th>Value</th><th>Description</th></tr></thead><tr><td tabindex="-1"><code '
           'class="code">auth</code></td><td tabindex="-1">Authentication failures.</td></tr></table>')


VALKEY_HEAD = ("<thead><tr><th>Instance type</th><th>Minimum supported Valkey version</th><th>Enhanced I/O</th>"
               "<th>Baseline bandwidth (Gbps)</th><th>Burst bandwidth (Gbps)</th><th>Memory (GiB)</th></tr></thead>")
LARGE = ('<tr><td tabindex="-1">cache.m8g.large</td><td tabindex="-1">7.2</td><td tabindex="-1">Yes</td>'
         '<td tabindex="-1">0.937</td><td tabindex="-1">12.5</td><td tabindex="-1">6.79</td></tr>')
EIGHT = ('<tr><td tabindex="-1">cache.m8g.8xlarge</td><td tabindex="-1">7.2</td><td tabindex="-1">Yes</td>'
         '<td tabindex="-1">15</td><td tabindex="-1">N/A</td><td tabindex="-1">124.65</td></tr>')


def table(head: str, *rows: str) -> str:
    return f'<div class="table-container"><table id="d0e1">{head}{"".join(rows)}</table></div>'


def area(name: str, *tables: str) -> str:
    return f'<h3 id="otel-metrics-reference.metrics.{name}">{name.title()}</h3>{"".join(tables)}'


def page(*areas: str, scope: str = table(SCOPE_HEAD, SCOPE_ROWS)) -> str:
    body = "".join(areas) if areas else area("clients", table(ENGINE_HEAD, CONNECTED))
    return ('<div id="main-col-body"><h1>OpenTelemetry metrics reference</h1>'
            '<h2 id="otel-metrics-reference.common-attributes">Common attributes</h2>'
            '<h3 id="otel-metrics-reference.common-attributes.instrumentation-scope-attributes">Scope</h3>'
            f'{scope}<h3 id="otel-metrics-reference.common-attributes.datapoint-attributes">Datapoint</h3>'
            f'<h2 id="otel-metrics-reference.metrics">Metrics</h2><p>The metrics.</p>{body}</div>'
            '<div id="main-col-footer"><h2 id="otel-metrics-reference.footer">Footer</h2></div>')


def nodes(*tables: str) -> str:
    """A node types page whose Valkey section holds the tables, a Memcached section before it that is not read."""
    body = "".join(tables) if tables else table(VALKEY_HEAD, LARGE)
    memcached = table(VALKEY_HEAD.replace("Valkey", "Memcached"), LARGE.replace(">0.937<", ">20<"))
    return ('<div id="main-col-body"><h1>Supported node types</h1>'
            f'<h2 id="CacheNodes.CurrentGen-Memcached">Current Generation (Memcached)</h2>{memcached}'
            f'<h2 id="CacheNodes.CurrentGen-Valkey">Current Generation (Valkey)</h2><p><b>General</b></p>{body}'
            f'<h2 id="CacheNodes.CurrentGen-Redis">Current Generation (Redis OSS)</h2>{memcached}</div>'
            '<div id="main-col-footer"><h2 id="CacheNodes.footer">Footer</h2></div>')


def test_each_row_is_copied_with_its_tier_type_unit_info_field_and_attributes():
    built = r.build(page(area("clients", table(ENGINE_HEAD, CONNECTED, CALLS, THROTTLED), table(TYPES), REASONS),
                         area("host-memory", table(HOST_HEAD, MEMORY))), nodes())
    assert built["scope"] == {"name": "cloudwatch.aws/elasticache", "version": "1.0.0"}
    assert built["metrics"] == [
        {"metric": "valkey.clients.connected", "tier": "Vended", "type": "UpDownCounter", "unit": "{client}",
         "infoField": "connected_clients", "attributes": []},
        {"metric": "valkey.command.calls", "tier": "Detailed only", "type": "Counter", "unit": "{call}",
         "infoField": "cmdstat_<command>: calls",
         "attributes": [{"name": "valkey.command"}, {"name": "valkey.command.type"}]},
        {"metric": "valkey.throttling.active", "tier": "Vended", "type": "Gauge", "unit": "{state}",
         "infoField": None, "attributes": []},
        {"metric": "system.memory.usage", "tier": "Vended", "type": "UpDownCounter", "unit": "By",
         "infoField": None, "attributes": [{"name": "system.memory.state", "value": "free"}]}]
    assert built["attributeValues"] == {"valkey.command.type": ["read", "write"],
                                        "valkey.command.category": ["string", "sortedset"],
                                        "valkey.acl.denied.reason": ["auth"]}


@pytest.mark.parametrize("built, problem", [
    (page(scope=""), "no longer gives the instrumentation scope's name and version"),
    (page(scope=table(SCOPE_HEAD.replace("Example value", "Value"), SCOPE_ROWS)), "heads the instrumentation scope"),
    (page(scope=table(SCOPE_HEAD, SCOPE_ROWS.replace('<code class="code">1.0.0</code>', "1.0.0"))),
     "which is not one value"),
    (page().replace('id="otel-metrics-reference.metrics"', 'id="otel-metrics"'), "has no Metrics section"),
    (page("<p>No areas.</p>"), "has no metric areas"),
    (page(area("clients", table(TYPES))), "has no metric table first in Clients"),
    (page(area("clients", table(ENGINE_HEAD))), "has an empty table in Clients"),
    (page(area("clients", table(ENGINE_HEAD, CONNECTED.replace(">Vended<", ">Free<")))), "with its tier, type"),
    (page(area("clients", table(ENGINE_HEAD, CONNECTED.replace(">UpDownCounter<", ">Sum<")))), "with its tier, type"),
    (page(area("clients", table(HOST_HEAD, CONNECTED))), "with its tier, type"),
    (page(area("clients", table(ENGINE_HEAD, CONNECTED.replace('<code class="code">connected_clients</code>',
                                                               "connected_clients")))), "which is not one field"),
    (page(area("clients", table(ENGINE_HEAD, CALLS.replace('<code class="code">valkey.command</code>, ',
                                                           "valkey.command, ")))), "which are not attribute names"),
    (page(area("clients", table(ENGINE_HEAD, CONNECTED, CONNECTED))), "lists a metric twice"),
    (page(area("clients", table(ENGINE_HEAD, CONNECTED), table(TYPES.replace(" | ", " or ")))), "which are not values"),
    (page(area("clients", table(ENGINE_HEAD, CONNECTED), table(TYPES), table(TYPES))), "lists the values of"),
    (page(area("clients", table(ENGINE_HEAD, CONNECTED), REASONS.replace("takes one of", "takes"))),
     "does not name its attribute"),
    (page(area("clients", table(ENGINE_HEAD, CONNECTED),
               table("<thead><tr><th>Name</th><th>Description</th></tr></thead><tr><td>a</td><td>b</td></tr>"))),
     "which is not a metric or attribute values table"),
])
def test_a_reworded_page_is_refused(built, problem):
    with pytest.raises(ValueError, match=problem):
        r.build(built, nodes())


def test_each_valkey_node_types_baseline_is_copied_in_gbps_and_no_other_engines():
    built = r.build(page(), nodes(table(VALKEY_HEAD, LARGE), table(VALKEY_HEAD, EIGHT)))
    assert built["baselineBandwidthGbps"] == {"cache.m8g.large": 0.937, "cache.m8g.8xlarge": 15}


@pytest.mark.parametrize("node_types, problem", [
    (nodes().replace('id="CacheNodes.CurrentGen-Valkey"', 'id="valkey"'), "has no Current Generation"),
    (nodes("<p>None.</p>"), "has no Valkey node type table"),
    (nodes(table(VALKEY_HEAD.replace("Baseline bandwidth", "Bandwidth"), LARGE)), "without its Instance type"),
    (nodes(table(VALKEY_HEAD)), "without its Instance type"),
    (nodes(table(VALKEY_HEAD, LARGE.replace(">0.937<", ">Up to 10<"))), "which is not a node type with its"),
    (nodes(table(VALKEY_HEAD, LARGE.replace(">cache.m8g.large<", ">m8g.large<"))), "which is not a node type with"),
    (nodes(table(VALKEY_HEAD, LARGE), table(VALKEY_HEAD, LARGE)), "lists cache.m8g.large twice"),
])
def test_a_reworded_node_types_page_is_refused(node_types, problem):
    with pytest.raises(ValueError, match=problem):
        r.build(page(), node_types)


def test_stale_compares_everything_but_the_date():
    built = r.build(page(), nodes())
    assert not r.stale(dict(built, _source={"retrieved": "2000-01-01"}), page(), nodes())
    assert r.stale(built, page(area("clients", table(ENGINE_HEAD, CONNECTED.replace(">Vended<", ">Detailed only<")))),
                   nodes())
    assert r.stale(built, page(), nodes(table(VALKEY_HEAD, LARGE.replace(">0.937<", ">1.0<"))))


def test_check_names_a_row_without_its_tier_type_unit_or_attributes():
    built = r.build(page(), nodes())
    assert r.check(built) == []
    built["metrics"][0]["tier"] = "Free"
    assert r.check(built) == ["valkey.clients.connected is not a metric with its tier, type, unit, INFO field and "
                              "attributes"]
    assert r.check({"scope": {"name": "n", "version": "v"}, "metrics": []}) == ["the file lists no metric"]
    assert r.check(dict(r.build(page(), nodes()), scope={})) == [
        "the file gives no instrumentation scope name and version"]
    assert r.check(dict(r.build(page(), nodes()), baselineBandwidthGbps={"cache.m8g.large": "0.937"})) == [
        "the file does not give each node type's baseline bandwidth"]


def test_the_rendered_file_reads_back_as_built():
    built = r.build(page(area("clients", table(ENGINE_HEAD, CONNECTED, CALLS), table(TYPES), REASONS)), nodes())
    assert json.loads(r.render(built)) == built


def test_the_vendored_file_is_what_its_generator_writes():
    vendored = json.loads(r.OUTPUT.read_text(encoding="utf-8"))
    assert r.check(vendored) == []
    assert r.render(vendored) == r.OUTPUT.read_text(encoding="utf-8")
    assert vendored["_source"]["generator"] == "tools/aws/regen_elasticache_otel_metrics.py"
    assert vendored["scope"] == {"name": "cloudwatch.aws/elasticache", "version": "1.0.0"}
    assert {"metric": "valkey.memory.used", "tier": "Vended", "type": "UpDownCounter", "unit": "By",
            "infoField": "used_memory", "attributes": []} in vendored["metrics"]
    assert vendored["baselineBandwidthGbps"]["cache.r7g.large"] == 0.937
    assert vendored["baselineBandwidthGbps"]["cache.r5.12xlarge"] == 12
