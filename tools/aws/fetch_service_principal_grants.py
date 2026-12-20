#!/usr/bin/env python3
"""Vendor the policy statements AWS's guides give a resource's policy to let a service act on it into
tools/aws/sources/service-principal-grants.json, a source of the IAM tables.

A service delivering to another's resource (SES publishing to an SNS topic, IAM publishing a delegation request's
notifications, SNS sending a topic's notifications to an SQS queue or a Lambda function) is let in by the resource's
policy, as the service principal. Neither the Service Reference nor botocore says what that policy must allow; each
delivering service's guide gives the statement to add:

    To receive delegation request notifications, you must configure your SNS topic to grant IAM permissions to publish
    messages to it. Add the following policy statement to your SNS topic policy:

    {"Version": "2012-10-17", "Statement": [{"Sid": "AllowIAMServiceToPublish", "Effect": "Allow",
      "Principal": {"Service": "iam.amazonaws.com"}, "Action": "SNS:Publish", ...}]}

    https://docs.aws.amazon.com/IAM/latest/UserGuide/temporary-delegation-building-integration.html

This script copies every statement of every page's policies that allows a service principal, a policy document's, a
statement standing alone, and a Lambda permission's (its "Principal" a string), with the actions and resources it
names as the page gives them. A page giving no such statement, or a block naming a service principal that is no JSON,
is refused, so a reworded page fails rather than dropping a check. An AWS CLI command naming a service principal as an
argument (`aws lambda add-permission --principal sns.amazonaws.com`) is no policy and is passed over: the statement it
adds is the one its page prints. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_service_principal_grants.py           # rewrite the vendored file
    python3 tools/aws/fetch_service_principal_grants.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import html
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_eks_conditions import fetch_url

PAGES = (
    "https://docs.aws.amazon.com/IAM/latest/UserGuide/temporary-delegation-building-integration.html",
    "https://docs.aws.amazon.com/ses/latest/dg/configure-sns-notifications.html",
    "https://docs.aws.amazon.com/ses/latest/dg/event-publishing-add-event-destination-sns.html",
    "https://docs.aws.amazon.com/ses/latest/dg/receiving-email-permissions.html",
    "https://docs.aws.amazon.com/sns/latest/dg/subscribe-sqs-queue-to-sns-topic.html",
    "https://docs.aws.amazon.com/sns/latest/dg/sns-configure-dead-letter-queue.html",
    "https://docs.aws.amazon.com/lambda/latest/dg/permissions-function-services.html",
)
REPO_ROOT = Path(__file__).resolve().parents[2]
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
OUTPUT = REPO_ROOT / "tools/aws/sources/service-principal-grants.json"
FIELDS = ("grants",)
PRE_RE = re.compile(r"<pre[^>]*>(?P<pre>.*?)</pre>", re.S)
CLI_RE = re.compile(r"^\s*aws [a-z0-9-]+ [a-z0-9-]+")
SERVICE_PRINCIPAL_RE = re.compile(r"^(?P<service>[a-z0-9-]+(?:\.[a-z0-9-]+)*)\.amazonaws\.com$")


def _strings(value) -> list[str]:
    return [value] if isinstance(value, str) else [each for each in value or [] if isinstance(each, str)]


def _statements(block) -> list[dict]:
    """The statements of a policy document, whose Statement the IAM policy grammar lets be one statement or a list of
    them, or the block itself where it is one statement or a Lambda permission."""
    if isinstance(block, dict) and "Statement" in block:
        statements = block["Statement"] if isinstance(block["Statement"], list) else [block["Statement"]]
        return [each for each in statements if isinstance(each, dict)]
    return [block] if isinstance(block, dict) and "Principal" in block and "Action" in block else []


def _services(statement: dict) -> list[str]:
    """The services a statement's principal names, without `.amazonaws.com`."""
    principal = statement.get("Principal")
    named = _strings(principal.get("Service")) if isinstance(principal, dict) else _strings(principal)
    return [match.group("service") for match in map(SERVICE_PRINCIPAL_RE.match, named) if match]


def read_grants(url: str, page: str) -> list[dict]:
    """Each statement of the page allowing a service principal, with the actions and resources it names."""
    grants = []
    for pre in PRE_RE.finditer(page):
        block = html.unescape(re.sub(r"<[^>]+>", "", pre.group("pre")))
        if ".amazonaws.com" not in block or CLI_RE.match(block):
            continue
        try:
            parsed = json.loads(block)
        except ValueError as e:
            raise ValueError(f"{url} gives a block naming a service principal that is no JSON ({e}): its layout "
                             f"changed") from e
        for statement in _statements(parsed):
            if statement.get("Effect", "Allow") != "Allow":
                continue
            for service in _services(statement):
                grants.append({"page": url, "service": service, "actions": _strings(statement.get("Action")),
                               "resources": _strings(statement.get("Resource"))})
    if not grants:
        raise ValueError(f"{url} gives no policy statement allowing a service principal: its layout changed")
    return grants


def build(fetch) -> dict:
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Every statement of each page's policies allowing a service principal, with the actions and "
                    "resources it names, copied as the page gives them.",
        },
        "grants": [grant for url in PAGES for grant in read_grants(url, fetch(url))],
    }


def fetch_all(fetch=fetch_url) -> dict[str, str]:
    """Each page, by URL."""
    return {url: fetch(url) for url in PAGES}


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(pages.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, PAGES, FIELDS, fetch, build,
                                "the IAM user guide and the Amazon SES, Amazon SNS and AWS Lambda developer guides",
                                "iam-authorized-actions-sync",
                                lambda built: f"{len(built['grants'])} statements")


if __name__ == "__main__":
    sys.exit(main())
