#!/usr/bin/env python3
"""Vendor the calls each Cloud Control API resource handler makes, as AWS's emulator publishes them, into
tools/aws/sources/cloudcontrol-handler-calls.json, a source of the Cloud Control handler request table.

A resource type's schema lists the IAM actions a handler may need, and does not say which of them a request takes.
AWS's emulator says which calls each handler it implements makes: "a provider publishes the calls it really makes and
nothing else: a call it does not make is not a permission the work needs".

    fn handler_calls(&self, operation: &str) -> &'static [&'static str] {
        const CREATE: &[&str] = &["sqs:CreateQueue"];
        match operation {
            crate::state::OPERATION_CREATE => CREATE,
            _ => &[],
        }
    }

    https://github.com/aws/aws-emulator/tree/main/services/service-com-amazonaws-cloudcontrol-cloudapiservice (CC0-1.0)

This script reads each provider's source, never building or running it, and records by resource type the calls of each
operation and the SDK client the handler relays a refusal of (`relayed_client`), where it relays one. A provider whose
type name is not a constant is recorded as unread. Beside them it records, from the resource schemas AWS publishes, the
properties of the type and those of its primary identifier, which name the resource a call is made on:

    https://schema.cloudformation.us-east-1.amazonaws.com/CloudformationSchema.zip

Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_cloudcontrol_handler_calls.py           # rewrite the vendored file
    python3 tools/aws/fetch_cloudcontrol_handler_calls.py --verify  # online: the file still says what AWS does
"""
from __future__ import annotations

import json
import re
import sys
import zipfile
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_eks_conditions import fetch_url
from regen_cfn_handler_permissions import fetch_schemas
from regen_cfn_schema_surface import ARCHIVE_URL

EMULATOR = ("https://github.com/aws/aws-emulator/tree/main/services/"
            "service-com-amazonaws-cloudcontrol-cloudapiservice/src/state/native")
RAW = ("https://raw.githubusercontent.com/aws/aws-emulator/main/services/"
       "service-com-amazonaws-cloudcontrol-cloudapiservice/src/state/")
PROVIDERS = RAW + "native.rs"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/cloudcontrol-handler-calls.json"
# What --verify compares, the file's date aside.
FIELDS = ("types", "unread")
PROPERTY = "/properties/"

# What braces are not counted in, and comments, which hold code of their own.
TOKEN = re.compile(r'(?P<comment>//[^\n]*|/\*.*?\*/)|r#".*?"#|"(?:\\.|[^"\\])*"|\'(?:\\.|[^\'\\])\'', re.S)
MODULE = re.compile(r"^(?:pub(?:\([a-z]+\))? )?mod (\w+);", re.M)
TEXT_CONSTANT = re.compile(r'const (\w+): &(?:\'static )?str = "([^"]*)";')
LIST_CONSTANT = re.compile(r"const (\w+): &\[&str\] = &\[(.*?)\];", re.S)
PROVIDER = re.compile(r"impl NativeResourceProvider for (\w+)[^{]*(?=\{)")
OPERATION = r"crate::state::(?:OPERATION|ACTION)_(?:CREATE|READ|UPDATE|DELETE|LIST)"
ARM = re.compile(rf"\|?\s*({OPERATION}(?:\s*\|\s*{OPERATION})*)\s*=>\s*(\w+),")
NO_CALL_ARM = re.compile(r"_\s*=>\s*&\[\],")
CALL = re.compile(r"[a-z0-9-]+:[A-Za-z0-9]+")


def code(source: str) -> str:
    """The source without its comments."""
    return TOKEN.sub(lambda token: "" if token["comment"] else token[0], source)


def block(source: str, start: int) -> str:
    """What the braces opening at `start` hold."""
    blank = TOKEN.sub(lambda token: " " * len(token[0]), source)
    depth = 0
    for at in range(start, len(blank)):
        depth += {"{": 1, "}": -1}.get(blank[at], 0)
        if depth == 0:
            return source[start + 1:at]
    raise ValueError("a block is never closed")


def function(body: str, name: str) -> str | None:
    """The body of the function `name`, or None when the provider leaves it to the trait."""
    found = re.search(rf"fn {name}\([^{{]*(?=\{{)", body)
    return block(body, found.end()).strip() if found else None


