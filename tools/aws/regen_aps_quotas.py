#!/usr/bin/env python3
"""Regenerate src/main/resources/aws/aps-quotas.json, the quotas of Amazon Managed Service for Prometheus, from the
AMP user guide's "Amazon Managed Service for Prometheus service quotas" page.

The page lists each quota in a table, with its default, whether it is adjustable and what it limits:

    Name                         Default                             Adjustable  Description
    Labels per metric series     Each supported Region: 150          Yes         Number of labels per metric series.
    Alert manager definition     Each supported Region: 1,000,000    No          The maximum size of an alert manager
    file size                                                                    definition file, in bytes.

    https://docs.aws.amazon.com/prometheus/latest/userguide/AMP_quotas.html

An adjustable quota's cell links to its Service Quotas console page, whose URL ends in the quota's code (L-5A151448);
that code is copied as quotaCode, and a quota that is not adjustable has none. The page's "Additional limits on
ingested data" section lists the limits that are not quotas ("Metric samples older than 1 hour are refused from being
ingested."), copied as ingestLimits, one sentence each. Every row and every limit is copied as it stands: a default
given per Region, a row of other columns or an adjustable cell without its console link is refused, so a reworded page
fails rather than changing a limit unseen. Nothing in the output is written by hand. Floci's Cortex backend reads the
file for the limits it applies to every workspace.

The page is live rather than a pinned dependency, so `--check` is offline and reads the vendored file's shape, and
`--verify` reads the page again.

Run from anywhere in the repo:
    python3 tools/aws/regen_aps_quotas.py           # rewrite the vendored file (online)
    python3 tools/aws/regen_aps_quotas.py --check   # offline: the vendored file is well formed
    python3 tools/aws/regen_aps_quotas.py --verify  # online: the file still says what the page does
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

from regen_aps_prometheus_apis import body, fetch_url, text

REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "src/main/resources/aws/aps-quotas.json"
PAGE = "https://docs.aws.amazon.com/prometheus/latest/userguide/AMP_quotas.html"
COLUMNS = ["Name", "Default", "Adjustable", "Description"]
TABLE_RE = re.compile(r"<table\b.*?</table>", re.S)
ROW_RE = re.compile(r"<tr>(?P<row>.*?)</tr>", re.S)
CELL_RE = re.compile(r"<td[^>]*>(?P<cell>.*?)</td>", re.S)
DEFAULT_RE = re.compile(r"^Each supported Region: (?P<value>\d{1,3}(?:,\d{3})*)$")
CODE_RE = re.compile(r'href="https://console\.aws\.amazon\.com/servicequotas/home/services/aps/quotas/'
                     r'(?P<code>L-[0-9A-F]{8})"')
QUOTA_CODE_RE = re.compile(r"^L-[0-9A-F]{8}$")
INGEST_SECTION_RE = re.compile(r'<h2 id="AMP-ingest-limits">.*?</h2>(?P<section>.*?)(?=<h2 |\Z)', re.S)
SENTENCE_RE = re.compile(r"^[A-Z].*\.$")


def read_quotas(page: str) -> list[dict]:
    """Each row of the page's table of quotas, as it stands, in the page's order."""
    main = body(page, PAGE)
    table = next((found.group(0) for found in TABLE_RE.finditer(main)
                  if [text(cell) for cell in re.findall(r"<th[^>]*>(.*?)</th>", found.group(0), re.S)] == COLUMNS),
                 None)
    if table is None:
        raise ValueError(f"{PAGE} has no table of quotas with the columns {COLUMNS}: its layout changed")
    quotas = []
    for row in ROW_RE.finditer(table):
        cells = [match.group("cell") for match in CELL_RE.finditer(row.group("row"))]
        if not cells:
            continue
        if len(cells) != len(COLUMNS):
            raise ValueError(f"{PAGE} gives a row of its table as {[text(cell) for cell in cells]}: its layout "
                             f"changed")
        name, default, adjustable, description = (text(cell) for cell in cells)
        value = DEFAULT_RE.match(default)
        code = CODE_RE.search(cells[2])
        if not name or value is None or adjustable not in ("Yes", "No") or (adjustable == "Yes") != (code is not None) \
                or not description:
            raise ValueError(f"{PAGE} gives the quota {name!r} as {[text(cell) for cell in cells]}: its layout "
                             f"changed")
        quotas.append({"name": name, "value": int(value.group("value").replace(",", "")),
                       "adjustable": adjustable == "Yes", "quotaCode": code.group("code") if code else None,
                       "description": description})
    if not quotas:
        raise ValueError(f"{PAGE} lists no quota: its layout changed")
    names = [quota["name"] for quota in quotas]
    if len(set(names)) != len(names):
        raise ValueError(f"{PAGE} lists a quota twice: its layout changed")
    return quotas


def read_ingest_limits(page: str) -> list[str]:
    """Each limit the page's "Additional limits on ingested data" section lists, as its sentence."""
    section = INGEST_SECTION_RE.search(body(page, PAGE))
    if section is None:
        raise ValueError(f"{PAGE} has no section of additional limits on ingested data: its layout changed")
    items = re.search(r"<ul[^>]*>(?P<list>.*?)</ul>", section.group("section"), re.S)
    limits = [text(item) for item in re.findall(r"<li\b[^>]*>(.*?)</li>", items.group("list"), re.S)] if items else []
    if not limits or not all(SENTENCE_RE.match(limit) for limit in limits):
        raise ValueError(f"{PAGE} lists its additional limits on ingested data as {limits}: its layout changed")
    return limits


