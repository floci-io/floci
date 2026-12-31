#!/usr/bin/env python3
"""Vendor the names request members go by in the Query protocol, for each client Floci serves over Query whose pinned
botocore model no longer speaks it, into tools/aws/sources/query-member-names.json, a source of the IAM tables.

Floci serves SQS over the Query protocol beside JSON (`regen_query_services.SERVICES`), since SDKs built before botocore
moved SQS to JSON still send Query requests, but the pinned SQS model is JSON only, so it gives no member its Query
name: `CreateQueue`'s `tags` map goes by `Tag` in a Query request (`Tag.1.Key`, `Tag.1.Value`). The last botocore release
whose model of the client speaks Query (`RELEASES`) gives each name. This script copies, from that release's model, the
name of every top-level request member whose Query name is not its own: its `locationName`, or else the one of the shape
it holds, as botocore's Query serializer names it: `TagQueue`'s `Tags` holds a `TagMap` whose `locationName` is `Tag`.
A flattened list whose elements give their own name goes by that name instead, as the serializer replaces the list's:
`UntagQueue`'s `TagKeys` is a flattened `TagKeyList` of elements named `TagKey` (`TagKey.1`). Of each such member it
also copies how the serializer numbers it: whether it is flattened, its elements numbered right under its name rather
than under `member` or `entry`, and for a map the names of each entry's key and value, `key` and `value` unless the
map's shapes name them: `CreateQueue`'s `tags` is a flattened map whose key and value go by `Key` and `Value`
(`Tag.1.Key`). `--verify` checks the
release still gives them, and that it is the last one: the next release's model of the client no longer speaks Query.
Nothing in the output is written by hand, and which clients need a release is not chosen here either: the tag-on-create
generator requires one for exactly the clients Floci serves over Query whose pinned model does not speak it.

Run from anywhere in the repo:
    python3 tools/aws/fetch_query_member_names.py           # rewrite the vendored file
    python3 tools/aws/fetch_query_member_names.py --verify  # online: the file still says what the releases do
"""
from __future__ import annotations

import argparse
import json
import sys
from datetime import datetime, timezone
from pathlib import Path

from regen_partitions import resolve_botocore_data
from regen_query_services import latest_model_dir, load_model
from regen_rest_routes import fetch_bytes, model_at

REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/query-member-names.json"

# Each client and the last botocore release whose model of it speaks Query: botocore 1.34.90 moved SQS to JSON.
RELEASES = {
    "sqs": "1.34.89",
}
MODEL = "https://raw.githubusercontent.com/boto/botocore/{release}/botocore/data/{client}/{version}/service-2.json"
# The protocols whose requests are Query requests: EC2's is one, with its own member names.
QUERY_PROTOCOLS = {"query", "ec2"}


def speaks_query(model: dict) -> bool:
    metadata = model.get("metadata", {})
    return bool(QUERY_PROTOCOLS & set(metadata.get("protocols") or [metadata.get("protocol")]))


def next_release(release: str) -> str:
    major, minor, patch = release.split(".")
    return f"{major}.{minor}.{int(patch) + 1}"


def query_name(name: str, member: dict, model: dict) -> str:
    """The name a top-level request member goes by in a Query request, as botocore's Query serializer gives it: its
    `locationName`, or else the one of the shape it holds, and for a flattened list whose elements give their own name,
    that name in place of the list's."""
    shape = model["shapes"].get(member.get("shape"), {})
    if shape.get("type") == "list" and shape.get("flattened") and shape.get("member", {}).get("locationName"):
        return shape["member"]["locationName"]
    return member.get("locationName", shape.get("locationName", name))


def query_names(model: dict) -> dict[str, dict[str, str]]:
    """Each operation's top-level request members whose Query name is not their own, by name."""
    names = {}
    for operation, spec in sorted(model.get("operations", {}).items()):
        if "input" not in spec:
            continue
        members = model["shapes"][spec["input"]["shape"]].get("members", {})
        named = {name: query_name(name, member, model) for name, member in sorted(members.items())}
        renamed = {name: query for name, query in named.items() if query != name}
        if renamed:
            names[operation] = renamed
    return names


