#!/usr/bin/env python3
"""Vendor what AWS says the Amazon MemoryDB condition keys hold into tools/aws/sources/memorydb-condition-keys.json, a
source of the request condition keys table.

AWS's Service Reference lists two MemoryDB keys: `memorydb:TLSEnabled`, on CreateCluster, CreateMultiRegionCluster and
a multi-Region cluster, and `memorydb:UserAuthenticationMode`, on CreateUser and UpdateUser. It does not say what
either holds. The Service Authorization Reference's rows do:

    memorydb:TLSEnabled              Filters access by the TLSEnabled parameter present in the request or defaults to
                                     true value if parameter is not present
    memorydb:UserAuthenticationMode  Filters access by the UserAuthenticationMode.Type parameter in the request

    https://docs.aws.amazon.com/service-authorization/latest/reference/list_memorydb.html

A key whose row names a parameter "present in the request or defaults to" a value is read at the request member of
that name, on each operation the Service Reference lists the key on whose request botocore gives that member, with the
value where the request gives none (`default`). On every other operation listing the key, whose request has no such
parameter, the key holds that value (`operationValues`): a DeleteMultiRegionCluster's `memorydb:TLSEnabled` is true.

A key whose row names the field of a parameter ("UserAuthenticationMode.Type") is read at that field of the one
request member, on each operation listing the key among its own keys, that meets three conditions. The parameter's
name ends with the member's name, the member holds a field of the field's name, and botocore gives that field every
value the MemoryDB developer guide's example policies give the key. The guide's item on the key, after its name and
a dash, reads:

    Specify that the users can be created with a specific type authentication mode (IAM for example).

    https://docs.aws.amazon.com/memorydb/latest/devguide/security_iam_service-with-iam.html

and its policies give it "iam" and "password", the values botocore gives CreateUser's `AuthenticationMode.Type`.

Every MemoryDB key the Service Reference lists is read, or the build is refused. A row worded otherwise is refused, as
are a parameter no member or several members are, and a value the guide gives that botocore's field does not hold.
Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_memorydb_conditions.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_memorydb_conditions.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from collections.abc import Callable, Mapping
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
from pathlib import Path

from fetch_eks_conditions import fetch_url, key_rows, text
from fetch_rds_conditions import actions_of, condition_keys, policies
from regen_partitions import resolve_botocore_data
from regen_query_services import latest_model_dir, load_model

KEYS_PAGE = "https://docs.aws.amazon.com/service-authorization/latest/reference/list_memorydb.html"
REFERENCE = "https://servicereference.us-east-1.amazonaws.com/v1/memorydb/memorydb.json"
GUIDE_PAGE = "https://docs.aws.amazon.com/memorydb/latest/devguide/security_iam_service-with-iam.html"
PAGES = (KEYS_PAGE, REFERENCE, GUIDE_PAGE)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/memorydb-condition-keys.json"

KEY_RE = re.compile(r"^memorydb:\S+$")
# A row naming the request parameter a key holds, and the value it holds where the request gives none.
DEFAULT_ROW_RE = re.compile(r"^Filters access by the (?P<member>\w+) parameter present in the request or defaults to "
                            r"(?P<value>\w+) value if parameter is not present$")
# A row naming the field of a request parameter a key holds.
FIELD_ROW_RE = re.compile(r"^Filters access by the (?P<parameter>\w+)\.(?P<field>\w+) parameter in the request$")


def listed(key: str, reference: Mapping) -> list[str]:
    """The operations the Service Reference lists `key` on, among their own keys or on a resource type they act on."""
    types = {entry["Name"] for entry in reference["Resources"] if key in entry.get("ConditionKeys", [])}
    return sorted(action["Name"] for action in reference["Actions"]
                  if key in (action.get("ActionConditionKeys") or [])
                  or any(kind["Name"] in types for kind in action.get("Resources") or []))


def request_members(model: Mapping, operation: str) -> Mapping[str, Mapping]:
    """The members of botocore's request of `operation`; none for an operation botocore has no request of."""
    shape = model["operations"].get(operation, {}).get("input", {}).get("shape")
    return model["shapes"][shape].get("members", {}) if shape else {}


def defaulted(key: str, row: str, found: re.Match, reference: Mapping, model: Mapping) -> list[dict]:
    """The entries of a key whose row names a parameter and the value it holds where the request gives none."""
    member, value = found.group("member"), found.group("value")
    carrying: list[str] = []
    others: dict[str, str] = {}
    for operation in listed(key, reference):
        if member in request_members(model, operation):
            carrying.append(operation)
        else:
            others[operation] = value
    if not carrying:
        raise ValueError(f"{KEYS_PAGE} says {key} \"{row}\", but no request of an operation the Service Reference "
                         f"lists it on has a {member}: its wording changed")
    entries = [{"key": key, "member": member, "operations": carrying, "default": value, "row": row}]
    if others:
        entries.append({"key": key, "operationValues": others, "row": row})
    return entries


