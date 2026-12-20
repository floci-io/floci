#!/usr/bin/env python3
"""Vendor the AWS KMS permissions the Step Functions developer guide says an API's caller and an execution's role need
into tools/aws/sources/stepfunctions-kms-permissions.json, a source of the IAM tables.

"When an IAM role or user calls the Step Functions API, the Step Functions service calls AWS KMS on behalf of the API
caller", and neither the Service Reference nor botocore says which calls those are. The guide's page on data at rest
encryption does, in one table for the APIs using a state machine's key and one for those using an activity's:

    APIs using State Machine's AWS KMS key    Required by Caller
    CreateStateMachine                        kms:DescribeKey, kms:GenerateDataKey
    StartExecution                            --

    https://docs.aws.amazon.com/step-functions/latest/dg/encryption-at-rest.html

This script copies both tables whole, a row needing nothing included, each row's actions in the order it gives them,
with the guide's sentences on the two things that decide a check beside them, each with what it names: the option an API
leaves the permissions out with ("some API actions have an option (METADATA_ONLY) to return only metadata, removing the
requirement for AWS KMS permissions"), and the encryption context Step Functions sends ("the key is
aws:states:stateMachineArn for State Machines or aws:states:activityArn for Activities, and the value is the resource
Amazon Resource Name (ARN)").

"When an execution role calls AWS KMS directly, you must grant AWS KMS permissions on the execution role", which the
page gives in prose, for each kind of workflow and for an activity's task: "To successfully start an execution for
Standard workflows and Asynchronous Express workflows with customer managed keys, your execution role requires
kms:Decrypt and kms:GenerateDataKey permissions." Each sentence is copied with the kinds and the actions it names.

A table, a cell or a sentence in any other form is refused, so a reworded page fails rather than dropping a check.
Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_stepfunctions_kms_permissions.py           # rewrite the vendored file
    python3 tools/aws/fetch_stepfunctions_kms_permissions.py --verify  # online: the file still says what the page does
"""
from __future__ import annotations

import argparse
import html
import json
import re
import sys
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

PAGE = "https://docs.aws.amazon.com/step-functions/latest/dg/encryption-at-rest.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/stepfunctions-kms-permissions.json"

TABLE_RE = re.compile(r"<table\b.*?</table>", re.S)
ROW_RE = re.compile(r"<tr\b.*?</tr>", re.S)
CELL_RE = re.compile(r"<t[dh]\b[^>]*>(.*?)</t[dh]>", re.S)
# The head of a table of APIs, naming whose key they use ("APIs using State Machine's AWS KMS key").
HEADING_RE = re.compile(r"APIs using (?P<resource>[A-Z][A-Za-z ]*)'s AWS KMS key")
CALLER_HEADING = "Required by Caller"
OPERATION_RE = re.compile(r"[A-Z][A-Za-z]+")
ACTIONS_RE = re.compile(r"kms:[A-Za-z]+(?:, kms:[A-Za-z]+)*")
# A row whose API's caller needs no permission.
NO_ACTIONS = "--"
# The option some APIs leave the permissions out with, and the encryption context's keys and value.
OPTION_RE = re.compile(r"some API actions have an option \((?P<option>[A-Z_]+)\) to return only metadata, removing the "
                       r"requirement for AWS KMS permissions\.$")
CONTEXT_RE = re.compile(r"^Step Functions provides an (?P<named>[a-z]+(?: [a-z]+)*) in AWS KMS cryptographic "
                        r"operations, where the key is (?P<keys>.+), and the value is the (?P<value>[a-z]+) Amazon "
                        r"Resource Name \(ARN\)\.$")
CONTEXT_KEY_RE = re.compile(r"(?P<key>aws:states:[A-Za-z]+) for (?P<resources>[A-Z][A-Za-z]*(?: [A-Z][A-Za-z]*)*)")
# The execution role's permissions: to start each kind of workflow, and on the key of an activity its task runs.
ROLE_ACTIONS = r"(?P<actions>kms:[A-Za-z]+(?: and kms:[A-Za-z]+)*)"
KIND = r"[A-Z][a-z]+(?: [A-Z][a-z]+)*"
ROLE_START_RE = re.compile(rf"^To successfully start an execution for (?P<kinds>{KIND} workflows"
                           rf"(?: and {KIND} workflows)*) with customer managed keys, your execution role requires "
                           rf"{ROLE_ACTIONS} permissions\.$")
ROLE_SYNC_RE = re.compile(rf"^The execution role for (?P<kinds>{KIND}) execution requires {ROLE_ACTIONS}\.$")
ROLE_ACTIVITY_RE = re.compile(rf"^When customer managed key encryption is enabled on an (?P<kinds>{KIND}), the state "
                              rf"machine execution role will require {ROLE_ACTIONS} permission for the activity key\.$")
SENTENCE_RE = re.compile(r"(?<=\.)\s+(?=[A-Z])")


def text(fragment: str) -> str:
    """A fragment of the page as text, its tags dropped and its spaces, non-breaking ones too, collapsed."""
    return re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", "", fragment))).strip()


def body(page: str) -> str:
    """The page's own content, its navigation and scripts left out."""
    match = re.search(r'<div id="main-col-body">(?P<body>.*?)(?:<div class="prev-next"|$)', page, re.S)
    return re.sub(r"<(script|style)\b.*?</\1>", "", match.group("body") if match else page, flags=re.S)


