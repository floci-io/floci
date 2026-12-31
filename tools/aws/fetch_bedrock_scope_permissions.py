#!/usr/bin/env python3
"""Vendor what the Amazon Bedrock user guide says a caller needs beside an operation's own action at the organization
and project scopes of trusted access programs and of their data retention storage, into
tools/aws/sources/bedrock-scope-permissions.json, a source of the IAM tables.

The guide's page on trusted access programs says, among the prerequisites for opting in:

    For organization scope, an organization in AWS Organizations with all features enabled, and access to its
    management account or to an account registered as a delegated administrator for Amazon Bedrock. The caller needs
    permission for organizations:DescribeOrganization. A caller in a delegated administrator account also needs
    permission for organizations:ListDelegatedAdministrators.

    https://docs.aws.amazon.com/bedrock/latest/userguide/trusted-access-programs.html

and the API reference page of each operation acting at that scope says so in the same words: "Requires operation
permission and management-account or Bedrock-specific delegated-administrator authority." (PutTrustedAccessProgram
OrganizationEnrollment's: "Every write requires ..."). The page's table of operations links each operation's page.

A program's page may give, for each scope its data retention storage is saved at, the caller's permissions and the
storage path, in a table:

    Scope         Caller permissions                                               Storage path
    Organization  bedrock:*OrganizationDataRetentionStorage, plus                  /v1/data_retention/organization-
                  organizations:DescribeOrganization on *. A delegated              storage/openai
                  administrator also needs organizations:ListDelegatedAdministrators
                  on *.
    Project       bedrock:*ProjectDataRetentionStorage, bedrock:UpdateProject,     /v1/projects/{projectIdentifier}/
                  and bedrock:GetProject on the project ARN                        data_retention/storage/openai

    https://docs.aws.amazon.com/bedrock/latest/userguide/openai-private-safety-processing.html

This script copies the prerequisite's sentences, with the action every caller needs and the one a caller in a
delegated administrator account also needs, and each operation of the table whose page says it acts at that scope,
with the sentence. It reads every program page the guide's table of contents lists under trusted access programs and
copies each row of each such table, as it stands: the scope, the operations' own actions as the cell gives them (a
wildcard as AWS writes one), each other action and what it is needed on ("*", or the type of "the project ARN"), each
action a delegated administrator also needs, and the storage path. A prerequisite in other words, an operation page
saying it needs that authority in other words, or a cell or path the script does not read, is refused, so a reworded
page fails rather than leaving an action unchecked. Nothing in the output is written by hand, and the generator reads
it against the Service Reference's actions and botocore's request URIs.

Run from anywhere in the repo:
    python3 tools/aws/fetch_bedrock_scope_permissions.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_bedrock_scope_permissions.py --verify  # online: the file still says what they do
"""
from __future__ import annotations

import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_bedrock_guardrail_conditions import inline
from fetch_bedrock_reranking_permissions import CELL_RE, PARAGRAPH_RE, ROW_RE, TABLE_RE, Pages, sentences
from fetch_eks_conditions import fetch_url

GUIDE = "https://docs.aws.amazon.com/bedrock/latest/userguide/"
PROGRAMS = "trusted-access-programs.html"
PROGRAMS_PAGE = GUIDE + PROGRAMS
TOC_PAGE = GUIDE + "toc-contents.json"
API = "https://docs.aws.amazon.com/bedrock/latest/APIReference/"
REPO_ROOT = Path(__file__).resolve().parents[2]
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
OUTPUT = REPO_ROOT / "tools/aws/sources/bedrock-scope-permissions.json"
# What --verify compares, the file's date aside.
FIELDS = ("organizationScope", "storage")

ACTION = r"[a-z-]+:[A-Z][A-Za-z]+"
LINK_RE = re.compile(r'href="(?P<href>[^"]+)"')
OPERATION_RE = re.compile(r"^[A-Z][A-Za-z]+$")
# The prerequisite of the organization scope, sentence by sentence.
SCOPE_SENTENCE = ("For organization scope, an organization in AWS Organizations with all features enabled, and access "
                  "to its management account or to an account registered as a delegated administrator for Amazon "
                  "Bedrock.")
CALLER_RE = re.compile(rf"^The caller needs permission for (?P<action>{ACTION})\.$")
DELEGATED_RE = re.compile(rf"^A caller in a delegated administrator account also needs permission for "
                          rf"(?P<action>{ACTION})\.$")
