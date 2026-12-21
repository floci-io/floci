#!/usr/bin/env python3
"""Vendor which AWS Glue member of each Glue request is the namespace or the table an Iceberg REST request names, and
where the request names them, into tools/aws/sources/glue-iceberg-rest-translations.json, a source of
regen_rest_routes.py.

AWS Glue's Iceberg REST endpoint answers each operation of the Apache Iceberg REST catalog as the Glue operation the
Glue Developer Guide gives as its IAM action and CloudTrail event, a namespace being a Glue database. Apache Iceberg's
own sources say which member of each such Glue request the namespace and the table are, and where a request of the
REST catalog names them:

* The REST catalog's reference server reads a path's labels as the namespace and the table identifier the request
  names:

      private static TableIdentifier tableIdentFromPathVars(Map<String, String> pathVars) {
        return TableIdentifier.of(
            namespaceFromPathVars(pathVars), RESTUtil.decodePathSegment(pathVars.get("table")));

      https://github.com/apache/iceberg/blob/main/core/src/test/java/org/apache/iceberg/rest/RESTCatalogAdapter.java

* Its handlers read the namespace or the table's name a request carries in its body from a property of the body:

      TableIdentifier ident = TableIdentifier.of(namespace, request.name());

      https://github.com/apache/iceberg/blob/main/core/src/main/java/org/apache/iceberg/rest/CatalogHandlers.java

* Its Glue catalog, the `catalog-impl` the AWS Glue Developer Guide configures to use Iceberg tables with the Data
  Catalog, builds each Glue request it sends with the database a namespace is, the namespace's one level, and the
  table's name:

      GetTableRequest.builder()
          .catalogId(awsProperties.glueCatalogId())
          .databaseName(databaseName)
          .name(tableName)

      https://github.com/apache/iceberg/tree/main/aws/src/main/java/org/apache/iceberg/aws/glue
      (GlueCatalog.java, GlueTableOperations.java and IcebergToGlueConverter.java; all Apache-2.0)

This script reads the sources, never running them, and copies: each label a path reader takes, with the part of the
request's names it is (`labels`: `namespace`, or the `name` of a table identifier); each property of a request body a
handler reads as one, by the body's type (`bodies`); and each member of each Glue request the Glue catalog builds that
it gives one of those parts, directly, through a variable every assignment of which gives the same part, or through
the converter's function giving it, by the member's name in the AWS SDK's builder (`requests`; `tableInput.name` for
one a nested builder gives). A member two builds give different parts is left out. Each line read is copied as it
stands. Nothing in the output is written by hand; regen_rest_routes.py reads it against the Iceberg REST definition
the Glue Developer Guide links and botocore's Glue model.

Run from anywhere in the repo:
    python3 tools/aws/fetch_glue_iceberg_rest_translations.py           # rewrite the vendored file
    python3 tools/aws/fetch_glue_iceberg_rest_translations.py --verify  # online: the file still says what they do
"""
from __future__ import annotations

import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_eks_conditions import fetch_url
from fetch_s3tables_iceberg_rest_translations import HANDLERS, line_of, method

ICEBERG = "https://raw.githubusercontent.com/apache/iceberg/main/"
ADAPTER = ICEBERG + "core/src/test/java/org/apache/iceberg/rest/RESTCatalogAdapter.java"
CATALOG = ICEBERG + "aws/src/main/java/org/apache/iceberg/aws/glue/GlueCatalog.java"
TABLE_OPERATIONS = ICEBERG + "aws/src/main/java/org/apache/iceberg/aws/glue/GlueTableOperations.java"
CONVERTER = ICEBERG + "aws/src/main/java/org/apache/iceberg/aws/glue/IcebergToGlueConverter.java"
SOURCES = (ADAPTER, HANDLERS, CATALOG, TABLE_OPERATIONS, CONVERTER)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/glue-iceberg-rest-translations.json"
# What --verify compares, the file's date aside.
FIELDS = ("labels", "bodies", "requests")

