#!/usr/bin/env python3
"""Vendor what the Step Functions developer guide says a request using a state machine's versions and aliases is
authorized by into tools/aws/sources/stepfunctions-version-permissions.json, a source of the request condition key
table and of the authorized-actions table.

AWS's Service Reference gives ten Step Functions actions the key `states:StateMachineQualifier`, typed as a list of
strings, without saying what a request gives it, and lists `states:PublishStateMachineVersion` among the actions
CreateStateMachine and UpdateStateMachine are authorized by, without saying when; botocore says neither. The guide's
page on authorizing versions and aliases says both:

    If you use the `publish` parameter of the CreateStateMachine and UpdateStateMachine API actions to publish a new
    state machine version, you also need the `ALLOW` permission on the PublishStateMachineVersion API action.

    You can use a qualifier to further scope down the authorization permission needed by a version or an alias. A
    qualifier refers to a version number or an alias name. You use the qualifier to qualify a state machine. The
    following example is a state machine ARN that uses an alias named `PROD` as the qualifier.

        arn:aws:states:region:account-id:stateMachine:myStateMachine:PROD

    You scope down the permissions using the optional context key named `states:StateMachineQualifier` ...
    The following list specifies the API actions on which you can scope down the permissions with the
    `StateMachineQualifier` context key.

    https://docs.aws.amazon.com/step-functions/latest/dg/auth-version-alias.html

And AWS's emulator evaluation suite, whose checks were each "verified against at least two sandboxed AWS accounts, so
it asserts real AWS behavior", records which qualifiers a request writing an alias gives the key:

    A states:StateMachineQualifier condition authorizing CreateStateMachineAlias/UpdateStateMachineAlias must list
    BOTH the alias name being written AND every version in its routingConfiguration: either missing is denied, and
    only granting both lets the call through.

    https://github.com/aws/aws-emulator-evaluation-suite/tree/main/behavioral/stepfunctions (CC0-1.0)

This script copies, as they stand: the `publish` sentence, with each operation it names, the member it names and the
action it needs; the key, the sentence saying what a qualifier is, the example ARN with the qualifier it names, and
the operations listed for the key; and the check's sentence with the actions its policy grants, which it reads from
the check's source, never running it, and the member it names as holding the versions. Nothing in the output is written
by hand. regen_request_condition_keys.py reads the key from what each operation's request names (`qualifier`), and
regen_iam_authorized_actions.py reads the `publish` sentence as a required permission (`required`).

Run from anywhere in the repo:
    python3 tools/aws/fetch_stepfunctions_version_permissions.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_stepfunctions_version_permissions.py --verify  # online: the file still says what they do
"""
from __future__ import annotations

import ast
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_eks_conditions import fetch_url

PAGE = "https://docs.aws.amazon.com/step-functions/latest/dg/auth-version-alias.md"
CHECK = ("https://raw.githubusercontent.com/aws/aws-emulator-evaluation-suite/main/behavioral/stepfunctions/"
         "check_create_and_update_alias_qualifier_condition_needs_name_and_every_version.py")
PAGES = (PAGE, CHECK)
SOURCES = PAGES
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/stepfunctions-version-permissions.json"
# What --verify compares, the file's date aside.
FIELDS = ("keys", "required")

LINK_RE = re.compile(r"\[(?P<name>[A-Z][A-Za-z]+)\]\([^)]*\)")
PUBLISH_RE = re.compile(r"If you use the `(?P<member>[a-z][A-Za-z]*)` parameter of the (?P<operations>.+?) API actions "
                        r"to publish a new state machine version, you also need the `ALLOW` permission on the "
                        r"(?P<action>\[[A-Z][A-Za-z]+\]\([^)]*\)) API action\.")
KEY_RE = re.compile(r"You scope down the permissions using the optional context key named `(?P<key>states:[A-Za-z]+)` "
                    r"in an IAM policy's `Condition` statement\.")
QUALIFIER_RE = re.compile(r"A qualifier refers to a version number or an alias name\.")
EXAMPLE_RE = re.compile(r"The following example is a state machine ARN that uses an alias named `(?P<qualifier>[^`]+)` "
                        r"as the qualifier\.\s*```[a-z]*\n(?P<arn>arn:[^\n]+)\n```")
LISTED_RE = re.compile(r"The following list specifies the API actions on which you can scope down the permissions "
                       r"with the `(?P<name>[A-Za-z]+)` context key\.\n(?P<items>(?:\+ [^\n]+\n?)+)")
ITEM_RE = re.compile(r"^\+ \[(?P<name>[A-Z][A-Za-z]+)\]\([^)]*\)$")
PLACEHOLDER_RE = re.compile(r"\{\{+([^{}]*)\}\}+")
# The check's sentence: what a request writing an alias gives the key, the member holding its versions named.
WRITTEN_RE = re.compile(r"A (?P<key>states:[A-Za-z]+) condition authorizing "
                        r"(?P<operations>[A-Za-z]+(?:/ ?[A-Za-z]+)*) must list BOTH the alias name being written AND "
                        r"every version in its (?P<versions>[a-z][A-Za-z]+)")


