#!/usr/bin/env python3
"""Regenerate src/main/resources/aws/elasticache-otel-metrics.json, the OpenTelemetry metrics ElastiCache emits for
node-based Valkey replication groups, from the ElastiCache user guide's "OpenTelemetry metrics reference for Amazon
ElastiCache" page, and the baseline bandwidth of each node type, from its "Supported node types" page.

The page gives the instrumentation scope the metrics are emitted under, as the scope's PromQL labels:

    PromQL label              Example value                Description
    @instrumentation.@name    cloudwatch.aws/elasticache   The instrumentation scope name.

and, in its "Metrics" section, one table of metrics per area, those the cache engine reports with the INFO field each
is collected from and those the host reports without one:

    Metric                     Tier     Type           Unit       INFO field          Additional attributes   ...
    valkey.clients.connected   Vended   UpDownCounter  {client}   connected_clients   -

    https://docs.aws.amazon.com/AmazonElastiCache/latest/dg/otel-metrics-reference.html

An additional attribute is named, or named with the one value it takes (`system.memory.state` = `free`). The values an
attribute takes are listed in tables of their own: an Attribute, Values and Description table, or a Value and
Description table that the paragraph before it names the attribute of ("The `valkey.acl.denied.reason` attribute takes
one of the following values.").

This script copies the scope's name and version, each metric row with its tier, type, unit, INFO field (null for a
host metric and for a "-" cell) and additional attributes, and each attribute's values, as the page gives them.

`system.network.bandwidth.limit` is "The baseline network bandwidth for the node's instance type", which the node
types page gives in its "Current Generation (Valkey)" section, one table per family:

    Instance type     Minimum supported Valkey version   ...   Baseline bandwidth (Gbps)   Burst bandwidth (Gbps)   ...
    cache.m8g.large   7.2                                ...   0.937                       12.5                     ...

    https://docs.aws.amazon.com/AmazonElastiCache/latest/dg/CacheNodes.SupportedTypes.html

Only the Valkey section is read, the engine that emits the metric: the Memcached section gives cache.r5.12xlarge 20
Gbps where the Valkey and Redis OSS sections give 12. Each node type's baseline is copied in Gbps, as the page gives it.

A section, table or row worded otherwise is refused, so a reworded page fails rather than dropping a metric or a node
type. Nothing in the output is written by hand.

The pages are live rather than a pinned dependency, so `--check` is offline and reads the vendored file's shape, and
`--verify` reads the pages again.

Run from anywhere in the repo:
    python3 tools/aws/regen_elasticache_otel_metrics.py           # rewrite the vendored file (online)
    python3 tools/aws/regen_elasticache_otel_metrics.py --check   # offline: the vendored file is well formed
    python3 tools/aws/regen_elasticache_otel_metrics.py --verify  # online: the file still says what the page does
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
OUTPUT = REPO_ROOT / "src/main/resources/aws/elasticache-otel-metrics.json"
PAGE = "https://docs.aws.amazon.com/AmazonElastiCache/latest/dg/otel-metrics-reference.html"
NODE_TYPES_PAGE = "https://docs.aws.amazon.com/AmazonElastiCache/latest/dg/CacheNodes.SupportedTypes.html"
VALKEY_NODE_TYPES_SECTION = "CacheNodes.CurrentGen-Valkey"
NODE_TYPE_COLUMN = "Instance type"
BASELINE_COLUMN = "Baseline bandwidth (Gbps)"
NODE_TYPE_RE = re.compile(r"^cache\.[a-z0-9-]+\.[a-z0-9]+$")
GBPS_RE = re.compile(r"^\d+(?:\.\d+)?$")
FETCH_TIMEOUT_SECONDS = 60

SCOPE_SECTION = "otel-metrics-reference.common-attributes.instrumentation-scope-attributes"
METRICS_SECTION = "otel-metrics-reference.metrics"
SCOPE_HEADER = ["PromQL label", "Example value", "Description"]
SCOPE_LABELS = {"@instrumentation.@name": "name", "@instrumentation.@version": "version"}
ENGINE_HEADER = ["Metric", "Tier", "Type", "Unit", "INFO field", "Additional attributes", "Description"]
HOST_HEADER = ["Metric", "Tier", "Type", "Unit", "Additional attributes", "Description"]
ATTRIBUTE_HEADER = ["Attribute", "Values", "Description"]
VALUE_HEADER = ["Value", "Description"]
TIERS = ("Vended", "Detailed only")
TYPES = ("Counter", "UpDownCounter", "Gauge", "ExponentialHistogram")
# The mark a cell without a value holds.
NONE = "\u2014"
CODE_RE = re.compile(r'<code class="code">((?:[^<]|</?span>)+)</code>')
# One code span, the whole cell.
ONE_CODE_RE = re.compile(r'^<code class="code">((?:[^<]|</?span>)+)</code>$')
# Attributes: names as code, separated by commas, or one name with the one value it takes.
NAMES_RE = re.compile(r'^<code class="code">[^<]+</code>(?:, <code class="code">[^<]+</code>)*$')
FIXED_RE = re.compile(r'^<code class="code">(?P<name>[^<]+)</code> = <code class="code">(?P<value>[^<]+)</code>$')
# Values: as code, separated by commas or by bars.
VALUES_RE = re.compile(r'^<code class="code">[^<]+</code>(?:(?:, | \| )<code class="code">[^<]+</code>)*$')
VALUES_OF_RE = re.compile(r"^The (?P<name>\S+) attribute takes one of the following values\.$")


def text(fragment: str) -> str:
    """A fragment of a page as text, spaces collapsed, and none left before a mark an inline tag ends ahead of."""
    collapsed = re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", " ", fragment))).strip()
    return re.sub(r" (?=[.,;:)}])", "", re.sub(r"(?<=[{(]) ", "", collapsed))


def code(cell: str) -> str | None:
    """The cell's text when the cell is one code span, the page's bare spans read through; None otherwise."""
    found = ONE_CODE_RE.match(cell.strip())
    return html.unescape(re.sub(r"</?span>", "", found.group(1))) if found else None


def section(page: str, section_id: str, heading: str, url: str = PAGE) -> str:
    """The markup of the section whose heading carries the id, up to the next heading of its level or the page's end."""
    body = page.split('<div id="main-col-footer"', 1)[0]
    found = re.search(r'<(?P<level>h[23]) id="' + re.escape(section_id) + r'"[^>]*>.*?</(?P=level)>', body, re.S)
    if found is None:
        raise ValueError(f"{url} has no {heading} section: its layout changed")
    rest = body[found.end():]
    following = re.search(r"<h[2" + ("3" if found.group("level") == "h3" else "") + r"]\b", rest)
    return rest[:following.start()] if following else rest


