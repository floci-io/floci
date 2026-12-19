#!/usr/bin/env python3
"""Vendor the KMS developer guide's resource quotas, and the operations it says meet each, from its page of them.

botocore's model lists LimitExceededException among the errors of CreateAlias, UpdateAlias and RotateKeyOnDemand, "The
request was rejected because a length constraint or quota was exceeded", but no quota. The guide's page of resource
quotas lists each in a table, with its default value, what it applies to and whether it is adjustable:

    Quota name           Default value  Applies to                Adjustable
    Aliases per KMS key  50             Customer created aliases  Yes
    On-demand rotation   25             Customer managed keys     No

and gives each a section, which the table's row links to, naming the operations that meet it where it says so:

    You can associate up to 50 aliases with each customer managed key. Aliases that AWS associates with AWS managed
    keys do not count against this quota. You might encounter this quota when you create or update an alias.

    You can perform on-demand key rotation a maximum of 25 times per KMS key. If you try to perform more on-demand
    rotations, the RotateKeyOnDemand operation fails.

    https://docs.aws.amazon.com/kms/latest/developerguide/resource-limits.html

This copies every row as it stands, and reads from its section the operations meeting it (`operations`): the one named
as failing, or, of "when you <verb> or <verb> an <thing>", each verb with the thing (CreateAlias and UpdateAlias), with
the sentences they are read from. A row whose section names no operation has none. A section speaking of an operation
failing or of meeting the quota in other words is refused, as is a row naming no section of the page, so a page
reworded loses no operation unseen. tools/aws/regen_kms_shapes.py reads it.

Run from anywhere in the repo:
    python3 tools/aws/fetch_kms_resource_quotas.py            # rewrite the vendored file in place
    python3 tools/aws/fetch_kms_resource_quotas.py --verify   # exit 1 when the page no longer says what it holds
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

from fetch_iam_identifiers import text
from fetch_sqs_redrive_permissions import fetch_url

PAGE = "https://docs.aws.amazon.com/kms/latest/developerguide/resource-limits.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/kms-resource-quotas.json"
COLUMNS = ["Quota name", "Default value", "Applies to", "Adjustable"]
TABLE_RE = re.compile(r"<table\b.*?</table>", re.S)
ROW_RE = re.compile(r"<tr>(?P<row>.*?)</tr>", re.S)
CELL_RE = re.compile(r"<td[^>]*>(?P<cell>.*?)</td>", re.S)
ANCHOR_RE = re.compile(r'<a href="#(?P<anchor>[^"]+)">')
VALUE_RE = re.compile(r"^\d{1,3}(?:,\d{3})*$")
ADJUSTABLE = {"Yes": True, "No": False}
# A section of the page, from its heading to the next one or the end of the page's body.
SECTION_RE = r'<h2 id="{anchor}">(?P<heading>.*?)</h2>(?P<body>.*?)(?=<h2 |<div class="prev-next"|\Z)'
FAILS_RE = re.compile(r"\bthe (?P<operation>[A-Z][A-Za-z]+) operation fails\.$")
ENCOUNTER_RE = re.compile(r"^You might encounter this quota when you (?P<verbs>[a-z]+(?: or [a-z]+)*) an? "
                          r"(?P<thing>[a-z]+)\.$")
MENTION_RE = re.compile(r"\boperation fails\b|\bencounter this quota\b")


def written(fragment: str) -> str:
    """A fragment of the page as text, as it reads: no space before the punctuation a tag left it beside."""
    return re.sub(r"\s+([.,])", r"\1", text(fragment))


def section_sentences(page: str, anchor: str) -> list[str]:
    """The sentences of the paragraphs of the section `anchor` heads; refused when the page has no such section."""
    section = re.search(SECTION_RE.format(anchor=re.escape(anchor)), page, re.S)
    if section is None:
        raise ValueError(f"{PAGE} has no section {anchor!r} its table links a quota to: its layout changed")
    return [sentence for paragraph in re.findall(r"<p>(.*?)</p>", section.group("body"), re.S)
            for sentence in re.split(r"(?<=\.)\s+(?=[A-Z])", written(paragraph)) if sentence]


def operations_of(name: str, said: list[str]) -> tuple[list[str], list[str]]:
    """The operations the sentences of a quota's section say meet it, and the sentences saying so."""
    operations, read = [], []
    for sentence in said:
        fails, encounter = FAILS_RE.search(sentence), ENCOUNTER_RE.match(sentence)
        if fails is not None:
            operations.append(fails.group("operation"))
        elif encounter is not None:
            operations += [verb.capitalize() + encounter.group("thing").capitalize()
                           for verb in encounter.group("verbs").split(" or ")]
        elif MENTION_RE.search(sentence):
            raise ValueError(f"{PAGE} says of {name} which operations meet it in words this does not read: "
                             f"{sentence}")
        else:
            continue
        read.append(sentence)
    return operations, read


def quotas(page: str) -> list[dict]:
    """Each row of the page's table of quotas, as it stands, with the operations its section says meet it."""
    table = next((found.group(0) for found in TABLE_RE.finditer(page)
                  if [text(cell) for cell in re.findall(r"<th[^>]*>(.*?)</th>", found.group(0), re.S)] == COLUMNS),
                 None)
    if table is None:
        raise ValueError(f"{PAGE} has no table of quotas with the columns {COLUMNS}: its layout changed")
    found = []
    for row in ROW_RE.finditer(table):
        cells = [match.group("cell") for match in CELL_RE.finditer(row.group("row"))]
        if not cells:
            continue
        name, value, applies, adjustable = (text(cell) for cell in cells) if len(cells) == 4 else (None,) * 4
        anchor = ANCHOR_RE.search(cells[0]) if cells else None
        if name is None or anchor is None or not VALUE_RE.match(value) or adjustable not in ADJUSTABLE:
            raise ValueError(f"{PAGE} gives a row of its table of quotas as {[text(cell) for cell in cells]}: its "
                             f"layout changed")
        operations, read = operations_of(name, section_sentences(page, anchor.group("anchor")))
        found.append({"name": name, "value": int(value.replace(",", "")), "appliesTo": applies,
                      "adjustable": ADJUSTABLE[adjustable], "operations": operations, "sentences": read})
    if not any(entry["operations"] for entry in found):
        raise ValueError(f"{PAGE} says of no quota which operations meet it: its wording changed")
    return found


def build(page: str) -> dict:
    return {"_source": {"pages": [PAGE],
                        "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
                        "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
                        "note": "Every row of the KMS developer guide's table of resource quotas, copied as it stands, "
                                "with the operations its section says meet the quota and the sentences saying so."},
            "quotas": quotas(page)}


def stale(vendored: dict, page: str) -> bool:
    return vendored.get("quotas") != build(page)["quotas"]


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true")
    args = parser.parse_args(argv)
    try:
        page = fetch(PAGE)
        built = build(page)
    except (OSError, ValueError) as error:
        print(f"error: {error}", file=sys.stderr)
        return 2
    if args.verify:
        if stale(json.loads(OUTPUT.read_text(encoding="utf-8")), page):
            print(f"error: {OUTPUT} differs from the KMS developer guide", file=sys.stderr)
            return 1
    else:
        OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    return 0


if __name__ == "__main__":
    sys.exit(main())
