#!/usr/bin/env python3
"""Regenerate src/main/resources/aws/bcm-data-exports-tables.json, the tables AWS Data Exports has with their
configurations and columns, from the "Data Exports table dictionary" of the Data Exports user guide and the sample
response of ListTables in the API reference.

The guide's table of contents lists a page per table under the dictionary, and the pages of the table's columns under
that one. A table's page names it:

    The SQL table name for CUR 2.0 is `COST_AND_USAGE_REPORT`.

and lists its configurations, or says it has none:

    | Configuration name | Description                                   | Valid values |
    | INCLUDE_RESOURCES  | ... adds the "line_item_resource_id" column   | TRUE, FALSE  |

    https://docs.aws.amazon.com/cur/latest/userguide/table-dictionary-cur2.html

Its columns are the rows of the "Column name" tables, on its own page or on the pages under it. A column that depends
on a configuration says so in its description, or the configuration names the column it adds:

    | Column name | Description                                                      | Data type            |
    | discount    | Table configuration: Removed by: INCLUDE MANUAL DISCOUNT COMPATIBILITY ... | map <string, double> |

The dashboard's page gives its columns no data type, so they have none here.

The pages give no default value. ListTables' sample response does, for the configurations of the tables it shows, and
words those tables and configurations as the API does, so what it gives comes first:

    https://docs.aws.amazon.com/aws-cost-management/latest/APIReference/API_DataExports_ListTables.html

A description longer than the 1,024 characters the API's model allows keeps the lines that fit. A page, table or row
worded otherwise is refused, so a reworded page fails rather than dropping a table or a column. Nothing in the output
is written by hand.

The pages are live rather than a pinned dependency, so `--check` is offline and reads the vendored file's shape, and
`--verify` reads the pages again.

Run from anywhere in the repo:
    python3 tools/aws/regen_bcm_data_exports_tables.py           # rewrite the vendored file (online)
    python3 tools/aws/regen_bcm_data_exports_tables.py --check   # offline: the vendored file is well formed
    python3 tools/aws/regen_bcm_data_exports_tables.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import argparse
import json
import re
import sys
import urllib.request
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "src/main/resources/aws/bcm-data-exports-tables.json"
GUIDE = "https://docs.aws.amazon.com/cur/latest/userguide/"
TOC_PAGE = GUIDE + "toc-contents.json"
DICTIONARY = "dataexports-table-dictionary.html"
SAMPLE_PAGE = "https://docs.aws.amazon.com/aws-cost-management/latest/APIReference/API_DataExports_ListTables.md"
FETCH_TIMEOUT_SECONDS = 60
FETCH_WORKERS = 8
MAX_DESCRIPTION = 1024

NAME_RE = re.compile(r"^The SQL table name for .+ is `(?P<name>[A-Z0-9_]+)`\.?$", re.M)
TITLE_RE = re.compile(r"^# (?P<title>.+)$", re.M)
NO_CONFIGURATIONS_RE = re.compile(r"^(?:There are no table configurations for .+|"
                                  r".+ does not have any modifiable table configurations)\.$", re.M)
CONFIGURATION_HEADER = ["Configuration name", "Description", "Valid values"]
COLUMN_HEADER = ["column name", "description"]
TYPE_HEADER = "data type"
VALUE_RE = re.compile(r"^[A-Z0-9_]+$")
COLUMN_NAME_RE = re.compile(r"^[A-Za-z0-9_]+$")
MARKER = "Table configuration:"
MARKER_RE = re.compile(r"^Table configuration: (?P<change>Added|Removed) by: (?P<name>[A-Z_ ]+)$")
ADDS_RE = re.compile(r"\badds the \"?(?P<column>[a-z0-9_]+)\"? column\b")
SAMPLE_RE = re.compile(r"^#+ Sample Response$.*?^```\n(?P<sample>.*?)^```$", re.M | re.S)
LINK_RE = re.compile(r"\[(?P<text>[^\]]*)\]\([^)]*\)")


def plain(cell: str) -> str:
    """A cell's Markdown as text: a line for each line break, links as their text, without marks or escapes."""
    text = LINK_RE.sub(lambda link: link.group("text"), re.sub(r"<br ?/?>", "\n", cell)).replace("**", "").replace("`", "")
    text = re.sub(r"\\(?=[^A-Za-z0-9\s])", "", text)
    lines = [re.sub(r"\s+", " ", line).strip() for line in text.split("\n")]
    return "\n".join(line for line in lines if line)


