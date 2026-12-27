#!/usr/bin/env python3
"""Vendor the authorization check Amazon MWAA makes for a user signed in to Apache Airflow with IAM Identity Center into
tools/aws/sources/mwaa-airflow-access.json, a source of the request condition key table.

AWS's Service Reference gives airflow:AccessAirflowResource its resource, the environment, and its condition keys. The
MWAA user guide's page on IAM Identity Center says what each of them holds, in the table "Supported condition keys for
airflow:AccessAirflowResource":

    airflow:ResourceType  String  The type of Apache Airflow resource. Supported values: DAG, Connection, ...

    https://docs.aws.amazon.com/mwaa/latest/userguide/identity-center-integration.html

botocore does not model the operation that carries them, CheckAuthorization, which Amazon MWAA's web server calls. The
guide's page on CloudTrail shows a record of it, whose requestParameters are the resource and the action checked, and
one of a refused check, whose message names the action it is authorized as:

    "requestParameters": {"Name": "my-env", "ResourceType": "DAG", "ResourceAction": "GET", ...}

    https://docs.aws.amazon.com/mwaa/latest/userguide/monitoring-cloudtrail.html

This script copies each row of the table with the values it supports; the operation, the action and the members of its
request, with whether each is a list, from the records; and the members the guide says appear "only when the check
includes them". Nothing in the output is written by hand; regen_request_condition_keys.py reads each key from the
member named as the key is.

Run from anywhere in the repo:
    python3 tools/aws/fetch_mwaa_airflow_access.py           # rewrite the vendored file from the guide
    python3 tools/aws/fetch_mwaa_airflow_access.py --verify  # online: the file still says what the guide does
"""
from __future__ import annotations

import argparse
import html
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

from fetch_eks_conditions import fetch_url

PAGE = "https://docs.aws.amazon.com/mwaa/latest/userguide/identity-center-integration.html"
RECORDS_PAGE = "https://docs.aws.amazon.com/mwaa/latest/userguide/monitoring-cloudtrail.html"
PAGES = (PAGE, RECORDS_PAGE)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/mwaa-airflow-access.json"

TABLE_RE = re.compile(r"<caption>(?P<caption>Supported condition keys for .*?)</caption>(?P<rows>.*?)</table>", re.S)
CAPTION_RE = re.compile(r"^Supported condition keys for (?P<action>airflow:[A-Za-z]+)$")
CODE_RE = re.compile(r"<code\b[^>]*>(.*?)</code>", re.S)
EXAMPLE_RE = re.compile(r"<pre\b[^>]*>(?P<example>.*?)</pre>", re.S)
REFUSED_RE = re.compile(r" is not authorized to perform: (?P<action>airflow:[A-Za-z]+) on resource: ")
OPTIONAL_RE = re.compile(r"Optional elements, such as (?P<members>.*?), appear only when the check includes them\.",
                         re.S)


def text(fragment: str) -> str:
    """A fragment of a page as text, spaces collapsed."""
    return re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", "", fragment))).strip()


def condition_keys(page: str) -> tuple[str, list[dict]]:
    """The action the guide's table of condition keys is of, and each of its rows: the key, its type, what the guide
    says of it, and the values it supports, where the row lists them."""
    tables = list(TABLE_RE.finditer(page))
    caption = CAPTION_RE.match(text(tables[0].group("caption"))) if len(tables) == 1 else None
    if caption is None:
        raise ValueError(f"{PAGE} has {len(tables)} tables of the condition keys an action supports: its "
                         f"layout changed")
    keys = []
    for row in re.findall(r"<tr>(.*?)</tr>", tables[0].group("rows"), re.S):
        cells = re.findall(r"<td\b[^>]*>(.*?)</td>", row, re.S)
        if not cells:
            continue
        if len(cells) != 3:
            raise ValueError(f"{PAGE} gives a condition key {len(cells)} cells: its layout changed")
        said = re.split(r"Supported values[^:<]*:", cells[2])
        values = [text(value) for value in CODE_RE.findall(said[1].split("</code>.")[0] + "</code>")] \
            if len(said) == 2 else []
        keys.append({"key": text(cells[0]), "type": text(cells[1]), "row": text(cells[2]),
                     **({"values": values} if values else {})})
    if not any("values" in key for key in keys):
        raise ValueError(f"{PAGE} gives no condition key the values it supports: its layout changed")
    return caption.group("action"), keys


