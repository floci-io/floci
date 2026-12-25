#!/usr/bin/env python3
"""Generate DynamoDB IAM condition action, resource type and request-member tables.

AWS Service Reference supplies every action's condition keys and resource types. Pinned
botocore supplies request paths; semantic condition keys (Attributes, FullTableScan) are
derived from the corresponding request members rather than a member named after the key.
A key AWS's emulator of DynamoDB gives from one member of an operation's request, for the
action the operation is authorized as, is read from that member (`requestValues`), the
member's value, or the default the emulator gives it where the request names none
(tools/aws/fetch_dynamodb_request_keys.py vendors which: `dynamodb:ReturnValues` from
PutItem's, UpdateItem's and DeleteItem's `ReturnValues`, `NONE` where it is left out, and
`dynamodb:ReturnConsumedCapacity` from each item operation's `ReturnConsumedCapacity`), for
a key the Service Reference gives that action. A member the emulator passes for an action
of another name (a transaction's item) is not read here.
The selection a read asks for (`select`) is read the same way, from how the emulator's
request keys choose it: for each operation, in order, the members it is chosen by and the
value each gives once given (none: the member's own value), the last the value of a read
giving none of them; a key-addressed read by its projection, and a Query or Scan by the
Select it states, its projection and whether it reads an index.
The partitions a call addresses (`leadingKeys`) are read as the emulator's authorization
addresses them, for each action the Service Reference gives the key: the partition attribute
of the maps of attribute values a request reads (`Key`, `Item`, a batch's keys and items),
each path read from the part of the request naming its table, so a transaction's item is read
as the request of its action; the partition equality of a Query's key condition; the item an
INSERT statement stores, or the partition a statement's filter pins; or nothing, a walk.
--check re-derives members offline; --verify compares the complete action/key and
action/resource type mappings with AWS, including newly added keys, and the vendored
emulator reading with the emulator. --source permits a saved reference document.
"""
from __future__ import annotations

import argparse
import json
import sys
import urllib.request
from pathlib import Path

import fetch_dynamodb_request_keys
from regen_partitions import resolve_botocore_data
from regen_query_services import latest_model_dir, load_model

OUTPUT = Path(__file__).resolve().parents[2] / "src/main/resources/aws/dynamodb-condition-keys.json"
URL = "https://servicereference.us-east-1.amazonaws.com/v1/dynamodb/dynamodb.json"
REQUEST_KEYS = fetch_dynamodb_request_keys.OUTPUT
# These keys describe values derived from request structures, not scalar members.
DERIVED = {
    "Attributes": {"Key", "Keys", "Item", "AttributesToGet", "ProjectionExpression",
                   "ExpressionAttributeNames", "KeyConditions", "QueryFilter", "ScanFilter",
                   "AttributeUpdates", "Expected", "KeyConditionExpression", "FilterExpression",
                   "ConditionExpression", "UpdateExpression", "Statement"},
    "FullTableScan": {"Statement"},
}


def action_keys(reference):
    resources = {r["Name"]: r.get("ConditionKeys", []) for r in reference["Resources"]}
    return {"dynamodb:" + a["Name"]: sorted(set(a.get("ActionConditionKeys", [])) |
            {k for r in a.get("Resources", [])
             for k in r.get("ConditionKeys", resources.get(r["Name"], []))})
            for a in sorted(reference["Actions"], key=lambda a: a["Name"])}


def resource_types(reference):
    return {"dynamodb:" + a["Name"]: sorted({r["Name"] for r in a.get("Resources", [])})
            for a in sorted(reference["Actions"], key=lambda a: a["Name"])}


def member_paths(model, shape, names, prefix="", seen=frozenset()):
    if shape in seen:
        return []
    seen = seen | {shape}
    spec = model["shapes"][shape]
    result = []
    for name, member in sorted(spec.get("members", {}).items()):
        path = prefix + name
        if name in names:
            result.append(path)
        result.extend(member_paths(model, member["shape"], names, path + ".", seen))
    for field in ("member", "value"):
        if field in spec:
            result.extend(member_paths(model, spec[field]["shape"], names, prefix + "*.", seen))
    return sorted(set(result))


