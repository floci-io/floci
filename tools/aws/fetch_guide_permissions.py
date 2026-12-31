#!/usr/bin/env python3
"""Vendor what the user guides of the namespaces granted them say a deed needs beside its own action into
tools/aws/sources/guide-permissions.json, a source of the authorized-actions table.

The Service Reference lists the actions an operation may need beside its own, without saying when. The user guides say
it for some, as a sentence leading a list of the actions one deed needs, its own action among them:

    The user who creates a blue/green deployment must have permissions to perform the following RDS operations:
        rds:CreateBlueGreenDeployment
        rds:AddTagsToResource
        rds:CreateDBCluster

    https://docs.aws.amazon.com/AmazonRDS/latest/AuroraUserGuide/blue-green-deployments-authorizing-access.html

    To move a DB cluster out of a VPC, you need permission for the following actions on the DB cluster:
        rds:ModifyDBCluster
        rds:DisableVpcNetworking
        rds:EnableInternetAccessGateway

    https://docs.aws.amazon.com/AmazonRDS/latest/AuroraUserGuide/USER_VPC.WorkingWithRDSInstanceinaVPC.html

Or as a sentence naming the operation, the setting of its request and the action:

    A ModifyDBClusterGroup call that changes the engine version also authorizes rds:ModifyDBCluster on each member
    cluster.

    https://docs.aws.amazon.com/AmazonRDS/latest/AuroraUserGuide/databaseclustergroups-iam.html

A page may also say that a policy names what such a deed acts on by wildcards alone, as the resources are named by
the service:

    Amazon RDS provisions and modifies resources in the staging environment on your behalf. These resources include DB
    instances that use an internally defined naming convention. Therefore, attached IAM policies can't contain partial
    resource name patterns such as my-db-prefix-*. Only wildcards (*) are supported.

This script reads every page of each guide in GUIDES, as its table of contents lists it, and copies each list whose
items are each one action, in code and nothing else, with the paragraph right before it, which ends in a colon, and the
page, and, where that paragraph says what a user doing something must have and nothing else ("The user who creates a
blue/green deployment must have permissions to perform the following RDS operations:"), the deed and the thing it
names (`deed`, `thing`); a paragraph naming a condition ("To move a DB cluster out of a VPC") has neither; each such
sentence, with the operation, the setting, the action and what it is authorized on as the sentence names them, and the
page; and each paragraph saying only wildcards are supported, with its page; as they stand. Nothing in the output is
written by hand: the generator reads what the lists say.

Run from anywhere in the repo:
    python3 tools/aws/fetch_guide_permissions.py           # rewrite the vendored file from the guides
    python3 tools/aws/fetch_guide_permissions.py --verify  # online: the file still says what the guides do
"""
from __future__ import annotations

import argparse
import html
import json
import re
import sys
from collections.abc import Callable, Mapping
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
from pathlib import Path

from fetch_sns_source_keys import guide_pages
from vendored_sources import fetch_url

# The user guides of each granted namespace whose every page is read for its lists of actions.
GUIDES = {
    "rds": ("https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/",
            "https://docs.aws.amazon.com/AmazonRDS/latest/AuroraUserGuide/"),
}
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/guide-permissions.json"
# A paragraph ending in a colon, right before a list, and the list; and such a paragraph saying what a user doing
# something must have, of no condition.
LED_LIST_RE = re.compile(r"<p>(?P<lead>(?:(?!</?p>).)*?:)\s*</p>\s*(?:<div class=\"itemizedlist\">\s*)?"
                         r"<ul\b[^>]*>(?P<items>.*?)</ul>", re.S)
USER_LEAD_RE = re.compile(r"^The user who (?P<deed>[a-z]+(?: [a-z]+)?) an? (?P<thing>[^,:]+?) must have permissions "
                          r"to perform the following (?:[A-Z][A-Za-z]* )?operations?:$")
ITEM_RE = re.compile(r"<li\b[^>]*>(?P<item>.*?)</li>", re.S)
# An item holding one action in code and nothing else.
ACTION_ITEM_RE = re.compile(r"^\s*(?:<p>)?\s*<code class=\"code\">(?P<action>[a-z0-9-]+:[A-Z][A-Za-z0-9]*)</code>\s*"
                            r"(?:</p>)?\s*$", re.S)
TAG_RE = re.compile(r"<[^>]+>")
PARAGRAPH_RE = re.compile(r"<p>(?P<paragraph>(?:(?!</?p>).)*)</p>", re.S)
# A sentence saying a request of an operation changing a setting also needs an action on each thing of a kind.
AUTHORIZES_RE = re.compile(r"(?:^|(?<=\. ))A (?P<operation>[A-Z][A-Za-z0-9]+) call that changes the "
                           r"(?P<setting>[a-z][a-z ]*?) also authorizes (?P<action>[a-z0-9-]+:[A-Z][A-Za-z0-9]+) on "
                           r"each (?P<each>[a-z][a-z ]*?)\.")
