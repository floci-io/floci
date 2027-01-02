#!/usr/bin/env python3
"""Vendor the records AWS's emulator of Amazon RDS stores, each structure of its store with the fields it holds and
what each field's documentation says, into tools/aws/sources/rds-emulator-records.json, a source of the
request-resources table (tools/aws/regen_iam_request_resources.py, `HELD_RECORD_SOURCES`).

botocore's records of RDS are what a Describe reports of a resource, and AWS holds more of one than that: a DB snapshot
holds the class and the database name of the instance it was taken from, which a restore of it takes ("Default: The
same DBInstanceClass as the original DB instance."), though DescribeDBSnapshots reports neither. AWS's emulator of RDS
stores them, documenting each:

    /// `DBInstanceClass` of the instance the snapshot was taken from, which is what a
    /// restore of this snapshot provisions when the request names no class of its own
    /// ("Default: The same DBInstanceClass as the original DB instance").
    pub db_instance_class: String,

    https://github.com/aws/aws-emulator/tree/main/services/service-com-amazonaws-rds-amazonrdsv19/src/state (CC0-1.0)

Every module of the store is read (`state.rs`, and each under `state/`, at any depth), never built or run: each struct
with named fields, in its module, with each field's name, its type and its documentation, as written.
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from collections.abc import Callable, Mapping
from datetime import datetime, timezone
from pathlib import Path

import guide_corpus
from fetch_cloudcontrol_handler_calls import TOKEN, blanked
from vendored_sources import fetch_url

CRATE = "services/service-com-amazonaws-rds-amazonrdsv19"
PAGE = f"https://github.com/aws/aws-emulator/tree/main/{CRATE}/src/state"
LISTING = f"https://api.github.com/repos/aws/aws-emulator/contents/{CRATE}/src/"
RAW = f"https://raw.githubusercontent.com/aws/aws-emulator/main/{CRATE}/src/"
# The store's root module, beside the directory holding the rest of it.
ROOT = "state.rs"
STORE = "state"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/rds-emulator-records.json"
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))

STRUCT_RE = re.compile(r"\bstruct\s+(?P<name>[A-Za-z_]\w*)\s*(?:<[^{;()]*>)?\s*(?:where[^{;]*)?\{")
FIELD_RE = re.compile(r"^(?:pub(?:\s*\([^)]*\))?\s+)?(?P<name>[a-z_]\w*)\s*:\s*(?P<type>.+)$", re.S)
ATTRIBUTE_RE = re.compile(r"#!?\[")
DOC_RE = re.compile(r"^\s*///(?!/) ?(?P<text>.*)$")


def listing_url(directory: str) -> str:
    return LISTING + directory


def modules(fetch: Callable[[str], str]) -> list[str]:
    """Each module of the store, its path under `src/`: the root module and every `.rs` file under its directory, at
    any depth, in order."""
    found = [ROOT]
    pending = [STORE]
    while pending:
        directory = pending.pop(0)
        entries = json.loads(fetch(listing_url(directory)))
        if not isinstance(entries, list) or not entries:
            raise ValueError(f"{listing_url(directory)} lists nothing: {str(entries)[:200]}")
        for entry in sorted(entries, key=lambda entry: entry["name"]):
            path = f"{directory}/{entry['name']}"
            if entry.get("type") == "dir":
                pending.append(path)
            elif entry.get("type") == "file" and entry["name"].endswith(".rs"):
                found.append(path)
    return sorted(found)


def fetch_all(fetch: Callable[[str], str] = fetch_url) -> dict[str, str]:
    """Each listing of the store's directories and each of its modules, by URL, as `stale` takes them."""
    pages: dict[str, str] = {}

    def kept(url: str) -> str:
        if url not in pages:
            pages[url] = fetch(url)
        return pages[url]

    for module in modules(kept):
        kept(RAW + module)
    return pages


def _closing(blank: str, start: int) -> int:
    """Where the brace opening at `start` of the blanked source closes."""
    depth = 0
    for at in range(start, len(blank)):
        depth += {"{": 1, "}": -1}.get(blank[at], 0)
        if depth == 0:
            return at
    raise ValueError("a struct's braces do not close")


def _pieces(source: str, blank: str) -> list[str]:
    """The text of a struct's body split at the commas no bracket holds, as blanked text tells them."""
    depth, start, found = 0, 0, []
    for at, character in enumerate(blank):
        if character in "([{<":
            depth += 1
        elif character in ")]}" or (character == ">" and blank[at - 1:at] != "-"):
            depth -= 1
        elif character == "," and depth == 0:
            found.append(source[start:at])
            start = at + 1
    found.append(source[start:])
    return found


def _without_attributes(code: str) -> str:
    """Code with each attribute (`#[serde(default)]`) taken out."""
    while (match := ATTRIBUTE_RE.search(code)) is not None:
        depth = 0
        for at in range(match.end() - 1, len(code)):
            depth += {"[": 1, "]": -1}.get(code[at], 0)
            if depth == 0:
                code = code[:match.start()] + code[at + 1:]
                break
        else:
            raise ValueError("an attribute's brackets do not close")
    return code


def structures(source: str) -> list[dict]:
    """Each struct with named fields `source` declares, in order, with each field's name, type and documentation."""
    blank = blanked(source)
    found = []
    for match in STRUCT_RE.finditer(blank):
        opening = match.end() - 1
        closing = _closing(blank, opening)
        fields = []
        for piece in _pieces(source[opening + 1:closing], blank[opening + 1:closing]):
            doc = [line["text"].rstrip() for line in map(DOC_RE.match, piece.splitlines()) if line]
            code = " ".join(_without_attributes(TOKEN.sub(
                lambda token: "" if token["comment"] else token[0], piece)).split())
            if not code:
                continue
            field = FIELD_RE.match(code)
            if field is None:
                raise ValueError(f"struct {match['name']} holds {code[:80]!r}, no named field")
            fields.append({"name": field["name"], "type": field["type"], **({"doc": " ".join(doc)} if doc else {})})
        if fields:
            found.append({"name": match["name"], "fields": fields})
    return found


def build(pages: Mapping[str, str]) -> dict:
    listed = modules(lambda url: pages[url])
    records = {module: structures(pages[RAW + module]) for module in listed}
    return {
        "_source": {
            "pages": [PAGE],
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each struct with named fields AWS's emulator of Amazon RDS declares in its store, by the module "
                    "declaring it, with each field's name, type and documentation as written (CC0-1.0).",
        },
        "modules": {module: found for module, found in records.items() if found},
    }


def stale(vendored: Mapping, pages: Mapping[str, str]) -> bool:
    """Whether the emulator's store now declares something other than the vendored file, its date aside: what the
    `--verify` of the generator reading it asks."""
    built = build(pages)
    return any(vendored.get(key) != value for key, value in built.items() if key != "_source")


def main(argv: list[str] | None = None, fetch: Callable[[str], str] = fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the emulator")
    args = parser.parse_args(argv)
    try:
        pages = fetch_all(fetch)
    except OSError as e:
        print(f"error: could not read AWS's emulator of Amazon RDS ({e})", file=sys.stderr)
        return 2
    if args.verify:
        if stale(json.loads(OUTPUT.read_text(encoding="utf-8")), pages):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what AWS's emulator of Amazon RDS stores: "
                  f"run tools/aws/fetch_rds_emulator_records.py, then make iam-request-resources-sync",
                  file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches AWS's emulator of Amazon RDS")
        return 0
    built = build(pages)
    OUTPUT.write_text(guide_corpus.dumps(built), encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({sum(map(len, built['modules'].values()))} structs in "
          f"{len(built['modules'])} modules)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
