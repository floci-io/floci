#!/usr/bin/env python3
"""Vendor what the AWS Lambda developer guide says a function's execution role needs for an event source mapping, to
read an Amazon SQS queue and to send a discarded batch to its OnFailure destination, into
tools/aws/sources/lambda-sqs-mapping-permissions.json, a source of the authorized-actions table.

An event source mapping reads its queue as the function's execution role, and no operation of botocore's says what that
role is checked for. The guide's page on creating an Amazon SQS event source mapping names the AWS managed policy
holding it, in its section on the execution role's permissions, in a sentence this script copies as it stands, with the
policy it names and the resource it says the policy reads:

    The AWSLambdaSQSQueueExecutionRole AWS managed policy includes the permissions that Lambda needs to read from your
    Amazon SQS queue.

    https://docs.aws.amazon.com/lambda/latest/dg/services-sqs-configure.html

The record of a batch a mapping discards is sent to its OnFailure destination as the same role. The guide's pages on the
discarded batches of Kinesis and DynamoDB streams each list what that needs by destination, under the sentence "Your
execution role must have permissions for the destination:", which this script copies item by item, with the actions each
gives. The pages must give the same list:

    For an S3 destination: s3:PutObject and s3:ListBucket

    https://docs.aws.amazon.com/lambda/latest/dg/kinesis-on-failure-destination.html
    https://docs.aws.amazon.com/lambda/latest/dg/services-dynamodb-errors.html

A section, a list or a sentence whose layout changed is refused rather than read short, so a refresh never drops a
check. Nothing in the output is written by hand: tools/aws/regen_iam_authorized_actions.py reads the policy's document in the
managed policy catalog against the Service Reference's actions (`eventSourceMappingRoleActions`), and the destinations'
actions against them too (`onFailureDestinationRoleActions`).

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
DESTINATION_PAGES = ("https://docs.aws.amazon.com/lambda/latest/dg/kinesis-on-failure-destination.html",
                     "https://docs.aws.amazon.com/lambda/latest/dg/services-dynamodb-errors.html")
PAGES = (PAGE, *DESTINATION_PAGES)
REPO_ROOT = Path(__file__).resolve().parents[2]
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
OUTPUT = REPO_ROOT / "tools/aws/sources/lambda-sqs-mapping-permissions.json"
FIELDS = ("executionRole", "destinations")
# The section on the execution role's permissions, up to the next section.
SECTION_RE = re.compile(r'<h2 id="events-sqs-permissions">.*?</h2>(?P<body>.*?)(?=<h2 |\Z)', re.S)
# The sentence naming the managed policy, the service it reads and the resource of that service, read whole, so a
# sentence worded otherwise is no match rather than read short.
SENTENCE_RE = re.compile(r"The (?P<policy>[A-Za-z0-9+=,.@_-]+) AWS managed policy includes the permissions that "
                         r"Lambda needs to read from your (?P<service>Amazon [A-Za-z0-9 ]+?) (?P<resource>[a-z]+)\.")

# The list standing right under the sentence that introduces it.
LIST_RE = re.compile(r"<p>\s*Your execution role must have permissions for the destination:\s*</p>\s*"
                     r"(?:<div[^>]*>\s*)?<ul[^>]*>(?P<items>.*?)</ul>", re.S)
ITEM_RE = re.compile(r"<li[^>]*>(.*?)</li>", re.S)
# An item, read whole, so one worded otherwise is refused rather than read short.
ACTION = r"[a-z0-9-]+:[A-Za-z]+"
DESTINATION_RE = re.compile(rf"For an? (?P<destination>[A-Za-z0-9 ]+) destination: "
                            rf"(?P<actions>{ACTION}(?:(?:, | and |, and ){ACTION})*)\.?")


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


def read_destinations(url: str, page: str) -> list[dict]:
    """Each item of the page's list of what the execution role needs: its text, the destination it names and the
    actions it gives, in the page's order."""
    lists = LIST_RE.findall(page)
    if len(lists) != 1:
        raise ValueError(f"{url} lists the permissions of the execution role on a destination {len(lists)} times, not "
                         f"once: its layout changed")
    destinations = []
    for item in map(text, ITEM_RE.findall(lists[0])):
        match = DESTINATION_RE.fullmatch(item)
        if match is None:
            raise ValueError(f"{url} gives a destination's permissions as {item!r}: its wording changed")
        destinations.append({"text": item, "destination": match.group("destination"),
                             "actions": re.findall(ACTION, match.group("actions"))})
    if not destinations:
        raise ValueError(f"{url} lists no destination: its layout changed")
    return destinations


def read_every_destination(fetch) -> list[dict]:
    """The list the destination pages give, which must be one list."""
    first, *others = [(url, read_destinations(url, fetch(url))) for url in DESTINATION_PAGES]
    for url, destinations in others:
        if destinations != first[1]:
            raise ValueError(f"{url} gives other permissions on a destination than {first[0]}")
    return first[1]


def build(fetch) -> dict:
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The sentence naming the AWS managed policy that holds what Lambda needs to read from an Amazon "
                    "SQS queue, with the policy, the service and the resource it names, and what the "
                    "execution role needs on each OnFailure destination, with the actions each item gives, copied as the pages give them.",
        },
        "executionRole": read_role(fetch(PAGE)),
        "destinations": read_every_destination(fetch),
    }


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(pages.__getitem__), FIELDS)


def fetch_all(fetch=fetch_url) -> dict[str, str]:
    """The pages, by URL."""
    return {url: fetch(url) for url in PAGES}


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, PAGES, FIELDS, fetch, build,
                                "the AWS Lambda developer guide", "iam-authorized-actions-sync",
                                lambda built: f"the {built['executionRole']['policy']} policy and "
                                              f"{len(built['destinations'])} destinations")


if __name__ == "__main__":
    sys.exit(main())
