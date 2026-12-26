#!/usr/bin/env python3
"""Vendor what the Amazon DynamoDB developer guide says DynamoDB asks AWS KMS for, for a table protected by a KMS key of
the account, into tools/aws/sources/dynamodb-kms-permissions.json, a source of the IAM tables.

DynamoDB calls AWS KMS for such a table, some requests as the principal who selected the key and others as itself, and
neither the Service Reference nor botocore says which those are. The guide's encryption at rest usage notes do:

    When you select a customer managed key to protect a DynamoDB table, DynamoDB gets permission to use the KMS key on
    behalf of the principal who makes the selection.

    The grants that DynamoDB creates are specific to a table. The principal in the CreateGrant request is the user who
    created the table.

    https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/encryption.usagenotes.html

This script copies, each with the sentence or the example saying it:

- the sentence on selecting a key, with the kind of key it names;
- the permissions DynamoDB requires at a minimum on a customer managed key, each with the actions it stands for;
- the statement of each key policy the page gives (the customer managed key's example, the AWS managed key's) that
  conditions DynamoDB's use on `kms:ViaService`: its principal, actions and condition;
- the encryption context's pairs: each key, and what its value is;
- each request the monitoring section names without an event (DescribeKey, RetireGrant), with what DynamoDB sends it
  for;
- each AWS CloudTrail event the monitoring section gives: its name, the sentences leading it, whom it is made as
  (`userIdentity.type`, `AWSService` for DynamoDB itself), what invokes it, the Region it is recorded in, and its
  request parameters, the example's key left out and each encryption context pair holding what the context section says
  its value is;
- from the guide's page on managing encrypted tables, each AWS CLI example naming a key: its command and the option and
  member naming the key.

A page in any other form is refused, so a reworded page fails rather than dropping a check. Nothing in the output is
written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_dynamodb_kms_permissions.py           # rewrite the vendored file
    python3 tools/aws/fetch_dynamodb_kms_permissions.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

from fetch_aps_kms_permissions import blocks, one, section, sentences
from fetch_eks_conditions import fetch_url
from regen_aps_prometheus_apis import inline_text

GUIDE = "https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/"
USAGE_PAGE = GUIDE + "encryption.usagenotes.html"
TUTORIAL_PAGE = GUIDE + "encryption.tutorial.html"
PAGES = (USAGE_PAGE, TUTORIAL_PAGE)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/dynamodb-kms-permissions.json"

# The usage notes' sections this script reads, by the id of their headings.
CUSTOMER_POLICY_SECTION = "dynamodb-customer-cmk-policy"
AWS_POLICY_SECTION = "dynamodb-policies"
CONTEXT_SECTION = "dynamodb-encryption-context"
TRAIL_SECTION = "dynamodb-cmk-trail"
# The managing page's sections giving the AWS CLI examples.
CLI_SECTIONS = ("encryption.tutorial-cli", "encryption.tutorial-update-cli")

SELECTION_RE = re.compile(r"^When you select an? (?P<key>[a-z]+ managed key) to protect an? DynamoDB table, DynamoDB "
                          r"gets permission to use the KMS key on behalf of the principal who makes the selection\.$")
MINIMUM_RE = re.compile(r"^At a minimum, DynamoDB requires the following permissions on an? "
                        r"(?P<key>[a-z]+ managed key):$")
PERMISSION_RE = re.compile(r"^(?P<action>kms:[A-Z][A-Za-z]+\*?)(?: \(for (?P<covers>[^)]*)\))?$")
ACTION_RE = re.compile(r"kms:[A-Z][A-Za-z]+\*?")
CONTEXT_KEY_RE = re.compile(r"^The key is (?P<key>aws:dynamodb:[A-Za-z]+)\.$")
CONTEXT_VALUE_RE = re.compile(r"^The value is the (?P<value>[A-Za-z ]+)\.$")
REQUEST_RE = re.compile(r"\buses an? (?P<operation>[A-Z][A-Za-z]+) operation to (?P<purpose>[^.]+)\.$")
TERM_RE = re.compile(r"<dt>(?P<term>.*?)</dt>\s*<dd>(?P<body>.*?)</dd>", re.S)
CLI_RE = re.compile(r"^aws dynamodb (?P<command>[a-z-]+) ")
OPTION_RE = re.compile(r"(?P<option>--[a-z-]+) (?P<value>[^\s\\]+)")
CONTEXT_MEMBERS = ("encryptionContext", "constraints.encryptionContextSubset")


def selection(page: str) -> dict:
    """The sentence on selecting a key, with the kind of key it names."""
    match, sentence = one(section(page, CUSTOMER_POLICY_SECTION, USAGE_PAGE), SELECTION_RE, "selecting a key",
                          USAGE_PAGE)
    return {"key": match.group("key"), "sentence": sentence}


def minimum_permissions(page: str) -> dict:
    """The permissions DynamoDB requires at a minimum on a customer managed key, in the page's order, each with the
    actions it stands for, and the sentence leading them."""
    content = section(page, CUSTOMER_POLICY_SECTION, USAGE_PAGE)
    match, sentence = one(content, MINIMUM_RE, "the permissions DynamoDB requires", USAGE_PAGE)
    lists = re.findall(r"<ul\b[^>]*>(.*?)</ul>", content, re.S)
    if not lists:
        raise ValueError(f"{USAGE_PAGE} gives no list of the permissions DynamoDB requires: its layout changed")
    permissions = []
    for item in re.findall(r"<li\b[^>]*>(.*?)</li>", lists[0], re.S):
        listed = PERMISSION_RE.match(inline_text(item))
        covers = ACTION_RE.findall(listed.group("covers") or "") if listed else []
        if listed is None or listed.group("action").endswith("*") != bool(covers):
            raise ValueError(f"{USAGE_PAGE} lists the permission {inline_text(item)!r}, not an AWS KMS action with the "
                             f"actions a wildcard stands for: its wording changed")
        permissions.append({"action": listed.group("action"), "covers": covers})
    actions = [permission["action"] for permission in permissions]
    if not permissions or len(set(actions)) != len(actions):
        raise ValueError(f"{USAGE_PAGE} lists the permissions {actions}, not each AWS KMS action once: its layout "
                         f"changed")
    return {"key": match.group("key"), "sentence": sentence, "permissions": permissions}


def _actions(statement: dict, anchor: str) -> list[str]:
    """A statement's actions in the order it gives them, each an AWS KMS action given once."""
    actions = statement.get("Action")
    actions = [actions] if isinstance(actions, str) else list(actions or [])
    if not actions or not all(ACTION_RE.fullmatch(action) for action in actions) or len(set(actions)) != len(actions):
        raise ValueError(f"{USAGE_PAGE} gives a statement under {anchor} the actions {actions}, not AWS KMS actions "
                         f"each once: its wording changed")
    return actions


