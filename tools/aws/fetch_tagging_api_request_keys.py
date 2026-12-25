#!/usr/bin/env python3
"""Vendor the request-tag keys the Service Reference lists for the actions and types of the tagging API action table
into tools/aws/sources/tagging-api-request-keys.json, a source of that table.

A TagResources or UntagResources check of a resource carries the request's tags as `aws:RequestTag/${TagKey}` and
`aws:TagKeys` only where the Service Reference lists the key for the action or for the resource's type. This script
copies which it lists (`REQUEST_TAG_KEYS`, the two keys as src/main/resources/aws/iam-global-condition-keys.json gives
them, as Floci reads them), from the document of each namespace the request resources table gives ARN formats for
(`arnFormats` in src/main/resources/aws/iam-request-resources.json):

- `actions`: for each action the table may name, none among them: every action the reference marks as only tagging
  (`IsTaggingOnly`), every action tools/aws/sources/tagging-api-permissions.json or
  tools/aws/sources/tagging-api-exceptions.json says a type also needs, and every action of a namespace authorized by
  HTTP method (`authorizedByMethod` in src/main/resources/aws/iam-authorized-actions.json);
- `types`: for each resource type that lists any.

The tagging API action generator's offline check derives every entry's `requestKeys` from them.

Run from anywhere in the repo:
    python3 tools/aws/fetch_tagging_api_request_keys.py           # rewrite the vendored file
    python3 tools/aws/fetch_tagging_api_request_keys.py --verify  # online: the file still says what the reference does
"""
from __future__ import annotations

import json
import sys
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_eks_conditions import fetch_url

SERVICE = "https://servicereference.us-east-1.amazonaws.com/v1/{namespace}/{namespace}.json"
REPO_ROOT = Path(__file__).resolve().parents[2]
REQUEST_RESOURCES = REPO_ROOT / "src/main/resources/aws/iam-request-resources.json"
GLOBAL_KEYS = REPO_ROOT / "src/main/resources/aws/iam-global-condition-keys.json"
AUTHORIZED_ACTIONS = REPO_ROOT / "src/main/resources/aws/iam-authorized-actions.json"
# The vendored sources naming the actions a type also needs, whose request-tag keys this file holds too.
PERMISSIONS = REPO_ROOT / "tools/aws/sources/tagging-api-permissions.json"
EXCEPTIONS = REPO_ROOT / "tools/aws/sources/tagging-api-exceptions.json"
OUTPUT = REPO_ROOT / "tools/aws/sources/tagging-api-request-keys.json"
# What --verify compares, the file's date aside.
FIELDS = ("actions", "types")
# The variable the Service Reference spells the key of a tag with in the keys it lists.
TAG_KEY_VARIABLE = "${TagKey}"
WORKERS = 8


def request_tag_keys(source: Path | None = None) -> tuple[str, str]:
    """The condition keys of a request's tags, in the order the tagging API action table lists them, as the global
    condition key table gives them: the key of each tag the request carries, which the table gives under its prefix
    (`tagKeyPrefix`), as the Service Reference spells it, and the key of the tag keys it carries."""
    keys = json.loads((source or GLOBAL_KEYS).read_text(encoding="utf-8"))["keys"]
    named = {entry.get("valueFrom"): (name, entry) for name, entry in keys.items()}
    return named["requestTag"][1]["tagKeyPrefix"] + TAG_KEY_VARIABLE, named["requestTagKeys"][0]


REQUEST_TAG_KEYS = request_tag_keys()


def namespaces(source: Path | None = None) -> list[str]:
    """The namespaces the request resources table gives ARN formats for, which the tagging API action table maps."""
    return sorted(json.loads((source or REQUEST_RESOURCES).read_text(encoding="utf-8"))["arnFormats"])


