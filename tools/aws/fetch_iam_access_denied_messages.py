#!/usr/bin/env python3
"""Vendor the policy types an access denied message names, as the IAM user guide words them, into
src/main/resources/aws/iam-access-denied-messages.json, which AccessDeniedMessages reads.

Botocore and the Service Reference say nothing of the wording of an access denied message; the IAM user guide's
troubleshooting page gives an example of each, one heading per policy type and denial, its message ending with the
policy type that refused the call:

    Access denied due to a VPC endpoint policy - implicit denial
    User: arn:aws:iam::123456789012:user/MaryMajor is not authorized to perform: codecommit:ListRepositories
    because no VPC endpoint policy allows the codecommit:ListRepositories action

    Access denied due to a VPC endpoint policy - explicit denial
    User: arn:aws:iam::123456789012:user/John is not authorized to perform: codedeploy:ListDeployments
    on resource: arn:aws:codedeploy:us-east-1:123456789012:deploymentgroup:*
    with an explicit deny in a VPC endpoint policy
    https://docs.aws.amazon.com/IAM/latest/UserGuide/troubleshoot_access-denied.html

Every example the page gives is vendored, by the policy type its heading's id names, with the type's name as the last
line of its message words it, and, for each denial, the reason that line gives: an implicit denial's with the action
as `{action}`, and an explicit denial's without the ARN of the denying policy, and whether it names one.

Run from anywhere in the repo:
    python3 tools/aws/fetch_iam_access_denied_messages.py           # rewrite the vendored file
    python3 tools/aws/fetch_iam_access_denied_messages.py --verify  # online: the vendored file matches the page
"""
from __future__ import annotations

import html
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_eks_conditions import fetch_url

PAGE = "https://docs.aws.amazon.com/IAM/latest/UserGuide/troubleshoot_access-denied.html"
SOURCES = (PAGE,)
REPO_ROOT = Path(__file__).resolve().parents[2]
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
OUTPUT = REPO_ROOT / "src/main/resources/aws/iam-access-denied-messages.json"
FIELDS = ("policyTypes",)
EXAMPLE_HEADING_RE = re.compile(r'<h3 id="access-denied-(?P<type>[a-z0-9-]+?)-examples-(?P<denial>implicit|explicit)'
                                r'(?:\.title)?"[^>]*>(?P<heading>.*?)</h3>', re.S)
NEXT_HEADING_RE = re.compile(r"<h[1-3][ >]")
PRE_RE = re.compile(r"<pre[^>]*>(.*?)</pre>", re.S)
IMPLICIT_RE = re.compile(r"^because no (?P<name>.+?) allows the (?P<action>\S+) action$")
EXPLICIT_RE = re.compile(r"^(?P<reason>with an explicit deny in (?:an?|the) (?P<name>.+?))(?:: (?P<arn>arn:\S+))?$")
# What an implicit denial's reason names the refused action by, in place of the example's.
ACTION_PLACEHOLDER = "{action}"
DENIALS = {"implicit": "noAllow", "explicit": "explicitDeny"}


def text(fragment: str) -> str:
    """The text of an HTML fragment, its whitespace collapsed."""
    return re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", " ", fragment))).strip()


def example_message(page: str, start: int) -> str:
    """The last line of the example message the first preformatted block after `start` gives, before the next
    heading; refused when the heading gives none."""
    end = NEXT_HEADING_RE.search(page, start)
    block = PRE_RE.search(page, start, end.start() if end else len(page))
    if block is None:
        raise ValueError(f"{PAGE} gives no example message under a heading at {start}: its layout changed")
    lines = [line.strip() for line in html.unescape(re.sub(r"<[^>]+>", "", block.group(1))).splitlines()]
    lines = [line for line in lines if line]
    if not lines:
        raise ValueError(f"{PAGE} gives an empty example message under a heading at {start}")
    return lines[-1]


def read_denial(policy_type: str, denial: str, message: str) -> tuple[str, dict]:
    """The name the last line of an example message gives the policy type that refused the call, and the reason it
    gives: an implicit denial's with the action as the placeholder, an explicit denial's without the ARN of the denying
    policy, and whether it names one."""
    if denial == "implicit":
        found = IMPLICIT_RE.match(message)
        if found is None:
            raise ValueError(f"{PAGE}'s implicit denial example of {policy_type} ends '{message}', not 'because no "
                             "<policy type> allows the <action> action': it was reworded")
        start, end = found.span("action")
        return found.group("name"), {"message": message,
                                     "reason": message[:start] + ACTION_PLACEHOLDER + message[end:]}
    found = EXPLICIT_RE.match(message)
    if found is None:
        raise ValueError(f"{PAGE}'s explicit denial example of {policy_type} ends '{message}', not 'with an explicit "
                         "deny in <article> <policy type>': it was reworded")
    return found.group("name"), {"message": message, "reason": found.group("reason"),
                                 "namesPolicyArn": found.group("arn") is not None}


def read_policy_types(page: str) -> dict[str, dict]:
    """Each policy type the page gives an example denial of, by the name its headings' ids give it, with the name the
    last line of each example message gives it and, under `noAllow` and `explicitDeny`, the heading and what that line
    says; a type whose two examples name it differently is refused."""
    types: dict[str, dict] = {}
    for heading in EXAMPLE_HEADING_RE.finditer(page):
        policy_type, denial = heading.group("type"), DENIALS[heading.group("denial")]
        name, said = read_denial(policy_type, heading.group("denial"), example_message(page, heading.end()))
        said["heading"] = text(heading.group("heading"))
        entry = types.setdefault(policy_type, {"name": name})
        if entry["name"] != name:
            raise ValueError(f"{PAGE}'s examples of {policy_type} name it '{entry['name']}' and '{name}'")
        if denial in entry:
            raise ValueError(f"{PAGE} gives two {heading.group('denial')} denial examples of {policy_type}")
        entry[denial] = said
    if not types:
        raise ValueError(f"{PAGE} gives no access denied example under an 'access-denied-<type>-examples-<denial>' "
                         "heading: its layout changed")
    return dict(sorted(types.items()))


def build(fetch) -> dict:
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Every access denied example of the IAM user guide's troubleshooting page, by the policy type "
                    "its heading's id names, with the name the last line of its message gives the type; and under "
                    "`noAllow`, an implicit denial, and `explicitDeny`, an explicit one, the heading, that line, and "
                    "the reason it gives: the refused action as `{action}`, and the denying policy's ARN left out, "
                    "`namesPolicyArn` saying whether the line names one.",
        },
        "policyTypes": read_policy_types(fetch(PAGE)),
    }


def fetch_all(fetch=fetch_url) -> dict[str, str]:
    """The troubleshooting page, by URL."""
    return {url: fetch(url) for url in SOURCES}


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    """Whether the page now gives something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(pages.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "the IAM user guide's access denied troubleshooting page", None,
                                lambda built: f"{len(built['policyTypes'])} policy types")


if __name__ == "__main__":
    sys.exit(main())
