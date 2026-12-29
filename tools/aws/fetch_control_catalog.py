#!/usr/bin/env python3
"""Vendor the domains, objectives, common controls, controls and control mappings of AWS Control Catalog into
src/main/resources/aws/control-catalog.json, which ControlCatalogOntology and ControlCatalogControls read.

The catalog is AWS's own and the same for every account, and no page publishes it whole: the API reference and the
Control Tower guide give some names without their identifiers. AWS's evaluation suite records it from the service
itself, the domains and the objectives in one answer each and the common controls in one answer for each objective:

    {"operation": "ListDomains",
     "output": {"status": 200, "body": {"Domains": [{"Arn": "arn:aws:controlcatalog:::domain/...", "Name": ...}]}}}
    https://github.com/aws/aws-emulator-evaluation-suite/tree/main/wire/controlcatalog (CC0-1.0)

The controls are those the suite records of ListControls, one answer for each AWS Config rule and Security Hub control,
with the Regions and parameters of those it asked GetControl for. The mappings are the suite's for the controls it asked
ListControlMappings about. For the other Security Hub controls, only what the Security Hub guide says is known: the
"Related requirements" of a control name the items of the CRI Profile v2.2 it maps to,

    ## [Cognito.3] Password policies for Cognito user pools should have strong configurations
    **Related requirements:** CRI Profile v2.2/PR.AA-01.01, CRI Profile v2.2/PR.PS-01.01
    https://docs.aws.amazon.com/securityhub/latest/userguide/cognito-controls.html

which are exactly those of the recorded mappings wherever there are both, and a difference is refused. The guide's other
requirements are not the ones Control Catalog answers, so they are not read.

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
CONTROLS = (RAW + "list-controls-aws-config-configrule.json", RAW + "list-controls-aws-securityhub-securitycontrol.json")
DETAILS = RAW + "get-control.json"
MAPPINGS = RAW + "list-control-mappings.json"
RECORDED = (*(url for url, _, _ in RECORDINGS.values()), *CONTROLS, DETAILS, MAPPINGS)
GUIDE = "https://docs.aws.amazon.com/securityhub/latest/userguide/"
CONTROLS_REFERENCE = GUIDE + "securityhub-controls-reference.md"
FIELDS = (*RECORDINGS, "controls", "controlMappings")
SECURITY_CONTROL = "AWS::SecurityHub::SecurityControl"
CRI_PROFILE = "CRI-Profile-v2.2"
# The Security Hub controls Control Catalog lists and the guide does not.
NOT_IN_GUIDE = {"ELBv2.1"}
CONTROL_LINK = re.compile(r"\]\(([a-z0-9-]+-controls\.md)#")
CONTROL_SECTION = re.compile(r"^## \\?\[(?P<id>[A-Za-z0-9]+\.[0-9]+)\\?\](?P<text>.*?)(?=^## |\Z)", re.M | re.S)
RELATED = re.compile(r"^\*\*Related requirements:\*\*(.*)$", re.M)
CRI_ITEM = re.compile(r"CRI Profile v2\.2/(\S+?)(?:,|\s*$)")
REPO_ROOT = Path(__file__).resolve().parents[2]
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
OUTPUT = REPO_ROOT / "src/main/resources/aws/control-catalog.json"
TIMES = ("CreateTime", "LastUpdateTime")


def whole_seconds(item: dict, url: str) -> dict:
    """The times of the item as whole seconds."""
    times = {name: int(item[name]) for name in TIMES if name in item}
    if any(times[name] != item[name] for name in times):
        raise ValueError(f"{url} gives {item['Arn']} a time that is not whole seconds")
    return times


def copied(item: dict, url: str, kind: str) -> dict:
    """The item as it stands, its times as whole seconds."""
    if not re.fullmatch(rf"arn:aws:controlcatalog:::{kind}/[0-9a-z]+", item.get("Arn", "")):
        raise ValueError(f"{url} gives {item.get('Arn')!r}, which is not the ARN of a {kind}")
    return {**item, **whole_seconds(item, url)}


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


def answers(recording: str, url: str) -> list[tuple[dict, dict]]:
    """The request and the answer of every step of the recording, each a success with nothing left to page.

    The recordings write the Region they were made in as a placeholder, and name it beside the request.
    """
    steps = [(step["input"]["body"], step["output"]) for step in json.loads(recording)["steps"]]
    if not steps or any(output["status"] != 200 or output["body"].get("NextToken") for _, output in steps):
        raise ValueError(f"{url} records no answer, a refusal or an answer with more pages than it holds")
    filled = [json.dumps(step["output"]["body"]).replace("{{region}}", step.get("region", "{{region}}"))
              for step in json.loads(recording)["steps"]]
    if any("{{" in body for body in filled):
        raise ValueError(f"{url} records a placeholder without its value")
    return [(asked, json.loads(body)) for (asked, _), body in zip(steps, filled)]


def controls(fetch) -> list[dict]:
    found: dict[str, dict] = {}
    listed = [(url, item) for url in CONTROLS for _, body in answers(fetch(url), url) for item in body["Controls"]]
    for url, item in [*listed, *((DETAILS, body) for _, body in answers(fetch(DETAILS), DETAILS))]:
        if not re.fullmatch(r"arn:aws:controlcatalog:::control/[0-9a-z]+", item["Arn"]):
            raise ValueError(f"the recordings give {item['Arn']}, which is not the ARN of a control")
        read = {**item, **whole_seconds(item, url)}
        known = found.setdefault(item["Arn"], read)
        if any(read[name] != value for name, value in known.items() if name in read):
            raise ValueError(f"the recordings give {item['Arn']} in two ways")
        found[item["Arn"]] = {**known, **read}
    return [found[arn] for arn in sorted(found)]


def recorded_mappings(recording: str) -> dict[str, list[dict]]:
    """The mappings of each control the recording asks about."""
    found = {}
    for asked, body in answers(recording, MAPPINGS):
        [arn] = asked["Filter"]["ControlArns"]
        if set(asked["Filter"]) != {"ControlArns"} or arn in found:
            raise ValueError(f"{MAPPINGS} asks for {arn} twice or by more than its ARN, so it may give a part")
        if any(mapping["ControlArn"] != arn for mapping in body["ControlMappings"]):
            raise ValueError(f"{MAPPINGS} answers {arn} with the mappings of another control")
        found[arn] = body["ControlMappings"]
    return found


def guide_pages(reference: str) -> list[str]:
    pages = sorted({GUIDE + page for page in CONTROL_LINK.findall(reference)})
    if not pages:
        raise ValueError(f"{CONTROLS_REFERENCE} links no page of controls: its layout changed")
    return pages


def cri_items(pages: list[str]) -> dict[str, list[str]]:
    """The CRI Profile items the guide relates each Security Hub control to."""
    found = {}
    for page in pages:
        for section in CONTROL_SECTION.finditer(page):
            related = RELATED.search(section["text"])
            read = CRI_ITEM.findall(related[1]) if related else []
            if len(read) != section["text"].count("CRI Profile v2.2/"):
                raise ValueError(f"the guide names CRI Profile items of {section['id']} that can't be read")
            found[section["id"]] = read
    if not any(found.values()):
        raise ValueError(f"{GUIDE} relates no control to the CRI Profile: its wording changed")
    return found


def framework(arn: str, item: str) -> dict:
    return {"ControlArn": arn, "MappingType": "FRAMEWORK", "Mapping": {"Framework": {"Name": CRI_PROFILE, "Item": item}}}


def mappings(known: list[dict], recorded: dict[str, list[dict]], related: dict[str, list[str]]) -> list[dict]:
    identifiers = {control["Implementation"]["Identifier"] for control in known
                   if control["Implementation"]["Type"] == SECURITY_CONTROL}
    if identifiers - set(related) - NOT_IN_GUIDE:
        raise ValueError(f"the guide has no section of {sorted(identifiers - set(related) - NOT_IN_GUIDE)}")
    found = []
    for control in known:
        arn, implementation = control["Arn"], control["Implementation"]
        items = related.get(implementation.get("Identifier"), []) if implementation["Type"] == SECURITY_CONTROL else []
        guide = [framework(arn, item) for item in items]
        if arn not in recorded:
            found += guide
            continue
        answered = {mapping["Mapping"]["Framework"]["Item"] for mapping in recorded[arn]
                    if mapping["Mapping"].get("Framework", {}).get("Name") == CRI_PROFILE}
        if implementation["Type"] == SECURITY_CONTROL and answered != set(items):
            raise ValueError(f"the guide relates {implementation['Identifier']} to {sorted(items)}, and Control Catalog "
                             f"answers {sorted(answered)}")
        found += recorded[arn]
    unknown = set(recorded) - {control["Arn"] for control in known}
    if unknown:
        raise ValueError(f"{MAPPINGS} maps controls the catalog does not hold: {sorted(unknown)}")
    return found


def references(field: str, found: list[dict], member: str, known: list[dict]) -> None:
    """Refuses an item naming, in `member`, one that is not among `known` under the same name."""
    names = {item["Arn"]: item["Name"] for item in known}
    for item in found:
        if names.get(item[member]["Arn"]) != item[member]["Name"]:
            raise ValueError(f"{RECORDINGS[field][0]} gives {item['Arn']} the {member} {item[member]}, which the "
                             f"catalog does not hold")


def sources(fetch) -> dict[str, str]:
    read = {url: fetch(url) for url in (*RECORDED, CONTROLS_REFERENCE)}
    return {**read, **{url: fetch(url) for url in guide_pages(read[CONTROLS_REFERENCE])}}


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
    known = controls(fetch)
    related = cri_items([fetch(url) for url in guide_pages(fetch(CONTROLS_REFERENCE))])
    return {
        "_source": {
            "pages": [SUITE, CONTROLS_REFERENCE],
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The answers AWS gives Control Catalog's operations, as its evaluation suite records them, sorted "
                    "by ARN, with times in seconds, and the CRI Profile items the Security Hub guide relates the other "
                    "Security Hub controls to.",
        },
        **read,
        "controls": known,
        "controlMappings": mappings(known, recorded_mappings(fetch(MAPPINGS)), related),
    }


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, sources, FIELDS, fetch, build,
                                "the recorded Control Catalog answers and the Security Hub guide", None,
                                lambda built: ", ".join(f"{len(built[field])} {field}" for field in FIELDS))


if __name__ == "__main__":
    sys.exit(main())
