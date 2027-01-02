#!/usr/bin/env python3
"""Vendor how AWS Tools for PowerShell names the cmdlet of every operation of every AWS service, as AWS publishes the
configuration it generates them from, into tools/aws/sources/powershell-service-operations.json, a source of the
request-resources table (tools/aws/regen_iam_request_resources.py, `powershell_creates`).

AWS generates a cmdlet for each operation of a service from the service's configuration, which names the operation by
a verb of PowerShell's approved verbs and a noun, the operation's request and response by their names in the service's
model, and the configuration by the service's `ServiceId`, botocore's `metadata.serviceId`:

    <ServiceId>EC2</ServiceId>
    ...
    <ServiceOperation MethodName="BundleInstance" OutputProperty="BundleTask" Verb="New" Noun="InstanceBundle" ... >

    https://github.com/aws/aws-tools-for-powershell/tree/main/generator/AWSPSGeneratorLib/Config/ServiceConfig
    (Apache-2.0)

Microsoft's list of approved verbs gives what each means, and is vendored too, every verb of each of its tables by its
name, with the table's heading, its alias, its action and the synonyms it is used for, as written (`VERBS`, read from
the page's source, `VERB_SOURCE`):

    | [`New`][17] (`n`) | Creates a resource. (The `Set` verb can also be used ...) | `Create`, `Generate`, ... |

Every configuration in the directory is read, never built or run: the text of each element of its root holding text
(`ServiceId`, `C2jFilename`, `ServiceNounPrefix`, ...), its verb and noun mappings, and each operation by its
`MethodName`, with every other attribute it is given, as written.
"""
from __future__ import annotations

import argparse
import json
import re
import sys
import xml.etree.ElementTree as ElementTree
from collections.abc import Callable, Mapping
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from vendored_sources import fetch_url

DIRECTORY = "generator/AWSPSGeneratorLib/Config/ServiceConfig"
PAGE = f"https://github.com/aws/aws-tools-for-powershell/tree/main/{DIRECTORY}"
LISTING = f"https://api.github.com/repos/aws/aws-tools-for-powershell/contents/{DIRECTORY}"
RAW = f"https://raw.githubusercontent.com/aws/aws-tools-for-powershell/main/{DIRECTORY}/"
VERBS = ("https://learn.microsoft.com/en-us/powershell/scripting/developer/cmdlet/"
         "approved-verbs-for-windows-powershell-commands")
VERB_SOURCE = ("https://raw.githubusercontent.com/MicrosoftDocs/PowerShell-Docs/main/reference/docs-conceptual/"
               "developer/cmdlet/approved-verbs-for-windows-powershell-commands.md")
# A row of a table of the verbs: the verb, linked, its alias, its action, and the synonyms it is used for.
VERB_ROW_RE = re.compile(r"^\|\s*\[`(?P<verb>[A-Za-z]+)`\]\[[^\]]*\]\s*\(`(?P<alias>[a-z]+)`\)\s*\|(?P<action>[^|]*)"
                         r"\|(?P<avoid>[^|]*)\|\s*$")
HEADING_RE = re.compile(r"^##\s+(?P<heading>.+?)\s*$")
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/powershell-service-operations.json"
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
FIELDS = ("services", "verbs")
# The elements of a configuration's root naming a verb or a noun by another.
MAPPINGS = {"VerbMappings": "verbMappings", "NounMappings": "nounMappings"}


def configurations(fetch: Callable[[str], str]) -> list[str]:
    """The name of each configuration in the directory, in order."""
    entries = json.loads(fetch(LISTING))
    if not isinstance(entries, list) or not entries:
        raise ValueError(f"{LISTING} lists nothing: {str(entries)[:200]}")
    return sorted(entry["name"] for entry in entries if entry.get("type") == "file" and entry["name"].endswith(".xml"))


def verbs(text: str) -> dict[str, dict]:
    """Every approved verb the page's tables give, by its name: the heading of its table, its alias, its action and the
    synonyms it is used for, as written, their code marks aside."""
    found: dict[str, dict] = {}
    heading = None
    for line in text.splitlines():
        if title := HEADING_RE.match(line):
            heading = title.group("heading")
        if row := VERB_ROW_RE.match(line):
            verb = row.group("verb")
            if verb in found:
                raise ValueError(f"{VERB_SOURCE} gives the verb {verb} twice")
            found[verb] = {"group": heading, "alias": row.group("alias"),
                           "action": row.group("action").strip().replace("`", ""),
                           "avoid": [word.strip().strip("`") for word in row.group("avoid").split(",")
                                     if word.strip()]}
    if not found:
        raise ValueError(f"{VERB_SOURCE} gives no verb")
    return dict(sorted(found.items()))