def numbering(member: dict, model: dict) -> dict | None:
    """How botocore's Query serializer numbers a list or map member: `flattened` where its elements are numbered right
    under its name, and for a map the names its entries' key and value go by, their shapes' `locationName` or else
    `key` and `value`. None for a member that is neither a list nor a map."""
    shape = model["shapes"].get(member.get("shape"), {})
    if shape.get("type") == "list":
        return {"flattened": bool(shape.get("flattened"))}
    if shape.get("type") == "map":
        return {"flattened": bool(shape.get("flattened")), "key": shape.get("key", {}).get("locationName", "key"),
                "value": shape.get("value", {}).get("locationName", "value")}
    return None


def query_numbering(model: dict, names: dict[str, dict[str, str]]) -> dict[str, dict[str, dict]]:
    """How the serializer numbers each renamed member of `names` that is a list or a map, by operation and name."""
    found = {}
    for operation, renamed in names.items():
        members = model["shapes"][model["operations"][operation]["input"]["shape"]].get("members", {})
        numbered = {name: numbering(members[name], model) for name in renamed}
        numbered = {name: how for name, how in numbered.items() if how is not None}
        if numbered:
            found[operation] = numbered
    return found


def release_model(client: str, release: str, version: str, fetch=fetch_bytes) -> dict:
    """botocore `release`'s model of `client`. A release that cannot be read raises OSError, as an unreachable page
    does, so a caller tells an outage from a model that now says something else."""
    try:
        return model_at(client, release, version, fetch)
    except SystemExit as e:
        raise OSError(str(e)) from None


def read_client(client: str, release: str, version: str, fetch=fetch_bytes) -> dict:
    """What botocore `release` gives `client`'s members in the Query protocol, checked to be the last release
    whose model of the client speaks it."""
    older = release_model(client, release, version, fetch)
    if not speaks_query(older):
        raise ValueError(f"botocore {release}'s {client} model does not speak Query")
    after = next_release(release)
    if speaks_query(release_model(client, after, version, fetch)):
        raise ValueError(f"botocore {after}'s {client} model still speaks Query, so {release} is not the last release "
                         f"that does")
    names = query_names(older)
    return {"release": release, "next": after, "apiVersion": version, "operations": names,
            "numbering": query_numbering(older, names)}


def build(versions: dict[str, str], fetch=fetch_bytes) -> dict:
    """The Query names of each client in `RELEASES`, read from its model's API version `versions` gives."""
    clients = {client: read_client(client, release, versions[client], fetch)
               for client, release in sorted(RELEASES.items())}
    return {
        "_source": {
            "models": [MODEL.format(release=entry["release"], client=client, version=entry["apiVersion"])
                       for client, entry in clients.items()],
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The Query name of each top-level request member whose name it is not, and how the Query "
                    "serializer numbers it where it is a list or a map, from the last botocore release whose model of "
                    "the client speaks Query, copied as it stands.",
        },
        "clients": clients,
    }


def fetch_all(fetch=fetch_bytes) -> tuple:
    """The model reader `stale` reads the releases with."""
    return (fetch,)


def stale(vendored: dict, fetch=fetch_bytes) -> bool:
    """Whether the releases now give something other than the vendored file, its date aside."""
    versions = {client: entry.get("apiVersion", "") for client, entry in vendored.get("clients", {}).items()}
    if set(versions) != set(RELEASES):
        return True
    return vendored.get("clients") != build(versions, fetch)["clients"]


def main(argv: list[str] | None = None, fetch=fetch_bytes) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the releases")
    parser.add_argument("--botocore-data", type=Path, default=None, help="botocore data directory")
    args = parser.parse_args(argv)
    try:
        if args.verify:
            if stale(json.loads(OUTPUT.read_text(encoding="utf-8")), fetch):
                print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what botocore's releases do: run "
                      f"tools/aws/fetch_query_member_names.py and then make iam-tag-on-create-sync", file=sys.stderr)
                return 1
            print(f"{OUTPUT.relative_to(REPO_ROOT)} matches botocore's releases")
            return 0
        data, _ = resolve_botocore_data(args.botocore_data)
        versions = {client: load_model(latest_model_dir(data, client))["metadata"]["apiVersion"]
                    for client in RELEASES}
        built = build(versions, fetch)
    except (OSError, ValueError) as e:
        print(f"error: could not read botocore's releases ({e})", file=sys.stderr)
        return 2
    OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(built['clients'])} client(s))")
    return 0


if __name__ == "__main__":
    sys.exit(main())