def tables(markup: str) -> list[tuple[str, list[str], list[list[str]]]]:
    """Each table: the markup before it back to the previous table, its header, and its rows' cells."""
    found = []
    previous = 0
    for match in re.finditer(r"<table\b.*?</table>", markup, re.S):
        table = match.group(0)
        header = [text(cell) for cell in re.findall(r"<th\b[^>]*>(.*?)</th>", table, re.S)]
        rows = [cells for row in re.findall(r"<tr\b[^>]*>(.*?)</tr>", table, re.S)
                for cells in [re.findall(r"<td\b[^>]*>(.*?)</td>", row, re.S)] if cells]
        found.append((markup[previous:match.start()], header, rows))
        previous = match.end()
    return found


def read_scope(page: str) -> dict:
    """The instrumentation scope's name and version, from their PromQL labels' rows."""
    scope = {}
    for _, header, rows in tables(section(page, SCOPE_SECTION, "instrumentation scope attributes")):
        if header != SCOPE_HEADER:
            raise ValueError(f"{PAGE} heads the instrumentation scope table {header}, not {SCOPE_HEADER}: its layout "
                             f"changed")
        for cells in rows:
            label = code(cells[0]) if cells else None
            if label in SCOPE_LABELS:
                value = code(cells[1]) if len(cells) == 3 else None
                if value is None or SCOPE_LABELS[label] in scope:
                    raise ValueError(f"{PAGE} gives {[text(cell) for cell in cells]} for the scope's {label}, which "
                                     f"is not one value: its layout changed")
                scope[SCOPE_LABELS[label]] = value
    if set(scope) != set(SCOPE_LABELS.values()):
        raise ValueError(f"{PAGE} no longer gives the instrumentation scope's name and version: its layout changed")
    return {"name": scope["name"], "version": scope["version"]}