# The class whose functions turn an Iceberg namespace or table identifier into a Glue name.
CONVERTER_CLASS = "IcebergToGlueConverter"


def parameters(declared: str) -> dict[str, str]:
    """The type of each parameter a Java parameter list declares, by the parameter's name."""
    return {name: kind for kind, name in re.findall(r"([\w.]+(?:<[^>]*>)?)\s+(\w+)\s*(?:,|$)", declared.strip())}


def methods(source: str, declaration: str, url: str):
    """Each method a declaration matching `declaration` starts, with the declaration's match and the method's body."""
    for declared in re.finditer(declaration, source):
        yield declared, method(source, re.escape(declared.group(0)), url)[1]


def labels(source: str) -> dict:
    """Each label of a path the reference server reads as a part of the names a request gives: the one a reader of a
    Namespace takes is the `namespace`, the one a reader of a TableIdentifier takes besides a Namespace reader's is
    its `name`."""
    readers, found = {}, {}
    reader = r"private static {0} (?P<reader>\w+)\(Map<String, String> (?P<vars>\w+)\)\s*\{{"
    for declared, body in methods(source, reader.format("Namespace"), ADAPTER):
        taken = re.findall(rf"{declared.group('vars')}\.get\(\"(\w+)\"\)", body)
        if len(taken) != 1:
            raise ValueError(f"{ADAPTER}: {declared.group('reader')} takes {len(taken)} labels, not one: its layout "
                             f"changed")
        readers[declared.group("reader")] = taken[0]
        found[taken[0]] = {"part": "namespace", "sent": [line_of(source, declared.group(0).split("\n")[0]),
                                                         line_of(body, f'.get("{taken[0]}")')]}
    for declared, body in methods(source, reader.format("TableIdentifier"), ADAPTER):
        names = declared.group("vars")
        of = re.search(rf"TableIdentifier\.of\(\s*(?P<namespace>\w+)\(\s*{names}\s*\),\s*(?:[\w.]+\()?"
                       rf"{names}\.get\(\"(?P<label>\w+)\"\)\)?\s*\)", body)
        if of is None or of.group("namespace") not in readers:
            raise ValueError(f"{ADAPTER}: {declared.group('reader')} makes no TableIdentifier of a namespace reader's "
                             f"namespace and a label: its layout changed")
        found[of.group("label")] = {"part": "name", "sent": [line_of(source, declared.group(0).split("\n")[0]),
                                                             line_of(body, f'.get("{of.group("label")}")')]}
    if "namespace" not in {given["part"] for given in found.values()} or len(found) == len(readers):
        raise ValueError(f"{ADAPTER} reads no namespace and table name from a path's labels: its layout changed")
    return dict(sorted(found.items()))


def bodies(source: str) -> dict:
    """Each property of a request body a handler reads as the namespace, or as the name of the table identifier it
    makes of a namespace it takes, by the body's type. A property two handlers read as different parts is left out."""
    read: dict[str, dict[str, dict]] = {}
    for declared, body in methods(source, r"public static [\w<>, ]+? \w+\((?P<parameters>[^)]*)\)\s*\{", HANDLERS):
        kinds = parameters(declared.group("parameters"))
        for request, kind in kinds.items():
            if not kind.endswith("Request"):
                continue
            readings = [("namespace", found) for found in
                        re.finditer(rf"Namespace \w+ = {request}\.(?P<property>\w+)\(\);", body)]
            readings += [("name", found) for found in
                         re.finditer(rf"TableIdentifier\.of\((?P<namespace>\w+), {request}\.(?P<property>\w+)\(\)\)",
                                     body) if kinds.get(found.group("namespace")) == "Namespace"]
            for part, found in readings:
                entry = read.setdefault(kind, {}).setdefault(found.group("property"), {"parts": set(), "sent": set()})
                entry["parts"].add(part)
                entry["sent"].add(line_of(body, found.group(0)))
    found = {kind: {name: {"part": next(iter(entry["parts"])), "sent": sorted(entry["sent"])}
                    for name, entry in sorted(properties.items()) if len(entry["parts"]) == 1}
             for kind, properties in sorted(read.items())}
    found = {kind: properties for kind, properties in found.items() if properties}
    if not found:
        raise ValueError(f"{HANDLERS}: no handler reads a namespace or table name from its request: its layout changed")
    return found


