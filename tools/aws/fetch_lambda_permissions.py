#!/usr/bin/env python3
"""Vendor what the AWS Lambda Developer Guide says an operation needs beside its own action, and which version or
alias a request is checked on, into tools/aws/sources/lambda-permissions.json, a source of the IAM tables.

The Service Reference lists lambda:GetLayerVersion among the actions CreateFunction and UpdateFunctionConfiguration
are authorized by, and lambda:AssociateRuntimeVersion among PutRuntimeManagementConfig's, without saying what each is
checked on or when, and botocore does not say it either. The guide does, on two pages. Its page on adding layers, at the
head of its section:

    Make sure that you have permission to call the GetLayerVersion API on the layer version. For Event Functions in
    your AWS account, you must have this permission in your user policy. To use a layer in another account, the owner
    of that account must grant your account permission in a resource-based policy.

    https://docs.aws.amazon.com/lambda/latest/dg/adding-layers.html

And its page on the permissions of customer-managed runtimes, under "How access to customer-managed runtimes works", a
list of the actions with the resource each is checked on, then a list of the requests Lambda checks them on:

    lambda:AssociateRuntimeVersion - Lets the caller set a function to a specific runtime version by using the Manual
    runtime update mode. The resource is the runtime version ARN.

    These actions don't correspond to API operations. Instead, Lambda checks them when a principal makes one of the
    following requests:

    PutRuntimeManagementConfig, to set a function to a specific runtime version

    https://docs.aws.amazon.com/lambda/latest/dg/cmr-permissions.html

And its page on fine-tuning policies, which lists, under "Supported IAM actions and function behaviors", the actions a
function, version or alias ARN restricts:

    Action                                  Resource                          Condition
    AddPermission, RemovePermission,        Function version, Function alias  N/A
    Invoke (Permission: lambda:InvokeFunction)

    https://docs.aws.amazon.com/lambda/latest/dg/lambda-api-permissions-ref.html

The same page says, under "Referencing functions in the Resource section of policies", how a request names a version
or alias, by its ARN in one member or by a value in another, one or the other:

    When making Lambda API calls, users can specify a version or alias by passing a version ARN or alias ARN in the
    GetFunction FunctionName parameter, or by setting a value in the GetFunction Qualifier parameter.

This script copies each as it stands, with the action it names and the resource it names it on ("the GetLayerVersion
API on the layer version": lambda:GetLayerVersion, on the layer version; "The resource is the runtime version ARN":
lambda:AssociateRuntimeVersion, on the runtime version). An action of the runtimes page goes with the requests it is
checked on: each request's item is paired with the one action whose resource its words name ("to set a function to a
specific runtime version" names the runtime version). A sentence asking for permission to call an API in any other
wording, an action's item that gives no resource, an action no request is paired with, or a request naming the
resource of no action or of two, is refused, so a reworded page fails rather than dropping a check. Each row of the
policies page's table is copied with the operations its first cell names, each with the permission the row names for
it where it names one (the page lists operations whose action is not their name), and the resources its second cell
names, "N/A" naming none; a table whose head or rows changed shape is refused. The paragraph naming the two members
is copied as it stands, with the member each names; a page giving it in any other wording, or not once, is refused.
Nothing in the output is written by hand, and the generators read it against the Service Reference's authorized
actions and resource types and botocore's requests.

Run from anywhere in the repo:
    python3 tools/aws/fetch_lambda_permissions.py           # rewrite the vendored file
    python3 tools/aws/fetch_lambda_permissions.py --verify  # online: the file still says it
"""
from __future__ import annotations

import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_secretsmanager_required_permissions import body, fetch_url, text

PAGE = "https://docs.aws.amazon.com/lambda/latest/dg/adding-layers.html"
RUNTIMES_PAGE = "https://docs.aws.amazon.com/lambda/latest/dg/cmr-permissions.html"
POLICIES_PAGE = "https://docs.aws.amazon.com/lambda/latest/dg/lambda-api-permissions-ref.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
OUTPUT = REPO_ROOT / "tools/aws/sources/lambda-permissions.json"
FIELDS = ("apiPermissions", "qualifiedResources", "qualifiedBy")
NAMESPACE = "lambda"

