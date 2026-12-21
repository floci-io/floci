#!/usr/bin/env python3
"""Vendor what the Step Functions developer guide says a task's calls and an HTTP Task need, and what Step Functions
sends when it assumes a task's role, into tools/aws/sources/stepfunctions-task-permissions.json, a source of the IAM
tables.

Neither the Service Reference nor botocore says which calls a task of an optimized integration makes, what an HTTP Task
needs or what Step Functions passes STS when it assumes the role a task's `Credentials` name. The guide does:

- The pages of the Amazon EMR and EMR Serverless integrations each give a table of their service integration APIs and
  the API of the service each one corresponds to, a cell of its differences naming any call the integration makes
  first ("At runtime the InstanceFleetId is determined automatically by the service integration by calling
  ListInstanceFleets and parsing the result."):

      https://docs.aws.amazon.com/step-functions/latest/dg/connect-emr.html
      https://docs.aws.amazon.com/step-functions/latest/dg/connect-emr-serverless.html

- The page on calling HTTPS APIs lists the permissions an HTTP Task needs ("Your state machine execution role must have
  the following permissions for an HTTP Task to call an HTTPS API:"), gives a policy granting them on what each one is
  for, with condition keys, and an example of each of the task's fields:

      https://docs.aws.amazon.com/step-functions/latest/dg/call-https-apis.md

- The page on cross-account access and its tutorial give the trust policy of a role a task assumes ("The
  `sts:ExternalId` field further controls who can assume the role."):

      https://docs.aws.amazon.com/step-functions/latest/dg/concepts-access-cross-acct-resources.md
      https://docs.aws.amazon.com/step-functions/latest/dg/tutorial-access-cross-acct-resources.md

This script copies each table's rows whole, each with the operation its link names and any operation its differences
say the integration calls first, with that sentence; the HTTP Task's list of permissions with its sentence, the
statements of its policy and the example values of its fields; and each trust policy's statement with its sentence. A
placeholder the guide marks to be replaced (`{{myStateMachine}}`) is copied as its text. A table, a list, a policy or a
sentence in any other form is refused, so a reworded page fails rather than dropping a check. Nothing in the output is
written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_stepfunctions_task_permissions.py           # rewrite the vendored file
    python3 tools/aws/fetch_stepfunctions_task_permissions.py --verify  # online: the file still says what the pages do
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

GUIDE = "https://docs.aws.amazon.com/step-functions/latest/dg/"
INTEGRATION_PAGES = (GUIDE + "connect-emr.html", GUIDE + "connect-emr-serverless.html")
HTTP_PAGE = GUIDE + "call-https-apis.md"
ROLE_PAGES = (GUIDE + "concepts-access-cross-acct-resources.md", GUIDE + "tutorial-access-cross-acct-resources.md")
SOURCES = (*INTEGRATION_PAGES, HTTP_PAGE, *ROLE_PAGES)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/stepfunctions-task-permissions.json"
# What --verify compares, the file's date aside.
FIELDS = ("integrations", "httpTask", "assumedRoles")

TABLE_RE = re.compile(r"<table\b.*?</table>", re.S)
ROW_RE = re.compile(r"<tr\b.*?</tr>", re.S)
CELL_RE = re.compile(r"<t([dh])\b[^>]*>(.*?)</t[dh]>", re.S)
# The head of a table of service integration APIs and the service's APIs they correspond to.
HEAD_RE = re.compile(r"^(?P<service>[A-Z][A-Za-z ]+) Service Integration API$", re.I)
CORRESPONDING_RE = re.compile(r"^Corresponding (?P<service>[A-Z][A-Za-z ]+) API$")
DIFFERENCES = "Differences"
# A row's integration API, its first emphasized text, and the API reference page each link of its second cell names.
API_RE = re.compile(r"<em>(?P<api>[a-z][A-Za-z]*(?:\.sync)?)</em>")
LINK_RE = re.compile(r'<a href="https://docs\.aws\.amazon\.com/[^"]+/API_(?P<operation>[A-Z][A-Za-z0-9]*)\.html">'
                     r'(?P<text>[^<]*)</a>')
# A task state resource the page gives, naming the integration's service.
TASK_RESOURCE_RE = re.compile(r"arn:aws:states:::(?P<service>[a-z0-9-]+):[a-z][A-Za-z]*")
# A sentence of a row's differences naming a call the integration makes first, and any other naming a call.
CALLED_FIRST_RE = re.compile(r"^At runtime the (?P<member>[A-Z][A-Za-z]+) is determined automatically by the service "
                             r"integration by calling (?P<operation>[A-Z][A-Za-z]+) and parsing the result\.$")
CALLING_RE = re.compile(r"\bcall(?:s|ing)\b")
SENTENCE_RE = re.compile(r"(?<=\.)\s+(?=[A-Z])")

HTTP_HEADING = "## IAM permissions to run an HTTP Task"
HTTP_LEAD = ("Your state machine execution role must have the following permissions for an HTTP Task to call an HTTPS "
             "API:")
HTTP_RESOURCE_RE = re.compile(r'^"Resource": "arn:aws:states:::(?P<resource>http:invoke)"$', re.M)
FIELDS_HEADING = "## HTTP Task fields"
PERMISSION_ITEM_RE = re.compile(r"^\+ `(?P<action>[a-z0-9-]+:[A-Za-z]+)`$")
JSON_BLOCK_RE = re.compile(r"```json\n(?P<body>.*?)\n\s*```", re.S | re.I)
# A field of the task the page documents, and an example value it gives the field in a block of its own.
FIELD_RE = re.compile(r"^`(?P<field>[A-Z][A-Za-z]+)` \*\*\((?:Required|Conditional)\)\*\*  $", re.M)
EXAMPLE_RE = re.compile(r'^"(?P<field>[A-Z][A-Za-z]+)": ?"(?P<value>[^"]*)"$', re.M)
PLACEHOLDER_RE = re.compile(r"\{\{+([^{}]*)\}\}+")
# What the page says an action of the policy may be scoped to by its Resource.
SCOPE_RE = re.compile(r"^You can scope `(?P<action>[a-z0-9-]+:[A-Za-z]+)` permissions to a specific "
                      r"(?P<resource>[a-z]+(?: [a-z]+)*) by specifying a (?P=resource) ARN in the policy statement's "
                      r"`Resource` field, [^\n]*$", re.M)

ROLE_SENTENCE = "The `sts:ExternalId` field further controls who can assume the role."


def text(fragment: str) -> str:
    """A fragment of a page as text, its tags dropped and its spaces, non-breaking ones too, collapsed."""
    return re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", "", fragment))).strip()


def unplaced(value: str) -> str:
    """A value of the guide as its text, a placeholder to be replaced (`{{myStateMachine}}`) as its own text."""
    return PLACEHOLDER_RE.sub(lambda match: match.group(1), value)


def integration(url: str, page: str) -> dict:
    """The service a page's task state resources name, and each row of its table of service integration APIs: the API,
    the operation each of its links names, and any operation its differences say the integration calls first, with
    that sentence."""
    services = sorted(set(TASK_RESOURCE_RE.findall(page)))
    if len(services) != 1:
        raise ValueError(f"{url} gives task state resources of {services or 'no service'}, not of one service")
    tables = [table for table in TABLE_RE.findall(page)
              if any(HEAD_RE.match(text(cell)) for _, cell in CELL_RE.findall(table))]
    if len(tables) != 1:
        raise ValueError(f"{url} has {len(tables)} tables of service integration APIs, not one: its layout changed")
    rows = ROW_RE.findall(tables[0])
    head = [text(cell) for kind, cell in CELL_RE.findall(rows[0]) if kind == "h"]
    if len(head) != 3 or not HEAD_RE.match(head[0]) or not CORRESPONDING_RE.match(head[1]) or head[2] != DIFFERENCES:
        raise ValueError(f"{url} heads its table {head}, not the integration API, the corresponding API and the "
                         f"differences: its layout changed")
    apis = []
    for row in rows[1:]:
        cells = [cell for _, cell in CELL_RE.findall(row)]
        api = API_RE.search(cells[0]) if len(cells) == 3 else None
        linked = LINK_RE.findall(cells[1]) if api else []
        if api is None or not linked or text(cells[1]) != ", ".join(label for _, label in linked):
            raise ValueError(f"{url} has a row '{text(row)[:120]}' that is not an API, its linked APIs and their "
                             f"differences: its layout changed")
        entry = {"api": api.group("api"), "operations": [operation for operation, _ in linked]}
        for sentence in SENTENCE_RE.split(text(cells[2])):
            first = CALLED_FIRST_RE.match(sentence)
            if first:
                if "calledFirst" in entry:
                    raise ValueError(f"{url} says {entry['api']} calls two operations first")
                entry["calledFirst"] = {"operation": first.group("operation"), "member": first.group("member"),
                                        "sentence": sentence}
            elif CALLING_RE.search(sentence):
                raise ValueError(f"{url} says of {entry['api']} '{sentence}', a call in a wording this script does "
                                 f"not read: its wording changed")
        apis.append(entry)
    if not apis:
        raise ValueError(f"{url} lists no service integration API: its layout changed")
    return {"page": url, "service": services[0], "apis": apis}


def statements(block: str, url: str) -> list[dict]:
    """The statements of a policy the page gives, each with its actions, its principal, its resources and its
    conditions as the page writes them, a placeholder as its text."""
    try:
        policy = json.loads(unplaced(block))
    except json.JSONDecodeError as error:
        raise ValueError(f"{url} gives a policy that is not JSON ({error})") from error
    found = []
    for statement in policy.get("Statement") or []:
        actions = statement.get("Action")
        resources = statement.get("Resource")
        entry = {"actions": [actions] if isinstance(actions, str) else list(actions or [])}
        if statement.get("Principal") is not None:
            entry["principal"] = statement["Principal"]
        if resources is not None:
            entry["resources"] = [resources] if isinstance(resources, str) else list(resources)
        if statement.get("Condition"):
            entry["conditions"] = statement["Condition"]
        if statement.get("Effect") != "Allow" or not entry["actions"]:
            raise ValueError(f"{url} gives a statement {statement} that allows no action")
        found.append(entry)
    if not found:
        raise ValueError(f"{url} gives a policy of no statement")
    return found


def http_task(page: str) -> dict:
    """The resource of an HTTP Task, the permissions the page says it needs with that sentence, the statements of the
    policy it gives for them, and the example values it gives each of the task's fields."""
    resource = HTTP_RESOURCE_RE.search(page)
    if resource is None or FIELDS_HEADING not in page or HTTP_HEADING not in page:
        raise ValueError(f"{HTTP_PAGE} has no HTTP Task resource, fields or permissions: its layout changed")
    section = page.split(HTTP_HEADING, 1)[1].split("\n## ", 1)[0]
    if HTTP_LEAD not in section:
        raise ValueError(f"{HTTP_PAGE} no longer says '{HTTP_LEAD}': its wording changed")
    listed = section.split(HTTP_LEAD, 1)[1].lstrip(" \n").split("\n\n", 1)[0].splitlines()
    permissions = [PERMISSION_ITEM_RE.match(line) for line in listed]
    if not permissions or None in permissions:
        raise ValueError(f"{HTTP_PAGE} lists the HTTP Task's permissions as {listed}, not one action to a line")
    policies = JSON_BLOCK_RE.findall(section)
    if len(policies) != 1:
        raise ValueError(f"{HTTP_PAGE} gives {len(policies)} policies for the HTTP Task's permissions, not one")
    fields = page.split(FIELDS_HEADING, 1)[1].split("\n## ", 1)[0]
    headings = list(FIELD_RE.finditer(fields))
    examples: dict[str, list[str]] = {}
    for heading, after in zip(headings, [*headings[1:], None]):
        field = heading.group("field")
        for example in EXAMPLE_RE.finditer(fields[heading.end():after.start() if after else len(fields)]):
            if example.group("field") == field:
                examples.setdefault(field, []).append(unplaced(example.group("value")))
    if not examples:
        raise ValueError(f"{HTTP_PAGE} gives no example value of a field of the HTTP Task: its layout changed")
    scopes = [{"action": match.group("action"), "resource": match.group("resource"),
               "sentence": re.sub(r"\[([^]]*)\]\([^)]*\)", r"\1", match.group(0))}
              for match in SCOPE_RE.finditer(section)]
    return {"resource": resource.group("resource"), "sentence": HTTP_LEAD,
            "permissions": [match.group("action") for match in permissions],
            "policy": statements(policies[0], HTTP_PAGE), "scopes": scopes, "fields": dict(sorted(examples.items()))}


