#!/usr/bin/env python3
"""Vendor what Amazon SNS says a topic policy grants, and the actions one may name that the AWS Service Reference does
not list, into tools/aws/sources/sns-topic-policy-actions.json, a source of the request resources IAM reads.

The Amazon SNS Developer Guide's "Amazon SNS API permissions: Actions and resources reference" lists the actions a
topic policy grants:

    Amazon SNS supports the actions shown in the following table.

    | sns:AddPermission | Grants permission to add permissions to the topic policy. |
    ...

    https://docs.aws.amazon.com/sns/latest/dg/sns-access-policy-language-api-permissions-reference.html

and its "Grant AWS account access to a topic" says what such a grant gives another account, after the statement
AddPermission adds to the policy of the topic arn:aws:sns:us-east-2:444455556666:MyTopic:

    After this statement is added, the AWS account 1111-2222-3333 will have permission to publish messages to the topic.

    https://docs.aws.amazon.com/sns/latest/dg/sns-access-policy-use-cases.html

AWS's emulator of SNS gives the actions a policy statement of SNS may name as the operations of its model and the
actions it defines beyond them, each with what was recorded of it on AWS:

    /// The action a policy statement of this service may name, which names no API operation
    /// of it at all: [...] Recorded evidence: a topic access
    /// policy whose statement allows `SNS:Subscribe`, `SNS:Receive` and
    /// `SNS:GetTopicAttributes` is accepted and takes effect on the topic's authorization
    /// decisions.
    pub const RECEIVE_ACTION: &str = "Receive";

    pub const ACTION_NAMES: &[&str] = &[ "AddPermission", ..., RECEIVE_ACTION, ... ];

    https://github.com/aws/aws-emulator/tree/main/services/service-com-amazonaws-sns-amazonsimplenotificationservice
    (CC0-1.0)

This script copies the sentence introducing the guide's table, the namespace of its actions and each action it lists,
and the guide's sentence on the grant; and each action of the emulator's `ACTION_NAMES` that is no operation of
botocore's SNS model, with the sentence giving what was recorded of it, which has to name the action. A page without
its section or sentence, a table naming actions of more than one namespace or none, and an action of the emulator's
beyond the model's operations given by no constant of its own, or by one whose documentation records nothing of it,
are refused, so a reworded source fails rather than leaving an action out. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_sns_topic_policy_actions.py           # rewrite the vendored file from the sources
    python3 tools/aws/fetch_sns_topic_policy_actions.py --verify  # online: the file still says what they do
"""
from __future__ import annotations

import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_eks_conditions import fetch_url
from fetch_ses_sending_conditions import NAMES_CONSTANT_RE, STRING_CONSTANT_RE, constants, masked
from regen_partitions import resolve_botocore_data
from request_shapes import load_model

GUIDE = "https://docs.aws.amazon.com/sns/latest/dg/"
PERMISSIONS = GUIDE + "sns-access-policy-language-api-permissions-reference.md"
USE_CASES = GUIDE + "sns-access-policy-use-cases.md"
REPOSITORY = "https://github.com/aws/aws-emulator"
CRATE = "services/service-com-amazonaws-sns-amazonsimplenotificationservice"
STATE = f"https://raw.githubusercontent.com/aws/aws-emulator/main/{CRATE}/src/state.rs"
SOURCES = (PERMISSIONS, USE_CASES, STATE)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/sns-topic-policy-actions.json"
MODEL = Path("sns/2010-03-31")
# What --verify compares, the file's date aside.
FIELDS = ("namespace", "quote", "actions", "grants", "policyOnly")
# The emulator's constant listing the actions a policy statement of SNS may name.
ACTION_NAMES = "ACTION_NAMES"

TABLE_SECTION_RE = re.compile(r"^## Valid Amazon SNS policy actions\n(?P<section>.*?)(?=^## |\Z)", re.S | re.M)
TABLE_SENTENCE_RE = re.compile(r"^Amazon SNS supports the actions shown in the following table\.$", re.M)
ROW_RE = re.compile(r"^\|(?P<cells>.*)\|\s*$", re.M)
ACTION_RE = re.compile(r"(?P<namespace>[a-z0-9-]+):(?P<name>[A-Za-z]+)")
GRANT_SECTION_RE = re.compile(r"^## Grant AWS account access to a topic\n(?P<section>.*?)(?=^## |\Z)", re.S | re.M)
GRANTS_RE = re.compile(r"After this statement is added, the AWS account [0-9-]+ will have permission to [^.\n]*\.")
# An entry of a names constant: a string literal, or the name of a string constant.
ENTRY_RE = re.compile(r'\s*(?:"(?P<literal>[^"\\]*)"|(?P<constant>[A-Z_]+))\s*')
EVIDENCE_RE = re.compile(r"Recorded evidence: [^.]*\.")


