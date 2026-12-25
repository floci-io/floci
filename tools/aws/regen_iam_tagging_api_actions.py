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

A type's tagging actions are the ones the Service Reference marks as only tagging (`IsTaggingOnly`) and lists for the
type. The reference does not say whether one tags or untags, so an action takes its side from the vendored sources that
say it (`action_sides`), and from nothing else:

- the example of each of the tagging API's own pages: "to tag an Amazon EC2 instance", `ec2:CreateTags`;
- AWS's Smithy API models (tools/aws/sources/smithy-tagging-operations.json, which
  tools/aws/fetch_smithy_tagging_operations.py copies): the operations that tag and untag the resources of a service
  with the `aws.api#tagEnabled` trait, those the trait names or, where it names none and does not disable them, the
  default ones the Smithy specification names.

A type with an action no vendored source gives a side is listed with those actions in `undecided`: Floci checks a write
on it for the `tag:` permission alone, as it does for a type or namespace the reference lists no tagging action for.
That is the rule for every type whose side AWS's pages do not give in a form the vendored sources read without a word
list of ours, among them the buckets of S3, the log groups of CloudWatch Logs and the streams of Kinesis, whose
tagging actions their service's pages word each in its own way. A namespace whose tagging actions name no resource type
at all, as Cloud Map's do, has them there under the type `*`.

Each side of an entry is one action, which on its own lets the caller tag or untag that resource through the service's
own API, so allowing it never lets the tagging API reach further than the service's API does. `requestKeys` gives each
action the request-tag keys the reference lists for it or for the type (`aws:RequestTag/${TagKey}`, `aws:TagKeys`;
tools/aws/sources/tagging-api-request-keys.json, which tools/aws/fetch_tagging_api_request_keys.py copies), which Floci
gives that action alone: the tags of a TagResources request, and the keys an UntagResources request removes as
`aws:TagKeys`. A type that needs more than that stops the sync, as no entry says it: one with several actions on a side,
since no vendored source says each does alone, one a tagging API page says also needs another action ("to tag an Amazon
S3 bucket, you must also have the s3:GetBucketTagging permission"), and `*`, whose actions are checked on no ARN.

The Service Reference is live rather than a pinned dependency, so the gates split as the other IAM tables' do:

- `--check` is offline. The file must be well-formed; every type must still be one the request resources table gives
  and need no more than its entry says; every action must be one a vendored source gives that side, and no action of an
  `undecided` type may have a side; every entry's `requestKeys` must be, in full, what the request-tag keys vendored for
  its actions and its type give (`request_key_problems`); and the tagging API pages' examples must hold (EC2's instance
  needs `ec2:CreateTags` and `ec2:DeleteTags`).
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
import fetch_tagging_api_permissions
import fetch_tagging_api_request_keys
from regen_iam_authorized_actions import fetch_references

REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "src/main/resources/aws/iam-tagging-api-actions.json"
REQUEST_RESOURCES = REPO_ROOT / "src/main/resources/aws/iam-request-resources.json"
PERMISSIONS = fetch_tagging_api_permissions.OUTPUT
SMITHY = fetch_smithy_tagging_operations.OUTPUT
REQUEST_KEYS = fetch_tagging_api_request_keys.OUTPUT

REQUEST_TAG_KEYS = fetch_tagging_api_request_keys.REQUEST_TAG_KEYS
ACTION_RE = re.compile(r"^[a-z0-9-]+:[A-Za-z0-9]+$")
NAMESPACE_RE = re.compile(r"^[a-z0-9-]+$")
SIDES = ("tag", "untag")
ANY_TYPE = "*"
ENTRY_KEYS = {*SIDES, "requestKeys"}

# The tagging API's own namespace is no owning service: an ARN that names it is a resource of no service the API tags,
# so the file gives it no entry.
TAGGING_API_NAMESPACE = "tag"


# --------------------------------------------------------------------------- #
# Reading the vendored sources
# --------------------------------------------------------------------------- #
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


def action_sides(permissions: dict, smithy: dict) -> tuple[dict[str, str], list[str]]:
    """The side of each action a vendored source gives one, and the actions the sources give both: the tagging API
    pages' examples and the operations of the Smithy models' services."""
    given: dict[str, set[str]] = {}
    for operation in permissions["operations"]:
        given.setdefault(operation["example"]["permissions"][1], set()).add(operation["side"])
    for service in smithy["services"]:
        for side, name in smithy_operations(service, smithy["operations"]).items():
            given.setdefault(f"{service['namespace']}:{name}", set()).add(side)
    problems = [f"the vendored sources give {action} both sides, so which one it takes is not known"
                for action, sides in sorted(given.items()) if len(sides) > 1]
    return {action: next(iter(sides)) for action, sides in given.items() if len(sides) == 1}, problems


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


