#!/usr/bin/env python3
"""Vendor which request member carries each Amazon Bedrock control plane condition key the user guide names the
operations of into tools/aws/sources/bedrock-condition-keys.json, a source of the request condition key table.

AWS's Service Reference gives PutAccountDataRetention, CreateProject and UpdateProject the key
`bedrock:DataRetentionMode`, and the three operations storing a trusted access program enrollment the key
`bedrock:TrustedAccessProgramOptIn`, without saying where a request carries them, and no member of their requests is
named as either key is. The Service Authorization Reference's table of the keys Amazon Bedrock defines says what the
first holds:

    bedrock:DataRetentionMode  Filters access by the specified Data Retention Mode

    https://docs.aws.amazon.com/service-authorization/latest/reference/list_bedrock.html

The user guide's page on data retention says the key holds the mode a request sets, and its example policy for the
control plane names the requests that set one:

    The bedrock-mantle:DataRetentionMode and bedrock:DataRetentionMode condition keys control which mode can be set,
    ...
    "Action": ["bedrock:PutAccountDataRetention", "bedrock:CreateProject", "bedrock:UpdateProject"],
    "Condition": {"StringNotEquals": {"bedrock:DataRetentionMode": "none"}, ...}

    https://docs.aws.amazon.com/bedrock/latest/userguide/data-retention.html

and its page on trusted access programs says what the second holds, its table of operations giving the ones taking it:

    The bedrock:TrustedAccessProgramOptIn condition key contains the requested value, which is enabled, disabled, or
    inherit.

    https://docs.aws.amazon.com/bedrock/latest/userguide/trusted-access-programs.html

The API reference's page of each of those operations gives its request's member of those words, or of those values,
and the page of an object a member is gives the object's own members:

    mode           The data retention mode to set for the account.         (PutAccountDataRetention)
    dataRetention  The project's data-retention mode. ...                  (CreateProject, a ProjectDataRetention)
    mode           The project's data retention mode. ...                  (ProjectDataRetention)
    optIn          The enrollment preference to store. ...
                   Valid Values: inherit | enabled | disabled              (PutTrustedAccessProgramAccountEnrollment)

    https://docs.aws.amazon.com/bedrock/latest/APIReference/API_PutAccountDataRetention.html

This script copies, for each operation an example policy on the data retention page names under a condition on a key
the reference's row gives as the value a request specifies, the path of the request member whose sentence names what
the row names, through the object of its own page where that member is one; and for each operation the trusted access
page's table gives a key the page says holds the requested value, the path of the request member whose valid values
are the ones the page says the key holds. Each path is copied with the row, sentence and member sentences it answers,
as they stand. A page saying any of it in other words, an operation whose request has not one such member, or an
operation or object whose API reference page is not among `API_PAGES`, is refused. Nothing in the output is written
by hand; regen_request_condition_keys.py reads it to read each key from that path of each operation's request.

Run from anywhere in the repo:
    python3 tools/aws/fetch_bedrock_conditions.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_bedrock_conditions.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_bedrock_guardrail_conditions import first_sentence, inline
from fetch_eks_conditions import fetch_url, key_rows

PAGE = "https://docs.aws.amazon.com/service-authorization/latest/reference/list_bedrock.html"
GUIDE = "https://docs.aws.amazon.com/bedrock/latest/userguide/"
RETENTION_PAGE = GUIDE + "data-retention.html"
PROGRAMS_PAGE = GUIDE + "trusted-access-programs.html"
API = "https://docs.aws.amazon.com/bedrock/latest/APIReference/"
# The API reference page of each operation the two guide pages name for a key, and of each object a member of theirs
# is, all read before the file is built; a page they lead to that is not here is refused.
API_PAGES = tuple(f"{API}API_{name}.html" for name in (
    "PutAccountDataRetention", "CreateProject", "UpdateProject", "ProjectDataRetention",
    "PutTrustedAccessProgramAccountEnrollment", "PutTrustedAccessProgramOrganizationEnrollment",
    "PutTrustedAccessProgramProjectEnrollment"))
PAGES = (PAGE, RETENTION_PAGE, PROGRAMS_PAGE, *API_PAGES)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/bedrock-condition-keys.json"
# What --verify compares, the file's date aside.
FIELDS = ("keys",)

NAMESPACE = "bedrock"
KEY = rf"{NAMESPACE}:[A-Za-z]+"
KEY_RE = re.compile(rf"^{KEY}$")
# A row giving the key as the value a request specifies, in the words naming it.
SPECIFIED_RE = re.compile(r"^Filters access by the specified (?P<what>[A-Z][a-z]+(?: [A-Z][a-z]+)*)$")
# The data retention page's sentence giving the keys it names as the value a request sets, and any sentence naming
# keys that control something, which has to say so.
CONTROLS_RE = re.compile(r"^The\b.*\bcondition keys? controls?\b")
CONTROLLED_RE = re.compile(rf"^The (?:[a-z-]+:[A-Za-z]+ and )?(?P<key>{KEY}) condition keys? controls? which "
                           r"(?P<what>[a-z]+) can be set\b")
# The trusted access page's sentence giving a key as the value a request names, and any sentence saying what a key
# contains, which has to say it in those words where it is a value of the request.
CONTAINS_RE = re.compile(rf"^The {KEY} condition key contains the requested\b")
CONTAINED_RE = re.compile(rf"^The (?P<key>{KEY}) condition key contains the requested value, which is "
                          r"(?P<values>[a-z_]+(?:, [a-z_]+)*,? or [a-z_]+)\.")
VALUE_SPLIT_RE = re.compile(r",? or |, ")
SENTENCE_RE = re.compile(r"(?<=\.)\s+(?=[A-Z])")
PARAGRAPH_RE = re.compile(r"<p>(?P<paragraph>.*?)</p>", re.S)
# An example policy: the code of a block on a page.
CODE_RE = re.compile(r'<pre class="programlisting">.*?<code[^>]*>(?P<code>.*?)</code></pre>', re.S)
# A table of operations: its rows, each cell, and the API reference page the first cell links.
TABLE_RE = re.compile(r"<table\b.*?</table>", re.S)
ROW_RE = re.compile(r"<tr>(?P<row>.*?)</tr>", re.S)
CELL_RE = re.compile(r"<t[dh][^>]*>(?P<cell>.*?)</t[dh]>", re.S)
LINK_RE = re.compile(r'href="(?P<href>[^"]+)"')
OPERATION_RE = re.compile(r"^[A-Z][A-Za-z]+$")
# Each request member of an operation's API reference page, and each member of an object's, with what it says of it.
MEMBER_RE = re.compile(r'<dt id="bedrock-(?P<operation>[A-Za-z]+)-request-(?:uri-)?(?P<name>[A-Za-z]+)">.*?</dt>\s*'
                       r"<dd>(?P<said>.*?)</dd>", re.S)
OBJECT_MEMBER_RE = re.compile(r'<dt id="bedrock-Type-(?P<object>[A-Za-z]+)-(?P<name>[A-Za-z]+)">.*?</dt>\s*'
                              r"<dd>(?P<said>.*?)</dd>", re.S)
# What a member's definition gives of its type: an object, by the page it links, and the values it can take.
OBJECT_RE = re.compile(r'<p>Type: <a href="\./(?P<page>API_[A-Za-z]+\.html)">(?P<object>[A-Za-z]+)</a> object</p>')
VALUES_RE = re.compile(r"<p>Valid Values: <code[^>]*>(?P<values>[^<]*)</code>")


def sentences(page: str) -> list[str]:
    """Each sentence of each paragraph of a page, as text."""
    return [sentence for paragraph in PARAGRAPH_RE.findall(page)
            for sentence in SENTENCE_RE.split(inline(paragraph))]


def words(said: str) -> str:
    """A sentence's words as a row compares them: letter case aside, and a hyphen between two words as a space."""
    return re.sub(r"(?<=[a-z])-(?=[a-z])", " ", said.lower())


