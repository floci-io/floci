#!/usr/bin/env python3
"""Generate DynamoDB IAM condition action, resource type and request-reading tables.

AWS Service Reference supplies every action's condition keys and resource types. Pinned
botocore supplies request paths.
The attributes a request names (`attributes`) are read as the developer guide defines
`dynamodb:Attributes`, "the top-level attributes accessed by a request ... specified in the
request parameters": each member botocore types with the shape of the attribute names a
request's expressions' tokens stand for (the member the emulator's handlers build their
substitution tables from), as the keys of a map, the members of a list or the values of a
map, not walking into a shape that holds itself (an attribute value's own map names nested
attributes, not top-level ones); and each member holding an expression the emulator checks
those tokens against, with the grammar the emulator parses it in. A statement's attributes
are read from its statement. A part authorized inside another operation is read from its
own shape.
The developer guide's PartiQL and transactions pages give example policies, which condition
actions on keys the Service Reference does not give them (`exampleKeys`,
tools/aws/fetch_dynamodb_permissions.py vendors them): Example 2's "Allow only transactional
operations" conditions ConditionCheckItem on `dynamodb:EnclosingOperation`. A key is read for
an action the Service Reference, or an example, conditions on it; its value comes from the
emulator alone.
A key AWS's emulator of DynamoDB gives from one member of a request, at an authorization of
a request performing an action of its own, is read from that member (`requestValues`, by the
name of the action), the member's value, or the default the emulator gives it where the
request names none (tools/aws/fetch_dynamodb_request_keys.py vendors which:
`dynamodb:ReturnValues` from PutItem's, UpdateItem's and DeleteItem's `ReturnValues` and a
statement's `ReturnValuesOnConditionCheckFailure`, `NONE` where it is left out, and
`dynamodb:ReturnConsumedCapacity` from each item operation's `ReturnConsumedCapacity`), for
a key the Service Reference, or an example, gives that action.
An authorization of a part of a request, performed inside the operation it names
(`within`), gives its part's keys (`parts`, by that operation's name and the part's action):
`dynamodb:EnclosingOperation`, the operation's name; and each key read from a member of the
part (`member`, with its default) or of the whole request (`requestMember`), so each item of
a transaction carries the transaction's `ReturnConsumedCapacity`. A handler whose every
authorization is of a part reads its parts' selection (a transactional Get's), each path
read from the part. Whether a statement reads its whole source (`fullTableScan`) is read as
the emulator decides it: never for an INSERT, otherwise unless its filter pins the partition
key of the source it reads, the index's own where it names one.
The selection a read asks for (`select`) is read the same way, from how the emulator's
request keys choose it: for each operation, in order, the members it is chosen by and the
value each gives once given (none: the member's own value), the last the value of a read
giving none of them; a key-addressed read by its projection, and a Query or Scan by the
Select it states, its projection and whether it reads an index.
The partitions a call addresses (`leadingKeys`) are read as the emulator's authorization
addresses them, for each action the Service Reference gives the key: the partition attribute
of the maps of attribute values a request reads (`Key`, `Item`, a batch's keys and items),
a part's paths read from the part an authorization performed inside another operation is of,
so a transaction's item is read as the request of its action; the partition equality of a Query's key condition; the item an
INSERT statement stores, or the partition a statement's filter pins; or nothing, a walk.
--check re-derives the readings offline; --verify compares the complete action/key and
action/resource type mappings with AWS, including newly added keys, the vendored
emulator reading with the emulator, and the vendored guide pages with the guide. --source
permits a saved reference document.
"""
from __future__ import annotations

import argparse
import json
import sys
import urllib.request
from pathlib import Path

import fetch_dynamodb_permissions
import fetch_dynamodb_request_keys
from regen_partitions import resolve_botocore_data
from regen_query_services import latest_model_dir, load_model

OUTPUT = Path(__file__).resolve().parents[2] / "src/main/resources/aws/dynamodb-condition-keys.json"
URL = "https://servicereference.us-east-1.amazonaws.com/v1/dynamodb/dynamodb.json"
REQUEST_KEYS = fetch_dynamodb_request_keys.OUTPUT
PERMISSIONS = fetch_dynamodb_permissions.OUTPUT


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