def request_members(model, keys):
    result = {}
    for operation, spec in sorted(model["operations"].items()):
        if "input" not in spec:
            continue
        result[operation] = {key: member_paths(model, spec["input"]["shape"],
                             DERIVED.get(key.split(":", 1)[1], {key.split(":", 1)[1]}))
                             for key in sorted({k for values in keys.values() for k in values
                                                if k.startswith("dynamodb:")})}
    return result


def request_values(model, keys, source):
    """Each key of each operation the vendored emulator reading gives from a member of its request for the action
    named as the operation: the member, and the default the key takes where the request names none."""
    values = {}
    for handler in source["handlers"]:
        operation = handler["operation"]
        members = model["shapes"][model["operations"][operation]["input"]["shape"]]["members"]
        for call in handler["calls"]:
            if call.get("action") != f"dynamodb:{operation}" or "member" not in call:
                continue
            method = source["methods"][call["method"]]
            if method["key"] not in keys.get(call["action"], []):
                continue
            if call["member"] not in members:
                raise ValueError(f"{operation}'s request has no member {call['member']}, which the emulator passes "
                                 f"for {method['key']}")
            if method["key"] in values.get(operation, {}):
                raise ValueError(f"the emulator passes {operation} two values for {method['key']}")
            entry = {"member": call["member"]}
            if "default" in method:
                entry["default"] = method["default"]
            values.setdefault(operation, {})[method["key"]] = entry
    return {operation: dict(sorted(entries.items())) for operation, entries in sorted(values.items())}


def select_rules(model, keys, source):
    """For each operation the vendored emulator reading builds the selection of for the action named as the operation,
    for the key the Service Reference gives that action: in order, the member paths it is chosen by and the value each
    gives once given, none for a member giving its own value, the last the value of a read giving none of them."""
    selection = source["selections"]
    rules = {}
    for handler in source["handlers"]:
        operation = handler["operation"]
        shape = model["operations"][operation]["input"]["shape"]
        for each in handler.get("selections", []):
            if each["action"] != f"dynamodb:{operation}" or selection["key"] not in keys.get(each["action"], []):
                continue

            def paths(parameter):
                return sorted({path for name in each["members"][parameter]
                               for path in member_paths(model, shape, {name})})

            constructor = selection["constructors"][each["constructor"]]
            if "variants" in constructor:
                resolution = selection["resolution"]
                found = [{"members": paths(resolution["stated"])}]
                found += [{"members": paths(rule["when"]), "value": constructor["variants"][rule["variant"]]}
                          if "when" in rule else {"value": constructor["variants"][rule["variant"]]}
                          for rule in resolution["unstated"]]
            else:
                found = [{"members": paths(constructor["parameter"]), "value": constructor["given"]},
                         {"value": constructor["otherwise"]}]
            if any("members" in rule and not rule["members"] for rule in found):
                raise ValueError(f"{operation}'s request has no member the emulator chooses its selection by")
            if rules.get(operation, found) != found:
                raise ValueError(f"the emulator chooses {operation}'s selection two ways")
            rules[operation] = found
    return {"key": selection["key"], "operations": dict(sorted(rules.items()))}


def part_of(model, shape, path):
    """`path`, steps from `shape`, from the deepest shape along it naming its table by a `TableName` member: the part of
    a request read on its own (a transaction's item, authorized for its own action) names its table as a whole request
    does, so a path is read from the same place in both."""
    steps, current, cut = path.split("."), shape, 0
    for index, step in enumerate(steps):
        spec = model["shapes"][current]
        if "TableName" in spec.get("members", {}):
            cut = index
        current = (spec["members"][step] if step != "*" else spec["member" if spec["type"] == "list" else "value"])[
            "shape"]
    return ".".join(steps[cut:])