def key_policy(page: str, anchor: str) -> dict:
    """The statement of the first key policy of the section `anchor` that conditions the use on `kms:ViaService`: its
    Sid, effect, principal, actions in the order it gives them, and each operator of its condition with its keys and
    values; and each statement of the policy allowing a service principal, with the actions it allows. A policy that is
    not JSON, or none or several statements conditioned on `kms:ViaService`, is refused."""
    found = blocks(section(page, anchor, USAGE_PAGE))
    if not found:
        raise ValueError(f"{USAGE_PAGE} gives no key policy under {anchor}: its layout changed")
    try:
        policy = json.loads(found[0])
    except ValueError as error:
        raise ValueError(f"{USAGE_PAGE} gives a key policy under {anchor} that is not JSON ({error})") from error
    statements = [statement for statement in policy.get("Statement") or []
                  if any("kms:ViaService" in (keys or {}) for keys in (statement.get("Condition") or {}).values())]
    if len(statements) != 1:
        raise ValueError(f"{USAGE_PAGE} gives {len(statements)} statements under {anchor} conditioned on "
                         f"kms:ViaService, not one: its wording changed")
    statement = statements[0]
    services = [{"service": service, "effect": each.get("Effect"), "actions": _actions(each, anchor)}
                for each in policy.get("Statement") or [] if isinstance(each.get("Principal"), dict)
                for service in ([each["Principal"].get("Service")] if isinstance(each["Principal"].get("Service"), str)
                                else each["Principal"].get("Service") or [])]
    return {"sid": statement.get("Sid"), "effect": statement.get("Effect"), "principal": statement.get("Principal"),
            "actions": _actions(statement, anchor), "condition": statement["Condition"], "servicePrincipals": services}