def example_keys(keys, permissions):
    """The keys the developer guide's example policies condition an action on that the Service Reference does not give
    it: each key a statement's condition names, for each action the statement names."""
    found = {}
    for page in permissions["examplePolicies"]:
        for example in page["examples"]:
            for statement in example["statements"]:
                for conditions in statement["condition"].values():
                    for action in statement["actions"]:
                        found.setdefault(action, set()).update(key for key in conditions
                                                               if key not in keys.get(action, []))
    return {action: sorted(given) for action, given in sorted(found.items()) if given}


def supports(keys, examples, action, key):
    return key in keys.get(action, []) or key in examples.get(action, [])


def site_actions(source, site):
    """The actions an authorization is of: the one it names, each its variants give, or each its statement's kinds,
    or the one kind it narrows its statement to, perform."""
    if "variants" in site:
        return sorted({variant["action"] for variant in site["variants"]})
    if "statement" in site:
        statements = source["addressing"]["statements"]
        return sorted({statements[kind]["action"] for kind in site.get("kinds", statements)})
    return [site["action"]]


def request_values(model, keys, examples, source):
    """Each key the vendored emulator reading gives from a member of a request at an authorization of a request
    performing an action of its own, by the name of the action, for a key the Service Reference or an example gives it:
    the member, and the default the key takes where the request names none."""
    values = {}
    for handler in source["handlers"]:
        members = model["shapes"][model["operations"][handler["operation"]]["input"]["shape"]]["members"]
        for site in handler.get("authorizations", []):
            if "within" in site:
                continue
            for method, passed in site.get("calls", {}).items():
                spec = source["methods"][method]
                if "member" not in passed or passed["member"] not in members:
                    raise ValueError(f"{handler['operation']}'s request has no member the emulator passes "
                                     f"{spec['key']} from")
                entry = {"member": passed["member"], **({"default": spec["default"]} if "default" in spec else {})}
                for action in site_actions(source, site):
                    if not supports(keys, examples, action, spec["key"]):
                        continue
                    if values.setdefault(action.split(":", 1)[1], {}).setdefault(spec["key"], entry) != entry:
                        raise ValueError(f"the emulator gives {action} {spec['key']} from two members")
    return {name: dict(sorted(entries.items())) for name, entries in sorted(values.items()) if entries}


def selection_rules(model, selection, each, shape):
    """The rules the selection of one handler's place of it is chosen by, the member paths read from `shape`."""
    def paths(parameter):
        return sorted({path for name in each["members"][parameter] for path in member_paths(model, shape, {name})})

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
        raise ValueError(f"{each['action']}'s request has no member the emulator chooses its selection by")
    return found


def part_rules(model, keys, examples, source):
    """For each operation the vendored emulator reading authorizes parts of a request inside (`within`), by its name,
    and each part's action: the members botocore models the part with, which alone it is read by, and the keys the part
    carries, for a key the Service Reference or an example gives the action: the operation's name; each read from a
    member of the part (with its default) or of the whole request; and, for a handler whose every authorization is of
    a part, the selection its parts ask for, read from the part."""
    enclosing, parts = source["enclosing"], {}

    def put(operation, action, key, rule):
        if not supports(keys, examples, action, key):
            return
        if parts[operation][action]["keys"].setdefault(key, rule) != rule:
            raise ValueError(f"the emulator gives {action} inside {operation} {key} two ways")

    for handler in source["handlers"]:
        sites = handler.get("authorizations", [])
        inside = {site.get("within") for site in sites}
        shapes = {}
        for site in sites:
            if "within" not in site:
                continue
            operation = enclosing["names"][site["within"]]
            for action in site_actions(source, site):
                shapes[action] = part_shape(model, handler["operation"], site, action)
                members = sorted(model["shapes"][shapes[action]]["members"])
                entry = parts.setdefault(operation, {}).setdefault(action, {"members": members, "keys": {}})
                if entry["members"] != members:
                    raise ValueError(f"{operation}'s parts {action} is authorized for are of two shapes")
                put(operation, action, enclosing["key"], {"value": operation})
                for method, passed in site.get("calls", {}).items():
                    spec = source["methods"][method]
                    rule = {"member": passed["partMember"]} if "partMember" in passed \
                        else {"requestMember": passed["member"]}
                    put(operation, action, spec["key"], {**rule, **({"default": spec["default"]}
                                                                    if "default" in spec else {})})
        if len(inside) == 1 and None not in inside:
            operation = enclosing["names"][inside.pop()]
            for each in handler.get("selections", []):
                put(operation, each["action"], source["selections"]["key"],
                    {"rules": selection_rules(model, source["selections"], each, shapes[each["action"]])})
    return {operation: {action: {"members": entry["members"], "keys": dict(sorted(entry["keys"].items()))}
                        for action, entry in sorted(actions.items())}
            for operation, actions in sorted(parts.items())}


