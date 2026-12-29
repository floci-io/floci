#!/usr/bin/env python3
"""Vendor what the IAM Identity Center User Guide says of IAM into src/main/resources/aws/identity-center-guide.json,
which IamService reads, from every page the guide's table of contents lists:

    https://docs.aws.amazon.com/singlesignon/latest/userguide/toc-contents.json

- Every paragraph naming an action in code is copied as it stands (`statements`), with its page, the section it is
  under and the actions it names, so what the guide says of an action is vendored whether or not a reading takes it
  yet. A token is an action when the Service Reference lists it as one of its namespace's, or an AWS managed policy
  names it, with no wildcard, in an `Action` or `NotAction` (src/main/resources/iam/managed-policy-documents.json,
  which tools/aws/regen_managed_policies.py vendors: AWS grants some an action the Service Reference does not list
  yet): the guide writes condition keys (`aws:RequestedRegion`) and placeholders (`service:ActionOne`) the same way,
  and those are not.

      https://servicereference.us-east-1.amazonaws.com/

- "Using service-linked roles" gives the roles Identity Center makes in an account, by their path and name prefix,
  and the IAM actions its service-linked role is allowed on them (`reservedRoles`):

      The AWSSSOServiceRolePolicy service-linked role permissions policy allows IAM Identity Center to complete the
      following on roles on the path "/aws-reserved/sso.amazonaws.com/" and with the name prefix "AWSReservedSSO_":
      iam:AttachRolePolicy, iam:CreateRole, iam:DeleteRole, ...

      https://docs.aws.amazon.com/singlesignon/latest/userguide/using-service-linked-roles.html

- "Troubleshooting IAM Identity Center issues" gives the error IAM answers a change to one of them with
  (`protectedRoles`):

      When reviewing IAM Roles in an account, you may notice role names beginning with 'AWSReservedSSO_'. These are
      the roles which the IAM Identity Center service has created in the account, ... Attempting to modify these
      roles from within the IAM console will result in the following error:

      'Cannot perform the operation on the protected role 'AWSReservedSSO_RoleName_Here' - this role is only
      modifiable by AWS'

      https://docs.aws.amazon.com/singlesignon/latest/userguide/troubleshooting.html

  The guide gives no code. AWS's emulator evaluation suite records IAM answering the same message on a service-linked
  role, the role written as the request member naming it ({RoleName}), in
  src/main/resources/iam/service-linked-role-refusals.json, which tools/aws/fetch_iam_slr_refusals.py vendors from it:
  the suite's message the page's matches, with the role's name, the name prefix and the value the page marks as
  replaceable, at that member, gives the code and the member, and the message is copied as the suite writes it, the
  quotes the page wraps it in left out. botocore's IAM model gives the code's HTTP status and the operations answering
  it that take that member. A message the suite records under no code and member, or under two, is refused.

A page that no longer gives what is read of it is refused, and so is a guide whose pages name no action in code.
Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_identity_center_guide.py           # rewrite the vendored file from the guide
    python3 tools/aws/fetch_identity_center_guide.py --verify  # online: the file still says what the guide does
"""
from __future__ import annotations

import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_access_denied_forms import REFERENCE_INDEX, reference_index
from fetch_bedrock_reranking_permissions import Pages
from fetch_eks_conditions import fetch_url, text
from fetch_secretsmanager_required_permissions import body
from fetch_sns_source_keys import code_text, guide_pages
from regen_partitions import resolve_botocore_data
from request_shapes import errors_from, load_model

GUIDE = "https://docs.aws.amazon.com/singlesignon/latest/userguide/"
TOC = GUIDE + "toc-contents.json"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "src/main/resources/aws/identity-center-guide.json"
SUITE_REFUSALS = REPO_ROOT / "src/main/resources/iam/service-linked-role-refusals.json"
MANAGED_POLICIES = REPO_ROOT / "src/main/resources/iam/managed-policy-documents.json"
MODEL = Path("iam/2010-05-08")
FIELDS = ("statements", "reservedRoles", "protectedRoles")
# A value of a refusal AWS's evaluation suite records, written as the request member it is ({RoleName}).
MEMBER_RE = r"\{(?P<member>[A-Za-z]+)\}"

SECTION_RE = re.compile(r'<h[1-6]\b[^>]*\bid="(?P<id>[^"]+)"[^>]*>(?P<title>.*?)</h[1-6]>', re.S)
ANY_PARAGRAPH_RE = re.compile(r"<p\b[^>]*>(?P<paragraph>.*?)</p>", re.S)
CODE_ACTION_RE = re.compile(r"<code\b[^>]*>\s*(?P<action>[a-z0-9-]+:[A-Z][A-Za-z0-9]+)\s*</code>")
REPLACEABLE_RE = re.compile(r'<code class="replaceable">(.*?)</code>', re.S)
CODE_BLOCK_RE = re.compile(r"\s*<pre\b[^>]*>(?P<block>.*?)</pre>", re.S)
LIST_RE = re.compile(r"\s*<div class=\"itemizedlist\">\s*<ul\b[^>]*>(?P<items>.*?)</ul>", re.S)
RESERVED_RE = re.compile(r"\ballows IAM Identity Center to complete the following on roles on the path "
                         r"[“\"](?P<path>/[^”\"]+)[”\"] and with the name prefix [“\"](?P<prefix>[^”\"]+)[”\"]:$")
