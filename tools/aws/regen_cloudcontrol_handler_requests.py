#!/usr/bin/env python3
"""Regenerate src/main/resources/aws/cloudcontrol-handler-requests.json, the request each Cloud Control API resource
handler makes to the service behind its resource, from five vendored sources:

- tools/aws/sources/cloudcontrol-handler-calls.json, the calls AWS's emulator says each handler makes, with the
  resource type's properties and primary identifier (tools/aws/fetch_cloudcontrol_handler_calls.py);
- src/main/resources/aws/cfn-handler-permissions.json, the permissions the type's schema lists for the handler;
- src/main/resources/aws/iam-request-resources.json, the members a request for the call names its resource by;
- src/main/resources/aws/request-condition-keys.json, the members a request for the call gives its condition keys by;
- src/main/resources/aws/iam-tag-on-create.json, the members of each operation's request holding tags (`tags`) and
  those holding tag keys (`tagKeys`), read from botocore's model.

An operation is given for each handler the emulator gives calls for, where the handler makes one call, which every
request of it takes, the schema lists that call for the handler, and the resource type's properties give the members
naming the resource. A handler making several calls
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
      "account": {"client": "<the SDK client of the account it gives of a withheld call>", "status": <its status>},
      "identifier": ["<property>", ...],
      "operations": {"<create, read, update, delete or list>": {"call": "<service>:<Operation>",
                                                          "members": {"<request member>": "<property>"},
                                                          "conditions": {"<request member>": "<property>"},
                                                          "generated": ["<property>", ...]}},
      "tagging": {"<tag or untag>": {"call": "<service>:<Operation>", "members": {"<request member>": "<property>"},
                                     "arns": {"<request member>": {"type": "<resource type>",
                                                                   "fill": {"<ARN variable>": "<property>"}}}}}
    }

`generated` are the properties naming what a create makes that its schema does not require: one a request leaves out is
given a generated name.

`members` is empty for a call the Service Reference gives no resource type, which is checked on `*`: a listing's call
mostly. A listing's members are read as any other operation's but a create's, from the properties of the primary
identifier its request's resource model gives (`logGroupName`, by `LogGroupName`).

`tagging` is the call an update makes for the tags it adds or gives another value (`tag`) and the one for the tag keys
it no longer declares (`untag`), each with the members naming the resource, as for an update's own call. A member
holding the resource's whole ARN (`ResourceArn`) is given by the property the type's own calls other than its create
give that resource type's whole ARN by (`TopicArn`, which `sns:DeleteTopic`'s `TopicArn` holds); or else it is in
`arns`, the ARN of the one format of its types whose variables are filled by the properties of the primary identifier,
each by the property those calls fill it by or else by the property of its name (`TableName` of
`arn:${Partition}:dynamodb:${Region}:${Account}:table/${TableName}`). A side is the one tagging permission of the
schema whose operation is on that side of the tagging API actions table, as the authorized-actions generator reads a
side from what the request takes (`SIDE_OF` of `fetch_tagging_api_permissions.py`: tags, or else tag keys). A type
whose schema says its tags are not updated (`updatable` false) has none, and `leftOut` says why for a side left out.
`refusals` is how AWS's emulator words a refused handler call, as the handler calls source has it.

Run from anywhere in the repo:
    python3 tools/aws/regen_cloudcontrol_handler_requests.py            # rewrite the table from the vendored sources
    python3 tools/aws/regen_cloudcontrol_handler_requests.py --check    # offline: the table is what they give
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from pathlib import Path

from fetch_tagging_api_permissions import SIDE_OF
from regen_iam_request_resources import KNOWN_VARIABLES

REPO_ROOT = Path(__file__).resolve().parents[2]
AWS = REPO_ROOT / "src/main/resources/aws"
OUTPUT = AWS / "cloudcontrol-handler-requests.json"
CALLS = REPO_ROOT / "tools/aws/sources/cloudcontrol-handler-calls.json"
PERMISSIONS = AWS / "cfn-handler-permissions.json"
REQUESTS = AWS / "iam-request-resources.json"
CONDITIONS = AWS / "request-condition-keys.json"
TAGS = AWS / "iam-tag-on-create.json"
CREATE = "create"
VARIABLE = re.compile(r"\$\{(\w+)}")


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
    return made(entry["calls"][operation], operation == CREATE, entry, permissions, operations)


def made(calls: list[str], creates: bool, entry: dict, permissions: list[str], operations: dict) -> dict | str:
    """The request of a handler making `calls`, a create's or one acting on the resource the identifier names, or why
    it is left out."""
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
    if creates:
        # A create is checked on what it makes, not on another resource it names (a destination's target).
        resources = [resource for resource in resources if resource.get("made")] or resources
    named = [members for members in map(named_by, resources) if members]
    if not named:
        return f"makes {call}, which names its resource by no member the request table reads"
    properties = entry["properties"] if creates else entry["identifier"]
    single = not creates and len(named) == 1
    read = [found for found in (given(members, properties, single) for members in named) if found is not None]
    if not read:
        named_as = dict.fromkeys(', '.join(members) for members in named)
        return f"makes {call}, which names its resource by {' or '.join(named_as)}"
    return {"call": call, "members": {member: name for found in read for member, name in found.items()}}


def side(operation: dict) -> str | None:
    """The side of the tagging API actions table a write whose request takes what `operation` takes is on, as the
    authorized-actions generator reads it: tags, or else tag keys."""
    return next((side for kind, side in SIDE_OF.items() if kind in operation), None)


def held(found: dict, operations: dict) -> tuple[dict[str, set[str]], dict[str, dict[str, set[str]]]]:
    """What the type's own calls other than its create say its properties give each resource type they name: the
    properties giving its whole ARN, and those giving each variable of its ARN format, by the type."""
    whole: dict[str, set[str]] = {}
    filled: dict[str, dict[str, set[str]]] = {}
    for operation, given_request in found.items():
        if operation == CREATE:
            continue
        for resource in operations.get(given_request["call"], {}).get("resources", []):
            for type_ in resource.get("types", [resource.get("type")]):
                if resource.get("arn") in given_request["members"]:
                    whole.setdefault(type_, set()).add(given_request["members"][resource["arn"]])
                for variable, member in resource.get("fill", {}).items():
                    if member in given_request["members"]:
                        filled.setdefault(type_, {}).setdefault(variable, set()).add(given_request["members"][member])
    return whole, filled


def tagging_request(call: str, entry: dict, found: dict, listed: list[str], requests: dict) -> dict | str:
    """The request of an update's tagging call, or why it is left out. A member holding the resource's ARN is given by
    the property the type's own calls give that type's whole ARN by, or else is the ARN of the one format of its types
    whose variables are filled by the identifier's properties, each by the property those calls give it by or the one
    of its name; any other member is as for an update's own call."""
    operations = requests["operations"]
    resources = operations.get(call, {}).get("resources", [])
    arns = {resource["arn"]: resource.get("types", [resource.get("type")])
            for resource in resources if "arn" in resource}
    if not arns:
        return made([call], False, entry, listed, operations)
    if len(arns) != len(resources):
        return f"makes {call}, which names its resource by an ARN and by other members"
    namespace = call.split(":", 1)[0]
    by_name = {name.lower(): name for name in entry["identifier"]}
    whole, filled = held(found, operations)
    members, built = {}, {}
    for member, types in arns.items():
        fits = []
        for type_ in types:
            if len(whole.get(type_, ())) == 1:
                fits.append(("member", next(iter(whole[type_]))))
                continue
            format_ = requests["arnFormats"].get(namespace, {}).get(type_, "")
            variables = set(VARIABLE.findall(format_)) - KNOWN_VARIABLES
            fill = {}
            for variable in variables:
                given_by = filled.get(type_, {}).get(variable, set())
                if len(given_by) == 1:
                    fill[variable] = next(iter(given_by))
                elif variable.lower() in by_name:
                    fill[variable] = by_name[variable.lower()]
            if variables and len(fill) == len(variables) and set(fill.values()) == set(entry["identifier"]):
                fits.append(("arn", {"type": type_, "fill": dict(sorted(fill.items()))}))
        if len(fits) != 1:
            return (f"makes {call}, which names its resource by the ARN {member}, which neither the type's own calls "
                    f"nor one format of its types gives from {', '.join(entry['identifier'])} alone")
        kind, value = fits[0]
        (members if kind == "member" else built)[member] = value
    return {"call": call, "members": members, **({"arns": built} if built else {})}


