#!/usr/bin/env python3
"""Vendor which request member carries each Amazon Bedrock AgentCore memory condition key no member is named as into
tools/aws/sources/bedrock-agentcore-condition-keys.json, a source of the request condition key table.

AWS's Service Reference gives the memory operations keys their requests name another way. The developer guide's page
on namespaces gives the members:

    Writing memory records - The `namespaces` of each record in `BatchCreateMemoryRecords` and
    `BatchUpdateMemoryRecords`, and `sourceNamespaces` in `BatchUpdateMemoryRecords`.
    IAM policies - The values for condition keys such as `bedrock-agentcore:namespace` and
    `bedrock-agentcore:namespacePath`. Use the same normalized value that your application sends
    In addition to the built-in variables (`actorId`, `sessionId`, `memoryStrategyId`), you can define custom namespace
    variables [...] and supply their values at runtime through the `extractionConfig.namespaceVariables` field in the
    CreateEvent operation.

    https://docs.aws.amazon.com/bedrock-agentcore/latest/devguide/specify-long-term-memory-organization.html

and the Service Authorization Reference's table of the keys AgentCore defines gives the keys:

    bedrock-agentcore:sourceNamespace  Filters access by the source namespace of the memory records in the request
    bedrock-agentcore:strategyId       Filters access by Memory Strategy Id
    bedrock-agentcore:namespaceVariable/${VariableName}
                                       Filters access by the value of a custom namespace variable in the request

    https://docs.aws.amazon.com/service-authorization/latest/reference/list_bedrock-agentcore.html

This script pairs them by their names alone: a list the page says the records are written with is the key it is the
plural of, in the operations the page names it in; a built-in variable is the key whose row spells its words, where the
key is not named as the variable; and the field giving the custom variables their values is the key holding one's value.
Each entry keeps the sentence and the row it comes from as they stand. Nothing in the output is written by hand;
regen_request_condition_keys.py reads it to give the table those members.

Run from anywhere in the repo:
    python3 tools/aws/fetch_bedrock_agentcore_conditions.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_bedrock_agentcore_conditions.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import html
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_eks_conditions import fetch_url, key_rows

PAGE = "https://docs.aws.amazon.com/service-authorization/latest/reference/list_bedrock-agentcore.html"
GUIDE = "https://docs.aws.amazon.com/bedrock-agentcore/latest/devguide/specify-long-term-memory-organization.html"
PAGES = (PAGE, GUIDE)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/bedrock-agentcore-condition-keys.json"
# What --verify compares, the file's date aside.
FIELDS = ("keys",)

NAMESPACE = "bedrock-agentcore:"
KEY_RE = re.compile(r"^bedrock-agentcore:[a-z][A-Za-z]*(?:/\$\{[A-Za-z]+})?$")
# The page's item on the members memory records are written with, and each member of it with its operations.
WRITING_RE = re.compile(r"Writing memory records [^\w`]+ (?P<said>The `[^.]+\.)")
WRITTEN_RE = re.compile(r"`(?P<member>[a-z]\w*)`(?: of each record)? in "
                        r"(?P<operations>`[A-Z]\w*`(?:(?:,| and|, and) `[A-Z]\w*`)*)")
# The page's item saying the keys hold what the request sends.
POLICY_RE = re.compile(r"The values for condition keys such as `bedrock-agentcore:namespace` [^.]+\. "
                       r"Use the same normalized value that your application sends")
BUILT_IN_RE = re.compile(r"In addition to the built-in variables \((?P<names>`\w+`(?:, `\w+`)*)\), you can define "
                         r"custom namespace variables")
# A row filtering on an ID, in the words of its name.
ID_ROW_RE = re.compile(r"^Filters access by (?P<words>[A-Z][a-z]+(?: [A-Z][a-z]+)* Id)$")
SUPPLIED_RE = re.compile(r"supply their values at runtime through the `(?P<path>\w+(?:\.\w+)+)` field in the "
                         r"CreateEvent operation\.")
CUSTOM_ROW = "Filters access by the value of a custom namespace variable in the request"


def guide_text(page: str) -> str:
    """The page as text, spaces collapsed, each name it sets as code between backquotes."""
    coded = re.sub(r"<code[^>]*>(.*?)</code>", lambda code: f"`{re.sub(r'<[^>]+>', '', code.group(1)).strip()}`", page,
                   flags=re.S)
    return re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", "", re.sub(r"</(?:p|li|h\d|div)>", " ", coded))))


def _one(pattern: re.Pattern, said: str) -> re.Match:
    found = list(pattern.finditer(said))
    if len(found) != 1:
        raise ValueError(f"{GUIDE} says '{pattern.pattern}' {len(found)} times, not once: its layout changed")
    return found[0]


def build(fetch) -> dict:
    rows = {key.removeprefix(NAMESPACE): row for key, row in key_rows(fetch(PAGE), KEY_RE, PAGE)
            if row.startswith("Filters access by ")}
    guide = guide_text(fetch(GUIDE))
    policy = _one(POLICY_RE, guide).group(0)
    keys = []

    writing = _one(WRITING_RE, guide).group("said")
    written = list(WRITTEN_RE.finditer(writing))
    if len(written) != len(re.findall(r"`[a-z]\w*`", writing)):
        raise ValueError(f"{GUIDE} names a member of the records written without its operations: '{writing}'")
    for found in written:
        local = found.group("member").removesuffix("s")
        if local == found.group("member") or local not in rows:
            raise ValueError(f"{PAGE} gives no key the records' {found.group('member')} is the plural of: its layout "
                             f"changed")
        keys.append({"key": NAMESPACE + local, "member": found.group("member"),
                     "operations": sorted(re.findall(r"`(\w+)`", found.group("operations"))), "row": rows[local],
                     "sentence": writing, "policySentence": policy})

    built_in = _one(BUILT_IN_RE, guide)
    variables = re.findall(r"`(\w+)`", built_in.group("names"))
    named = []
    for local, row in rows.items():
        words = ID_ROW_RE.match(row)
        spelled = words and words.group("words").replace(" ", "")
        for variable in variables:
            if spelled and spelled.lower() == variable.lower() and local != variable:
                named.append({"key": NAMESPACE + local, "member": variable, "row": row,
                              "sentence": built_in.group(0)})
    if not named:
        raise ValueError(f"{PAGE} gives no key by the words of a built-in variable of {GUIDE}: its layout changed")

    custom = [local for local, row in rows.items() if row == CUSTOM_ROW and "/${" in local]
    if len(custom) != 1:
        raise ValueError(f"{PAGE} gives {len(custom)} keys the value of a custom namespace variable, not one: its "
                         f"layout changed")
    supplied = _one(SUPPLIED_RE, guide)
    keys += [*named, {"key": NAMESPACE + custom[0], "path": supplied.group("path"), "row": CUSTOM_ROW,
                      "sentence": supplied.group(0)}]
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each AgentCore memory key the developer guide's page on namespaces gives the request member of, "
                    "under another name than the key's, with the operations the page names it in, where it names "
                    "them, the sentence it comes from and the key's row of the Service Authorization Reference's "
                    "table of condition keys, each copied as it stands.",
        },
        "keys": sorted(keys, key=lambda entry: entry["key"]),
    }


def stale(vendored: dict, page: str, guide: str) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside: what
    regen_request_condition_keys.py --verify asks of every condition source."""
    return vendored_sources.stale(vendored, build({PAGE: page, GUIDE: guide}.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, PAGES, FIELDS, fetch, build,
                                "the Service Authorization Reference and the AgentCore developer guide",
                                "request-condition-keys-sync", lambda built: f"{len(built['keys'])} keys")


if __name__ == "__main__":
    sys.exit(main())