def fetch_all(fetch: Callable[[str], str] = fetch_url) -> dict[str, str]:
    """The directory's listing, each configuration it lists and the approved verbs' page, by URL."""
    pages = {LISTING: fetch(LISTING), VERB_SOURCE: fetch(VERB_SOURCE)}
    for name in configurations(pages.__getitem__):
        pages[RAW + name] = fetch(RAW + name)
    return pages


def configuration(text: str, where: str) -> dict:
    """What a configuration says: each element of its root holding text, by its name, the verbs and nouns it maps to
    others, and each operation by its `MethodName`, with every other attribute as written."""
    root = ElementTree.fromstring(text)
    found: dict = {}
    for element in root:
        if len(element) == 0 and element.text and element.text.strip():
            found[element.tag] = element.text.strip()
    for tag, key in MAPPINGS.items():
        element = root.find(tag)
        mapped = {item.get("From"): item.get("To") for item in (element if element is not None else [])}
        if mapped:
            found[key] = dict(sorted(mapped.items()))
    operations = {}
    for operation in root.iter("ServiceOperation"):
        name = operation.get("MethodName")
        if not name:
            raise ValueError(f"{where} gives an operation no MethodName")
        if name in operations:
            raise ValueError(f"{where} gives the operation {name} twice")
        operations[name] = {key: value for key, value in operation.attrib.items() if key != "MethodName"}
    found["operations"] = dict(sorted(operations.items()))
    return found


def build(pages: Mapping[str, str]) -> dict:
    names = configurations(pages.__getitem__)
    return {
        "_source": {
            "pages": [PAGE, VERBS],
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each configuration AWS Tools for PowerShell generates the cmdlets of an AWS service from, by its "
                    "file: the text of each element of its root, its verb and noun mappings, and each operation by "
                    "its MethodName with every other attribute as written (Apache-2.0); and each verb of Microsoft's "
                    "approved verbs for PowerShell commands, from the page's source in MicrosoftDocs/PowerShell-Docs "
                    "(CC BY 4.0), with its table's heading, alias, action and synonyms, as written.",
        },
        "services": {name: configuration(pages[RAW + name], name) for name in names},
        "verbs": verbs(pages[VERB_SOURCE]),
    }


def dumps(document: dict) -> str:
    """The vendored file: a line to each operation, so a changed cmdlet is a changed line."""
    lines = ["{", f' "_source": {json.dumps(document["_source"])},', ' "services": {']
    services = list(document["services"].items())
    for index, (name, service) in enumerate(services):
        lines.append(f"  {json.dumps(name)}: {{")
        head = [f"   {json.dumps(key)}: {json.dumps(value)}," for key, value in service.items() if key != "operations"]
        lines += head + ['   "operations": {']
        lines += vendored_sources.member_lines(service["operations"], "    ")
        lines += ["   }", "  }" + ("," if index < len(services) - 1 else "")]
    lines += [" },", ' "verbs": {']
    lines += vendored_sources.member_lines(document["verbs"], "  ")
    lines += [" }", "}"]
    return "\n".join(lines) + "\n"


def stale(vendored: Mapping, pages: Mapping[str, str]) -> bool:
    """Whether the configurations now say something other than the vendored file, its date aside."""
    return vendored_sources.stale(dict(vendored), build(pages), FIELDS)


def main(argv: list[str] | None = None, fetch: Callable[[str], str] = fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the configurations")
    args = parser.parse_args(argv)
    try:
        pages = fetch_all(fetch)
    except OSError as e:
        print(f"error: could not read AWS Tools for PowerShell's configurations ({e})", file=sys.stderr)
        return 2
    relative = OUTPUT.relative_to(REPO_ROOT)
    if args.verify:
        if stale(json.loads(OUTPUT.read_text(encoding="utf-8")), pages):
            print(f"error: {relative} no longer says what AWS Tools for PowerShell's configurations or the "
                  f"approved verbs say: run "
                  f"tools/aws/fetch_powershell_service_operations.py, then make iam-request-resources-sync",
                  file=sys.stderr)
            return 1
        print(f"{relative} matches AWS Tools for PowerShell's configurations")
        return 0
    built = build(pages)
    OUTPUT.write_text(dumps(built), encoding="utf-8")
    print(f"wrote {relative} ({sum(len(s['operations']) for s in built['services'].values())} operations of "
          f"{len(built['services'])} services, {len(built['verbs'])} verbs)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