def method_namespaces(source: Path | None = None) -> set[str]:
    """The namespaces the authorized actions table authorizes by HTTP method (`authorizedByMethod`), such as API
    Gateway, which authorizes tagging on `/tags/<URL-encoded ARN>`, so any of their actions may be a candidate."""
    return set(json.loads((source or AUTHORIZED_ACTIONS).read_text(encoding="utf-8"))["authorizedByMethod"])


def also_actions(permissions: dict, exceptions: dict) -> set[str]:
    """The actions the vendored tagging API sources say a type also needs: the notes of the tagging API's pages and the
    `also` records."""
    found = {also["action"] for operation in permissions["operations"] for also in operation["also"]}
    return found | {record["action"] for record in exceptions["exceptions"] if record["kind"] == "also"}


def request_keys(documents: dict[str, dict], also: set[str], methods: set[str]) -> dict:
    """The request-tag keys (`REQUEST_TAG_KEYS`) the Service Reference lists for each action the tagging API action
    table may name, and for each resource type that lists any: every tagging-only action, every action a vendored
    source says a type also needs, and every action of a namespace authorized by method, each with the keys it lists,
    none among them; and each type of `documents` listing any, with those. The table gives an action the keys it or its
    type lists, and the generator's offline check compares each entry's `requestKeys` with these."""
    unread = sorted(action for action in also if action.split(":", 1)[0] not in documents)
    if unread:
        raise ValueError(f"{unread} are actions a type also needs in namespaces this file does not read")
    actions: dict[str, list[str]] = {}
    types: dict[str, dict[str, list[str]]] = {}
    for namespace, document in sorted(documents.items()):
        listed = {action.get("Name"): action for action in document.get("Actions") or []}
        wanted = set(tagging_only(document)) | {action.split(":", 1)[1] for action in also
                                                 if action.split(":", 1)[0] == namespace}
        if namespace in methods:
            wanted |= {name for name in listed if isinstance(name, str)}
        for name in sorted(wanted):
            if name not in listed:
                raise ValueError(f"the Service Reference lists no {namespace}:{name}, which a vendored tagging API "
                                 f"source says a type also needs")
            keys = set(listed[name].get("ActionConditionKeys") or [])
            actions[f"{namespace}:{name}"] = [key for key in REQUEST_TAG_KEYS if key in keys]
        for resource in document.get("Resources") or []:
            keys = set(resource.get("ConditionKeys") or [])
            found = [key for key in REQUEST_TAG_KEYS if key in keys]
            if found:
                types.setdefault(namespace, {})[resource["Name"]] = found
    return {"actions": actions, "types": types}


def tagging_only(document: dict) -> list[str]:
    """The actions a Service Reference document marks as only tagging, by name."""
    return sorted(action["Name"] for action in document.get("Actions") or []
                  if ((action.get("Annotations") or {}).get("Properties") or {}).get("IsTaggingOnly"))


def read_all(fetch) -> dict[str, str]:
    """The Service Reference document of each mapped namespace, by URL."""
    urls = [SERVICE.format(namespace=namespace) for namespace in namespaces()]
    with ThreadPoolExecutor(max_workers=WORKERS) as pool:
        return dict(zip(urls, pool.map(fetch, urls)))


def build(fetch) -> dict:
    documents = {namespace: json.loads(fetch(SERVICE.format(namespace=namespace))) for namespace in namespaces()}
    also = also_actions(json.loads(PERMISSIONS.read_text(encoding="utf-8")),
                        json.loads(EXCEPTIONS.read_text(encoding="utf-8")))
    return {
        "_source": {
            "pages": [SERVICE.format(namespace="{namespace}")],
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The request-tag keys the Service Reference lists for each action the tagging API action table may "
                    "name and for each resource type listing any.",
        },
        **request_keys(documents, also, method_namespaces()),
    }


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, read_all, FIELDS, fetch, build,
                                "the Service Reference", "iam-tagging-api-actions-sync",
                                lambda built: f"{len(built['actions'])} actions, {len(built['types'])} namespaces' "
                                              f"types")


if __name__ == "__main__":
    sys.exit(main())
