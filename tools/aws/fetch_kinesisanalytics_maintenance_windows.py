#!/usr/bin/env python3
"""Vendor the maintenance window Managed Service for Apache Flink gives an application in each Region, from the table
of the developer guide's page on maintenance.

    | US East (N. Virginia) | 03:00-11:00 UTC |

    https://docs.aws.amazon.com/managed-flink/latest/java/maintenance.html

The page names each Region. botocore's `endpoints.json` gives the code of that name.

Run from anywhere in the repo:
    python3 tools/aws/fetch_kinesisanalytics_maintenance_windows.py            # rewrite the vendored file in place
    python3 tools/aws/fetch_kinesisanalytics_maintenance_windows.py --verify   # exit 1 when the page says otherwise
"""
from __future__ import annotations

import argparse
import json
import re
import sys
import unicodedata
from datetime import datetime, timezone
from pathlib import Path

from fetch_sqs_redrive_permissions import fetch_url
from regen_partitions import resolve_botocore_data

PAGE = "https://docs.aws.amazon.com/managed-flink/latest/java/maintenance.md"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "src/main/resources/aws/kinesisanalytics-maintenance-windows.json"
HOURS = 8
ROW_RE = re.compile(r"^\| (?P<region>[^|]+?) \| (?P<start>\d\d:\d\d)\W(?P<end>\d\d:\d\d) UTC \|\s*$", re.MULTILINE)
TABLE_RE = re.compile(r"^\| AWS Region \| Maintenance time window \|\s*\n\|[ |-]+\n(?P<rows>(?:\|.*\n)+)", re.MULTILINE)


def plain(name: str) -> str:
    """`name` without accents: the page writes São Paulo, botocore Sao Paulo."""
    return unicodedata.normalize("NFKD", name).encode("ascii", "ignore").decode("ascii")


def region_codes(endpoints: dict) -> dict[str, str]:
    return {plain(region["description"]): code for partition in endpoints["partitions"]
            for code, region in partition["regions"].items()}


def minutes(time: str) -> int:
    hour, minute = time.split(":")
    return int(hour) * 60 + int(minute)


def windows(page: str, codes: dict[str, str]) -> dict[str, str]:
    """The start of the window in each Region, by its code. A row that cannot be read, a Region botocore does not
    name or a window of another length is refused."""
    table = TABLE_RE.search(page)
    if not table:
        raise ValueError(f"{PAGE} has no table of maintenance windows: its layout changed")
    rows = list(ROW_RE.finditer(table.group("rows")))
    if len(rows) != len(table.group("rows").strip().splitlines()):
        raise ValueError(f"{PAGE} has a row this cannot read: its layout changed")
    starts = {}
    for row in rows:
        code = codes.get(plain(row.group("region")))
        if code is None:
            raise ValueError(f"botocore names no Region {row.group('region')}")
        if (minutes(row.group("end")) - minutes(row.group("start"))) % (24 * 60) != HOURS * 60:
            raise ValueError(f"the window of {row.group('region')} is not of {HOURS} hours")
        starts[code] = row.group("start")
    return dict(sorted(starts.items()))


def build(page: str, codes: dict[str, str]) -> dict:
    return {"_source": {"page": PAGE,
                        "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
                        "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
                        "note": "When the 8 hour maintenance window of an application starts in each Region, in UTC, "
                                "until UpdateApplicationMaintenanceConfiguration moves it."},
            "windows": windows(page, codes)}


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true")
    args = parser.parse_args(argv)
    try:
        data, _ = resolve_botocore_data(None)
        codes = region_codes(json.loads((data / "endpoints.json").read_text(encoding="utf-8")))
        built = build(fetch(PAGE), codes)
    except (OSError, ValueError) as error:
        print(f"error: {error}", file=sys.stderr)
        return 2
    if args.verify:
        if json.loads(OUTPUT.read_text(encoding="utf-8")).get("windows") != built["windows"]:
            print(f"error: {OUTPUT} differs from the developer guide", file=sys.stderr)
            return 1
    else:
        OUTPUT.write_text(json.dumps(built, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    return 0


if __name__ == "__main__":
    sys.exit(main())
