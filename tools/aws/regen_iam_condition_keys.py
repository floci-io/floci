#!/usr/bin/env python3
"""Generate the table of the IAM condition keys a request carries in its own members.

The AWS Service Reference lists every iam: condition key each IAM action can be evaluated with.
For each such action and key, pinned botocore says whether the request carries the value: the
operation of the same name has a top-level string member named after the key, ignoring case
(iam:PolicyARN is PolicyArn), and the key's type is String or ARN. A key the IAM user guide describes in the words
the IAM API reference describes a request parameter of one of its operations with is read from that parameter, or
the field of it the guide names, whatever its name: tools/aws/fetch_iam_condition_key_members.py copies both sentences
into tools/aws/sources/iam-condition-key-members.json, and the member's botocore type has to fit the key's. Those
pairs are read. A key the Service Authorization Reference describes as an IAM entity's own ("the permissions boundary
on the IAM entity (user or role)"), which the same file copies, is the stored entity's value on an action whose
request does not carry it, and its pair goes in fromTarget with the member iam-request-resources.json fills the
entity's ARN from. Every other pair the reference lists is notRead, with the reason. An operation that has the member
but whose action does not list the key is left out, as AWS does not set the key for it.

--check re-derives read, fromTarget and notRead offline from the pairs in the file, pinned botocore and the vendored
and generated inputs, so a hand-edited entry fails, as does a vendored member botocore no longer has or a vendored
pair the reference does not list. --verify compares every pair and key type with the live reference and
fails on any difference, added pairs included: a key missing from the context stops a
conditioned Allow matching and a conditioned Deny applying, and checks the vendored pages still say what the file
copied. --source reads a saved reference.

A key the reference publishes on a resource type rather than on the action is the stored resource's
value, and MEASURED names the member of that type's record it is read from, which neither botocore nor
the reference says; its pairs go in fromResource with the type, that member and the type's ARN format,
and the reader asks the type's service for what the record holds there.

A key the IAM user guide and the IAM API reference place in a part of each key of a request's map is read from that
part: tools/aws/fetch_iam_account_property_namespaces.py copies the guide's sentence on iam:AccountPropertyNamespaces
("Specifies the account property namespaces being read or modified in the request") and the API reference's on
PutAccountProperties' Properties ("Each key uses the format Namespace/PropertyName. The key must contain exactly one /
separating the namespace from the property name") into tools/aws/sources/iam-account-property-namespaces.json, which
names the key, the operation, the parameter, the format, its separator and the part that is the namespace. Its pairs
go in fromMapKeys with those and the name botocore gives the map's keys on the wire, as the file gives them: the
reference must list the pair, and botocore must model the member as a map of string keys.

Resource tag keys use the same fromTarget route as permissions boundaries for existing roles
and users. A resource tag key on an action whose request names no role or user goes in fromResourceTags when
iam-request-resources.json resolves the action's request to a resource of one of the pair's types that it gives the
key's prefix (resourceTagKeys): the condition resolver reads it from the tags IAM holds on that resource, a policy's
or an instance profile's as a role's. A create the generated tag-on-create table lists with a tagging action
(iam-tag-on-create.json) acts on a resource that does not exist yet, whose request tags that table handles, and stays
notRead. Unsupported targets
are recorded in notRead with a reason. requestTags
lists the request tag keys of actions marked IsTaggingOnly in the reference, with their list
and tag field names derived from botocore. --verify checks action/key coverage against the live
reference; --check re-derives the stored targets and list shapes from pinned botocore.
"""
from __future__ import annotations

import argparse
import json
import sys
import urllib.error
import urllib.request
from pathlib import Path

import fetch_iam_account_property_namespaces
import fetch_iam_condition_key_members
from regen_partitions import resolve_botocore_data
from regen_query_services import latest_model_dir, load_model

