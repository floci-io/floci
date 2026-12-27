#!/usr/bin/env python3
"""Vendor what the Amazon Managed Service for Prometheus user guide says a scraper's managed Kafka exporter needs from
the Amazon MSK cluster's policy into tools/aws/sources/aps-kafka-exporter-access.json, a source of the IAM tables.

AMP's managed Kafka exporter connects to the cluster as the scraper's service-linked role, and the cluster's policy
decides what it may read. Neither the Service Reference nor botocore says which actions that takes or on what. The
guide's "Collect Amazon MSK consumer-group metrics" page does:

    The scraper needs permission to connect to your cluster and to read its topic and consumer-group metadata. Add an
    Amazon MSK cluster policy that allows the scraper's service-linked role the following actions:

    https://docs.aws.amazon.com/prometheus/latest/userguide/prom-msk-kafka-exporter.html

This script copies, each with the sentence or the example saying it:

- the request member a scraper names the cluster in, and that member's member naming the cluster ("For an Amazon MSK
  cluster, provide a kafkaConfiguration with the clusterArn of the cluster");
- each action the page lists, with what it is on, as the page words it ("kafka-cluster:DescribeTopic on its topics");
- the resource the page's policy example gives each action in its statement, an example ARN;
- the clusters that do not accept a cluster policy with actions of a namespace, and that namespace ("Serverless
  clusters do not accept cluster policies with kafka-cluster actions").

A page in any other form is refused, so a reworded page fails rather than dropping a check. Nothing in the output is
written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_aps_kafka_exporter_access.py           # rewrite the vendored file
    python3 tools/aws/fetch_aps_kafka_exporter_access.py --verify  # online: the file still says what the page does
"""
from __future__ import annotations

import json
import re
import sys
from datetime import datetime, timezone
from functools import partial
from pathlib import Path

import vendored_sources
from fetch_aps_kms_permissions import code, fetch_url, one as guide_one, section as guide_section
from regen_aps_prometheus_apis import inline_text

PAGE = "https://docs.aws.amazon.com/prometheus/latest/userguide/prom-msk-kafka-exporter.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/aps-kafka-exporter-access.json"

# The page's sections this script reads, by the id of their headings.
PREREQUISITES_SECTION = "prom-msk-kafka-exporter-prerequisites"
CREATE_SECTION = "prom-msk-kafka-exporter-create"
ACCESS_SECTION = "prom-msk-kafka-exporter-access"
POLICY_SECTION = "prom-msk-kafka-exporter-access-role"

# The request member naming the cluster, and its member that names it by ARN.
EXPORTER_RE = re.compile(r"^For an Amazon MSK cluster, provide an? (?P<member>[a-z][A-Za-z]*) with the "
                         r"(?P<clusterMember>[a-z][A-Za-z]*) of (?P<cluster>the cluster)\.$")
# The sentence introducing the list of actions.
ACCESS_RE = re.compile(r"^Add an Amazon MSK cluster policy that allows the scraper's service-linked role the following "
                       r"actions:$")
# One item of that list: an action, and what it is on.
GRANT_RE = re.compile(r"^(?P<action>[a-z][a-z0-9-]*:[A-Z][A-Za-z]*) on (?P<on>[a-z][a-z ]*[a-z])$")
# The clusters that refuse a cluster policy with actions of a namespace.
REFUSED_RE = re.compile(r"^(?P<clusters>[A-Z][a-z]+) clusters do not accept cluster policies with "
                        r"(?P<namespace>[a-z][a-z0-9-]*) actions\.$")
SENTENCE_RE = re.compile(r"(?<=[.:])\s+(?=[A-Z])")


def sentences(fragment: str) -> list[str]:
    """Each sentence of a fragment's paragraphs, those of its list items too."""
    return [sentence for paragraph in re.findall(r"<p\b[^>]*>(.*?)</p>", fragment, re.S)
            for sentence in SENTENCE_RE.split(inline_text(paragraph))]


# The page's sections and the one sentence saying a thing, read as the AMP user guide's KMS fetcher reads its page.
section = partial(guide_section, url=PAGE)
one = partial(guide_one, url=PAGE, split=sentences)


def exporter(page: str) -> dict:
    """The request member a scraper names an Amazon MSK cluster in, its member naming the cluster, and the words the
    page names the cluster with, with the sentence saying so."""
    match, sentence = one(section(page, CREATE_SECTION), EXPORTER_RE, "the member naming the cluster")
    return {"member": match.group("member"), "clusterMember": match.group("clusterMember"),
            "cluster": match.group("cluster"), "sentence": sentence}


