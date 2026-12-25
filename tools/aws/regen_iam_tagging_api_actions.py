#!/usr/bin/env python3
"""Regenerate src/main/resources/aws/iam-tagging-api-actions.json from AWS's Service Reference.

The Resource Groups Tagging API's TagResources and UntagResources need, beside their own `tag:` permission, the tagging
permission of the service that owns each resource: "In addition to the tag:TagResources permission required by this
operation, you must also have the tagging permission defined by the service that created the resource"
(tools/aws/sources/tagging-api-permissions.json, which tools/aws/fetch_tagging_api_permissions.py copies from the two
API reference pages). The Service Reference lists only `tag:TagResources` for the operation, so that permission is not
in the authorized-actions table: this file gives it, for each resource type of each namespace the request resources
table gives ARN formats for (`arnFormats` in src/main/resources/aws/iam-request-resources.json), keyed by the ARN's
service segment and the type whose format the ARN fits, as Floci reads `aws:ResourceTag` from it.

A type's candidates are the actions the Service Reference marks as only tagging (`IsTaggingOnly`) and lists for the
type. The reference does not say whether one tags or untags, so an action takes its side from the vendored sources that
say it (`action_sides`), and from nothing else:

- the example of each of the tagging API's own pages: "to tag an Amazon EC2 instance", `ec2:CreateTags`;
- AWS's Smithy API models (tools/aws/sources/smithy-tagging-operations.json, which
  tools/aws/fetch_smithy_tagging_operations.py copies): the operations that tag and untag the resources of a service
  with the `aws.api#tagEnabled` trait, those the trait names or, where it names none and does not disable them, the
  default ones the Smithy specification names;
- the pages of tools/aws/sources/tagging-api-exceptions.json, which tools/aws/fetch_tagging_api_exceptions.py copies.

A type none of whose actions has a side is listed with them in `undecided`: Floci checks a write on it for the `tag:`
permission alone, as it does for a type or namespace the reference lists no tagging action for. A type with some of its
actions sided and some not stops the sync, so a type is never checked for part of what lets a caller tag it.

What the Service Reference does not decide otherwise comes from the same exceptions file, each a record of one kind: an
action the reference lists for a type it does not tag (`notCandidate`) and one that tags a type beside those it marks
(`candidate`), the actions a page says each tag or untag a type (`anyOf`), an action a type also needs (`also`), and
the operations that tag and untag the resources of a namespace authorized by HTTP method (`operation`).

Each side is a list of candidates any one of which will do: each is an action that, on its own, lets the caller tag
that resource through the service's own API, so allowing any one of them never lets the tagging API reach further than
the service's API does. A type with several candidates on a side must have every one of them named by an `anyOf` or
`candidate` record, so a type that gains a candidate is decided rather than widened unseen. `also` lists the actions a
type with a candidate on the side needs on top, every one of them, from the vendored sources' notes ("to tag an Amazon
S3 bucket, you must also have the s3:GetBucketTagging permission") and `also` records. `requestKeys` gives each action
the request-tag keys the reference lists for it or for the type (`aws:RequestTag/${TagKey}`, `aws:TagKeys`;
tools/aws/sources/tagging-api-request-keys.json, which tools/aws/fetch_tagging_api_request_keys.py copies), which Floci
gives that action alone: the tags of a TagResources request, and the keys an UntagResources request removes as
`aws:TagKeys`.

A namespace whose tagging actions name no resource type at all, as Cloud Map's do, has them under the type `*`, checked
on `*` (`on`) for every ARN of the namespace, as the reference's actions are. A namespace the authorized actions table
gives as authorized by HTTP method (`authorizedByMethod` in src/main/resources/aws/iam-authorized-actions.json), API
Gateway, authorizes its tagging by HTTP method on the one resource its tagging and untagging operations (the
`operation` records', TagResource and UntagResource) are on in the request resources table (`operations` in
iam-request-resources.json), with the method each client's own tagging and untagging operation has in
src/main/resources/aws/rest-routes.json, each client iam-tag-on-create.json gives the namespace naming its resources
by the path prefixes its routes alone use (`other_clients`): apigatewayv2's `/apis/`, `/portals/` and
`/portalproducts/`.

The Service Reference is live rather than a pinned dependency, so the gates split as the other IAM tables' do:

- `--check` is offline. The file must be well-formed; every type must still be one the request resources table gives;
  what the file takes from the vendored sources and rest-routes.json (`also`, each record's candidates, the method
  namespace) must be what they give now; every candidate must be one an action's side or a `candidate` record gives
  that side, and no action of an `undecided` type may have a side; every entry's `requestKeys` must be, in full, what
  the request-tag keys vendored for its actions and its type give (`request_key_problems`); and the tagging API pages'
  examples must hold (EC2's instance needs `ec2:CreateTags` and `ec2:DeleteTags`).
- `--verify` is online and stdlib-only. Every entry and every `undecided` type must be what the reference gives now with
  the vendored sources, and the tagging API permissions source must still say what its pages do; the other sources are
  verified by their own fetchers. A type AWS has given tagging actions since is reported without failing: until the
  next sync it is checked for the `tag:` permission alone, which is where it was before.

Run from anywhere in the repo:
    python3 tools/aws/regen_iam_tagging_api_actions.py           # rewrite the vendored file in place
    python3 tools/aws/regen_iam_tagging_api_actions.py --check   # offline
    python3 tools/aws/regen_iam_tagging_api_actions.py --verify  # online
    python3 tools/aws/regen_iam_tagging_api_actions.py --source-dir <dir>  # read saved <svc>.json files
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path
from typing import Callable

import fetch_smithy_tagging_operations
import fetch_tagging_api_exceptions
import fetch_tagging_api_permissions
import fetch_tagging_api_request_keys
from regen_iam_authorized_actions import fetch_references

REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "src/main/resources/aws/iam-tagging-api-actions.json"
REQUEST_RESOURCES = REPO_ROOT / "src/main/resources/aws/iam-request-resources.json"
AUTHORIZED_ACTIONS = fetch_tagging_api_request_keys.AUTHORIZED_ACTIONS
TAG_ON_CREATE = REPO_ROOT / "src/main/resources/aws/iam-tag-on-create.json"
REST_ROUTES = REPO_ROOT / "src/main/resources/aws/rest-routes.json"
PERMISSIONS = fetch_tagging_api_permissions.OUTPUT
SMITHY = fetch_smithy_tagging_operations.OUTPUT
REQUEST_KEYS = fetch_tagging_api_request_keys.OUTPUT
EXCEPTIONS = fetch_tagging_api_exceptions.OUTPUT

REQUEST_TAG_KEYS = fetch_tagging_api_request_keys.REQUEST_TAG_KEYS
ACTION_RE = re.compile(r"^[a-z0-9-]+:[A-Za-z0-9]+$")
NAMESPACE_RE = re.compile(r"^[a-z0-9-]+$")
SIDES = ("tag", "untag")
ANY_TYPE = "*"
ENTRY_KEYS = {"tag", "untag", "requestKeys", "also", "alsoOn", "on", "byPath"}

# The tagging API's own namespace is no owning service: an ARN that names it is a resource of no service the API tags,
# so the file gives it no entry.
TAGGING_API_NAMESPACE = "tag"


# --------------------------------------------------------------------------- #
# Reading the vendored sources
# --------------------------------------------------------------------------- #
def _tagging_only(action: dict) -> bool:
    return bool(((action.get("Annotations") or {}).get("Properties") or {}).get("IsTaggingOnly"))


def exceptions_of(vendored: dict) -> dict[str, list[dict]]:
    """The vendored exceptions' records by kind."""
    found: dict[str, list[dict]] = {kind: [] for kind in fetch_tagging_api_exceptions.KINDS}
    for record in vendored["exceptions"]:
        found[record["kind"]].append(record)
    return found


