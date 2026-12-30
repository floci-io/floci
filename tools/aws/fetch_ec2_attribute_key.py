#!/usr/bin/env python3
"""Vendor what the EC2 user guide says the `ec2:Attribute` condition key holds into
tools/aws/sources/ec2-attribute-condition-key.json, a source of the request condition key table.

AWS's Service Reference gives many EC2 actions `ec2:Attribute` and `ec2:Attribute/${AttributeName}` on the resource
they change (ModifyFleet's `fleet`, ModifyImageAttribute's `image`) without saying what either holds, and botocore does
not say it either. The EC2 user guide's section on the key does:
    The ec2:Attribute condition key can be used for conditions that filter access by an attribute of a resource.
    This condition key supports only properties that are of a primitive data type (such as strings or integers), or
    complex AttributeValue objects that contain only a Value property (such as the Description or ImdsSupport objects
    of the ModifyImageAttribute API action). The condition key can't be used with complex objects that contain
    multiple properties, such as the LaunchPermission object of ModifyImageAttribute.
    For example, the following policy uses the ec2:Attribute/Description condition key to filter access by the
    complex Description object of the ModifyImageAttribute API action.
    The following example policy uses the ec2:Attribute condition key to filter access by the primitive Attribute
    property of the ModifyImageAttribute API action.
    https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/iam-policies-for-amazon-ec2.html#attribute-key

This script copies those sentences as they stand, with what each names: the property an `AttributeValue` object holds
its value in, the object it names as one taking multiple properties, and each example's key, the property it reads and
whether that property is primitive or such an object, with the example's policy as the page gives it (the second
compares `ec2:Attribute` to `Description`, "The condition key denies all requests that attempt to modify an image's
description"). Nothing in the output is written by hand; regen_request_condition_keys.py reads it.

Run from anywhere in the repo:
    python3 tools/aws/fetch_ec2_attribute_key.py           # rewrite the vendored file from the page
    python3 tools/aws/fetch_ec2_attribute_key.py --verify  # online: the file still says what the page does
"""
from __future__ import annotations

import argparse
import html
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

from vendored_sources import fetch_url

PAGE = "https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/iam-policies-for-amazon-ec2.html"
SECTION = "attribute-key"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/ec2-attribute-condition-key.json"

DEFINITION_RE = re.compile(r"\bThe (?P<key>ec2:Attribute) condition key can be used for conditions that filter access "
                           r"by an attribute of a resource\.")
SUPPORTS_RE = re.compile(r"\bThis condition key supports only properties that are of a primitive data type \(such as "
                         r"strings or integers\), or complex (?P<object>[A-Za-z]+) objects that contain only a "
                         r"(?P<value>[A-Za-z]+) property \(such as the (?P<first>[A-Za-z]+) or (?P<second>[A-Za-z]+) "
                         r"objects of the (?P<action>[A-Za-z]+) API action\)\.")
EXCLUDES_RE = re.compile(r"\bThe condition key can[’']t be used with complex objects that contain multiple properties, "
                         r"such as the (?P<object>[A-Za-z]+) object of (?P<action>[A-Za-z]+)\.")
NAMED_RE = re.compile(r"\bthe following policy uses the (?P<key>ec2:Attribute/(?P<property>[A-Za-z]+)) condition key "
                      r"to filter access by the complex (?P=property) object of the (?P<action>[A-Za-z]+) API action\.")
PRIMITIVE_RE = re.compile(r"\bThe following example policy uses the (?P<key>ec2:Attribute) condition key to filter "
                          r"access by the primitive (?P<property>[A-Za-z]+) property of the (?P<action>[A-Za-z]+) API "
                          r"action\.")


def text(fragment: str) -> str:
    """A fragment of a page as text, spaces collapsed, and none left before a mark an inline tag ends ahead of."""
    collapsed = re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", " ", fragment))).strip()
    return re.sub(r" (?=[.,;)])", "", re.sub(r"\( ", "(", collapsed))


def section_html(page: str) -> str:
    """The section the key's heading opens, as the page's HTML, up to the next heading of the page."""
    match = re.search(r'<h[1-6][^>]*\bid="' + SECTION + r'"[^>]*>.*?</h[1-6]>(?P<body>.*?)(?=<h[1-6][^>]*\bid=|$)',
                      page, re.S)
    if match is None:
        raise ValueError(f"{PAGE} has no section #{SECTION}: its layout changed")
    return match.group("body")


def section(page: str) -> str:
    """The section the key's heading opens, as text, up to the next heading of the page."""
    return text(section_html(page))