PROTECTED_RE = re.compile(r"\brole names beginning with [‘'](?P<prefix>[^’']+)[’']\. .* will result in the following "
                          r"error:$")


def written_namespaces(guide: dict[str, str]) -> set[str]:
    """The namespace of every token the guide's pages write in code the way an action is written."""
    return {code.group("action").split(":")[0] for page in guide.values()
            for code in CODE_ACTION_RE.finditer(body(page))}


def reference_actions(fetch, namespaces: set[str]) -> set[str]:
    """Every action the Service Reference lists for each of `namespaces` it documents, as `namespace:action` in lower
    case, as an action is matched; a namespace it documents nothing of has no action."""
    index = reference_index(fetch)
    return {f"{namespace}:{action['Name']}".lower() for namespace in sorted(namespaces & index.keys())
            for action in json.loads(fetch(index[namespace]))["Actions"]}


def policy_actions(documents: dict) -> set[str]:
    """Every action an AWS managed policy's document names by itself, with no wildcard, in an `Action` or `NotAction`,
    in lower case, as an action is matched."""
    found = set()
    for document in documents.values():
        statements = document["Statement"]
        for statement in statements if isinstance(statements, list) else [statements]:
            for member in ("Action", "NotAction"):
                named = statement.get(member, [])
                found |= {action.lower() for action in ([named] if isinstance(named, str) else named)
                          if "*" not in action and "?" not in action}
    return found


def guide_statements(guide: dict[str, str], actions: set[str]) -> list[dict]:
    """Every paragraph of the guide's pages naming one of `actions` in code, as it stands, with its page, the id and
    title of the section it is under, and the actions it names in their order, each once."""
    found = []
    for url, page in guide.items():
        content = body(page)
        sections = list(SECTION_RE.finditer(content))
        for paragraph in ANY_PARAGRAPH_RE.finditer(content):
            actions_named = list(dict.fromkeys(code.group("action")
                                               for code in CODE_ACTION_RE.finditer(paragraph.group("paragraph"))
                                               if code.group("action").lower() in actions))
            if actions_named:
                under = [section for section in sections if section.start() < paragraph.start()]
                found.append({"page": url, "section": under[-1].group("id") if under else None,
                              "title": text(under[-1].group("title")) if under else None,
                              "text": text(paragraph.group("paragraph")), "actions": actions_named})
    if not found:
        raise ValueError(f"no page {TOC} lists names an action in code: its layout changed")
    return found


def reserved_roles(guide: dict[str, str], known: set[str]) -> list[dict]:
    """Each paragraph giving the path and name prefix of the roles Identity Center's service-linked role is allowed
    actions on, with the actions the list after it names in code, in their order: each one of the `known` ones."""
    found = []
    for url, page in guide.items():
        content = body(page)
        for paragraph in ANY_PARAGRAPH_RE.finditer(content):
            said = RESERVED_RE.search(text(paragraph.group("paragraph")))
            if said is None:
                continue
            listed = LIST_RE.match(content, paragraph.end())
            actions = [code.group("action") for code in CODE_ACTION_RE.finditer(listed.group("items"))] \
                if listed else []
            if not actions:
                raise ValueError(f"{url} lists no action in code after '{text(paragraph.group('paragraph'))}': its "
                                 f"layout changed")
            unlisted = [action for action in actions if action.lower() not in known]
            if unlisted:
                raise ValueError(f"{url} lists {unlisted} after '{text(paragraph.group('paragraph'))}', which the "
                                 f"Service Reference lists as no action")
            found.append({"page": url, "text": text(paragraph.group("paragraph")), "path": said.group("path"),
                          "namePrefix": said.group("prefix"), "actions": actions})
    if not found:
        raise ValueError(f"no page {TOC} lists gives the path and name prefix of the roles Identity Center makes: it "
                         f"was reworded")
    return found


def message(block: str, prefix: str) -> re.Pattern:
    """The error a code block prints, the quotes wrapping it left out, as a pattern a refusal the suite records matches
    when it writes the role's name, `prefix` and the value the block marks as replaceable, as a request member."""
    named = REPLACEABLE_RE.sub(lambda value: "\0", block)
    printed = code_text(named)
    if not (len(printed) > 1 and printed[0] == printed[-1] == "'"):
        raise ValueError(f"the error '{printed}' is not wrapped in quotes: its layout changed")
    printed = printed[1:-1]
    role = "'" + prefix + "\0'"
    if printed.count(role) != 1 or printed.count("\0") != 1:
        raise ValueError(f"the error '{printed}' does not name one role of the prefix {prefix}: it was reworded")
    before, after = printed.split(role)
    return re.compile(re.escape(before) + "'" + MEMBER_RE + "'" + re.escape(after))


