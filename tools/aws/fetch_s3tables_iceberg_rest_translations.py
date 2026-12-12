#!/usr/bin/env python3
"""Vendor which Amazon S3 Tables member each position of an Iceberg REST request body is, where the body names a
table twice, into tools/aws/sources/s3tables-iceberg-rest-translations.json, a source of regen_rest_routes.py.

AWS's checks of S3 Tables' Iceberg REST endpoint (fetch_s3tables_iceberg_rest_members.py) commit to a table naming it
in the body as a `TableIdentifier`, its `namespace` and `name` passed as S3 Tables' `namespace` and `name`. A rename
names two, `source` and `destination`, and no check sends one. Two translations of the Iceberg catalog's operations
say which is which, each through the catalog's own call, `renameTable(TableIdentifier from, TableIdentifier to)`:

* Apache Iceberg's REST catalog handlers, the reference server of the specification the S3 user guide links, turn a
  request of each operation into that call:

      public static void renameTable(Catalog catalog, RenameTableRequest request) {
        catalog.renameTable(request.source(), request.destination());

      https://github.com/apache/iceberg/blob/main/core/src/main/java/org/apache/iceberg/rest/CatalogHandlers.java
      (Apache-2.0)

* AWS's Amazon S3 Tables Catalog for Apache Iceberg, which the S3 user guide says "works by translating Apache Iceberg
  operations in your query engines (such as table discovery, metadata updates, and adding or removing tables) into S3
  Tables API operations", turns the call into its S3 Tables request:

      public void renameTable(TableIdentifier from, TableIdentifier to) {
          String sourceNamespaceName = from.namespace().toString();
          ...
              RenameTableRequest.builder()
                  .name(from.name())
                  .newName(to.name())
                  .namespace(sourceNamespaceName)

      https://github.com/awslabs/s3-tables-catalog/blob/main/src/software/amazon/s3tables/iceberg/S3TablesCatalog.java
      (Apache-2.0)

This script reads both sources, never running them, and copies for each operation in `OPERATIONS`: the handler's call,
with the property of the request each of its arguments is; the catalog's method, with the S3 Tables request it
builds and each member it gives a part of an argument, `name()` or `namespace()`, directly or through a variable every
assignment of which takes that part; and so, by the argument's place in the call both share, the position of the body
each member is (`source.name` is `name`). Each line it reads it from is copied as it stands. Nothing in the output is
written by hand; regen_rest_routes.py reads it against the specification and botocore's S3 Tables model.

Run from anywhere in the repo:
    python3 tools/aws/fetch_s3tables_iceberg_rest_translations.py           # rewrite the vendored file
    python3 tools/aws/fetch_s3tables_iceberg_rest_translations.py --verify  # online: the file still says what they do
"""
from __future__ import annotations

import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_eks_conditions import fetch_url

HANDLERS = ("https://raw.githubusercontent.com/apache/iceberg/main/core/src/main/java/org/apache/iceberg/rest/"
            "CatalogHandlers.java")
CATALOG = ("https://raw.githubusercontent.com/awslabs/s3-tables-catalog/main/src/software/amazon/s3tables/iceberg/"
           "S3TablesCatalog.java")
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/s3tables-iceberg-rest-translations.json"
# What the file is built from, read before anything is built.
SOURCES = (HANDLERS, CATALOG)
# What --verify compares, the file's date aside.
FIELDS = ("translations",)

# The Iceberg catalog's operations whose request body names a table more than once, by the name the catalog's call, the
# specification's operation and the handler share.
OPERATIONS = ("renameTable",)
# A part of a TableIdentifier argument, by its accessor, the specification's TableIdentifier property of that name.
PART_RE = r"(?P<argument>\w+)\.(?P<part>name|namespace)\(\)"


def method(source: str, declaration: str, url: str) -> tuple[re.Match, str]:
    """The method `declaration` matches the start of, through its body's closing brace, with the declaration's match."""
    found = list(re.finditer(declaration, source))
    if len(found) != 1:
        raise ValueError(f"{url} declares {len(found)} methods matching {declaration!r}, not one: its layout changed")
    start = found[0].end()
    depth, index = 1, start
    while depth and index < len(source):
        depth += {"{": 1, "}": -1}.get(source[index], 0)
        index += 1
    if depth:
        raise ValueError(f"{url}: the method matching {declaration!r} has no end")
    return found[0], source[start:index - 1]


def line_of(source: str, fragment: str) -> str:
    """The line of `source` holding `fragment`, as it stands, spaces collapsed."""
    return next(re.sub(r"\s+", " ", line).strip() for line in source.split("\n") if fragment in line)


