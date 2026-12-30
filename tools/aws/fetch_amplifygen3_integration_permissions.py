#!/usr/bin/env python3
"""Vendor what the AWS Amplify user guide says each first-party integration lets an app do, into
tools/aws/sources/amplifygen3-integration-permissions.json, a source of the IAM tables.

An app in the scoped permission mode runs with a session policy of "Actions that each connected integration needs, on
that integration's resource" (https://docs.aws.amazon.com/amplify/latest/userguide/add-IAM-roles.html), and the page of
each integration gives those actions, in a sentence or in a sentence and its list:

    The integration grants your app s3:GetObject, s3:PutObject, s3:DeleteObject, and s3:ListBucket on the bucket and
    the objects in it.
    The integration grants your app dsql:DbConnectAdmin on the cluster when it connects as admin, or dsql:DbConnect
    when it connects as another database user.
    The integration grants your app the following permissions: [...] bedrock:ListFoundationModels, [...] on all
    resources, so that your app can look up models.

This script reads every page the guide's table of contents lists and copies, for each page with that sentence, each
run of actions with the words on what they are for. `anywhere` is whether those words are "on all resources"; `user`
is the database user they name in code, and `otherUser` whether they name another one than that. A page giving the
sentence in a form without actions, or actions of two services, is refused, so a reworded page fails rather than
leaving out a permission. Nothing in the output is written by hand, and the generator reads it against the Service
Reference's actions.

Run from anywhere in the repo:
    python3 tools/aws/fetch_amplifygen3_integration_permissions.py           # rewrite the vendored file
    python3 tools/aws/fetch_amplifygen3_integration_permissions.py --verify  # online: the file still says what they do
"""
from __future__ import annotations

import re
import sys
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_bedrock_guardrail_conditions import inline
from fetch_bedrock_reranking_permissions import ITEM_RE
from fetch_eks_conditions import fetch_url
from fetch_sns_source_keys import guide_pages

GUIDE = "https://docs.aws.amazon.com/amplify/latest/userguide/"
CONTENTS = f"{GUIDE}toc-contents.json"
REPO_ROOT = Path(__file__).resolve().parents[2]
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
OUTPUT = REPO_ROOT / "tools/aws/sources/amplifygen3-integration-permissions.json"
# What --verify compares, the file's date aside.
FIELDS = ("integrations",)

GRANTS = "The integration grants your app "
# The sentence with what follows it up to the next heading, where its list is.
GRANTS_RE = re.compile(rf"<p>\s*{GRANTS}(?P<sentence>.*?)</p>(?P<rest>.*?)(?=<h[1-6]|\Z)", re.S)
ACTION = r"<code[^>]*>\s*[a-z0-9-]+:[A-Za-z]+\s*</code>"
# Actions with a comma or `and` between them, and the words up to the next action.
RUN_RE = re.compile(rf"(?P<actions>{ACTION}(?:(?:,|,?\s+and)\s*(?:and\s+)?{ACTION})*)(?P<on>.*?)(?={ACTION}|\Z)", re.S)
ANYWHERE_RE = re.compile(r"^on all resources\b")
USER_RE = re.compile(r"\bconnects as\s+(?:<code[^>]*>(?P<user>[^<]+)</code>)?")


def grants(url: str, page: str) -> list[dict]:
    """The runs of actions of the page's sentence, empty for a page without it."""
    found = []
    for match in GRANTS_RE.finditer(page):
        said = match.group("sentence")
        blocks = [said] if re.search(ACTION, said) else ITEM_RE.findall(match.group("rest"))
        for block in blocks:
            runs = list(RUN_RE.finditer(block))
            if not runs:
                raise ValueError(f"{url} grants an app something without an action: '{inline(block)}'")
            for run in runs:
                on = re.sub(r",? or$|[.,]$", "", inline(run.group("on")).strip())
                user = USER_RE.search(run.group("on"))
                found.append({"actions": re.findall(r"[a-z0-9-]+:[A-Za-z]+", inline(run.group("actions"))), "on": on,
                              **({"anywhere": True} if ANYWHERE_RE.match(on) else {}),
                              **({} if user is None else {"user": user.group("user").strip()} if user.group("user")
                                 else {"otherUser": True})})
        if not blocks:
            raise ValueError(f"{url} says what the integration grants without an action: its layout changed")
    return found


def build(fetch) -> dict:
    integrations = []
    for url in guide_pages(fetch(CONTENTS), GUIDE):
        page = fetch(url)
        given = grants(url, page)
        if not given and GRANTS.strip() in inline(page):
            raise ValueError(f"{url} says what the integration grants in a layout this script does not read")
        services = sorted({action.split(":", 1)[0] for grant in given for action in grant["actions"]})
        if len(services) > 1:
            raise ValueError(f"{url} grants actions of several services, {services}: which the integration is of "
                             f"is not said")
        if given:
            integrations.append({"page": url, "service": services[0], "grants": given})
    if not integrations:
        raise ValueError(f"no page of {GUIDE} says what an integration grants an app: its wording changed")
    return {
        "_source": {
            "pages": [CONTENTS, *(each["page"] for each in integrations)],
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The actions each first-party integration grants an app, from the sentence of its page in the AWS "
                    "Amplify user guide, with the words on what they are for.",
        },
        "integrations": sorted(integrations, key=lambda each: each["service"]),
    }


def fetch_all(fetch=fetch_url) -> dict[str, str]:
    """The guide's table of contents and every page it lists, by URL."""
    contents = fetch(CONTENTS)
    urls = guide_pages(contents, GUIDE)
    with ThreadPoolExecutor(max_workers=8) as readers:
        return {CONTENTS: contents, **dict(zip(urls, readers.map(fetch, urls)))}


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(pages.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, fetch_all, FIELDS, fetch, build,
                                "the AWS Amplify user guide", "iam-authorized-actions-sync",
                                lambda built: f"{len(built['integrations'])} integrations")


if __name__ == "__main__":
    sys.exit(main())
