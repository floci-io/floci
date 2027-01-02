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

And every page its table of contents lists says, here and there, how Lambda authorizes one of its actions: the
same policies page, under "Referencing durable executions in the Resource section of policies", names the actions it
checks on the function a request names, with the rules a grant is matched by:

    Lambda authorizes the lambda:ListDurableExecutionsByFunction, lambda:StopDurableExecutionsByFunction,
    lambda:ListDurableExecutionJobs, lambda:GetDurableExecutionJob, and lambda:CancelDurableExecutionJob actions
    against the function ARN from the request, not a durable execution ARN. The following rules apply to ARN matching:

    A policy that grants a qualified ARN matches only requests that use a qualified function name.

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
Every paragraph of every page the guide's table of contents lists that names an action of Lambda's in code is copied
as it stands (`statements`), with its page, the section it is under, the actions it names, and the items of the list
it leads into when it ends with a colon, so what the guide says of an action is vendored whether or not a reading
takes it yet. Of those, each saying Lambda authorizes actions "against the function ARN from the request" is read with
the actions it names and the rules its list gives (`requestFunctionArn`); one naming its actions in any other wording
than a list of them, or giving no rule, is refused, and so is a guide saying it nowhere.
Every page is also copied whole, its statements, led lists, code blocks and tables as they stand (`corpus`), so what
the guide says of another service's actions is vendored too. Of it, the Web Functions page on code in Amazon S3 names
what Lambda must be granted on a revision's code package, and checks when the revision is created:

    The bucket policy must grant the Lambda service principal (lambda.amazonaws.com) s3:GetObject and
    s3:GetObjectVersion permissions.

    Lambda checks the service principal's access when you create the revision and rejects the request if access is
    missing.

It is read with the service principal and the actions it names in code (`webFunctionCode`); a guide saying it in other
words, or not once, is refused.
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

import guide_corpus
import vendored_sources
from fetch_bedrock_reranking_permissions import Pages
from fetch_secretsmanager_required_permissions import body, fetch_url, text
from fetch_sns_source_keys import guide_pages

PAGE = "https://docs.aws.amazon.com/lambda/latest/dg/adding-layers.html"
RUNTIMES_PAGE = "https://docs.aws.amazon.com/lambda/latest/dg/cmr-permissions.html"
POLICIES_PAGE = "https://docs.aws.amazon.com/lambda/latest/dg/lambda-api-permissions-ref.html"
GUIDE = "https://docs.aws.amazon.com/lambda/latest/dg/"
TOC_PAGE = GUIDE + "toc-contents.json"
REPO_ROOT = Path(__file__).resolve().parents[2]
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
OUTPUT = REPO_ROOT / "tools/aws/sources/lambda-permissions.json"
FIELDS = ("apiPermissions", "qualifiedResources", "qualifiedBy", "statements", "requestFunctionArn", "webFunctionCode",
          "corpus")
NAMESPACE = "lambda"

# What the Web Functions page says Lambda's service principal must be granted on a revision's code package, and that
# Lambda checks it when the revision is created.
WEB_CODE_RE = re.compile(r"^The bucket policy must grant the Lambda service principal \((?P<principal>[a-z0-9.-]+"
                         r"\.amazonaws\.com)\) (?P<first>[a-z0-9-]+:[A-Za-z]+) and (?P<second>[a-z0-9-]+:[A-Za-z]+) "
                         r"permissions\.")
WEB_CODE_CHECKED = "Lambda checks the service principal's access when you create the revision and rejects the " \
                   "request if access is missing."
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

# A heading a section of a page is named by, a paragraph, an action of Lambda's in code, and the list a paragraph
# ending with a colon leads into.
SECTION_RE = re.compile(r'<h[1-6]\b[^>]*\bid="(?P<id>[^"]+)"[^>]*>(?P<title>.*?)</h[1-6]>', re.S)
CODE_ACTION_RE = re.compile(rf"<code\b[^>]*>\s*(?P<action>{NAMESPACE}:[A-Z][A-Za-z]+)\s*</code>")
LEADS_RE = re.compile(r'\s*(?:<div class="itemizedlist">\s*)?(?P<list><ul\b[^>]*>.*?</ul>)', re.S)
# A paragraph saying Lambda authorizes actions on the function a request names, and the wording it lists them in.
REQUEST_FUNCTION_RE = re.compile(r"^Lambda authorizes the (?P<actions>.+?) actions against the function ARN from the "
                                 r"request\b")
LISTED_RE = re.compile(rf"^{NAMESPACE}:[A-Z][A-Za-z]+(?:(?:, | and |, and ){NAMESPACE}:[A-Z][A-Za-z]+)*$")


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


def _items(listed: str, page: str = RUNTIMES_PAGE) -> list[str]:
    """The items of a list of `page` as text, a list with an item it does not close refused."""
    items = [text(item.group("item")) for item in LIST_ITEM_RE.finditer(listed)]
    if len(items) != len(re.findall(r"<li\b", listed)):
        raise ValueError(f"{page} lists an item it does not close: its layout changed")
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


