#!/usr/bin/env python3
"""Regenerate src/main/resources/aws/cloudcontrol-handler-requests.json, the request each Cloud Control API resource
handler makes to the service behind its resource, from four vendored sources:

- tools/aws/sources/cloudcontrol-handler-calls.json, the calls AWS's emulator says each handler makes, with the
  resource type's properties and primary identifier (tools/aws/fetch_cloudcontrol_handler_calls.py);
- src/main/resources/aws/cfn-handler-permissions.json, the permissions the type's schema lists for the handler;
- src/main/resources/aws/iam-request-resources.json, the members a request for the call names its resource by;
- src/main/resources/aws/request-condition-keys.json, the members a request for the call gives its condition keys by.

An operation is given where the handler makes one call, which every request of it takes, the schema lists that call for
the handler, and the resource type's properties give the members naming the resource. A handler making several calls
makes some of them only for some requests, so it is left out, and `leftOut` says why for each operation left out.

A member is given by the property of its own name, or else by the property named as the ARN variable the member fills
(`BucketName`, which S3's `Bucket` fills), letter case aside. A create reads every property. Any other operation has
the resource's identifier alone, so it reads the properties of the primary identifier; where that is one property and
the request names its resource by one member, the one gives the other (`SecretId`, by `Id`).

`conditions` are the other members of a create that condition keys read (`AlarmActions`, by `cloudwatch:AlarmActions`),
each a top-level member of the request's body given by the property of its own name. A key read from a header, from
inside a structure or from a member no property is named as is not given, since no source says what the handler sends.

    "<resource type>": {
      "client": "<the SDK client the handler relays a refusal of, where it relays one>",
      "identifier": ["<property>", ...],
      "operations": {"<create, read, update or delete>": {"call": "<service>:<Operation>",
                                                          "members": {"<request member>": "<property>"},
                                                          "conditions": {"<request member>": "<property>"},
                                                          "generated": ["<property>", ...]}}
    }

`generated` are the properties naming what a create makes that its schema does not require: one a request leaves out is
given a generated name.

`members` is empty for a call the Service Reference gives no resource type, which is checked on `*`. A listing names no
resource, and none of the sources says what its call is checked on, so it is not given.

Run from anywhere in the repo:
    python3 tools/aws/regen_cloudcontrol_handler_requests.py            # rewrite the table from the vendored sources
    python3 tools/aws/regen_cloudcontrol_handler_requests.py --check    # offline: the table is what they give
"""
from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
AWS = REPO_ROOT / "src/main/resources/aws"
OUTPUT = AWS / "cloudcontrol-handler-requests.json"
CALLS = REPO_ROOT / "tools/aws/sources/cloudcontrol-handler-calls.json"
PERMISSIONS = AWS / "cfn-handler-permissions.json"
REQUESTS = AWS / "iam-request-resources.json"
CONDITIONS = AWS / "request-condition-keys.json"
CREATE = "create"
OPERATIONS = (CREATE, "read", "update", "delete")


def named_by(resource: dict) -> dict[str, str]:
    """The request members a resource is named by, each with the ARN variable it fills, or itself for one naming the
    resource whole."""
    members = {member: variable for variable, member in resource.get("fill", {}).items()}
    for member in [*resource.get("find", []), *([resource["arn"]] if "arn" in resource else [])]:
        members.setdefault(member, member)
    return members


def given(members: dict[str, str], properties: list[str], single: bool) -> dict[str, str] | None:
    """The property giving each member, or None when one is given by none."""
    by_name = {name.lower(): name for name in properties}
    found = {}
    for member, variable in members.items():
        name = by_name.get(member.removesuffix("[]").lower()) or by_name.get(variable.lower())
        if name is None and single and len(members) == 1 and len(properties) == 1:
            name = properties[0]
        if name is None:
            return None
        found[member] = name
    return found


def conditions(keys: dict[str, list[str]], named: dict[str, str], properties: list[str]) -> dict[str, str]:
    """The property giving each member the condition keys read, besides those naming the resource."""
    by_name = {name.lower(): name for name in properties}
    members = {path.removesuffix(".*") for paths in keys.values() for path in paths}
    return {member: by_name[member.lower()] for member in sorted(members)
            if member.lower() in by_name and member not in named}