OUTPUT = Path(__file__).resolve().parents[2] / "src/main/resources/aws/iam-condition-keys.json"
# The generated tables a resource tag key is read through: the resources each request names, with the resource tag key
# prefixes of their types, and the creates whose request tags tag the resource they make.
REQUEST_RESOURCES = OUTPUT.parent / "iam-request-resources.json"
TAG_ON_CREATE = OUTPUT.parent / "iam-tag-on-create.json"
# What the IAM user guide and API reference say iam:AccountPropertyNamespaces is read from, as
# tools/aws/fetch_iam_account_property_namespaces.py copies it.
ACCOUNT_PROPERTY_NAMESPACES = fetch_iam_account_property_namespaces.OUTPUT
# The request members and entity keys the IAM user guide, API reference and Service Authorization Reference give, as
# tools/aws/fetch_iam_condition_key_members.py copies them.
KEY_MEMBERS = fetch_iam_condition_key_members.OUTPUT
URL = "https://servicereference.us-east-1.amazonaws.com/v1/iam/iam.json"
READ_TYPES = {"String", "ARN"}
# The botocore types a vendored member may have for each key type; the context value is the member's text.
MEMBER_TYPES = {"String": {"string", "integer"}, "ARN": {"string"}, "Numeric": {"integer", "long"}}
# The global resource and request tag keys, and IAM's own resource tag key.
RESOURCE_TAG_KEYS = {"aws:ResourceTag/${TagKey}", "iam:ResourceTag/${TagKey}"}
REQUEST_TAG_KEYS = {"aws:RequestTag/${TagKey}", "aws:TagKeys"}

# MEASURED: the member of a resource's record a key's value is read from, where neither botocore nor the
# Service Reference says it.
#
# This is the only place in this generator that states where a value comes from rather than deriving it, and it
# is closed to everything but AWS's own word. An entry is admitted only when ALL of these hold:
#
#   1. From AWS. Its evidence is AWS itself: a policy probe run against real AWS published with its cases and
#      results in a Floci pull request, an AWS response recorded verbatim, or AWS's documentation saying it in
#      so many words, the sentence quoted. An analogy with another key, the request's shape and what a Floci
#      handler does are NOT evidence.
#   2. Absent from the metadata. The reference publishes the key on a resource type rather than on the action,
#      so no action list names it, and botocore names no request member after it.
#   3. Named by botocore. The type's record holds the member, as a string, so the value the reader asks for is
#      one botocore says the record carries.
#   4. Linked. The evidence carries an https link to itself.
#
# The generator refuses an entry that breaks 3 or 4, and the reference decides 2; review enforces 1.
MEASURED: dict[str, tuple[str, str]] = {
    "iam:DelegationRequestOwner": (
        "OwnerId",
        'AWS\'s IAM User Guide says the key "Filters access based on the AWS identity or principal that owns '
        'the delegation request", and that "The owner of a delegation request is the AWS identity or principal '
        'in the customer account that initiated or received the delegation request", which is what botocore\'s '
        "record of the type holds in OwnerId; the Service Reference publishes the key on the delegation-request "
        "type without saying which member carries it "
        "(https://docs.aws.amazon.com/IAM/latest/UserGuide/reference_policies_iam-condition-keys.html)"),
}


def action_keys(reference):
    """Every IAM-specific or resource-tag (action, key) pair, with each key's types."""
    resources = {r["Name"]: r.get("ConditionKeys", []) for r in reference["Resources"]}
    pairs = set()
    for action in reference["Actions"]:
        keys = set(action.get("ActionConditionKeys", []))
        keys |= {k for r in action.get("Resources", [])
                 for k in r.get("ConditionKeys", resources.get(r["Name"], []))}
        pairs |= {("iam:" + action["Name"], k) for k in keys
                  if (k.startswith("iam:") and "${" not in k) or k in RESOURCE_TAG_KEYS}
    keys = {key for _, key in pairs}
    types = {k["Name"]: sorted(k.get("Types", [])) for k in reference["ConditionKeys"] if k["Name"] in keys}
    return sorted(pairs), dict(sorted(types.items()))