def access(page: str) -> dict:
    """Each action the page lists for the scraper's service-linked role, in the page's order, with what it is on in
    the page's words, and the sentence introducing the list. A list that is not the one after that sentence, an item
    that is not an action and what it is on, or an action listed twice, is refused."""
    fragment = section(page, ACCESS_SECTION)
    _, sentence = one(fragment, ACCESS_RE, "the actions the scraper's role needs")
    lists = re.findall(r"<ul\b[^>]*>(.*?)</ul>", fragment, re.S)
    if len(lists) != 1:
        raise ValueError(f"{PAGE} gives {len(lists)} lists of the actions the scraper's role needs, not one: its "
                         f"layout changed")
    grants = []
    for item in re.findall(r"<li\b[^>]*>(.*?)</li>", lists[0], re.S):
        match = GRANT_RE.fullmatch(inline_text(item))
        if match is None:
            raise ValueError(f"{PAGE} lists {inline_text(item)!r} among the actions the scraper's role needs, not an "
                             f"action and what it is on: its wording changed")
        grants.append({"action": match.group("action"), "on": match.group("on")})
    actions = [grant["action"] for grant in grants]
    if not actions or len(set(actions)) != len(actions):
        raise ValueError(f"{PAGE} lists the actions {actions}, not each once: its layout changed")
    return {"sentence": sentence, "grants": grants}


def policy(page: str) -> list[dict]:
    """Each statement of the page's policy granting one scraper, in its order: its action and the example ARN of its
    resource. A policy that is not JSON, or a statement that does not allow one action on one resource, is refused."""
    blocks = [code(block) for block in re.findall(r"<pre\b[^>]*>(.*?)</pre>", section(page, POLICY_SECTION), re.S)]
    documents = []
    for block in blocks:
        try:
            documents.append(json.loads(block))
        except ValueError:
            # The section's other code block is a command, not a policy.
            continue
    if len(documents) != 1 or not isinstance(documents[0], dict) \
            or not isinstance(documents[0].get("Statement"), list):
        raise ValueError(f"{PAGE} gives {len(documents)} policies granting one scraper, not one with its statements: "
                         f"its layout changed")
    statements = []
    for statement in documents[0]["Statement"]:
        if not isinstance(statement, dict) or statement.get("Effect") != "Allow" \
                or not isinstance(statement.get("Action"), str) or not isinstance(statement.get("Resource"), str):
            raise ValueError(f"{PAGE} gives a statement granting one scraper that does not allow one action on one "
                             f"resource: its layout changed")
        statements.append({"action": statement["Action"], "resource": statement["Resource"]})
    return statements


def refused(page: str) -> dict:
    """The clusters that do not accept a cluster policy with actions of a namespace, in the page's words, and that
    namespace, with the sentence saying so."""
    match, sentence = one(section(page, PREREQUISITES_SECTION), REFUSED_RE, "the clusters refusing a cluster policy")
    return {"clusters": match.group("clusters"), "namespace": match.group("namespace"), "sentence": sentence}


def build(page: str) -> dict:
    built = {
        "_source": {
            "page": PAGE,
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The page's member naming the Amazon MSK cluster a scraper's managed Kafka exporter reads, the "
                    "actions the scraper's service-linked role needs with what each is on, the resource the page's "
                    "policy example gives each, and the clusters that refuse a cluster policy with actions of a "
                    "namespace, as they stand, with what each names.",
        },
        "exporter": exporter(page),
        "access": access(page),
        "policy": policy(page),
        "refused": refused(page),
    }
    listed = [grant["action"] for grant in built["access"]["grants"]]
    granted = [statement["action"] for statement in built["policy"]]
    if listed != granted:
        raise ValueError(f"{PAGE} lists the actions {listed} but its policy grants {granted}: its wording changed")
    return built


# What --verify compares, the file's date aside.
FIELDS = ("exporter", "access", "policy", "refused")


def stale(vendored: dict, page: str) -> bool:
    """Whether the page now gives something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(page), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, (PAGE,), FIELDS, fetch,
                                lambda read: build(read(PAGE)), PAGE, "iam-authorized-actions-sync",
                                lambda built: f"{len(built['access']['grants'])} actions")


if __name__ == "__main__":
    sys.exit(main())