# A sentence saying a policy names what a deed acts on by wildcards alone.
WILDCARDS_RE = re.compile(r"(?:^|\. )Only wildcards \(\*\) are supported\.")


def text(fragment: str) -> str:
    """A paragraph of a page as its text reads: its inline tags dropped, nothing put in their place, as the page shows
    `operation<span>s</span>` as one word, and spaces collapsed."""
    return re.sub(r"\s+", " ", html.unescape(TAG_RE.sub("", fragment))).strip()


def action_lists(page: str, url: str) -> list[dict]:
    """Each list of the page whose items are each one action, with the paragraph leading it and the page, and the deed
    and the thing a paragraph saying what a user doing something must have names."""
    found = []
    for listed in LED_LIST_RE.finditer(page):
        items = [ACTION_ITEM_RE.match(item.group("item")) for item in ITEM_RE.finditer(listed.group("items"))]
        if items and all(items):
            lead = text(listed.group("lead"))
            user = USER_LEAD_RE.match(lead)
            found.append({"page": url, "lead": lead, **(user.groupdict() if user else {}),
                          "actions": [item.group("action") for item in items]})
    return found


def authorizing_sentences(page: str, url: str) -> list[dict]:
    """Each sentence of the page saying a request of an operation changing a setting also needs an action on each
    thing of a kind, with what it names and the page."""
    return [{"page": url, "sentence": found.group(0).removeprefix(". "), **found.groupdict()}
            for found in (match for paragraph in PARAGRAPH_RE.finditer(page)
                          for match in AUTHORIZES_RE.finditer(text(paragraph.group("paragraph"))))]


def wildcard_paragraphs(page: str, url: str) -> list[dict]:
    """Each paragraph of the page saying only wildcards are supported, with the page."""
    return [{"page": url, "paragraph": paragraph} for paragraph in
            (text(found.group("paragraph")) for found in PARAGRAPH_RE.finditer(page)) if WILDCARDS_RE.search(paragraph)]


def build(guides: Mapping[str, Mapping[str, str]]) -> dict:
    return {
        "_source": {
            "pages": [guide + "toc-contents.json" for namespace in sorted(guides) for guide in GUIDES[namespace]],
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each list of every page of the namespace's user guides whose items are each one action, with the "
                    "paragraph leading it, ending in a colon, and the page, and the deed and the thing of a paragraph "
                    "saying what a user doing something must have; each sentence saying a request of an "
                    "operation changing a setting also authorizes an action on each thing of a kind, with what it "
                    "names; and each paragraph saying only wildcards are supported, with its page; copied as they "
                    "stand.",
        },
        "namespaces": {namespace: {"lists": [found for url, page in sorted(by_url.items())
                                             for found in action_lists(page, url)],
                                   "sentences": [found for url, page in sorted(by_url.items())
                                                 for found in authorizing_sentences(page, url)],
                                   "wildcards": [found for url, page in sorted(by_url.items())
                                                 for found in wildcard_paragraphs(page, url)]}
                       for namespace, by_url in sorted(guides.items())},
    }


def fetch_all(fetch: Callable[[str], str] = fetch_url) -> dict[str, dict[str, str]]:
    """Each granted namespace's guides' pages by URL, every page their tables of contents list."""
    guides: dict[str, dict[str, str]] = {}
    for namespace, listed in GUIDES.items():
        urls = [url for guide in listed for url in guide_pages(fetch(guide + "toc-contents.json"), guide)]
        with ThreadPoolExecutor(max_workers=8) as pool:
            guides[namespace] = dict(zip(urls, pool.map(fetch, urls), strict=True))
    return guides


def stale(vendored: Mapping, guides: Mapping[str, Mapping[str, str]]) -> bool:
    """Whether the guides now give something other than the vendored file, its date aside."""
    built = build(guides)
    return any(vendored.get(key) != built[key] for key in built if key != "_source")


def main(argv: list[str] | None = None, fetch: Callable[[str], str] = fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the guides")
    args = parser.parse_args(argv)
    try:
        guides = fetch_all(fetch)
    except OSError as e:
        print(f"error: could not read the user guides ({e})", file=sys.stderr)
        return 2
    if args.verify:
        if stale(json.loads(OUTPUT.read_text(encoding="utf-8")), guides):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the user guides do: run "
                  f"tools/aws/fetch_guide_permissions.py and then make iam-authorized-actions-sync", file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the user guides")
        return 0
    built = build(guides)
    OUTPUT.write_text(json.dumps(built, indent=1) + "\n", encoding="utf-8")
    count = sum(len(entry["lists"]) for entry in built["namespaces"].values())
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({count} lists over {len(built['namespaces'])} namespaces)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
