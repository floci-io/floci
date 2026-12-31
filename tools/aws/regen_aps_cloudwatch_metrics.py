#!/usr/bin/env python3
"""Regenerate src/main/resources/aws/aps-cloudwatch-metrics.json, the metrics Amazon Managed Service for Prometheus
vends to CloudWatch, from the AMP user guide's "Use CloudWatch metrics to monitor Amazon Managed Service for Prometheus
resources" page.

The page lists the metrics in one table, a footnote mark after a metric's name pointing at a paragraph below it:

    CloudWatch metric name       Resource name                    CloudWatch namespace   Description
    ResourceCount *              CreateAlertManagerAlertsTPS      AWS/Usage              The maximum number of ...
    AnomalyDetectorEvaluations   WorkspaceId, AnomalyDetectorId   AWS/Prometheus         Total number of anomaly
                                                                                         detector evaluations
                                                                                         Units: Count
                                                                                         Valid Statistics: Average, ...

    https://docs.aws.amazon.com/prometheus/latest/userguide/AMP-CW-usage-metrics.html

then the reasons a sample is discarded for (a Reason and Meaning table), the values of OutOfOrderSampleAge's
Percentile dimension (a Percentile and Description table) and its notes ("A metric not existing or missing is the same
as the value of that metric being 0.").

This script copies each metric row with its footnote mark, its Resource name cell (a list of names, none for a "-"),
its namespace, description, unit and valid statistics, each footnote, both other tables and the notes, as the page
gives them.

The Resource name cell names a usage metric's Resource and what a metric in AWS/Prometheus measures, not its
dimensions: the CloudWatch user guide's "Supported resources and metrics" page for OTel enrichment, vendored in
src/main/resources/aws/cloudwatch-otel-enrichment.json by regen_cloudwatch_otel_enrichment.py, gives "the dimension
sets each metric is published with" for the metrics it lists, the detectors' AnomalyDetectorEvaluations by
AnomalyDetectorId and Workspace where this page names WorkspaceId and AnomalyDetectorId. Each metric's `dimensions` is
therefore the one dimension set that file gives it, or, for a metric that file does not list, its Resource name cell
read name by name the way that file reads the same names for the metrics both list: a name both give is itself, and
the one name left on each side is the other's. A metric neither gives dimensions for has none (null).

A table, row or cell worded otherwise is refused, so a reworded page fails rather than dropping a metric. Nothing in
the output is written by hand.

The page is live rather than a pinned dependency, so `--check` is offline and reads the vendored file's shape, and
`--verify` reads the page again.

Run from anywhere in the repo:
    python3 tools/aws/regen_aps_cloudwatch_metrics.py           # rewrite the vendored file (online)
    python3 tools/aws/regen_aps_cloudwatch_metrics.py --check   # offline: the vendored file is well formed
    python3 tools/aws/regen_aps_cloudwatch_metrics.py --verify  # online: the file still says what the page does
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

from regen_aps_prometheus_apis import body, fetch_url, inline_text

REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "src/main/resources/aws/aps-cloudwatch-metrics.json"
ENRICHMENT = REPO_ROOT / "src/main/resources/aws/cloudwatch-otel-enrichment.json"
PAGE = "https://docs.aws.amazon.com/prometheus/latest/userguide/AMP-CW-usage-metrics.html"
METRICS_HEADER = ["CloudWatch metric name", "Resource name", "CloudWatch namespace", "Description"]
REASONS_HEADER = ["Reason", "Meaning"]
PERCENTILES_HEADER = ["Percentile", "Description"]
TABLE_RE = re.compile(r"<table\b[^>]*>(?P<table>.*?)</table>", re.S)
ROW_RE = re.compile(r"<tr>(?P<row>.*?)</tr>", re.S)
HEAD_RE = re.compile(r"<th\b[^>]*>(?P<cell>.*?)</th>", re.S)
CELL_RE = re.compile(r"<td\b[^>]*>(?P<cell>.*?)</td>", re.S)
PARAGRAPH_RE = re.compile(r"<p>(?P<p>.*?)</p>", re.S)
MARK_RE = re.compile(r"<sup>(?P<mark>\*+)</sup>")
FOOTNOTE_RE = re.compile(r"<p>\s*<sup>(?P<mark>\*+)</sup>(?P<text>.*?)</p>", re.S)
NOTE_RE = re.compile(r'<div class="awsdocs-note-text">(?P<note>.*?)</div>', re.S)
UNITS = "Units:"
STATISTICS = "Valid Statistics:"


def table(markup: str, header: list[str]) -> list[list[str]]:
    """The cells of each row of the one table whose header is `header`, as markup."""
    found = [match.group("table") for match in TABLE_RE.finditer(markup)
             if [inline_text(cell) for cell in HEAD_RE.findall(match.group("table"))] == header]
    if len(found) != 1:
        raise ValueError(f"{PAGE} has {len(found)} tables headed {' | '.join(header)}: its layout changed")
    rows = [CELL_RE.findall(row) for row in ROW_RE.findall(found[0])]
    rows = [cells for cells in rows if cells]
    if not rows or any(len(cells) != len(header) for cells in rows):
        raise ValueError(f"{PAGE} has a table headed {' | '.join(header)} with a row of other cells than its header")
    return rows


def read_metric(cells: list[str]) -> dict:
    name_cell, resource_cell, namespace_cell, description_cell = cells
    mark = MARK_RE.search(name_cell)
    name = inline_text(MARK_RE.sub("", name_cell))
    resource = inline_text(resource_cell)
    namespace = inline_text(namespace_cell)
    if not name or not resource or not namespace.startswith("AWS/"):
        raise ValueError(f"{PAGE} lists a metric without a name, a resource name and a namespace: "
                         f"{inline_text(''.join(cells))}")
    paragraphs = [inline_text(paragraph) for paragraph in PARAGRAPH_RE.findall(description_cell)]
    if not paragraphs or not paragraphs[0] or paragraphs[0].startswith((UNITS, STATISTICS)):
        raise ValueError(f"{PAGE} lists the metric {name} without a description")
    metric = {
        "metric": name,
        "footnote": mark.group("mark") if mark else None,
        "resource": [] if resource == "-" else [part.strip() for part in resource.split(",")],
        "namespace": namespace,
        "description": paragraphs[0],
        "unit": None,
        "statistics": [],
    }
    for paragraph in paragraphs[1:]:
        if paragraph.startswith(UNITS) and metric["unit"] is None:
            metric["unit"] = paragraph[len(UNITS):].strip()
        elif paragraph.startswith(STATISTICS) and not metric["statistics"]:
            metric["statistics"] = [statistic.strip() for statistic in paragraph[len(STATISTICS):].split(",")]
        else:
            raise ValueError(f"{PAGE} describes the metric {name} with a paragraph it does not read: {paragraph}")
    if any(not part for part in metric["resource"]) or any(not statistic for statistic in metric["statistics"]):
        raise ValueError(f"{PAGE} lists the metric {name} with an empty resource name or statistic")
    return metric


def enrichment_sets(enrichment: dict) -> dict[tuple[str, str], list[list[str]]]:
    """The dimension sets the OTel enrichment table gives each metric, by namespace and metric, over its resources."""
    sets: dict[tuple[str, str], list[list[str]]] = {}
    for namespace, entry in enrichment.get("namespaces", {}).items():
        for resource in entry.get("resources", []):
            for metric in resource.get("metrics", []):
                known = sets.setdefault((namespace, metric["metric"]), [])
                known += [list(dimensions) for dimensions in metric["dimensionSets"] if list(dimensions) not in known]
    return sets


def dimension_names(metrics: list[dict], sets: dict[tuple[str, str], list[list[str]]]) -> dict[str, str]:
    """The enrichment table's dimension for each Resource name, read from the metrics both give."""
    names: dict[str, str] = {}
    for metric in metrics:
        given = sets.get((metric["namespace"], metric["metric"]), [])
        if len(given) != 1 or not metric["resource"]:
            continue
        dimensions = given[0]
        pairs = [(name, name) for name in metric["resource"] if name in dimensions]
        left = [name for name in metric["resource"] if name not in dimensions]
        unnamed = [name for name in dimensions if name not in metric["resource"]]
        if len(left) == 1 and len(unnamed) == 1:
            pairs.append((left[0], unnamed[0]))
        for name, dimension in pairs:
            if names.setdefault(name, dimension) != dimension:
                raise ValueError(f"{ENRICHMENT.name} gives the resource name {name} the dimensions "
                                 f"{names[name]} and {dimension}")
    return names