# A sentence asking for permission to call an API, and the wording the page gives it in: the API and the resource.
ASKS_RE = re.compile(r"\bpermission to call the\b")
API_RE = re.compile(r"^Make sure that you have permission to call the (?P<api>[A-Z][A-Za-z]+) API on the "
                    r"(?P<words>[a-z]+(?: [a-z]+)*)\.$")
SENTENCE_RE = re.compile(r"(?<=\.)\s+(?=[A-Z])")

# The runtimes page's section on how access works, up to the next section.
ACCESS_SECTION_RE = re.compile(r'<h2 id="cmr-permissions-how">(?P<section>.*?)(?=<h2\b|$)', re.S)
# A list, and each item of one whatever its tag's attributes: an item whose tag gains a class is still read.
LIST_RE = re.compile(r"<ul\b[^>]*>(?P<items>.*?)</ul>", re.S)
LIST_ITEM_RE = re.compile(r"<li\b[^>]*>(?P<item>.*?)</li>", re.S)
# The paragraph the list of requests follows, and the wordings of an action's item and of a request's.
CHECKS_RE = re.compile(r"\bchecks them when a principal makes one of the following requests:$")
ACTION_ITEM_RE = re.compile(rf"^(?P<action>{NAMESPACE}:[A-Z][A-Za-z]+) \u2013 (?P<use>.+?)\. The resource is the "
                            r"(?P<words>[a-z]+(?: [a-z]+)*) ARN\.$")
REQUEST_ITEM_RE = re.compile(r"^(?P<operations>[A-Z][A-Za-z]+(?: or [A-Z][A-Za-z]+)*), (?P<purpose>.+)$")

# The policies page's table of the actions a function, version or alias ARN restricts, found by its head.
TABLE_RE = re.compile(r"<table\b[^>]*>(?P<table>.*?)</table>", re.S)
HEAD_RE = re.compile(r"<thead>(?P<head>.*?)</thead>", re.S)
ROW_RE = re.compile(r"<tr\b[^>]*>(?P<row>.*?)</tr>", re.S)
CELL_RE = re.compile(r"<t[dh]\b[^>]*>(?P<cell>.*?)</t[dh]>", re.S)
PARAGRAPH_RE = re.compile(r"<p\b[^>]*>(?P<paragraph>.*?)</p>", re.S)
TABLE_HEAD = ["Action", "Resource", "Condition"]
# An operation of the first cell, and the permission the row names for it, where it names one.
OPERATION_RE = re.compile(r"^(?P<operation>[A-Z][A-Za-z]+)"
                          rf"(?: \(Permission: (?P<action>{NAMESPACE}:[A-Z][A-Za-z]+)\))?$")
RESOURCE_RE = re.compile(r"^(?:N/A|Function(?: [a-z]+)*)$")
# The policies page's sentence on the members a request names a version or alias by: its ARN in one, or a value in
# the other, each written after the API its link names.
QUALIFIED_BY_RE = re.compile(r"\busers can specify a version or alias by passing a version ARN or alias ARN in the "
                             r"(?:[A-Z][A-Za-z]+ )?(?P<named>[A-Z][A-Za-z]+) parameter, or by setting a value in the "
                             r"(?:[A-Z][A-Za-z]+ )?(?P<qualifier>[A-Z][A-Za-z]+) parameter\.")


def read_permissions(page: str) -> list[dict]:
    """Each paragraph asking for permission to call an API, as it stands, with the action and the resource each such
    sentence of it gives."""
    found = []
    for paragraph in re.findall(r"<p>(.*?)</p>", body(page), re.S):
        said = text(paragraph)
        if not ASKS_RE.search(said):
            continue
        for sentence in SENTENCE_RE.split(said):
            if not ASKS_RE.search(sentence):
                continue
            matched = API_RE.match(sentence)
            if matched is None:
                raise ValueError(f"{PAGE} says '{sentence}', which asks for permission to call an API in no wording "
                                 f"it used: its wording changed")
            found.append({"paragraph": said, "sentence": sentence,
                          "action": f"{NAMESPACE}:{matched.group('api')}", "on": matched.group("words")})
    if not found:
        raise ValueError(f"{PAGE} asks for permission to call no API: its layout or wording changed")
    return found