def resource_tag_types(reference):
    """Keep which resource each tag key describes, so a secondary RoleName is not the target."""
    resources = {r["Name"]: r.get("ConditionKeys", []) for r in reference["Resources"]}
    result = {}
    for action in reference["Actions"]:
        for resource in action.get("Resources", []):
            for key in set(resource.get("ConditionKeys", resources.get(resource["Name"], []))) & RESOURCE_TAG_KEYS:
                result.setdefault(("iam:" + action["Name"], key), set()).add(resource["Name"])
    return {pair: sorted(names) for pair, names in result.items()}

def tagged_resources(request_resources):
    """For each IAM action, the types of the resources the request-resources table resolves its request to that the
    table gives resource tag key prefixes (`resourceTagKeys`), each with those prefixes."""
    tag_keys = request_resources.get("resourceTagKeys", {}).get("iam", {})
    result = {}
    for operation, entry in request_resources["operations"].items():
        if not operation.startswith("iam:"):
            continue
        for resource in entry.get("resources", []):
            for kind in [resource["type"]] if "type" in resource else resource.get("types", []):
                if tag_keys.get(kind):
                    result.setdefault(entry.get("action", operation), {})[kind] = tag_keys[kind]
    return result


def entity_targets(request_resources):
    """For each IAM action, the members the request-resources table fills the ARN of each type of resource the request
    names from: a resource of one type named by one member, not the one a rename gives."""
    result = {}
    for operation, entry in request_resources["operations"].items():
        if not operation.startswith("iam:"):
            continue
        for resource in entry.get("resources", []):
            filled = list(resource.get("fill", {}).values())
            if "type" in resource and len(filled) == 1 and "renames" not in resource:
                result.setdefault(entry.get("action", operation), {}).setdefault(resource["type"], set()).add(
                    filled[0])
    return result


def tag_on_create_actions(tag_on_create):
    """The IAM creates the tag-on-create table lists, whose request tags tag the resource they make: the operations it
    lists with a tagging action beside their own. A tagging operation it lists for its own action alone tags the
    resource it names, which exists."""
    return {operation for operation, entry in tag_on_create["operations"].items()
            if operation.startswith("iam:") and entry["tagging"]}


def load_generated():
    """The request-resources table's tagged resources, the tag-on-create table's IAM creates, and the members the
    request-resources table names each action's resources by, as generated."""
    request_resources = json.loads(REQUEST_RESOURCES.read_text(encoding="utf-8"))
    return (tagged_resources(request_resources),
            tag_on_create_actions(json.loads(TAG_ON_CREATE.read_text(encoding="utf-8"))),
            entity_targets(request_resources))


def load_key_members():
    """The request members and entity keys the vendored pages give: each (action, key) pair's member, and each entity
    key's types."""
    vendored = json.loads(KEY_MEMBERS.read_text(encoding="utf-8"))
    return ({("iam:" + entry["operation"], entry["key"]): entry["member"] for entry in vendored["members"]},
            {entry["key"]: entry["types"] for entry in vendored["entities"]})


def member_type(model, operation, path):
    """The botocore type of the request member at a dotted path, or None when there is none."""
    shape = model["shapes"][operation["input"]["shape"]] if operation and "input" in operation else {}
    for name in path.split("."):
        member = shape.get("members", {}).get(name)
        if member is None:
            return None
        shape = model["shapes"][member["shape"]]
    return shape["type"]

def measured_resources(reference):
    """For each pair a resource type carries a MEASURED key on, that type and its ARN format."""
    resources = {r["Name"]: (set(r.get("ConditionKeys") or []), (r.get("ARNFormats") or [None])[0])
                 for r in reference["Resources"]}
    found = {}
    for action in reference["Actions"]:
        listed = set(action.get("ActionConditionKeys") or [])
        for named in action.get("Resources", []):
            keys, arn = resources.get(named["Name"], (set(), None))
            for key in set(named.get("ConditionKeys", keys)) & set(MEASURED) - listed:
                found[("iam:" + action["Name"], key)] = (named["Name"], arn)
    return dict(sorted(found.items()))

def record_shape(model, resource_type):
    """The botocore shape holding a resource type's record, named after the type (delegation-request
    is DelegationRequest), or None when the model has none."""
    name = "".join(part[:1].upper() + part[1:] for part in resource_type.split("-"))
    return model["shapes"].get(name)