def described(text: str) -> str:
    """The text up to the last line the API's limit on a description leaves whole."""
    if len(text) <= MAX_DESCRIPTION:
        return text
    kept = text[:MAX_DESCRIPTION + 1].rpartition("\n")[0]
    if not kept:
        raise ValueError(f"the description \"{text[:60]}...\" has a first line over {MAX_DESCRIPTION} characters")
    return kept


def tables(page: str) -> list[tuple[list[str], list[list[str]]]]:
    """Each Markdown table of the page: its header and its rows' cells."""
    found: list[tuple[list[str], list[list[str]]]] = []
    inside = False
    for line in page.splitlines():
        if not line.startswith("|"):
            inside = False
            continue
        cells = [cell.strip() for cell in re.split(r"(?<!\\)\|", line.strip().strip("|"))]
        if not inside:
            found.append((cells, []))
            inside = True
        elif not all(re.fullmatch(r":?-+:?", cell) for cell in cells):
            found[-1][1].append(cells)
    for header, rows in found:
        if not rows or any(len(cells) != len(header) for cells in rows):
            raise ValueError(f"the table headed {' | '.join(header)} is empty or has a row of other cells than its header")
    return found


def table_pages(toc: str) -> list[tuple[str, list[str]]]:
    """Each page listed under the dictionary, with the pages under it, in the order of the table of contents."""
    def find(node) -> dict | None:
        for child in node.get("contents", []):
            hit = child if child.get("href") == DICTIONARY else find(child)
            if hit:
                return hit
        return None

    dictionary = find(json.loads(toc))
    if not dictionary or not dictionary.get("contents"):
        raise ValueError(f"{TOC_PAGE} lists no table under {DICTIONARY}: its layout changed")
    return [(entry["href"], [child["href"] for child in entry.get("contents", [])])
            for entry in dictionary["contents"]]


def read_configurations(page: str, name: str) -> list[dict]:
    found = [rows for header, rows in tables(page) if header == CONFIGURATION_HEADER]
    if len(found) != (0 if NO_CONFIGURATIONS_RE.search(page) else 1):
        raise ValueError(f"the page of {name} has {len(found)} tables of configurations: its layout changed")
    configurations = []
    for configuration, description, values in found[0] if found else []:
        listed = [value.strip() for value in plain(values).replace("\n", " ").split(",")]
        # A configuration taking free text describes it where the others list their values.
        configurations.append({"name": plain(configuration), "description": plain(description),
                               "validValues": listed if all(map(VALUE_RE.match, listed)) else []})
    return configurations


def read_columns(pages: list[str], name: str, configurations: list[dict]) -> list[dict]:
    known = {configuration["name"] for configuration in configurations}
    added = {found.group("column"): configuration["name"] for configuration in configurations
             for found in ADDS_RE.finditer(configuration["description"])}
    columns = []
    for page in pages:
        for header, rows in tables(page):
            headed = [cell.lower() for cell in header]
            if headed[:2] != COLUMN_HEADER:
                continue
            for cells in rows:
                # A column's name has no space, and the product columns page breaks one of its names with one.
                column = {"name": re.sub(r"\s", "", plain(cells[0]))}
                if TYPE_HEADER in headed:
                    column["type"] = plain(cells[headed.index(TYPE_HEADER)])
                first, _, rest = plain(cells[1]).partition("\n")
                if first.startswith(MARKER):
                    marker = MARKER_RE.match(first)
                    configuration = marker.group("name").strip().replace(" ", "_") if marker else None
                    if configuration not in known:
                        raise ValueError(f"{name}'s column {column['name']} depends on \"{first}\", which is not one of "
                                         f"its configurations")
                    column["addedBy" if marker.group("change") == "Added" else "removedBy"] = configuration
                    first, rest = rest, ""
                elif column["name"] in added:
                    column["addedBy"] = added[column["name"]]
                column["description"] = described("\n".join(filter(None, (first, rest))))
                if not COLUMN_NAME_RE.match(column["name"]) or not column["description"] or column.get("type") == "":
                    raise ValueError(f"{name} has a column without a name, a type or a description: {cells}")
                columns.append(column)
    names = [column["name"] for column in columns]
    if not names or len(set(names)) != len(names) or not set(added) <= set(names):
        raise ValueError(f"{name} has no columns, one twice, or lacks one a configuration adds: its layout changed")
    return columns


