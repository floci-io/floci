#!/usr/bin/env python3
"""Vendor the operations AWS's Smithy API models say tag and untag a service's resources into
tools/aws/sources/smithy-tagging-operations.json, a source of the tagging API action table.

A model marks a service whose resources it tags with the `aws.api#tagEnabled` trait. The trait names the service's
tagging operations only where they are not the default ones; what the default ones are, the Smithy specification says:

    The default operations for resource tagging operations are named TagResource, UntagResource, and
    ListTagsForResource.

    https://smithy.io/2.0/aws/aws-core.html#aws-api-tagenabled-trait

and, of the trait's `apiConfig`, whose `tagApi` "Defines the service-wide operation that creates and updates tags on
resources." and whose `untagApi` "Defines the service-wide operation that removes tags from resources.":

    Any unset member falls back to the default-named operation (TagResource, UntagResource, ListTagsForResource
    respectively).

A service whose trait sets `disableDefaultOperations`, Lambda's, has none of the default operations:

    Set to true to indicate that the service does not have default tagging operations that create, read, update, and
    delete tags on resources.

This script copies those five sentences from the specification, with the member and the default name each side has
(`operations`), and, from every model of the archive tools/aws/fetch_smithy_required_actions.py reads, the trait of
each service that carries it as the model gives it, by the namespace its `aws.api#service` trait gives
(`arnNamespace`). The specification worded otherwise is refused. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_smithy_tagging_operations.py           # rewrite the vendored file
    python3 tools/aws/fetch_smithy_tagging_operations.py --verify  # online: the file still says what they do
"""
from __future__ import annotations

import html
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import fetch_smithy_required_actions as smithy
import vendored_sources

SPECIFICATION = "https://smithy.io/2.0/aws/aws-core.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/smithy-tagging-operations.json"
# What --verify compares, the models' commit and the file's date aside.
FIELDS = ("sentences", "operations", "services")
TRAIT = "aws.api#tagEnabled"

NAME = r"[A-Z][A-Za-z]+"
DEFAULTS_RE = re.compile(rf"The default operations for resource tagging operations are named (?P<names>{NAME}, {NAME}, "
                         rf"and {NAME})\.")
DISABLED_RE = re.compile(r"disableDefaultOperations boolean (?P<says>Set to true to indicate that the service does not "
                         r"have default tagging operations [^.]+\.)")
# The members of the trait's apiConfig, in the order their table gives them, by the default name each falls back to.
FALLBACK_RE = re.compile(rf"Any unset member falls back to the default-named operation \((?P<names>{NAME}, {NAME}, "
                         rf"{NAME}) respectively\)\. Properties Property Type Description "
                         rf"(?P<members>.+?) {re.escape('aws.api#taggable')} trait")
MEMBER_RE = re.compile(r"(?P<member>[a-z][A-Za-z]+) ShapeID Optional (?P<says>[A-Z][^.]+\.)")
# What the member of each side says its operation does.
SIDES = {"tag": "Defines the service-wide operation that creates and updates tags on resources.",
         "untag": "Defines the service-wide operation that removes tags from resources."}


def plain(page: str) -> str:
    """The page as text, its markup dropped and spaces collapsed."""
    return re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", "", page)))


def _once(pattern: re.Pattern, text: str) -> re.Match:
    found = list(pattern.finditer(text))
    if len(found) != 1:
        raise ValueError(f"{SPECIFICATION} says {len(found)} times, not once, what '{pattern.pattern[:60]}...' reads: "
                         f"its wording changed")
    return found[0]


def default_operations(page: str) -> tuple[list[str], list[dict]]:
    """The specification's sentences on the default tagging operations, and each side's member of the trait's
    `apiConfig` with its default operation and what the member says."""
    text = plain(page)
    defaults, disabled, fallback = (_once(pattern, text) for pattern in (DEFAULTS_RE, DISABLED_RE, FALLBACK_RE))
    names = re.findall(NAME, fallback.group("names"))
    members = [(found.group("member"), found.group("says")) for found in MEMBER_RE.finditer(fallback.group("members"))]
    if names != re.findall(NAME, defaults.group("names")) or len(members) != len(names):
        raise ValueError(f"{SPECIFICATION} gives the members {[member for member, _ in members]} the default "
                         f"operations {names}, not one each of those it names first: its wording changed")
    operations = []
    for side, says in SIDES.items():
        named = [(member, name) for (member, said), name in zip(members, names) if said == says]
        if len(named) != 1:
            raise ValueError(f"{SPECIFICATION} has {len(named)} members, not one, that say '{says}': its wording "
                             f"changed")
        operations.append({"side": side, "member": named[0][0], "default": named[0][1], "sentence": says})
    respectively = fallback.group(0)[:fallback.group(0).index(". ") + 1]
    return [defaults.group(0), disabled.group("says"), respectively], operations


def services(archive: bytes) -> list[dict]:
    """Each service whose model carries the trait and names an ARN namespace, with the trait as the model gives it."""
    found = []
    for path, model in smithy.models(archive):
        namespace = smithy.arn_namespace(model)
        found += [{"namespace": namespace, "model": path, "tagEnabled": shape["traits"][TRAIT]}
                  for shape in model["shapes"].values() if namespace is not None and shape.get("type") == "service"
                  and TRAIT in shape.get("traits", {})]
    if not found:
        raise ValueError(f"{smithy.ARCHIVE} holds no service with {TRAIT}: its layout changed")
    return sorted(found, key=lambda service: service["model"])


def read_all(fetch) -> dict[str, str | bytes]:
    """The specification's page, the models' archive and the commit it is of, by URL."""
    archive, commit = smithy.fetch_all(fetch)
    return {SPECIFICATION: fetch(SPECIFICATION).decode("utf-8"), smithy.ARCHIVE: archive, smithy.COMMIT: commit}


def build(fetch) -> dict:
    sentences, operations = default_operations(fetch(SPECIFICATION))
    return {
        "_source": {
            "specification": SPECIFICATION,
            "repository": smithy.REPOSITORY,
            "commit": fetch(smithy.COMMIT),
            "license": "Apache-2.0",
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The Smithy specification's sentences on the default tagging operations of a service with the "
                    "aws.api#tagEnabled trait, each side's member of the trait's apiConfig with its default, and the "
                    "trait of each service of AWS's API models that carries it, copied as they stand.",
        },
        "sentences": sentences,
        "operations": operations,
        "services": services(fetch(smithy.ARCHIVE)),
    }


def main(argv: list[str] | None = None, fetch=smithy.fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, read_all, FIELDS, fetch, build,
                                "the Smithy specification and AWS's Smithy API models", "iam-tagging-api-actions-sync",
                                lambda built: f"{len(built['services'])} services")


if __name__ == "__main__":
    sys.exit(main())