def require_measured_admitted(model, measured):
    """A MEASURED entry is refused unless botocore names its member on the type's record as a string and
    its evidence links to itself."""
    for (action, key), (resource_type, arn) in sorted(measured.items()):
        member, evidence = MEASURED[key]
        if "https://" not in evidence:
            raise ValueError(f"MEASURED gives {key} with no link to the evidence of AWS it rests on")
        if arn is None:
            raise ValueError(f"MEASURED gives {key} on {resource_type}, which has no ARN format")
        record = record_shape(model, resource_type)
        if record is None:
            raise ValueError(f"MEASURED gives {key} on {resource_type}, whose record botocore does not hold")
        held = record.get("members", {}).get(member)
        if held is None:
            raise ValueError(f"MEASURED reads {key} from {member}, which botocore's {resource_type} record "
                             f"does not hold")
        if model["shapes"][held["shape"]]["type"] != "string":
            raise ValueError(f"MEASURED reads {key} from {member}, which is not a string member")
        del action

def entity_target(action, key, resource_types, entities, targets):
    """The member naming the IAM entity whose stored value an entity key or a resource tag key is on `action`: the one
    the request-resources table names a resource of the key's entity types by (a resource tag key's: those of the
    entity types the reference lists it on), or None when it names none."""
    kinds = set(entities[key]) if key in entities \
        else set(resource_types.get((action, key), [])) & {kind for listed in entities.values() for kind in listed}
    found = sorted({member for kind, members in targets.get(action, {}).items() if kind in kinds for member in members})
    if len(found) > 1:
        raise ValueError(f"{action}: the request names more than one IAM entity {key} could be read from: {found}")
    return found[0] if found else None


def classify(pairs, types, model, resource_types=None, measured=None, tagged=None, creates=None, named=None,
             entities=None, targets=None):
    """The read, fromTarget, fromResource, fromResourceTags and notRead entries for the reference's pairs: `named` the
    vendored request members by pair, `entities` the vendored entity keys' types, `targets` the members the
    request-resources table names each action's resources by."""
    resource_types = resource_types or {}
    measured = measured or {}
    tagged = tagged or {}
    creates = creates or set()
    named = named or {}
    entities = entities or {}
    targets = targets or {}
    read, from_target, from_resource, from_resource_tags, not_read = [], [], [], [], []
    for action, key in sorted(pairs):
        operation = model["operations"].get(action.split(":", 1)[1])
        if (action, key) in named:
            path = named[(action, key)]
            found = member_type(model, operation, path)
            if found is None:
                raise ValueError(f"{action}: the vendored member {path} for {key} is not in botocore")
            if not all(found in MEMBER_TYPES.get(t, set()) for t in types.get(key) or [None]):
                raise ValueError(f"{action}: the vendored member {path} is {found}, which does not fit {key}")
            read.append({"action": action, "key": key, "member": path})
            continue
        local = key.split(":", 1)[1]
        members = model["shapes"][operation["input"]["shape"]].get("members", {}) \
            if operation and "input" in operation else {}
        member = next((m for m in sorted(members) if m.lower() == local.lower()), None)
        if operation is None:
            reason = "no SDK operation of this name"
        elif member is None and (key in entities or key in RESOURCE_TAG_KEYS):
            target = entity_target(action, key, resource_types, entities, targets)
            if target is not None and key in RESOURCE_TAG_KEYS and action in creates:
                not_read.append({"action": action, "key": key,
                                 "reason": "the target does not exist before creation; "
                                           "request tags are handled by TagOnCreate"})
                continue
            if target is not None:
                if member_type(model, operation, target) != "string":
                    raise ValueError(f"{action}: target {target} is not a string member")
                from_target.append({"action": action, "key": key, "target": target})
                continue
            if key not in RESOURCE_TAG_KEYS:
                raise ValueError(f"{action}: the request names no IAM entity {key} is read from")
            prefix = key.removesuffix("${TagKey}")
            if any(prefix in tagged.get(action, {}).get(kind, []) for kind in resource_types.get((action, key), [])):
                if action in creates:
                    not_read.append({"action": action, "key": key,
                                     "reason": "the target does not exist before creation; "
                                               "request tags are handled by TagOnCreate"})
                else:
                    from_resource_tags.append({"action": action, "key": key})
                continue
            reason = "no member names a stored role or user whose resource tags can be read"
        elif member is None and (action, key) in measured:
            resource_type, arn = measured[(action, key)]
            from_resource.append({"action": action, "key": key, "type": resource_type,
                                  "member": MEASURED[key][0], "arn": arn})
            continue
        elif member is None:
            reason = "no member named after the key"
        elif not set(types.get(key, [])) <= READ_TYPES:
            reason = "the key's type is " + ", ".join(types.get(key) or ["not given"])
        elif model["shapes"][members[member]["shape"]]["type"] != "string":
            reason = f"{member} is not a string member"
        else:
            read.append({"action": action, "key": key, "member": member})
            continue
        not_read.append({"action": action, "key": key, "reason": reason})
    for entry in from_target + from_resource_tags + not_read:
        if entry["key"] in RESOURCE_TAG_KEYS:
            entry["resources"] = resource_types.get((entry["action"], entry["key"]), [])
    require_measured_admitted(model, measured)
    return read, from_target, from_resource, from_resource_tags, not_read