def guide_values(key: str, operations: list[str], statements: list[dict]) -> list[str]:
    """The values the guide's policies give `key` on the operations listing it, letter case aside."""
    named = {f"memorydb:{operation}".lower() for operation in operations}
    values: set[str] = set()
    for statement in statements:
        given = condition_keys(statement).get(key)
        if given is not None and named & {action.lower() for action in actions_of(statement)}:
            values |= {given} if isinstance(given, str) else set(given)
    return sorted(values)


def field_values(model: Mapping, member: Mapping, field: str) -> frozenset[str]:
    """The values botocore gives the field `field` of a structure member; none for a member of no such field."""
    fields = model["shapes"][member["shape"]].get("members", {})
    return frozenset(model["shapes"][fields[field]["shape"]].get("enum", ())) if field in fields else frozenset()


def fielded(key: str, row: str, found: re.Match, reference: Mapping, model: Mapping, guide: str) -> list[dict]:
    """The entries of a key whose row names the field of a request parameter, one for each path of a member holding
    it, with the guide's sentence on the key and the values its policies give it."""
    parameter, field = found.group("parameter"), found.group("field")
    operations = sorted(action["Name"] for action in reference["Actions"]
                        if key in (action.get("ActionConditionKeys") or []))
    values = guide_values(key, operations, policies(guide, GUIDE_PAGE))
    said = re.search(rf"{re.escape(key)}:? \u2014 (?P<sentence>[^.]*\.)", text(guide))
    if not values or said is None:
        raise ValueError(f"{GUIDE_PAGE} gives {key} no example policy or no sentence: its layout changed")
    paths: dict[str, list[str]] = {}
    for operation in operations:
        held = [name for name, member in request_members(model, operation).items()
                if parameter.endswith(name) and set(values) <= field_values(model, member, field)]
        if len(held) != 1:
            raise ValueError(f"{KEYS_PAGE} says {key} \"{row}\", which names {held or 'no member'} of botocore's "
                             f"{operation} holding {values} in its {field}: its wording changed")
        paths.setdefault(f"{held[0]}.{field}", []).append(operation)
    return [{"key": key, "path": path, "operations": named, "row": row, "sentence": said.group("sentence"),
             "values": values} for path, named in sorted(paths.items())]


def build(pages: Mapping[str, str], model: Mapping) -> dict:
    described = dict(key_rows(pages[KEYS_PAGE], KEY_RE, KEYS_PAGE))
    reference = json.loads(pages[REFERENCE])
    keys: list[dict] = []
    for key in sorted(entry["Name"] for entry in reference["ConditionKeys"] if KEY_RE.match(entry["Name"])):
        row = described.get(key)
        if row is None:
            raise ValueError(f"{KEYS_PAGE} has no row for {key}, which the Service Reference lists")
        if (found := DEFAULT_ROW_RE.match(row)) is not None:
            keys += defaulted(key, row, found, reference, model)
        elif (found := FIELD_ROW_RE.match(row)) is not None:
            keys += fielded(key, row, found, reference, model, pages[GUIDE_PAGE])
        else:
            raise ValueError(f"{KEYS_PAGE} says {key} \"{row}\", which names no request parameter: its wording changed")
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each MemoryDB key the Service Reference lists, with its row: for a row naming a parameter and the "
                    "value the key holds where the request gives none, the request member of that name on each "
                    "operation listing the key whose request botocore gives it, and the value on the others; for a row "
                    "naming the field of a parameter, the path of that field in the one request member botocore gives "
                    "every value the developer guide's example policies give the key, with the guide's sentence on "
                    "the key and those values.",
        },
        "keys": keys,
    }


def memorydb_model() -> dict:
    data, _ = resolve_botocore_data(None)
    return load_model(latest_model_dir(data, "memorydb"))


def fetch_all(fetch: Callable[[str], str] = fetch_url) -> tuple[str, ...]:
    """The pages in the order of `PAGES`, as `stale` takes them after the vendored file."""
    with ThreadPoolExecutor(max_workers=len(PAGES)) as pool:
        return tuple(pool.map(fetch, PAGES))


def stale(vendored: Mapping, *pages: str) -> bool:
    """Whether the pages and botocore now give something other than the vendored file, its date aside: what the
    `--verify` of the generator reading it asks."""
    built = build(dict(zip(PAGES, pages, strict=True)), memorydb_model())
    return any(vendored.get(key) != value for key, value in built.items() if key != "_source")


def main(argv: list[str] | None = None, fetch: Callable[[str], str] = fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the pages")
    args = parser.parse_args(argv)
    try:
        pages = fetch_all(fetch)
    except OSError as e:
        print(f"error: could not read AWS's Amazon MemoryDB pages ({e})", file=sys.stderr)
        return 2
    if args.verify:
        if stale(json.loads(OUTPUT.read_text(encoding="utf-8")), *pages):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what AWS's Amazon MemoryDB pages do: run "
                  f"tools/aws/fetch_memorydb_conditions.py and then make request-condition-keys-sync", file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches AWS's Amazon MemoryDB pages")
        return 0
    built = build(dict(zip(PAGES, pages, strict=True)), memorydb_model())
    OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(built['keys'])} entries)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
