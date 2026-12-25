#!/usr/bin/env python3
"""Vendor the request-tag keys the Service Reference lists for the actions and types of the tagging API action table
into tools/aws/sources/tagging-api-request-keys.json, a source of that table.

A TagResources or UntagResources check of a resource carries the request's tags as `aws:RequestTag/${TagKey}` and
`aws:TagKeys` only where the Service Reference lists the key for the action or for the resource's type. This script
copies which it lists (`REQUEST_TAG_KEYS`, the two keys as src/main/resources/aws/iam-global-condition-keys.json gives
them, as Floci reads them), from the document of each namespace that table can have an entry of (`namespaces`):

- `actions`: for each action the reference marks as only tagging (`IsTaggingOnly`), none among them;
- `types`: for each resource type that lists any.

An entry takes its actions from the ones a vendored source gives a side (`action_sides`), so no other namespace's keys
are read or vendored. The tagging API action generator's offline check derives every entry's `requestKeys` from these,
and its online one compares them with the documents it reads.

Run from anywhere in the repo:
    python3 tools/aws/fetch_tagging_api_request_keys.py           # rewrite the vendored file
    python3 tools/aws/fetch_tagging_api_request_keys.py --verify  # online: the file still says what the reference does
"""
from __future__ import annotations

import json
import sys
from datetime import datetime, timezone
from pathlib import Path

import fetch_smithy_tagging_operations
import fetch_tagging_api_permissions
import vendored_sources
from fetch_eks_conditions import fetch_url

SERVICE = "https://servicereference.us-east-1.amazonaws.com/v1/{namespace}/{namespace}.json"
REPO_ROOT = Path(__file__).resolve().parents[2]
REQUEST_RESOURCES = REPO_ROOT / "src/main/resources/aws/iam-request-resources.json"
GLOBAL_KEYS = REPO_ROOT / "src/main/resources/aws/iam-global-condition-keys.json"
PERMISSIONS = fetch_tagging_api_permissions.OUTPUT
SMITHY = fetch_smithy_tagging_operations.OUTPUT
OUTPUT = REPO_ROOT / "tools/aws/sources/tagging-api-request-keys.json"
# What --verify compares, the file's date aside.
FIELDS = ("actions", "types")
# The variable the Service Reference spells the key of a tag with in the keys it lists.
TAG_KEY_VARIABLE = "${TagKey}"


def request_tag_keys(source: Path | None = None) -> tuple[str, str]:
    """The condition keys of a request's tags, in the order the tagging API action table lists them, as the global
    condition key table gives them: the key of each tag the request carries, which the table gives under its prefix
    (`tagKeyPrefix`), as the Service Reference spells it, and the key of the tag keys it carries."""
    keys = json.loads((source or GLOBAL_KEYS).read_text(encoding="utf-8"))["keys"]
    named = {entry.get("valueFrom"): (name, entry) for name, entry in keys.items()}
    return named["requestTag"][1]["tagKeyPrefix"] + TAG_KEY_VARIABLE, named["requestTagKeys"][0]


REQUEST_TAG_KEYS = request_tag_keys()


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


def namespaces() -> list[str]:
    """The namespaces with an action a vendored source gives a side, of those the request resources table gives ARN
    formats for: the only ones the tagging API action table can have an entry of."""
    mapped = json.loads(REQUEST_RESOURCES.read_text(encoding="utf-8"))["arnFormats"]
    sides, _ = action_sides(json.loads(PERMISSIONS.read_text(encoding="utf-8")),
                            json.loads(SMITHY.read_text(encoding="utf-8")))
    return sorted({action.split(":", 1)[0] for action in sides} & set(mapped))


def request_keys(documents: dict[str, dict]) -> dict:
    """The request-tag keys (`REQUEST_TAG_KEYS`) the Service Reference lists for each tagging-only action, none among
    them, and for each resource type of `documents` that lists any. The table gives an action the keys it or its type
    lists, and the generator's offline check compares each entry's `requestKeys` with these."""
    actions: dict[str, list[str]] = {}
    types: dict[str, dict[str, list[str]]] = {}
    for namespace, document in sorted(documents.items()):
        for action in tagging_only(document):
            actions[f"{namespace}:{action['Name']}"] = _listed(action.get("ActionConditionKeys"))
        for resource in document.get("Resources") or []:
            found = _listed(resource.get("ConditionKeys"))
            if found:
                types.setdefault(namespace, {})[resource["Name"]] = found
    return {"actions": actions, "types": types}


def _listed(keys: list[str] | None) -> list[str]:
    return [key for key in REQUEST_TAG_KEYS if key in (keys or [])]


def tagging_only(document: dict) -> list[dict]:
    """The actions a Service Reference document marks as only tagging, in the order of their names."""
    return sorted((action for action in document.get("Actions") or []
                   if ((action.get("Annotations") or {}).get("Properties") or {}).get("IsTaggingOnly")),
                  key=lambda action: action["Name"])


def stale(vendored: dict, documents: dict[str, dict]) -> bool:
    """Whether the Service Reference's `documents`, by namespace, now list other keys than the vendored file, its date
    aside. A namespace the file is to hold and `documents` does not have lists none."""
    built = request_keys({namespace: documents.get(namespace, {}) for namespace in namespaces()})
    return vendored_sources.stale(vendored, built, FIELDS)


def read_all(fetch) -> dict[str, str]:
    """The Service Reference document of each of `namespaces`, by URL."""
    return {url: fetch(url) for url in (SERVICE.format(namespace=namespace) for namespace in namespaces())}


def build(fetch) -> dict:
    documents = {namespace: json.loads(fetch(SERVICE.format(namespace=namespace))) for namespace in namespaces()}
    return {
        "_source": {
            "pages": [SERVICE.format(namespace="{namespace}")],
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The request-tag keys the Service Reference lists for each tagging-only action and for each "
                    "resource type listing any.",
        },
        **request_keys(documents),
    }


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, read_all, FIELDS, fetch, build,
                                "the Service Reference", "iam-tagging-api-actions-sync",
                                lambda built: f"{len(built['actions'])} actions, {len(built['types'])} namespaces' "
                                              f"types")


if __name__ == "__main__":
    sys.exit(main())
