#!/usr/bin/env python3
"""Vendor the request member the Amazon SES developer guide gives the value of a sending condition key in into
tools/aws/sources/ses-endpoint-condition-keys.json, a source of the request condition keys table.

The guide's page on controlling access gives a table of the condition keys restricting a send, with what each one
restricts and the APIs it applies to:

    Condition Key               Description                                                     API
    ses:MultiRegionEndpointId   Allows you to control what endpoint ID is used when sending     SendEmail,
                                email                                                           SendBulkEmail

    https://docs.aws.amazon.com/ses/latest/dg/control-user-access.html

and its page on global endpoints says which parameter of those APIs takes an endpoint ID, linking each API to its page
of the API reference, and what an endpoint ID looks like:

    The API response will include the value of your Endpoint ID such as, "EndpointId": "abcdef12.g3h".

    Once you've obtained the Endpoint ID of your Global endpoint, you can update your SendEmail or SendBulkEmail API
    calls to include the Endpoint ID value for the endpoint-id parameter.

    https://docs.aws.amazon.com/ses/latest/dg/global-endpoints.html

This script copies every row of the table and, for each row saying what <words> is used when sending email, the
sentence of the global endpoints page naming the parameter that takes the <words> value, on the row's APIs, and its
example. The member is the one the API reference's page of each of those APIs gives the request whose name botocore
spells as that parameter (`xform_name`, which names the AWS CLI's parameters), with what the page says of it. The other
rows, the addresses a send names, are what AWS's emulator of SES reads (tools/aws/sources/ses-sending-conditions.json),
which is checked here. A table with other columns, a row this reads no member for that the emulator's source does not
read, or a sentence naming other APIs, no parameter, or a parameter no member is spelled as, is refused. Nothing in the
output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_ses_endpoint_conditions.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_ses_endpoint_conditions.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import html
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_eks_conditions import fetch_url
from fetch_ses_mail_manager_conditions import parameters

GUIDE = "https://docs.aws.amazon.com/ses/latest/dg/"
ACCESS = GUIDE + "control-user-access.html"
ENDPOINTS = GUIDE + "global-endpoints.html"
PAGES = (ACCESS, ENDPOINTS)
# The prefix of the ids the SES API v2 reference gives a request's members under.
REFERENCE_PREFIX = "SES"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/ses-endpoint-condition-keys.json"
# The keys AWS's emulator of SES reads from a send, the rest of the table.
EMULATOR_SOURCE = REPO_ROOT / "tools/aws/sources/ses-sending-conditions.json"
# What --verify compares, the file's date aside.
FIELDS = ("rows", "keys")
COLUMNS = ["Condition Key", "Description", "API"]

NAME = r"[A-Z][A-Za-z]+"
NAMES = rf"{NAME}(?:(?:, | or |, or ){NAME})*"
KEY_RE = re.compile(r"^ses:[A-Za-z]+$")
USED_RE = re.compile(r"^Allows you to control what (?P<words>[A-Za-z ]+?) is used when sending email\.?$")
PARAMETER_RE = re.compile(rf"^Once you've obtained the (?P<words>[A-Za-z ]+?) of your [A-Za-z ]+?, you can update your "
                          rf"(?P<operations>{NAMES}) API calls to include the (?P=words) value for the "
                          rf"(?P<parameter>[a-z][a-z0-9-]*) parameter\.$")
EXAMPLE_RE = re.compile(r'^The API response will include the value of your (?P<words>[A-Za-z ]+?) such as, '
                        r'"(?P<field>[A-Za-z]+)": "(?P<example>[^"]+)"\.$')
API_LINK_RE = re.compile(r'<a href="(?P<url>https://docs\.aws\.amazon\.com/ses/latest/APIReference-V2/API_'
                         r'(?P<operation>[A-Za-z]+)\.html)"><code class="code">(?P=operation)</code></a>')


def text(fragment: str) -> str:
    """A fragment of a page as text: tags dropped, spaces collapsed and none left before a stop."""
    plain = re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", " ", fragment))).strip()
    return re.sub(r" ([.,:])", r"\1", plain)


def body(page: str, url: str) -> str:
    """The page's main column, its navigation and footer left out."""
    found = re.search(r'<div id="main-col-body">(.*?)<div id="js_error_message"', page, re.S)
    if found is None:
        raise ValueError(f"{url} has no main column: its layout changed")
    return found.group(1)


def names(written: str) -> list[str]:
    """The names of a list as the page writes one."""
    return [each for each in re.split(r", or |, | or ", written) if each]


def rows(page: str) -> list[dict]:
    """Each row of the access page's table of condition keys: the key, what it restricts and the APIs it applies to."""
    found = []
    for table in re.findall(r"<table\b[^>]*>(.*?)</table>", page, re.S):
        heads = [text(cell) for cell in re.findall(r"<th\b[^>]*>(.*?)</th>", table, re.S)]
        if heads != COLUMNS:
            continue
        for row in re.findall(r"<tr>(.*?)</tr>", table, re.S):
            cells = re.findall(r"<td\b[^>]*>(.*?)</td>", row, re.S)
            if not cells:
                continue
            apis = re.findall(r'<code class="code">([A-Za-z]+)</code>', cells[2]) if len(cells) == 3 else []
            if len(cells) != 3 or not KEY_RE.match(text(cells[0])) or not apis:
                raise ValueError(f"{ACCESS} gives the condition key row {[text(cell) for cell in cells]}, not a key, "
                                 f"what it restricts and its APIs: its layout changed")
            found.append({"key": text(cells[0]), "description": text(cells[1]), "apis": apis})
    if not found:
        raise ValueError(f"{ACCESS} has no table of {COLUMNS}: its layout changed")
    return found