def entry_request_keys(entry: dict, type_keys: set[str],
                       action_keys: Callable[[str], set[str]]) -> dict[str, list[str]]:
    """Each action of an entry with the request-tag keys Floci gives it (`requestKeys`): those the reference lists for
    the action (`action_keys`) or for the entry's type (`type_keys`). The sync reads the keys from the reference and the
    offline check from the vendored request keys, both through here."""
    keys = {}
    for action in sorted(_entry_actions(entry)):
        listed = [key for key in REQUEST_TAG_KEYS if key in action_keys(action) | type_keys]
        if listed:
            keys[action] = listed
    return keys


def _entry_actions(entry: dict) -> set[str]:
    return {entry[side] for side in SIDES if side in entry}


def _reference_keys(actions: dict[str, dict]) -> Callable[[str], set[str]]:
    """The condition keys the reference lists for an action of the namespace whose actions by name are `actions`."""
    return lambda action: set((actions.get(action.split(":", 1)[1]) or {}).get("ActionConditionKeys") or [])


def tagging_actions(namespace: str, document: dict, sides: dict[str, str],
                    kinds: set[str]) -> tuple[dict[str, dict[str, str]], dict[str, list[str]], list[str]]:
    """Each type of `kinds` the reference lists a tagging-only action for: its action on each side, by the side each
    action has, or, where an action of it has none, the actions that have none (undecided); and the problems with a type
    of several actions on a side. A tagging-only action listed with no type is one of the type `*`, which a namespace
    has only where none of its tagging-only actions names a type."""
    listed: dict[str, list[str]] = {}
    for action in fetch_tagging_api_request_keys.tagging_only(document):
        for kind in [resource.get("Name") for resource in action.get("Resources") or []] or [ANY_TYPE]:
            listed.setdefault(kind, []).append(f"{namespace}:{action['Name']}")
    if set(listed) != {ANY_TYPE}:
        listed.pop(ANY_TYPE, None)
    by_type, undecided, problems = {}, {}, []
    for kind, actions in sorted(listed.items()):
        if kind != ANY_TYPE and kind not in kinds:
            continue
        unsided = sorted(action for action in actions if action not in sides)
        if unsided:
            undecided[kind] = unsided
            continue
        by_side = {side: sorted(action for action in actions if sides[action] == side) for side in SIDES}
        problems += [f"{namespace} {kind} has several {side} actions ({found}), which no vendored source says each "
                     f"does alone" for side, found in by_side.items() if len(found) > 1]
        by_type[kind] = {side: found[0] for side, found in by_side.items() if found}
    return by_type, undecided, problems


def _type_keys(document: dict) -> dict[str, set[str]]:
    return {resource.get("Name"): set(resource.get("ConditionKeys") or []) for resource in document.get("Resources")
            or []}


def build_namespaces(documents: list[dict], inputs: dict) -> tuple[dict[str, dict[str, dict]],
                                                                  dict[str, dict[str, list[str]]], list[str]]:
    """Every type of every namespace with an action on a side, the types whose actions no vendored source gives a side,
    and the problems that stop a sync."""
    arn_formats = inputs["arnFormats"]
    by_namespace = _documents_by_namespace(documents)
    sides, problems = action_sides(inputs["permissions"], inputs["smithy"])
    result: dict[str, dict[str, dict]] = {}
    undecided: dict[str, dict[str, list[str]]] = {}
    for namespace in sorted(set(arn_formats) & set(by_namespace)):
        if namespace == TAGGING_API_NAMESPACE:
            continue
        document = by_namespace[namespace]
        by_type, unsided, partly = tagging_actions(namespace, document, sides, set(arn_formats[namespace]))
        problems += partly
        if unsided:
            undecided[namespace] = unsided
        actions = {action.get("Name"): action for action in document.get("Actions") or []}
        type_keys = _type_keys(document)
        for kind, entry in by_type.items():
            keys = entry_request_keys(entry, type_keys.get(kind) or set(), _reference_keys(actions))
            result.setdefault(namespace, {})[kind] = {**entry, **({"requestKeys": keys} if keys else {})}
    return result, undecided, problems