def read_statements(guide: dict[str, str]) -> list[dict]:
    """Every paragraph of the guide's pages naming an action of Lambda's in code, as it stands, with its page, the id
    and title of the section it is under, the actions it names in their order, each once, and the items of the list
    it leads into when it ends with a colon."""
    found = []
    for url, page in guide.items():
        content = body(page)
        sections = list(SECTION_RE.finditer(content))
        for paragraph in PARAGRAPH_RE.finditer(content):
            actions = list(dict.fromkeys(code.group("action")
                                         for code in CODE_ACTION_RE.finditer(paragraph.group("paragraph"))))
            if not actions:
                continue
            said = text(paragraph.group("paragraph"))
            under = [section for section in sections if section.start() < paragraph.start()]
            entry = {"page": url, "section": under[-1].group("id") if under else None,
                     "title": text(under[-1].group("title")) if under else None, "text": said, "actions": actions}
            leads = LEADS_RE.match(content, paragraph.end()) if said.endswith(":") else None
            if leads is not None:
                entry["items"] = _items(leads.group("list"), url)
            found.append(entry)
    if not found:
        raise ValueError(f"no page {TOC_PAGE} lists names an action of {NAMESPACE} in code: its layout changed")
    return found


def read_request_function_arn(statements: list[dict]) -> list[dict]:
    """Each statement saying Lambda authorizes actions against the function ARN from the request, with its page, the
    actions it names and the rules its list gives."""
    found = []
    for statement in statements:
        matched = REQUEST_FUNCTION_RE.match(statement["text"])
        if matched is None:
            continue
        if not LISTED_RE.match(matched.group("actions")) or not statement.get("items"):
            raise ValueError(f"{statement['page']} says Lambda authorizes actions against the function ARN from the "
                             f"request in a wording it did not use, {statement['text']!r}: its wording changed")
        found.append({"page": statement["page"], "text": statement["text"], "actions": statement["actions"],
                      "rules": statement["items"]})
    if not found:
        raise ValueError(f"no page {TOC_PAGE} lists says which actions Lambda authorizes against the function ARN from "
                         f"the request: its wording changed")
    return found


def read_web_function_code(corpus: dict) -> dict:
    """What Lambda's service principal must be granted on a Web Function revision's code package, from the one
    statement saying so, with the page saying Lambda checks it when the revision is created."""
    said = [(statement, match) for statement in corpus["statements"]
            for match in [WEB_CODE_RE.match(statement["text"])] if match]
    if len(said) != 1:
        raise ValueError(f"the guide says what Lambda must be granted on a revision's code in {len(said)} places, not "
                         f"one: its wording changed")
    statement, match = said[0]
    actions = [match.group("first"), match.group("second")]
    if statement["actions"][:2] != actions:
        raise ValueError(f"{statement['page']} names {actions} but not in code: its wording changed")
    if not any(WEB_CODE_CHECKED in other["text"] for other in corpus["statements"]
               if other["page"] == statement["page"]):
        raise ValueError(f"{statement['page']} no longer says Lambda checks the access when a revision is created")
    return {"page": statement["page"], "sentence": match.group(0), "checked": WEB_CODE_CHECKED,
            "principal": match.group("principal"), "actions": actions}


def build(page: str, runtimes: str, policies: str, guide: dict[str, str]) -> dict:
    return {
        "_source": {
            "pages": [PAGE, RUNTIMES_PAGE, POLICIES_PAGE, TOC_PAGE],
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each sentence of the adding-layers page asking for permission to call an API, copied as it "
                    "stands with its paragraph, with the action it names and the resource it names it on; and each "
                    "action the customer-managed runtimes page lists, copied as its item stands, with the resource "
                    "it names and each request the page checks it on, copied as its item stands with the operations "
                    "it names; and each row of the policies page's table of the actions a function, version or "
                    "alias ARN restricts, copied as it stands with the operations, the permission it names for each "
                    "it names one for, and the resources it names; and the policies page's paragraph naming the "
                    "members a request gives a version or alias in, copied as it stands with each member; and every "
                    "paragraph of every page the guide's table of contents lists that names an action of Lambda's in "
                    "code, copied as it stands with its page, section, actions and the items of the list it leads "
                    "into; and each of those saying Lambda authorizes actions against the function ARN from the "
                    "request, with the actions and the rules it gives; and every page copied whole, its statements, "
                    "led lists, code blocks and tables as they stand (corpus), with what the Web Functions page says "
                    "Lambda's service principal must be granted on a revision's code package.",
        },
        "apiPermissions": read_permissions(page) + read_runtime_permissions(runtimes),
        "qualifiedResources": read_qualified_resources(policies),
        "qualifiedBy": read_qualified_by(policies),
        "statements": (statements := read_statements(guide)),
        "requestFunctionArn": read_request_function_arn(statements),
        "webFunctionCode": read_web_function_code(corpus := guide_corpus.corpus(guide)),
        "corpus": corpus,
    }


def built_from(read) -> dict:
    """The file made of the pages `read` gives by URL: the three pages, and every page the guide's table of contents
    lists."""
    return build(read(PAGE), read(RUNTIMES_PAGE), read(POLICIES_PAGE),
                 {url: read(url) for url in guide_pages(read(TOC_PAGE), GUIDE)})


def fetch_all(fetch=fetch_url) -> dict[str, str]:
    """The adding-layers page, the customer-managed runtimes' permissions page, the policies page, the guide's table
    of contents and every page it lists, by URL."""
    pages = Pages(fetch)
    built_from(pages)
    return pages.read


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    """Whether the pages `fetch_all` gives by URL now give something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, built_from(pages.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, fetch_all, FIELDS, fetch, built_from,
                                "the AWS Lambda Developer Guide", "iam-request-resources-sync",
                                lambda built: f"{len(built['apiPermissions'])} permissions, "
                                              f"{len(built['qualifiedResources'])} qualified resource rows, "
                                              f"{len(built['statements'])} statements")


if __name__ == "__main__":
    sys.exit(main())
