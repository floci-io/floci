#!/usr/bin/env python3
"""Vendor MemoryDB's engine versions, default parameter groups and the parameters of each parameter group family into
src/main/resources/aws/memorydb-parameters.json, which MemoryDbParameters reads.

No API model gives any of it. Two sources do:

- AWS's evaluation suite records what MemoryDB answered (https://github.com/aws/aws-emulator-evaluation-suite, CC0-1.0):
  DescribeEngineVersions names each engine version with its patch version and family, DescribeParameterGroups the
  default groups, and DescribeParameters every parameter of a `memorydb_valkey7` group.
- The MemoryDB developer guide lists the parameters of `memorydb_redis6`, each with its type, permitted values and
  default. Its section "Valkey 7 and Redis OSS 7 parameter changes" covers both version 7 families, so `memorydb_redis7`
  has the recorded parameters of `memorydb_valkey7`.

A parameter's `MinimumEngineVersion` is the lowest patch version of its family, as the recording has it. A default
group for vector search has `search-enabled` set to `yes`, which its recorded description says. One whose family no
engine version names, `memorydb_redis7.search.preview`, has the parameters of the family its name starts with.

Run from anywhere in the repo:
    python3 tools/aws/fetch_memorydb_parameters.py           # rewrite the vendored file
    python3 tools/aws/fetch_memorydb_parameters.py --verify  # online: the vendored file matches the sources
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

from fetch_sqs_redrive_permissions import fetch_url

GUIDE = "https://docs.aws.amazon.com/memorydb/latest/devguide/parametergroups.redis.md"
WIRE = "https://raw.githubusercontent.com/aws/aws-emulator-evaluation-suite/main/wire/memorydb/"
RECORDINGS = {"DescribeEngineVersions": f"{WIRE}describe-engine-versions.json",
              "DescribeParameterGroups": f"{WIRE}describe-parameter-groups.json",
              "DescribeParameters": f"{WIRE}parameter-group-lifecycle.json"}
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "src/main/resources/aws/memorydb-parameters.json"
FACTS = ("engineVersions", "defaultGroups", "families")
GUIDE_FAMILY = "memorydb_redis6"
RECORDED_FAMILY = "memorydb_valkey7"
SAME_AS_RECORDED = "memorydb_redis7"
SEARCH = {"search-enabled": "yes"}
FAMILY_SECTION = re.compile(r"\*\*Parameter group family:\*\* (?P<family>\S+)\n(?P<table>.*?)(?=^## |\Z)", re.M | re.S)
HEADER = re.compile(r"\|\s*(Name|---)\s*\|")
ROW = re.compile(r"\| +(?P<name>[a-z][\w\\.-]*) +\| (?P<details>.*?) \| (?P<description>.*?) \| *$")
DETAIL = re.compile(r"^(?P<label>Type|Permitted values|Default): (?P<value>.*)$")
LINK = re.compile(r"\[([^\]]+)\]\([^)]*\)")


def some(found, url: str, what: str):
    """What was read of the source. Refused when it is nothing: its wording or layout changed."""
    if not found:
        raise ValueError(f"{url} gives no {what}: its wording changed")
    return found


def recorded(recording: str, operation: str, member: str) -> list[dict]:
    """The member of the first successful answer the recording holds of the operation."""
    for step in json.loads(recording)["steps"]:
        if step["operation"] == operation and step["output"]["status"] == 200:
            return some(step["output"]["body"].get(member), RECORDINGS[operation], member)
    raise ValueError(f"{RECORDINGS[operation]} records no answer of {operation}")


def plain(description: str) -> str:
    """The first line of a description, as text."""
    return LINK.sub(r"\1", description.split("<br />")[0]).replace("`", "").strip()


def guide_parameters(page: str, descriptions: dict[str, str]) -> list[dict]:
    sections = {match.group("family").replace("\\", ""): match.group("table")
                for match in FAMILY_SECTION.finditer(page)}
    parameters = []
    for line in some(sections.get(GUIDE_FAMILY), GUIDE, f"section on {GUIDE_FAMILY}").splitlines():
        if not line.startswith("|") or HEADER.match(line):
            continue
        row = ROW.match(line)
        if row is None:
            raise ValueError(f"{GUIDE} has a row of {GUIDE_FAMILY} that can't be read: {line}")
        name = row.group("name").replace("\\", "")
        details = {match.group("label"): match.group("value").replace("`", "").strip()
                   for match in map(DETAIL.match, row.group("details").split("<br />")) if match}
        if len(details) != 3:
            raise ValueError(f"{GUIDE} gives {name} no type, permitted values or default")
        parameter = {"Name": name, "Value": details["Default"],
                     "Description": descriptions.get(name) or plain(row.group("description")),
                     "DataType": details["Type"].lower(), "AllowedValues": details["Permitted values"]}
        parameters.append({key: value for key, value in parameter.items() if value != "NULL"})
    return some(parameters, GUIDE, f"parameter of {GUIDE_FAMILY}")


def lowest(versions: list[str]) -> str:
    return min(versions, key=lambda version: [int(part) for part in version.split(".")])


def build(pages: dict[str, str]) -> dict:
    versions = recorded(pages["DescribeEngineVersions"], "DescribeEngineVersions", "EngineVersions")
    groups = recorded(pages["DescribeParameterGroups"], "DescribeParameterGroups", "ParameterGroups")
    answered = [{key: parameter[key] for key in ("Name", "Value", "Description", "DataType", "AllowedValues")
                 if key in parameter}
                for parameter in recorded(pages["DescribeParameters"], "DescribeParameters", "Parameters")]
    by_family = {
        GUIDE_FAMILY: guide_parameters(pages["guide"], {entry["Name"]: entry["Description"] for entry in answered}),
        SAME_AS_RECORDED: answered,
        RECORDED_FAMILY: answered}
    patches: dict[str, list[str]] = {}
    for version in versions:
        patches.setdefault(version["ParameterGroupFamily"], []).append(version["EnginePatchVersion"])
    if set(patches) != set(by_family):
        raise ValueError(f"{RECORDINGS['DescribeEngineVersions']} names the families {sorted(patches)}, "
                         f"not {sorted(by_family)}")
    defaults = []
    for group in groups:
        family = group["Family"]
        base = max((known for known in by_family if family.startswith(known)), key=len, default=None)
        if base is None:
            raise ValueError(f"{RECORDINGS['DescribeParameterGroups']} names a group of an unknown family, {family}")
        defaults.append({"name": group["Name"], "family": family, "description": group["Description"],
                         "parametersOf": base, "values": SEARCH if ".search" in group["Name"] else {}})
    return {"engineVersions": versions,
            "defaultGroups": sorted(defaults, key=lambda group: group["name"]),
            "families": {family: {"minimumEngineVersion": lowest(patches[family]), "parameters": parameters}
                         for family, parameters in sorted(by_family.items())}}


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the sources")
    args = parser.parse_args(argv)
    try:
        built = build({name: fetch(url) for name, url in {"guide": GUIDE, **RECORDINGS}.items()})
    except (OSError, ValueError, KeyError) as error:
        print(f"error: {error}", file=sys.stderr)
        return 2
    if args.verify:
        vendored = json.loads(OUTPUT.read_text(encoding="utf-8"))
        if any(vendored.get(fact) != built[fact] for fact in FACTS):
            print(f"error: {OUTPUT} differs from the MemoryDB guide or AWS's recorded answers", file=sys.stderr)
            return 1
        return 0
    source = {"guide": GUIDE, "recordings": list(RECORDINGS.values()),
              "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
              "retrieved": datetime.now(timezone.utc).date().isoformat(),
              "note": "MemoryDB's engine versions, its default parameter groups and the parameters of each family."}
    OUTPUT.write_text(json.dumps({"_source": source, **built}, indent=2) + "\n", encoding="utf-8")
    return 0


if __name__ == "__main__":
    sys.exit(main())