def leading_key_rules(model, keys, source):
    """For each action the Service Reference gives the key the vendored emulator reading gives the partitions a call
    addresses as, how a request for it, or the part of one authorized for it, addresses them: the paths of the maps
    whose partition attribute it names, read from the part naming its table; the members of the key condition whose
    partition equality it names; the members of the statement and its parameters, with what each kind of statement
    performing the action addresses; or nothing of its own (`{}`, a walk). Also the function each type of value gives
    its text by."""
    reading = source["addressing"]
    rules = {}

    def put(action, rule):
        if rules.setdefault(action, rule) != rule:
            raise ValueError(f"the emulator addresses {action}'s partitions two ways")

    for handler in source["handlers"]:
        shape = model["operations"][handler["operation"]]["input"]["shape"]
        for each in handler.get("addressing", []):
            addresses = reading["constructors"][each["constructor"]]["addresses"]
            if addresses == "maps":
                for variant in each.get("variants") or [{"action": each["action"], "shape": shape,
                                                         "maps": each["maps"]}]:
                    put(variant["action"], {"maps": sorted({part_of(model, variant["shape"], path)
                                                            for path in variant["maps"]})})
            elif addresses == "values":
                put(each["action"], {"keyCondition": each["keyCondition"]})
            elif addresses == "none":
                put(each["action"], {})
            elif addresses == "statement":
                for variant, spec in reading["statements"].items():
                    rule = rules.setdefault(spec["action"], {"statement": each["statement"],
                                                             "parameters": each["parameters"], "statements": {}})
                    if (rule.get("statement"), rule.get("parameters")) != (each["statement"], each["parameters"]):
                        raise ValueError(f"the emulator reads {spec['action']}'s statements from two members")
                    rule["statements"][variant] = {field: value for field, value in spec.items() if field != "action"}
            else:
                raise ValueError(f"{handler['operation']} addresses the partitions as {addresses}, which no rule reads")
    key = reading["key"]
    missing = sorted(action for action, given in keys.items() if key in given and action not in rules)
    if missing:
        raise ValueError(f"the emulator addresses no partitions for {', '.join(missing)}, which the Service Reference "
                         f"gives {key}")
    return {"key": key, "texts": reading["texts"],
            "actions": {action: rule for action, rule in sorted(rules.items()) if key in keys.get(action, [])}}


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check", action="store_true")
    parser.add_argument("--verify", action="store_true")
    parser.add_argument("--source", type=Path)
    parser.add_argument("--botocore-data", type=Path)
    args = parser.parse_args(argv)
    if args.check:
        document = json.loads(OUTPUT.read_text())
        model = load_model(latest_model_dir(resolve_botocore_data(args.botocore_data)[0], "dynamodb"))
        expected = request_members(model, document["actions"])
        if (document["members"] != expected
                or document["attributesToGetMinimum"] != model["shapes"]["AttributeNameList"]["min"]):
            raise ValueError("DynamoDB condition request members differ from pinned botocore")
        source = json.loads(REQUEST_KEYS.read_text())
        if document["requestValues"] != request_values(model, document["actions"], source):
            raise ValueError("DynamoDB condition request values differ from the vendored emulator reading")
        if document["select"] != select_rules(model, document["actions"], source):
            raise ValueError("DynamoDB selections differ from the vendored emulator reading")
        if document["leadingKeys"] != leading_key_rules(model, document["actions"], source):
            raise ValueError("DynamoDB partitions differ from the vendored emulator reading")
    else:
        if args.source:
            reference = json.loads(args.source.read_text())
        else:
            with urllib.request.urlopen(URL, timeout=30) as response:
                reference = json.load(response)
        keys = action_keys(reference)
        types = resource_types(reference)
        if args.verify:
            document = json.loads(OUTPUT.read_text())
            if document["actions"] != keys or document["resourceTypes"] != types:
                raise ValueError("DynamoDB condition actions differ from AWS Service Reference")
            if fetch_dynamodb_request_keys.stale(json.loads(REQUEST_KEYS.read_text()),
                                                 fetch_dynamodb_request_keys.read_all()):
                raise ValueError("tools/aws/sources/dynamodb-request-keys.json differs from AWS's emulator of DynamoDB")
        else:
            data, provenance = resolve_botocore_data(args.botocore_data)
            model = load_model(latest_model_dir(data, "dynamodb"))
            document = {"source": URL, "botocore": provenance, "actions": keys, "resourceTypes": types,
                        "members": request_members(model, keys),
                        "requestValues": request_values(model, keys, json.loads(REQUEST_KEYS.read_text())),
                        "select": select_rules(model, keys, json.loads(REQUEST_KEYS.read_text())),
                        "leadingKeys": leading_key_rules(model, keys, json.loads(REQUEST_KEYS.read_text())),
                        "attributesToGetMinimum": model["shapes"]["AttributeNameList"]["min"]}
            OUTPUT.write_text(json.dumps(document, indent=2) + "\n")
    return 0


if __name__ == "__main__":
    sys.exit(main())