def read_sample(page: str) -> dict[str, dict]:
    """The tables of ListTables' sample response, by name."""
    found = SAMPLE_RE.search(page)
    if not found:
        raise ValueError(f"{SAMPLE_PAGE} has no sample response: its layout changed")
    return {table["TableName"]: table for table in json.loads(found.group("sample"))["Tables"]}


def with_sample(configurations: list[dict], sample: dict) -> list[dict]:
    """The configurations with what the sample gives of them, followed by those only the sample has."""
    given = {entry["Name"]: entry for entry in sample.get("TableProperties", []) if entry}
    names = [configuration["name"] for configuration in configurations]
    merged = []
    for configuration in configurations + [{"name": name} for name in given if name not in names]:
        entry = given.get(configuration["name"], {})
        if "description" not in configuration and ("ValidValues" not in entry or not entry.get("Description")):
            raise ValueError(f"the API reference gives {configuration['name']} without its values or description: "
                             f"its layout changed")
        values = configuration.get("validValues", entry.get("ValidValues"))
        if "ValidValues" in entry and sorted(values) != sorted(entry["ValidValues"]):
            raise ValueError(f"the guide and the API reference give {configuration['name']} other values")
        result = {"name": configuration["name"],
                  "description": described(entry.get("Description") or configuration["description"])}
        if "DefaultValue" in entry:
            if entry["DefaultValue"] not in values:
                raise ValueError(f"{configuration['name']} has a default it does not take: {entry['DefaultValue']}")
            result["defaultValue"] = entry["DefaultValue"]
        merged.append({**result, "validValues": values})
    return merged


def build(fetch) -> dict:
    with ThreadPoolExecutor(FETCH_WORKERS) as pool:
        sample_page = pool.submit(fetch, SAMPLE_PAGE)
        listed = table_pages(fetch(TOC_PAGE))
        hrefs = [href for table, under in listed for href in (table, *under)]
        pages = dict(zip(hrefs, pool.map(lambda href: fetch(GUIDE + href.removesuffix(".html") + ".md"), hrefs)))
        sample = read_sample(sample_page.result())
    found = []
    for table, under in listed:
        named = NAME_RE.findall(pages[table])
        if len(named) != 1:
            raise ValueError(f"{GUIDE}{table} names {len(named)} SQL tables, not one: its wording changed")
        configurations = read_configurations(pages[table], named[0])
        columns = read_columns([pages[table], *(pages[href] for href in under)], named[0], configurations)
        shown = sample.get(named[0], {})
        found.append({"name": named[0],
                      "description": shown.get("Description") or plain(TITLE_RE.search(pages[table]).group("title")),
                      "properties": with_sample(configurations, shown), "columns": columns})
    missing = set(sample) - {table["name"] for table in found}
    if missing or not found:
        raise ValueError(f"the dictionary has no page for {sorted(missing) or 'any table'}: its layout changed")
    return {"_source": {"pages": GUIDE + DICTIONARY, "sample": SAMPLE_PAGE,
                        "generator": "tools/aws/regen_bcm_data_exports_tables.py",
                        "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
                        "note": "Each table of AWS Data Exports with its configurations and columns, as the user guide "
                                "gives them, and the defaults and wording ListTables' sample response gives."},
            "tables": found}