def with_dimensions(metrics: list[dict], enrichment: dict) -> list[dict]:
    sets = enrichment_sets(enrichment)
    names = dimension_names(metrics, sets)
    for metric in metrics:
        given = sets.get((metric["namespace"], metric["metric"]), [])
        if len(given) == 1:
            metric["dimensions"] = given[0]
        elif metric["resource"] and all(name in names for name in metric["resource"]):
            metric["dimensions"] = [names[name] for name in metric["resource"]]
        else:
            metric["dimensions"] = None
    return metrics


def footnotes(markup: str, metrics: list[dict]) -> dict[str, str]:
    notes = {match.group("mark"): inline_text(match.group("text")) for match in FOOTNOTE_RE.finditer(markup)}
    for metric in metrics:
        if metric["footnote"] is not None and not notes.get(metric["footnote"]):
            raise ValueError(f"{PAGE} marks the metric {metric['metric']} {metric['footnote']} without a footnote")
    return notes


def build(page: str, enrichment: dict) -> dict:
    markup = body(page, PAGE)
    metrics = with_dimensions([read_metric(cells) for cells in table(markup, METRICS_HEADER)], enrichment)
    return {
        "_source": {
            "page": PAGE,
            "generator": "tools/aws/regen_aps_cloudwatch_metrics.py",
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each metric the page's table lists, with its footnote mark, its Resource name cell, namespace, "
                    "description, unit and valid statistics, as printed; its dimensions as cloudwatch-otel-"
                    "enrichment.json gives them, or its Resource name cell read as that file reads the same names; "
                    "the footnotes, the reasons a sample is discarded for, the Percentile values and the notes.",
        },
        "metrics": metrics,
        "footnotes": footnotes(markup, metrics),
        "discardReasons": [{"reason": inline_text(reason), "meaning": inline_text(meaning)}
                           for reason, meaning in table(markup, REASONS_HEADER)],
        "percentiles": [{"percentile": inline_text(percentile), "description": inline_text(description)}
                        for percentile, description in table(markup, PERCENTILES_HEADER)],
        "notes": [inline_text(" ".join(PARAGRAPH_RE.findall(note))) for note in NOTE_RE.findall(markup)],
    }


