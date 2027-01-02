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

- The table of optimized integrations names each one supporting Run a Job (.sync), and links its page; each page's
  section "IAM policies for calling ..." gives the policies its APIs need, under a heading naming the API and a tab
  naming the integration pattern where it gives one per pattern. The page on generated IAM policies says what the
  additional permissions of a .sync task are for: polling ("Polling requires permission for `Describe` or `Get` API
  actions."), events ("so the role requires permissions for `events:PutTargets`, `events:PutRule`, and
  `events:DescribeRule`.") and cancelling ("Cancelling a task requires permission to `Cancel`, `Stop`, `Terminate`, or
  `Delete` API actions, ..."):

      https://docs.aws.amazon.com/step-functions/latest/dg/integrate-optimized.md
      https://docs.aws.amazon.com/step-functions/latest/dg/service-integration-iam-templates.md

- The page on IAM policies for Distributed Map states gives the policy for running one, for redriving one and for
  writing its results, each under its heading:

      https://docs.aws.amazon.com/step-functions/latest/dg/iam-policies-eg-dist-map.md

- Every page of the guide, as its table of contents lists it, names the resources a state calls by
  (`arn:aws:states:::sqs:sendMessage`, an ItemReader's `arn:aws:states:::s3:listObjectsV2`), the API being the
  service's own ("Even if the native service API is in camelCase, for example the API action `startSyncExecution`"):

      https://docs.aws.amazon.com/step-functions/latest/dg/toc-contents.json

This script copies each table's rows whole, each with the operation its link names and any operation its differences
say the integration calls first, with that sentence; the HTTP Task's list of permissions with its sentence, the
statements of its policy and the example values of its fields; each trust policy's statement with its sentence; each
.sync integration page's service, the APIs its task state resources name with `.sync`, and every policy of its IAM
section with its heading, the API that heading names, its tab and the pattern that tab names, as statements; the three
sentences on a .sync task's permissions with the verbs or actions each names; and every policy of the Distributed Map
page with its section's and its own heading. It reads the whole guide as `guide_corpus` does (`corpus`), so a later
reading of the guide reads what is already vendored, and copies from it each resource naming a service's API, other
than an AWS SDK integration's, with the integration patterns its suffixes name and the pages naming it
(`resources`), and each sentence saying a state calls one by the ARN of a thing named directly as its Resource, with
the thing's type and the resource naming that API on its page (`directResources`). A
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

import guide_corpus
import vendored_sources
from fetch_eks_conditions import fetch_url
from fetch_sns_source_keys import guide_pages

GUIDE = "https://docs.aws.amazon.com/step-functions/latest/dg/"
INTEGRATION_PAGES = (GUIDE + "connect-emr.html", GUIDE + "connect-emr-serverless.html")
HTTP_PAGE = GUIDE + "call-https-apis.md"
ROLE_PAGES = (GUIDE + "concepts-access-cross-acct-resources.md", GUIDE + "tutorial-access-cross-acct-resources.md")
OPTIMIZED_PAGE = GUIDE + "integrate-optimized.md"
SYNC_PAGE = GUIDE + "service-integration-iam-templates.md"
MAP_PAGE = GUIDE + "iam-policies-eg-dist-map.md"
TOC = GUIDE + "toc-contents.json"
SOURCES = (*INTEGRATION_PAGES, HTTP_PAGE, *ROLE_PAGES, OPTIMIZED_PAGE, SYNC_PAGE, MAP_PAGE, TOC)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/stepfunctions-task-permissions.json"
# What --verify compares, the file's date aside.
FIELDS = ("integrations", "httpTask", "assumedRoles", "syncTasks", "distributedMap", "corpus", "resources",
          "directResources")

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

# The table of optimized integrations, after the marker naming it, and a row of it: the integration's page and the
# workflow types each integration pattern is supported for.
OPTIMIZED_MARK = "**Optimized integrations in Step Functions**"
OPTIMIZED_HEAD = ("| Integrated service | Request Response | Run a Job - *.sync* | Wait for Callback - "
                  "*.waitForTaskToken* |")
OPTIMIZED_ROW_RE = re.compile(r"^\| \[(?P<name>[^\]]+)\]\((?P<page>connect-[a-z0-9-]+\.md)\) \| (?P<response>[^|]+?) \| "
                              r"(?P<sync>[^|]+?) \| (?P<callback>[^|]+?) \|\s*$")
SUPPORT_CELLS = ("Standard & Express", "Standard", "Not supported")
# A task state resource naming an API with the Run a Job pattern.
SYNC_RESOURCE_RE = re.compile(r"arn:aws:states:::(?P<service>[a-z0-9-]+):(?P<api>[a-z][A-Za-z]*)\.sync\b")
IAM_SECTION_RE = re.compile(r"^## IAM policies for calling [^\n]*$", re.M)
# A page with no IAM section sends its reader to the page on generated policies.
PERMISSIONS_AT_RE = re.compile(r"^[^\n]*\]\(service-integration-iam-templates\.md\)[^\n]*$", re.M)
# What precedes a policy in an IAM section: a heading, a tab, the kind of resources it is for, or the policy itself.
POLICY_MARK_RE = re.compile(r"^(?:#{3,4} \[ (?P<tab>[^\]]+) \]|#{3,4} (?P<heading>[^\n]+?)|"
                            r"\*(?:Static |Dynamic )?[Rr]esources\*:?|```json)[ \t]*$", re.M)
FENCE_END_RE = re.compile(r"^\s*```\s*$", re.M)
# The API a heading names: the API alone, in code, "IAM policy example for <API>", or "... to use <API>.sync" and
# "... using <API>.sync".
HEADING_API_RES = (re.compile(r"^`(?P<api>[A-Za-z]+)`$"),
                   re.compile(r"^IAM policy example for (?P<api>[A-Z][A-Za-z]+)$"),
                   re.compile(r"^.* (?:to use|using) (?P<api>[A-Z][A-Za-z]+)\.sync$"))
# The tabs a page gives a policy under, by the integration pattern each names.
SYNC_TABS = ("Run a Job (.sync)", ".sync or .waitForTaskToken", "Synchronous")
OTHER_TABS = ("Request Response", "Request Response and Callback (.waitForTaskToken)", "Asynchronous")
# What the page on generated IAM policies says a .sync task's additional permissions are for.
POLLING_RE = re.compile(r"^Polling requires permission for (?P<named>`[A-Z][a-z]+`(?: or `[A-Z][a-z]+`)*) API "
                        r"actions\.", re.M)
EVENTS_RE = re.compile(r"Events are routed to Step Functions by EventBridge with a managed rule, so the role requires "
                       r"permissions for (?P<named>`[a-z]+:[A-Za-z]+`(?:,? (?:and )?`[a-z]+:[A-Za-z]+`)*)\.")
CANCELLING_RE = re.compile(r"^Cancelling a task requires permission to (?P<named>`[A-Z][a-z]+`(?:,? (?:or )?"
                           r"`[A-Z][a-z]+`)*) API actions, ", re.M)
NAMED_RE = re.compile(r"`([^`]+)`")
# A resource a state calls a service's API by, an AWS SDK integration's aside (`aws-sdk:<service>:<api>`), and the
# integration patterns its suffixes name (`.sync`, `.sync:2`, `.waitForTaskToken`).
RESOURCE_RE = re.compile(r"arn:(?:aws|\$\{AWS::Partition\}|<partition>):states:::(?!aws-sdk:)"
                         r"(?P<service>[a-z0-9-]+):(?P<api>[a-z][A-Za-z0-9]*)(?P<suffix>(?:\.[a-zA-Z]+(?::[0-9]+)?)*)")
# A sentence saying a state calls a resource's API by the ARN of a thing of its service named directly as its Resource
# ("Alternatively, you can invoke a Lambda function by specifying a function ARN directly in the "Resource" field.").
DIRECT_RE = re.compile(r"(?:^|(?<=\. ))Alternatively, you can (?P<api>[a-z][A-Za-z]*) an? [A-Z][A-Za-z ]*? "
                       r"(?P<type>[a-z]+) by specifying an? (?P=type) ARN directly in the \"Resource\" field\.")
# The headings of the Distributed Map page.
MAP_SECTION_RE = re.compile(r"^## (?P<heading>[^\n]+)$", re.M)
MAP_HEADING_RE = re.compile(r"^### (?P<heading>[^\n]+)$", re.M)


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
    # A policy's Statement is one statement or a list of them.
    given = policy.get("Statement")
    for statement in [given] if isinstance(given, dict) else given or []:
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


def sync_pages(page: str) -> list[str]:
    """The page of each optimized integration the table says supports Run a Job (.sync), in its order."""
    if OPTIMIZED_MARK not in page:
        raise ValueError(f"{OPTIMIZED_PAGE} has no table of optimized integrations: its layout changed")
    table = page.split(OPTIMIZED_MARK, 1)[1].lstrip("\n")
    lines = table.splitlines()
    if not lines or lines[0].strip() != OPTIMIZED_HEAD.strip():
        raise ValueError(f"{OPTIMIZED_PAGE} heads its table of optimized integrations {lines[:1]}, not the patterns "
                         f"it gives: its layout changed")
    pages = []
    for line in lines[2:]:
        if not line.startswith("|"):
            break
        row = OPTIMIZED_ROW_RE.match(line)
        if row is None or any(row.group(cell) not in SUPPORT_CELLS for cell in ("response", "sync", "callback")):
            raise ValueError(f"{OPTIMIZED_PAGE} has a row '{line[:120]}' that is not an integration's page and the "
                             f"workflow types each pattern is supported for: its layout changed")
        if row.group("sync") != "Not supported":
            pages.append(GUIDE + row.group("page"))
    if not pages:
        raise ValueError(f"{OPTIMIZED_PAGE} names no integration supporting Run a Job: its layout changed")
    return pages


def heading_api(heading: str) -> str | None:
    """The API a heading of an IAM section names, none for a heading naming none."""
    for pattern in HEADING_API_RES:
        named = pattern.match(heading)
        if named:
            return named.group("api")
    return None


def sync_integration(url: str, page: str) -> dict:
    """The service a page's task state resources name, the APIs they name with `.sync`, and every policy of its IAM
    section: its heading, the API the heading names, its tab and the pattern that tab names ("sync", or "other" for
    another), and its statements. A tab the script does not know fails, and so does an IAM section giving no policy.
    A page with no IAM section gives no policy, and has to say where its permissions are instead (the EMR on EKS
    page's "To learn about configuring IAM permissions ... see How Step Functions generates IAM policies"), which is
    copied."""
    services = sorted(set(TASK_RESOURCE_RE.findall(page)))
    if len(services) != 1:
        raise ValueError(f"{url} gives task state resources of {services or 'no service'}, not of one service")
    apis = sorted({match.group("api") for match in SYNC_RESOURCE_RE.finditer(page)})
    section = IAM_SECTION_RE.search(page)
    if section is None:
        pointers = PERMISSIONS_AT_RE.findall(page)
        if len(pointers) != 1:
            raise ValueError(f"{url} gives no IAM policies and does not say once where its permissions are: its "
                             f"layout changed")
        return {"page": url, "service": services[0], "sync": apis, "policies": [], "permissionsAt": pointers[0]}
    policies = []
    body = page[section.end():]
    following = re.search(r"^## ", body, re.M)
    body = body[:following.start()] if following else body
    heading = tab = None
    for mark in POLICY_MARK_RE.finditer(body):
        if mark.group("tab") is not None:
            tab = mark.group("tab")
            if tab not in SYNC_TABS + OTHER_TABS:
                raise ValueError(f"{url} gives a policy under the tab '{tab}', a pattern this script does not "
                                 f"read: its layout changed")
        elif mark.group("heading") is not None:
            heading, tab = mark.group("heading"), None
        elif mark.group(0).startswith("```"):
            end = FENCE_END_RE.search(body, mark.end())
            if end is None:
                raise ValueError(f"{url} gives a policy that does not end: its layout changed")
            block = body[mark.end():end.start()]
            if not block.strip():
                continue
            entry = {"heading": heading, **({"api": heading_api(heading)} if heading and heading_api(heading)
                                            else {})}
            if tab is not None:
                entry |= {"tab": tab, "pattern": "sync" if tab in SYNC_TABS else "other"}
            policies.append(entry | {"statements": statements(block, url)})
    if not policies:
        raise ValueError(f"{url} gives an IAM section with no policy the script reads: its layout changed")
    return {"page": url, "service": services[0], "sync": apis, "policies": policies}


def named(pattern: re.Pattern, page: str, what: str) -> dict:
    """The one sentence of the page on generated IAM policies `pattern` matches, with what it names in code."""
    found = list(pattern.finditer(page))
    if len(found) != 1:
        raise ValueError(f"{SYNC_PAGE} says what {what} needs {len(found)} times, not once: its wording changed")
    sentence = found[0].group(0).strip()
    return {"sentence": sentence, "named": NAMED_RE.findall(found[0].group("named"))}


def sync_tasks(fetch) -> dict:
    """What the page on generated IAM policies says a .sync task's polling, events and cancelling need, and each page
    of an integration the table of optimized integrations says supports Run a Job."""
    page = fetch(SYNC_PAGE)
    return {"polling": named(POLLING_RE, page, "polling"), "events": named(EVENTS_RE, page, "events"),
            "cancelling": named(CANCELLING_RE, page, "cancelling"),
            "integrations": [sync_integration(url, fetch(url)) for url in sync_pages(fetch(OPTIMIZED_PAGE))]}


def distributed_map(page: str) -> list[dict]:
    """Every policy of the Distributed Map page, with the heading of its section and its own heading where it has one
    below the section's."""
    sections = list(MAP_SECTION_RE.finditer(page))
    found = []
    for section, after in zip(sections, [*sections[1:], None]):
        body = page[section.end():after.start() if after else len(page)]
        headings = list(MAP_HEADING_RE.finditer(body))
        for block in JSON_BLOCK_RE.finditer(body):
            own = [heading.group("heading") for heading in headings if heading.start() < block.start()]
            found.append({"section": section.group("heading"), **({"heading": own[-1]} if own else {}),
                          "statements": statements(block.group("body"), MAP_PAGE)})
    if not found:
        raise ValueError(f"{MAP_PAGE} gives no policy: its layout changed")
    return found


def resources(corpus: dict) -> list[dict]:
    """Each resource of the guide naming a service's API (`sqs:sendMessage`), with the suffixes it is given and the
    pages naming it, in its order: what a state's resource calls, an ItemReader's and a ResultWriter's too."""
    found: dict[str, dict] = {}
    for kind in ("blocks", "statements"):
        for entry in corpus[kind]:
            for match in RESOURCE_RE.finditer(entry["text"]):
                resource = found.setdefault(f"{match.group('service')}:{match.group('api')}",
                                            {"service": match.group("service"), "api": match.group("api"),
                                             "suffixes": [], "pages": []})
                if match.group("suffix") and match.group("suffix") not in resource["suffixes"]:
                    resource["suffixes"].append(match.group("suffix"))
                if entry["page"] not in resource["pages"]:
                    resource["pages"].append(entry["page"])
    if not found:
        raise ValueError(f"the guide {GUIDE} names no resource a state calls: its layout changed")
    return [{"resource": key, **value, "suffixes": sorted(value["suffixes"])} for key, value in sorted(found.items())]


def direct_resources(corpus: dict, named: list[dict]) -> list[dict]:
    """Each sentence of the guide saying a state calls an API by the ARN of a thing named directly as its Resource, with
    the thing's type, the one resource of its page naming that API, and the page: a Lambda function's ARN calls what
    `lambda:invoke` does. A page naming no such resource, or several, fails."""
    found = []
    for statement in corpus["statements"]:
        for match in DIRECT_RE.finditer(statement["text"]):
            same = [each["resource"] for each in named
                    if statement["page"] in each["pages"] and each["api"] == match.group("api")]
            if len(same) != 1:
                raise ValueError(f"{statement['page']} says '{match.group(0)}' beside the resources {same}, not one "
                                 f"naming its API")
            found.append({"resource": same[0], "type": match.group("type"), "page": statement["page"],
                          "sentence": match.group(0)})
    if not found:
        raise ValueError(f"the guide {GUIDE} names no resource a state calls by its ARN: it was reworded")
    return found


def guide(fetch) -> dict[str, str]:
    """Each page of the guide, by URL, every page its table of contents lists, in its order."""
    return {url: fetch(url) for url in guide_pages(fetch(TOC), GUIDE)}


def build(fetch) -> dict:
    corpus = guide_corpus.corpus(guide(fetch))
    named = resources(corpus)
    return {
        "_source": {
            "pages": [*SOURCES, *sync_pages(fetch(OPTIMIZED_PAGE))],
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each optimized integration's table of service integration APIs and the operations each calls, the "
                    "permissions an HTTP Task needs with the policy and field examples the guide gives, the trust "
                    "policy of a role a task assumes, the policies of each integration supporting Run a Job with "
                    "what a .sync task's additional permissions are for, the policies of a Distributed Map "
                    "state, what every page of the guide says, and each resource a state calls a service's API by, "
                    "from the Step Functions developer guide.",
        },
        "integrations": [integration(url, fetch(url)) for url in INTEGRATION_PAGES],
        "httpTask": http_task(fetch(HTTP_PAGE)),
        "assumedRoles": [assumed_role(url, fetch(url)) for url in ROLE_PAGES],
        "syncTasks": sync_tasks(fetch),
        "distributedMap": distributed_map(fetch(MAP_PAGE)),
        "corpus": corpus,
        "resources": named,
        "directResources": direct_resources(corpus, named),
    }


def fetch_all(fetch=fetch_url) -> dict[str, str]:
    """Every page, by URL: the fixed ones, the page of each integration the table of optimized integrations says
    supports Run a Job, and every page of the guide."""
    pages = {url: fetch(url) for url in SOURCES}
    return (pages | {url: fetch(url) for url in sync_pages(pages[OPTIMIZED_PAGE])}
            | guide_corpus.fetch_guide(GUIDE, fetch))


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(pages.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, fetch_all, FIELDS, fetch, build,
                                "the Step Functions developer guide", "iam-authorized-actions-sync",
                                lambda built: f"{sum(len(each['apis']) for each in built['integrations'])} "
                                              f"integration APIs, {len(built['httpTask']['permissions'])} HTTP Task "
                                              f"permissions, {len(built['assumedRoles'])} trust policies, "
                                              f"{len(built['syncTasks']['integrations'])} .sync integrations, "
                                              f"{len(built['distributedMap'])} Distributed Map policies, "
                                              f"{len(built['resources'])} resources")


if __name__ == "__main__":
    sys.exit(main())
