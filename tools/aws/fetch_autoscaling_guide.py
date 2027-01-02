#!/usr/bin/env python3
"""Vendor the Amazon EC2 Auto Scaling User Guide into tools/aws/sources/autoscaling-guide.json, a source of the IAM
authorized actions table, with what it says of the service-linked role Amazon EC2 Auto Scaling acts as.

The guide is read whole, every page its table of contents lists (`guide_corpus`), and this is derived from it:

- `serviceLinkedRole`: from the guide's "Service-linked roles" page, the role ("Amazon EC2 Auto Scaling uses the
  service-linked role named AWSServiceRoleForAutoScaling or your custom suffix service-linked role"), the service it
  trusts ("The service-linked role trusts the following service to assume the role: autoscaling.amazonaws.com"), its
  permissions policy and what the policy lets the service do, by namespace ("The role permissions policy,
  AutoScalingServiceRolePolicy, allows Amazon EC2 Auto Scaling to complete the following actions: ... sns - Publish
  notifications to Amazon SNS when instances launch or terminate."), and the namespace it publishes a group's
  notifications through (`notifications`).

Each is read from a sentence the guide words exactly so, and a guide that words one otherwise is refused, so a reworded
guide fails rather than giving a role. Nothing in the output is written by hand.

Source:
    https://docs.aws.amazon.com/autoscaling/ec2/userguide/toc-contents.json

Run from anywhere in the repo:
    python3 tools/aws/fetch_autoscaling_guide.py           # rewrite the vendored file
    python3 tools/aws/fetch_autoscaling_guide.py --verify  # online: the file still says what the guide does
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from collections.abc import Callable, Mapping
from datetime import datetime, timezone
from pathlib import Path

import guide_corpus
from vendored_sources import fetch_url

GUIDE = "https://docs.aws.amazon.com/autoscaling/ec2/userguide/"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/autoscaling-guide.json"
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
# What a refresh compares: the guide and what is read of it, not the date.
FIELDS = ("serviceLinkedRole", "corpus")

ROLE_RE = re.compile(r"^Amazon EC2 Auto Scaling uses the service-linked role named (?P<role>[A-Za-z0-9]+) or your "
                     r"custom suffix service-linked role\.$")
TRUSTS = "The service-linked role trusts the following service to assume the role:"
POLICY_RE = re.compile(r"^The role permissions policy, (?P<policy>[A-Za-z0-9]+), allows Amazon EC2 Auto Scaling to "
                       r"complete the following actions:$")
# An item of the policy's list: the namespace, a dash, and what the service does with it.
PERMISSION_RE = re.compile(r"^(?P<namespace>[a-z0-9-]+) [\u2013-] (?P<purpose>[A-Z].*\.)$")
NOTIFICATIONS = "Publish notifications to Amazon SNS when instances launch or terminate."
PRINCIPAL_RE = re.compile(r"^[a-z0-9-]+(?:\.[a-z0-9-]+)*\.amazonaws\.com$")


def service_linked_role(corpus: dict) -> dict:
    """The service-linked role, the service it trusts, its permissions policy with what it allows by namespace, and the
    namespace a group's notifications are published through, from the one page saying all of them."""
    said = [statement for statement in corpus["statements"] if ROLE_RE.match(statement["text"])]
    if len(said) != 1:
        raise ValueError(f"the guide names the service-linked role in {len(said)} places, not one: it was reworded")
    page = said[0]["page"]
    on_page = {"lists": [listed for listed in corpus["lists"] if listed["page"] == page]}
    trusts = guide_corpus.led(on_page, TRUSTS, "the services the role trusts")
    principals = [item["text"] for item in trusts["items"]]
    if len(principals) != 1 or not PRINCIPAL_RE.match(principals[0]):
        raise ValueError(f"the guide's role trusts {principals}, not one service principal: it was reworded")
    policy = guide_corpus.led(on_page, POLICY_RE, "what the role's permissions policy allows")
    permissions = [PERMISSION_RE.match(item["text"]) for item in policy["items"]]
    if not permissions or None in permissions:
        raise ValueError(f"an item of what {policy['lead']} names no namespace: it was reworded")
    notifying = [match.group("namespace") for match in permissions if match.group("purpose") == NOTIFICATIONS]
    if len(notifying) != 1:
        raise ValueError(f"the role's policy publishes notifications through {len(notifying)} namespaces, not one: it "
                         f"was reworded")
    return {"page": page, "role": ROLE_RE.match(said[0]["text"]).group("role"), "principal": principals[0],
            "policy": POLICY_RE.match(policy["lead"]).group("policy"),
            "permissions": [match.groupdict() for match in permissions],
            "notifications": {"namespace": notifying[0], "sentence": f"{notifying[0]} \u2013 {NOTIFICATIONS}"}}


def build(pages: Mapping[str, str]) -> dict:
    corpus = guide_corpus.corpus(pages)
    return {
        "_source": {
            "pages": [GUIDE + "toc-contents.json"],
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Every page of the Amazon EC2 Auto Scaling User Guide, its statements, led lists, code blocks and "
                    "tables copied as they stand (corpus), and its service-linked role: the role, the service it "
                    "trusts, its permissions policy with what it allows by namespace, and the namespace a group's "
                    "notifications are published through.",
        },
        "serviceLinkedRole": service_linked_role(corpus),
        "corpus": corpus,
    }


def fetch_all(fetch: Callable[[str], str] = fetch_url) -> dict[str, str]:
    """Every page of the guide, by URL, in its table of contents' order."""
    return guide_corpus.fetch_guide(GUIDE, fetch)


def stale(vendored: Mapping, pages: Mapping[str, str]) -> bool:
    """Whether the guide now gives something other than the vendored file, its date aside."""
    built = build(pages)
    return any(vendored.get(field) != built[field] for field in FIELDS)


def main(argv: list[str] | None = None, fetch: Callable[[str], str] = fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the guide")
    args = parser.parse_args(argv)
    try:
        pages = fetch_all(fetch)
    except OSError as e:
        print(f"error: could not read the Amazon EC2 Auto Scaling User Guide ({e})", file=sys.stderr)
        return 2
    if args.verify:
        if stale(json.loads(OUTPUT.read_text(encoding="utf-8")), pages):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the guide does: run "
                  f"tools/aws/fetch_autoscaling_guide.py and then make iam-authorized-actions-sync", file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the Amazon EC2 Auto Scaling User Guide")
        return 0
    built = build(pages)
    OUTPUT.write_text(guide_corpus.dumps(built), encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(pages)} pages)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
