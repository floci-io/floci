#!/usr/bin/env python3
"""Vendor the permissions the Instance Scheduler on AWS implementation guide says a request was refused for into
tools/aws/sources/instance-scheduler-permissions.json, a source of the IAM tables.

The Service Reference lists rds:CreateDBSnapshot among the actions StopDBInstance is authorized by, without saying
when it is checked, and botocore does not say it either. The guide's troubleshooting page does, for a scheduler asked
to snapshot an instance before it stops it:

    Problem: RDS Instances not stopping when Create RDS Snapshots is Enabled

    RDS Instances are not being stopped and the solution's scheduler logs are reporting (AccessDenied) errors when
    calling the StopDBInstance operation due to not having rds:CreateDBSnapshot permission.

    https://docs.aws.amazon.com/solutions/latest/instance-scheduler-on-aws/troubleshooting.html

This script copies each problem of the page reporting AccessDenied errors as it stands, its heading and its paragraph,
with the operation the paragraph says was refused and the action it says was missing. A paragraph reporting
AccessDenied in any other wording is refused, so a reworded page fails rather than dropping a check. Nothing in the
output is written by hand, and the generators read it against the Service Reference's authorized actions and
botocore's requests.

Run from anywhere in the repo:
    python3 tools/aws/fetch_instance_scheduler_permissions.py           # rewrite the vendored file
    python3 tools/aws/fetch_instance_scheduler_permissions.py --verify  # online: the file still says it
"""
from __future__ import annotations

import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_secretsmanager_required_permissions import body, fetch_url, text

PAGE = "https://docs.aws.amazon.com/solutions/latest/instance-scheduler-on-aws/troubleshooting.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
OUTPUT = REPO_ROOT / "tools/aws/sources/instance-scheduler-permissions.json"
FIELDS = ("refusals",)

# A problem's heading and what follows it up to the next heading.
PROBLEM_RE = re.compile(r'<h3 id="problem-[^"]*">(?P<heading>.*?)</h3>(?P<body>.*?)(?=<h3\b|$)', re.S)
DENIED_RE = re.compile(r"\bAccessDenied\b")
REFUSED_RE = re.compile(r"\(AccessDenied\) errors when calling the (?P<operation>[A-Z][A-Za-z]+) operation due to not "
                        r"having (?P<action>[a-z0-9-]+:[A-Z][A-Za-z]+) permission\.")


def read_refusals(page: str) -> list[dict]:
    """Each problem reporting AccessDenied errors, its heading and paragraph as they stand, with the operation refused
    and the action missing."""
    found = []
    for problem in PROBLEM_RE.finditer(body(page)):
        for paragraph in re.findall(r"<p>(.*?)</p>", problem.group("body"), re.S):
            said = text(paragraph)
            if not DENIED_RE.search(said):
                continue
            matched = REFUSED_RE.search(said)
            if matched is None:
                raise ValueError(f"{PAGE} says '{said}', which reports AccessDenied in no wording it used: its "
                                 f"wording changed")
            found.append({"problem": text(problem.group("heading")), "paragraph": said,
                          "operation": matched.group("operation"), "action": matched.group("action")})
    if not found:
        raise ValueError(f"{PAGE} reports no request refused for a permission: its layout or wording changed")
    return found


def build(fetch) -> dict:
    return {
        "_source": {
            "pages": [PAGE],
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each problem of the troubleshooting page reporting AccessDenied errors, its heading and "
                    "paragraph copied as they stand, with the operation the paragraph says was refused and the action "
                    "it says was missing.",
        },
        "refusals": read_refusals(fetch(PAGE)),
    }


def fetch_all(fetch=fetch_url) -> dict[str, str]:
    """The troubleshooting page, by URL."""
    return {PAGE: fetch(PAGE)}


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    """Whether the page now gives something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(pages.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, (PAGE,), FIELDS, fetch, build,
                                "the Instance Scheduler on AWS implementation guide", "iam-authorized-actions-sync",
                                lambda built: f"{len(built['refusals'])} refusals")


if __name__ == "__main__":
    sys.exit(main())