def holding_itself(model):
    """The shapes a value of holds more values of its own shape (an attribute value's map and list)."""
    def children(shape):
        spec = model["shapes"][shape]
        return [each["shape"] for each in spec.get("members", {}).values()] + \
            [spec[side]["shape"] for side in ("member", "key", "value") if side in spec]

    found = set()
    for shape in model["shapes"]:
        pending, seen = children(shape), set()
        while pending:
            current = pending.pop()
            if current == shape:
                found.add(shape)
                break
            if current not in seen:
                seen.add(current)
                pending += children(current)
    return found


def named_paths(model, shape, named, itself, prefix="", seen=frozenset()):
    """The paths below `shape` holding attribute names, each with the form holding them: a member of the shape `named`
    (one name), or the keys of a map, the members of a list or the values of a map of it; a shape holding itself is not
    walked."""
    if shape in seen or shape in itself:
        return []
    spec, seen, found = model["shapes"][shape], seen | {shape}, []
    for name, member in sorted(spec.get("members", {}).items()):
        if member["shape"] == named:
            found.append({"path": prefix + name, "form": "name"})
        else:
            found += named_paths(model, member["shape"], named, itself, prefix + name + ".", seen)
    path = prefix.removesuffix(".")
    if spec["type"] == "list":
        if spec["member"]["shape"] == named:
            found.append({"path": path, "form": "members"})
        else:
            found += named_paths(model, spec["member"]["shape"], named, itself, prefix + "*.", seen)
    if spec["type"] == "map":
        if spec["key"]["shape"] == named:
            found.append({"path": path, "form": "keys"})
        if spec["value"]["shape"] == named:
            found.append({"path": path, "form": "values"})
        else:
            found += named_paths(model, spec["value"]["shape"], named, itself, prefix + "*.", seen)
    return found


def names_shape(model, member):
    """The shape of the attribute names a request's expressions' tokens stand for: the values of the map `member` is,
    one shape in every request carrying it."""
    maps = [model["shapes"][spec["members"][member]["shape"]] for spec in model["shapes"].values()
            if member in spec.get("members", {})]
    found = {each["value"]["shape"] for each in maps if each["type"] == "map"}
    if len(found) != 1 or len(found) == 1 and any(each["type"] != "map" for each in maps):
        raise ValueError(f"botocore's DynamoDB requests hold {member} as {len(found)} maps of names, not one")
    return found.pop()


def attribute_rules(model, keys, examples, source):
    """For each action the Service Reference or an example gives the key the vendored emulator reading gives the
    attributes a call names as, how a request for it (`actions`), or the part of one authorized for it inside an
    operation (`parts`, by the operation's name), names them, read from its own shape: the paths holding attribute
    names, with their form, and the paths of the expressions the emulator checks the request's tokens against, by the
    grammar each is parsed in; or, for a statement, the member it is read from. Also the member a request's tokens
    are resolved by, beside each expression."""
    reading, enclosing = source["attributes"], source["enclosing"]
    named, itself = names_shape(model, reading["names"]), holding_itself(model)
    actions, parts = {}, {}

    def read(shape, handler):
        names, expressions = named_paths(model, shape, named, itself), {}
        for member in handler.get("expressions", []):
            for path in member_paths(model, shape, {member}):
                tokens = path.removesuffix(member) + reading["names"]
                if {"path": tokens, "form": "values"} not in names:
                    raise ValueError(f"{handler['operation']}'s {path} has no {reading['names']} beside it")
                expressions.setdefault(reading["grammars"][member], set()).add(path)
        return {"names": names,
                "expressions": {grammar: sorted(paths) for grammar, paths in sorted(expressions.items())}}

    for handler in source["handlers"]:
        shape = model["operations"][handler["operation"]]["input"]["shape"]
        for site in handler.get("authorizations", []):
            for action in site_actions(source, site):
                if not supports(keys, examples, action, reading["key"]):
                    continue
                if "statement" in site:
                    rule = {"statement": site["statement"], "parameters": site["parameters"]}
                elif "within" in site:
                    rule = read(part_shape(model, handler["operation"], site, action), handler)
                else:
                    rule = read(shape, handler)
                target = parts.setdefault(enclosing["names"][site["within"]], {}) if "within" in site else actions
                if target.setdefault(action, rule) != rule:
                    raise ValueError(f"the emulator names {action}'s attributes two ways")
    read_somewhere = set(actions) | {action for each in parts.values() for action in each}
    missing = sorted(action for action in set(keys) | set(examples)
                     if supports(keys, examples, action, reading["key"]) and action not in read_somewhere)
    if missing:
        raise ValueError(f"the emulator authorizes {', '.join(missing)} nowhere, which the Service Reference gives "
                         f"{reading['key']}")
    return {"key": reading["key"], "tokens": reading["names"], "actions": dict(sorted(actions.items())),
            "parts": {operation: dict(sorted(each.items())) for operation, each in sorted(parts.items())}}


