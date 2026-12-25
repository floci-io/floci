#!/usr/bin/env python3
"""Vendor the request member AWS's emulator of Amazon DynamoDB gives a condition key from, for each operation it
authorizes, into tools/aws/sources/dynamodb-request-keys.json, a source of the DynamoDB condition key table.

AWS's Service Authorization Reference gives the item operations `dynamodb:ReturnValues` and
`dynamodb:ReturnConsumedCapacity`, and the developer guide's page on conditions says each "Represents the ReturnValues
parameter of a request" and "Represents the ReturnConsumedCapacity parameter of a request"; neither says what a request
naming none of it carries, nor which parameter a request without one of that name gives. AWS's emulator of DynamoDB
says so, in its module authorizing a request:

    A call that carries such a parameter answers for this key with the value it asked for, and one that carries none
    answers with the documented default of that parameter ([`RETURN_VALUES_NONE`]): "if ReturnValues is not specified,
    or if its value is NONE, then nothing is returned" (`PutItem$ReturnValues`)

    A call that carries the parameter answers for this key with the value it named, and one that names none carries NO
    value for it

    https://github.com/aws/aws-emulator/tree/main/services/service-com-amazonaws-dynamodb-dynamodb-20120810 (CC0-1.0)

with, in `RequestKeys`, the method setting each value from the parameter a handler passes (`returning`, the value it is
given or its default; `reporting_capacity`, the value it is given or none), in `condition_context`, the key each value
is given as, and, in each operation's handler, the member of its request it passes each method for the action it
authorizes:

    .returning(input.return_values.as_deref())
    .reporting_capacity(input.return_consumed_capacity.as_deref()),

This script reads the emulator's source, never running it: the methods of `RequestKeys` taking a request's parameter,
the key `condition_context` gives the value each sets as and the default it sets where the request gives none, and, in
each handler, every call of one of those methods with what it passes and, where the call is in the keys a handler
passes the authorization with an action named as a literal, that action. What a call passes is spelled as botocore's
DynamoDB model names it where it is a member of the handler's request (`input.return_values`, ReturnValues), as the
emulator's Rust names it in snake case, and is kept as the emulator writes it otherwise (the parameter of a
transaction's item, `requested.return_values_on_condition_check_failure()`). A source written otherwise than this
reading reads is refused, so a changed emulator fails rather than giving a reading. Nothing in the output is written by
hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_dynamodb_request_keys.py           # rewrite the vendored file from the sources
    python3 tools/aws/fetch_dynamodb_request_keys.py --verify  # online: the file still says what they do
"""
from __future__ import annotations

import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_eks_conditions import fetch_url
from fetch_ses_sending_conditions import (LITERAL_RE, PAIRS, STRING_CONSTANT_RE, body, closing, constants,
                                          masked, snake)
from regen_partitions import resolve_botocore_data
from request_shapes import load_model

REPOSITORY = "https://github.com/aws/aws-emulator"
CRATE = "services/service-com-amazonaws-dynamodb-dynamodb-20120810"
# The crate's handlers, one file each; the module list naming them is generated when the crate is built.
LISTING = f"https://api.github.com/repos/aws/aws-emulator/contents/{CRATE}/src/ops"
RAW = f"https://raw.githubusercontent.com/aws/aws-emulator/main/{CRATE}/src/"
AUTHORIZATION = RAW + "state/authorization.rs"
MODEL = Path("dynamodb/2012-08-10")
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/dynamodb-request-keys.json"
# What the sources say, the fields a refresh compares; the date they were read on is no change.
FIELDS = ("methods", "handlers")

# A method of `RequestKeys` taking a parameter of the request, and the two ways it sets a value from it: the value it
# is given or a default, and the value it is given or none.
METHOD_RE = re.compile(r"\bpub fn (?P<method>\w+)\(mut self, (?P<parameter>\w+): Option<&str>\) -> Self\b")
DEFAULTED_RE = re.compile(r"^self\.(?P<field>\w+)=Some\((?P<parameter>\w+)\.unwrap_or\((?P<default>[A-Z_]+)\)"
                          r"\.to_string\(\)\);self$")
NAMED_RE = re.compile(r"^self\.(?P<field>\w+)=match(?P<parameter>\w+)\{Some\((?P<value>\w+)\)=>(?P<type>\w+)::"
                      r"(?P<named>\w+)\((?P=value)\.to_string\(\)\),None=>(?P=type)::(?P<none>\w+),?\};self$")
# How `condition_context` gives a key such a value: the value a field holds, and the value of a field's variant naming
# one.
GIVEN_RE = re.compile(r"ifletSome\((?P<value>\w+)\)=keys\.(?P<field>\w+)\.as_deref\(\)\{context\.push\(\("
                      r"(?P<key>[A-Z_]+)\.to_string\(\),(?P=value)\.to_string\(\),?\)\);\}")