# An operation acting at that scope, on its API reference page.
AUTHORITY_RE = re.compile(r"^(?:Every write r|R)equires operation permission and management-account or "
                          r"Bedrock-specific delegated-administrator authority\.$")
AUTHORITY_GUARD_RE = re.compile(r"delegated-administrator authority", re.I)
# A row of a program page's table of what a caller needs at each scope of its data retention storage.
CALLER_HEADER = "Caller permissions"
STORAGE_HEADER = "Storage path"
WHERE_RE = re.compile(r"^(?:\*|the (?P<type>[a-z-]+) ARN)$")
PERMISSIONS_RE = re.compile(rf"^(?P<own>bedrock:\*[A-Za-z]+)(?P<also>(?:,? (?:plus |and )?{ACTION})*)"
                            rf"(?: on (?P<where>\*|the [a-z-]+ ARN))?$")
ALSO_RE = re.compile(rf"(?P<action>{ACTION})")
DELEGATED_ALSO_RE = re.compile(rf"^A delegated administrator also needs (?P<action>{ACTION}) on (?P<where>\*)$")
PATH_RE = re.compile(r"^/[A-Za-z0-9_{}/-]+$")


def where(said: str, page: str) -> dict:
    """What a permission is needed on: everything ("*"), or a resource of the type the page names its ARN of."""
    match = WHERE_RE.match(said)
    if match is None:
        raise ValueError(f"{page} gives a permission on '{said}', which this script does not read")
    return {"on": "*"} if match.group("type") is None else {"on": "type", "type": match.group("type")}


def scope_operations(page: str) -> list[str]:
    """The operations the programs page's table of operations gives, each linking its API reference page."""
    found = []
    for table in TABLE_RE.findall(page):
        rows = [CELL_RE.findall(row) for row in ROW_RE.findall(table)]
        if not rows or [inline(cell) for cell in rows[0]] != ["Operation", "Resources", "Condition keys"]:
            continue
        for cells in rows[1:]:
            operation = inline(cells[0])
            link = LINK_RE.search(cells[0])
            if OPERATION_RE.match(operation) is None or link is None \
                    or link.group("href") != f"{API}API_{operation}.html":
                raise ValueError(f"{PROGRAMS_PAGE} gives the operation '{operation}' without linking its API "
                                 f"reference page")
            found.append(operation)
    if not found:
        raise ValueError(f"{PROGRAMS_PAGE} gives no table of operations: its layout changed")
    return found


def organization_scope(fetch) -> dict:
    """The organization scope's prerequisite, with the action every caller needs and the one a caller in a delegated
    administrator account also needs, and each operation whose API reference page says it acts at that scope."""
    page = fetch(PROGRAMS_PAGE)
    found = []
    for paragraph in PARAGRAPH_RE.findall(page):
        said = sentences(inline(paragraph))
        if not said or said[0] != SCOPE_SENTENCE:
            continue
        caller = CALLER_RE.match(said[1]) if len(said) > 1 else None
        delegated = DELEGATED_RE.match(said[2]) if len(said) > 2 else None
        if caller is None or delegated is None:
            raise ValueError(f"{PROGRAMS_PAGE} gives the organization scope's prerequisite as '{inline(paragraph)}', "
                             f"in a wording this script does not read")
        found.append({"sentences": said[:3], "action": caller.group("action"),
                      "delegatedAdministrator": delegated.group("action")})
    if len(found) != 1:
        raise ValueError(f"{PROGRAMS_PAGE} gives {len(found)} prerequisites of the organization scope, not one: its "
                         f"wording changed")
    operations = []
    for operation in scope_operations(page):
        for paragraph in PARAGRAPH_RE.findall(fetch(f"{API}API_{operation}.html")):
            for sentence in sentences(inline(paragraph)):
                if AUTHORITY_RE.match(sentence):
                    operations.append({"operation": operation, "sentence": sentence})
                elif AUTHORITY_GUARD_RE.search(sentence):
                    raise ValueError(f"API_{operation}.html says '{sentence}', in a wording this script does not "
                                     f"read")
    if not operations:
        raise ValueError(f"no operation {PROGRAMS_PAGE} lists says it needs management-account or delegated-"
                         f"administrator authority: their wording changed")
    return {"page": PROGRAMS_PAGE, **found[0], "operations": operations}


