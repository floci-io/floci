#!/usr/bin/env python3
"""Regenerate src/main/resources/aws/cloudwatch-otel-enrichment.json, the classic vended metrics CloudWatch's OTel
enrichment republishes as OpenTelemetry time series, from the CloudWatch user guide's "Supported resources and metrics"
page for it.

The page has one section per namespace, naming the OpenTelemetry instrumentation scope the namespace is published
under:

    The AWS/SQS namespace is published under the OpenTelemetry instrumentation scope cloudwatch.aws/sqs. All enriched
    instruments use Delta temporality.

and, within it, one table per resource, which says whether the resource's ARN and its tags are added and lists its
metrics:

    AWS::SQS::Queue
    * cloud.resource_id enrichment: Supported
    * tag.* enrichment: Supported

    Metric                          OpenTelemetry metric            Instrument type   Data point attributes
    ApproximateAgeOfOldestMessage   ApproximateAgeOfOldestMessage   Histogram         QueueName

    https://docs.aws.amazon.com/AmazonCloudWatch/latest/monitoring/CloudWatch-OTelEnrichment-SupportedMetrics.html

"The metric's CloudWatch dimensions are emitted verbatim as OpenTelemetry data point attributes (the attribute key is
the dimension name); the Data point attributes column lists the dimension sets each metric is published with." A cell
holds one dimension set, its names separated by commas, or a list of them, one set per item; an empty cell is the set
of no dimension.

This script copies each section as it stands: the namespace's scope, and for each resource whether `cloud.resource_id`
(`resourceId`) and `tag.*` (`tags`) are added and each metric with its instrument type and dimension sets. A metric's
OpenTelemetry name is kept (`otelName`) only where it is not the metric's own, as the page says: "the OpenTelemetry
metric name matches the CloudWatch metric name unless a rewritten name is shown". A section, table or row worded
otherwise is refused, so a reworded page fails rather than dropping a metric. Nothing in the output is written by hand.

The page is live rather than a pinned dependency, so `--check` is offline and reads the vendored file's shape, and
`--verify` reads the page again.

Run from anywhere in the repo:
    python3 tools/aws/regen_cloudwatch_otel_enrichment.py           # rewrite the vendored file (online)
    python3 tools/aws/regen_cloudwatch_otel_enrichment.py --check   # offline: the vendored file is well formed
    python3 tools/aws/regen_cloudwatch_otel_enrichment.py --verify  # online: the file still says what the page does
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
OUTPUT = REPO_ROOT / "src/main/resources/aws/cloudwatch-otel-enrichment.json"
PAGE = ("https://docs.aws.amazon.com/AmazonCloudWatch/latest/monitoring/"
        "CloudWatch-OTelEnrichment-SupportedMetrics.html")
FETCH_TIMEOUT_SECONDS = 60

# The id each namespace's section heading carries.
SECTION_ID = "otel-enrichment-ns-"
SCOPE_RE = re.compile(r"^The (?P<namespace>\S(?:.*\S)?) namespace is published under the OpenTelemetry "
                      r"instrumentation scope (?P<scope>cloudwatch\.aws/[\w.-]+)\. All enriched instruments use "
                      r"Delta temporality\.$")
SUPPORT_RE = re.compile(r"^(?P<context>cloud\.resource_id|tag\.\*) enrichment: (?P<support>Supported|Not supported)$")
CONTEXTS = {"cloud.resource_id": "resourceId", "tag.*": "tags"}
HEADER = ["Metric", "OpenTelemetry metric", "Instrument type", "Data point attributes"]
INSTRUMENTS = ("Sum", "Histogram")
# A cell naming one metric, as code; the page splits a few names with bare spans, which the name reads through
# ("ReadThrottleEventsByGlobalSecondaryIn<span>d</span>ex").
NAME_RE = re.compile(r'^<code class="code">(?P<name>(?:[^<]|</?span>)+)</code>$')
# One dimension set: names as code, separated by commas.
DIMENSIONS_RE = re.compile(r'^<code class="code">[^<]+</code>(?:, <code class="code">[^<]+</code>)*$')
DIMENSION_NAME_RE = re.compile(r'<code class="code">([^<]+)</code>')


def text(fragment: str) -> str:
    """A fragment of a page as text, spaces collapsed, and none left before a mark an inline tag ends ahead of."""
    collapsed = re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", " ", fragment))).strip()
    return re.sub(r" (?=[.,;:)])", "", collapsed)


def sections(page: str) -> list[tuple[str, str]]:
    """Each namespace's section: its heading's text and its markup, up to the next section or the page's end."""
    body = page.split('<div id="main-col-footer"', 1)[0]
    found = list(re.finditer(r'<h2 id="' + re.escape(SECTION_ID) + r'[^"]*"[^>]*>(?P<title>.*?)</h2>', body, re.S))
    if not found:
        raise ValueError(f"{PAGE} has no namespace sections: its layout changed")
    return [(text(match.group("title")), body[match.end():found[i + 1].start() if i + 1 < len(found) else None])
            for i, match in enumerate(found)]