def full_table_scan_rules(keys, examples, source):
    """For each action a kind of statement performs that the Service Reference or an example gives the key, how each
    such kind decides whether it reads its whole source, with the text each answer gives."""
    scanning = source["fullTableScan"]
    actions = {}
    for kind, spec in source["addressing"]["statements"].items():
        if supports(keys, examples, spec["action"], scanning["key"]):
            actions.setdefault(spec["action"], {})[kind] = scanning["statements"][kind]
    return {"key": scanning["key"], "texts": scanning["texts"],
            "actions": {action: dict(sorted(kinds.items())) for action, kinds in sorted(actions.items())}}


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
            found = selection_rules(model, selection, each, shape)
            if rules.get(operation, found) != found:
                raise ValueError(f"the emulator chooses {operation}'s selection two ways")
            rules[operation] = found
    return {"key": selection["key"], "operations": dict(sorted(rules.items()))}


def shapes_along(model, shape, path):
    """The shapes `path`'s steps reach from `shape`: `shape`, then the one each step reaches."""
    found, current = [shape], shape
    for step in path.split("."):
        spec = model["shapes"][current]
        current = (spec["members"][step] if step != "*" else spec["member" if spec["type"] == "list" else "value"])[
            "shape"]
        found.append(current)
    return found


def part_of(model, shape, path, part):
    """`path`, steps from `shape`, from where it last reaches `part`: the part of a request read on its own (a
    transaction's item, authorized for its own action) is read as a whole request of that action is."""
    along = shapes_along(model, shape, path)[:-1]
    if part not in along:
        raise ValueError(f"{path} of {shape} does not reach {part}")
    return ".".join(path.split(".")[max(index for index, each in enumerate(along) if each == part):])


def holders(model, shape, member):
    """Each shape reached from `shape`, itself aside, with a member named `member`."""
    found, pending, seen = set(), [shape], set()
    while pending:
        current = pending.pop()
        if current in seen:
            continue
        seen.add(current)
        spec = model["shapes"][current]
        if current != shape and member in spec.get("members", {}):
            found.add(current)
        pending += [each["shape"] for each in spec.get("members", {}).values()]
        pending += [spec[side]["shape"] for side in ("member", "key", "value") if side in spec]
    return found


def part_shape(model, operation, site, action):
    """The shape of the part of `operation`'s request an authorization performed inside it is of, for `action`: the
    variant's own, the structure holding each map it addresses, or the one holding its statement."""
    shape = model["operations"][operation]["input"]["shape"]
    if "variants" in site:
        return next(variant["shape"] for variant in site["variants"] if variant["action"] == action)
    if "maps" in site:
        found = {[each for each in shapes_along(model, shape, path)[:-1]
                  if model["shapes"][each].get("type") == "structure"][-1] for path in site["maps"]}
    else:
        found = holders(model, shape, site.get("statement", ""))
    if len(found) != 1 or shape in found:
        raise ValueError(f"{operation}'s authorization of {action} is of {len(found)} parts of its request, not one")
    return found.pop()