def handler_calls(where: str, body: str, texts: dict[str, str]) -> dict[str, list[str]]:
    """The calls of each operation, by the operation's name."""
    lists = {}
    for name, items in LIST_CONSTANT.findall(body):
        calls = [item.strip() for item in items.split(",") if item.strip()]
        lists[name] = [item[1:-1] if item.startswith('"') else texts.get(item, item) for item in calls]
    matched = re.search(r"match operation (?=\{)", body)
    if matched is None:
        raise ValueError(f"{where} does not give its calls by operation")
    arms = block(body, matched.end())
    # Every arm is read, so a call written another way fails rather than going missing.
    if NO_CALL_ARM.sub("", ARM.sub("", arms)).strip():
        raise ValueError(f"{where} gives its calls in a way this script does not read: {arms.strip()}")
    found = {}
    for operations, name in ARM.findall(arms):
        if not lists.get(name) or not all(CALL.fullmatch(call) for call in lists[name]):
            raise ValueError(f"{where} names the calls {name}, which are not '<service>:<operation>' strings")
        for operation in operations.split("|"):
            found[operation.strip().rsplit("_", 1)[1].lower()] = lists[name]
    return found


def providers(module: str, source: str) -> tuple[dict[str, dict], list[str]]:
    """What each provider of the module publishes, by resource type, and those naming their type by no constant."""
    source = code(source)
    texts = dict(TEXT_CONSTANT.findall(source))
    found, unread = {}, []
    for provider in PROVIDER.finditer(source):
        where, body = f"{module}.rs {provider[1]}", block(source, provider.end())
        calls = function(body, "handler_calls")
        if calls is None:
            continue
        resource_type = texts.get(function(body, "type_name") or "")
        if resource_type is None:
            unread.append(where)
            continue
        entry: dict = {"calls": handler_calls(where, calls, texts)}
        client = function(body, "relayed_client")
        if client is not None:
            named = re.fullmatch(r"Some\((\w+)\)", client)
            if named is None or named[1] not in texts:
                raise ValueError(f"{where} relays a client this script does not read: {client}")
            entry["client"] = texts[named[1]]
        found[resource_type] = entry
    return found, unread


def top_level(resource_type: str, pointers: list[str]) -> list[str]:
    """The properties the pointers name, each a property of the resource itself."""
    names = [pointer.removeprefix(PROPERTY) for pointer in pointers]
    if not names or any(not pointer.startswith(PROPERTY) or "/" in name for pointer, name in zip(pointers, names)):
        raise ValueError(f"{resource_type}'s primary identifier is not made of its own properties: {pointers}")
    return names


def read_all(fetch, schemas=fetch_schemas) -> dict[str, str]:
    """The emulator's list of providers, each provider's module and the resource schemas, by URL."""
    read = {PROVIDERS: fetch(PROVIDERS)}
    for module in MODULE.findall(code(read[PROVIDERS])):
        read[f"{RAW}native/{module}.rs"] = fetch(f"{RAW}native/{module}.rs")
    try:
        read[ARCHIVE_URL] = json.dumps(schemas(None)[0])
    except zipfile.BadZipFile as e:
        raise OSError(f"{ARCHIVE_URL} is not an archive") from e
    return read


def build(page) -> dict:
    types: dict[str, dict] = {}
    unread: list[str] = []
    for module in MODULE.findall(code(page(PROVIDERS))):
        found, dynamic = providers(module, page(f"{RAW}native/{module}.rs"))
        types.update(found)
        unread += dynamic
    if not types:
        raise ValueError("no provider publishes a call, so the emulator no longer reads as it did")
    schemas = {schema["typeName"]: schema for schema in json.loads(page(ARCHIVE_URL))}
    for resource_type, entry in types.items():
        schema = schemas[resource_type]
        entry["identifier"] = top_level(resource_type, schema["primaryIdentifier"])
        read_only = set(schema.get("readOnlyProperties", []))
        entry["properties"] = sorted(name for name in schema["properties"] if PROPERTY + name not in read_only)
        entry["required"] = sorted(schema.get("required", []))
    return {
        "_source": {
            "emulator": EMULATOR,
            "schemas": ARCHIVE_URL,
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The calls each resource handler of AWS's emulator makes, by operation, in its order, with the SDK "
                    "client it relays a refusal of; and the properties a request may set, those it "
                    "must and the primary identifier of each type's "
                    "schema. "
                    "'unread' are the providers whose resource type is no constant.",
        },
        "types": dict(sorted(types.items())),
        "unread": sorted(unread),
    }


def main(argv: list[str] | None = None, fetch=fetch_url, schemas=fetch_schemas) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, lambda fetch_text: read_all(fetch_text, schemas),
                                FIELDS, fetch, build, "AWS's emulator and resource schemas",
                                "cloudcontrol-handler-requests-sync",
                                lambda built: f"{len(built['types'])} resource types")


if __name__ == "__main__":
    sys.exit(main())
