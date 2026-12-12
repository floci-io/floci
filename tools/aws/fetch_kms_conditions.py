#!/usr/bin/env python3
"""Vendor what the Service Authorization Reference and the KMS developer guide say each KMS condition key holds into
tools/aws/sources/kms-condition-keys.json, a source of the request condition key table.

AWS's Service Reference lists the keys each KMS action takes, and botocore models each request, but neither says what
a key holds when no request member is named as it is. The Service Authorization Reference's table of the keys KMS
defines says it in words:

    kms:CallerAccount  Filters access to specified AWS KMS operations based on the AWS account ID of the caller. You
    can use this condition key to allow or deny access to all IAM users and roles in an AWS account in a single policy
    statement

    kms:EncryptionContext:${EncryptionContextKey}  Filters access to a symmetric AWS KMS key based on the encryption
    context in a cryptographic operation. This condition evaluates the key and value in each key-value encryption
    context pair

    kms:EncryptionContextKeys  Filters access to a symmetric AWS KMS key based on the encryption context in a
    cryptographic operation. This condition key evaluates only the key in each key-value encryption context pair

    https://docs.aws.amazon.com/service-authorization/latest/reference/list_kms.html

The developer guide's page of KMS condition keys gives each key a section, with a table of the operations it applies to,
and says in words which parameter of the request it reads, where it is not named as the key:

    You can use this condition key to control access to the GenerateDataKeyPair and GenerateDataKeyPairWithoutPlaintext
    operations based on the value of the KeyPairSpec parameter in the request.

    You can use this condition key to limit the values that principals can specify in the PendingWindowInDays parameter
    of a ScheduleKeyDeletion request.

    You can use this condition key to control access to the CreateGrant operation based on the SourceArn value in the
    Constraints parameter of the request.

    To satisfy this condition, the value of the KeyId parameter in the request must be a matching alias name or alias
    ARN. [...] the value of the KeyId parameter in the request is alias/finance-key or an alias ARN with that alias
    name, such as arn:aws:kms:us-west-2:111122223333:alias/finance-key.

    The grant constraint can be one of two types: EncryptionContextEquals or EncryptionContextSubset. You can use this
    condition key to check that the request contains one type or the other.

    If the request doesn't include the PolicyName parameter, the value of the condition key is default.

    You can use this condition key to control access to the ReEncrypt operation based on whether the request specifies
    a destination KMS key that is the same one used for the original encryption.

    https://docs.aws.amazon.com/kms/latest/developerguide/conditions-kms.html

This script copies every row of the reference's table of condition keys as it stands (`rows`), and what a row says its
key holds where no request member is named as the key (`keys`): a key "based on the AWS account ID of the caller" holds
the caller's account (`callerAccount`), and a key that "evaluates only the key in each key-value <pair> pair" holds the
key of each pair the key whose row says it "evaluates the key and value in each key-value <pair> pair" is read from
(`keysOf`). From the guide it reads, for each key whose section names the parameter it reads (`member`), with the
operations its sentence names, or else every operation its table gives (`operations`):

  - a parameter whose value has to be "a matching <kind> name or <kind> ARN", where the key holds the name: the start
    of the name its example gives, up to its first slash (`prefix`, `alias/`);
  - the types a request "contains one type or the other" of, where the key holds the name of each type the request
    has (`names`), the member holding them left to the request's model;
  - the value of the key when the request does not include the parameter (`default`), and, where the section says
    "These operations use only [...] the <value> algorithm" of the operations its table gives beyond the ones its
    sentence names, those operations, which always give the key that value (`always`).

And for a key whose section reads no parameter but whether the request specifies a resource "that is the same one
used for" another, with the operations its sentence names, that the key holds whether the resources the operation is
checked on are the same one (`same`), which ones being left to the request resource table.

Each entry keeps the sentences it is read from. Nothing in the output is written by hand;
regen_request_condition_keys.py reads it.

Run from anywhere in the repo:
    python3 tools/aws/fetch_kms_conditions.py           # rewrite the vendored file from the page
    python3 tools/aws/fetch_kms_conditions.py --verify  # online: the file still says what the page does
"""
from __future__ import annotations

