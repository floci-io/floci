#!/usr/bin/env python3
"""Vendor what the Application Load Balancers guide says a bucket policy grants Elastic Load Balancing to deliver access
logs into tools/aws/sources/elbv2-access-log-delivery.json, a source of the IAM tables.

A load balancer writes its access logs to an S3 bucket as Elastic Load Balancing, which neither the Service Reference
nor botocore says how. The guide's page on enabling access logs gives the bucket policy, with the service principal it
grants and the action:

    This policy grants permissions to the log delivery service.

    {"Version": "2012-10-17", "Statement": [{"Effect": "Allow",
      "Principal": {"Service": "logdelivery.elasticloadbalancing.amazonaws.com"}, "Action": "s3:PutObject", ...}]}

    https://docs.aws.amazon.com/elasticloadbalancing/latest/application/enable-access-logging.html

the policy for load balancers in Outposts Zones the same way, and the accounts a legacy policy grants instead, by
Region:

    For reference, here are the IDs of the Elastic Load Balancing accounts to specify in Principal in the legacy policy.
    Note that Regions that are not in this list do not support the legacy policy.

    US East (N. Virginia) – 127311923021

This script copies every statement of the page's policies that allows a service principal, with the sentence before
it, and every Region of the legacy list with its account. A list item in any other form is refused, as is a page giving
no such statement or no legacy list, so a reworded page fails rather than dropping a check. Nothing in the output is
written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_elbv2_access_log_delivery.py           # rewrite the vendored file
    python3 tools/aws/fetch_elbv2_access_log_delivery.py --verify  # online: the file still says what the page does
"""
from __future__ import annotations

import html
import json
import re
import sys
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources

PAGE = "https://docs.aws.amazon.com/elasticloadbalancing/latest/application/enable-access-logging.html"
PAGES = (PAGE,)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/elbv2-access-log-delivery.json"
FIELDS = ("policies", "legacyAccounts")

PRE_RE = re.compile(r"<pre[^>]*>(?P<pre>.*?)</pre>", re.S)
PARAGRAPH_RE = re.compile(r"<p>(?P<paragraph>(?:(?!<p>).)*?)</p>", re.S)
LEGACY_RE = re.compile(r"\bhere are the IDs of the Elastic Load Balancing accounts to specify in Principal in the "
                       r"legacy policy\.")
ITEM_RE = re.compile(r'<li class="listitem">\s*<p>(?P<item>.*?)</p>', re.S)
ACCOUNT_RE = re.compile(r"^(?P<region>[A-Z][^–]*?) – (?P<account>\d{12})$")


def text(fragment: str) -> str:
    """A fragment of the page as text, its markup taken out and its white space one space."""
    return " ".join(html.unescape(re.sub(r"<[^>]+>", "", fragment)).split())


def body(page: str) -> str:
    """The page's own content, its navigation left out."""
    match = re.search(r'<div id="main-col-body">(?P<body>.*?)(?:<div class="prev-next"|$)', page, re.S)
    return match.group("body") if match else page


def _statements(document: object) -> list[dict]:
    if isinstance(document, dict) and "Statement" in document:
        statements = document["Statement"]
        return statements if isinstance(statements, list) else [statements]
    return [document] if isinstance(document, dict) else []


def policies(content: str, page: str = PAGE) -> list[dict]:
    """Each statement of a policy on `page` that allows a service principal an action, with the sentence before the
    policy. A block that is no JSON document, as a fragment of one is, holds no policy."""
    found = []
    for pre in PRE_RE.finditer(content):
        try:
            document = json.loads(html.unescape(re.sub(r"<[^>]+>", "", pre.group("pre"))))
        except ValueError:
            continue
        before = list(PARAGRAPH_RE.finditer(content, 0, pre.start()))
        sentence = text(before[-1].group("paragraph")) if before else ""
        for statement in _statements(document):
            principal = statement.get("Principal")
            if statement.get("Effect") != "Allow" or not isinstance(principal, dict) \
                    or not isinstance(principal.get("Service"), str) or not isinstance(statement.get("Action"), str):
                continue
            found.append({"sentence": sentence, "service": principal["Service"], "action": statement["Action"]})
    if not found:
        raise ValueError(f"{page} gives no policy allowing a service principal: its layout changed")
    return found


def legacy_accounts(content: str) -> dict:
    """The legacy list's Regions, by the name the page gives each, with its account, and the sentence opening it."""
    opening = [paragraph for paragraph in PARAGRAPH_RE.finditer(content)
               if LEGACY_RE.search(text(paragraph.group("paragraph")))]
    if len(opening) != 1:
        raise ValueError(f"{PAGE} opens the legacy policy's accounts {len(opening)} times, not once: its wording changed")
    start = content.find("<ul", opening[0].end())
    items = content[start:content.find("</ul>", start)] if start >= 0 else ""
    accounts = []
    for item in ITEM_RE.finditer(items):
        matched = ACCOUNT_RE.match(text(item.group("item")))
        if matched is None:
            raise ValueError(f"{PAGE} lists the legacy account {text(item.group('item'))!r} in a form not read")
        accounts.append({"region": matched.group("region"), "account": matched.group("account")})
    if not accounts:
        raise ValueError(f"{PAGE} lists no legacy account: its layout changed")
    return {"sentence": LEGACY_RE.search(text(opening[0].group("paragraph"))).group(0), "accounts": accounts}


def build(fetch) -> dict:
    content = body(fetch(PAGE))
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each statement of the Application Load Balancers guide's access log bucket policies that allows "
                    "a service principal, with the sentence before the policy, and the accounts the legacy policy "
                    "grants, by the Region name the guide gives, with the sentence opening the list.",
        },
        "policies": policies(content),
        "legacyAccounts": legacy_accounts(content),
    }


def fetch_url(url: str) -> str:
    request = urllib.request.Request(url, headers={"User-Agent": "floci-tools"})
    with urllib.request.urlopen(request, timeout=60) as response:
        return response.read().decode("utf-8")


def stale(vendored: dict, page: str) -> bool:
    """Whether the page now gives something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build({PAGE: page}.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, PAGES, FIELDS, fetch, build,
                                "the Application Load Balancers guide", "iam-authorized-actions-sync",
                                lambda built: f"{len(built['policies'])} policy statements, "
                                              f"{len(built['legacyAccounts']['accounts'])} legacy accounts")


if __name__ == "__main__":
    sys.exit(main())