def read_metrics(page: str) -> tuple[list[dict], dict[str, list[str]]]:
    """Each metric row of the Metrics section, and the values each attribute takes."""
    metrics_section = section(page, METRICS_SECTION, "Metrics")
    areas = list(re.finditer(r'<h3 id="(?P<id>[^"]*)"[^>]*>(?P<title>.*?)</h3>', metrics_section, re.S))
    if not areas:
        raise ValueError(f"{PAGE} has no metric areas: its layout changed")
    metrics: list[dict] = []
    values: dict[str, list[str]] = {}
    for i, area in enumerate(areas):
        title = text(area.group("title"))
        markup = metrics_section[area.end():areas[i + 1].start() if i + 1 < len(areas) else None]
        found = tables(markup)
        if not found or found[0][1] not in (ENGINE_HEADER, HOST_HEADER):
            raise ValueError(f"{PAGE} has no metric table first in {title}: its layout changed")
        for before, header, rows in found:
            if not rows:
                raise ValueError(f"{PAGE} has an empty table in {title}: its layout changed")
            if header in (ENGINE_HEADER, HOST_HEADER):
                metrics.extend(read_metric(title, cells, header == ENGINE_HEADER) for cells in rows)
            elif header == ATTRIBUTE_HEADER:
                for cells in rows:
                    name = code(cells[0]) if len(cells) == 3 else None
                    if name is None:
                        raise ValueError(f"{PAGE} has a row {[text(cell) for cell in cells]} in {title}'s attribute "
                                         f"values, which is not an attribute: its layout changed")
                    add_values(values, title, name, attribute_values(title, name, cells[1]))
            elif header == VALUE_HEADER:
                intro = re.findall(r"<p>(.*?)</p>", before, re.S)
                named = VALUES_OF_RE.match(text(intro[-1])) if intro else None
                listed = [code(cells[0]) if len(cells) == 2 else None for cells in rows]
                if named is None or None in listed:
                    raise ValueError(f"{PAGE} has a table of values in {title} that does not name its attribute or "
                                     f"list values: its layout changed")
                add_values(values, title, named.group("name"), listed)
            else:
                raise ValueError(f"{PAGE} heads a table in {title} {header}, which is not a metric or attribute "
                                 f"values table: its layout changed")
    names = [metric["metric"] for metric in metrics]
    if len(set(names)) != len(names):
        raise ValueError(f"{PAGE} lists a metric twice: its layout changed")
    return metrics, values


def add_values(values: dict[str, list[str]], title: str, name: str, listed: list[str]) -> None:
    if name in values:
        raise ValueError(f"{PAGE} lists the values of {name} twice, the second time in {title}: its layout changed")
    values[name] = listed


def read_metric(title: str, cells: list[str], engine: bool) -> dict:
    """A row: the metric, its tier, type and unit, its INFO field and its additional attributes."""
    width = len(ENGINE_HEADER) if engine else len(HOST_HEADER)
    name = code(cells[0]) if len(cells) == width else None
    unit = code(cells[3]) if name else None
    if name is None or text(cells[1]) not in TIERS or text(cells[2]) not in TYPES or unit is None:
        raise ValueError(f"{PAGE} has a row {[text(cell) for cell in cells]} in {title}, which is not a metric with "
                         f"its tier, type and unit: its layout changed")
    field = None if not engine or text(cells[4]) == NONE else code(cells[4])
    if engine and field is None and text(cells[4]) != NONE:
        raise ValueError(f"{PAGE} gives '{text(cells[4])}' as the INFO field of {name}, which is not one field: its "
                         f"layout changed")
    entry = {"metric": name, "tier": text(cells[1]), "type": text(cells[2]), "unit": unit, "infoField": field}
    entry["attributes"] = attributes(name, cells[5 if engine else 4])
    return entry