VARIANT_RE = re.compile(r"iflet(?P<type>\w+)::(?P<variant>\w+)\((?P<value>\w+)\)=&keys\.(?P<field>\w+)\{context\."
                        r"push\(\((?P<key>[A-Z_]+)\.to_string\(\),(?P=value)\.clone\(\),?\)\);\}")
# The keys a handler passes the authorization with, behind the action it authorizes and the time.
KEYS_RE = re.compile(r"&crate::state::authorization::RequestKeys::(?P<constructor>\w+)\(")
ACTION_RE = re.compile(r'^"(?P<action>dynamodb:[A-Z][A-Za-z]+)"$')
# A member of the handler's request, as a call passes it.
MEMBER_RE = re.compile(r"^input\.(?P<member>\w+)(?:\.as_deref\(\))?$")


def compact(code: str) -> str:
    return re.sub(r"\s+", "", code)


def authorization(source: str) -> dict[str, dict]:
    """Each method of `RequestKeys` taking a parameter of the request, by name: the key it gives the value it sets, and
    the default it sets where the request gives none. A value `condition_context` gives as a key that no method read
    here sets is refused, so a method written otherwise than this reading reads fails rather than dropping its key."""
    code = masked(source)
    names = constants(source, STRING_CONSTANT_RE)
    start, end = body(code, r"\bfn condition_context\(", AUTHORIZATION)
    context = compact(code[start:end])
    given = {found.group("field"): found.group("key") for found in GIVEN_RE.finditer(context)}
    variants = {found.group("field"): (found.group("type"), found.group("variant"), found.group("key"))
                for found in VARIANT_RE.finditer(context)}
    methods, fields = {}, set()
    for found in METHOD_RE.finditer(code):
        opening = code.index("{", found.end())
        setting = compact(code[opening + 1:closing(code, opening)])
        defaulted, named = DEFAULTED_RE.match(setting), NAMED_RE.match(setting)
        if defaulted and defaulted.group("parameter") == found.group("parameter") \
                and defaulted.group("field") in given and defaulted.group("default") in names:
            methods[found.group("method")] = {"key": names.get(given[defaulted.group("field")]),
                                              "default": names[defaulted.group("default")]}
            fields.add(defaulted.group("field"))
        elif named and named.group("parameter") == found.group("parameter") \
                and variants.get(named.group("field"), ())[:2] == (named.group("type"), named.group("named")):
            methods[found.group("method")] = {"key": names.get(variants[named.group("field")][2])}
            fields.add(named.group("field"))
        else:
            raise ValueError(f"{AUTHORIZATION}: RequestKeys::{found.group('method')} sets {setting}, which this "
                             f"reading does not read")
        if methods[found.group("method")]["key"] is None:
            raise ValueError(f"{AUTHORIZATION}: condition_context gives RequestKeys::{found.group('method')}'s value "
                             f"as a key it declares no name of")
    unset = sorted((set(given) | set(variants)) - fields)
    if unset:
        raise ValueError(f"{AUTHORIZATION}: condition_context gives {', '.join(unset)} as a key, which no method of "
                         f"RequestKeys this reading reads sets: its layout changed")
    if not methods:
        raise ValueError(f"{AUTHORIZATION}: RequestKeys has no method taking a parameter of the request: its layout "
                         f"changed")
    return dict(sorted(methods.items()))


def arguments(source: str, code: str, opening: int) -> list[tuple[int, str]]:
    """The arguments of the call whose bracket opens at `opening` in `code` (the source masked), each with its place,
    as the source writes them, whitespace and comments left out."""
    end = closing(code, opening)
    spans, depth, start = [], 0, opening + 1
    for index in range(opening + 1, end):
        if code[index] in PAIRS:
            depth += 1
        elif code[index] in PAIRS.values():
            depth -= 1
        elif code[index] == "," and depth == 0:
            spans.append((start, index))
            start = index + 1
    spans.append((start, end))
    written = [(start, compact(LITERAL_RE.sub(lambda found: "" if found.group(0).startswith("/") else found.group(0),
                                              source[start:stop]))) for start, stop in spans]
    return [(start, text) for start, text in written if text]


def opened(code: str, at: int) -> int:
    """The place of the bracket opening the call `at` is an argument of."""
    depth = 0
    for index in range(at - 1, -1, -1):
        if code[index] in ")]}":
            depth += 1
        elif code[index] in "([{":
            if depth == 0:
                return index
            depth -= 1
    raise ValueError(f"the place {at} is in no call")


def chain(code: str, end: int) -> list[tuple[str, int, int]]:
    """The methods called one after another on what ends at `end` in `code`: each name and its brackets' places."""
    links = []
    index = end + 1
    while True:
        while index < len(code) and code[index].isspace():
            index += 1
        found = re.match(r"\.(?P<method>\w+)\(", code[index:])
        if found is None:
            return links
        opening = index + found.end() - 1
        links.append((found.group("method"), opening, closing(code, opening)))
        index = links[-1][2] + 1


