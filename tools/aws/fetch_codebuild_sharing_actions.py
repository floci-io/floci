#!/usr/bin/env python3
"""Vendor the actions a CodeBuild resource policy may allow on a project and on a report group into
src/main/resources/aws/codebuild-sharing-actions.json, which PutResourcePolicy reads.

PutResourcePolicy refuses a policy "containing action that is not allowed for resource type codebuild:ReportGroup". The
AWS CodeBuild User Guide gives the actions of each type in the policies it shares one with, one for any resource and
one for a resource it names:

    "Action":[
      "codebuild:BatchGetProjects",
      "codebuild:BatchGetBuilds",
      "codebuild:ListBuildsForProject"],
    "Resource":"arn:aws:codebuild:us-west-2:123456789012:project/my-project"

    https://docs.aws.amazon.com/codebuild/latest/userguide/project-sharing.html
    https://docs.aws.amazon.com/codebuild/latest/userguide/report-groups-sharing.html

This script copies the actions of the policies each page puts on a resource, under the type the resource's ARN names. A
page whose policies do not all allow the same actions, or name no resource of CodeBuild's or several types of them, is
refused, so a page laid out otherwise fails rather than leaving an action out. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_codebuild_sharing_actions.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_codebuild_sharing_actions.py --verify  # online: the file still says what they do
"""
from __future__ import annotations

import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_eks_conditions import fetch_url

GUIDE = "https://docs.aws.amazon.com/codebuild/latest/userguide/"
SOURCES = (GUIDE + "project-sharing.md", GUIDE + "report-groups-sharing.md")
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "src/main/resources/aws/codebuild-sharing-actions.json"
# What --verify compares, the file's date aside.
FIELDS = ("actions",)

# The part of a page whose policies PutResourcePolicy takes: the rest are policies of the consumer's own role.
SECTION_RE = re.compile(r"^ ?\*\*To share a [a-z ]+ that you own \(CodeBuild command\)\*\*[^\n]*\n"
                        r"(?P<section>.*?)(?=^#{1,3} |\Z)", re.S | re.M)
JSON_RE = re.compile(r"```json\n(.*?)```", re.S)
RESOURCE_RE = re.compile(r"arn:aws:codebuild:[a-z0-9-]+:[0-9]{12}:(?P<type>[a-z-]+)/.+")


def shared(url: str, page: str) -> tuple[str, list[str]]:
    """The type of the resource the policies of a page share, and the actions each of them allows on it."""
    section = SECTION_RE.search(page)
    if section is None:
        raise ValueError(f"{url} no longer says how to share with put-resource-policy: its layout changed")
    # What a command of AWS RAM answers is given as JSON too, and is no policy.
    policies = [document for document in map(json.loads, JSON_RE.findall(section["section"]))
                if "Statement" in document]
    if not policies:
        raise ValueError(f"{url} gives no policy to put on a resource: its layout changed")
    types, allowed = set(), set()
    for policy in policies:
        for statement in policy["Statement"]:
            resource = RESOURCE_RE.fullmatch(statement["Resource"])
            if resource is not None:
                types.add(resource["type"])
            allowed.add(tuple(sorted(statement["Action"])))
    if len(types) != 1:
        raise ValueError(f"{url} shares resources of {sorted(types)}, not of one type: its policies changed")
    if len(allowed) != 1:
        raise ValueError(f"{url} gives policies allowing different actions: {sorted(allowed)}")
    return types.pop(), list(allowed.pop())


def build(fetch) -> dict:
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The actions the policies the AWS CodeBuild User Guide shares a resource with allow, by the "
                    "resource type of the ARN the policy names.",
        },
        "actions": dict(sorted(shared(url, fetch(url)) for url in SOURCES)),
    }


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "the AWS CodeBuild User Guide", None,
                                lambda built: ", ".join(f"{len(actions)} of a {kind}"
                                                        for kind, actions in built["actions"].items()))


if __name__ == "__main__":
    sys.exit(main())
