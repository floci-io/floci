#!/usr/bin/env python3
"""Vendor how `bedrock:GuardrailIdentifier` takes its value from a Bedrock Runtime inference request into
tools/aws/sources/bedrock-guardrail-condition-keys.json, a source of the request condition key table.

AWS's Service Reference gives InvokeModel and InvokeModelWithResponseStream the key `bedrock:GuardrailIdentifier`
without saying where it takes its value from, and a request carries the guardrail it applies in two members, its
identifier and its version, neither of which holds the key's value alone. The Service Authorization Reference's table
of the keys Amazon Bedrock defines says what the value is:

    bedrock:GuardrailIdentifier  Filters access by the GuardrailIdentifier containing the GuardrailArn or the
                                 GuardrailArn:NumericVersion

    https://docs.aws.amazon.com/service-authorization/latest/reference/list_amazonbedrock.html

InvokeModel's page in the API reference gives the request's members of those names:

    guardrailIdentifier  The unique identifier of the guardrail that you want to use. ...
    guardrailVersion     The version number for the guardrail. The value can also be DRAFT.

    https://docs.aws.amazon.com/bedrock/latest/APIReference/API_runtime_InvokeModel.html

and the Bedrock user guide's page on enforcing guardrails names the inference APIs the key applies to, and shows the
value a request naming a guardrail's numeric version, and one naming its DRAFT version, is checked with:

    You can apply this enforcement for the following inference APIs: Converse, ConverseStream, InvokeModel,
    InvokeModelWithResponseStream
    Example 1: Enforce the use of a specific guardrail and its numeric version
        "bedrock:GuardrailIdentifier": "arn:aws:bedrock:us-east-1:123456789012:guardrail/guardrail-id:1"
    Example 2: Enforce the use of a specific guardrail and its DRAFT version
        "bedrock:GuardrailIdentifier": "arn:aws:bedrock:us-east-1:123456789012:guardrail/guardrail-id"

    https://docs.aws.amazon.com/bedrock/latest/userguide/guardrails-permissions-id.html

The reference's table of the resource types Amazon Bedrock defines gives the type whose ARN the DRAFT example's value
is, the guardrail the request names, its ARN ending in the guardrail's ID:

    guardrail  arn:${Partition}:bedrock:${Region}:${Account}:guardrail/${GuardrailId}

This script copies the row, the sentences of the two members it names, the APIs and the two examples, as they stand,
into one entry: the key's value is the member the row names (`guardrailIdentifier`), followed by the row's separator
and the member holding the guardrail's version number (`guardrailVersion`), or the first member alone when the version
is the value that member's sentence says it can also be (`DRAFT`), as the DRAFT example's value is. It copies too the
one resource type whose ARN the DRAFT example's value is, with that ARN, so a request naming the guardrail by its ID
gives the key the ARN of the guardrail of that ID. A page saying any of it in other words, an example whose value is not
the DRAFT example's followed by the separator and the version, or a DRAFT example whose value is the ARN of no one type
ending in one variable, is refused. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_bedrock_guardrail_conditions.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_bedrock_guardrail_conditions.py --verify  # online: the file still says what they do
"""
from __future__ import annotations

import argparse
import html
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

from fetch_eks_conditions import fetch_url, key_rows

PAGE = "https://docs.aws.amazon.com/service-authorization/latest/reference/list_amazonbedrock.html"
API_PAGE = "https://docs.aws.amazon.com/bedrock/latest/APIReference/API_runtime_InvokeModel.html"
GUIDE = "https://docs.aws.amazon.com/bedrock/latest/userguide/guardrails-permissions-id.html"
PAGES = (PAGE, API_PAGE, GUIDE)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/bedrock-guardrail-condition-keys.json"

KEY_RE = re.compile(r"^bedrock:[A-Za-z]+$")
# The row giving the key's value as the guardrail's ARN, or its ARN and numeric version: the member it names, and the
# separator between the ARN and the version.
ROW_RE = re.compile(r"^Filters access by the (?P<member>[A-Za-z]+) containing the GuardrailArn or the "
                    r"GuardrailArn(?P<separator>[:/])NumericVersion$")