def smithy_operations(service: dict, operations: list[dict]) -> dict[str, str]:
    """The operation a service of the Smithy models tags its resources with and the one it untags them with, by side:
    the one its `aws.api#tagEnabled` trait's `apiConfig` names, or else the specification's default, which a service
    whose trait disables the default operations does not have."""
    trait = service["tagEnabled"]
    named = trait.get("apiConfig") or {}
    found = {}
    for operation in operations:
        if operation["member"] in named:
            found[operation["side"]] = named[operation["member"]].split("#", 1)[1]
        elif not trait.get("disableDefaultOperations"):
            found[operation["side"]] = operation["default"]
    return found


def action_sides(permissions: dict, smithy: dict, exceptions: dict[str, list[dict]]) -> tuple[dict[str, str],
                                                                                              list[str]]:
    """The side of each action a vendored source gives one, and the actions the sources give both: the tagging API
    pages' examples, the operations of the Smithy models' services, and the `anyOf` and `notCandidate` records. A
    `candidate` record gives its action a side for its own type alone."""
    given: dict[str, set[str]] = {}
    for operation in permissions["operations"]:
        given.setdefault(operation["example"]["permissions"][1], set()).add(operation["side"])
    for service in smithy["services"]:
        for side, name in smithy_operations(service, smithy["operations"]).items():
            given.setdefault(f"{service['namespace']}:{name}", set()).add(side)
    for record in exceptions["anyOf"]:
        for action in record["actions"]:
            given.setdefault(action, set()).add(record["side"])
    for record in exceptions["notCandidate"]:
        for action in (record["action"], record["instead"]):
            given.setdefault(action, set()).add(record["side"])
    problems = [f"the vendored sources give {action} both sides, so which one it is a candidate for is not known"
                for action, sides in sorted(given.items()) if len(sides) > 1]
    return {action: next(iter(sides)) for action, sides in given.items() if len(sides) == 1}, problems


def tagging_operations(exceptions: dict[str, list[dict]], namespace: str) -> dict[str, str]:
    """The operation that tags the resources of a namespace authorized by method and the one that untags them, by
    side, as the `operation` records give them."""
    found = {record["side"]: record["operation"] for record in exceptions["operation"]
             if record["namespace"] == namespace}
    if set(found) != set(SIDES):
        raise ValueError(f"no operation record gives the operation that tags {namespace}'s resources and the one that "
                         f"untags them: add the pages that do to {_shown(EXCEPTIONS)}")
    return found


# --------------------------------------------------------------------------- #
# Reading the Service Reference
# --------------------------------------------------------------------------- #
def _documents_by_namespace(documents: list[dict]) -> dict[str, dict]:
    found = {}
    for document in documents:
        namespace = document.get("Name")
        if isinstance(namespace, str) and NAMESPACE_RE.match(namespace):
            found[namespace] = document
    return found


