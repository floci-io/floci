#!/usr/bin/env python3
"""Vendor what the Amazon Kinesis Data Streams developer guide says the callers of an encrypted stream need on its AWS
KMS key into tools/aws/sources/kinesis-kms-permissions.json, a source of the IAM tables.

Kinesis calls AWS KMS on its caller's behalf for a stream encrypted under a key of the account, and neither the Service
Reference nor botocore says for which action. The guide does:

    Your Kinesis stream producers must have the kms:GenerateDataKey permission.
    Your Kinesis stream consumers must have the kms:Decrypt permission.
    Kinesis Data Streams uses the stream ARN as the encryption context in all AWS KMS calls.
    The use of the default service key for encryption does not require application of custom IAM permissions.

    https://docs.aws.amazon.com/streams/latest/dev/permissions-user-key-KMS.html

This script copies, each with the sentence or the table row saying it:

- what producers and what consumers need, with the Kinesis actions of the example policy under the sentence;
- the actions of each kind of stream consumer the guide's table of consumption paths gives (`SubscribeToShard`, an
  enhanced fan-out consumer's);
- the operations a queue's consumer needs the permission for;
- the encryption context's key and the resource type whose ARN its value is;
- that the default key needs no permission, and the kinds of key the guide names.

A page in any other form is refused, so a reworded page fails rather than dropping a check. Nothing in the output is
written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_kinesis_kms_permissions.py           # rewrite the vendored file
    python3 tools/aws/fetch_kinesis_kms_permissions.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

from fetch_aps_kms_permissions import blocks, one, section
from fetch_eks_conditions import fetch_url
from regen_aps_prometheus_apis import inline_text

GUIDE = "https://docs.aws.amazon.com/streams/latest/dev/"
KEY_PAGE = GUIDE + "permissions-user-key-KMS.html"
ENCRYPTION_PAGE = GUIDE + "what-is-sse.html"
ACCESS_PAGE = GUIDE + "controlling-access.html"
PAGES = (KEY_PAGE, ENCRYPTION_PAGE, ACCESS_PAGE)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/kinesis-kms-permissions.json"

# The sections this script reads, by the id of their headings.
CONTEXT_SECTION = "sse-kms-encryption-context"
CALLER_SECTIONS = ("example-producer-permissions", "example-consumer-permissions")
PATHS_SECTION = "kinesis-using-iam-consumption-paths"

CALLER_RE = re.compile(r"^Your Kinesis stream (?P<callers>producers|consumers) must have the "
                       r"(?P<action>kms:[A-Z][A-Za-z]+) permission\.$")
DEFAULT_KEY_RE = re.compile(r"^The use of the default service key for encryption does not require application of "
                            r"custom IAM permissions\.$")
CONTEXT_RE = re.compile(r"^Kinesis Data Streams uses the (?P<of>[a-z]+) ARN as the encryption context in all AWS KMS "
                        r"calls\.$")
CONTEXT_PAIR_RE = re.compile(r'"encryptionContext":\s*\{\s*"(?P<key>aws:kinesis:[A-Za-z]+)":\s*"arn:aws:kinesis:'
                             r'[^"]*"\s*\}')
KEY_KINDS_RE = re.compile(r"\bwith (?P<default>[A-Z]+) managed KMS key and want to share access via a resource policy, "
                          r"you must switch to using (?P<own>[a-z]+)-managed key\b")
QUEUE_RE = re.compile(r"\ba queue consumer that calls (?P<operations>[A-Z][A-Za-z]+(?: or [A-Z][A-Za-z]+)*) on an "
                      r"encrypted stream needs (?P<action>kms:[A-Z][A-Za-z]+) permission on the stream's AWS KMS "
                      r"key\.$")
PATH_COLUMNS = ["Consumption path", "Actions to grant"]
STREAM_CONSUMERS_RE = re.compile(r"\bstream consumers$")
ACTION_RE = re.compile(r"kinesis:[A-Z][A-Za-z]+")


def callers(page: str) -> list[dict]:
    """What the producers and the consumers of an encrypted stream need, each with the Kinesis actions the example
    policy under its sentence allows beside it."""
    found = []
    for anchor in CALLER_SECTIONS:
        part = section(page, anchor, KEY_PAGE)
        match, sentence = one(part, CALLER_RE, f"what the callers of {anchor} need", KEY_PAGE)
        policies = [json.loads(block) for block in blocks(part)]
        allowed = [statement["Action"] for policy in policies for statement in policy["Statement"]
                   if statement["Effect"] == "Allow"]
        own = [action for actions in allowed for action in actions if ACTION_RE.fullmatch(action)]
        if len(policies) != 1 or [match.group("action")] not in allowed or not own:
            raise ValueError(f"{KEY_PAGE} gives {anchor} no one policy allowing {match.group('action')} beside "
                             f"Kinesis actions: its layout changed")
        found.append({"callers": match.group("callers"), "action": match.group("action"), "actions": own,
                      "sentence": sentence})
    if len({each["callers"] for each in found}) != len(found):
        raise ValueError(f"{KEY_PAGE} gives one kind of caller twice: its wording changed")
    return found


def consumption_paths(page: str) -> list[dict]:
    """The actions the guide's table gives each kind of stream consumer, by the name its row gives it."""
    rows = [[inline_text(cell) for cell in re.findall(r"<t[hd]\b[^>]*>(.*?)</t[hd]>", row, re.S)]
            for row in re.findall(r"<tr\b[^>]*>(.*?)</tr>", section(page, PATHS_SECTION, ACCESS_PAGE), re.S)]
    if not rows or rows[0][:2] != PATH_COLUMNS:
        raise ValueError(f"{ACCESS_PAGE} gives no table of {PATH_COLUMNS}: its layout changed")
    found = [{"path": row[0], "actions": ACTION_RE.findall(row[1])} for row in rows[1:]
             if STREAM_CONSUMERS_RE.search(row[0])]
    if not found or any(not each["actions"] for each in found):
        raise ValueError(f"{ACCESS_PAGE} gives no kind of stream consumer, or one without actions: its wording "
                         f"changed")
    return found


