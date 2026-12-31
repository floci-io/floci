#!/usr/bin/env python3
"""Vendor what the IAM user guide, the IAM API reference and the Service Authorization Reference say about where an
IAM condition key's value is into tools/aws/sources/iam-condition-key-members.json, a source of the IAM condition key
table.

AWS's Service Reference lists the iam: keys each action takes, and botocore models each operation's request, but
neither says which request member carries a key named otherwise, nor which keys are a stored user's or role's. The
pages say it in words:

* The IAM user guide's table of IAM condition keys says what each key holds and the operations it is for, and the API
  reference's page on each such operation describes its request parameters in the same words:

      iam:DelegationDuration ... Filters access based on the duration of temporary access requested in a delegation
      request. ... The duration is specified in seconds ... This condition key is supported by the
      CreateDelegationRequest API operation.

      https://docs.aws.amazon.com/IAM/latest/UserGuide/reference_policies_iam-condition-keys.html

      SessionDuration  The duration for which the delegated session should remain active, in seconds.

      https://docs.aws.amazon.com/IAM/latest/APIReference/API_CreateDelegationRequest.html

* The Service Authorization Reference's table of IAM condition keys says which keys are the user's or role's own:

      iam:PermissionsBoundary  Filters access if the specified policy is set as the permissions boundary on the IAM
      entity (user or role)

      https://docs.aws.amazon.com/service-authorization/latest/reference/list_iam.html

`MEMBERS` holds, for each key the guide describes so, the guide's sentence and the API reference's, as literal
patterns; the words one captures are the words the other must use, so the join between a key and a parameter is AWS's
own wording. A parameter whose type is a structure the guide's words name a field of (the policy template ARN used to
define permissions) is followed to the type's page, which must list that field. `ENTITY_ROW` is the reference's
sentence on a key that is an IAM entity's. This script copies what those sentences name: the key, the operation, the
parameter and the field, or the key and the entity types, with each sentence as it stands. Nothing in the output is
written by hand; regen_iam_condition_keys.py reads it.

Run from anywhere in the repo:
    python3 tools/aws/fetch_iam_condition_key_members.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_iam_condition_key_members.py --verify  # online: the file still says what they do
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

from fetch_eks_conditions import key_rows
from fetch_iam_account_property_namespaces import (KEYS_PAGE, OPERATION_RE, PARAMETER_RE, REQUEST_PARAMETERS_RE,
                                                   body, fetch_url, text)

REFERENCE_PAGE = "https://docs.aws.amazon.com/service-authorization/latest/reference/list_iam.html"
API_PAGE = "https://docs.aws.amazon.com/IAM/latest/APIReference/API_{}.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/iam-condition-key-members.json"

# For each key the guide describes as a value of the request: the guide's sentence on the key, searched in the key's
# entry, and the API reference's on the request parameter, matched from the start of the parameter's description. A
# `{name}` in the second is the words the first captures as `name`, so both pages must use them. A `field` the first
# captures names the parameter's field the value is in, its words joined as botocore spells a member.
MEMBERS = (
    {"key": r"Filters access based on the (?P<what>duration) of temporary access requested in a delegation request\. "
            r"(?:\S+ )*?The duration is specified in (?P<unit>seconds)\b",
     "parameter": r"The {what} for which the delegated session should remain active, in {unit}\."},
    {"key": r"Filters access based on the (?P<field>policy template ARN) used to define (?P<what>permissions) in a "
            r"delegation request\.",
     "parameter": r"The {what} to be delegated in this delegation request\."},
    {"key": r"It allows you to control the maximum age, in (?P<unit>days), of service-specific credentials that can be "
            r"created\. The valid range for days is (?P<minimum>\d+) to (?P<maximum>\d+)\b",
     "parameter": r"The number of {unit} until the service specific credential expires\. (?:\S+ )*?Valid Range: "
                  r"Minimum value of {minimum}\. Maximum value of {maximum}\."},
    {"key": r"Specifies which (?P<what>AWS service)s can be used when managing service-specific credentials\.",
     "parameter": r"The name of the {what} that is to be associated with the credentials\."},
    {"key": r"Filters access based on the AWS identity or principal that owns the delegation request\. (?:\S+ )*?The "
            r"(?P<what>owner) of a delegation request is the AWS identity or principal\b",
     "parameter": r"The {what} ID to filter delegation requests by\."},
)
# A key the reference describes as an IAM entity's own, and the entity types it names.
ENTITY_ROW = re.compile(r"^Filters access (?:if|by) .+ (?:on|attached to) (?:the|an) IAM entity "
                        r"\((?P<first>[a-z]+) or (?P<second>[a-z]+)\)$")
# A key's entry in the guide: its name, and what follows up to the next key's.
ENTRY_RE = re.compile(r'<div id="ck_[A-Za-z0-9-]+"></div>(?P<key>iam:[A-Za-z0-9-]+)</span>(?P<entry>.*?)'
                      r'(?=<div id="ck_|$)', re.S)
# The operations a guide entry names: in a sentence, or in a list after one.
ONE_OPERATION_RE = re.compile(r"This condition key is supported by the (?P<operation>[A-Z][A-Za-z]+) API operation\.")
OPERATION_LIST_RE = re.compile(r"This condition key is supported by the following API operations:\s*</p>\s*"
                               r'<div class="itemizedlist">\s*<ul class="itemizedlist">(?P<items>.*?)</ul>', re.S)
LIST_ITEM_RE = re.compile(r'<li class="listitem">\s*<p>(?P<item>.*?)</p>\s*</li>', re.S)
# A request parameter's type when it is a structure, linked to the type's page.
STRUCTURE_RE = re.compile(r'Type: <a href="(?:\./)?API_(?P<shape>[A-Za-z]+)\.html">(?P=shape)</a> object')
# A field of a type's page: its name, and its description.
FIELD_RE = re.compile(r'<dt><span class="term">\s*<b>\s*(?P<member>[A-Za-z0-9]+)\s*</b>\s*</span></dt>\s*<dd>', re.S)
# An IAM key of the reference's table of condition keys.
KEY_RE = re.compile(r"^iam:[A-Za-z0-9-]+$")


def member_name(words: str) -> str:
    """Words joined as botocore spells an IAM member: each word's first letter upper case, an all-capitals word as a
    word (ARN is Arn)."""
    return "".join(word[:1].upper() + word[1:].lower() if word.isupper() else word[:1].upper() + word[1:]
                   for word in words.split())


def guide_entries(page: str) -> list[tuple[str, str, list[str]]]:
    """Each key the guide gives an entry, its text, and the operations it names."""
    entries = []
    for found in ENTRY_RE.finditer(body(page)):
        entry = found.group("entry")
        listed = OPERATION_LIST_RE.search(entry)
        operations = [text(item) for item in LIST_ITEM_RE.findall(listed.group("items"))] if listed \
            else ONE_OPERATION_RE.findall(text(entry))
        entries.append((found.group("key"), text(entry), operations))
    return entries


def parameters(page: str, url: str) -> tuple[str, list[tuple[str, str, str | None]]]:
    """The operation an API reference page is about, and each request parameter: its name, its description, and the
    structure its type is, if one."""
    content = body(page)
    operation = OPERATION_RE.search(content)
    section = REQUEST_PARAMETERS_RE.search(content)
    if operation is None or section is None:
        raise ValueError(f"{url} no longer gives an operation's request parameters: its layout changed")
    found = []
    for parameter in PARAMETER_RE.finditer(section.group("section")):
        structure = STRUCTURE_RE.search(parameter.group("description"))
        found.append((parameter.group("member"), text(parameter.group("description")),
                      structure.group("shape") if structure else None))
    return operation.group("operation"), found


def request_members(fetch) -> list[dict]:
    """Each key, operation and member the guide's and API reference's sentences in `MEMBERS` join."""
    entries = guide_entries(fetch(KEYS_PAGE))
    members = []
    for sentences in MEMBERS:
        described = [(key, operations, said) for key, entry, operations in entries
                     if (said := re.search(sentences["key"], entry))]
        if len(described) != 1:
            raise ValueError(f"{KEYS_PAGE} describes {len(described)} keys as {sentences['key']!r}, not one: its "
                             f"wording changed")
        key, operations, said = described[0]
        words = {name: re.escape(value) for name, value in said.groupdict().items()}
        pattern = re.compile(sentences["parameter"].format(**words))
        joined = []
        for operation in operations:
            url = API_PAGE.format(operation)
            named, found = parameters(fetch(url), url)
            if named != operation:
                raise ValueError(f"{url} is about {named}, not {operation}")
            joined += [(operation, member, description, structure) for member, description, structure in found
                       if pattern.match(description)]
        if len(joined) != 1:
            raise ValueError(f"the API reference describes {len(joined)} request parameters of {key}'s operations as "
                             f"{pattern.pattern!r}, not one: its wording changed")
        operation, member, description, structure = joined[0]
        entry = {"key": key, "operation": operation, "member": member, "keySentence": said.group(0),
                 "parameterSentence": pattern.match(description).group(0)}
        if said.groupdict().get("field"):
            field = member_name(said.group("field"))
            url = API_PAGE.format(structure) if structure else None
            if url is None or field not in FIELD_RE.findall(body(fetch(url))):
                raise ValueError(f"{key}: {operation}'s {member} has no field {field}, which the guide names")
            entry["member"] = f"{member}.{field}"
        members.append(entry)
    return sorted(members, key=lambda entry: (entry["operation"], entry["key"]))


def entity_keys(fetch) -> list[dict]:
    """Each key the reference describes as an IAM entity's own, with the entity types it names."""
    keys = []
    for key, row in key_rows(fetch(REFERENCE_PAGE), KEY_RE, REFERENCE_PAGE):
        described = ENTITY_ROW.match(row)
        if described is not None:
            keys.append({"key": key, "types": sorted([described.group("first"), described.group("second")]),
                         "row": row})
    if not keys:
        raise ValueError(f"{REFERENCE_PAGE} describes no key as an IAM entity's: its layout or its wording changed")
    return sorted(keys, key=lambda entry: entry["key"])


