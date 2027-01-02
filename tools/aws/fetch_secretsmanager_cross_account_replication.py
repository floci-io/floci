#!/usr/bin/env python3
"""Vendor what the AWS Secrets Manager user guide says cross-account replication needs into
tools/aws/sources/secretsmanager-cross-account-replication.json, a source of the IAM tables.

The Service Reference lists the actions of the operations of cross-account replication, and gives neither the secret
each is needed on, a request naming both the primary secret and its replica, nor the resource policy Secrets Manager
attaches to the replica. The guide's page of permissions gives the first, each account owner's step by step:

    To associate a replica, the primary-account owner needs secretsmanager:AssociateCrossAccountReplica and
    secretsmanager:GetSecretValue on the primary secret, secretsmanager:AcceptCrossAccountReplication on the replica
    secret, kms:Decrypt on the primary secret's KMS key, and kms:Encrypt on the replica secret's KMS key.

    https://docs.aws.amazon.com/secretsmanager/latest/userguide/auth-and-access_cross-account-replication.md

with the encryption context both uses of a key are scoped by. The page on creating the replica gives the policy and its
name, and the page on stopping replication the condition key naming that policy. This script copies each sentence with
what it names, and the policy as it stands. A sentence in any other form is refused, so a reworded page fails rather
than dropping a check. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_secretsmanager_cross_account_replication.py           # rewrite the vendored file
    python3 tools/aws/fetch_secretsmanager_cross_account_replication.py --verify  # online: the file still says it
"""
from __future__ import annotations

import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_eks_conditions import fetch_url

GUIDE = "https://docs.aws.amazon.com/secretsmanager/latest/userguide/"
PERMISSIONS_PAGE = GUIDE + "auth-and-access_cross-account-replication.md"
CREATE_PAGE = GUIDE + "cross-account-replicate-create.md"
STOP_PAGE = GUIDE + "cross-account-replicate-remove.md"
SOURCES = (PERMISSIONS_PAGE, CREATE_PAGE, STOP_PAGE)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/secretsmanager-cross-account-replication.json"
# What --verify compares, the file's date aside.
FIELDS = ("steps", "context", "managedPolicy", "policyName")

LINK_RE = re.compile(r"\[(?P<text>[^\]]*)\]\([^)]*\)")
STEP_RE = re.compile(r"^\+ (?P<sentence>To (?P<does>[a-z]+(?: [a-z]+)*), the (?P<owner>primary|replica)-account owner "
                     r"needs (?P<needs>`.+?)\.)(?= |$)", re.M)
# Each group of a step's actions, with the secret, or the key of the secret, they are needed on where it gives one.
NEEDS_RE = re.compile(r"(?P<actions>`[a-z]+:[A-Za-z]+`(?: and `[a-z]+:[A-Za-z]+`)*)"
                      r"(?: on the (?P<secret>[a-z]+ secret)(?P<key>'s KMS key)?)?(?:, and |, |$)")
CONTEXT_RE = re.compile(r"its permission policy allows `(?P<first>[a-z]+:[A-Za-z]+)` on the (?P<firstOn>[a-z]+ secret)"
                        r"'s key and `(?P<second>[a-z]+:[A-Za-z]+)` on the (?P<secondOn>[a-z]+ secret)'s key, each "
                        r"scoped by the (?P<key>[A-Za-z]+) (?P<named>encryption context)")
POLICY_NAME_RE = re.compile(r"When you create the (?P<on>[a-z]+ secret), Secrets Manager attaches a system-managed "
                            r"resource policy named `(?P<name>[a-z-]+)` to it\.")
POLICY_RE = re.compile(r"\*\*Example system-managed resource policy on the (?P<on>[a-z]+ secret)\*\*\s+```\n"
                       r"(?P<document>.+?)\n```", re.S)
QUALIFY_RE = re.compile(r"the caller needs `(?P<action>[a-z]+:[A-Za-z]+)` in addition to `[a-z]+:[A-Za-z]+`\. To limit "
                        r"the delete permission to the managed policy, use the `(?P<key>[a-z]+:[A-Za-z]+)` condition "
                        r"key\.")


def one(pattern: re.Pattern, page: str, url: str) -> re.Match:
    """The one place the page says what `pattern` reads."""
    found = list(pattern.finditer(page))
    if len(found) != 1:
        raise ValueError(f"{url} says '{pattern.pattern}' {len(found)} times, not once: its wording changed")
    return found[0]


def needs(said: str) -> list[dict]:
    """Each action a step says its account owner needs, with the secret, or the secret whose key, it is needed on."""
    found, read = [], 0
    for group in NEEDS_RE.finditer(said):
        if group.start() != read:
            break
        read = group.end()
        found += [{"action": action, **({"on": group["secret"]} if group["secret"] and not group["key"] else {}),
                   **({"keyOf": group["secret"]} if group["key"] else {})}
                  for action in re.findall(r"`([^`]+)`", group["actions"])]
    if read != len(said) or not found:
        raise ValueError(f"{PERMISSIONS_PAGE} says the owner needs '{said}', read only up to '{said[read:]}': its "
                         f"wording changed")
    return found


def build(fetch) -> dict:
    permissions, create, stop = (LINK_RE.sub(lambda link: link.group("text"), fetch(url)) for url in SOURCES)
    steps = list(STEP_RE.finditer(permissions))
    # Every line of the list is a step, so none is dropped for being worded otherwise.
    if not steps or len(steps) != len(re.findall(r"^\+ ", permissions, re.M)):
        raise ValueError(f"{PERMISSIONS_PAGE} gives {len(steps)} steps in a list of "
                         f"{len(re.findall('^[+] ', permissions, re.M))}: its wording changed")
    context = one(CONTEXT_RE, permissions, PERMISSIONS_PAGE)
    named, policy = one(POLICY_NAME_RE, create, CREATE_PAGE), one(POLICY_RE, create, CREATE_PAGE)
    if named["on"] != policy["on"]:
        raise ValueError(f"{CREATE_PAGE} attaches the policy to the {named['on']} and shows the {policy['on']}'s")
    qualify = one(QUALIFY_RE, stop, STOP_PAGE)
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "What the pages say each account owner needs for cross-account replication and on which secret, "
                    "the encryption context each use of a key is scoped by, and the resource policy Secrets Manager "
                    "attaches to the replica secret, as they stand, their links as text, with what each names.",
        },
        "steps": [{"does": step["does"], "owner": step["owner"], "needs": needs(step["needs"]),
                   "sentence": step["sentence"]} for step in steps],
        "context": {"named": context["named"], "key": context["key"],
                    "uses": {context["first"]: context["firstOn"], context["second"]: context["secondOn"]},
                    "sentence": context.group(0)},
        "managedPolicy": {"name": named["name"], "on": named["on"], "document": json.loads(policy["document"]),
                          "sentence": named.group(0)},
        "policyName": {"action": qualify["action"], "key": qualify["key"], "sentence": qualify.group(0)},
    }


def fetch_all(fetch=fetch_url) -> dict[str, str]:
    """The pages, by URL."""
    return {url: fetch(url) for url in SOURCES}


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(pages.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "the AWS Secrets Manager user guide", "iam-authorized-actions-sync",
                                lambda built: f"{len(built['steps'])} steps of cross-account replication")


if __name__ == "__main__":
    sys.exit(main())