def strings(value: object) -> bool:
    return isinstance(value, list) and all(isinstance(item, str) and item for item in value)


def metric_problems(metrics: object, notes: object) -> list[str]:
    if not isinstance(metrics, list) or not metrics:
        return ["metrics lists no metric"]
    problems = []
    seen = set()
    for index, metric in enumerate(metrics):
        if not isinstance(metric, dict) or not isinstance(metric.get("metric"), str) or not metric["metric"] \
                or not isinstance(metric.get("namespace"), str) or not isinstance(metric.get("description"), str):
            problems.append(f"metrics has an entry {index} without a metric, a namespace and a description")
            continue
        name = metric["metric"]
        if not isinstance(metric.get("resource"), list) \
                or not (metric["resource"] == [] or strings(metric["resource"])):
            problems.append(f"the metric {name} has a resource name that is not a list of names")
        elif not isinstance(metric.get("statistics"), list) \
                or not (metric["statistics"] == [] or strings(metric["statistics"])):
            problems.append(f"the metric {name} has statistics that are not a list of names")
        elif "unit" not in metric or metric["unit"] is not None \
                and not (isinstance(metric["unit"], str) and metric["unit"]):
            problems.append(f"the metric {name} has a unit that is not a name")
        elif "dimensions" not in metric or metric["dimensions"] is not None \
                and not (metric["dimensions"] and strings(metric["dimensions"])):
            problems.append(f"the metric {name} has dimensions that are not a list of names")
        elif metric["dimensions"] is not None and metric["unit"] is None:
            # A metric is published with its unit and its dimensions; the page gives a unit to every one it can be.
            problems.append(f"the metric {name} has dimensions but no unit, so it cannot be published")
        elif metric.get("footnote") is not None and not (isinstance(notes, dict) and notes.get(metric["footnote"])):
            problems.append(f"the metric {name} is marked {metric['footnote']} without a footnote")
        key = (metric["namespace"], name, tuple(metric["resource"]) if isinstance(metric.get("resource"), list) else ())
        if key in seen:
            problems.append(f"metrics lists the metric {name} of {' '.join(key[2]) or '-'} twice")
        seen.add(key)
    return problems