def entry_request_keys(entry: dict, type_keys: set[str], action_keys: Callable[[str], set[str]],
                       by_method: bool = False) -> dict[str, list[str]]:
    """Each action of an entry with the request-tag keys Floci gives it (`requestKeys`): those the reference lists for
    the action (`action_keys`) or for the entry's type (`type_keys`), but for an action a namespace authorized by
    method also needs, which is checked on the resource itself and takes its own action's alone. The sync reads the
    keys from the reference and the offline check from the vendored request keys, both through here."""
    sided = {*entry["tag"], *entry["untag"], *(action for path in (entry.get("byPath") or {}).values()
                                               for side in path.values() for action in side)}
    also = {action for side in (entry.get("also") or {}).values() for action in side}
    keys = {}
    for action in sorted(sided | also):
        given = action_keys(action) | (type_keys if action in sided or not by_method else set())
        listed = [key for key in REQUEST_TAG_KEYS if key in given]
        if listed:
            keys[action] = listed
    return keys


def _reference_keys(actions: dict[str, dict]) -> Callable[[str], set[str]]:
    """The condition keys the reference lists for an action of the namespace whose actions by name are `actions`."""
    return lambda action: set((actions.get(action.split(":", 1)[1]) or {}).get("ActionConditionKeys") or [])


def candidates(namespace: str, document: dict, sides: dict[str, str],
               kinds: set[str]) -> tuple[dict[str, dict[str, list[str]]], dict[str, list[str]], list[str]]:
    """Each type of `kinds` the reference lists a tagging-only action for: its tag and untag candidates, by the side
    each action has, or, where none of its actions has one, those actions (undecided); and the types whose actions
    have one only in part. A tagging-only action listed with no type is one of the type `*`, which a namespace has
    only where none of its tagging-only actions names a type."""
    listed: dict[str, list[str]] = {}
    for action in document.get("Actions") or []:
        if _tagging_only(action):
            for kind in [resource.get("Name") for resource in action.get("Resources") or []] or [ANY_TYPE]:
                listed.setdefault(kind, []).append(f"{namespace}:{action['Name']}")
    if set(listed) != {ANY_TYPE}:
        listed.pop(ANY_TYPE, None)
    by_type, undecided, problems = {}, {}, []
    for kind, actions in sorted(listed.items()):
        if kind != ANY_TYPE and kind not in kinds:
            continue
        unsided = sorted(action for action in actions if action not in sides)
        if len(unsided) == len(actions):
            undecided[kind] = unsided
        elif unsided:
            problems.append(f"{namespace} {kind} lists {unsided}, which no vendored source gives a side, beside "
                            f"{sorted(set(actions) - set(unsided))}: add the page that says which it is")
        else:
            by_type[kind] = {side: sorted(action for action in actions if sides[action] == side) for side in SIDES}
    return by_type, undecided, problems


def _type_keys(document: dict) -> dict[str, set[str]]:
    return {resource.get("Name"): set(resource.get("ConditionKeys") or []) for resource in document.get("Resources")
            or []}


def _with_keys(entry: dict, actions: dict[str, dict], type_keys: set[str]) -> dict:
    keys = entry_request_keys(entry, type_keys, _reference_keys(actions))
    if keys:
        entry["requestKeys"] = keys
    return entry


def vendored_also(permissions: dict, exceptions: dict[str, list[dict]]) -> dict[tuple[str, str, str], list[str]]:
    """Each action a type also needs, by namespace, type and side: those the vendored source's notes give, and those
    the `also` records give."""
    found: dict[tuple[str, str, str], list[str]] = {}
    for operation in permissions["operations"]:
        for also in operation["also"]:
            found.setdefault((also["namespace"], also["type"], operation["side"]), []).append(also["action"])
    for record in exceptions["also"]:
        for side in record["sides"]:
            found.setdefault((record["namespace"], record["type"], side), []).append(record["action"])
    return found


def method_types(authorized_by_method: dict[str, list[str]], resources_of: dict[str, dict | None],
                 arn_formats: dict[str, dict[str, str]], exceptions: dict[str, list[dict]]) -> dict[str, str]:
    """Each namespace authorized by HTTP method (`authorizedByMethod` in the authorized actions table), with the type of
    the resource its tagging and untagging operations (`tagging_operations`) are on, as the request resources table
    gives them (`operations`, `resources_of`): the one type both name, which the namespace's ARN formats must give."""
    found = {}
    for namespace, operations in sorted(authorized_by_method.items()):
        types = set()
        for operation in sorted(set(tagging_operations(exceptions, namespace).values())):
            if operation not in operations:
                raise ValueError(f"the authorized actions table does not give {namespace} {operation} as authorized by "
                                 f"method")
            given = [each["type"] for each in (resources_of.get(f"{namespace}:{operation}") or {}).get("resources")
                     or []]
            if not given:
                raise ValueError(f"the request resources table gives {namespace}'s {operation} no resource")
            types.update(given)
        if len(types) != 1:
            raise ValueError(f"the request resources table gives {namespace}'s tagging operations the resources "
                             f"{sorted(types)}, so which one it authorizes tagging on is not known")
        kind = next(iter(types))
        if kind not in arn_formats.get(namespace, {}):
            raise ValueError(f"the request resources table gives {namespace} no ARN format for {kind}")
        found[namespace] = kind
    return found