def load_map_keys():
    return json.loads(ACCOUNT_PROPERTY_NAMESPACES.read_text(encoding="utf-8"))


def map_key_parts(pairs, types, model, vendored):
    """The fromMapKeys entries: each pair the vendored pages place in a part of each key of a request's map
    (`ACCOUNT_PROPERTY_NAMESPACES`), as they give it. The reference must list the pair, the key must be a string or a
    list of strings, and botocore must model the member as a map of string keys."""
    listed = set(pairs)
    entries = []
    for entry in vendored["keys"]:
        action, key = "iam:" + entry["operation"], entry["key"]
        if (action, key) not in listed:
            raise ValueError(f"the vendored pages give {key} to {action}, which the reference does not list")
        key_types = types.get(key) or []
        if not key_types or not {t.removeprefix("ArrayOf") for t in key_types} <= {"String"}:
            raise ValueError(f"{action}: {key} is {key_types or 'untyped'}, which a part of a map key does not fit")
        operation = model["operations"].get(entry["operation"])
        members = model["shapes"][operation["input"]["shape"]].get("members", {}) \
            if operation and "input" in operation else {}
        if entry["member"] not in members:
            raise ValueError(f"{action}: the API reference's {entry['member']} is not in botocore")
        shape = model["shapes"][members[entry["member"]]["shape"]]
        if shape["type"] != "map" or model["shapes"][shape["key"]["shape"]]["type"] != "string":
            raise ValueError(f"{action}: {entry['member']} is not a map of string keys in botocore")
        entries.append({"action": action, "key": key, "member": entry["member"],
                        "keyMember": shape["key"].get("locationName", "key"), "format": entry["format"],
                        "separator": entry["separator"], "part": entry["part"]})
    return sorted(entries, key=lambda entry: (entry["action"], entry["key"]))


def unclaimed(pairs, map_keys):
    """The pairs no fromMapKeys entry reads, which classify sorts."""
    claimed = {(entry["action"], entry["key"]) for entry in map_keys}
    return [pair for pair in pairs if pair not in claimed]


def require_named_listed(pairs, named):
    """The vendored request members must be of pairs the reference lists."""
    stale = sorted(set(named) - set(pairs))
    if stale:
        raise ValueError(f"the vendored pages give request members to pairs the reference does not list: {stale}")