def assumed_role(url: str, page: str) -> dict:
    """The trust policy a page gives a role a task assumes, after its sentence on `sts:ExternalId`, with that
    sentence."""
    at = page.find(ROLE_SENTENCE)
    if at < 0 or page.find(ROLE_SENTENCE, at + 1) >= 0:
        raise ValueError(f"{url} does not say '{ROLE_SENTENCE}' once: its wording changed")
    policy = JSON_BLOCK_RE.search(page, at)
    if policy is None:
        raise ValueError(f"{url} gives no trust policy after '{ROLE_SENTENCE}': its layout changed")
    found = statements(re.sub(r"^ +", "", policy.group("body"), flags=re.M), url)
    if len(found) != 1 or "principal" not in found[0]:
        raise ValueError(f"{url} gives a trust policy of {found}, not one statement naming a principal")
    return {"page": url, "sentence": ROLE_SENTENCE, "statement": found[0]}


def build(fetch) -> dict:
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each optimized integration's table of service integration APIs and the operations each calls, the "
                    "permissions an HTTP Task needs with the policy and field examples the guide gives, and the "
                    "trust policy of a role a task assumes, from the Step Functions developer guide.",
        },
        "integrations": [integration(url, fetch(url)) for url in INTEGRATION_PAGES],
        "httpTask": http_task(fetch(HTTP_PAGE)),
        "assumedRoles": [assumed_role(url, fetch(url)) for url in ROLE_PAGES],
    }


def fetch_all(fetch=fetch_url) -> dict[str, str]:
    """Every page, by URL."""
    return {url: fetch(url) for url in SOURCES}


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(pages.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "the Step Functions developer guide", "iam-authorized-actions-sync",
                                lambda built: f"{sum(len(each['apis']) for each in built['integrations'])} "
                                              f"integration APIs, {len(built['httpTask']['permissions'])} HTTP Task "
                                              f"permissions, {len(built['assumedRoles'])} trust policies")


if __name__ == "__main__":
    sys.exit(main())
