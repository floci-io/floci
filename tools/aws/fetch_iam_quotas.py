#!/usr/bin/env python3
"""Vendor IAM's quotas and character limits, as the IAM user guide and the AWS General Reference give them, into
src/main/resources/aws/iam-quotas.json, which IamQuotas reads.

Botocore and the Service Reference give no quota. The General Reference's page of IAM endpoints and quotas lists the
account's quotas in a table, with each one's default, whether it is adjustable and what it limits:

    Name                   Default                   Adjustable  Description
    Access keys per user   Each supported Region: 2  No          The maximum number of access keys that you can ...
    https://docs.aws.amazon.com/general/latest/gr/iam-service.html

and the user guide's page of IAM and AWS STS quotas gives the quotas that are raised on request, STS's request quotas
and IAM's character limits, each in a table, the size an entity's inline policies can reach together among them:

    You can add as many inline policies as you want to an IAM user, role, or group. But the total aggregate policy
    size (the sum size of all inline policies) per entity can't exceed the following limits:
        User policy size can't exceed 2,048 characters.
        Role policy size can't exceed 10,240 characters.
        Group policy size can't exceed 5,120 characters.
    IAM doesn't count white space when calculating the size of a policy against these limits.
    https://docs.aws.amazon.com/IAM/latest/UserGuide/reference_iam-quotas.html

Every row of the user guide's three tables and of the General Reference's table of quotas is copied as it stands, the
defaults of the latter as numbers; the General Reference's other table, of endpoints, holds no quota. From the
character limits, the sentences giving each entity's inline policy size are read into `inlinePolicySizes`, by the
entity they name, lower-cased, with the note saying whether white space counts. A sentence speaking of a policy size
or of white space in other words is refused, as is an item of the list of sizes that gives none, or a table missing
from its page, so a page reworded loses nothing unseen.

Run from anywhere in the repo:
    python3 tools/aws/fetch_iam_quotas.py           # rewrite the vendored file
    python3 tools/aws/fetch_iam_quotas.py --verify  # online: the vendored file matches the pages
"""
from __future__ import annotations

import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_eks_conditions import fetch_url
from fetch_glue_catalog_arns import tables
from fetch_iam_identifiers import sentences, text

GUIDE = "https://docs.aws.amazon.com/IAM/latest/UserGuide/reference_iam-quotas.html"
REFERENCE = "https://docs.aws.amazon.com/general/latest/gr/iam-service.html"
SOURCES = (GUIDE, REFERENCE)
REPO_ROOT = Path(__file__).resolve().parents[2]
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
OUTPUT = REPO_ROOT / "src/main/resources/aws/iam-quotas.json"
FIELDS = ("accountQuotas", "automaticIncreases", "stsRequestQuotas", "characterLimits", "inlinePolicySizes")
# Each table the two pages give, by the field it is copied into: its page, its header row and the name of each of its
# columns in the copy.
TABLES = {
    "accountQuotas": (REFERENCE, ["Name", "Default", "Adjustable", "Description"],
                      ["name", "default", "adjustable", "description"]),
    "automaticIncreases": (GUIDE, ["Resource", "Default quota", "Maximum quota"], ["resource", "default", "maximum"]),
    "stsRequestQuotas": (GUIDE, ["AWS STS operation", "Default request quota (per account, per Region)"],
                         ["operation", "quota"]),
    "characterLimits": (GUIDE, ["Description", "Limit"], ["description", "limit"]),
}
DEFAULT_RE = re.compile(r"^Each supported Region: (?P<value>\d{1,3}(?:,\d{3})*)$")
ADJUSTABLE = {"Yes": True, "No": False}
SIZE_RE = re.compile(r"^(?P<entity>[A-Z][a-z]+) policy size can['\u2019]t exceed (?P<size>\d{1,3}(?:,\d{3})*) "
                     r"characters\.$")
WHITE_SPACE_RE = re.compile(r"^IAM (?P<counts>doesn['\u2019]t count|counts) white space when calculating the size of a "
                            r"policy against these limits\.$")
SIZE_MENTION_RE = re.compile(r"\bpolicy size can\b")
WHITE_SPACE_MENTION = "white space"