def check(vendored: dict) -> list[str]:
    """What is wrong with the vendored file's shape, offline."""
    listed = vendored.get("tables")
    if not isinstance(listed, list) or not listed:
        return ["the file lists no table"]
    problems = []
    if len({table.get("name") for table in listed}) != len(listed):
        problems.append("the file lists two tables of one name")
    for table in listed:
        name = table.get("name")
        properties = {entry.get("name"): entry for entry in table.get("properties", [])}
        columns = table.get("columns")
        for kind in ("properties", "columns"):
            names = [entry.get("name") for entry in table.get(kind) or []]
            if len(set(names)) != len(names):
                problems.append(f"{name} has two {kind} of one name")
        if not name or not table.get("description") or not columns:
            problems.append(f"{name} is not a table with a description and columns")
            continue
        for entry in properties.values():
            if not entry.get("name") or not entry.get("description") \
                    or not isinstance(entry.get("validValues"), list) \
                    or entry.get("defaultValue", None) not in (None, *entry["validValues"]):
                problems.append(f"{name}'s {entry.get('name')} is not a configuration with its values and default")
        for column in columns:
            if not column.get("name") or not 0 < len(column.get("description", "")) <= MAX_DESCRIPTION \
                    or any(column[key] not in properties for key in ("addedBy", "removedBy") if key in column):
                problems.append(f"{name}'s {column.get('name')} is not a column with its description and configuration")
    return problems


def render(document: dict) -> str:
    """The file as JSON, a configuration or column to a line so a page change reads as the rows it changed."""
    def rows(key: str, entries: list[dict]) -> str:
        listed = ",\n".join(f"        {json.dumps(entry)}" for entry in entries)
        return f'      "{key}": [\n{listed}\n      ]' if entries else f'      "{key}": []'

    blocks = [f'    {{\n      "name": {json.dumps(table["name"])},\n'
              f'      "description": {json.dumps(table["description"])},\n'
              f'{rows("properties", table["properties"])},\n{rows("columns", table["columns"])}\n    }}'
              for table in document["tables"]]
    source = json.dumps(document["_source"], indent=2).replace("\n", "\n  ")
    return f'{{\n  "_source": {source},\n  "tables": [\n' + ",\n".join(blocks) + "\n  ]\n}\n"


def fetch_url(url: str) -> str:
    request = urllib.request.Request(url, headers={"User-Agent": "floci-tools"})
    with urllib.request.urlopen(request, timeout=FETCH_TIMEOUT_SECONDS) as response:
        return response.read().decode("utf-8")


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--check", action="store_true", help="offline: the vendored file is well formed")
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the pages")
    parser.add_argument("--output", type=Path, default=OUTPUT, help=argparse.SUPPRESS)
    args = parser.parse_args(argv)
    try:
        if args.check:
            vendored = json.loads(args.output.read_text(encoding="utf-8"))
            problems = check(vendored)
            for problem in problems:
                print(f"error: {problem}", file=sys.stderr)
            if not problems:
                print(f"{args.output.name}: {len(vendored['tables'])} tables are well formed")
            return 1 if problems else 0
        built = build(fetch)
        if args.verify:
            if json.loads(args.output.read_text(encoding="utf-8")).get("tables") != built["tables"]:
                print(f"error: {args.output.name} no longer says what the Data Exports user guide does: run "
                      f"make bcm-data-exports-tables-sync", file=sys.stderr)
                return 1
            print(f"{args.output.name} matches the Data Exports user guide")
            return 0
    except OSError as e:
        print(f"error: could not read a source ({e})", file=sys.stderr)
        return 2
    except ValueError as e:
        print(f"error: {e}", file=sys.stderr)
        return 1
    args.output.write_text(render(built), encoding="utf-8")
    print(f"wrote {args.output.name}: " + ", ".join(f"{table['name']} ({len(table['columns'])} columns)"
                                                    for table in built["tables"]))
    return 0


if __name__ == "__main__":
    sys.exit(main())