# Each request member of the API reference's page, by the name it gives, with what it says of it.
PARAMETER_RE = re.compile(r'<dt id="bedrock-runtime_InvokeModel-request-(?:uri-)?(?P<name>[A-Za-z]+)">.*?</dt>\s*'
                          r'<dd>(?P<said>.*?)</dd>', re.S)
# The member holding the guardrail's version number, and the value it can also hold, which is no number.
VERSION_RE = re.compile(r"^The version number for the guardrail\. The value can also be (?P<other>[A-Z]+)\.$")
# The guide's sentence naming the inference APIs the key applies to, and the list after it.
APIS_RE = re.compile(r"<p>(?P<sentence>You can apply this enforcement for the following inference APIs:)</p>\s*"
                     r'<div class="itemizedlist">(?P<list>.*?)</div>', re.S)
ITEM_RE = re.compile(r'<li class="listitem">\s*<p>(?P<item>.*?)</p>', re.S)
OPERATION_RE = re.compile(r"^[A-Z][A-Za-z]+$")
# The guide's examples enforcing a guardrail and its numeric version, or its DRAFT version, by their titles.
EXAMPLE_RE = re.compile(r'<dt><b><span class="term">(?P<title>Example \d+: Enforce the use of a specific guardrail '
                        r'and its (?P<version>numeric|DRAFT) version)</span></b></dt>')
TITLE_RE = re.compile(r'<dt><b><span class="term">Example \d+:')
# The value the first statement of an example checks the key against.
VALUE_RE = re.compile(r'"bedrock:GuardrailIdentifier": "(?P<value>[^"]+)"')
# A resource type, as the first cell of a row of the reference's table of resource types names it, and a variable of
# its ARN; the partition, Region and account are no resource's own.
TYPE_RE = re.compile(r"^[a-z][A-Za-z0-9-]*$")
VARIABLE_RE = re.compile(r"\$\{(?P<name>[A-Za-z]+)\}")
PLACED = {"Partition", "Region", "Account"}


def inline(fragment: str) -> str:
    """A fragment of a page as text: its tags dropped where they stand, so a value they split stays whole, and its
    spaces collapsed."""
    return re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", "", fragment))).strip()


def first_sentence(said: str) -> str:
    """What a member's definition says in its first paragraph, as text."""
    paragraph = re.search(r"<p>(.*?)</p>", said, re.S)
    return inline(paragraph.group(1)) if paragraph else ""


def typed(page: str, value: str) -> list[tuple[str, str]]:
    """Each resource type of the reference's page whose ARN `value` is, each variable standing for any value that holds
    no `:` or `/`, with its ARN."""
    types = []
    for name, arn in key_rows(page, TYPE_RE, PAGE):
        pattern = "".join(re.escape(part) if index % 2 == 0 else "[^:/]+"
                          for index, part in enumerate(re.split(r"(\$\{[A-Za-z]+\})", arn)))
        if arn.startswith("arn:") and re.fullmatch(pattern, value):
            types.append((name, arn))
    return types