import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_eks_conditions import fetch_url, key_rows, text

PAGE = "https://docs.aws.amazon.com/service-authorization/latest/reference/list_kms.html"
GUIDE = "https://docs.aws.amazon.com/kms/latest/developerguide/conditions-kms.html"
# The pages, in the order `stale` takes them.
PAGES = (PAGE, GUIDE)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/kms-condition-keys.json"
# What --verify compares, the file's date aside.
FIELDS = ("keys", "rows")

KEY_RE = re.compile(r"^kms:\S+$")
# The section of the page holding its table of condition keys, after the tables of its actions and resource types.
KEYS_SECTION_RE = re.compile(r'<h2 id="[^"]*-policy-keys">')
CALLER_RE = re.compile(r"\bbased on the AWS account ID of the caller\b")
KEYS_ONLY_RE = re.compile(r"\bevaluates only the key in each key-value (?P<pair>[a-z]+(?: [a-z]+)*) pair\b")
KEY_AND_VALUE = r"\bevaluates the key and value in each key-value {pair} pair\b"

# The guide's section of a key: its heading names the key, and its table's fourth column the operations it applies to.
GUIDE_SECTION_RE = re.compile(r'<h2 id="conditions-kms-[^"]*">(?P<key>[^<]*)</h2>(?P<body>.*?)(?=<h2 |\Z)', re.S)
TABLE_RE = re.compile(r"<table.*?</table>", re.S)
OPERATION_RE = re.compile(r"^[A-Z][A-Za-z]+$")
# Where a section names the parameter its key reads.
VALUE_OF_RE = re.compile(r"\bbased on the value of the (?P<member>[A-Z]\w+) parameter\b")
SPECIFY_IN_RE = re.compile(r"\blimit the values that principals can specify in the (?P<member>[A-Z]\w+) parameter of "
                           r"an? (?P<operation>[A-Z]\w+) request\b")
VALUE_IN_RE = re.compile(r"\bbased on the (?P<field>[A-Z]\w+) value in the (?P<member>[A-Z]\w+) parameter of the "
                         r"request\b")
PARAMETER_RE = re.compile(r"\bthe (?P<member>[A-Z]\w+) parameter\b")
MATCHING_RE = re.compile(r"\bthe value of the (?P<member>[A-Z]\w+) parameter in the request must be a matching "
                         r"(?P<kind>[a-z]+) name or (?P=kind) ARN\b")
EXAMPLE_NAME_RE = r"\bis (?P<name>[a-z]+/\S+) or an? {kind} ARN with that {kind} name, such as (?P<arn>arn:\S+?)\.?$"
TYPES_RE = re.compile(r"\bcan be one of \w+ types: (?P<names>[A-Z]\w+(?:, [A-Z]\w+)*,? or [A-Z]\w+)\. You can use this "
                      r"condition key to check that the request contains one type or the other\b")
DEFAULT_RE = re.compile(r"\bIf the request doesn't include the (?P<member>[A-Z]\w+) parameter, the value of the "
                        r"condition key is (?P<value>[\w-]+)\b")
DEFAULT_VALUE_RE = re.compile(r"\bthe (?P<value>[A-Z][A-Z0-9_]+) \w+, which might not be specified in a request "
                              r"because it's the default value\b")
ALWAYS_RE = re.compile(r"\bThese operations use only [^.]* the (?P<value>[A-Z][A-Z0-9_]+) \w+\.")
# Where a section's key holds whether two resources a request names are the same one.
SAME_RE = re.compile(r"\bbased on whether the request specifies an? [a-z]+ [\w ]+? that is the same one used for the "
                     r"[a-z]+ [a-z]+\.")