def methods_of(inputs: dict) -> dict[str, str]:
    """The namespaces authorized by method of `inputs` and their resource types (`method_types`)."""
    return method_types(inputs["authorizedByMethod"], inputs["operations"], inputs["arnFormats"],
                        exceptions_of(inputs["exceptions"]))


def _operations(routes: dict, client: str) -> dict[str, dict]:
    return dict((routes["models"].get(client) or {}).get("operations") or [])


def client_prefixes(routes: dict, client: str, other: str) -> set[str]:
    """The first path segments, as `/<segment>/`, that the routes of `client` use and those of `other` do not, the
    segment every route of a client starts with, its version (apigatewayv2's `/v2`), aside."""
    def segments(name: str) -> set[str]:
        paths = [[part for part in route["requestUri"].split("?")[0].split("/") if part]
                 for route in _operations(routes, name).values()]
        if paths and all(len(path) > 1 for path in paths) and len({path[0] for path in paths}) == 1:
            paths = [path[1:] for path in paths]
        return {path[0] for path in paths if path}
    return {f"/{segment}/" for segment in segments(client) - segments(other)}


def _authorizing(document: dict, operation: str) -> set[str]:
    return {f"{action.get('Service')}:{action.get('Name')}" for listed in document.get("Operations") or []
            if listed.get("Name") == operation for action in listed.get("AuthorizedActions") or []}


def _clients(document: dict, operation: str) -> set[str]:
    return {sdk.get("Name") for listed in document.get("Operations") or [] if listed.get("Name") == operation
            for sdk in listed.get("SDK") or []}


def other_clients(namespace: str, routes: dict, clients_of: dict[str, list[str]]) -> dict[str, str]:
    """The clients of a namespace authorized by method beside the one of its own name, by each path prefix naming
    their resources: each client iam-tag-on-create.json gives the namespace (`clients_of`), with every first path
    segment its routes in rest-routes.json use and the namespace's own client's do not (`client_prefixes`), such as
    apigatewayv2's `/apis/`, `/portals/` and `/portalproducts/`."""
    return {prefix: client for client in clients_of.get(namespace, []) if client != namespace
            for prefix in sorted(client_prefixes(routes, client, namespace))}


def by_method(routes: dict, arn_formats: dict[str, dict[str, str]], methods: dict[str, str],
              documents: dict[str, dict], exceptions: dict[str, list[dict]],
              also: dict[tuple[str, str, str], list[str]],
              clients_of: dict[str, list[str]]) -> tuple[dict[str, dict], list[str]]:
    """The namespaces authorized by method (`methods`, `method_types`), each with the method the routes of its
    clients' tagging and untagging operations (`tagging_operations`) use, by the path prefix naming that client's
    resources (`other_clients`), checked on the resource those operations are on, and what it also needs (`also`, by
    namespace, type and side), checked on the resource itself; and the problems with them: where `documents` hold the
    namespace, clients or an also the reference does not list for those operations."""
    found, problems = {}, []
    for namespace, kind in methods.items():
        clients = {"": namespace, **other_clients(namespace, routes, clients_of)}
        tagging = tagging_operations(exceptions, namespace)
        entry: dict = {"tag": [], "untag": [], "on": arn_formats[namespace][kind], "byPath": {}}
        for prefix, client in clients.items():
            operations = _operations(routes, client)
            methods = {}
            for side, operation in tagging.items():
                route = operations.get(operation)
                if not route or not route.get("method"):
                    raise ValueError(f"rest-routes.json gives {client} no {operation} route")
                methods[side] = [f"{namespace}:{route['method']}"]
            if prefix:
                entry["byPath"][prefix] = {side: actions for side, actions in methods.items()
                                           if actions != entry[side]}
            else:
                entry["tag"], entry["untag"] = methods["tag"], methods["untag"]
        extras = {side: sorted(set(also[(namespace, ANY_TYPE, side)])) for side in SIDES
                  if also.get((namespace, ANY_TYPE, side))}
        if extras:
            entry["also"] = extras
            entry["alsoOn"] = "arn"
        document = documents.get(namespace)
        if document is not None:
            listed = _clients(document, tagging["tag"])
            if listed != set(clients.values()):
                problems.append(f"the reference lists {namespace}'s {tagging['tag']} for the clients {sorted(listed)}, "
                                f"not {sorted(set(clients.values()))}, which it is read for")
            for action in sorted({a for side in extras.values() for a in side}):
                if not all(action in _authorizing(document, operation) for operation in tagging.values()):
                    problems.append(f"{namespace} also needs {action}, which the reference does not list for both its "
                                    f"{' and its '.join(tagging.values())}")
        actions = {action.get("Name"): action for action in (document or {}).get("Actions") or []}
        # An action it also needs is checked on the resource itself, so it takes the keys its own action lists.
        keys = entry_request_keys(entry, _type_keys(document or {}).get(kind) or set(), _reference_keys(actions),
                                  by_method=True)
        if keys:
            entry["requestKeys"] = keys
        found[namespace] = {ANY_TYPE: _ordered(entry)}
    return found, problems