def build(fetch) -> dict:
    page = fetch(PAGE)
    found = [(key, row, ROW_RE.match(row)) for key, row in key_rows(page, KEY_RE, PAGE)]
    found = [(key, row, matched) for key, row, matched in found if matched]
    if len(found) != 1:
        raise ValueError(f"{PAGE} gives {len(found)} keys as a guardrail's ARN or its ARN and numeric version, not "
                         f"one: its layout changed")
    key, row, matched = found[0]
    parameters = {name: first_sentence(said) for name, said in PARAMETER_RE.findall(fetch(API_PAGE))}
    named = [name for name in parameters if name.lower() == matched.group("member").lower()]
    versioned = [(name, VERSION_RE.match(said)) for name, said in parameters.items() if VERSION_RE.match(said)]
    if len(named) != 1 or len(versioned) != 1:
        raise ValueError(f"{API_PAGE} gives {len(named)} members named {matched.group('member')} and "
                         f"{len(versioned)} holding the guardrail's version number, not one each: its layout changed")
    version, other = versioned[0][0], versioned[0][1].group("other")
    guide = fetch(GUIDE)
    apis = APIS_RE.search(guide)
    operations = [inline(item) for item in ITEM_RE.findall(apis.group("list"))] if apis else []
    if not operations or not all(OPERATION_RE.match(operation) for operation in operations):
        raise ValueError(f"{GUIDE} names no inference APIs the key applies to: its layout changed")
    titles = [match.start() for match in TITLE_RE.finditer(guide)] + [len(guide)]
    examples = {}
    for example in EXAMPLE_RE.finditer(guide):
        body = guide[example.end():next(start for start in titles if start > example.start())]
        value = VALUE_RE.search(inline(body))
        if value:
            examples[example.group("version")] = {"title": example.group("title"), "value": value.group("value")}
    separator = matched.group("separator")
    if set(examples) != {"numeric", "DRAFT"} or not re.fullmatch(
            re.escape(examples["DRAFT"]["value"] + separator) + r"[1-9][0-9]*", examples["numeric"]["value"]):
        raise ValueError(f"{GUIDE} shows no value of a guardrail's DRAFT version that its numeric version's is "
                         f"followed by '{separator}' and the version: its layout changed")
    if other != "DRAFT":
        raise ValueError(f"{API_PAGE} says the guardrail's version can also be {other}, which the guide shows no "
                         f"example of: its layout changed")
    resources = typed(page, examples["DRAFT"]["value"])
    own = [variable for variable in VARIABLE_RE.findall(resources[0][1]) if variable not in PLACED] if resources else []
    if len(resources) != 1 or len(own) != 1:
        raise ValueError(f"{PAGE} gives {len(resources)} resource types whose ARN the DRAFT example's value "
                         f"{examples['DRAFT']['value']} is, not one ending in one variable: its layout changed")
    entry = {
        "key": key,
        "operations": operations,
        "member": named[0],
        "separator": separator,
        "version": version,
        "unversioned": [other],
        "type": resources[0][0],
        "arn": resources[0][1],
        "row": row,
        "memberSentence": parameters[named[0]],
        "versionSentence": parameters[version],
        "operationsSentence": apis.group("sentence"),
        "examples": [examples["numeric"], examples["DRAFT"]],
    }
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The Bedrock key whose row of the Service Authorization Reference's table of condition keys gives "
                    "its value as a guardrail's ARN, or its ARN and numeric version, with the member the row names and "
                    "the member the API reference says holds the guardrail's version number, the value it says that "
                    "member can also hold, the inference APIs the user guide names, the guide's examples of a "
                    "numeric version and of the DRAFT version, and the resource type whose ARN the DRAFT example's "
                    "value is, with that ARN, each copied as it stands.",
        },
        "keys": [entry],
    }


def stale(vendored: dict, page: str, api_page: str, guide: str) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    return vendored.get("keys") != build({PAGE: page, API_PAGE: api_page, GUIDE: guide}.__getitem__)["keys"]


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the pages")
    args = parser.parse_args(argv)
    try:
        pages = [fetch(page) for page in PAGES]
    except OSError as e:
        print(f"error: could not read the Bedrock pages ({e})", file=sys.stderr)
        return 2
    if args.verify:
        vendored = json.loads(OUTPUT.read_text(encoding="utf-8"))
        if stale(vendored, *pages):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the Bedrock pages do: run "
                  f"tools/aws/fetch_bedrock_guardrail_conditions.py and then make request-condition-keys-sync",
                  file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the Bedrock pages")
        return 0
    built = build(dict(zip(PAGES, pages)).__getitem__)
    OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(built['keys'])} keys)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