def protected_roles(guide: dict[str, str], model: dict, suite: dict) -> list[dict]:
    """Each error the guide says a change to a role of a name prefix is answered with: the paragraph saying so, the
    message of the code block after it, the code AWS's evaluation suite records that message under, with the HTTP
    status botocore's IAM model gives the code, and the operations of the model answering it that take the member the
    suite writes the role as."""
    errors = errors_from(model)
    found = []
    for url, page in guide.items():
        content = body(page)
        sections = list(SECTION_RE.finditer(content))
        for paragraph in ANY_PARAGRAPH_RE.finditer(content):
            said = PROTECTED_RE.search(text(paragraph.group("paragraph")))
            if said is None:
                continue
            block = CODE_BLOCK_RE.match(content, paragraph.end())
            if block is None:
                raise ValueError(f"{url} prints no error after '{text(paragraph.group('paragraph'))}': its layout "
                                 f"changed")
            printed = message(block.group("block"), said.group("prefix"))
            recorded = {(refusal["code"], matched.group("member"), refusal["message"])
                        for refusal in suite["refusals"]
                        for matched in [printed.fullmatch(refusal["message"])] if matched}
            if len(recorded) != 1:
                raise ValueError(f"AWS's evaluation suite records the error {url} prints under {len(recorded)} codes "
                                 f"and members, not one")
            code, member, written = recorded.pop()
            if code not in errors:
                raise ValueError(f"botocore's IAM model declares no error {code}")
            shape = errors[code]
            operations = sorted(name for name, spec in model["operations"].items()
                                if any(error["shape"] == shape for error in spec.get("errors", []))
                                and member in model["shapes"].get(spec.get("input", {}).get("shape"), {})
                                .get("members", {}))
            if not operations:
                raise ValueError(f"no operation of botocore's IAM model answers {code} on a {member}")
            under = [section for section in sections if section.start() < paragraph.start()]
            found.append({"page": url, "section": under[-1].group("id") if under else None,
                          "text": text(paragraph.group("paragraph")), "namePrefix": said.group("prefix"),
                          "message": written, "roleMember": member, "code": code,
                          "status": model["shapes"][shape]["error"]["httpStatusCode"], "operations": operations})
    if not found:
        raise ValueError(f"no page {TOC} lists gives the error a change to a role Identity Center made is answered "
                         f"with: it was reworded")
    return found


def guide(fetch) -> dict[str, str]:
    """Every page the guide's table of contents lists, by URL."""
    return {url: fetch(url) for url in guide_pages(fetch(TOC), GUIDE)}


def build(fetch, model: dict | None = None, provenance: str | None = None, suite: dict | None = None,
          managed: dict | None = None) -> dict:
    if model is None:
        data, provenance = resolve_botocore_data(None)
        model = load_model(data, MODEL)
    if suite is None:
        suite = json.loads(SUITE_REFUSALS.read_text(encoding="utf-8"))
    if managed is None:
        managed = json.loads(MANAGED_POLICIES.read_text(encoding="utf-8"))
    pages = guide(fetch)
    actions = reference_actions(fetch, written_namespaces(pages)) | policy_actions(managed)
    reserved = reserved_roles(pages, actions)
    protected = protected_roles(pages, model, suite)
    prefixes = {role["namePrefix"] for role in reserved}
    for role in protected:
        if role["namePrefix"] not in prefixes:
            raise ValueError(f"{role['page']} gives the error of a role of the prefix {role['namePrefix']}, which "
                             f"no path the guide gives Identity Center's roles has")
    return {
        "_source": {
            "pages": [TOC],
            "reference": REFERENCE_INDEX,
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "suite": str(SUITE_REFUSALS.relative_to(REPO_ROOT)),
            "managedPolicies": str(MANAGED_POLICIES.relative_to(REPO_ROOT)),
            "botocore": provenance,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "What the IAM Identity Center User Guide says of IAM, from every page its table of contents "
                    "lists: every paragraph naming an action in code (one the Service Reference lists or an AWS "
                    "managed policy names), copied as it stands with its page, section and actions; the path and "
                    "name prefix of the roles Identity Center makes, with the actions its service-linked role is "
                    "allowed on them; and the error the guide says a change to such a role is answered with, its "
                    "role written as the request member naming it (roleMember), with the code AWS's evaluation "
                    "suite records that message under, the code's HTTP status and the operations answering it in "
                    "botocore's IAM model.",
        },
        "statements": guide_statements(pages, actions),
        "reservedRoles": reserved,
        "protectedRoles": protected,
    }


def fetch_all(fetch=fetch_url) -> dict[str, str]:
    """The guide's table of contents and every page it lists, by URL."""
    pages = Pages(fetch)
    reference_actions(pages, written_namespaces(guide(pages)))
    return pages.read


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, fetch_all, FIELDS, fetch, build,
                                "the IAM Identity Center User Guide", None,
                                lambda built: f"{len(built['statements'])} statements, "
                                              f"{len(built['protectedRoles'])} protected roles")


if __name__ == "__main__":
    sys.exit(main())