def table(page: str) -> dict:
    """The sentence introducing the guide's table of actions, the namespace of its actions, and each action it lists."""
    section = TABLE_SECTION_RE.search(page)
    if section is None:
        raise ValueError(f"{PERMISSIONS} has no section \"Valid Amazon SNS policy actions\": its layout changed")
    sentence = TABLE_SENTENCE_RE.search(section["section"])
    if sentence is None:
        raise ValueError(f"{PERMISSIONS} no longer says which actions Amazon SNS supports: its wording changed")
    namespaces, actions = set(), set()
    for row in ROW_RE.findall(section["section"], sentence.end()):
        first = row.split("|")[0].strip()
        if first in ("Action", "") or set(first) <= {"-", " "}:
            continue
        action = ACTION_RE.fullmatch(first)
        if action is None:
            raise ValueError(f"{PERMISSIONS} lists '{first}', which is no action: its layout changed")
        namespaces.add(action["namespace"])
        actions.add(action["name"])
    if len(namespaces) != 1:
        raise ValueError(f"{PERMISSIONS} lists actions of {sorted(namespaces)}, not of one namespace: its table "
                         "changed")
    return {"namespace": namespaces.pop(), "quote": sentence.group(0), "actions": sorted(actions)}


def grants(page: str) -> str:
    """The guide's sentence on what a grant AddPermission adds gives another account."""
    section = GRANT_SECTION_RE.search(page)
    if section is None:
        raise ValueError(f"{USE_CASES} has no section \"Grant AWS account access to a topic\": its layout changed")
    sentence = GRANTS_RE.search(" ".join(section["section"].split()))
    if sentence is None:
        raise ValueError(f"{USE_CASES} no longer says what a grant gives another account: its wording changed")
    return sentence.group(0)


def documentation(source: str, constant: str) -> str:
    """The documentation comment of the string constant `constant` of `source`, its lines joined."""
    code = masked(source)
    found = [match for match in STRING_CONSTANT_RE.finditer(source)
             if match["name"] == constant and code[match.start():match.start() + 5] == "const"]
    if len(found) != 1:
        raise ValueError(f"{STATE} defines {constant} {len(found)} times, not once: its layout changed")
    lines = []
    for line in reversed(source[:source.rfind("\n", 0, found[0].start()) + 1].splitlines()):
        if not line.strip().startswith("///"):
            break
        lines.append(line.strip()[3:].strip())
    return " ".join(reversed(lines))


def policy_only(source: str, operations: set[str], namespace: str) -> list[dict]:
    """Each action of the emulator's `ACTION_NAMES` that is no operation of the model, with what it records of it."""
    listed = constants(source, NAMES_CONSTANT_RE).get(ACTION_NAMES)
    if listed is None:
        raise ValueError(f"{STATE} has no constant {ACTION_NAMES}: its layout changed")
    entries = [entry for entry in listed.split(",") if entry.strip()]
    if not entries:
        raise ValueError(f"{STATE} lists nothing in {ACTION_NAMES}: its layout changed")
    named = constants(source, STRING_CONSTANT_RE)
    found = []
    for entry in entries:
        given = ENTRY_RE.fullmatch(entry)
        if given is None:
            raise ValueError(f"{STATE} lists '{entry.strip()}' in {ACTION_NAMES}, neither a string nor a constant: "
                             "its layout changed")
        action = given["literal"] if given["literal"] is not None else named.get(given["constant"])
        if action is None:
            raise ValueError(f"{STATE} lists {given['constant']} in {ACTION_NAMES}, which it does not define as a "
                             "string: its layout changed")
        if action in operations:
            continue
        if given["constant"] is None:
            raise ValueError(f"{STATE} lists {action} in {ACTION_NAMES}, no operation of the model, by no constant "
                             "of its own: it records nothing of it")
        evidence = EVIDENCE_RE.search(documentation(source, given["constant"]))
        if evidence is None or f"{namespace.upper()}:{action}" not in evidence.group(0):
            raise ValueError(f"{STATE} lists {action} in {ACTION_NAMES}, no operation of the model, and records "
                             f"nothing of {namespace.upper()}:{action} in {given['constant']}'s documentation")
        found.append({"action": action, "evidence": evidence.group(0)})
    return sorted(found, key=lambda each: each["action"])


def build(fetch, model: dict | None = None, provenance: str | None = None) -> dict:
    if model is None:
        data, provenance = resolve_botocore_data(None)
        model = load_model(data, MODEL)
    listed = table(fetch(PERMISSIONS))
    return {
        "_source": {
            "pages": [PERMISSIONS, USE_CASES],
            "repository": f"{REPOSITORY}/tree/main/{CRATE}",
            "files": [STATE],
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "botocore": provenance,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "license": "CC0-1.0 (the emulator)",
            "note": "What the Amazon SNS Developer Guide says a topic policy grants: the sentence introducing its "
                    "table of actions, the namespace of its actions and each action it lists, and the sentence saying "
                    "what a grant gives another account; and each action AWS's emulator of SNS says a policy "
                    "statement may name that is no operation of botocore's SNS model, with the sentence of its "
                    "documentation giving what was recorded of it on AWS.",
        },
        **listed,
        "grants": grants(fetch(USE_CASES)),
        "policyOnly": policy_only(fetch(STATE), set(model["operations"]), listed["namespace"]),
    }


def fetch_all(fetch=fetch_url) -> dict[str, str]:
    """Each of the sources, by URL."""
    return {url: fetch(url) for url in SOURCES}


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    """Whether the sources now give something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(pages.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "the Amazon SNS Developer Guide and AWS's emulator of SNS",
                                "iam-request-resources-sync",
                                lambda built: f"{len(built['actions'])} actions, "
                                              f"{len(built['policyOnly'])} policy-only")


if __name__ == "__main__":
    sys.exit(main())