def build(fetch) -> dict:
    return {
        "_source": {
            "pages": [KEYS_PAGE, API_PAGE.format("<operation>"), REFERENCE_PAGE],
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each key the IAM user guide describes in the words the IAM API reference describes a request "
                    "parameter of one of its operations with, and each key the Service Authorization Reference "
                    "describes as an IAM entity's own, with what the sentences name, copied as they stand.",
        },
        "members": request_members(fetch),
        "entities": entity_keys(fetch),
    }


def stale(vendored: dict, fetch) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    built = build(fetch)
    return any(vendored.get(field) != built[field] for field in ("members", "entities"))


def cached(fetch):
    """`fetch`, reading each page once."""
    pages: dict[str, str] = {}
    return lambda url: pages[url] if url in pages else pages.setdefault(url, fetch(url))


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the pages")
    args = parser.parse_args(argv)
    fetch = cached(fetch)
    try:
        if args.verify:
            vendored = json.loads(OUTPUT.read_text(encoding="utf-8"))
            if stale(vendored, fetch):
                print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the IAM user guide, API reference "
                      f"and Service Authorization Reference do: run tools/aws/fetch_iam_condition_key_members.py and "
                      f"then make iam-condition-keys-sync", file=sys.stderr)
                return 1
            print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the IAM user guide, API reference and Service "
                  f"Authorization Reference")
            return 0
        built = build(fetch)
    except OSError as e:
        print(f"error: could not read the IAM user guide, API reference or Service Authorization Reference ({e})",
              file=sys.stderr)
        return 2
    OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(built['members'])} request members, "
          f"{len(built['entities'])} entity keys)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