def attributes(metric: str, cell: str) -> list[dict]:
    """A metric's additional attributes: none, names, or one name with the one value it takes."""
    cell = cell.strip()
    if text(cell) == NONE:
        return []
    fixed = FIXED_RE.match(cell)
    if fixed:
        return [{"name": html.unescape(fixed.group("name")), "value": html.unescape(fixed.group("value"))}]
    if NAMES_RE.match(cell) is None:
        raise ValueError(f"{PAGE} gives '{text(cell)}' as the additional attributes of {metric}, which are not "
                         f"attribute names: its layout changed")
    return [{"name": html.unescape(name)} for name in CODE_RE.findall(cell)]


def attribute_values(title: str, name: str, cell: str) -> list[str]:
    """The values a cell lists, separated by commas or by bars."""
    if VALUES_RE.match(cell.strip()) is None:
        raise ValueError(f"{PAGE} gives '{text(cell)}' as the values of {name} in {title}, which are not values: its "
                         f"layout changed")
    return [html.unescape(value) for value in CODE_RE.findall(cell)]


def read_baseline_bandwidths(page: str) -> dict[str, int | float]:
    """Each Valkey node type's baseline bandwidth in Gbps, from the node types page's Valkey tables."""
    found = tables(section(page, VALKEY_NODE_TYPES_SECTION, "Current Generation (Valkey)", NODE_TYPES_PAGE))
    if not found:
        raise ValueError(f"{NODE_TYPES_PAGE} has no Valkey node type table: its layout changed")
    bandwidths: dict[str, int | float] = {}
    for _, header, rows in found:
        if header[:1] != [NODE_TYPE_COLUMN] or BASELINE_COLUMN not in header or not rows:
            raise ValueError(f"{NODE_TYPES_PAGE} heads a Valkey node type table {header}, without its "
                             f"{NODE_TYPE_COLUMN} first and its {BASELINE_COLUMN}: its layout changed")
        column = header.index(BASELINE_COLUMN)
        for cells in rows:
            row = [text(cell) for cell in cells]
            if len(row) != len(header) or not NODE_TYPE_RE.match(row[0]) or not GBPS_RE.match(row[column]):
                raise ValueError(f"{NODE_TYPES_PAGE} has a row {row} among the Valkey node types, which is not a node "
                                 f"type with its baseline bandwidth: its layout changed")
            if row[0] in bandwidths:
                raise ValueError(f"{NODE_TYPES_PAGE} lists {row[0]} twice among the Valkey node types: its layout "
                                 f"changed")
            bandwidths[row[0]] = float(row[column]) if "." in row[column] else int(row[column])
    return bandwidths


def build(page: str, node_types_page: str) -> dict:
    metrics, values = read_metrics(page)
    return {
        "_source": {
            "page": PAGE,
            "nodeTypesPage": NODE_TYPES_PAGE,
            "generator": "tools/aws/regen_elasticache_otel_metrics.py",
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The instrumentation scope ElastiCache emits its OpenTelemetry metrics under, each metric with its "
                    "tier, type, unit, the INFO field it is collected from (null for a host metric and where the page "
                    "gives none) and its additional attributes, each named and, where the page fixes it, with its "
                    "value, and the values each attribute takes, copied as the page gives them; and the baseline "
                    "bandwidth in Gbps of each node type the node types page lists for Valkey.",
        },
        "scope": read_scope(page),
        "metrics": metrics,
        "attributeValues": values,
        "baselineBandwidthGbps": read_baseline_bandwidths(node_types_page),
    }