def handled(source: str, operation: str) -> dict:
    """The request a handler of `operation` takes, and the property of it each argument of its catalog call is."""
    declared, body = method(source, rf"public static \w+ {operation}\(\s*Catalog (?P<catalog>\w+),\s*"
                                    rf"(?P<request>\w+) (?P<name>\w+)\)\s*\{{", HANDLERS)
    call = re.search(rf"{declared.group('catalog')}\.{operation}\((?P<arguments>[^;]*)\);", body)
    if call is None:
        raise ValueError(f"{HANDLERS}: {operation} makes no {operation} call on its catalog: its layout changed")
    properties = []
    for argument in call.group("arguments").split(","):
        found = re.fullmatch(rf"\s*{declared.group('name')}\.(?P<property>\w+)\(\)\s*", argument)
        if found is None:
            raise ValueError(f"{HANDLERS}: {operation} passes {argument.strip()!r}, which is no property of its "
                             f"request")
        properties.append(found.group("property"))
    return {"request": declared.group("request"), "properties": properties,
            "sent": [line_of(source, declared.group(0).split("\n")[0]), line_of(body, call.group(0).split("\n")[0])]}


def built(source: str, operation: str) -> dict:
    """The S3 Tables request the catalog's `operation` builds, and the argument and part each member of it is given."""
    declared, body = method(source, rf"public \w+ {operation}\((?P<parameters>[^)]*)\)\s*\{{", CATALOG)
    arguments = [parameter.split()[-1] for parameter in declared.group("parameters").split(",")]
    request = re.search(r"\.(?P<call>\w+)\(\s*(?P<request>\w+)Request\.builder\(\)(?P<chain>.*?)\.build\(\)\)", body,
                        re.DOTALL)
    if request is None:
        raise ValueError(f"{CATALOG}: {operation} builds no request: its layout changed")
    members = {}
    for given in re.finditer(r"\.(?P<member>\w+)\((?P<value>(?:[^()]|\([^()]*\))*)\)", request.group("chain")):
        value = given.group("value").strip()
        sent = [line_of(body, given.group(0))]
        direct = re.fullmatch(PART_RE, value)
        if direct is not None:
            parts = {(direct.group("argument"), direct.group("part"))}
        elif re.fullmatch(r"\w+", value):
            assigned = re.findall(rf"(?:\bString )?\b{value} = (?P<expression>[^;]+);", body)
            parts = {(found.group("argument"), found.group("part")) for found in
                     (re.match(PART_RE, expression) for expression in assigned) if found is not None}
            if len(parts) != 1 or any(re.match(PART_RE, expression) is None
                                      for expression in assigned if expression.strip() != "null"):
                continue
            sent = [line_of(body, f"{value} = {expression};") for expression in assigned
                    if expression.strip() != "null"] + sent
        else:
            continue
        (argument, part), = parts
        if argument not in arguments:
            raise ValueError(f"{CATALOG}: {operation} gives {given.group('member')} a part of {argument}, which is "
                             f"none of its arguments")
        members[given.group("member")] = {"argument": arguments.index(argument), "part": part, "sent": sent}
    if not members:
        raise ValueError(f"{CATALOG}: {operation} gives its request no part of an argument: its layout changed")
    return {"request": request.group("request"), "members": members,
            "sent": line_of(source, declared.group(0).split("\n")[0])}


def build(fetch) -> dict:
    handlers, catalog = fetch(HANDLERS), fetch(CATALOG)
    translations = []
    for operation in OPERATIONS:
        handler, request = handled(handlers, operation), built(catalog, operation)
        body = {}
        for member, given in request["members"].items():
            if given["argument"] >= len(handler["properties"]):
                raise ValueError(f"{operation}: the catalog's call takes more arguments than its handler passes")
            body[f"{handler['properties'][given['argument']]}.{given['part']}"] = {
                "member": member, "sent": handler["sent"][1:] + given["sent"]}
        translations.append({
            "operation": operation,
            "request": handler["request"],
            "s3tables": request["request"],
            "handler": handler["sent"][0],
            "catalog": request["sent"],
            "body": dict(sorted(body.items())),
        })
    return {
        "_source": {
            "handlers": HANDLERS,
            "catalog": CATALOG,
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each position of an Iceberg REST request body naming a table more than once, with the S3 Tables "
                    "member it is: Apache Iceberg's REST catalog handlers pass each to the catalog's call, and AWS's "
                    "S3 Tables Catalog for Apache Iceberg gives each part of that call's argument to its S3 Tables "
                    "request, copied as the sources give them.",
        },
        "translations": translations,
    }


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build, "its sources",
                                "documented-routes-sync", lambda built: f"{len(built['translations'])} translations")


if __name__ == "__main__":
    sys.exit(main())