def _ordered(entry: dict) -> dict:
    order = ("tag", "untag", "also", "alsoOn", "on", "byPath", "requestKeys")
    return {key: entry[key] for key in order if key in entry and entry[key] not in ({}, None)}


def _by_type_side(records: list[dict]) -> dict[tuple[str, str, str], list[dict]]:
    found: dict[tuple[str, str, str], list[dict]] = {}
    for record in records:
        found.setdefault((record["namespace"], record["type"], record["side"]), []).append(record)
    return found


def named_candidates(exceptions: dict[str, list[dict]]) -> dict[tuple[str, str, str], set[str]]:
    """The actions the `anyOf` and `candidate` records say each tag or untag a type, by namespace, type and side."""
    found: dict[tuple[str, str, str], set[str]] = {}
    for record in [*exceptions["anyOf"], *exceptions["candidate"]]:
        found.setdefault((record["namespace"], record["type"], record["side"]), set()).update(
            record.get("actions") or [record["action"]])
    return found


def build_namespaces(documents: list[dict], inputs: dict) -> tuple[dict[str, dict[str, dict]],
                                                                  dict[str, dict[str, list[str]]], list[str]]:
    """Every type of every namespace with a candidate, the types whose actions no vendored source gives a side, and the
    problems that stop a sync."""
    arn_formats, exceptions = inputs["arnFormats"], exceptions_of(inputs["exceptions"])
    by_namespace = _documents_by_namespace(documents)
    sides, problems = action_sides(inputs["permissions"], inputs["smithy"], exceptions)
    also = vendored_also(inputs["permissions"], exceptions)
    removed, added = _by_type_side(exceptions["notCandidate"]), _by_type_side(exceptions["candidate"])
    named = named_candidates(exceptions)
    methods = methods_of(inputs)
    result: dict[str, dict[str, dict]] = {}
    undecided: dict[str, dict[str, list[str]]] = {}
    for namespace in sorted(set(arn_formats) & set(by_namespace)):
        if namespace in methods or namespace == TAGGING_API_NAMESPACE:
            continue
        document = by_namespace[namespace]
        by_type, unsided, partly = candidates(namespace, document, sides, set(arn_formats[namespace]))
        problems += partly
        if unsided:
            undecided[namespace] = unsided
        actions = {action.get("Name"): action for action in document.get("Actions") or []}
        type_keys = _type_keys(document)
        for kind, entry in by_type.items():
            for side in SIDES:
                for record in removed.get((namespace, kind, side), []):
                    if record["action"] not in entry[side] or record["instead"] not in entry[side]:
                        problems.append(f"{record['url']} says {record['action']} is no {side} candidate of "
                                        f"{namespace} {kind}, {record['instead']} being one, but the reference gives "
                                        f"{entry[side]}")
                    entry[side] = [action for action in entry[side] if action != record["action"]]
                for record in added.get((namespace, kind, side), []):
                    action = actions.get(record["action"].split(":", 1)[1]) or {}
                    if not _tagging_only(action) or kind not in [r.get("Name") for r in action.get("Resources") or []]:
                        problems.append(f"{record['url']} makes {record['action']} a {side} candidate of {namespace} "
                                        f"{kind}, which the reference does not list as only tagging for it")
                    if record["action"] not in _authorizing(document, record["operation"]):
                        problems.append(f"{record['url']} says {record['operation']} needs {record['action']}, which "
                                        f"the reference does not list for it")
                    entry[side] = sorted({*entry[side], record["action"]})
                if len(entry[side]) > 1 and not set(entry[side]) <= named.get((namespace, kind, side), set()):
                    problems.append(f"{namespace} {kind} has several {side} candidates ({entry[side]}), not every "
                                    f"one of which an anyOf record names: add the page that says each does")
            extras = also_of(also, namespace, kind, entry)
            if extras:
                entry["also"] = extras
            if kind == ANY_TYPE:
                entry["on"] = "*"
            result.setdefault(namespace, {})[kind] = _ordered(_with_keys(entry, actions, type_keys.get(kind) or set()))
    entries, method_problems = by_method(inputs["routes"], arn_formats, methods, by_namespace, exceptions, also,
                                         inputs["tagOnCreate"].get("namespaces") or {})
    result.update(entries)
    return dict(sorted(result.items())), undecided, problems + method_problems


def also_of(also: dict[tuple[str, str, str], list[str]], namespace: str, kind: str, entry: dict) -> dict[str,
                                                                                                         list[str]]:
    """What the vendored sources say a type also needs (`also`), on each side its entry has a candidate for."""
    return {side: sorted(set(also[(namespace, kind, side)])) for side in SIDES
            if entry.get(side) and also.get((namespace, kind, side))}


def build(documents: list[dict], provenance: str, inputs: dict | None = None) -> tuple[dict, list[str]]:
    inputs = inputs or load_inputs()
    namespaces, undecided, problems = build_namespaces(documents, inputs)
    document = {
        "_source": {
            "generator": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "reference": provenance,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "inputs": [str(path.relative_to(REPO_ROOT)) for path in (REQUEST_RESOURCES, AUTHORIZED_ACTIONS,
                                                                       PERMISSIONS, SMITHY, EXCEPTIONS, REQUEST_KEYS,
                                                                       REST_ROUTES, TAG_ON_CREATE)],
            "note": "Each type's tag and untag candidates, any one of which will do, the actions it also needs, every "
                    "one, and the request-tag keys each action takes; and, undecided, each type whose tagging-only "
                    "actions no vendored source says tag or untag, with them. make iam-tagging-api-actions-verify "
                    "checks every entry against AWS.",
        },
        "namespaces": namespaces,
        "undecided": undecided,
    }
    return document, problems