def check(vendored: dict) -> list[str]:
    """What is wrong with the vendored file's shape, offline."""
    problems = []
    scope = vendored.get("scope")
    if not isinstance(scope, dict) or not all(isinstance(scope.get(key), str) and scope[key]
                                              for key in SCOPE_LABELS.values()):
        problems.append("the file gives no instrumentation scope name and version")
    metrics = vendored.get("metrics")
    if not isinstance(metrics, list) or not metrics:
        return problems + ["the file lists no metric"]
    for metric in metrics:
        if not isinstance(metric, dict) or not isinstance(metric.get("metric"), str) \
                or metric.get("tier") not in TIERS or metric.get("type") not in TYPES \
                or not isinstance(metric.get("unit"), str) \
                or not (metric.get("infoField") is None or isinstance(metric["infoField"], str)) \
                or not isinstance(metric.get("attributes"), list) \
                or not all(isinstance(attribute, dict) and isinstance(attribute.get("name"), str)
                           and set(attribute) <= {"name", "value"} for attribute in metric["attributes"]):
            name = metric.get("metric") if isinstance(metric, dict) else metric
            problems.append(f"{name} is not a metric with its tier, type, unit, INFO field and attributes")
    values = vendored.get("attributeValues")
    if not isinstance(values, dict) or not all(isinstance(listed, list) and listed
                                               and all(isinstance(value, str) for value in listed)
                                               for listed in values.values()):
        problems.append("the file does not list each attribute's values")
    bandwidths = vendored.get("baselineBandwidthGbps")
    if not isinstance(bandwidths, dict) or not bandwidths or not all(
            isinstance(name, str) and NODE_TYPE_RE.match(name) and isinstance(gbps, (int, float))
            and not isinstance(gbps, bool) and gbps > 0 for name, gbps in bandwidths.items()):
        problems.append("the file does not give each node type's baseline bandwidth")
    return problems


def stale(vendored: dict, page: str, node_types_page: str) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    built = build(page, node_types_page)
    return any(vendored.get(key) != built[key] for key in built if key != "_source")


def render(document: dict) -> str:
    """The file as JSON, a metric to a line so a page change reads as the rows it changed."""
    source = json.dumps(document["_source"], indent=2).replace("\n", "\n  ")
    lines = ["{", f'  "_source": {source},', f'  "scope": {json.dumps(document["scope"])},', '  "metrics": [']
    metrics = document["metrics"]
    lines.extend(f"    {json.dumps(metric)}{',' if m + 1 < len(metrics) else ''}" for m, metric in enumerate(metrics))
    lines.append("  ],")
    lines.append('  "attributeValues": {')
    values = list(document["attributeValues"].items())
    lines.extend(f"    {json.dumps(name)}: {json.dumps(listed)}{',' if v + 1 < len(values) else ''}"
                 for v, (name, listed) in enumerate(values))
    lines.append("  },")
    lines.append('  "baselineBandwidthGbps": {')
    bandwidths = list(document["baselineBandwidthGbps"].items())
    lines.extend(f"    {json.dumps(name)}: {json.dumps(gbps)}{',' if b + 1 < len(bandwidths) else ''}"
                 for b, (name, gbps) in enumerate(bandwidths))
    lines.extend(["  }", "}"])
    return "\n".join(lines) + "\n"


def fetch_url(url: str) -> str:
    request = urllib.request.Request(url, headers={"User-Agent": "floci-tools"})
    with urllib.request.urlopen(request, timeout=FETCH_TIMEOUT_SECONDS) as response:
        return response.read().decode("utf-8")


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--check", action="store_true", help="offline: the vendored file is well formed")
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the page")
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
            print(f"{args.output.name}: {len(vendored['metrics'])} metrics are well formed")
            return 0
        page = fetch(PAGE)
        node_types_page = fetch(NODE_TYPES_PAGE)
        if args.verify:
            vendored = json.loads(args.output.read_text(encoding="utf-8"))
            if stale(vendored, page, node_types_page):
                print(f"error: {args.output.name} no longer says what the ElastiCache user guide does: run "
                      f"make elasticache-otel-metrics-sync", file=sys.stderr)
                return 1
            print(f"{args.output.name} matches the ElastiCache user guide")
            return 0
        built = build(page, node_types_page)
    except OSError as e:
        print(f"error: could not read a source ({e})", file=sys.stderr)
        return 2
    except ValueError as e:
        print(f"error: {e}", file=sys.stderr)
        return 1
    args.output.write_text(render(built), encoding="utf-8")
    shown = args.output.relative_to(REPO_ROOT) if args.output.is_relative_to(REPO_ROOT) else args.output
    print(f"wrote {shown} ({len(built['metrics'])} metrics, {len(built['attributeValues'])} attributes' values, "
          f"{len(built['baselineBandwidthGbps'])} node types' baseline bandwidth) from {PAGE} and {NODE_TYPES_PAGE}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