def members(fetch, operation: str) -> dict[str, str]:
    """Each request member of the API reference page of `operation`, with its definition."""
    url = f"{API}API_{operation}.html"
    if url not in API_PAGES:
        raise ValueError(f"a guide page names {operation}, whose API reference page {url} this script does not read: "
                         f"add it to API_PAGES")
    found = {match.group("name"): match.group("said") for match in MEMBER_RE.finditer(fetch(url))
             if match.group("operation") == operation}
    if not found:
        raise ValueError(f"{url} gives no request member of {operation}: its layout changed")
    return found


def object_members(fetch, page: str, name: str) -> dict[str, str]:
    """Each member of the object the API reference page `page` gives, with its definition."""
    url = API + page
    if url not in API_PAGES:
        raise ValueError(f"a request member is a {name}, whose API reference page {url} this script does not read: "
                         f"add it to API_PAGES")
    found = {match.group("name"): match.group("said") for match in OBJECT_MEMBER_RE.finditer(fetch(url))
             if match.group("object") == name}
    if not found:
        raise ValueError(f"{url} gives no member of {name}: its layout changed")
    return found


def example_operations(page: str, key: str) -> list[str]:
    """The operations of each statement of an example policy on the page whose condition names `key`, in the order
    they appear: an example gives one statement, or a policy of several."""
    operations = []
    for code in CODE_RE.finditer(page):
        policy = inline(code.group("code"))
        if f'"{key}"' not in policy:
            continue
        try:
            parsed = json.loads(policy)
        except json.JSONDecodeError as e:
            raise ValueError(f"{RETENTION_PAGE} gives an example naming {key} that is no policy statement ({e}): its "
                             f"layout changed") from e
        statements = parsed.get("Statement", [parsed]) if isinstance(parsed, dict) else []
        statements = [statements] if isinstance(statements, dict) else statements
        for statement in statements:
            if not isinstance(statement, dict) or f'"{key}"' not in json.dumps(statement.get("Condition")):
                continue
            actions = statement.get("Action")
            actions = [actions] if isinstance(actions, str) else actions
            if not isinstance(actions, list) or not all(isinstance(action, str) for action in actions):
                raise ValueError(f"{RETENTION_PAGE} gives an example naming {key} with no list of actions: its "
                                 f"layout changed")
            operations += [action.split(":", 1)[1] for action in actions if action.startswith(f"{NAMESPACE}:")]
    return list(dict.fromkeys(operations))