def table(page: str, url: str, header: list[str]) -> list[list[str]]:
    """The rows of the one table of the page whose header row is `header`, as the markup of their cells; refused when
    the page has none, or more than one, or a row has another number of cells."""
    found = [rows[1:] for rows in tables(page) if rows and [text(cell) for cell in rows[0]] == header]
    if len(found) != 1:
        raise ValueError(f"{url} has {len(found)} tables with the columns {header}, not one: its layout changed")
    for row in found[0]:
        if len(row) != len(header):
            raise ValueError(f"{url} gives a row of its table with the columns {header} as "
                             f"{[text(cell) for cell in row]}: its layout changed")
    return found[0]


def account_quota(row: dict) -> dict:
    """A row of the General Reference's table, its default as a number and whether it is adjustable as a boolean."""
    default = DEFAULT_RE.match(row["default"])
    if default is None or row["adjustable"] not in ADJUSTABLE:
        raise ValueError(f"{REFERENCE} gives the quota {row['name']!r} a default of {row['default']!r} and "
                         f"{row['adjustable']!r} as adjustable: its layout changed")
    return {**row, "default": int(default.group("value").replace(",", "")),
            "adjustable": ADJUSTABLE[row["adjustable"]]}


def inline_policy_sizes(limits: list[list[str]]) -> dict:
    """The size the inline policies of each entity the character limits name can reach together, by the entity,
    lower-cased, with the sentences giving them and the note saying whether white space counts in a size."""
    read = []
    for cells in limits:
        said = sentences(cells[1])
        unread = [sentence for sentence in said if SIZE_MENTION_RE.search(sentence) and not SIZE_RE.match(sentence)]
        if unread:
            raise ValueError(f"{GUIDE} says of {text(cells[0])!r} {unread}, speaking of a policy size in words this "
                             f"does not read")
        sizes = {found.group("entity").lower(): int(found.group("size").replace(",", ""))
                 for found in map(SIZE_RE.match, said) if found}
        if not sizes:
            continue
        items = [text(item) for item in re.findall(r"<li[^>]*>(.*?)</li>", cells[1], re.S)]
        unlisted = [item for item in items if not SIZE_RE.match(item)]
        if unlisted or len(items) != len(sizes):
            raise ValueError(f"{GUIDE} lists the inline policy sizes of {text(cells[0])!r} as {items}, giving "
                             f"{len(sizes)} entities their own size and {unlisted} in words this does not read")
        notes = [found for found in map(WHITE_SPACE_RE.match, said) if found]
        spoken = [sentence for sentence in said
                  if WHITE_SPACE_MENTION in sentence and not WHITE_SPACE_RE.match(sentence)]
        if len(notes) != 1 or spoken:
            raise ValueError(f"{GUIDE} gives the inline policy sizes of {text(cells[0])!r} with {len(notes)} notes "
                             f"on white space it reads and {spoken} it does not: its wording changed")
        read.append({"limit": text(cells[0]), "sentences": [sentence for sentence in said if SIZE_RE.match(sentence)],
                     "sizes": sizes, "whiteSpace": {"sentence": notes[0].group(0),
                                                    "counted": notes[0].group("counts") == "counts"}})
    if len(read) != 1:
        raise ValueError(f"{GUIDE} gives the inline policy sizes in {len(read)} character limits, not one: its "
                         f"wording changed")
    return read[0]


def build(fetch) -> dict:
    pages = {url: fetch(url) for url in SOURCES}
    rows = {field: table(pages[url], url, header) for field, (url, header, _) in TABLES.items()}
    copied = {field: [dict(zip(TABLES[field][2], map(text, row))) for row in found] for field, found in rows.items()}
    copied["accountQuotas"] = [account_quota(row) for row in copied["accountQuotas"]]
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Every row of the General Reference's table of IAM quotas (`accountQuotas`), its default as a "
                    "number, and of the IAM user guide's tables of the quotas raised on request "
                    "(`automaticIncreases`), STS's request quotas (`stsRequestQuotas`) and IAM's character limits "
                    "(`characterLimits`), as they stand. `inlinePolicySizes` gives, by the entity the character "
                    "limits name, lower-cased, the size its inline policies can reach together, with the sentences "
                    "giving them and the note saying whether white space counts in a size.",
        },
        **copied,
        "inlinePolicySizes": inline_policy_sizes(rows["characterLimits"]),
    }


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(pages.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "the IAM user guide's and the General Reference's pages of IAM quotas", None,
                                lambda built: f"{len(built['accountQuotas'])} quotas, "
                                              f"{len(built['characterLimits'])} character limits")


if __name__ == "__main__":
    sys.exit(main())