def converted(converter: str, function: str, seen: frozenset[str] = frozenset()):
    """What the converter's `function` gives and the lines saying so: `namespace` for the one level of a Namespace
    it takes, which it has to require to have one, `name` for the name of a TableIdentifier it takes, a {member: part}
    for a builder it gives a member of one; None for anything else."""
    if function in seen:
        return None
    declared, body = method(converter, rf"static [\w.]+ {function}\((?P<parameters>[^)]*)\)\s*\{{", CONVERTER)
    kinds = parameters(declared.group("parameters"))
    sent = [line_of(converter, declared.group(0).split("\n")[0])]
    level = re.search(r"return (\w+)\.level\(0\);", body)
    if level is not None and kinds.get(level.group(1)) == "Namespace":
        one = re.search(r"if \((\w+)\.levels\(\)\.length != 1\)", converter)
        if one is None:
            raise ValueError(f"{CONVERTER}: {function} takes a namespace's first level, and nothing requires one")
        return "namespace", sent + [line_of(body, level.group(0)), line_of(converter, one.group(0))]
    named = re.search(r"return (\w+)\.name\(\);", body)
    if named is not None and kinds.get(named.group(1)) == "TableIdentifier":
        return "name", sent + [line_of(body, named.group(0))]
    delegated = re.search(r"return (\w+)\((\w+)\.namespace\(\)", body)
    if delegated is not None and kinds.get(delegated.group(2)) == "TableIdentifier":
        given = converted(converter, delegated.group(1), seen | {function})
        if given is not None and given[0] == "namespace":
            return "namespace", sent + [line_of(body, delegated.group(0))] + given[1]
        return None
    built = re.search(r"\w+\.builder\(\)\s*\.(?P<member>\w+)\((?P<function>\w+)\((?P<argument>\w+)", body)
    if built is not None and kinds.get(built.group("argument")) in ("Namespace", "TableIdentifier"):
        given = converted(converter, built.group("function"), seen | {function})
        if given is not None and isinstance(given[0], str):
            return {built.group("member"): given[0]}, sent + [line_of(body, built.group(0).split("\n")[-1])] + given[1]
    return None


def calls(text: str, start: int) -> list[tuple[str, str, str]]:
    """The calls of a builder's chain starting at `start`, through its `build()`: each method's name, its argument as
    written and the call as written."""
    found, index = [], start
    while True:
        dot = re.compile(r"\s*\.(\w+)\(").match(text, index)
        if dot is None:
            return found
        depth, at, quoted = 1, dot.end(), False
        while depth and at < len(text):
            char = text[at]
            if char == '"' and text[at - 1] != "\\":
                quoted = not quoted
            elif not quoted:
                depth += {"(": 1, ")": -1}.get(char, 0)
            at += 1
        found.append((dot.group(1), text[dot.end():at - 1], text[dot.start():at].strip()))
        if dot.group(1) == "build":
            return found
        index = at


def written(code: str) -> str:
    """A statement or call as the source writes it, spaces collapsed, through its first argument's end where it runs
    longer than a line."""
    collapsed = " ".join(code.split())
    return collapsed if len(collapsed) <= 120 else collapsed[:collapsed.index("(") + 1] + " ..."


