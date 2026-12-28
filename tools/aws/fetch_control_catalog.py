#!/usr/bin/env python3
"""Vendor the domains, objectives and common controls of AWS Control Catalog, as AWS answers them, into
src/main/resources/aws/control-catalog.json, which ControlCatalogOntology reads.

The catalog is AWS's own and the same for every account, and no page publishes it whole: the API reference and the
Control Tower guide give some names without their identifiers. AWS's evaluation suite records it from the service
itself, the domains and the objectives in one answer each and the common controls in one answer for each objective:

    {"operation": "ListDomains",
     "output": {"status": 200, "body": {"Domains": [{"Arn": "arn:aws:controlcatalog:::domain/...", "Name": ...}]}}}
    https://github.com/aws/aws-emulator-evaluation-suite/tree/main/wire/controlcatalog (CC0-1.0)

Every item is copied as it stands, its times as whole seconds. A recording that stops before the last page, an answer
that is not a success, an objective of a domain the domains do not hold, a common control of an objective the
objectives do not hold, or an objective whose common controls were not asked for is refused, so a partial recording is
not taken for the whole catalog.

Run from anywhere in the repo:
    python3 tools/aws/fetch_control_catalog.py           # rewrite the vendored file
    python3 tools/aws/fetch_control_catalog.py --verify  # online: the vendored file matches the recordings
"""
from __future__ import annotations

import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_eks_conditions import fetch_url

SUITE = "https://github.com/aws/aws-emulator-evaluation-suite/tree/main/wire/controlcatalog"
RAW = "https://raw.githubusercontent.com/aws/aws-emulator-evaluation-suite/main/wire/controlcatalog/"
# Each field of the vendored file: the recording it is copied from, the member of its answers and the type its ARNs name.
RECORDINGS = {
    "domains": (RAW + "list-domains.json", "Domains", "domain"),
    "objectives": (RAW + "list-objectives.json", "Objectives", "objective"),
    "commonControls": (RAW + "list-common-controls.json", "CommonControls", "common-control"),
}
SOURCES = tuple(url for url, _, _ in RECORDINGS.values())
FIELDS = tuple(RECORDINGS)
REPO_ROOT = Path(__file__).resolve().parents[2]
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
OUTPUT = REPO_ROOT / "src/main/resources/aws/control-catalog.json"
TIMES = ("CreateTime", "LastUpdateTime")


def copied(item: dict, url: str, kind: str) -> dict:
    """The item as it stands, its times as whole seconds."""
    if not re.fullmatch(rf"arn:aws:controlcatalog:::{kind}/[0-9a-z]+", item.get("Arn", "")):
        raise ValueError(f"{url} gives {item.get('Arn')!r}, which is not the ARN of a {kind}")
    times = {name: int(item[name]) for name in TIMES}
    if any(times[name] != item[name] for name in TIMES):
        raise ValueError(f"{url} gives {item['Arn']} a time that is not whole seconds")
    return {**item, **times}


def items(recording: str, field: str) -> list[dict]:
    """The items of every answer of the recording, by ARN."""
    url, member, kind = RECORDINGS[field]
    found: dict[str, dict] = {}
    for step in json.loads(recording)["steps"]:
        output = step["output"]
        if output["status"] != 200 or member not in output["body"]:
            raise ValueError(f"{url} records an answer without {member}")
        if output["body"].get("NextToken"):
            raise ValueError(f"{url} records an answer with more pages than it holds")
        for item in output["body"][member]:
            read = copied(item, url, kind)
            if found.setdefault(read["Arn"], read) != read:
                raise ValueError(f"{url} gives {read['Arn']} in two ways")
    if not found:
        raise ValueError(f"{url} records no {member}")
    return [found[arn] for arn in sorted(found)]


def asked_objectives(recording: str) -> set[str]:
    """The objectives the recording asks the common controls of, each answered with controls of its own."""
    url, member, _ = RECORDINGS["commonControls"]
    asked: set[str] = set()
    for step in json.loads(recording)["steps"]:
        objectives = {objective["Arn"] for objective in step["input"]["body"]["CommonControlFilter"]["Objectives"]}
        others = {item["Objective"]["Arn"] for item in step["output"]["body"][member]} - objectives
        if others:
            raise ValueError(f"{url} answers {sorted(objectives)} with the common controls of {sorted(others)}")
        asked |= objectives
    return asked


def references(field: str, found: list[dict], member: str, known: list[dict]) -> None:
    """Refuses an item naming, in `member`, one that is not among `known` under the same name."""
    names = {item["Arn"]: item["Name"] for item in known}
    for item in found:
        if names.get(item[member]["Arn"]) != item[member]["Name"]:
            raise ValueError(f"{RECORDINGS[field][0]} gives {item['Arn']} the {member} {item[member]}, which the "
                             f"catalog does not hold")


def build(fetch) -> dict:
    recordings = {field: fetch(url) for field, (url, _, _) in RECORDINGS.items()}
    read = {field: items(recording, field) for field, recording in recordings.items()}
    references("objectives", read["objectives"], "Domain", read["domains"])
    references("commonControls", read["commonControls"], "Domain", read["domains"])
    references("commonControls", read["commonControls"], "Objective", read["objectives"])
    unasked = {item["Arn"] for item in read["objectives"]} ^ asked_objectives(recordings["commonControls"])
    if unasked:
        raise ValueError(f"{RECORDINGS['commonControls'][0]} does not ask for the common controls of exactly the "
                         f"catalog's objectives: {sorted(unasked)}")
    return {
        "_source": {
            "pages": [SUITE],
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The answers AWS gives ListDomains, ListObjectives and ListCommonControls, as its evaluation "
                    "suite records them, sorted by ARN, with times in seconds.",
        },
        **read,
    }


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "the Control Catalog answers AWS's evaluation suite records", None,
                                lambda built: ", ".join(f"{len(built[field])} {field}" for field in FIELDS))


if __name__ == "__main__":
    sys.exit(main())