def keys_section(page: str) -> str:
    """The page from the heading of its table of condition keys on."""
    found = KEYS_SECTION_RE.search(page)
    if found is None:
        raise ValueError(f"{PAGE} has no section of condition keys: its layout changed")
    return page[found.start():]


def prose(fragment: str) -> str:
    """A fragment of the guide as text without its examples, no space before a mark of punctuation."""
    found = text(re.sub(r"<pre.*?</pre>", " ", fragment, flags=re.S))
    return re.sub(r"\( ", "(", re.sub(r" (?=[,.;:)])", "", found))


def sentences(fragment: str) -> list[str]:
    return re.split(r"(?<=\.)\s+(?=[A-Z])", prose(fragment))


def guide_sections(page: str) -> list[tuple[str, list[str], list[str]]]:
    """Each key's section of the guide: the key, the operations its table names, each in its own cell, and the
    sentences after the table."""
    found = []
    for section in GUIDE_SECTION_RE.finditer(page):
        key = text(section.group("key"))
        table = TABLE_RE.search(section.group("body"))
        if not KEY_RE.match(key) or table is None:
            continue
        rows = re.findall(r"<tr>(.*?)</tr>", table.group(0), re.S)
        cells = re.findall(r"<td[^>]*>(.*?)</td>", rows[-1], re.S) if rows else []
        if len(cells) != 5 or text(cells[0]) != key:
            raise ValueError(f"{GUIDE} gives {key} a table of {len(cells)} columns, not the key, its condition and "
                             f"value types, its operations and its policy types: its layout changed")
        operations = [text(cell) for cell in re.findall(r"<p>(.*?)</p>", cells[3], re.S)]
        found.append((key, [name for name in operations if OPERATION_RE.match(name)],
                      sentences(section.group("body")[table.end():])))
    if not found:
        raise ValueError(f"{GUIDE} has no section of a condition key: its layout changed")
    return found


def named_operations(sentence: str, operations: list[str]) -> list[str]:
    """The operations of a key's table `sentence` names, or every one when it names none."""
    named = [name for name in operations if re.search(rf"\b{name}\b", sentence)]
    return sorted(named or operations)


def guide_entry(key: str, operations: list[str], said: list[str]) -> dict | None:
    """What a key's section of the guide says its key reads, or None where it names no parameter and no resources."""
    for sentence in said:
        if SAME_RE.search(sentence):
            return {"key": key, "same": True, "operations": named_operations(sentence, operations),
                    "sentence": sentence}
    for sentence in said:
        matching = MATCHING_RE.search(sentence)
        if matching is None:
            continue
        example_re = EXAMPLE_NAME_RE.format(kind=re.escape(matching.group("kind")))
        examples = [found for found in (re.search(example_re, other) for other in said) if found is not None]
        if len(examples) != 1 or not examples[0].group("arn").endswith(":" + examples[0].group("name")):
            raise ValueError(f"{GUIDE} gives {key} a {matching.group('kind')} name or ARN without one example of "
                             f"both: its wording changed")
        name = examples[0].group("name")
        return {"key": key, "member": matching.group("member"), "prefix": name[:name.index("/") + 1],
                "sentence": sentence, "example": examples[0].string}
    # The types and what the key checks of them are two sentences.
    types = TYPES_RE.search(" ".join(said))
    if types is not None:
        return {"key": key, "names": re.split(r",? or |, ", types.group("names")),
                "operations": named_operations(said[0], operations), "sentence": types.group(0) + ".",
                "operationsSentence": said[0]}
    found = [(sentence, match) for sentence in said
             for match in (VALUE_IN_RE.search(sentence), SPECIFY_IN_RE.search(sentence), VALUE_OF_RE.search(sentence))
             if match is not None]
    if not found:
        named = {match.group("member") for sentence in said for match in PARAMETER_RE.finditer(sentence)}
        if len(named) != 1:
            return None
        found = [(sentence, match) for sentence in said for match in [PARAMETER_RE.search(sentence)]
                 if match is not None][:1]
    members = {match.group("field") and f"{match.group('member')}.{match.group('field')}"
               if "field" in match.re.groupindex else match.group("member") for _, match in found}
    if len(members) != 1:
        raise ValueError(f"{GUIDE} gives {key} the parameters {sorted(members)}, not one: its wording changed")
    sentence = found[0][0]
    entry = {"key": key, "member": members.pop(), "operations": named_operations(sentence, operations),
             "sentence": sentence}
    defaults = [(other, match) for other in said
                for match in [DEFAULT_RE.search(other) or DEFAULT_VALUE_RE.search(other)] if match is not None]
    if defaults:
        other, match = defaults[0]
        if "member" in match.re.groupindex and match.group("member") != entry["member"]:
            raise ValueError(f"{GUIDE} gives {key} a default for {match.group('member')}, not "
                             f"{entry['member']}: its wording changed")
        entry["default"], entry["defaultSentence"] = match.group("value"), other
    always = [(other, match) for other in said for match in [ALWAYS_RE.search(other)] if match is not None]
    others = sorted(set(operations) - set(entry["operations"]))
    if always and others:
        other, match = always[0]
        if entry.get("default", match.group("value")) != match.group("value"):
            raise ValueError(f"{GUIDE} gives {key} the default {entry['default']} and {match.group('value')} on "
                             f"{', '.join(others)}: its wording changed")
        entry["always"], entry["alwaysValue"], entry["alwaysSentence"] = others, match.group("value"), other
    return entry