def policies(page: str) -> list[dict]:
    """The policies the section gives in its code blocks, in its order, each as the page writes it."""
    blocks = re.findall(r"<pre[^>]*>(.*?)</pre>", section_html(page), re.S)
    try:
        return [json.loads(html.unescape(re.sub(r"<[^>]+>", "", block))) for block in blocks]
    except json.JSONDecodeError as e:
        raise ValueError(f"{PAGE}#{SECTION} gives a policy that is no JSON document: its layout changed ({e})") from e


def statements(policy: dict) -> list[dict]:
    """The statements of `policy`, given as one object or as a list. regen_request_condition_keys.py reads the policies
    AWS gives through it too, so the two read a policy alike."""
    given = policy.get("Statement")
    return [statement for statement in (given if isinstance(given, list) else [given]) if isinstance(statement, dict)]


def compared(statement: dict) -> dict[str, list[str]]:
    """The keys `statement` compares, under any operator, each with the values it compares it to that are strings."""
    conditions = statement.get("Condition")
    found: dict[str, list[str]] = {}
    for keys in (conditions.values() if isinstance(conditions, dict) else []):
        for key, given in (keys.items() if isinstance(keys, dict) else []):
            found.setdefault(key, []).extend(
                value for value in (given if isinstance(given, list) else [given]) if isinstance(value, str))
    return found


def compared_keys(policy: dict) -> set[str]:
    """The keys the statements of `policy` compare, under any operator."""
    return {key for statement in statements(policy) for key in compared(statement)}


def example_policy(key: str, given: list[dict]) -> dict:
    """The one policy of `given` comparing `key`, the example the sentence naming `key` introduces."""
    found = [policy for policy in given if key in compared_keys(policy)]
    if len(found) != 1:
        raise ValueError(f"{PAGE}#{SECTION} gives {len(found)} policies comparing {key}, not the one its example "
                         f"sentence introduces: its layout changed")
    return found[0]


def _sentence(pattern: re.Pattern, where: str, what: str) -> re.Match:
    found = pattern.search(where)
    if found is None:
        raise ValueError(f"{PAGE}#{SECTION} no longer says {what}: its layout or its wording changed")
    return found


def build(fetch) -> dict:
    page = fetch(PAGE)
    whole = section(page)
    given = policies(page)
    definition = _sentence(DEFINITION_RE, whole, "what the ec2:Attribute key filters by")
    supports = _sentence(SUPPORTS_RE, whole, "which properties the key supports")
    excludes = _sentence(EXCLUDES_RE, whole, "which objects the key cannot be used with")
    named = _sentence(NAMED_RE, whole, "which key reads an object's value")
    primitive = _sentence(PRIMITIVE_RE, whole, "which property the key itself reads")
    if named.group("property") not in (supports.group("first"), supports.group("second")):
        raise ValueError(f"{PAGE}#{SECTION} reads {named.group('key')} from an object it does not name as one taking "
                         f"only a {supports.group('value')} property")
    return {
        "_source": {
            "page": f"{PAGE}#{SECTION}",
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The section's sentences on the ec2:Attribute key, copied as they stand, with what each names: the "
                    "property an object the key supports holds its value in, the object it cannot be used with, and "
                    "each example's key, the property it reads and its policy, as the page gives it.",
        },
        "key": definition.group("key"),
        "definition": definition.group(0),
        "supports": {"object": supports.group("object"), "value": supports.group("value"),
                     "sentence": supports.group(0)},
        "excludes": {"object": excludes.group("object"), "action": excludes.group("action"),
                     "sentence": excludes.group(0)},
        "examples": [
            {"key": named.group("key"), "property": named.group("property"), "action": named.group("action"),
             "kind": "object", "sentence": named.group(0), "policy": example_policy(named.group("key"), given)},
            {"key": primitive.group("key"), "property": primitive.group("property"),
             "action": primitive.group("action"), "kind": "primitive", "sentence": primitive.group(0),
             "policy": example_policy(primitive.group("key"), given)},
        ],
    }


def stale(vendored: dict, page: str) -> bool:
    """Whether the page now gives something other than the vendored file, its date aside."""
    built = build(lambda url: page)
    return {key: value for key, value in vendored.items() if key != "_source"} != {
        key: value for key, value in built.items() if key != "_source"}


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the page")
    args = parser.parse_args(argv)
    try:
        page = fetch(PAGE)
    except OSError as e:
        print(f"error: could not read the EC2 user guide's policy page ({e})", file=sys.stderr)
        return 2
    if args.verify:
        vendored = json.loads(OUTPUT.read_text(encoding="utf-8"))
        if stale(vendored, page):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the EC2 user guide does: run "
                  f"tools/aws/fetch_ec2_attribute_key.py and then make request-condition-keys-sync", file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the EC2 user guide")
        return 0
    built = build(lambda url: page)
    OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(built['examples'])} examples)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