def build(page: str) -> dict:
    return {
        "_source": {
            "page": PAGE,
            "generator": "tools/aws/regen_aps_quotas.py",
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Every row of the page's table of quotas, in its order: the default every Region has, whether "
                    "it is adjustable, the code of its Service Quotas console link, and its description; and each "
                    "sentence of the page's additional limits on ingested data. Copied as the page gives them.",
        },
        "quotas": read_quotas(page),
        "ingestLimits": read_ingest_limits(page),
    }


def check(vendored: dict) -> list[str]:
    """What is wrong with the vendored file's shape, offline."""
    quotas = vendored.get("quotas")
    if not isinstance(quotas, list) or not quotas:
        return ["the file lists no quota"]
    problems = []
    for quota in quotas:
        if not isinstance(quota, dict) or set(quota) != {"name", "value", "adjustable", "quotaCode", "description"} \
                or not isinstance(quota["name"], str) or not quota["name"] \
                or not isinstance(quota["value"], int) or isinstance(quota["value"], bool) or quota["value"] < 0 \
                or not isinstance(quota["adjustable"], bool) \
                or (quota["adjustable"] != (isinstance(quota["quotaCode"], str)
                                            and QUOTA_CODE_RE.match(quota["quotaCode"]) is not None)) \
                or (not quota["adjustable"] and quota["quotaCode"] is not None) \
                or not isinstance(quota["description"], str) or not quota["description"]:
            name = quota.get("name") if isinstance(quota, dict) else quota
            problems.append(f"{name} is not a quota with its default, adjustability, code and description")
    names = [quota.get("name") for quota in quotas if isinstance(quota, dict)]
    if len(set(names)) != len(names):
        problems.append("the file lists a quota twice")
    limits = vendored.get("ingestLimits")
    if not isinstance(limits, list) or not limits \
            or not all(isinstance(limit, str) and SENTENCE_RE.match(limit) for limit in limits):
        problems.append("the file lists no additional limit on ingested data, one sentence each")
    return problems


def stale(vendored: dict, page: str) -> bool:
    """Whether the page now gives something other than the vendored file, its date aside."""
    built = build(page)
    return any(vendored.get(key) != built[key] for key in built if key != "_source")


def render(document: dict) -> str:
    """The file as JSON, a quota to a line so a page change reads as the quota it changed."""
    source = json.dumps(document["_source"], indent=2).replace("\n", "\n  ")
    lines = ["{", f'  "_source": {source},', '  "quotas": [']
    quotas = document["quotas"]
    lines.extend(f"    {json.dumps(quota)}{',' if q + 1 < len(quotas) else ''}" for q, quota in enumerate(quotas))
    lines.append("  ],")
    limits = json.dumps(document["ingestLimits"], indent=2).replace("\n", "\n  ")
    lines.extend([f'  "ingestLimits": {limits}', "}"])
    return "\n".join(lines) + "\n"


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
            print(f"{args.output.name}: {len(vendored['quotas'])} quotas are well formed")
            return 0
        page = fetch(PAGE)
        if args.verify:
            vendored = json.loads(args.output.read_text(encoding="utf-8"))
            if stale(vendored, page):
                print(f"error: {args.output.name} no longer says what the AMP user guide does: run "
                      f"make aps-quotas-sync", file=sys.stderr)
                return 1
            print(f"{args.output.name} matches the AMP user guide")
            return 0
        built = build(page)
    except OSError as e:
        print(f"error: could not read a source ({e})", file=sys.stderr)
        return 2
    except ValueError as e:
        print(f"error: {e}", file=sys.stderr)
        return 1
    args.output.write_text(render(built), encoding="utf-8")
    shown = args.output.relative_to(REPO_ROOT) if args.output.is_relative_to(REPO_ROOT) else args.output
    print(f"wrote {shown} ({len(built['quotas'])} quotas, {len(built['ingestLimits'])} ingest limits) from {PAGE}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