def specified(fetch, operation: str, what: str) -> tuple[str, list[str]]:
    """The path of `operation`'s request member whose sentence names `what`, through the object of its own page where
    that member is one, with the sentences of the members on the path."""
    phrase = words(what)
    path, said = [], []
    named = members(fetch, operation)
    while True:
        found = [(name, definition) for name, definition in named.items()
                 if phrase in words(first_sentence(definition))]
        if len(found) != 1:
            within = f" within {'.'.join(path)}" if path else ""
            raise ValueError(f"the API reference gives {len(found)} members of {operation}'s request{within} as the "
                             f"{what}, not one: its layout changed")
        name, definition = found[0]
        path.append(name)
        said.append(first_sentence(definition))
        object_ = OBJECT_RE.search(definition)
        if object_ is None:
            return ".".join(path), said
        named = object_members(fetch, object_.group("page"), object_.group("object"))


def retention_keys(fetch) -> list[dict]:
    rows = {key: row for key, row in key_rows(fetch(PAGE), KEY_RE, PAGE)}
    page = fetch(RETENTION_PAGE)
    keys = []
    for sentence in sentences(page):
        if not CONTROLS_RE.match(sentence):
            continue
        controlled = CONTROLLED_RE.match(sentence)
        if controlled is None:
            raise ValueError(f"{RETENTION_PAGE} says '{sentence}', which gives what a key controls in no wording this "
                             f"script reads: its wording changed")
        key = controlled.group("key")
        row = rows.get(key, "")
        found = SPECIFIED_RE.match(row)
        if found is None or words(found.group("what")).split()[-1] != controlled.group("what"):
            raise ValueError(f"{PAGE} gives {key} as '{row}', not the specified {controlled.group('what')} a request "
                             f"sets: its layout changed")
        operations = example_operations(page, key)
        if not operations:
            raise ValueError(f"{RETENTION_PAGE} gives no example policy naming {key}: its layout changed")
        for operation in operations:
            path, said = specified(fetch, operation, found.group("what"))
            keys.append({"key": key, "operation": operation, "path": path, "row": row, "sentence": sentence,
                         "memberSentences": said})
    if not keys:
        raise ValueError(f"{RETENTION_PAGE} gives no key controlling which value can be set: its layout changed")
    return keys