# --------------------------------------------------------------------------- #
# Rendering and the gates
# --------------------------------------------------------------------------- #
def render(document: dict) -> str:
    """The file, each type's entry and each namespace's undecided types on a line of their own."""
    lines = ["{", f'  "_source": {json.dumps(document["_source"])},', '  "namespaces": {']
    namespaces = list(document["namespaces"].items())
    for index, (namespace, entries) in enumerate(namespaces):
        lines.append(f"    {json.dumps(namespace)}: {{")
        items = list(entries.items())
        for position, (kind, entry) in enumerate(items):
            comma = "," if position < len(items) - 1 else ""
            lines.append(f"      {json.dumps(kind)}: {json.dumps(entry)}{comma}")
        lines.append("    }" + ("," if index < len(namespaces) - 1 else ""))
    lines.append("  },")
    undecided = ",\n".join(f"    {json.dumps(namespace)}: {json.dumps(kinds)}"
                          for namespace, kinds in document["undecided"].items())
    lines += ['  "undecided": {', *([undecided] if undecided else []), "  }", "}"]
    return "\n".join(lines) + "\n"


def validate(document: dict) -> list[str]:
    """What makes the file unusable to the loader."""
    problems: list[str] = []
    if not isinstance(document, dict) or not isinstance(document.get("namespaces"), dict):
        return ["the file has no namespaces"]
    if not isinstance(document.get("undecided"), dict):
        problems.append("the file has no undecided")
    for namespace, entries in document["namespaces"].items():
        if namespace == TAGGING_API_NAMESPACE:
            problems.append(f"{namespace} is the tagging API's own namespace, which owns no taggable resource")
            continue
        if not NAMESPACE_RE.match(namespace) or not isinstance(entries, dict) or not entries:
            problems.append(f"{namespace} is no namespace with types")
            continue
        for kind, entry in entries.items():
            problems += _entry_problems(namespace, kind, entry)
    for namespace, kinds in (document.get("undecided") or {}).items():
        for kind, actions in (kinds.items() if isinstance(kinds, dict) else [("types", None)]):
            if not _actions_of(actions) or not actions:
                problems.append(f"undecided {namespace} {kind} gives no list of actions")
    return problems


def _actions_of(value: object) -> bool:
    return isinstance(value, list) and all(isinstance(a, str) and ACTION_RE.match(a) for a in value)


def _entry_problems(namespace: str, kind: str, entry: object) -> list[str]:
    where = f"{namespace} {kind}"
    if not isinstance(entry, dict) or set(entry) - ENTRY_KEYS:
        return [f"{where} is no entry of {sorted(ENTRY_KEYS)}"]
    problems = []
    for side in SIDES:
        if not _actions_of(entry.get(side)):
            problems.append(f"{where} gives no list of actions to {side}")
    if not entry.get("tag") and not entry.get("untag"):
        problems.append(f"{where} gives neither side an action")
    also = entry.get("also", {})
    if not isinstance(also, dict) or set(also) - set(SIDES) or not all(_actions_of(v) and v for v in also.values()):
        problems.append(f"{where} gives no actions by side as also")
    keys = entry.get("requestKeys", {})
    if not isinstance(keys, dict) or not all(ACTION_RE.match(action) and isinstance(listed, list) and listed
                                             and set(listed) <= set(REQUEST_TAG_KEYS)
                                             for action, listed in keys.items()):
        problems.append(f"{where} gives request keys other than {list(REQUEST_TAG_KEYS)}")
    if "on" in entry and not (entry["on"] == "*" or isinstance(entry["on"], str) and entry["on"].startswith("arn:")):
        problems.append(f"{where} is checked on neither * nor an ARN format")
    if "alsoOn" in entry and (entry["alsoOn"] != "arn" or not entry.get("also")):
        problems.append(f"{where} checks its also on something other than arn, or has no also")
    by_path = entry.get("byPath", {})
    if not isinstance(by_path, dict) or not all(isinstance(prefix, str) and prefix.startswith("/")
                                                and isinstance(sides, dict) and sides
                                                and set(sides) <= set(SIDES)
                                                and all(_actions_of(v) and v for v in sides.values())
                                                for prefix, sides in by_path.items()):
        problems.append(f"{where} gives no actions by side for each path prefix")
    return problems


def load_inputs() -> dict:
    """The vendored files the file is derived from and checked against, by name."""
    request_resources = json.loads(REQUEST_RESOURCES.read_text(encoding="utf-8"))
    return {"arnFormats": request_resources["arnFormats"],
            "operations": request_resources["operations"],
            "authorizedByMethod": json.loads(AUTHORIZED_ACTIONS.read_text(encoding="utf-8"))["authorizedByMethod"],
            "permissions": json.loads(PERMISSIONS.read_text(encoding="utf-8")),
            "routes": json.loads(REST_ROUTES.read_text(encoding="utf-8")),
            "tagOnCreate": json.loads(TAG_ON_CREATE.read_text(encoding="utf-8")),
            "smithy": json.loads(SMITHY.read_text(encoding="utf-8")),
            "requestKeys": json.loads(REQUEST_KEYS.read_text(encoding="utf-8")),
            "exceptions": json.loads(EXCEPTIONS.read_text(encoding="utf-8"))}


