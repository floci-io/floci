#!/usr/bin/env python3
"""Vendor what AWS's guides say a CloudWatch Logs delivery source needs of the service whose resource sends the logs
into tools/aws/sources/vended-log-delivery-permissions.json, a source of the IAM tables.

A delivery source names the resource that sends its logs, of another service. The Service Reference gives that
service's `AllowVendedLogDeliveryForResource` action and its resource types, and lists it under no operation. The
CloudWatch Logs user guide says what the action authorizes:

    some services require explicit authorization that customers are allowed to send logs from their resources, as an
    additional layer of security. This policy authorizes the `AllowVendedLogDeliveryForResource` action for resources
    that vend logs within that service.

    https://docs.aws.amazon.com/AmazonCloudWatch/latest/logs/AWS-logs-infrastructure-V2-service-specific.html

and the guides of the services that name the operation it is checked for say which, and on what. The Amazon S3 user
guide, troubleshooting server access logs delivered to CloudWatch Logs:

    **Access Denied on `PutDeliverySource`** – The caller needs the `logs:PutDeliverySource` and
    `s3:AllowVendedLogDeliveryForResource` permission.

    https://docs.aws.amazon.com/AmazonS3/latest/userguide/sal-cw-troubleshooting.html

and the AWS Context user guide, enabling trace delivery:

    the user or role that calls `PutDeliverySource` (or turns on **Tracing** in the console) must have the
    `context:AllowVendedLogDeliveryForResource` permission for the Agent Context

    Pass the Agent Context ARN as the `resourceArn`

    https://docs.aws.amazon.com/context/latest/userguide/traces-enable.html

This script copies those sentences, each with the operation, the actions and the request member they name. A sentence
in any other form, or a page saying it other than once, is refused, so a reworded page fails rather than dropping a
check. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_vended_log_delivery_permissions.py           # rewrite the vendored file
    python3 tools/aws/fetch_vended_log_delivery_permissions.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_eks_conditions import fetch_url

LOGS_PAGE = "https://docs.aws.amazon.com/AmazonCloudWatch/latest/logs/AWS-logs-infrastructure-V2-service-specific.md"
S3_PAGE = "https://docs.aws.amazon.com/AmazonS3/latest/userguide/sal-cw-troubleshooting.md"
CONTEXT_PAGE = "https://docs.aws.amazon.com/context/latest/userguide/traces-enable.md"
SOURCES = (LOGS_PAGE, S3_PAGE, CONTEXT_PAGE)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/vended-log-delivery-permissions.json"
# What --verify compares, the file's date aside.
FIELDS = ("authorization", "callers")

ACTION = r"[a-z0-9][a-z0-9-]*:[A-Za-z0-9]+"
AUTHORIZATION_RE = re.compile(r"some services require explicit authorization that customers are allowed to send logs "
                              r"from their resources, as an additional layer of security\. This policy authorizes the "
                              r"`(?P<action>[A-Za-z0-9]+)` action for resources that vend logs within that service\.")
DENIED_RE = re.compile(rf"\*\*Access Denied on `(?P<operation>[A-Za-z0-9]+)`\*\* – The caller needs the "
                       rf"`(?P<own>{ACTION})` and `(?P<action>{ACTION})` permission\.")
CALLS_RE = re.compile(rf"the user or role that calls `(?P<operation>[A-Za-z0-9]+)` \(or turns on \*\*[A-Za-z ]+\*\* in "
                      rf"the console\) must have the `(?P<action>{ACTION})` permission for the "
                      rf"(?P<resource>[A-Z][A-Za-z ]+), in addition to")
PASSES_RE = re.compile(r"Pass the (?P<resource>[A-Z][A-Za-z ]+) ARN as the `(?P<member>[A-Za-z0-9]+)`")


def sentences(pattern: re.Pattern, page: str, url: str) -> list[re.Match]:
    """The places `url` says what `pattern` reads, at least one."""
    found = list(pattern.finditer(page))
    if not found:
        raise ValueError(f"{url} no longer says '{pattern.pattern}': its wording changed")
    return found


def sentence(pattern: re.Pattern, page: str, url: str) -> re.Match:
    """The one place `url` says what `pattern` reads."""
    found = sentences(pattern, page, url)
    if len(found) != 1:
        raise ValueError(f"{url} says '{pattern.pattern}' {len(found)} times, not once: its wording changed")
    return found[0]


def build(fetch) -> dict:
    authorization = sentence(AUTHORIZATION_RE, fetch(LOGS_PAGE), LOGS_PAGE)
    name = authorization.group("action")
    callers = []
    denials = [denied for denied in sentences(DENIED_RE, fetch(S3_PAGE), S3_PAGE)
               if denied.group("action").split(":", 1)[1] == name]
    if len(denials) != 1:
        raise ValueError(f"{S3_PAGE} names the operation refused without {name} {len(denials)} times, not once")
    denied = denials[0]
    callers.append({"page": S3_PAGE, "operation": denied.group("operation"), "own": denied.group("own"),
                    "action": denied.group("action"), "sentence": denied.group(0)})
    page = fetch(CONTEXT_PAGE)
    calls = sentence(CALLS_RE, page, CONTEXT_PAGE)
    passes = sentence(PASSES_RE, page, CONTEXT_PAGE)
    if calls.group("action").split(":", 1)[1] != name or passes.group("resource") != calls.group("resource"):
        raise ValueError(f"{CONTEXT_PAGE} says the caller of {calls.group('operation')} needs "
                         f"{calls.group('action')} for the {calls.group('resource')}, and passes the "
                         f"{passes.group('resource')} ARN: not {name} on the resource the request names")
    callers.append({"page": CONTEXT_PAGE, "operation": calls.group("operation"), "action": calls.group("action"),
                    "resource": calls.group("resource"), "member": passes.group("member"),
                    "sentence": calls.group(0), "passes": passes.group(0)})
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "What a service's AllowVendedLogDeliveryForResource action authorizes, from the CloudWatch Logs "
                    "user guide, and the operation and request member it is checked for, from the guides that name "
                    "them.",
        },
        "authorization": {"action": name, "sentence": authorization.group(0)},
        "callers": callers,
    }


def fetch_all(fetch=fetch_url) -> dict[str, str]:
    """The pages, by URL."""
    return {url: fetch(url) for url in SOURCES}


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(pages.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "the CloudWatch Logs, Amazon S3 and AWS Context user guides",
                                "iam-authorized-actions-sync",
                                lambda built: f"{len(built['callers'])} sentences naming the operation")


if __name__ == "__main__":
    sys.exit(main())