def _items(listed: str) -> list[str]:
    """The items of a list as text, a list with an item it does not close refused."""
    items = [text(item.group("item")) for item in LIST_ITEM_RE.finditer(listed)]
    if len(items) != len(re.findall(r"<li\b", listed)):
        raise ValueError(f"{RUNTIMES_PAGE} lists an item it does not close: its layout changed")
    return items


def _names(words: str, said: str) -> bool:
    """Whether a request's words name a resource's: the resource's words, whole, among them."""
    return re.search(rf"\b{re.escape(words)}\b", said) is not None


def read_runtime_permissions(page: str) -> list[dict]:
    """Each action the runtimes page lists, as its item stands, with the resource it names and the requests the page
    checks it on, each request's item as it stands with the operations it names."""
    section = ACCESS_SECTION_RE.search(body(page))
    if section is None:
        raise ValueError(f"{RUNTIMES_PAGE} has no section on how access to customer-managed runtimes works: its "
                         f"layout changed")
    actions: list[dict] = []
    requests: list[dict] = []
    for listed in LIST_RE.finditer(section.group("section")):
        before = re.findall(r"<p>(.*?)</p>", section.group("section")[:listed.start()], re.S)
        items = _items(listed.group("items"))
        if items and items[0].startswith(f"{NAMESPACE}:"):
            for item in items:
                matched = ACTION_ITEM_RE.match(item)
                if matched is None:
                    raise ValueError(f"{RUNTIMES_PAGE} lists '{item}', an action whose resource it gives in no "
                                     f"wording it used: its wording changed")
                actions.append({"item": item, "action": matched.group("action"), "on": matched.group("words")})
        elif before and CHECKS_RE.search(text(before[-1])):
            for item in items:
                matched = REQUEST_ITEM_RE.match(item)
                if matched is None:
                    raise ValueError(f"{RUNTIMES_PAGE} lists '{item}', a request it checks the actions on in no "
                                     f"wording it used: its wording changed")
                requests.append({"item": item, "operations": matched.group("operations").split(" or "),
                                 "purpose": matched.group("purpose")})
    if not actions or not requests:
        raise ValueError(f"{RUNTIMES_PAGE} lists no actions or no requests it checks them on: its layout changed")
    # Every request is paired with the one action whose resource it names before any is read, so a request the page
    # adds naming no action's resource, or two, fails the build rather than going unread.
    paired: dict[str, list[dict]] = {action["action"]: [] for action in actions}
    for request in requests:
        named = [action["action"] for action in actions if _names(action["on"], request["purpose"])]
        if len(named) != 1:
            raise ValueError(f"{RUNTIMES_PAGE} lists '{request['item']}', which names the resources of "
                             f"{named or 'no action'}: its wording changed")
        paired[named[0]].append(request)
    found = []
    for action in actions:
        if not paired[action["action"]]:
            raise ValueError(f"{RUNTIMES_PAGE} checks {action['action']} on no request naming the {action['on']}: its "
                             f"wording changed")
        for request in paired[action["action"]]:
            found.append({"paragraph": action["item"], "sentence": request["item"], "action": action["action"],
                          "on": action["on"], "operations": request["operations"]})
    return found


