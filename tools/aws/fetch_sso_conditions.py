#!/usr/bin/env python3
"""Vendor what each IAM Identity Center condition key holds into tools/aws/sources/sso-condition-keys.json, a source of
the request resource table.

AWS's Service Reference lists `sso:PrimaryRegion` on an instance, an application, a permission set and a trusted token
issuer, and `sso:ApplicationAccount` on an application, without saying what of each the key holds. The Service
Authorization Reference's table of the keys IAM Identity Center defines says it:

    sso:ApplicationAccount  Filters access by the account which creates the application. This condition key is not
                            supported for customer managed SAML applications
    sso:PrimaryRegion       Filters access by the primary region of the IAM Identity Center instance

    https://docs.aws.amazon.com/service-authorization/latest/reference/list_iam-identity-center.html

botocore's IAM Identity Center model names a member as each key: an instance's `PrimaryRegion` ("The primary Region
where the IAM Identity Center instance was originally enabled"), an application's `ApplicationAccount`. This script
copies every row of the page's table of condition keys, as it stands, with the member botocore's model names as its
key, and, where the row names that member in its words and what the member is of ("the primary region of the IAM
Identity Center instance", the words of `PrimaryRegion`), those words (`holder`). regen_iam_request_resources.py reads
each key from the record of the resource the key is of: on the type the words name, of the resource itself, and on any
other type the key is listed on, of the resource of that type its ARN names. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_sso_conditions.py           # rewrite the vendored file from the page
    python3 tools/aws/fetch_sso_conditions.py --verify  # online: the file still says what the page and botocore do
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from collections.abc import Callable, Mapping
from datetime import datetime, timezone
from pathlib import Path

from fetch_eks_conditions import fetch_url, text
from regen_partitions import resolve_botocore_data
from regen_query_services import latest_model_dir, load_model

PAGE = "https://docs.aws.amazon.com/service-authorization/latest/reference/list_iam-identity-center.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/sso-condition-keys.json"

# The headings of the page's table of condition keys.
KEY_TABLE = ["Condition keys", "Description", "Type"]
KEY_RE = re.compile(r"^sso:[A-Za-z]+$")
# A row naming the member it filters on in its words, and what the member is of.
OF_RE = re.compile(r"^Filters access by the (?P<named>[a-z]+(?: [a-z]+)*) of the (?P<of>[A-Za-z]+(?: [A-Za-z]+)*)$")


def key_table_rows(page: str) -> list[tuple[str, str]]:
    """Each key of the page's table of condition keys with its description, as text; the IAM Identity Center keys alone,
    the global keys the table lists beside them aside."""
    for table in re.findall(r"<table[^>]*>(.*?)</table>", page, re.S):
        if [text(cell) for cell in re.findall(r"<th[^>]*>(.*?)</th>", table, re.S)] != KEY_TABLE:
            continue
        rows = []
        for row in re.findall(r"<tr>(.*?)</tr>", table, re.S):
            cells = [text(cell) for cell in re.findall(r"<td[^>]*>(.*?)</td>", row, re.S)]
            if len(cells) == len(KEY_TABLE) and KEY_RE.match(cells[0]):
                rows.append((cells[0], cells[1]))
        if rows:
            return rows
    raise ValueError(f"{PAGE} has no table of IAM Identity Center condition keys: its layout changed")


def model_members(model: Mapping) -> set[str]:
    """The name of each member of a structure of the model."""
    return {name for shape in model["shapes"].values() if shape.get("type") == "structure"
            for name in shape.get("members", {})}


def words(name: str) -> str:
    """A member's name in words, lowercased: `PrimaryRegion` is "primary region"."""
    return " ".join(re.findall(r"[A-Z]+(?![a-z])|[A-Z][a-z0-9]*|[a-z0-9]+", name)).lower()


def build(page: str, model: Mapping) -> dict:
    members = model_members(model)
    keys = []
    for key, row in key_table_rows(page):
        own = key.split(":", 1)[1]
        entry: dict = {"key": key}
        if own in members:
            entry["member"] = own
            found = OF_RE.match(row)
            if found is not None and found.group("named") == words(own):
                entry["holder"] = found.group("of")
        keys.append({**entry, "row": row})
    if not any("member" in entry for entry in keys):
        raise ValueError(f"botocore's IAM Identity Center model names no member as a key {PAGE} gives: its layout "
                         f"changed")
    return {
        "_source": {
            "page": PAGE,
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each row of the page's table of IAM Identity Center condition keys, copied as it stands, with the "
                    "member botocore's sso-admin model names as the key, and, where the row names that member in its "
                    "words and what it is of, those words.",
        },
        "keys": sorted(keys, key=lambda entry: entry["key"]),
    }


def sso_model() -> dict:
    data, _ = resolve_botocore_data(None)
    return load_model(latest_model_dir(data, "sso-admin"))


def fetch_all(fetch: Callable[[str], str] = fetch_url) -> tuple[str]:
    return (fetch(PAGE),)


def stale(vendored: Mapping, page: str) -> bool:
    """Whether the page and botocore now give something other than the vendored file, its date aside: what the
    `--verify` of the generator reading it asks."""
    return vendored.get("keys") != build(page, sso_model())["keys"]


def main(argv: list[str] | None = None, fetch: Callable[[str], str] = fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true",
                        help="online: the vendored file matches the page and botocore")
    args = parser.parse_args(argv)
    try:
        page, = fetch_all(fetch)
    except OSError as e:
        print(f"error: could not read the Service Authorization Reference ({e})", file=sys.stderr)
        return 2
    if args.verify:
        if stale(json.loads(OUTPUT.read_text(encoding="utf-8")), page):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the Service Authorization Reference "
                  f"and botocore do: run tools/aws/fetch_sso_conditions.py, then make iam-request-resources-sync",
                  file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the Service Authorization Reference and botocore")
        return 0
    built = build(page, sso_model())
    OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(built['keys'])} keys)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
