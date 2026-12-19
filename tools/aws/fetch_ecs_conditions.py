#!/usr/bin/env python3
"""Vendor the resource of another service each Amazon ECS condition key holds the ARN of into
tools/aws/sources/ecs-condition-keys.json, a source of the request condition key table.

AWS's Service Reference gives CreateService, UpdateService and ListServicesByNamespace the key `ecs:namespace`,
typed as an ARN, and the request member of that name gives it, but botocore documents the member as "The namespace
name or full Amazon Resource Name (ARN) of the Cloud Map namespace". The Service Authorization Reference's table of
the keys ECS defines says whose ARN the key holds, naming another service and one of its resource types:

    ecs:namespace  Filters access by the ARN of AWS Cloud Map namespace which is defined in the Service Connect
                   Configuration

    https://docs.aws.amazon.com/service-authorization/latest/reference/list_ecs.html

the reference's list of services gives that service's name with its prefix:

    AWS Cloud Map (servicediscovery)

    https://docs.aws.amazon.com/service-authorization/latest/reference/reference_policies_actions-resources-contextkeys.html

and that service's page gives the ARN of a resource of that type:

    namespace  arn:${Partition}:servicediscovery:${Region}:${Account}:namespace/${NamespaceId}

    https://docs.aws.amazon.com/service-authorization/latest/reference/list_servicediscovery.html

This script copies, for each key whose row gives it as the ARN of a resource of another service the list names, the
row, the service's name and prefix, and the resource type with its ARN, each as it stands. A row naming ECS's own
resources ("the ARN of an Amazon ECS cluster") names no other service and is not copied; one naming a service whose
page this script does not read fails the run. Nothing in the output is written by hand; regen_request_condition_keys.py
reads it to give the key the ARN of the resource that service finds by what the request gives.

Run from anywhere in the repo:
    python3 tools/aws/fetch_ecs_conditions.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_ecs_conditions.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_eks_conditions import fetch_url, key_rows, text

REFERENCE = "https://docs.aws.amazon.com/service-authorization/latest/reference/"
PAGE = REFERENCE + "list_ecs.html"
INDEX = REFERENCE + "reference_policies_actions-resources-contextkeys.html"
# The page of each other service a key of PAGE names, all read before the file is built.
SERVICE_PAGES = (REFERENCE + "list_servicediscovery.html",)
PAGES = (PAGE, INDEX, *SERVICE_PAGES)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/ecs-condition-keys.json"
# What --verify compares, the file's date aside.
FIELDS = ("keys",)

KEY_RE = re.compile(r"^ecs:[a-z][a-z-]*$")
# A row giving the key as the ARN of a resource, in words naming it.
ROW_RE = re.compile(r"^Filters access by the ARN of (?P<what>.+)$")
# Each service the reference lists, by its page, its name and its prefix.
SERVICE_RE = re.compile(r'<a href="\./(?P<page>list_[a-z0-9-]+\.html)">(?P<name>[^<(]+?) \((?P<prefix>[a-z0-9-]+)\)</a>')
# The prefix a service's page gives itself.
PREFIX_RE = re.compile(r'service prefix: <code class="code">(?P<prefix>[a-z0-9-]+)</code>')
# A resource type, as the first cell of a row of a page's table of resource types names it.
TYPE_RE = re.compile(r"^[a-z][A-Za-z0-9-]*$")


def build(fetch) -> dict:
    services = {found.group("name"): (found.group("prefix"), REFERENCE + found.group("page"))
                for found in SERVICE_RE.finditer(fetch(INDEX))}
    page = fetch(PAGE)
    own = PREFIX_RE.search(page)
    if not services or own is None:
        raise ValueError(f"{INDEX} lists no services, or {PAGE} gives itself no prefix: their layout changed")
    others = {name: found for name, found in services.items() if found[0] != own.group("prefix")}
    keys = []
    for key, row in key_rows(page, KEY_RE, PAGE):
        found = ROW_RE.match(row)
        if found is None:
            continue
        what = found.group("what")
        named = [name for name in others if what.startswith(name + " ")]
        if not named:
            continue
        service = max(named, key=len)
        prefix, url = others[service]
        if url not in SERVICE_PAGES:
            raise ValueError(f"{PAGE} gives {key} the ARN of a resource of {service}, whose page {url} this script "
                             f"does not read: add it to SERVICE_PAGES")
        other = fetch(url)
        given = PREFIX_RE.search(other)
        if given is None or given.group("prefix") != prefix:
            raise ValueError(f"{url} gives itself the prefix {given and given.group('prefix')}, not {prefix} as "
                             f"{INDEX} does: their layout changed")
        types = {name: arn for name, arn in key_rows(other, TYPE_RE, url) if arn.startswith("arn:")}
        rest = what[len(service) + 1:]
        typed = [name for name in types if rest == name or rest.startswith(name + " ")]
        if not typed:
            raise ValueError(f"{PAGE} gives {key} the ARN of {service}'s '{rest}', which starts with none of the "
                             f"resource types {url} gives: their layout changed")
        resource = max(typed, key=len)
        keys.append({"key": key, "service": service, "namespace": prefix, "type": resource,
                     "arn": types[resource], "row": row})
    if not keys:
        raise ValueError(f"{PAGE} gives no key as the ARN of another service's resource: its layout changed")
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each ECS key whose row of the Service Authorization Reference's table of condition keys gives it "
                    "as the ARN of a resource of another service the reference lists: that service's name and "
                    "prefix as the list gives them, and the resource type its page's table of resource types names "
                    "with its ARN, each copied as it stands.",
        },
        "keys": sorted(keys, key=lambda entry: entry["key"]),
    }


def stale(vendored: dict, page: str, index: str, *service_pages: str) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside: what
    regen_request_condition_keys.py --verify asks of every condition source."""
    read = dict(zip(PAGES, (page, index, *service_pages)))
    return vendored_sources.stale(vendored, build(read.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, PAGES, FIELDS, fetch, build,
                                "the Service Authorization Reference", "request-condition-keys-sync",
                                lambda built: f"{len(built['keys'])} keys")


if __name__ == "__main__":
    sys.exit(main())