def table_operations(page: str, key: str) -> list[str]:
    """The operations the page's table of operations gives `key`, each linking its API reference page."""
    operations = []
    for table in TABLE_RE.findall(page):
        rows = [CELL_RE.findall(row) for row in ROW_RE.findall(table)]
        if not rows or [inline(cell) for cell in rows[0]] != ["Operation", "Resources", "Condition keys"]:
            continue
        for cells in rows[1:]:
            if len(cells) != 3 or key not in [part.strip() for part in inline(cells[2]).split(",")]:
                continue
            operation, link = inline(cells[0]), LINK_RE.search(cells[0])
            if not OPERATION_RE.match(operation) or link is None or link.group("href") != f"{API}API_{operation}.html":
                raise ValueError(f"{PROGRAMS_PAGE} gives {key} to '{operation}', which links no API reference page of "
                                 f"that name: its layout changed")
            operations.append(operation)
    return operations


def requested_keys(fetch) -> list[dict]:
    page = fetch(PROGRAMS_PAGE)
    keys = []
    for sentence in sentences(page):
        if not CONTAINS_RE.match(sentence):
            continue
        contained = CONTAINED_RE.match(sentence)
        if contained is None:
            raise ValueError(f"{PROGRAMS_PAGE} says '{sentence}', which gives a key the requested value in no "
                             f"wording this script reads: its wording changed")
        key, values = contained.group("key"), VALUE_SPLIT_RE.split(contained.group("values"))
        operations = table_operations(page, key)
        if not operations:
            raise ValueError(f"{PROGRAMS_PAGE} gives {key} to no operation in its table: its layout changed")
        for operation in operations:
            found = [(name, definition) for name, definition in members(fetch, operation).items()
                     if (listed := VALUES_RE.search(definition))
                     and sorted(value.strip() for value in listed.group("values").split("|")) == sorted(values)]
            if len(found) != 1:
                raise ValueError(f"the API reference gives {len(found)} members of {operation}'s request the values "
                                 f"{', '.join(values)}, not one: its layout changed")
            name, definition = found[0]
            keys.append({"key": key, "operation": operation, "path": name, "sentence": sentence, "values": values,
                         "memberSentences": [first_sentence(definition)]})
    if not keys:
        raise ValueError(f"{PROGRAMS_PAGE} gives no key the requested value: its layout changed")
    return keys


def build(fetch) -> dict:
    keys = retention_keys(fetch) + requested_keys(fetch)
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each Bedrock key the user guide gives as the value a control plane request sets, by operation: "
                    "for a key the data retention page says controls which mode can be set, each operation of its "
                    "example policy naming the key, and the path of the request member whose sentence names what the "
                    "Service Authorization Reference's row says the key holds; for a key the trusted access page says "
                    "contains the requested value, each operation its table gives the key, and the path of the "
                    "request member whose valid values are the ones the page names. Each path is copied with the row, "
                    "sentence and member sentences it answers, as they stand.",
        },
        "keys": sorted(keys, key=lambda entry: (entry["key"], entry["operation"])),
    }


def stale(vendored: dict, *pages: str) -> bool:
    """Whether the pages, in the order of `PAGES`, now give something other than the vendored file, its date aside:
    what regen_request_condition_keys.py --verify asks of every condition source."""
    return vendored_sources.stale(vendored, build(dict(zip(PAGES, pages)).__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, PAGES, FIELDS, fetch, build,
                                "the Service Authorization Reference and the Amazon Bedrock user guide and API "
                                "reference", "request-condition-keys-sync",
                                lambda built: f"{len(built['keys'])} keys")


if __name__ == "__main__":
    sys.exit(main())