def sentences(page: str) -> list[tuple[str, str]]:
    """Each sentence of a page's paragraphs and list items, as text, with the fragment it is in."""
    found = []
    for fragment in re.findall(r"<p>(.*?)</p>", page, re.S):
        for sentence in re.split(r"(?<=[.:])\s+(?=[A-Z])", text(fragment)):
            found.append((sentence, fragment))
    return found


def one(page: str, pattern: re.Pattern, what: str) -> tuple[re.Match, str]:
    """The one sentence of the page matching `pattern`, with the fragment it is in."""
    found = [(match, fragment) for sentence, fragment in sentences(page)
             for match in [pattern.match(sentence)] if match]
    if len(found) != 1:
        raise ValueError(f"{ENDPOINTS} has {len(found)} sentences saying {what}, not one: its wording changed")
    return found[0]


def read_all(fetch) -> dict[str, str]:
    """Every page the build reads, by URL: the two guide pages and the API reference's page of each API the global
    endpoints page links."""
    read = {url: fetch(url) for url in PAGES}
    for link in API_LINK_RE.finditer(read[ENDPOINTS]):
        read[link.group("url")] = fetch(link.group("url"))
    return read


def build(fetch) -> dict:
    # Imported here so that a module reading `rows` alone, as the SES address keys' fetcher does, needs no botocore:
    # the drift workflow's selector tests import each fetcher a generator reads without it.
    from botocore import xform_name

    table = rows(body(fetch(ACCESS), ACCESS))
    endpoints = body(fetch(ENDPOINTS), ENDPOINTS)
    parameter, fragment = one(endpoints, PARAMETER_RE, "which parameter of an API takes a value")
    example, _ = one(endpoints, EXAMPLE_RE, "what the response gives the value as")
    links = {link.group("operation"): link.group("url") for link in API_LINK_RE.finditer(fragment)}
    operations = names(parameter.group("operations"))
    if sorted(links) != sorted(operations):
        raise ValueError(f"{ENDPOINTS} links {sorted(links)} to the API reference beside naming {operations}: its "
                         f"layout changed")
    words = parameter.group("words")
    if example.group("words") != words:
        raise ValueError(f"{ENDPOINTS} gives an example of '{example.group('words')}', not of '{words}': its wording "
                         f"changed")
    emulated = {entry["key"] for entry in json.loads(EMULATOR_SOURCE.read_text(encoding="utf-8"))["keys"]}
    keys = []
    for row in table:
        used = USED_RE.match(row["description"])
        if used is None or used.group("words").lower() != words.lower():
            if row["key"] not in emulated:
                raise ValueError(f"{ACCESS} gives {row['key']}, which neither {ENDPOINTS} nor "
                                 f"{EMULATOR_SOURCE.name} reads: their wording changed")
            continue
        if sorted(row["apis"]) != sorted(operations):
            raise ValueError(f"{ACCESS} gives {row['key']} on {row['apis']}, and {ENDPOINTS} the "
                             f"{parameter.group('parameter')} parameter on {operations}: their wording changed")
        given = {operation: parameters(fetch(links[operation]), REFERENCE_PREFIX) for operation in operations}
        members = {operation: [name for name in members if xform_name(name, "-") == parameter.group("parameter")]
                   for operation, members in given.items()}
        named = {name for spelled in members.values() for name in spelled}
        if len(named) != 1 or any(len(spelled) != 1 for spelled in members.values()):
            raise ValueError(f"the API reference gives {members} as the {parameter.group('parameter')} parameter, not "
                             f"one member of each API: its layout changed")
        member = named.pop()
        keys.append({"key": row["key"], "words": used.group("words"), "operations": sorted(operations),
                     "member": member, "parameter": parameter.group("parameter"), "sentence": parameter.group(0),
                     "example": example.group("example"),
                     "memberSentences": {operation: given[operation][member]["sentence"]
                                         for operation in sorted(operations)}})
    if not keys:
        raise ValueError(f"{ACCESS} gives no key of what {words} is used when sending email: its wording changed")
    return {
        "_source": {
            "pages": [ACCESS, ENDPOINTS, "https://docs.aws.amazon.com/ses/latest/APIReference-V2/API_<operation>.html"],
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Every row of the SES developer guide's table of the condition keys restricting a send; for each "
                    "row saying what a value used when sending email is, the sentence of the guide's page on global "
                    "endpoints naming the parameter of the row's APIs that takes that value, with the example it gives, "
                    "and the member of each API's request, as the API reference gives it, whose name botocore spells "
                    "as that parameter, with what the reference says of it, each copied as it stands.",
        },
        "rows": table,
        "keys": keys,
    }


def stale(vendored: dict, access: str, endpoints: str, fetch=fetch_url) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside: what
    regen_request_condition_keys.py --verify asks of every condition source, which reads `PAGES`; the API reference's
    pages are read here."""
    read = read_all(lambda url: {ACCESS: access, ENDPOINTS: endpoints}.get(url) or fetch(url))
    return vendored_sources.stale(vendored, build(read.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, read_all, FIELDS, fetch, build,
                                "the SES developer guide and the SES API v2 reference", "request-condition-keys-sync",
                                lambda built: f"{len(built['rows'])} rows, {len(built['keys'])} keys")


if __name__ == "__main__":
    sys.exit(main())
