#!/usr/bin/env python3
"""Vendor the API action prefixes EventBridge Scheduler does not support as a universal target into
tools/aws/sources/scheduler-unsupported-actions.json, a source of regen_eventbridgev2_universal_targets.py.

The EventBridge Scheduler User Guide lists them, one per line, in the code block of its "Unsupported actions" section:

    https://docs.aws.amazon.com/scheduler/latest/UserGuide/managing-targets-universal.html#unsupported-api-actions

This script copies the prefixes in the page's order. A section laid out in any other way is refused, so a reworded page
fails rather than leaving a prefix unread.

Run from anywhere in the repo:
    python3 tools/aws/fetch_scheduler_unsupported_actions.py           # rewrite the vendored file
    python3 tools/aws/fetch_scheduler_unsupported_actions.py --verify  # online: the file still says what the page does
"""
from __future__ import annotations

import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_eks_conditions import fetch_url

PAGE = "https://docs.aws.amazon.com/scheduler/latest/UserGuide/managing-targets-universal.md"
SOURCES = (PAGE,)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/scheduler-unsupported-actions.json"
# What --verify compares, the file's date aside.
FIELDS = ("prefixes",)

SECTION_RE = re.compile(r"^## Unsupported actions$(?P<body>.*?)(?=^## |\Z)", re.M | re.S)
BLOCK_RE = re.compile(r"^```[a-z]*\n(?P<lines>.*?)^```$", re.M | re.S)
PREFIX_RE = re.compile(r"[a-z][A-Za-z0-9]*")


def prefixes(page: str) -> list[str]:
    """Each action prefix the section lists, in its order."""
    section = SECTION_RE.search(page)
    if section is None:
        raise ValueError(f"{PAGE} has no Unsupported actions section: its layout changed")
    blocks = BLOCK_RE.findall(section.group("body"))
    if len(blocks) != 1:
        raise ValueError(f"{PAGE} lists unsupported actions in {len(blocks)} code blocks, not one: its layout changed")
    found = blocks[0].split("\n")[:-1]
    for prefix in found:
        if not PREFIX_RE.fullmatch(prefix):
            raise ValueError(f"{PAGE} lists an unsupported action in a layout it did not use: {prefix!r}: "
                             "its layout changed")
    if not found:
        raise ValueError(f"{PAGE} lists no unsupported action: its layout changed")
    return found


def build(fetch) -> dict:
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The prefixes of the API actions EventBridge Scheduler does not support as a universal target, "
                    "as the page writes them.",
        },
        "prefixes": prefixes(fetch(PAGE)),
    }


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "the EventBridge Scheduler User Guide", "aws-data-sync-botocore",
                                lambda built: f"{len(built['prefixes'])} prefixes")


if __name__ == "__main__":
    sys.exit(main())