def request_tag_entry(action, key, model):
    """Find the unique tag structure list or string list in the operation's input shape."""
    operation = model["operations"].get(action.removeprefix("iam:"))
    members = model["shapes"][operation["input"]["shape"]].get("members", {}) \
        if operation and "input" in operation else {}
    candidates = []
    for name, member in sorted(members.items()):
        shape = model["shapes"][member["shape"]]
        if shape["type"] != "list":
            continue
        item = model["shapes"][shape["member"]["shape"]]
        entry = {"action": action, "key": key, "member": member.get("locationName", name)}
        if item["type"] == "string" and key == "aws:TagKeys":
            candidates.append(entry)
        elif item["type"] == "structure" and key in REQUEST_TAG_KEYS:
            fields = item.get("members", {})
            keys = [n for n in fields if n.lower() in {"key", "tagkey"}]
            values = [n for n in fields if n.lower() in {"value", "tagvalue"}]
            if len(keys) == len(values) == 1 and all(
                    model["shapes"][fields[n]["shape"]]["type"] == "string" for n in keys + values):
                candidates.append({**entry, "keyMember": fields[keys[0]].get("locationName", keys[0]),
                                   "valueMember": fields[values[0]].get("locationName", values[0])})
    if len(candidates) != 1:
        raise ValueError(f"{action}: expected one request tag list for {key}, found {len(candidates)}")
    return candidates[0]

def request_tag_context(reference, model):
    """The request tag lists of the tagging-only actions the reference lists whose operation pinned botocore models; an
    action it does not model yet (the reference ahead of the pin) has no request Floci receives, as its pairs' "no SDK
    operation of this name" says."""
    return [request_tag_entry("iam:" + action["Name"], key, model)
            for action in sorted(reference["Actions"], key=lambda a: a["Name"])
            if action.get("Annotations", {}).get("Properties", {}).get("IsTaggingOnly") is True
            and action["Name"] in model["operations"]
            for key in sorted(set(action.get("ActionConditionKeys", [])) & REQUEST_TAG_KEYS)]

def validate_request_tags(entries, model):
    pairs = [(entry["action"], entry["key"]) for entry in entries]
    if len(pairs) != len(set(pairs)) or entries != [request_tag_entry(action, key, model)
                                                  for action, key in sorted(pairs)]:
        raise ValueError("IAM request tag members differ from pinned botocore")

def pairs_of(document):
    return sorted((e["action"], e["key"])
                  for e in document["read"] + document["fromTarget"] + document["fromResource"]
                  + document["fromResourceTags"] + document["fromMapKeys"] + document["notRead"])

def render(document):
    """The document with one entry to a line."""
    lines = ["{"]
    for key in ("source", "botocore", "types"):
        lines.append(f'  "{key}": {json.dumps(document[key])},')
    for section, tail in (("read", ","), ("fromTarget", ","), ("fromResource", ","), ("fromResourceTags", ","),
                          ("fromMapKeys", ","), ("notRead", ","), ("requestTags", "")):
        entries = document[section]
        lines.append(f'  "{section}": [')
        lines += [f"    {json.dumps(e)}{',' if i < len(entries) - 1 else ''}" for i, e in enumerate(entries)]
        lines.append("  ]" + tail)
    lines.append("}")
    return "\n".join(lines) + "\n"