def member(model: dict, operation: str, rust: str) -> str:
    """A member of the operation's request as botocore's model names it, from the emulator's Rust name of it."""
    shape = model["operations"][operation]["input"]["shape"]
    named = [name for name in model["shapes"][shape].get("members", {}) if snake(name) == rust]
    if len(named) != 1:
        raise ValueError(f"{operation}'s request has {len(named)} members named {rust} in Rust, not one")
    return named[0]


def handler(source: str, methods: dict[str, dict], where: str) -> list[dict]:
    """Every call in a handler of a method taking a parameter of the request: the method, what it passes, and the action
    of the keys it is in where the handler passes them the authorization behind an action named as a literal."""
    code = masked(source)
    placed = {}
    for found in KEYS_RE.finditer(code):
        given = arguments(source, code, opened(code, found.start()))
        at = next((index for index, (start, _) in enumerate(given) if start <= found.start()
                   and (index + 1 == len(given) or given[index + 1][0] > found.start())), None)
        action = ACTION_RE.match(given[at - 2][1]) if at is not None and at >= 2 and given[at - 1][1] == "now" else None
        opening = code.index("(", found.end() - 1)
        for method, link_opening, _ in chain(code, closing(code, opening)):
            if method in methods:
                placed[link_opening] = action.group("action") if action else None
    calls = []
    for method in methods:
        for found in re.finditer(rf"\.{method}\(", code):
            opening = found.end() - 1
            passed = arguments(source, code, opening)
            if len(passed) != 1:
                # Each of the methods takes one value: a call passing another number is of another type's method.
                continue
            call = {"method": method, "argument": passed[0][1]}
            if placed.get(opening):
                call["action"] = placed[opening]
            calls.append((opening, call))
    return [call for _, call in sorted(calls, key=lambda each: each[0])]


def handler_files(listing: str) -> list[str]:
    """The handlers' files of the crate's directory of them, as GitHub lists it."""
    entries = json.loads(listing)
    if not isinstance(entries, list):
        raise ValueError(f"{LISTING} lists no files: {str(entries)[:200]}")
    return sorted(entry["name"] for entry in entries
                  if entry.get("type") == "file" and entry["name"].endswith(".rs") and entry["name"] != "mod.rs")


def operation_named(model: dict, file: str) -> str:
    """The operation of botocore's model a handler's file is named for (`batch_get_item.rs`, BatchGetItem)."""
    named = [operation for operation in model["operations"] if snake(operation) == file.removesuffix(".rs")]
    if len(named) != 1:
        raise ValueError(f"botocore's DynamoDB model has {len(named)} operations named {file}, not one")
    return named[0]


def read_all(fetch=fetch_url) -> dict[str, str]:
    """The crate's list of handlers, each handler and the authorization module."""
    listing = fetch(LISTING)
    return {LISTING: listing, AUTHORIZATION: fetch(AUTHORIZATION),
            **{RAW + "ops/" + name: fetch(RAW + "ops/" + name) for name in handler_files(listing)}}


def build(fetch, model: dict | None = None, provenance: str | None = None) -> dict:
    if model is None:
        data, provenance = resolve_botocore_data(None)
        model = load_model(data, MODEL)
    methods = authorization(fetch(AUTHORIZATION))
    handlers = []
    for file in handler_files(fetch(LISTING)):
        calls = handler(fetch(RAW + "ops/" + file), methods, RAW + "ops/" + file)
        if not calls:
            continue
        operation = operation_named(model, file)
        for call in calls:
            passed = MEMBER_RE.match(call["argument"])
            if passed:
                call["member"] = member(model, operation, passed.group("member"))
        handlers.append({"file": file, "operation": operation, "calls": calls})
    if not handlers:
        raise ValueError(f"no handler of {LISTING} passes a parameter of its request: its layout changed")
    return {
        "_source": {
            "repository": f"{REPOSITORY}/tree/main/{CRATE}",
            "files": [AUTHORIZATION, LISTING],
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "botocore": provenance,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "license": "CC0-1.0",
            "note": "AWS's emulator of DynamoDB: each method of its request keys taking a parameter of the request, "
                    "with the condition key it gives the value it sets and the default it sets where the request "
                    "gives none; and, for each operation's handler, every call of one of those methods, with what it "
                    "passes (the member of the request, as botocore names it, where it is one), and the action the "
                    "handler authorizes the keys the call is in for, where it names it as a literal.",
        },
        "methods": methods,
        "handlers": handlers,
    }


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    """Whether the sources now give something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(pages.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, read_all, FIELDS, fetch, build,
                                "AWS's emulator of DynamoDB", "dynamodb-condition-keys-sync",
                                lambda built: f"{len(built['methods'])} methods, {len(built['handlers'])} handlers")


if __name__ == "__main__":
    sys.exit(main())