def part_of(value: str, source: str, converter: str, seen: frozenset[str] = frozenset()):
    """The part of the names a request gives that a Glue builder's argument is, as `converted` gives one, with the
    lines saying so; None for any other argument."""
    value = " ".join(value.split())
    call = re.fullmatch(rf"{CONVERTER_CLASS}\.(\w+)\(.*\)", value)
    if call is not None:
        return converted(converter, call.group(1))
    named = re.fullmatch(r"(\w+)\.name\(\)", value)
    if named is not None:
        return ("name", []) if re.search(rf"\bTableIdentifier {named.group(1)}\b", source) else None
    if re.fullmatch(r"\w+", value) and value not in seen:
        assigned = [found for found in re.finditer(rf"(?:\b[A-Z][\w.<>]*\s+|\bthis\.|(?<![\w.])){value}\s*=(?!=)\s*"
                                                   rf"(?P<expression>[^;]+);", source)
                    if found.group("expression").strip() != "null"]
        given = [part_of(found.group("expression"), source, converter, seen | {value}) for found in assigned]
        if not given or any(each is None for each in given) or len({json.dumps(each[0]) for each in given}) != 1:
            return None
        return given[0][0], sorted({written(found.group(0)) for found in assigned}
                                   | {line for each in given for line in each[1]})
    chained = re.match(r"(?:\w+\.builder\(\)|\w+)(?=\s*\.)", value)
    if chained is not None:
        nested = [(part_of(argument, source, converter, seen), call) for name, argument, call in
                  calls(value, chained.end()) if name == "name"]
        if len(nested) == 1 and nested[0][0] is not None and isinstance(nested[0][0][0], str):
            (part, lines), call = nested[0]
            return {"name": part}, lines + [written(call)]
    return None


def requests(sources: dict[str, str]) -> dict:
    """Each member of each Glue request the Glue catalog builds that it gives a part of the names a request gives, by
    the request's operation and the member's name in the SDK's builder. A member two builds give different parts is
    left out."""
    converter = sources[CONVERTER]
    read: dict[str, dict[str, dict]] = {}
    for url in (CATALOG, TABLE_OPERATIONS):
        source = sources[url]
        for build in re.finditer(r"\b(?P<request>[A-Z]\w*)Request\.builder\(\)", source):
            for name, argument, call in calls(source, build.end()):
                given = part_of(argument, source, converter)
                if given is None:
                    continue
                part, lines = given
                members = {f"{name}.{nested}": each for nested, each in part.items()} \
                    if isinstance(part, dict) else {name: part}
                for member, each in members.items():
                    entry = read.setdefault(build.group("request"), {}).setdefault(member, {"parts": set(),
                                                                                            "sent": set()})
                    entry["parts"].add(each)
                    entry["sent"].update(lines + [written(call)])
    found = {request: {member: {"part": next(iter(entry["parts"])), "sent": sorted(entry["sent"])}
                       for member, entry in sorted(members.items()) if len(entry["parts"]) == 1}
             for request, members in sorted(read.items())}
    found = {request: members for request, members in found.items() if members}
    if not found:
        raise ValueError(f"{CATALOG}: the Glue catalog builds no request naming a namespace or table: its layout "
                         f"changed")
    return found


def build(fetch) -> dict:
    sources = {url: fetch(url) for url in SOURCES}
    return {
        "_source": {
            "sources": list(SOURCES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Where an Iceberg REST request names its namespace and table, as Apache Iceberg's REST catalog "
                    "reference server reads them from its path's labels and its handlers from its body, and which "
                    "member of each Glue request Apache Iceberg's Glue catalog gives each, by its name in the AWS "
                    "SDK's builder, copied as the sources give them.",
        },
        "labels": labels(sources[ADAPTER]),
        "bodies": bodies(sources[HANDLERS]),
        "requests": requests(sources),
    }


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build, "its sources",
                                "documented-routes-sync", lambda built: f"{len(built['requests'])} Glue requests")


if __name__ == "__main__":
    sys.exit(main())