def derive(document: dict, inputs: dict | None = None) -> list[str]:
    """What the file takes from the vendored sources and tables (`inputs`, `load_inputs`) and is no longer what they
    give, and the examples of the tagging API's pages it does not bear out."""
    inputs = inputs or load_inputs()
    arn_formats, permissions, exceptions = (inputs["arnFormats"], inputs["permissions"],
                                            exceptions_of(inputs["exceptions"]))
    sides, problems = action_sides(permissions, inputs["smithy"], exceptions)
    namespaces, undecided = document["namespaces"], document["undecided"]
    methods = methods_of(inputs)
    also = vendored_also(permissions, exceptions)
    for namespace, kinds in [*namespaces.items(), *undecided.items()]:
        for kind in kinds:
            if kind != ANY_TYPE and kind not in arn_formats.get(namespace, {}):
                problems.append(f"{namespace} {kind} is no type the request resources table gives: run make "
                                f"iam-tagging-api-actions-sync")
    for kind_of_record in fetch_tagging_api_exceptions.KINDS:
        for record in exceptions[kind_of_record]:
            kind = record.get("type")
            if kind not in (None, ANY_TYPE) and kind not in arn_formats.get(record["namespace"], {}):
                problems.append(f"{record['url']} gives {record['namespace']} the type {kind}, which the request "
                                f"resources table does not")
    for namespace, kinds in undecided.items():
        for kind, actions in kinds.items():
            if kind in (namespaces.get(namespace) or {}):
                problems.append(f"{namespace} {kind} is undecided but has an entry")
            sided = sorted(action for action in actions if action in sides)
            if sided:
                problems.append(f"{namespace} {kind} is undecided, but the vendored sources give {sided} a side: run "
                                f"make iam-tagging-api-actions-sync")
    entries, method_problems = by_method(inputs["routes"], arn_formats, methods, {}, exceptions, also,
                                         inputs["tagOnCreate"].get("namespaces") or {})
    problems += method_problems
    for namespace, given in entries.items():
        held = {kind: {key: value for key, value in entry.items() if key != "requestKeys"}
                for kind, entry in (namespaces.get(namespace) or {}).items()}
        if held != {kind: {key: value for key, value in entry.items() if key != "requestKeys"}
                    for kind, entry in given.items()}:
            problems.append(f"{namespace} is not what its ARN formats, rest-routes.json and the vendored records give")
    added = _by_type_side(exceptions["candidate"])
    for (namespace, kind, side), records in sorted(added.items()):
        for record in records:
            if record["action"] not in ((namespaces.get(namespace) or {}).get(kind) or {}).get(side, []):
                problems.append(f"{namespace} {kind} {side} does not give {record['action']}, as {record['url']} says")
    for (namespace, kind, side), records in sorted(_by_type_side(exceptions["notCandidate"]).items()):
        for record in records:
            if record["action"] in ((namespaces.get(namespace) or {}).get(kind) or {}).get(side, []):
                problems.append(f"{namespace} {kind} {side} gives {record['action']}, which {record['url']} says it is "
                                f"not")
    named = named_candidates(exceptions)
    for namespace, kinds in namespaces.items():
        for kind, entry in kinds.items():
            wanted = also_of(also, namespace, kind, entry)
            if (entry.get("also") or {}) != wanted:
                problems.append(f"{namespace} {kind} also needs {entry.get('also') or {}}, not {wanted}, which the "
                                f"vendored sources give")
            if namespace in methods:
                continue
            for side in SIDES:
                records = named.get((namespace, kind, side), set())
                if len(entry[side]) > 1 and not set(entry[side]) <= records:
                    problems.append(f"{namespace} {kind} has several {side} candidates, not every one of which an "
                                    f"anyOf record names")
                problems += [f"{namespace} {kind} gives {action} to {side}, a side no vendored source gives it"
                             for action in entry[side] if sides.get(action) != side and action not in {
                                 record["action"] for record in added.get((namespace, kind, side), [])}]
    problems += request_key_problems(namespaces, inputs["requestKeys"], methods)
    for operation in permissions["operations"]:
        example = operation["example"]
        needed = example["permissions"][1]
        entry = (namespaces.get(example["namespace"]) or {}).get(example["type"]) or {}
        if needed not in entry.get(operation["side"], []):
            problems.append(f"{example['namespace']} {example['type']} does not give {needed} to "
                            f"{operation['side']}, which the {operation['operation']} page's example needs")
    return problems


def _entry_actions(entry: dict) -> set[str]:
    return {*entry.get("tag", []), *entry.get("untag", []),
            *(action for side in (entry.get("also") or {}).values() for action in side),
            *(action for path in (entry.get("byPath") or {}).values() for side in path.values() for action in side)}