def cloudtrail_records(page: str) -> list[dict]:
    """The guide's examples that are a CloudTrail record, in order; a filter pattern or a command is none."""
    records = []
    for found in EXAMPLE_RE.finditer(page):
        example = text(found.group("example"))
        try:
            record = json.loads(example[example.index("{"):])
        except ValueError:
            continue
        if isinstance(record, dict) and "eventName" in record:
            records.append(record)
    return records


def check(page: str) -> dict:
    """The operation of the guide's records of a check: its name, the action a refused one names, and the members of
    its request, with those that are a list and those a check may leave out."""
    records = cloudtrail_records(page)
    refused = [(record["eventName"], REFUSED_RE.search(record["responseElements"]["message"])) for record in records
               if "errorCode" in record and "message" in (record.get("responseElements") or {})]
    named = {(operation, found.group("action")) for operation, found in refused if found}
    if len(named) != 1:
        raise ValueError(f"{RECORDS_PAGE} shows {len(named)} operations refused an action: its layout changed")
    operation, action = named.pop()
    members, lists = [], []
    for record in records:
        if record.get("eventName") == operation:
            for member, value in record["requestParameters"].items():
                if member not in members:
                    members.append(member)
                if isinstance(value, list) and member not in lists:
                    lists.append(member)
    optional = OPTIONAL_RE.search(page)
    if optional is None:
        raise ValueError(f"{RECORDS_PAGE} no longer says what a check may leave out: its layout changed")
    left_out = [text(member) for member in CODE_RE.findall(optional.group("members"))]
    return {"operation": operation, "action": action,
            "parameters": members + [member for member in left_out if member not in members],
            "lists": lists, "optional": left_out}


def build(page: str, records: str) -> dict:
    action, keys = condition_keys(page)
    checked = check(records)
    if checked["action"] != action:
        raise ValueError(f"{PAGE} gives the condition keys of {action}, and {RECORDS_PAGE} checks {checked['action']}")
    unnamed = [key["key"] for key in keys if key["key"].split(":", 1)[1] not in checked["parameters"]]
    if unnamed:
        raise ValueError(f"{RECORDS_PAGE} gives no member for {', '.join(unnamed)}: its layout changed")
    return {
        "_source": {
            "page": PAGE,
            "records": RECORDS_PAGE,
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The operation the MWAA user guide's CloudTrail records show for an authorization check, the action "
                    "it is authorized as and the members of its request; and each condition key the guide's page on IAM "
                    "Identity Center gives the action, with its values, copied as it stands.",
        },
        **checked,
        "keys": keys,
    }


def stale(vendored: dict, page: str, records: str) -> bool:
    """Whether the guide now gives something other than the vendored file, its date aside."""
    built = build(page, records)
    return any(vendored.get(field) != value for field, value in built.items() if field != "_source")


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the guide")
    args = parser.parse_args(argv)
    try:
        pages = [fetch(url) for url in PAGES]
    except OSError as e:
        print(f"error: could not read the MWAA user guide ({e})", file=sys.stderr)
        return 2
    if args.verify:
        if stale(json.loads(OUTPUT.read_text(encoding="utf-8")), *pages):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the MWAA user guide does: run "
                  f"tools/aws/fetch_mwaa_airflow_access.py and then make request-condition-keys-sync", file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the MWAA user guide")
        return 0
    built = build(*pages)
    OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(built['keys'])} keys, {len(built['parameters'])} members)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
