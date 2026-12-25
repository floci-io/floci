#!/usr/bin/env python3
"""Vendor the request-tag keys the Service Reference lists for the actions and types of the tagging API action table
into tools/aws/sources/tagging-api-request-keys.json, a source of that table.

A TagResources or UntagResources check of a resource carries the request's tags as `aws:RequestTag/${TagKey}` and
`aws:TagKeys` only where the Service Reference lists the key for the action or for the resource's type. This script
copies which it lists (`REQUEST_TAG_KEYS`, the two keys as src/main/resources/aws/iam-global-condition-keys.json gives
them, as Floci reads them), from the document of each namespace the request resources table gives ARN formats for
(`arnFormats` in src/main/resources/aws/iam-request-resources.json):

- `actions`: for each action the reference marks as only tagging (`IsTaggingOnly`), none among them;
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


def read_all(fetch) -> dict[str, str]:
    """The Service Reference document of each mapped namespace, by URL."""
    urls = [SERVICE.format(namespace=namespace) for namespace in namespaces()]
    with ThreadPoolExecutor(max_workers=WORKERS) as pool:
        return dict(zip(urls, pool.map(fetch, urls)))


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
