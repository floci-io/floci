#!/usr/bin/env python3
"""Vendor what the Amazon MQ developer guide says a broker configuration can hold, into
src/main/resources/aws/amazonmq-configurations.json, which ConfigurationRules reads.

No API model gives any of it. The guide's pages are read as the Markdown AWS serves beside them:

- `engineVersions`: the versions each engine is offered in, newest first. The ActiveMQ page lists every version with
  the day its support ends, and one whose day has passed is not offered; the RabbitMQ page says "Amazon MQ supports
  RabbitMQ 4.3 and 4.2 in the RabbitMQ 4 release series" for each series.
- `elements`: each XML element an ActiveMQ configuration can hold, with the attributes the guide permits on it, or null
  where it lists none. The elements are those of the permitted elements, their collections and the children of both, the
  child elements the guide describes on their own page, and those of its networks of brokers, whose
  `transportConnectors` the lists leave out. An entry of the attribute list naming no element is an attribute of the
  element before it, as `usePrefetchExtension` of `policyEntry` is.
- `sectionKeys`: the only keys a RabbitMQ configuration can set inside an instance type's section.

Run from anywhere in the repo:
    python3 tools/aws/fetch_amazonmq_configurations.py           # rewrite the vendored file
    python3 tools/aws/fetch_amazonmq_configurations.py --verify  # online: the vendored file matches the pages
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from datetime import date, datetime, timezone
from pathlib import Path

from fetch_sqs_redrive_permissions import fetch_url

GUIDE = "https://docs.aws.amazon.com/amazon-mq/latest/developer-guide/"
PAGES = {name: f"{GUIDE}{name}.md" for name in (
    "activemq-version-management", "rabbitmq-version-management", "permitted-elements", "permitted-attributes",
    "permitted-collections", "child-element-details", "network-of-brokers", "configure-resource-limits")}
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "src/main/resources/aws/amazonmq-configurations.json"
FACTS = ("engineVersions", "elements", "sectionKeys")
ACTIVEMQ_ROW = re.compile(r"^\| ActiveMQ (?P<version>\d+\.\d+)(?: \(recommended\))? \| (?P<ends>[^|]*)\|", re.M)
RABBITMQ_SERIES = re.compile(r"Amazon MQ supports RabbitMQ (?P<versions>[\d., and]+) in the RabbitMQ \d+ release series")
ELEMENT_ROW = re.compile(r"^\| (?P<name>[a-z]\w+)(?: \[| \|)", re.M)
TOP_ENTRY = re.compile(r"^- \*\*`?(?P<name>\w+)`?\*\*")
NESTED_ENTRY = re.compile(r"^  - (?P<name>\w+)")
LABELLED = re.compile(r"\*\*Child (?:Collection )?Element:\*\* (?:\[?`)?(?P<name>\w+)")
LISTED_CHILD = re.compile(r"^    - (?P<name>\w+)", re.M)
DETAILED = re.compile(r"^## (?P<name>[a-z]\w+)$", re.M)
DETAILED_CHILD = re.compile(r"^#+ Child Element\n(?:<a[^\n]*\n)?\s*#+ (?P<name>[a-z]\w+)$", re.M)
XML_ELEMENT = re.compile(r"<(?P<name>[a-z]\w+)[\s>]")
XML_BLOCK = re.compile(r"^\s*```(?:xml)?\n(?P<xml>\s*<.*?)^\s*```", re.M | re.S)
SECTION_KEYS = re.compile(r"are supported inside a section\.[^\n]*\n(?P<keys>(?:\+ `[^`]+`\n)+)")


def some(found, url: str, what: str):
    """What was read of the page. Refused when it is nothing: the page's wording changed."""
    if not found:
        raise ValueError(f"{url} gives no {what}: its wording changed")
    return found


def newest_first(versions) -> list[str]:
    return sorted(set(versions), key=lambda version: [int(part) for part in version.split(".")], reverse=True)


