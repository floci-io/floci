#!/usr/bin/env python3
"""Regenerate src/main/resources/aws/aps-default-scraper-configuration.json, the scraper configuration
GetDefaultScraperConfiguration answers, from the AMP user guide's "Set up managed collectors for Amazon EKS" page.

The page's "Scraper configuration" section prints the one configuration AWS publishes, a sample with a 30 second
scrape interval:

    Sample configuration file

    The following is a sample YAML configuration file with a 30 second scrape interval. ...

    global:
       scrape_interval: 30s
       ...

    https://docs.aws.amazon.com/prometheus/latest/userguide/AMP-collector-how-to.html

The user guide says GetDefaultScraperConfiguration gives "a general purpose configuration" and prints no other, so
the sample's code block is copied as it stands, character for character once the page's markup is taken off. A
section without its sample, or a sample that is not a configuration with global and scrape_configs, is refused, so a
reworded page fails rather than changing the configuration unseen. Nothing in the output is written by hand.

The page is live rather than a pinned dependency, so `--check` is offline and reads the vendored file's shape, and
`--verify` reads the page again.

Run from anywhere in the repo:
    python3 tools/aws/regen_aps_default_scraper_configuration.py           # rewrite the vendored file (online)
    python3 tools/aws/regen_aps_default_scraper_configuration.py --check   # offline: the vendored file is well formed
    python3 tools/aws/regen_aps_default_scraper_configuration.py --verify  # online: the file still says what the page does
"""
from __future__ import annotations

import argparse
import html
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

from regen_aps_prometheus_apis import body, fetch_url

REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "src/main/resources/aws/aps-default-scraper-configuration.json"
PAGE = "https://docs.aws.amazon.com/prometheus/latest/userguide/AMP-collector-how-to.html"
SECTION_RE = re.compile(r'<h2 id="AMP-collector-configuration">.*?</h2>(?P<section>.*?)(?=<h2 |\Z)', re.S)
SAMPLE_RE = re.compile(r"<p><b>Sample configuration file</b></p>.*?<pre\b[^>]*>(?P<pre>.*?)</pre>", re.S)
CODE_RE = re.compile(r"<code\b[^>]*>(?P<code>.*?)</code>", re.S)
TOP_LEVEL_RE = re.compile(r"^(?P<key>[a-z_]+):", re.M)


def read_configuration(page: str) -> str:
    """The section's sample configuration, as the page prints it."""
    section = SECTION_RE.search(body(page, PAGE))
    if section is None:
        raise ValueError(f"{PAGE} has no Scraper configuration section: its layout changed")
    sample = SAMPLE_RE.search(section.group("section"))
    code = CODE_RE.search(sample.group("pre")) if sample else None
    if code is None:
        raise ValueError(f"{PAGE} has no sample configuration file in its Scraper configuration section: its layout "
                         f"changed")
    configuration = html.unescape(re.sub(r"<[^>]+>", "", code.group("code"))).rstrip() + "\n"
    problems = shape_problems(configuration)
    if problems:
        raise ValueError(f"{PAGE} gives a sample configuration that {problems[0]}: its layout changed")
    return configuration


def shape_problems(configuration: object) -> list[str]:
    """What keeps a text from being a scraper configuration: global and scrape_configs at its top level."""
    if not isinstance(configuration, str) or not configuration.strip():
        return ["is empty"]
    keys = TOP_LEVEL_RE.findall(configuration)
    if keys[:1] != ["global"] or "scrape_configs" not in keys:
        return [f"has the top-level keys {keys}, not global and scrape_configs"]
    if "\t" in configuration:
        return ["is indented with tabs, which YAML refuses"]
    return []


def build(page: str) -> dict:
    return {
        "_source": {
            "page": PAGE,
            "generator": "tools/aws/regen_aps_default_scraper_configuration.py",
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The Sample configuration file of the page's Scraper configuration section, the general purpose "
                    "configuration the user guide says GetDefaultScraperConfiguration gives. Copied as the page "
                    "prints it.",
        },
        "configuration": read_configuration(page),
    }


def check(vendored: dict) -> list[str]:
    """What is wrong with the vendored file's shape, offline."""
    return [f"the configuration {problem}" for problem in shape_problems(vendored.get("configuration"))]


def stale(vendored: dict, page: str) -> bool:
    """Whether the page now gives something other than the vendored file, its date aside."""
    return vendored.get("configuration") != build(page)["configuration"]


def render(document: dict) -> str:
    return json.dumps(document, indent=2) + "\n"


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
            print(f"{args.output.name}: the default scraper configuration is well formed")
            return 0
        page = fetch(PAGE)
        if args.verify:
            vendored = json.loads(args.output.read_text(encoding="utf-8"))
            if stale(vendored, page):
                print(f"error: {args.output.name} no longer says what the AMP user guide does: run "
                      f"make aps-default-scraper-configuration-sync", file=sys.stderr)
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
    print(f"wrote {shown} ({len(built['configuration'].splitlines())} lines) from {PAGE}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