def leading_key_rules(model, keys, source):
    """For each action the Service Reference gives the key the vendored emulator reading gives the partitions a call
    addresses as, how a request for it, or the part of one authorized for it, addresses them: the paths of the maps
    whose partition attribute it names, a part's read from the part; the members of the key condition whose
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
        for each in handler.get("authorizations", []):
            addresses = reading["constructors"][each["constructor"]]["addresses"]
            if addresses == "maps" and "variants" in each:
                for variant in each["variants"]:
                    put(variant["action"], {"maps": sorted(variant["maps"])})
            elif addresses == "maps":
                part = part_shape(model, handler["operation"], each, each["action"]) if "within" in each else shape
                put(each["action"], {"maps": sorted({part_of(model, shape, path, part) for path in each["maps"]})})
            elif addresses == "values":
                put(each["action"], {"keyCondition": each["keyCondition"]})
            elif addresses == "none":
                put(each["action"], {})
            elif addresses == "statement":
                for variant, spec in reading["statements"].items():
                    if variant not in each.get("kinds", reading["statements"]):
                        continue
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


def partition_key_type(model, source):
    """The key type a key schema declares its partition key with, as the vendored emulator reading finds a source's
    partition key by, refused unless botocore's `KeyType` allows it."""
    declared = source["fullTableScan"]["partition"]
    if declared not in model["shapes"]["KeyType"]["enum"]:
        raise ValueError(f"the emulator finds a partition key by the key type {declared}, which botocore's KeyType "
                         f"does not allow")
    return declared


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
        if document["attributesToGetMinimum"] != model["shapes"]["AttributeNameList"]["min"]:
            raise ValueError("DynamoDB condition request members differ from pinned botocore")
        source = json.loads(REQUEST_KEYS.read_text())
        examples = example_keys(document["actions"], json.loads(PERMISSIONS.read_text()))
        if document["exampleKeys"] != examples:
            raise ValueError("DynamoDB example keys differ from the vendored developer guide examples")
        if document["requestValues"] != request_values(model, document["actions"], examples, source):
            raise ValueError("DynamoDB condition request values differ from the vendored emulator reading")
        if document["parts"] != part_rules(model, document["actions"], examples, source):
            raise ValueError("DynamoDB parts' keys differ from the vendored emulator reading")
        if document["attributes"] != attribute_rules(model, document["actions"], examples, source):
            raise ValueError("DynamoDB attribute rules differ from the vendored emulator reading")
        if document["fullTableScan"] != full_table_scan_rules(document["actions"], examples, source):
            raise ValueError("DynamoDB full table scans differ from the vendored emulator reading")
        if document["select"] != select_rules(model, document["actions"], source):
            raise ValueError("DynamoDB selections differ from the vendored emulator reading")
        if document["leadingKeys"] != leading_key_rules(model, document["actions"], source):
            raise ValueError("DynamoDB partitions differ from the vendored emulator reading")
        if document["partitionKeyType"] != partition_key_type(model, source):
            raise ValueError("DynamoDB's partition key type differs from the vendored emulator reading")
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
            if fetch_dynamodb_permissions.stale(json.loads(PERMISSIONS.read_text()),
                                                *fetch_dynamodb_permissions.fetch_all()):
                raise ValueError("tools/aws/sources/dynamodb-permissions.json differs from the DynamoDB developer guide")
        else:
            data, provenance = resolve_botocore_data(args.botocore_data)
            model = load_model(latest_model_dir(data, "dynamodb"))
            source = json.loads(REQUEST_KEYS.read_text())
            examples = example_keys(keys, json.loads(PERMISSIONS.read_text()))
            document = {"source": URL, "botocore": provenance, "actions": keys, "resourceTypes": types,
                        "exampleKeys": examples,
                        "requestValues": request_values(model, keys, examples, source),
                        "parts": part_rules(model, keys, examples, source),
                        "select": select_rules(model, keys, source),
                        "leadingKeys": leading_key_rules(model, keys, source),
                        "partitionKeyType": partition_key_type(model, source),
                        "fullTableScan": full_table_scan_rules(keys, examples, source),
                        "attributes": attribute_rules(model, keys, examples, source),
                        "attributesToGetMinimum": model["shapes"]["AttributeNameList"]["min"]}
            OUTPUT.write_text(json.dumps(document, indent=2) + "\n")
    return 0


if __name__ == "__main__":
    sys.exit(main())