def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check", action="store_true")
    parser.add_argument("--verify", action="store_true")
    parser.add_argument("--source", type=Path)
    parser.add_argument("--botocore-data", type=Path)
    args = parser.parse_args(argv)
    if args.check:
        document = json.loads(OUTPUT.read_text())
        pairs = pairs_of(document)
        if len(set(pairs)) != len(pairs):
            raise ValueError("an IAM condition key pair is listed twice")
        named, entities = load_key_members()
        require_named_listed(pairs, named)
        model = load_model(latest_model_dir(resolve_botocore_data(args.botocore_data)[0], "iam"))
        resource_types = {(e["action"], e["key"]): e["resources"]
                          for e in document["fromTarget"] + document["fromResourceTags"] + document["notRead"]
                          if e["key"] in RESOURCE_TAG_KEYS}
        measured = {(e["action"], e["key"]): (e["type"], e["arn"]) for e in document["fromResource"]}
        map_keys = map_key_parts(pairs, document["types"], model, load_map_keys())
        if map_keys != document["fromMapKeys"]:
            raise ValueError("IAM map key condition keys differ from pinned botocore and the vendored pages")
        tagged, creates, targets = load_generated()
        if classify(unclaimed(pairs, map_keys), document["types"], model, resource_types, measured, tagged,
                    creates, named, entities, targets) != (document["read"], document["fromTarget"],
                                                           document["fromResource"], document["fromResourceTags"],
                                                           document["notRead"]):
            raise ValueError("IAM condition key members differ from pinned botocore and the generated tables")
        validate_request_tags(document["requestTags"], model)
        return 0
    try:
        if args.source:
            reference = json.loads(args.source.read_text())
        else:
            with urllib.request.urlopen(URL, timeout=30) as response:
                reference = json.load(response)
    except urllib.error.URLError as error:
        print(f"could not read {URL}: {error}", file=sys.stderr)
        return 2
    pairs, types = action_keys(reference)
    if args.verify:
        document = json.loads(OUTPUT.read_text())
        vendored = set(pairs_of(document))
        for action, key in sorted(set(pairs) - vendored):
            print(f"AWS lists {key} on {action}, which the table does not name", file=sys.stderr)
        for action, key in sorted(vendored - set(pairs)):
            print(f"the table names {key} on {action}, which AWS no longer lists", file=sys.stderr)
        if set(pairs) != vendored or document["types"] != types:
            raise ValueError("IAM condition keys differ from AWS Service Reference")
        model = load_model(latest_model_dir(resolve_botocore_data(args.botocore_data)[0], "iam"))
        vendored_keys = load_map_keys()
        # The pages the vendored copy was taken from must still say what it does; a saved reference reads nothing
        # online.
        if args.source is None and fetch_iam_account_property_namespaces.stale(
                vendored_keys, fetch_iam_account_property_namespaces.fetch_url):
            raise ValueError(f"{ACCOUNT_PROPERTY_NAMESPACES} no longer says what the IAM user guide and API reference "
                             f"do (run tools/aws/fetch_iam_account_property_namespaces.py)")
        if args.source is None and fetch_iam_condition_key_members.stale(
                json.loads(KEY_MEMBERS.read_text(encoding="utf-8")),
                fetch_iam_condition_key_members.cached(fetch_iam_condition_key_members.fetch_url)):
            raise ValueError(f"{KEY_MEMBERS} no longer says what the IAM user guide, API reference and Service "
                             f"Authorization Reference do (run tools/aws/fetch_iam_condition_key_members.py)")
        named, entities = load_key_members()
        map_keys = map_key_parts(pairs, types, model, vendored_keys)
        if map_keys != document["fromMapKeys"]:
            raise ValueError("IAM map key condition keys differ from AWS Service Reference")
        tagged, creates, targets = load_generated()
        if classify(unclaimed(pairs, map_keys), types, model, resource_tag_types(reference),
                    measured_resources(reference), tagged, creates, named, entities, targets) != (
                document["read"], document["fromTarget"], document["fromResource"], document["fromResourceTags"],
                document["notRead"]):
            raise ValueError("IAM condition key targets differ from AWS Service Reference")
        if request_tag_context(reference, model) != document["requestTags"]:
            raise ValueError("IAM tag condition keys differ from AWS Service Reference")
        return 0
    named, entities = load_key_members()
    require_named_listed(pairs, named)
    data, provenance = resolve_botocore_data(args.botocore_data)
    model = load_model(latest_model_dir(data, "iam"))
    map_keys = map_key_parts(pairs, types, model, load_map_keys())
    tagged, creates, targets = load_generated()
    read, from_target, from_resource, from_resource_tags, not_read = classify(
        unclaimed(pairs, map_keys), types, model, resource_tag_types(reference), measured_resources(reference),
        tagged, creates, named, entities, targets)
    request_tags = request_tag_context(reference, model)
    OUTPUT.write_text(render({"source": URL, "botocore": provenance, "types": types,
                              "read": read, "fromTarget": from_target, "fromResource": from_resource,
                              "fromResourceTags": from_resource_tags, "fromMapKeys": map_keys, "notRead": not_read,
                              "requestTags": request_tags}))
    return 0


if __name__ == "__main__":
    sys.exit(main())