def engine_versions(pages: dict[str, str], today: date) -> dict[str, list[str]]:
    offered = []
    for row in ACTIVEMQ_ROW.finditer(pages["activemq-version-management"]):
        ends = row.group("ends").strip()
        if not ends or datetime.strptime(ends, "%B %d, %Y").date() > today:
            offered.append(row.group("version"))
    rabbitmq = [version for series in RABBITMQ_SERIES.finditer(pages["rabbitmq-version-management"])
                for version in re.findall(r"\d+\.\d+", series.group("versions"))]
    return {"ACTIVEMQ": newest_first(some(offered, PAGES["activemq-version-management"], "supported version")),
            "RABBITMQ": newest_first(some(rabbitmq, PAGES["rabbitmq-version-management"], "supported version"))}


def names(pattern: re.Pattern, page: str) -> list[str]:
    return [match.group("name") for match in pattern.finditer(page)]


def attribute_lists(page: str) -> list[tuple[str, list[str]]]:
    """Each entry of the attribute list with the attributes under it, in the page's order."""
    entries: list[tuple[str, list[str]]] = []
    for line in page.splitlines():
        top, nested = TOP_ENTRY.match(line), NESTED_ENTRY.match(line)
        if top:
            entries.append((top.group("name"), []))
        elif nested and entries:
            entries[-1][1].append(nested.group("name"))
    return some(entries, PAGES["permitted-attributes"], "attribute")


def elements(pages: dict[str, str]) -> dict[str, list[str] | None]:
    collections = pages["permitted-collections"]
    details = pages["child-element-details"]
    examples = "".join(match.group("xml") for match in XML_BLOCK.finditer(pages["network-of-brokers"]))
    found: dict[str, list[str] | None] = {}
    for url, read in ((PAGES["permitted-elements"], names(ELEMENT_ROW, pages["permitted-elements"])),
                      (PAGES["permitted-collections"], names(LABELLED, collections) + names(LISTED_CHILD, collections)),
                      (PAGES["child-element-details"], names(DETAILED, details) + names(DETAILED_CHILD, details)),
                      (PAGES["network-of-brokers"], names(XML_ELEMENT, examples))):
        found.update(dict.fromkeys(some(read, url, "element")))
    owner = None
    for name, attributes in attribute_lists(pages["permitted-attributes"]):
        if attributes or name in found:
            owner = name
            found[name] = sorted(attributes) or None
        elif owner is None:
            raise ValueError(f"{PAGES['permitted-attributes']} lists {name} before any element")
        else:
            found[owner] = sorted([*(found[owner] or []), name])
    return dict(sorted(found.items()))


def section_keys(pages: dict[str, str]) -> list[str]:
    listed = some(SECTION_KEYS.search(pages["configure-resource-limits"]), PAGES["configure-resource-limits"],
                  "key of a section")
    return sorted(re.findall(r"`([^`]+)`", listed.group("keys")))


def build(pages: dict[str, str], today: date) -> dict:
    return {"_source": {"pages": list(PAGES.values()),
                        "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
                        "retrieved": today.isoformat(),
                        "note": "The engine versions Amazon MQ offers, newest first, the elements an ActiveMQ "
                                "configuration can hold with their attributes, null where the guide lists none, and "
                                "the keys a section of a RabbitMQ configuration can set."},
            "engineVersions": engine_versions(pages, today),
            "elements": elements(pages),
            "sectionKeys": section_keys(pages)}


def stale(vendored: dict, built: dict) -> bool:
    return any(vendored.get(fact) != built[fact] for fact in FACTS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the pages")
    args = parser.parse_args(argv)
    try:
        built = build({name: fetch(url) for name, url in PAGES.items()}, datetime.now(timezone.utc).date())
    except (OSError, ValueError) as error:
        print(f"error: {error}", file=sys.stderr)
        return 2
    if args.verify:
        if stale(json.loads(OUTPUT.read_text(encoding="utf-8")), built):
            print(f"error: {OUTPUT} differs from the Amazon MQ developer guide", file=sys.stderr)
            return 1
        return 0
    OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    return 0


if __name__ == "__main__":
    sys.exit(main())