def context(page: str) -> list[dict]:
    """The encryption context's pairs, in the page's order: each key, and what its value is."""
    pairs = []
    for item in re.findall(r"<li\b[^>]*>(.*?)</li>", section(page, CONTEXT_SECTION, USAGE_PAGE), re.S):
        key, _ = one(item, CONTEXT_KEY_RE, "an encryption context pair's key", USAGE_PAGE)
        value, _ = one(item, CONTEXT_VALUE_RE, "an encryption context pair's value", USAGE_PAGE)
        pairs.append({"key": key.group("key"), "value": value.group("value")})
    if not pairs or len({pair["key"] for pair in pairs}) != len(pairs):
        raise ValueError(f"{USAGE_PAGE} gives the encryption context pairs {pairs}, not each key once: its layout "
                         f"changed")
    return pairs


def requests(page: str) -> list[dict]:
    """Each request the monitoring section names without giving its event, with what DynamoDB sends it for."""
    content = section(page, TRAIL_SECTION, USAGE_PAGE)
    lead = content[:content.find("<dl")] if "<dl" in content else content
    found = [{"operation": match.group("operation"), "purpose": match.group("purpose"), "sentence": sentence}
             for sentence in sentences(lead) for match in [REQUEST_RE.search(sentence)] if match]
    if not found:
        raise ValueError(f"{USAGE_PAGE} names no request DynamoDB sends beside its events: its wording changed")
    return found


def _pairs(event: str, value, keys: dict[str, str]) -> dict[str, str]:
    """An encryption context's pairs, each holding what the context section says its value is."""
    if not isinstance(value, dict) or not value or set(value) - set(keys):
        raise ValueError(f"{USAGE_PAGE} gives {event} an encryption context {value} that is not pairs of the keys the "
                         f"context section gives: its layout changed")
    return {key: keys[key] for key in value}


def events(page: str, keys: dict[str, str]) -> list[dict]:
    """Each AWS CloudTrail event the monitoring section gives, in the page's order: its name, the sentences leading it,
    whom it is made as and what invokes it, the Region it is recorded in, and its request parameters, the example's key
    left out and each encryption context pair (`keys`) holding what its value is. A term whose event is not one AWS KMS
    event of its name, or an event given twice, is refused."""
    found = []
    for term in TERM_RE.finditer(section(page, TRAIL_SECTION, USAGE_PAGE)):
        name = inline_text(term.group("term"))
        examples = blocks(term.group("body"))
        if len(examples) != 1:
            raise ValueError(f"{USAGE_PAGE} gives {len(examples)} examples under {name}, not one: its layout changed")
        try:
            event = json.loads(examples[0])
        except ValueError as error:
            raise ValueError(f"{USAGE_PAGE} gives an AWS CloudTrail example under {name} that is not JSON "
                             f"({error})") from error
        identity = event.get("userIdentity") if isinstance(event, dict) else None
        parameters = event.get("requestParameters") if isinstance(event, dict) else None
        if not isinstance(identity, dict) or not isinstance(parameters, dict) or event.get("eventName") != name \
                or event.get("eventSource") != "kms.amazonaws.com" or not isinstance(identity.get("type"), str) \
                or not isinstance(identity.get("invokedBy"), str) or not isinstance(event.get("awsRegion"), str):
            raise ValueError(f"{USAGE_PAGE} gives an AWS CloudTrail example under {name} that is not an AWS KMS event "
                             f"of that name with whom it is made as, what invokes it, its Region and its request: its "
                             f"layout changed")
        request = {}
        for member, value in parameters.items():
            if member == "keyId":
                continue
            if member == "encryptionContext":
                value = _pairs(name, value, keys)
            elif member == "constraints":
                if not isinstance(value, dict) or set(value) != {"encryptionContextSubset"}:
                    raise ValueError(f"{USAGE_PAGE} gives {name} constraints {value} other than an encryption context "
                                     f"subset: its layout changed")
                value = {"encryptionContextSubset": _pairs(name, value["encryptionContextSubset"], keys)}
            request[member] = value
        lead = [sentence for paragraph in re.findall(r"<p\b[^>]*>(.*?)</p>", term.group("body"), re.S)
                for sentence in re.split(r"(?<=\.)\s+(?=[A-Z])", inline_text(paragraph))]
        found.append({"eventName": name, "lead": lead, "userIdentity": identity["type"],
                      "invokedBy": identity["invokedBy"], "awsRegion": event["awsRegion"], "request": request})
    names = [each["eventName"] for each in found]
    if not names or len(set(names)) != len(names):
        raise ValueError(f"{USAGE_PAGE} gives the AWS CloudTrail events {names}, not each AWS KMS request once: its "
                         f"layout changed")
    return found