def program_pages(toc: str) -> list[str]:
    """The page of each program the guide's table of contents lists under trusted access programs, in its order."""
    pending = [json.loads(toc)]
    while pending:
        node = pending.pop(0)
        if isinstance(node, dict):
            if node.get("href") == PROGRAMS:
                return [GUIDE + child["href"] for child in node.get("contents") or []
                        if isinstance(child, dict) and isinstance(child.get("href"), str)]
            pending.extend(node.get("contents") or [])
        elif isinstance(node, list):
            pending.extend(node)
    raise ValueError(f"{TOC_PAGE} lists no {PROGRAMS}: its layout changed")


def storage_row(scope: str, cell: str, path: str, page: str) -> dict:
    """A row of a program page's table of what a caller needs at a scope of its data retention storage."""
    said = sentences(inline(cell))
    permissions = PERMISSIONS_RE.match(said[0].rstrip(".")) if said else None
    if permissions is None or PATH_RE.match(path) is None:
        raise ValueError(f"{page} gives the {scope} scope's caller permissions '{inline(cell)}' at '{path}', in a "
                         f"wording this script does not read")
    also = ALSO_RE.findall(permissions.group("also"))
    if also and not permissions.group("where"):
        raise ValueError(f"{page} gives the {scope} scope's caller permissions '{inline(cell)}' without saying what "
                         f"{also} are needed on")
    delegated = []
    for sentence in said[1:]:
        match = DELEGATED_ALSO_RE.match(sentence.rstrip("."))
        if match is None:
            raise ValueError(f"{page} gives the {scope} scope's caller permissions '{inline(cell)}', in a wording "
                             f"this script does not read")
        delegated.append({"action": match.group("action"), **where(match.group("where"), page)})
    # What the clause names its actions on covers all of them: "bedrock:*ProjectDataRetentionStorage,
    # bedrock:UpdateProject, and bedrock:GetProject on the project ARN".
    return {"page": page, "scope": scope, "permissions": inline(cell), "own": permissions.group("own"), "also": also,
            **({"where": where(permissions.group("where"), page)} if permissions.group("where") else {}),
            "delegatedAdministrator": delegated, "path": path}


def storage(fetch) -> list[dict]:
    """Each row of each program page's table of what a caller needs at each scope of its data retention storage."""
    found = []
    for page_url in program_pages(fetch(TOC_PAGE)):
        page = fetch(page_url)
        for table in TABLE_RE.findall(page):
            rows = [[inline(cell) for cell in CELL_RE.findall(row)] for row in ROW_RE.findall(table)]
            cells = [CELL_RE.findall(row) for row in ROW_RE.findall(table)]
            if not rows or rows[0][0] != "Scope" or CALLER_HEADER not in rows[0] or STORAGE_HEADER not in rows[0]:
                continue
            caller, path = rows[0].index(CALLER_HEADER), rows[0].index(STORAGE_HEADER)
            for row, raw in zip(rows[1:], cells[1:]):
                found.append(storage_row(row[0], raw[caller], row[path], page_url))
    if not found:
        raise ValueError(f"no program page {TOC_PAGE} lists gives a table of caller permissions: their layout changed")
    return found


def build(fetch) -> dict:
    return {
        "_source": {
            "pages": [PROGRAMS_PAGE, TOC_PAGE],
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The trusted access programs page's prerequisite of the organization scope, as it stands, with "
                    "the action every caller needs and the one a caller in a delegated administrator account also "
                    "needs, and each operation of its table whose API reference page says it needs management-account "
                    "or delegated-administrator authority, with that sentence. And each row of each program page's "
                    "table of caller permissions and storage paths, as it stands: the scope, the operations' own "
                    "actions as the cell gives them, the other actions, what the cell's clause names them on, each "
                    "action a delegated administrator also needs, and the storage path.",
        },
        "organizationScope": organization_scope(fetch),
        "storage": storage(fetch),
    }


def fetch_all(fetch=fetch_url) -> dict[str, str]:
    """The programs page, the API reference page of each operation it lists, the guide's table of contents and each
    program page it lists, by URL."""
    pages = Pages(fetch)
    build(pages)
    return pages.read


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(pages.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, fetch_all, FIELDS, fetch, build,
                                "the Amazon Bedrock user guide and API reference", "iam-authorized-actions-sync",
                                lambda built: f"{len(built['organizationScope']['operations'])} organization "
                                                      f"scope operations, {len(built['storage'])} storage rows")


if __name__ == "__main__":
    sys.exit(main())
