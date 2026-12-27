#!/usr/bin/env python3
"""Vendor what the AWS IoT Core developer guide says its message broker checks each MQTT policy action for into
tools/aws/sources/iot-broker-permissions.json, a source of the IAM tables.

The guide's page on the policy actions defines each action and says when it is checked:

    iot:Connect        The iot:Connect permission is checked every time a CONNECT request is sent to the broker.
    iot:Publish        This permission is checked every time a PUBLISH request is sent to the broker.
    iot:Subscribe      This permission is checked every time a SUBSCRIBE request is sent to the broker.
    iot:Receive        The iot:Receive permission is confirmed every time a message is delivered to a client.
    iot:RetainPublish  Represents the permission to publish an MQTT message with the RETAIN flag set.

    https://docs.aws.amazon.com/iot/latest/developerguide/iot-policy-actions.html

This script copies every action of the page the broker checks for a request of a client (`request`), for a message's
delivery (`delivery`) or for a flag of a message published (`flag`), each with its sentence, and leaves out those the
page says are checked for a request to an API. A page giving fewer kinds than these, or two actions for one, fails, so
a reworded page never leaves a request unchecked. Nothing in the output is written by hand. The generator reads it
against the Service Reference, for the resource type each action is checked on, and against botocore, for the API
request carrying the flag.

Run from anywhere in the repo:
    python3 tools/aws/fetch_iot_broker_permissions.py           # rewrite the vendored file from the page
    python3 tools/aws/fetch_iot_broker_permissions.py --verify  # online: the file still says what it does
"""
from __future__ import annotations

import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_bedrock_guardrail_conditions import inline
from fetch_bedrock_reranking_permissions import PARAGRAPH_RE, sentences
from fetch_eks_conditions import fetch_url

PAGE = "https://docs.aws.amazon.com/iot/latest/developerguide/iot-policy-actions.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
OUTPUT = REPO_ROOT / "tools/aws/sources/iot-broker-permissions.json"
# What --verify compares, the file's date aside.
FIELDS = ("actions",)

TERM_RE = re.compile(r"<dt\b[^>]*>(?P<term>.*?)</dt>\s*<dd\b[^>]*>(?P<definition>.*?)</dd>", re.S)
ACTION_RE = re.compile(r"[a-z][a-z0-9-]*:[A-Z][A-Za-z]+")
REQUEST_RE = re.compile(r"^(?:The (?P<action>\S+)|This) permission is checked every time an? (?P<request>[A-Z]+) request "
                        r"is sent to the broker\.$")
DELIVERY_RE = re.compile(r"^(?:The (?P<action>\S+)|This) permission is (?:checked|confirmed) every time a message is "
                         r"delivered to a client\.$")
FLAG_RE = re.compile(r"^Represents the permission to publish an MQTT message with the (?P<flag>[A-Z]+) flag set\.$")


def actions(page: str) -> list[dict]:
    """Each action the page says the broker checks for a request, a delivery or a flag, with that and its sentence."""
    copied = []
    for term in TERM_RE.finditer(page):
        action = inline(term["term"])
        for sentence in (each for paragraph in PARAGRAPH_RE.findall(term["definition"])
                         for each in sentences(inline(paragraph))):
            request, delivery, flag = (each.match(sentence) for each in (REQUEST_RE, DELIVERY_RE, FLAG_RE))
            found = request or delivery or flag
            if found is None:
                continue
            said = found.groupdict().get("action")
            if ACTION_RE.fullmatch(action) is None or said not in (None, action):
                raise ValueError(f"{PAGE} says '{sentence}' under {action}, not an action it speaks of")
            copied.append({"action": action,
                           **({"request": request["request"]} if request else
                              {"delivery": True} if delivery else {"flag": flag["flag"]}),
                           "sentence": sentence})
    kinds = [each.get("request") or each.get("flag") or "delivery" for each in copied]
    if len(set(kinds)) != len(kinds) or not {"CONNECT", "PUBLISH", "SUBSCRIBE", "delivery"} <= set(kinds) \
            or not any("flag" in each for each in copied):
        raise ValueError(f"{PAGE} says what the broker checks for {kinds}, not once for each request of a client, a "
                         f"delivery and a flag: its wording changed")
    return copied


def build(fetch) -> dict:
    return {
        "_source": {
            "pages": [PAGE],
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The policy actions the guide says the message broker checks, each with the MQTT request, the "
                    "delivery or the flag it is checked for and its sentence.",
        },
        "actions": actions(fetch(PAGE)),
    }


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    """Whether the page now gives something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(pages.__getitem__), FIELDS)


def fetch_all(fetch=fetch_url) -> dict[str, str]:
    """The page, by URL."""
    return {PAGE: fetch(PAGE)}


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, (PAGE,), FIELDS, fetch, build,
                                "the AWS IoT Core developer guide", "iam-authorized-actions-sync",
                                lambda built: ", ".join(each["action"] for each in built["actions"]))


if __name__ == "__main__":
    sys.exit(main())