def read_namespace(namespace: str, markup: str) -> dict:
    """A namespace's scope and its resources."""
    intro = re.search(r"<p>(.*?)</p>", markup, re.S)
    stated = SCOPE_RE.match(text(intro.group(1))) if intro else None
    if stated is None or stated.group("namespace") != namespace:
        raise ValueError(f"{PAGE} no longer names {namespace}'s instrumentation scope as it did: its wording changed")
    resources = [read_resource(namespace, text(found.group("title")), found.group("body"))
                 for found in re.finditer(r"<h3\b[^>]*>(?P<title>.*?)</h3>(?P<body>.*?)(?=<h3\b|$)", markup, re.S)]
    if not resources:
        raise ValueError(f"{PAGE} lists no resource for {namespace}: its layout changed")
    return {"scope": stated.group("scope"), "resources": resources}


def read_resource(namespace: str, resource: str, markup: str) -> dict:
    """A resource's enrichment of its ARN and tags, and its metrics."""
    if "<table" not in markup:
        raise ValueError(f"{PAGE} has no metric table for {namespace} {resource}: its layout changed")
    if markup.count("<table") > 1:
        raise ValueError(f"{PAGE} has {markup.count('<table')} metric tables for {namespace} {resource}, not one: "
                         f"its layout changed")
    before, rest = markup.split("<table", 1)
    table = rest.split("</table>", 1)[0]
    entry: dict = {"resource": resource}
    for item in re.findall(r"<li\b[^>]*>(.*?)</li>", before, re.S):
        stated = SUPPORT_RE.match(text(item))
        if stated is None or CONTEXTS[stated.group("context")] in entry:
            raise ValueError(f"{PAGE} says '{text(item)}' of {namespace} {resource}, which is not whether one context "
                             f"is enriched: its wording changed")
        entry[CONTEXTS[stated.group("context")]] = stated.group("support") == "Supported"
    if set(entry) != {"resource", *CONTEXTS.values()}:
        raise ValueError(f"{PAGE} no longer says whether {namespace} {resource}'s ARN and tags are enriched: its "
                         f"wording changed")
    header = [text(cell) for cell in re.findall(r"<th\b[^>]*>(.*?)</th>", table, re.S)]
    if header != HEADER:
        raise ValueError(f"{PAGE} heads {namespace} {resource}'s table {header}, not {HEADER}: its layout changed")
    metrics = [read_metric(namespace, resource, cells)
               for row in re.findall(r"<tr\b[^>]*>(.*?)</tr>", table, re.S)
               for cells in [re.findall(r"<td\b[^>]*>(.*?)</td>", row, re.S)] if cells]
    if not metrics:
        raise ValueError(f"{PAGE} lists no metric for {namespace} {resource}: its layout changed")
    entry["metrics"] = metrics
    return entry


def read_metric(namespace: str, resource: str, cells: list[str]) -> dict:
    """A row: the metric, its OpenTelemetry name where it is another, its instrument type and its dimension sets."""
    names = [NAME_RE.match(cell.strip()) for cell in cells[:2]]
    if len(cells) != 4 or None in names or text(cells[2]) not in INSTRUMENTS:
        raise ValueError(f"{PAGE} has a row {[text(cell) for cell in cells]} for {namespace} {resource}, which is not "
                         f"a metric, its OpenTelemetry name, a Sum or Histogram and its dimension sets: its layout "
                         f"changed")
    metric, otel_name = (html.unescape(re.sub(r"</?span>", "", found.group("name"))) for found in names)
    entry = {"metric": metric}
    if otel_name != metric:
        entry["otelName"] = otel_name
    entry["instrument"] = text(cells[2])
    entry["dimensionSets"] = dimension_sets(namespace, resource, metric, cells[3])
    return entry


def dimension_sets(namespace: str, resource: str, metric: str, cell: str) -> list[list[str]]:
    """The dimension sets a cell lists: one set, a list of them, or the set of no dimension when it is empty."""
    cell = cell.strip()
    if not cell:
        return [[]]
    items = re.findall(r"<li\b[^>]*>\s*<p>(.*?)</p>\s*</li>", cell, re.S) if cell.startswith("<div") else [cell]
    if not items or any(DIMENSIONS_RE.match(item.strip()) is None for item in items):
        raise ValueError(f"{PAGE} lists '{text(cell)}' as the dimension sets of {namespace} {resource} {metric}, "
                         f"which are not dimension names: its layout changed")
    return [[html.unescape(name) for name in DIMENSION_NAME_RE.findall(item)] for item in items]


