#!/usr/bin/env python3
"""Vendor what the AWS Lambda developer guide says a function's execution role needs to read an Amazon SQS queue into
tools/aws/sources/lambda-sqs-mapping-permissions.json, a source of the authorized-actions table.

An event source mapping reads its queue as the function's execution role, and no operation of botocore's says what that
role is checked for. The guide's page on creating an Amazon SQS event source mapping names the AWS managed policy
holding it, in its section on the execution role's permissions, in a sentence this script copies as it stands, with the
policy it names and the resource it says the policy reads:

    The AWSLambdaSQSQueueExecutionRole AWS managed policy includes the permissions that Lambda needs to read from your
    Amazon SQS queue.

    https://docs.aws.amazon.com/lambda/latest/dg/services-sqs-configure.html

A section or a sentence whose layout changed is refused rather than read short, so a refresh never drops a check.
Nothing in the output is written by hand: tools/aws/regen_iam_authorized_actions.py reads the policy's document in the
managed policy catalog against the Service Reference's actions (`eventSourceMappingRoleActions`).

Run from anywhere in the repo:
    python3 tools/aws/fetch_lambda_sqs_mapping_permissions.py           # rewrite the vendored file
    python3 tools/aws/fetch_lambda_sqs_mapping_permissions.py --verify  # online: the file still says it
"""
from __future__ import annotations

import html
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_eks_conditions import fetch_url

PAGE = "https://docs.aws.amazon.com/lambda/latest/dg/services-sqs-configure.html"
PAGES = (PAGE,)
REPO_ROOT = Path(__file__).resolve().parents[2]
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
OUTPUT = REPO_ROOT / "tools/aws/sources/lambda-sqs-mapping-permissions.json"
FIELDS = ("executionRole",)
# The section on the execution role's permissions, up to the next section.
SECTION_RE = re.compile(r'<h2 id="events-sqs-permissions">.*?</h2>(?P<body>.*?)(?=<h2 |\Z)', re.S)
# The sentence naming the managed policy, the service it reads and the resource of that service, read whole, so a
# sentence worded otherwise is no match rather than read short.
SENTENCE_RE = re.compile(r"The (?P<policy>[A-Za-z0-9+=,.@_-]+) AWS managed policy includes the permissions that "
                         r"Lambda needs to read from your (?P<service>Amazon [A-Za-z0-9 ]+?) (?P<resource>[a-z]+)\.")


def text(fragment: str) -> str:
    """A fragment of a page as text: tags dropped, spaces collapsed and none left before a stop."""
    plain = re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", " ", fragment))).strip()
    return re.sub(r" ([.,])", r"\1", plain)


def read_role(page: str) -> dict:
    """The sentence of the page's section on the execution role naming the managed policy, with the policy, the service
    and the resource it says the policy reads."""
    section = SECTION_RE.search(page)
    if section is None:
        raise ValueError(f"{PAGE} has no section on the execution role's permissions: its layout changed")
    found = [match for paragraph in re.findall(r"<p>(.*?)</p>", section.group("body"), re.S)
             if (match := SENTENCE_RE.search(text(paragraph)))]
    if len(found) != 1:
        raise ValueError(f"{PAGE} names the managed policy of the execution role {len(found)} times, not once: its "
                         f"wording changed")
    match = found[0]
    return {"page": PAGE, "sentence": match.group(0), "policy": match.group("policy"),
            "service": match.group("service"), "resource": match.group("resource")}


def build(fetch) -> dict:
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The sentence naming the AWS managed policy that holds what Lambda needs to read from an Amazon "
                    "SQS queue, with the policy, the service and the resource it names, copied as the page gives it.",
        },
        "executionRole": read_role(fetch(PAGE)),
    }


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    """Whether the page now gives something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(pages.__getitem__), FIELDS)


def fetch_all(fetch=fetch_url) -> dict[str, str]:
    """The page, by URL."""
    return {url: fetch(url) for url in PAGES}


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, PAGES, FIELDS, fetch, build,
                                "the AWS Lambda developer guide", "iam-authorized-actions-sync",
                                lambda built: f"the {built['executionRole']['policy']} policy")


if __name__ == "__main__":
    sys.exit(main())