def dimension_problems(metrics: list[dict], enrichment: dict) -> list[str]:
    """The metrics whose dimensions are not what the OTel enrichment table and their Resource name cells give."""
    derived = with_dimensions([dict(metric, dimensions=None) for metric in metrics], enrichment)
    return [f"the metric {metric['metric']} has the dimensions {metric['dimensions']}, where {ENRICHMENT.name} and "
            f"its Resource name give {again['dimensions']}"
            for metric, again in zip(metrics, derived) if metric["dimensions"] != again["dimensions"]]


def check(vendored: dict, enrichment: dict) -> list[str]:
    """What is wrong with the vendored file, offline: its shape, and dimensions the enrichment table does not give."""
    problems = metric_problems(vendored.get("metrics"), vendored.get("footnotes"))
    if not problems:
        problems = dimension_problems(vendored["metrics"], enrichment)
    for name, keys in (("discardReasons", ("reason", "meaning")), ("percentiles", ("percentile", "description"))):
        rows = vendored.get(name)
        if not isinstance(rows, list) or not rows or not all(
                isinstance(row, dict) and all(isinstance(row.get(key), str) and row[key] for key in keys)
                for row in rows):
            problems.append(f"{name} is not a list of {' and '.join(keys)}")
    if not strings(vendored.get("notes")):
        problems.append("notes is not a list of notes")
    return problems


def stale(vendored: dict, built: dict) -> bool:
    """Whether the page now gives something other than the vendored file, its source and date aside."""
    def facts(document: dict) -> dict:
        return {key: value for key, value in document.items() if key != "_source"}
    return facts(vendored) != facts(built)


def render(document: dict) -> str:
    return json.dumps(document, indent=2, ensure_ascii=False) + "\n"


def main(argv: list[str] | None = None, fetch=fetch_url, enrichment: Path = ENRICHMENT) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--check", action="store_true", help="offline: the vendored file is well formed")
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the page")
    parser.add_argument("--output", type=Path, default=OUTPUT, help=argparse.SUPPRESS)
    args = parser.parse_args(argv)
    try:
        if args.check:
            problems = check(json.loads(args.output.read_text(encoding="utf-8")),
                             json.loads(enrichment.read_text(encoding="utf-8")))
            for problem in problems:
                print(f"error: {problem}", file=sys.stderr)
            if problems:
                return 1
            print(f"{args.output.name}: the AMP CloudWatch metrics are well formed")
            return 0
        table = json.loads(enrichment.read_text(encoding="utf-8"))
        built = build(fetch(PAGE), table)
        problems = check(built, table)
        if problems:
            raise ValueError(f"{PAGE} gives metrics where {problems[0]}")
        if args.verify:
            if stale(json.loads(args.output.read_text(encoding="utf-8")), built):
                print(f"error: {args.output.name} no longer says what the AMP user guide does: run "
                      f"make aps-cloudwatch-metrics-sync", file=sys.stderr)
                return 1
            print(f"{args.output.name} matches the AMP user guide")
            return 0
    except OSError as e:
        print(f"error: could not read a source ({e})", file=sys.stderr)
        return 2
    except ValueError as e:
        print(f"error: {e}", file=sys.stderr)
        return 1
    args.output.write_text(render(built), encoding="utf-8")
    shown = args.output.relative_to(REPO_ROOT) if args.output.is_relative_to(REPO_ROOT) else args.output
    print(f"wrote {shown} ({len(built['metrics'])} metrics) from {PAGE}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