def tables(page: str) -> list[dict]:
    """Each table of APIs using a resource's key: its head, the resource it names, and each API's actions in the order
    its row gives them, none for a row needing none."""
    found = []
    for table in TABLE_RE.findall(body(page)):
        rows = [[text(cell) for cell in CELL_RE.findall(row)] for row in ROW_RE.findall(table)]
        heading = HEADING_RE.fullmatch(rows[0][0]) if rows and rows[0] else None
        if heading is None:
            continue
        if rows[0][1:] != [CALLER_HEADING]:
            raise ValueError(f"the table '{rows[0][0]}' is headed {rows[0][1:]}, not '{CALLER_HEADING}': its layout "
                             f"changed")
        operations: dict[str, list[str]] = {}
        for row in rows[1:]:
            if len(row) != 2 or not OPERATION_RE.fullmatch(row[0]) or row[0] in operations \
                    or row[1] != NO_ACTIONS and not ACTIONS_RE.fullmatch(row[1]):
                raise ValueError(f"the table '{rows[0][0]}' gives a row {row}, which is not one API and the KMS "
                                 f"actions its caller needs: its layout changed")
            operations[row[0]] = [] if row[1] == NO_ACTIONS else row[1].split(", ")
        found.append({"heading": rows[0][0], "resource": heading.group("resource"), "operations": operations})
    if not found or not any(any(table["operations"].values()) for table in found):
        raise ValueError(f"{PAGE} gives no table of the APIs whose caller needs AWS KMS permissions: its layout "
                         f"changed")
    return found


def sentences(page: str) -> list[str]:
    """Each sentence of the page's paragraphs."""
    return [sentence for paragraph in re.findall(r"<p\b[^>]*>(.*?)</p>", body(page), re.S)
            for sentence in SENTENCE_RE.split(text(paragraph))]


def one(page: str, pattern: re.Pattern, what: str) -> tuple[re.Match, str]:
    """The one sentence of the page saying `what`, with what it names."""
    found = [(match, sentence) for sentence in sentences(page) for match in [pattern.search(sentence)] if match]
    if len(found) != 1:
        raise ValueError(f"{PAGE} gives {len(found)} sentences on {what}, not one: its wording changed")
    return found[0]


def context(page: str) -> dict:
    """The encryption context Step Functions sends: what the guide calls it, the key of its pair for each kind of
    resource, and whose ARN that pair holds."""
    match, sentence = one(page, CONTEXT_RE, "the encryption context Step Functions sends")
    keys = [CONTEXT_KEY_RE.fullmatch(part) for part in match.group("keys").split(" or ")]
    if not all(keys):
        raise ValueError(f"{PAGE} gives the encryption context's keys as '{match.group('keys')}': its wording changed")
    return {"named": match.group("named"), "keys": {key.group("resources"): key.group("key") for key in keys},
            "arn": match.group("value"), "sentence": sentence}


def execution_role(page: str) -> list[dict]:
    """What the guide says an execution's role needs: for each sentence the kinds of workflow or task it is on, the
    resource whose key they use, named as the tables name it, and the actions in the order it gives them."""
    found = []
    for pattern, resource, what in (
            (ROLE_START_RE, "State Machine", "what an execution role needs to start an execution"),
            (ROLE_SYNC_RE, "State Machine", "what a synchronous execution's role needs"),
            (ROLE_ACTIVITY_RE, "Activity", "what an execution role needs on an activity's key")):
        match, sentence = one(page, pattern, what)
        found.append({"kinds": [kind.removesuffix(" workflows") for kind in match.group("kinds").split(" and ")],
                      "resource": resource, "actions": match.group("actions").split(" and "), "sentence": sentence})
    return found


def check_tables(found: list[dict], keys: dict[str, str]) -> None:
    """Refuse the page unless each resource it gives an encryption context key has one table, and each table a key, the
    key naming the resource as its ARN (`aws:states:stateMachineArn` for the State Machine table): a table whose head
    was reworded would otherwise be left out, and its checks with it."""
    given = sorted(words[0].lower() + "".join(words[1:]) + "Arn"
                   for words in (table["resource"].split() for table in found))
    named = sorted(key.rsplit(":", 1)[1] for key in keys.values())
    if given != named:
        raise ValueError(f"{PAGE} gives tables for {given} and encryption context keys for {named}, not one table for "
                         f"each: its layout changed")


def build(page: str) -> dict:
    option, sentence = one(page, OPTION_RE, "the option leaving the AWS KMS permissions out")
    found, sent = tables(page), context(page)
    check_tables(found, sent["keys"])
    return {
        "_source": {
            "page": PAGE,
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The page's tables of the AWS KMS permissions the caller of each Step Functions API needs, copied "
                    "whole, an API needing none with no action, and its sentences on the option leaving them out, on "
                    "the encryption context Step Functions sends AWS KMS and on the permissions an execution's role "
                    "needs, as they stand, with what each names.",
        },
        "tables": found,
        "option": {"option": option.group("option"), "sentence": sentence},
        "context": sent,
        "executionRole": execution_role(page),
    }


def fetch_url(url: str) -> str:
    request = urllib.request.Request(url, headers={"User-Agent": "floci-tools"})
    with urllib.request.urlopen(request, timeout=60) as response:
        return response.read().decode("utf-8")


def stale(vendored: dict, page: str) -> bool:
    """Whether the page now gives something other than the vendored file, its date aside."""
    built = build(page)
    return any(vendored.get(key) != built[key] for key in built if key != "_source")


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the page")
    args = parser.parse_args(argv)
    try:
        page = fetch(PAGE)
    except OSError as e:
        print(f"error: could not read {PAGE} ({e})", file=sys.stderr)
        return 2
    if args.verify:
        if stale(json.loads(OUTPUT.read_text(encoding="utf-8")), page):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what {PAGE} does: run "
                  f"tools/aws/fetch_stepfunctions_kms_permissions.py and then make iam-authorized-actions-sync",
                  file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches {PAGE}")
        return 0
    built = build(page)
    OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({sum(len(table['operations']) for table in built['tables'])} APIs)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
