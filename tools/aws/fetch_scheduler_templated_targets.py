#!/usr/bin/env python3
"""Vendor the templated targets of EventBridge Scheduler into tools/aws/sources/scheduler-templated-targets.json, a
source of regen_eventbridgev2_universal_targets.py.

The EventBridge Scheduler User Guide lists each templated target with the operation it calls:

    + **Amazon ECS** – [`RunTask`](https://docs.aws.amazon.com/AmazonECS/latest/APIReference/API_RunTask.html)

    https://docs.aws.amazon.com/scheduler/latest/UserGuide/managing-targets-templated.html

This script copies each target's service as the page writes it, its operations, and the link of each operation, in the
page's order. A target laid out in any other way is refused, so a reworded page fails rather than leaving a target
unread.

Run from anywhere in the repo:
    python3 tools/aws/fetch_scheduler_templated_targets.py           # rewrite the vendored file
    python3 tools/aws/fetch_scheduler_templated_targets.py --verify  # online: the file still says what the page does
"""
from __future__ import annotations

import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_eks_conditions import fetch_url

PAGE = "https://docs.aws.amazon.com/scheduler/latest/UserGuide/managing-targets-templated.md"
SOURCES = (PAGE,)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/scheduler-templated-targets.json"
# What --verify compares, the file's date aside.
FIELDS = ("targets",)

TARGET_START_RE = re.compile(r"^\+ \*\*", re.M)
OPERATION = r"\[`?(?P<{0}>[A-Za-z0-9]+)`?\]\((?P<{1}>https://[^)\s]+)\)"
TARGET_RE = re.compile(r"^\+ \*\*(?P<service>[^*\n]+)\*\* \u2013 (?P<operations>" + OPERATION.format("a", "b")
                       + r"(?: or " + OPERATION.format("c", "d") + r")*)$", re.M)
OPERATION_RE = re.compile(OPERATION.format("name", "link"))


def targets(page: str) -> list[dict]:
    """Each templated target the page lists, in its order."""
    found = []
    for line in page.splitlines():
        if not TARGET_START_RE.match(line):
            continue
        target = TARGET_RE.fullmatch(line)
        if target is None:
            raise ValueError(f"{PAGE} lists a target in a layout it did not use: {line!r}: its layout changed")
        operations = [(each.group("name"), each.group("link"))
                      for each in OPERATION_RE.finditer(target.group("operations"))]
        found.append({"service": target.group("service"),
                      "operations": [name for name, _ in operations],
                      "references": [link for _, link in operations]})
    if not found:
        raise ValueError(f"{PAGE} lists no templated target: its layout changed")
    return found


def build(fetch) -> dict:
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each templated target of EventBridge Scheduler, its operations and their links, as the page "
                    "writes them.",
        },
        "targets": targets(fetch(PAGE)),
    }


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "the EventBridge Scheduler User Guide", "aws-data-sync-botocore",
                                lambda built: f"{len(built['targets'])} targets")


if __name__ == "__main__":
    sys.exit(main())
