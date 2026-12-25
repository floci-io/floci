#!/usr/bin/env python3
"""Vendor the templated targets of EventBridge Scheduler into tools/aws/sources/scheduler-templated-targets.json, a
source of regen_eventbridgev2_universal_targets.py.

The EventBridge Scheduler User Guide lists each templated target with the operation it calls:

    + **Amazon ECS** – [`RunTask`](https://docs.aws.amazon.com/AmazonECS/latest/APIReference/API_RunTask.html)

    https://docs.aws.amazon.com/scheduler/latest/UserGuide/managing-targets-templated.html

This script copies each target's service as the page writes it, its operations, and the link of each operation, in the
page's order. A target laid out in any other way is refused, so a reworded page fails rather than leaving a target
unread.

Run from anywhere in the repo:
    python3 tools/aws/fetch_scheduler_templated_targets.py           # rewrite the vendored file
    python3 tools/aws/fetch_scheduler_templated_targets.py --verify  # online: the file still says what the page does
"""
from __future__ import annotations

import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_eks_conditions import fetch_url

PAGE = "https://docs.aws.amazon.com/scheduler/latest/UserGuide/managing-targets-templated.md"
DEAD_LETTER_PAGE = "https://docs.aws.amazon.com/scheduler/latest/UserGuide/configuring-schedule-dlq.md"
SOURCES = (PAGE, DEAD_LETTER_PAGE)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/scheduler-templated-targets.json"
# What --verify compares, the file's date aside.
FIELDS = ("targets", "deadLetter")

TARGET_START_RE = re.compile(r"^\+ \*\*", re.M)
OPERATION = r"\[`?(?P<{0}>[A-Za-z0-9]+)`?\]\((?P<{1}>https://[^)\s]+)\)"
TARGET_RE = re.compile(r"^\+ \*\*(?P<service>[^*\n]+)\*\* \u2013 (?P<operations>" + OPERATION.format("a", "b")
                       + r"(?: or " + OPERATION.format("c", "d") + r")*)$", re.M)
OPERATION_RE = re.compile(OPERATION.format("name", "link"))
PARAMETERS_START_RE = re.compile(r"^\s+\+ Parameters\b", re.M)
PARAMETER = r"\[`(?P<{0}>[A-Za-z0-9]+)`\]\(https://[^)\s]+\)"
PARAMETERS_RE = re.compile(r"^\s+\+ Parameters: (?P<members>" + PARAMETER.format("a") + r"(?: or "
                           + PARAMETER.format("b") + r")*)$", re.M)
PARAMETER_RE = re.compile(PARAMETER.format("name"))
DEAD_LETTER_RE = re.compile(r"To let EventBridge Scheduler to deliver dead-letter events to (?P<service>[^,.:]+), your"
                            r"\s+schedule\s+execution\s+role\s+needs\s+the\s+following\s+permission\s+policy")
POLICY_RE = re.compile(r"```json\n(?P<policy>.*?)\n```", re.S)
ACTION_RE = re.compile(r"^[a-z0-9]+:[A-Z][A-Za-z0-9]+$")


def targets(page: str) -> list[dict]:
    """Each templated target the page lists, in its order, with the parameters members listed under it."""
    found = []
    for line in page.splitlines():
        if PARAMETERS_START_RE.match(line):
            members = PARAMETERS_RE.fullmatch(line)
            if members is None or not found or found[-1]["parameters"]:
                raise ValueError(f"{PAGE} lists parameters in a layout it did not use: {line!r}: its layout changed")
            found[-1]["parameters"] = [each.group("name") for each in PARAMETER_RE.finditer(members.group("members"))]
            continue
        if not TARGET_START_RE.match(line):
            continue
        target = TARGET_RE.fullmatch(line)
        if target is None:
            raise ValueError(f"{PAGE} lists a target in a layout it did not use: {line!r}: its layout changed")
        operations = [(each.group("name"), each.group("link"))
                      for each in OPERATION_RE.finditer(target.group("operations"))]
        found.append({"service": target.group("service"),
                      "operations": [name for name, _ in operations],
                      "references": [link for _, link in operations],
                      "parameters": []})
    if not found:
        raise ValueError(f"{PAGE} lists no templated target: its layout changed")
    for target in found:
        if target["parameters"] and len(target["parameters"]) != len(target["operations"]):
            raise ValueError(f"{PAGE} lists {len(target['parameters'])} parameters for the {len(target['operations'])} "
                             f"operations of {target['service']}: its layout changed")
    return found


def dead_letter(page: str) -> dict:
    """The sentence introducing the dead-letter queue's execution role policy, and the actions that policy allows."""
    sentence = DEAD_LETTER_RE.search(page)
    if sentence is None:
        raise ValueError(f"{DEAD_LETTER_PAGE} no longer introduces the execution role policy for a dead-letter queue: "
                         f"its wording changed")
    quote = " ".join(sentence.group(0).split())
    block = POLICY_RE.search(page, sentence.end())
    if block is None:
        raise ValueError(f"{DEAD_LETTER_PAGE} gives no JSON policy after '{quote}': its layout changed")
    try:
        policy = json.loads(block.group("policy"))
    except json.JSONDecodeError as e:
        raise ValueError(f"{DEAD_LETTER_PAGE} gives a policy that is not JSON after '{quote}': {e}") from e
    statements = policy.get("Statement") if isinstance(policy, dict) else None
    actions = set()
    for statement in statements if isinstance(statements, list) else [statements]:
        if not isinstance(statement, dict) or statement.get("Effect") != "Allow":
            continue
        listed = statement.get("Action")
        for action in listed if isinstance(listed, list) else [listed]:
            if not isinstance(action, str) or not ACTION_RE.match(action):
                raise ValueError(f"{DEAD_LETTER_PAGE} allows '{action}', not an action: its policy changed")
            actions.add(action)
    if not actions:
        raise ValueError(f"{DEAD_LETTER_PAGE} gives a policy allowing no action: its policy changed")
    return {"quote": quote, "service": sentence.group("service"), "actions": sorted(actions)}


def build(fetch) -> dict:
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each templated target of EventBridge Scheduler, its operations, their links and the parameters "
                    "members listed under it, as the page writes them; and the sentence introducing the execution "
                    "role policy of a dead-letter queue, with the actions that policy allows.",
        },
        "targets": targets(fetch(PAGE)),
        "deadLetter": dead_letter(fetch(DEAD_LETTER_PAGE)),
    }


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "the EventBridge Scheduler User Guide", "aws-data-sync-botocore",
                                lambda built: f"{len(built['targets'])} targets, "
                                              f"{len(built['deadLetter']['actions'])} dead-letter action(s)")


if __name__ == "__main__":
    sys.exit(main())