def context(page: str) -> dict:
    """The encryption context's key, and the resource type whose ARN is its value."""
    part = section(page, CONTEXT_SECTION, KEY_PAGE)
    match, sentence = one(part, CONTEXT_RE, "the encryption context", KEY_PAGE)
    pairs = [pair for block in blocks(part) for pair in CONTEXT_PAIR_RE.finditer(block)]
    if len(pairs) != 1:
        raise ValueError(f"{KEY_PAGE} gives {len(pairs)} examples of the encryption context, not one of one pair: its "
                         f"layout changed")
    return {"key": pairs[0].group("key"), "arnOf": match.group("of"), "sentence": sentence}


def build(pages: dict[str, str]) -> dict:
    """The vendored document, from the pages by their URL."""
    encryption = pages[ENCRYPTION_PAGE]
    kinds, kinds_sentence = one(encryption, KEY_KINDS_RE, "the kinds of key", ENCRYPTION_PAGE)
    queue, queue_sentence = one(encryption, QUEUE_RE, "what a queue's consumer needs", ENCRYPTION_PAGE)
    _, default_sentence = one(pages[KEY_PAGE], DEFAULT_KEY_RE, "the default key", KEY_PAGE)
    return {
        "_source": {
            "generator": "tools/aws/fetch_kinesis_kms_permissions.py",
            "pages": list(PAGES),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
        },
        "callers": callers(pages[KEY_PAGE]),
        "consumptionPaths": consumption_paths(pages[ACCESS_PAGE]),
        "queueConsumers": {"operations": queue.group("operations").split(" or "), "action": queue.group("action"),
                           "sentence": queue_sentence},
        "context": context(pages[KEY_PAGE]),
        "keys": {"default": kinds.group("default"), "own": kinds.group("own"),
                 "sentences": [default_sentence, kinds_sentence]},
    }


def fetch_all(fetch=fetch_url) -> dict[str, str]:
    """Each page this script reads, by its URL."""
    return {url: fetch(url) for url in PAGES}


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    built = build(pages)
    return any(vendored.get(key) != built[key] for key in built if key != "_source")


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the pages")
    args = parser.parse_args(argv)
    try:
        pages = fetch_all(fetch)
    except OSError as e:
        print(f"error: could not read the Kinesis Data Streams developer guide ({e})", file=sys.stderr)
        return 2
    name = OUTPUT.relative_to(REPO_ROOT)
    if args.verify:
        if stale(json.loads(OUTPUT.read_text(encoding="utf-8")), pages):
            print(f"error: {name} no longer says what the Kinesis Data Streams developer guide does: run "
                  f"tools/aws/fetch_kinesis_kms_permissions.py and then make iam-authorized-actions-sync",
                  file=sys.stderr)
            return 1
        print(f"{name} matches the Kinesis Data Streams developer guide")
        return 0
    built = build(pages)
    OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {name} ({len(built['callers'])} kinds of caller)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
