#!/usr/bin/env python3
"""Regenerate src/main/resources/aws/aps-scraper-limitations.json, the limitations of the scrapers Amazon Managed
Service for Prometheus runs, from the AMP user guide's managed collector page.

The page lists them twice. Its "Scraper configuration" section, after the sample configuration, lists the limits a
scraper's configuration has:

    The following are limitations specific to AWS managed collectors:

    Scrape interval - The scraper config can't specify a scrape interval of less than 30 seconds.
    Targets - Targets in the static_config must be specified as IP addresses.
    ...

and its "Scraper limitations" section lists those of the scrapers themselves:

    There are few limitations to the fully managed scrapers provided by Amazon Managed Service for Prometheus.

    Collectors - You can have a maximum of 10 Amazon Managed Service for Prometheus scrapers per region per account.
    ...

    https://docs.aws.amazon.com/prometheus/latest/userguide/AMP-collector-how-to.html

Each bullet is copied as the page prints it: its bold name, its sentences, the code values it names, the example it
prints and its note. A bullet whose words, outside its code values, give exactly one number has it as its value, its
thousands separators taken off; a number in a path, a host and port or a version is no such number. A list that is missing, or a bullet without a name or sentences, is refused, so a reworded page fails
rather than changing the file unseen. Nothing in the output is written by hand.

The page is live rather than a pinned dependency, so `--check` is offline and reads the vendored file's shape, and
`--verify` reads the page again.

Run from anywhere in the repo:
    python3 tools/aws/regen_aps_scraper_limitations.py           # rewrite the vendored file (online)
    python3 tools/aws/regen_aps_scraper_limitations.py --check   # offline: the vendored file is well formed
    python3 tools/aws/regen_aps_scraper_limitations.py --verify  # online: the file still says what the page does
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
OUTPUT = REPO_ROOT / "src/main/resources/aws/aps-scraper-limitations.json"
PAGE = "https://docs.aws.amazon.com/prometheus/latest/userguide/AMP-collector-how-to.html"
CONFIGURATION_ID = "AMP-collector-configuration"
LIMITS_ID = "AMP-collector-limits"
CONFIGURATION_LEAD = "The following are limitations specific to AWS managed collectors:"
LIMITS_LEAD = "There are few limitations to the fully managed scrapers provided by Amazon Managed Service for Prometheus."
LIST_RE = re.compile(r'<ul class="itemizedlist">(?P<items>.*?)</ul>', re.S)
ITEM_RE = re.compile(r'<li class="listitem">(?P<item>.*?)</li>', re.S)
NAME_RE = re.compile(r"^\s*<p>\s*<b>(?P<name>.*?)</b>\s*(?:–|&ndash;|-)\s*(?P<rest>.*)$", re.S)
NOTE_RE = re.compile(r'<div class="awsdocs-note">.*?<div class="awsdocs-note-text">(?P<note>.*?)</div>\s*</div>', re.S)
PRE_RE = re.compile(r"<pre\b[^>]*>(?P<pre>.*?)</pre>", re.S)
CODE_RE = re.compile(r'<code class="code">(?P<code>.*?)</code>', re.S)
LISTING_RE = re.compile(r"<code\b[^>]*>(?P<code>.*?)</code>", re.S)
NUMBER_RE = re.compile(r"(?<![\w./:-])\d{1,3}(?:,\d{3})+(?![\w,])|(?<![\w./:,-])\d+(?![\w,])")


def text(markup: str) -> str:
    """The markup's text, its tags taken off and its runs of white space made one space."""
    return re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", "", markup))).strip()


def section(page: str, section_id: str) -> str:
    found = re.search(rf'<h2 id="{section_id}">.*?</h2>(?P<section>.*?)(?=<h2 |\Z)', body(page, PAGE), re.S)
    if found is None:
        raise ValueError(f"{PAGE} has no section {section_id}: its layout changed")
    return found.group("section")


def bullets(page: str, section_id: str, lead: str) -> list[dict]:
    """The bullets of the list that follows the sentence `lead` in the section `section_id`."""
    markup = section(page, section_id)
    start = text_offset(markup, lead)
    found = LIST_RE.search(markup, start) if start >= 0 else None
    if found is None:
        raise ValueError(f"{PAGE} has no list after \"{lead}\" in its section {section_id}: its layout changed")
    items = [read_bullet(item.group("item")) for item in ITEM_RE.finditer(found.group("items"))]
    if not items:
        raise ValueError(f"{PAGE} lists no limitation after \"{lead}\": its layout changed")
    return items


def text_offset(markup: str, sentence: str) -> int:
    """Where in `markup` the paragraph holding `sentence` ends, or -1 when no paragraph holds it."""
    for paragraph in re.finditer(r"<p>(?P<p>.*?)</p>", markup, re.S):
        if text(paragraph.group("p")) == sentence:
            return paragraph.end()
    return -1