def build(page: str) -> dict:
    return {
        "_source": {
            "page": PAGE,
            "generator": "tools/aws/regen_cloudwatch_otel_enrichment.py",
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each namespace CloudWatch's OTel enrichment republishes, with its instrumentation scope and, per "
                    "resource, whether its ARN (resourceId) and tags are added and each metric's instrument type and "
                    "dimension sets, copied as the page gives them. otelName is a metric's OpenTelemetry name where "
                    "the page gives another than its own.",
        },
        "namespaces": {namespace: read_namespace(namespace, markup) for namespace, markup in sections(page)},
    }


def check(vendored: dict) -> list[str]:
    """What is wrong with the vendored file's shape, offline."""
    problems = []
    namespaces = vendored.get("namespaces")
    if not isinstance(namespaces, dict) or not namespaces:
        return ["the file lists no namespace"]
    for namespace, entry in namespaces.items():
        if not re.fullmatch(r"cloudwatch\.aws/[\w.-]+", str(entry.get("scope"))):
            problems.append(f"{namespace} has no instrumentation scope")
        for resource in entry.get("resources") or [None]:
            if not isinstance(resource, dict) or not isinstance(resource.get("resource"), str) \
                    or not isinstance(resource.get("resourceId"), bool) or not isinstance(resource.get("tags"), bool):
                problems.append(f"{namespace} has a resource that does not say whether its ARN and tags are added")
                continue
            for metric in resource.get("metrics") or [None]:
                if not isinstance(metric, dict) or not isinstance(metric.get("metric"), str) \
                        or metric.get("instrument") not in INSTRUMENTS \
                        or not isinstance(metric.get("dimensionSets"), list) or not metric["dimensionSets"] \
                        or not all(isinstance(names, list) and all(isinstance(name, str) for name in names)
                                   for names in metric["dimensionSets"]):
                    problems.append(f"{namespace} {resource['resource']} has a metric without its instrument type "
                                    f"or dimension sets")
    return problems


def stale(vendored: dict, page: str) -> bool:
    """Whether the page now gives something other than the vendored file, its date aside."""
    built = build(page)
    return any(vendored.get(key) != built[key] for key in built if key != "_source")


def render(document: dict) -> str:
    """The file as JSON, a metric to a line so a page change reads as the rows it changed."""
    source = json.dumps(document["_source"], indent=2).replace("\n", "\n  ")
    lines = ["{", f'  "_source": {source},', '  "namespaces": {']
    namespaces = list(document["namespaces"].items())
    for n, (namespace, entry) in enumerate(namespaces):
        lines.append(f"    {json.dumps(namespace)}: {{")
        lines.append(f'      "scope": {json.dumps(entry["scope"])},')
        lines.append('      "resources": [')
        for r, resource in enumerate(entry["resources"]):
            lines.append("        {")
            lines.append(f'          "resource": {json.dumps(resource["resource"])},')
            lines.append(f'          "resourceId": {json.dumps(resource["resourceId"])},')
            lines.append(f'          "tags": {json.dumps(resource["tags"])},')
            lines.append('          "metrics": [')
            metrics = resource["metrics"]
            lines.extend(f"            {json.dumps(metric)}{',' if m + 1 < len(metrics) else ''}"
                         for m, metric in enumerate(metrics))
            lines.append("          ]")
            lines.append(f"        }}{',' if r + 1 < len(entry['resources']) else ''}")
        lines.append("      ]")
        lines.append(f"    }}{',' if n + 1 < len(namespaces) else ''}")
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
            print(f"{args.output.name}: {len(vendored['namespaces'])} namespaces are well formed")
            return 0
        page = fetch(PAGE)
        if args.verify:
            vendored = json.loads(args.output.read_text(encoding="utf-8"))
            if stale(vendored, page):
                print(f"error: {args.output.name} no longer says what the CloudWatch user guide does: run "
                      f"make cloudwatch-otel-enrichment-sync", file=sys.stderr)
                return 1
            print(f"{args.output.name} matches the CloudWatch user guide")
            return 0
        built = build(page)
    except OSError as e:
        print(f"error: could not read a source ({e})", file=sys.stderr)
        return 2
    except ValueError as e:
        print(f"error: {e}", file=sys.stderr)
        return 1
    args.output.write_text(render(built), encoding="utf-8")
    metrics = sum(len(resource["metrics"]) for entry in built["namespaces"].values() for resource in entry["resources"])
    shown = args.output.relative_to(REPO_ROOT) if args.output.is_relative_to(REPO_ROOT) else args.output
    print(f"wrote {shown} ({len(built['namespaces'])} namespaces, {metrics} metrics) from {PAGE}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