def tagging(resource_type: str, entry: dict, operations: dict, schema: dict | None, requests: dict,
            tag_operations: dict, left_out: dict[str, str]) -> dict:
    """The call an update makes on each side of a change to the resource's tags; a side left out goes in `left_out`."""
    if schema is None:
        return {}
    if schema.get("updatable") is False:
        left_out[f"{resource_type} tagging"] = "its schema says its tags are not updated"
        return {}
    spelled = {name.lower(): name for name in tag_operations}
    listed = [spelled[permission.lower()] for permission in schema["permissions"] if permission.lower() in spelled]
    found = {}
    for name in SIDE_OF.values():
        calls = [call for call in listed if side(tag_operations[call]) == name]
        if len(calls) != 1:
            left_out[f"{resource_type} tagging {name}"] = (
                f"lists several tagging permissions of the {name} side: {', '.join(calls)}" if calls
                else f"lists no tagging permission of the {name} side")
            continue
        found_request = tagging_request(calls[0], entry, operations, listed, requests)
        if isinstance(found_request, str):
            left_out[f"{resource_type} tagging {name}"] = found_request
            continue
        found[name] = found_request
    return found


def build(calls: dict, permissions: dict, requests: dict, condition_keys: dict, tag_on_create: dict) -> dict:
    types, left_out = {}, {f"provider {name}": "names its resource type by no constant" for name in calls["unread"]}
    for resource_type, entry in calls["types"].items():
        handlers = permissions["types"][resource_type]["handlers"]
        found = {}
        for operation in entry["calls"]:
            given_request = request(operation, entry, handlers.get(operation, []), requests["operations"])
            if isinstance(given_request, str):
                left_out[f"{resource_type} {operation}"] = given_request
                continue
            read = conditions(condition_keys["members"].get(given_request["call"], {}), given_request["members"],
                              entry["properties"]) if operation == CREATE else {}
            optional = (set(given_request["members"].values()) - set(entry["required"]) if operation == CREATE
                        else set())
            found[operation] = {**given_request, **({"conditions": read} if read else {}),
                                **({"generated": sorted(optional)} if optional else {})}
        if found:
            tags = tagging(resource_type, entry, found, permissions["types"][resource_type].get("tagging"), requests,
                           tag_on_create["operations"], left_out)
            types[resource_type] = {**({"client": entry["client"]} if "client" in entry else {}),
                                    **({"account": entry["account"]} if "account" in entry else {}),
                                    "identifier": entry["identifier"], "operations": found,
                                    **({"tagging": tags} if tags else {})}
    return {
        "_source": {
            "generator": "tools/aws/regen_cloudcontrol_handler_requests.py",
            "sources": [str(path.relative_to(REPO_ROOT)) for path in (CALLS, PERMISSIONS, REQUESTS, CONDITIONS,
                                                                       TAGS)],
            "note": "make cloudcontrol-handler-requests-check checks the file against its sources, and "
                    "cloudcontrol-handler-requests-verify the calls against AWS.",
        },
        "types": types,
        "leftOut": dict(sorted(left_out.items())),
        "refusals": calls["refusals"],
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--check", action="store_true", help="offline: the table is what the vendored sources give")
    parser.add_argument("--output", type=Path, default=OUTPUT, help=argparse.SUPPRESS)
    args = parser.parse_args(argv)
    sources = (CALLS, PERMISSIONS, REQUESTS, CONDITIONS, TAGS)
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
