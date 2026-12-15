#!/usr/bin/env python3
"""Vendor the values KMS takes in a request parameter, and the one it reads when none is given, from its API reference.

botocore's model gives `ScheduleKeyDeletion`'s `PendingWindowInDays` the range of its shape, 1 to 365, where KMS
refuses anything outside 7 to 30. The API reference says so for the parameter, in sentences this copies as written:

    If you include a value, it must be between 7 and 30, inclusive. If you do not include a value, it defaults to 30.

The same sentence on a `Limit` does not hold: KMS serves a `ListGrants` page of 1000 where it says "between 1 and 100",
so a page is read only where `PAGES` grants it, each for the operation it documents.

Run from anywhere in the repo:
    python3 tools/aws/fetch_kms_parameter_windows.py            # rewrite the vendored file in place
    python3 tools/aws/fetch_kms_parameter_windows.py --verify   # exit 1 when the pages no longer say what it holds
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

from fetch_iam_identifiers import PARAMETERS_RE, sentences, text
from fetch_sqs_redrive_permissions import fetch_url

PAGES = {"ScheduleKeyDeletion": "https://docs.aws.amazon.com/kms/latest/APIReference/API_ScheduleKeyDeletion.html"}
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/kms-parameter-windows.json"
WINDOW_RE = re.compile(r"^If you include a value, it must be between (\d+) and (\d+), inclusive\.$")
DEFAULT_RE = re.compile(r"^If you do not include a value, it defaults to (\d+)\.$")
# A request parameter of the page, its name in the term's bold link, and its description.
PARAMETER_RE = re.compile(r"<dt\b[^>]*>.*?<b>(?P<parameter>.*?)</b>.*?</dt>\s*<dd>(?P<body>.*?)</dd>", re.S)


def windows(operation: str, page: str) -> list[dict]:
    """Each parameter of the operation's page whose description gives the values it must be between, with them, the
    value it defaults to, and the sentences they are read from. Refused when such a parameter gives no default, which a
    request leaving the parameter out would otherwise have no value for."""
    parameters = PARAMETERS_RE.search(page)
    found = []
    for match in PARAMETER_RE.finditer(parameters.group(0) if parameters else ""):
        said = sentences(match.group("body"))
        bounds = next((hit for hit in map(WINDOW_RE.match, said) if hit), None)
        if bounds is None:
            continue
        parameter = text(match.group("parameter"))
        default = next((hit for hit in map(DEFAULT_RE.match, said) if hit), None)
        if default is None:
            raise ValueError(f"{PAGES[operation]} gives {parameter} the values it must be between but no default: "
                             f"its wording changed")
        found.append({"operation": operation, "parameter": parameter, "min": int(bounds.group(1)),
                      "max": int(bounds.group(2)), "default": int(default.group(1)),
                      "sentences": [bounds.group(0), default.group(0)]})
    if not found:
        raise ValueError(f"{PAGES[operation]} gives no parameter the values it must be between: its layout or "
                         f"wording changed")
    return found


def build(pages: dict[str, str]) -> dict:
    return {"_source": {"pages": [PAGES[operation] for operation in sorted(PAGES)],
                        "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
                        "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
                        "note": "Request parameters, the values the API reference says KMS takes in each and the one "
                                "it reads when none is given, with the sentences saying so, copied as written."},
            "windows": [entry for operation in sorted(PAGES) for entry in windows(operation, pages[operation])]}


def fetch_all(fetch=fetch_url) -> dict[str, str]:
    return {operation: fetch(url) for operation, url in PAGES.items()}


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    return vendored.get("windows") != build(pages)["windows"]


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true")
    args = parser.parse_args(argv)
    try:
        pages = fetch_all(fetch)
        built = build(pages)
    except (OSError, ValueError) as error:
        print(f"error: {error}", file=sys.stderr)
        return 2
    if args.verify:
        if stale(json.loads(OUTPUT.read_text(encoding="utf-8")), pages):
            print(f"error: {OUTPUT} differs from the KMS API reference", file=sys.stderr)
            return 1
    else:
        OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    return 0


if __name__ == "__main__":
    sys.exit(main())