def build(documents: list[dict], provenance: str, inputs: dict | None = None) -> tuple[dict, list[str]]:
    inputs = inputs or load_inputs()
    namespaces, undecided, problems = build_namespaces(documents, inputs)
    document = {
        "_source": {
            "generator": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "reference": provenance,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "inputs": [str(path.relative_to(REPO_ROOT)) for path in (REQUEST_RESOURCES, PERMISSIONS, SMITHY,
                                                                       REQUEST_KEYS)],
            "note": "The action that tags and the one that untags each type, with the request-tag keys each takes; and, "
                    "undecided, each type whose tagging-only actions no vendored source says tag or untag, with them. "
                    "make iam-tagging-api-actions-verify checks every entry against AWS.",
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
    actions = [entry[side] for side in SIDES if side in entry]
    problems = [] if actions and _actions_of(actions) else [f"{where} gives no action to tag or untag it with"]
    keys = entry.get("requestKeys", {})
    if not isinstance(keys, dict) or not all(ACTION_RE.match(action) and isinstance(listed, list) and listed
                                             and set(listed) <= set(REQUEST_TAG_KEYS)
                                             for action, listed in keys.items()):
        problems.append(f"{where} gives request keys other than {list(REQUEST_TAG_KEYS)}")
    return problems


def load_inputs() -> dict:
    """The vendored files the file is derived from and checked against, by name."""
    return {"arnFormats": json.loads(REQUEST_RESOURCES.read_text(encoding="utf-8"))["arnFormats"],
            "permissions": json.loads(PERMISSIONS.read_text(encoding="utf-8")),
            "smithy": json.loads(SMITHY.read_text(encoding="utf-8")),
            "requestKeys": json.loads(REQUEST_KEYS.read_text(encoding="utf-8"))}


def derive(document: dict, inputs: dict | None = None) -> list[str]:
    """What the file takes from the vendored sources and tables (`inputs`, `load_inputs`) and is no longer what they
    give, and the examples of the tagging API's pages it does not bear out."""
    inputs = inputs or load_inputs()
    arn_formats, permissions = inputs["arnFormats"], inputs["permissions"]
    sides, problems = action_sides(permissions, inputs["smithy"])
    namespaces, undecided = document["namespaces"], document["undecided"]
    problems += [f"{namespace}'s tagging actions name no type, so they are checked on no ARN, which an entry does not "
                 f"say" for namespace, kinds in namespaces.items() if ANY_TYPE in kinds]
    problems += [f"{namespace} {kind} is no type the request resources table gives: run make "
                 f"iam-tagging-api-actions-sync" for namespace, kinds in [*namespaces.items(), *undecided.items()]
                 for kind in kinds if kind != ANY_TYPE and kind not in arn_formats.get(namespace, {})]
    for namespace, kinds in undecided.items():
        for kind, actions in kinds.items():
            if kind in (namespaces.get(namespace) or {}):
                problems.append(f"{namespace} {kind} is undecided but has an entry")
            sided = sorted(action for action in actions if action in sides)
            if sided:
                problems.append(f"{namespace} {kind} is undecided, but the vendored sources give {sided} a side: run "
                                f"make iam-tagging-api-actions-sync")
    for namespace, kinds in namespaces.items():
        for kind, entry in kinds.items():
            problems += [f"{namespace} {kind} gives {entry[side]} to {side}, a side no vendored source gives it"
                         for side in SIDES if side in entry and sides.get(entry[side]) != side]
    problems += request_key_problems(namespaces, inputs["requestKeys"])
    for operation in permissions["operations"]:
        problems += [f"{also['namespace']} {also['type']} also needs {also['action']} to {operation['side']}, as the "
                     f"{operation['operation']} page says, which an entry does not say" for also in operation["also"]
                     if operation["side"] in (namespaces.get(also["namespace"]) or {}).get(also["type"], {})]
        example = operation["example"]
        needed = example["permissions"][1]
        entry = (namespaces.get(example["namespace"]) or {}).get(example["type"]) or {}
        if entry.get(operation["side"]) != needed:
            problems.append(f"{example['namespace']} {example['type']} does not give {needed} to "
                            f"{operation['side']}, which the {operation['operation']} page's example needs")
    return problems


def request_key_problems(namespaces: dict[str, dict[str, dict]], vendored: dict) -> list[str]:
    """Each entry whose `requestKeys` are not, in full, what the vendored request keys give its actions and type
    (`entry_request_keys`), so a key dropped from or added to an action fails the offline check; and each
    entry naming an action whose keys are not vendored."""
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
            wanted = entry_request_keys(entry, set((typed.get(namespace) or {}).get(kind) or []),
                                        lambda action: set(listed[action]))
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