def request_key_problems(namespaces: dict[str, dict[str, dict]], vendored: dict, methods: dict[str, str]) -> list[str]:
    """Each entry whose `requestKeys` are not, in full, what the vendored request keys give its actions and type
    (`entry_request_keys`), so a key dropped from or added to an action fails the offline check; and each
    entry naming an action whose keys are not vendored. A namespace authorized by method (`methods`) takes the keys of
    the type its tagging operations are on."""
    listed, typed = vendored["actions"], vendored["types"]
    problems = []
    for namespace, kinds in namespaces.items():
        for kind, entry in kinds.items():
            unlisted = sorted(_entry_actions(entry) - set(listed))
            if unlisted:
                problems.append(f"{namespace} {kind} names {unlisted}, whose request keys "
                                f"{_shown(REQUEST_KEYS)} does not hold: run "
                                f"tools/aws/fetch_tagging_api_request_keys.py")
                continue
            type_keys = set(((typed.get(namespace) or {}).get(methods.get(namespace, kind))) or [])
            wanted = entry_request_keys(entry, type_keys, lambda action: set(listed[action]),
                                        by_method=namespace in methods)
            given = entry.get("requestKeys") or {}
            if given != wanted:
                problems.append(f"{namespace} {kind} gives the request keys {given}, not {wanted}, which the Service "
                                f"Reference lists for its actions and its type ({_shown(REQUEST_KEYS)})")
    return problems


def verify_against(vendored: dict, upstream: dict) -> tuple[list[str], list[str]]:
    """What the file gives and the reference does not, and the types the reference has given actions since."""
    untrue, added = [], []
    for key in ("namespaces", "undecided"):
        for namespace, kinds in vendored[key].items():
            for kind, entry in kinds.items():
                actual = (upstream[key].get(namespace) or {}).get(kind)
                if actual != entry:
                    untrue.append(f"AWS gives {namespace} {kind} {actual} in {key}, not {entry}")
    for key in ("namespaces", "undecided"):
        for namespace, kinds in upstream[key].items():
            added += [f"{namespace} {kind}" for kind in kinds if not any(
                kind in (vendored[held].get(namespace) or {}) for held in ("namespaces", "undecided"))]
    return untrue, added


def _shown(path: Path) -> Path:
    try:
        return path.resolve().relative_to(REPO_ROOT)
    except ValueError:
        return path


def _counted(document: dict) -> str:
    types, undecided = (sum(len(kinds) for kinds in document[key].values()) for key in ("namespaces", "undecided"))
    return f"{types} types over {len(document['namespaces'])} namespaces, {undecided} undecided"


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--check", action="store_true", help="offline: what the file derives from vendored inputs")
    parser.add_argument("--verify", action="store_true", help="online: every entry matches AWS")
    parser.add_argument("--source-dir", type=Path, default=None,
                        help="read saved <service>.json reference files instead of fetching them")
    parser.add_argument("--output", type=Path, default=OUTPUT, help=argparse.SUPPRESS)
    args = parser.parse_args(argv)

    if args.check or args.verify:
        if not args.output.exists():
            print(f"error: {args.output} does not exist", file=sys.stderr)
            return 1
        document = json.loads(args.output.read_text(encoding="utf-8"))
        problems = validate(document)
        if not problems:
            problems = derive(document)
        for problem in problems:
            print(f"error: {problem}", file=sys.stderr)
        if problems:
            return 1
        if args.check:
            print(f"{_shown(args.output)} is well-formed and matches its vendored inputs ({_counted(document)})")
            return 0
        try:
            documents, provenance = fetch_references(args.source_dir)
            upstream, build_problems = build(documents, provenance)
            sources = []
            if args.source_dir is None:
                stale = fetch_tagging_api_permissions.stale(json.loads(PERMISSIONS.read_text(encoding="utf-8")),
                                                            *fetch_tagging_api_permissions.fetch_all())
                if stale:
                    sources.append(f"{_shown(PERMISSIONS)} no longer says what its pages do: run "
                                   f"tools/aws/fetch_tagging_api_permissions.py")
        except (OSError, ValueError) as e:
            print(f"error: could not read the Service Reference or a page of the vendored source ({e})",
                  file=sys.stderr)
            return 2
        untrue, added = verify_against(document, upstream)
        untrue += build_problems + sources
        for claim in untrue:
            print(f"error: {claim}", file=sys.stderr)
        if untrue:
            print(f"error: {len(untrue)} vendored entr(y/ies) do not hold upstream.", file=sys.stderr)
            return 1
        if added:
            print(f"{_shown(args.output)}: every entry verified. AWS has since given {len(added)} more types tagging "
                  f"actions, so the file is incomplete but not wrong (run without --verify to refresh): "
                  f"{', '.join(added[:10])}{'...' if len(added) > 10 else ''}")
        else:
            print(f"{_shown(args.output)}: every entry verified against {provenance} ({_counted(document)}).")
        return 0

    try:
        documents, provenance = fetch_references(args.source_dir)
        document, problems = build(documents, provenance)
    except (OSError, ValueError) as e:
        print(f"error: {e}", file=sys.stderr)
        return 2
    problems += validate(document) or derive(document)
    for problem in problems:
        print(f"error: {problem}", file=sys.stderr)
    if problems:
        return 1
    args.output.write_text(render(document), encoding="utf-8")
    print(f"wrote {_shown(args.output)} ({_counted(document)}, from {provenance})")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