def build(fetch) -> dict:
    rows = key_rows(keys_section(fetch(PAGE)), KEY_RE, PAGE)
    keys = []
    for key, row in rows:
        caller = CALLER_RE.search(row)
        if caller is not None:
            keys.append({"key": key, "callerAccount": True, "row": row})
        keys_only = KEYS_ONLY_RE.search(row)
        if keys_only is None:
            continue
        paired = [other for other, other_row in rows
                  if re.search(KEY_AND_VALUE.format(pair=re.escape(keys_only.group("pair"))), other_row)]
        if len(paired) != 1:
            raise ValueError(f"{PAGE} gives {key} the key of each {keys_only.group('pair')} pair, and {len(paired)} "
                             f"keys the key and value of each such pair: its wording changed")
        keys.append({"key": key, "keysOf": paired[0], "row": row,
                     "pairedRow": next(other_row for other, other_row in rows if other == paired[0])})
    if not any(entry.get("callerAccount") for entry in keys):
        raise ValueError(f"{PAGE} gives no key the caller's account: its wording changed")
    if not any("keysOf" in entry for entry in keys):
        raise ValueError(f"{PAGE} gives no key the key of each pair another key holds: its wording changed")
    given = {entry["key"] for entry in keys}
    for key, operations, said in guide_sections(fetch(GUIDE)):
        entry = guide_entry(key, operations, said)
        if entry is not None and key not in given:
            keys.append(entry)
    for kind in ("prefix", "names", "default", "always", "same"):
        if not any(kind in entry for entry in keys):
            raise ValueError(f"{GUIDE} gives no key a {kind}: its wording changed")
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Every row of the reference's table of KMS condition keys, copied as it stands, each key whose row "
                    "says it holds the caller's account, or the key of each pair another key's row says it holds "
                    "the key and value of, with that key, and each key whose section of the guide names the "
                    "parameter it reads, or the resources it compares, with the sentences it is read from.",
        },
        "keys": sorted(keys, key=lambda entry: entry["key"]),
        "rows": [{"key": key, "row": row} for key, row in sorted(rows)],
    }


def stale(vendored: dict, page: str, guide: str) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build({PAGE: page, GUIDE: guide}.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, PAGES, FIELDS, fetch, build,
                                "the Service Authorization Reference and the KMS developer guide",
                                "request-condition-keys-sync",
                                lambda built: f"{len(built['keys'])} keys, {len(built['rows'])} rows")


if __name__ == "__main__":
    sys.exit(main())