def key_members(page: str) -> list[dict]:
    """Each AWS CLI example of the managing page naming a key, in the page's order: its command, and the option and
    member naming the key."""
    found = []
    for anchor in CLI_SECTIONS:
        for block in blocks(section(page, anchor, TUTORIAL_PAGE)):
            command = CLI_RE.match(block.strip())
            if command is None:
                continue
            for option in OPTION_RE.finditer(block):
                members = [pair.split("=", 1)[0] for pair in option.group("value").split(",") if "=" in pair]
                if "KMSMasterKeyId" in members:
                    found.append({"command": command.group("command"), "option": option.group("option"),
                                  "member": "KMSMasterKeyId"})
    if not found:
        raise ValueError(f"{TUTORIAL_PAGE} gives no AWS CLI example naming a key: its layout changed")
    return found


def build(usage_page: str, tutorial_page: str) -> dict:
    pairs = context(usage_page)
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The encryption at rest usage notes' sentence on selecting a key, the permissions DynamoDB "
                    "requires, the statements of its key policies conditioned on kms:ViaService, the encryption "
                    "context, the requests and AWS CloudTrail events of what DynamoDB sends AWS KMS, and the managing "
                    "page's AWS CLI examples naming a key, as they stand, with what each names.",
        },
        "selection": selection(usage_page),
        "minimum": minimum_permissions(usage_page),
        "keyPolicies": {"customerManaged": key_policy(usage_page, CUSTOMER_POLICY_SECTION),
                        "awsManaged": key_policy(usage_page, AWS_POLICY_SECTION)},
        "context": pairs,
        "requests": requests(usage_page),
        "events": events(usage_page, {pair["key"]: pair["value"] for pair in pairs}),
        "keyMembers": key_members(tutorial_page),
    }


def fetch_all(fetch=fetch_url) -> tuple[str, ...]:
    return tuple(fetch(page) for page in PAGES)


def stale(vendored: dict, pages: tuple[str, ...]) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    built = build(*pages)
    return any(vendored.get(key) != built[key] for key in built if key != "_source")


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the pages")
    args = parser.parse_args(argv)
    try:
        pages = fetch_all(fetch)
        built = build(*pages)
    except (OSError, ValueError) as error:
        print(f"error: {error}", file=sys.stderr)
        return 2
    if args.verify:
        if stale(json.loads(OUTPUT.read_text(encoding="utf-8")), pages):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the DynamoDB developer guide does: run "
                  f"tools/aws/fetch_dynamodb_kms_permissions.py and then make iam-authorized-actions-sync",
                  file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the pages")
        return 0
    OUTPUT.write_text(json.dumps(built, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(built['events'])} events)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