def sentence(pattern: re.Pattern, text: str, where: str) -> re.Match:
    """The one place `text` says what `pattern` reads."""
    found = list(pattern.finditer(text))
    if len(found) != 1:
        raise ValueError(f"{where} says '{pattern.pattern}' {len(found)} times, not once: its wording changed")
    return found[0]


def required(page: str) -> list[dict]:
    """Each operation the `publish` sentence names, with the member it names and the action it needs."""
    found = sentence(PUBLISH_RE, page, PAGE)
    operations = LINK_RE.findall(found.group("operations"))
    if not operations or LINK_RE.sub("", found.group("operations")).strip() not in ("and", ""):
        raise ValueError(f"{PAGE} names the operations of its publish sentence as '{found.group('operations')}': its "
                         f"wording changed")
    action = "states:" + LINK_RE.match(found.group("action")).group("name")
    text = LINK_RE.sub(lambda link: link.group("name"), found.group(0))
    return [{"operation": operation, "paragraph": text,
             "permissions": [{"action": action, "member": found.group("member")}]} for operation in operations]


def qualifier_key(page: str) -> dict:
    """The key, what a qualifier is, the example ARN with the qualifier it names, and the operations listed for it."""
    key = sentence(KEY_RE, page, PAGE).group("key")
    meaning = sentence(QUALIFIER_RE, page, PAGE).group(0)
    example = sentence(EXAMPLE_RE, page, PAGE)
    arn = PLACEHOLDER_RE.sub(lambda match: match.group(1), example.group("arn")).strip()
    if not arn.endswith(":" + example.group("qualifier")):
        raise ValueError(f"{PAGE} gives the example ARN {arn}, which does not end in the qualifier "
                         f"{example.group('qualifier')} it names")
    listed = sentence(LISTED_RE, page, PAGE)
    if listed.group("name") != key.split(":", 1)[1]:
        raise ValueError(f"{PAGE} lists the actions of {listed.group('name')}, not of {key}")
    operations = []
    for item in listed.group("items").strip().splitlines():
        named = ITEM_RE.match(item.strip())
        if named is None:
            raise ValueError(f"{PAGE} lists '{item}' among the actions of {key}: its layout changed")
        operations.append(named.group("name"))
    return {"key": key, "qualifier": {"sentence": meaning, "example": arn,
                                      "exampleQualifier": example.group("qualifier")},
            "operations": operations}


def written(check: str) -> dict:
    """The check's sentence on what a request writing an alias gives the key, with the actions its policy grants."""
    tree = ast.parse(check)
    run = next((node for node in tree.body if isinstance(node, ast.FunctionDef) and node.name == "run"), None)
    granted = next((node.value for node in tree.body if isinstance(node, ast.Assign)
                    and any(isinstance(target, ast.Name) and target.id == "_ACTIONS" for target in node.targets)),
                   None)
    if run is None or not isinstance(granted, ast.List):
        raise ValueError(f"{CHECK} has no run function or no _ACTIONS list: its layout changed")
    said = re.sub(r"\s+", " ", ast.get_docstring(run) or "")
    found = sentence(WRITTEN_RE, said, CHECK)
    actions = [element.value for element in granted.elts if isinstance(element, ast.Constant)]
    operations = [operation.strip() for operation in found.group("operations").split("/")]
    if sorted(actions) != sorted(f"states:{operation}" for operation in operations):
        raise ValueError(f"{CHECK} grants {actions} for a sentence about {operations}")
    return {"key": found.group("key"), "operations": operations, "versionsIn": found.group("versions"),
            "sentence": found.group(0), "check": CHECK}


def build(fetch) -> dict:
    page = fetch(PAGE)
    key = qualifier_key(page)
    evidence = written(fetch(CHECK))
    if evidence["key"] != key["key"] or not set(evidence["operations"]) <= set(key["operations"]):
        raise ValueError(f"{CHECK} is about {evidence['key']} on {evidence['operations']}, which {PAGE} does not "
                         f"list")
    key["written"] = evidence
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The Step Functions developer guide's page on authorizing versions and aliases: the action the "
                    "publish parameter needs, and the qualifier key with the operations it lists; and the AWS "
                    "evaluation suite check recording which qualifiers a request writing an alias gives the key.",
        },
        "keys": [key],
        "required": required(page),
    }


def fetch_all(fetch=fetch_url) -> tuple[str, str]:
    """The developer guide's page and the evaluation suite's check, in the order `stale` takes them."""
    return fetch(PAGE), fetch(CHECK)


def stale(vendored: dict, page: str, check: str) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    pages = {PAGE: page, CHECK: check}
    return vendored_sources.stale(vendored, build(pages.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "the Step Functions developer guide and the AWS evaluation suite",
                                "iam-authorized-actions-sync request-condition-keys-sync",
                                lambda built: f"{len(built['keys'][0]['operations'])} qualified operations, "
                                              f"{len(built['required'])} publishing operations")


if __name__ == "__main__":
    sys.exit(main())