def read_bullet(item: str) -> dict:
    note = NOTE_RE.search(item)
    without_note = NOTE_RE.sub("", item)
    listing = PRE_RE.search(without_note)
    sentences_markup = PRE_RE.sub("", without_note)
    named = NAME_RE.match(sentences_markup)
    if named is None:
        raise ValueError(f"{PAGE} lists a limitation without a bold name: its layout changed")
    sentences = text(named.group("rest"))
    if not sentences:
        raise ValueError(f"{PAGE} lists the limitation {text(named.group('name'))} without sentences")
    words = text(CODE_RE.sub(" ", named.group("rest")))
    numbers = [int(number.replace(",", "")) for number in NUMBER_RE.findall(words)]
    bullet = {
        "name": text(named.group("name")),
        "text": sentences,
        "code": [text(code.group("code")) for code in CODE_RE.finditer(named.group("rest"))],
        "value": numbers[0] if len(numbers) == 1 else None,
    }
    if listing is not None:
        code = LISTING_RE.search(listing.group("pre"))
        bullet["listing"] = html.unescape(re.sub(r"<[^>]+>", "", code.group("code") if code else listing.group("pre")))
    if note is not None:
        bullet["note"] = text(note.group("note"))
    return bullet


def build(page: str) -> dict:
    return {
        "_source": {
            "page": PAGE,
            "generator": "tools/aws/regen_aps_scraper_limitations.py",
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The limitations of a scraper's configuration the Scraper configuration section lists after its "
                    "sample, and those of the scrapers the Scraper limitations section lists: each bullet's name, "
                    "sentences, code values, example and note, as printed, and the one number its sentences give as "
                    "its value.",
        },
        "configuration": bullets(page, CONFIGURATION_ID, CONFIGURATION_LEAD),
        "scrapers": bullets(page, LIMITS_ID, LIMITS_LEAD),
    }


def bullet_problems(name: str, items: object) -> list[str]:
    if not isinstance(items, list) or not items:
        return [f"{name} lists no limitation"]
    problems = []
    for index, item in enumerate(items):
        if not isinstance(item, dict) or not isinstance(item.get("name"), str) or not item["name"] \
                or not isinstance(item.get("text"), str) or not item["text"]:
            problems.append(f"{name} has a limitation {index} without a name and sentences")
        elif not isinstance(item.get("code"), list) or not all(isinstance(code, str) for code in item["code"]):
            problems.append(f"{name} has a limitation {item['name']} whose code values are not a list of text")
        elif item.get("value") is not None and (not isinstance(item["value"], int) or isinstance(item["value"], bool)):
            problems.append(f"{name} has a limitation {item['name']} whose value is not a number")
        elif any(key in item and (not isinstance(item[key], str) or not item[key].strip())
                 for key in ("listing", "note")):
            problems.append(f"{name} has a limitation {item['name']} whose example or note is not text")
    names = [item.get("name") for item in items if isinstance(item, dict)]
    problems += [f"{name} names the limitation {duplicate} twice"
                 for duplicate in sorted({n for n in names if names.count(n) > 1})]
    return problems


def check(vendored: dict) -> list[str]:
    """What is wrong with the vendored file's shape, offline."""
    return bullet_problems("configuration", vendored.get("configuration")) \
        + bullet_problems("scrapers", vendored.get("scrapers"))


def stale(vendored: dict, built: dict) -> bool:
    """Whether the page now gives something other than the vendored file, its source and date aside."""
    def facts(document: dict) -> dict:
        return {key: value for key, value in document.items() if key != "_source"}
    return facts(vendored) != facts(built)


def render(document: dict) -> str:
    return json.dumps(document, indent=2, ensure_ascii=False) + "\n"


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--check", action="store_true", help="offline: the vendored file is well formed")
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the page")
    parser.add_argument("--output", type=Path, default=OUTPUT, help=argparse.SUPPRESS)
    args = parser.parse_args(argv)
    try:
        if args.check:
            problems = check(json.loads(args.output.read_text(encoding="utf-8")))
            for problem in problems:
                print(f"error: {problem}", file=sys.stderr)
            if problems:
                return 1
            print(f"{args.output.name}: the scraper limitations are well formed")
            return 0
        built = build(fetch(PAGE))
        problems = check(built)
        if problems:
            raise ValueError(f"{PAGE} gives limitations that {problems[0]}")
        if args.verify:
            if stale(json.loads(args.output.read_text(encoding="utf-8")), built):
                print(f"error: {args.output.name} no longer says what the AMP user guide does: run "
                      f"make aps-scraper-limitations-sync", file=sys.stderr)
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
    print(f"wrote {shown} ({len(built['configuration'])} configuration and {len(built['scrapers'])} scraper "
          f"limitations) from {PAGE}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