def request(operation: str, entry: dict, permissions: list[str], operations: dict) -> dict | str:
    """The request the handler makes, or why it is left out."""
    calls = entry["calls"][operation]
    if len(calls) > 1:
        return f"makes several calls: {', '.join(calls)}"
    call = calls[0]
    if call.lower() not in {permission.lower() for permission in permissions}:
        return f"makes {call}, which the resource schema does not list"
    if call not in operations:
        return f"makes {call}, which names no operation the request table reads"
    resources = operations[call]["resources"]
    if not resources and not operations[call]["types"]:
        return {"call": call, "members": {}}
    if operation == CREATE:
        # A create is checked on what it makes, not on another resource it names (a destination's target).
        resources = [resource for resource in resources if resource.get("made")] or resources
    named = [members for members in map(named_by, resources) if members]
    if not named:
        return f"makes {call}, which names its resource by no member the request table reads"
    properties = entry["properties"] if operation == CREATE else entry["identifier"]
    single = operation != CREATE and len(named) == 1
    read = [found for found in (given(members, properties, single) for members in named) if found is not None]
    if not read:
        return f"makes {call}, which names its resource by {' or '.join(', '.join(members) for members in named)}"
    return {"call": call, "members": {member: name for found in read for member, name in found.items()}}


def build(calls: dict, permissions: dict, requests: dict, condition_keys: dict) -> dict:
    types, left_out = {}, {f"provider {name}": "names its resource type by no constant" for name in calls["unread"]}
    for resource_type, entry in calls["types"].items():
        handlers = permissions["types"][resource_type]["handlers"]
        found = {}
        for operation in OPERATIONS:
            if operation not in entry["calls"]:
                continue
            made = request(operation, entry, handlers.get(operation, []), requests["operations"])
            if isinstance(made, str):
                left_out[f"{resource_type} {operation}"] = made
                continue
            read = conditions(condition_keys["members"].get(made["call"], {}), made["members"],
                              entry["properties"]) if operation == CREATE else {}
            optional = set(made["members"].values()) - set(entry["required"]) if operation == CREATE else set()
            found[operation] = {**made, **({"conditions": read} if read else {}),
                                **({"generated": sorted(optional)} if optional else {})}
        if found:
            types[resource_type] = {**({"client": entry["client"]} if "client" in entry else {}),
                                    "identifier": entry["identifier"], "operations": found}
    return {
        "_source": {
            "generator": "tools/aws/regen_cloudcontrol_handler_requests.py",
            "sources": [str(path.relative_to(REPO_ROOT)) for path in (CALLS, PERMISSIONS, REQUESTS, CONDITIONS)],
            "note": "make cloudcontrol-handler-requests-check checks the file against its sources, and "
                    "cloudcontrol-handler-requests-verify the calls against AWS.",
        },
        "types": types,
        "leftOut": dict(sorted(left_out.items())),
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--check", action="store_true", help="offline: the table is what the vendored sources give")
    parser.add_argument("--output", type=Path, default=OUTPUT, help=argparse.SUPPRESS)
    args = parser.parse_args(argv)
    sources = (CALLS, PERMISSIONS, REQUESTS, CONDITIONS)
    built = build(*(json.loads(path.read_text(encoding="utf-8")) for path in sources))
    text = json.dumps(built, indent=2) + "\n"
    if args.check:
        if not args.output.exists() or args.output.read_text(encoding="utf-8") != text:
            print(f"error: {args.output.name} is not what its vendored sources give: run "
                  f"'make cloudcontrol-handler-requests-sync' and commit the result", file=sys.stderr)
            return 1
        print(f"{args.output.name} is what its vendored sources give ({len(built['types'])} resource types)")
        return 0
    args.output.write_text(text, encoding="utf-8")
    print(f"wrote {args.output.name} ({len(built['types'])} resource types, {len(built['leftOut'])} left out)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