def read_qualified_resources(page: str) -> list[dict]:
    """Each row of the policies page's table of the actions a function, version or alias ARN restricts, as it stands,
    with each operation its first cell names, the action its permission names where it names one, and the resources
    its second cell names."""
    tables = [table.group("table") for table in TABLE_RE.finditer(body(page))
              if (head := HEAD_RE.search(table.group("table"))) is not None
              and [text(cell.group("cell")) for cell in CELL_RE.finditer(head.group("head"))] == TABLE_HEAD]
    if len(tables) != 1:
        raise ValueError(f"{POLICIES_PAGE} has {len(tables)} tables headed {TABLE_HEAD}, not one: its layout changed")
    found = []
    for row in ROW_RE.finditer(HEAD_RE.sub("", tables[0])):
        cells = [cell.group("cell") for cell in CELL_RE.finditer(row.group("row"))]
        if len(cells) != len(TABLE_HEAD):
            raise ValueError(f"{POLICIES_PAGE} has a row of {len(cells)} cells, not {len(TABLE_HEAD)}: its layout "
                             f"changed")
        named = [text(paragraph.group("paragraph")) for paragraph in PARAGRAPH_RE.finditer(cells[0])]
        resources = [text(paragraph.group("paragraph")) for paragraph in PARAGRAPH_RE.finditer(cells[1])]
        # Each cell is its paragraphs: text outside them would be an operation or a resource read as nothing.
        if [" ".join(named), " ".join(resources)] != [text(cells[0]), text(cells[1])]:
            raise ValueError(f"{POLICIES_PAGE} has a row of text outside its paragraphs, {text(row.group('row'))!r}: "
                             f"its layout changed")
        operations = [OPERATION_RE.match(said) for said in named]
        if not named or None in operations or not resources or any(not RESOURCE_RE.match(said) for said in resources):
            raise ValueError(f"{POLICIES_PAGE} has a row naming {named} on {resources}, in no wording it used: its "
                             f"wording changed")
        found.append({"row": text(row.group("row")),
                      "operations": [{"operation": matched.group("operation"),
                                      **({"action": matched.group("action")} if matched.group("action") else {})}
                                     for matched in operations],
                      "resources": [said for said in resources if said != "N/A"]})
    if not found:
        raise ValueError(f"{POLICIES_PAGE} has a table of no rows: its layout changed")
    return found


def read_qualified_by(page: str) -> dict:
    """The policies page's paragraph saying a request names a version or alias by its ARN in one member or by a value
    in another, as it stands, with the two members."""
    found = [(said, matched) for paragraph in PARAGRAPH_RE.finditer(body(page))
             if (matched := QUALIFIED_BY_RE.search(said := text(paragraph.group("paragraph"))))]
    if len(found) != 1:
        raise ValueError(f"{POLICIES_PAGE} names the members a request gives a version or alias in {len(found)} times "
                         f"in the wording it used, not once: its wording changed")
    said, matched = found[0]
    return {"paragraph": said, "named": matched.group("named"), "qualifier": matched.group("qualifier")}


def build(page: str, runtimes: str, policies: str) -> dict:
    return {
        "_source": {
            "pages": [PAGE, RUNTIMES_PAGE, POLICIES_PAGE],
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each sentence of the adding-layers page asking for permission to call an API, copied as it "
                    "stands with its paragraph, with the action it names and the resource it names it on; and each "
                    "action the customer-managed runtimes page lists, copied as its item stands, with the resource "
                    "it names and each request the page checks it on, copied as its item stands with the operations "
                    "it names; and each row of the policies page's table of the actions a function, version or "
                    "alias ARN restricts, copied as it stands with the operations, the permission it names for each "
                    "it names one for, and the resources it names; and the policies page's paragraph naming the "
                    "members a request gives a version or alias in, copied as it stands with each member.",
        },
        "apiPermissions": read_permissions(page) + read_runtime_permissions(runtimes),
        "qualifiedResources": read_qualified_resources(policies),
        "qualifiedBy": read_qualified_by(policies),
    }


def fetch_all(fetch=fetch_url) -> tuple[str, str, str]:
    """The adding-layers page, the customer-managed runtimes' permissions page and the policies page."""
    return fetch(PAGE), fetch(RUNTIMES_PAGE), fetch(POLICIES_PAGE)


def stale(vendored: dict, page: str, runtimes: str, policies: str) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(page, runtimes, policies), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, (PAGE, RUNTIMES_PAGE, POLICIES_PAGE), FIELDS, fetch,
                                lambda read: build(read(PAGE), read(RUNTIMES_PAGE), read(POLICIES_PAGE)),
                                "the AWS Lambda Developer Guide", "iam-request-resources-sync",
                                lambda built: f"{len(built['apiPermissions'])} permissions, "
                                              f"{len(built['qualifiedResources'])} qualified resource rows")


if __name__ == "__main__":
    sys.exit(main())
