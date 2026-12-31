#!/usr/bin/env python3
"""Regenerate src/main/resources/aws/iot-policy-variables.json, the policy variables AWS IoT Core gives a connection
and where the connection carries each, from tools/aws/sources/iot-policy-variables.json and botocore's IoT model.

The vendored file (tools/aws/fetch_iot_policy_variables.py) gives each variable the developer guide defines, the fields
of the connection an authorizer is invoked with (its event's `protocolData`), the field the thing page names the thing
by, the operation the describing-things page reads a thing's attributes and type with, the operation IsAttached's
description names, and the event field the domain configuration page says the domain name is. Each variable is read:

- from the event field the vendored file gives it (`iot:DomainName`, `tls.serverName`);
- otherwise, for a basic variable, by name: from the one event field named as the variable is after its namespace,
  letter case aside (`iot:ClientId`, `mqtt.clientId`), or, with none, from the one member so named of an operation's
  output in botocore's IoT model (`aws:SourceIp`, GetThingConnectivityData's `sourceIp`);
- for a thing variable, from the operation its description names, as a relation that holds or not
  (`iot:Connection.Thing.IsAttached`, AttachThingPrincipal), or otherwise by name: from the one member of the
  describing-things operation's output named as the variable's last part is, letter case aside, a map's member giving
  one variable for each key in place of the part the page writes in brackets
  (`iot:Connection.Thing.Attributes[attributeName]`, DescribeThing's `attributes`).

The thing is the one the event field the thing page names holds the name of. A variable no rule reads, or reads in more
than one place, is refused, as is a vendored field or operation botocore or the event does not have.

Run from anywhere in the repo:
    python3 tools/aws/regen_iot_policy_variables.py           # rewrite the table
    python3 tools/aws/regen_iot_policy_variables.py --check   # offline: the table is what the inputs give, its
                                                              # _source aside
"""
from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

from regen_partitions import resolve_botocore_data
from regen_query_services import latest_model_dir, load_model

REPO_ROOT = Path(__file__).resolve().parents[2]
SOURCE = REPO_ROOT / "tools/aws/sources/iot-policy-variables.json"
OUTPUT = REPO_ROOT / "src/main/resources/aws/iot-policy-variables.json"
MODEL = "iot"


def leaf(variable: str) -> str:
    """A variable's name after its namespace, its last dotted part, without the part it writes in brackets."""
    return variable.split(":", 1)[1].split(".")[-1].split("[", 1)[0]


def event_field(fields: list[dict], name: str) -> str | None:
    """The one event field named as given, letter case aside; None when no field or several are."""
    named = [entry["field"] for entry in fields if entry["field"].split(".")[-1].lower() == name.lower()]
    return named[0] if len(named) == 1 else None


def output_members(model: dict, name: str) -> list[tuple[str, str]]:
    """Each operation whose output has a member named as given, letter case aside, with that member."""
    found = []
    for operation, spec in sorted(model["operations"].items()):
        output = spec.get("output", {}).get("shape")
        for member in model["shapes"].get(output, {}).get("members", {}) if output else ():
            if member.lower() == name.lower():
                found.append((operation, member))
    return found


def basic_variable(entry: dict, fields: list[dict], model: dict) -> dict:
    """Where the connection carries a basic variable."""
    known = {field["field"] for field in fields}
    if "field" in entry:
        if entry["field"] not in known:
            raise ValueError(f"{entry['variable']} is read from {entry['field']}, which the event does not give")
        return {"event": entry["field"]}
    field = event_field(fields, leaf(entry["variable"]))
    if field:
        return {"event": field}
    members = output_members(model, leaf(entry["variable"]))
    if len(members) != 1:
        raise ValueError(f"{entry['variable']} names no event field, and {len(members)} operation outputs of "
                         f"botocore's IoT model have a member of its name")
    return {"operation": members[0][0], "member": members[0][1]}


def thing_variable(entry: dict, registry: str, model: dict) -> dict:
    """Where a thing variable's value is read from: the relation its description names, or the thing's record."""
    if "operation" in entry:
        if entry["operation"] not in model["operations"]:
            raise ValueError(f"{entry['variable']} names {entry['operation']}, which botocore's IoT model lacks")
        return {"operation": entry["operation"]}
    output = model["shapes"][model["operations"][registry]["output"]["shape"]]
    named = [member for member in output["members"] if member.lower() == leaf(entry["variable"]).lower()]
    if len(named) != 1:
        raise ValueError(f"{entry['variable']} names no one member of {registry}'s output")
    read = {"operation": registry, "member": named[0]}
    if "replaceable" in entry:
        if model["shapes"][output["members"][named[0]]["shape"]].get("type") != "map":
            raise ValueError(f"{entry['variable']} names a part of {registry}'s {named[0]}, which is not a map")
        read["replaceable"] = entry["replaceable"]
    return read


def build(source: dict, model: dict, provenance: str) -> dict:
    fields = source["event"]
    registry = source["registry"]["operation"]
    if registry not in model["operations"]:
        raise ValueError(f"the describing-things page names {registry}, which botocore's IoT model lacks")
    thing = event_field(fields, source["thingName"]["field"])
    if thing is None:
        raise ValueError(f"the thing page names the thing by {source['thingName']['field']}, which no one event "
                         f"field is")
    variables = {entry["variable"]: basic_variable(entry, fields, model) for entry in source["basic"]}
    variables.update({entry["variable"]: thing_variable(entry, registry, model) for entry in source["thing"]})
    return {
        "_source": {
            "generator": "tools/aws/regen_iot_policy_variables.py",
            "source": "tools/aws/sources/iot-policy-variables.json",
            "botocore": provenance,
            "note": "Each policy variable AWS IoT Core gives a connection, read from a field of the custom "
                    "authorizer's event protocolData (event), a member of an operation's output (operation and "
                    "member, a map's for each key in place of replaceable), or whether an operation's relation holds "
                    "(operation alone). The thing is the one named by the event field under thing.",
        },
        "thing": {"event": thing},
        "variables": variables,
    }


def render(document: dict) -> str:
    return json.dumps(document, indent=2) + "\n"


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--check", action="store_true", help="offline: the table is what its inputs give")
    parser.add_argument("--botocore-data", type=Path, help="botocore data directory")
    args = parser.parse_args(argv)
    data, provenance = resolve_botocore_data(args.botocore_data)
    model = load_model(latest_model_dir(data, MODEL))
    try:
        document = build(json.loads(SOURCE.read_text(encoding="utf-8")), model, provenance)
    except (ValueError, KeyError) as e:
        print(f"error: {e}", file=sys.stderr)
        return 1
    if args.check:
        written = json.loads(OUTPUT.read_text(encoding="utf-8"))
        if {key: value for key, value in written.items() if key != "_source"} != \
                {key: value for key, value in document.items() if key != "_source"}:
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} is not what its inputs give: run "
                  f"make iot-policy-variables-sync", file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches its inputs")
        return 0
    OUTPUT.write_text(render(document), encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(document['variables'])} variables)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
