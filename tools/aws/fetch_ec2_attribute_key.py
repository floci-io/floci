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
whether that property is primitive or such an object. Nothing in the output is written by hand;
regen_request_condition_keys.py reads it.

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
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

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


def section(page: str) -> str:
    """The section the key's heading opens, as text, up to the next heading of the page."""
    match = re.search(r'<h[1-6][^>]*\bid="' + SECTION + r'"[^>]*>.*?</h[1-6]>(?P<body>.*?)(?=<h[1-6][^>]*\bid=|$)',
                      page, re.S)
    if match is None:
        raise ValueError(f"{PAGE} has no section #{SECTION}: its layout changed")
    return text(match.group("body"))


def _sentence(pattern: re.Pattern, where: str, what: str) -> re.Match:
    found = pattern.search(where)
    if found is None:
        raise ValueError(f"{PAGE}#{SECTION} no longer says {what}: its layout or its wording changed")
    return found


def build(fetch) -> dict:
    whole = section(fetch(PAGE))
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
                    "each example's key and the property it reads.",
        },
        "key": definition.group("key"),
        "definition": definition.group(0),
        "supports": {"object": supports.group("object"), "value": supports.group("value"),
                     "sentence": supports.group(0)},
        "excludes": {"object": excludes.group("object"), "action": excludes.group("action"),
                     "sentence": excludes.group(0)},
        "examples": [
            {"key": named.group("key"), "property": named.group("property"), "action": named.group("action"),
             "kind": "object", "sentence": named.group(0)},
            {"key": primitive.group("key"), "property": primitive.group("property"),
             "action": primitive.group("action"), "kind": "primitive", "sentence": primitive.group(0)},
        ],
    }


def fetch_url(url: str) -> str:
    request = urllib.request.Request(url, headers={"User-Agent": "floci-tools"})
    with urllib.request.urlopen(request, timeout=60) as response:
        return response.read().decode("utf-8")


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
