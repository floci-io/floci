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

The S3 user guide's page of 403 errors gives an example message for each Block Public Access setting, the reason it
ends with naming the setting where the setting itself refused the call, and a policy type where the setting made a
policy refuse it:

    BlockPublicAcls - ... For example, when access is denied for a CopyObject request because of the BlockPublicAcls
    setting, you receive the following message:
    An error occurred (AccessDenied) when calling the CopyObject operation:
    User: arn:aws:sts::123456789012:user/MaryMajor is not authorized to
    perform: s3:CopyObject on resource: "arn:aws:s3:::amzn-s3-demo-bucket1/object-name"
    because public ACLs are prevented by the BlockPublicAcls setting in S3 Block Public Access.
    https://docs.aws.amazon.com/AmazonS3/latest/userguide/troubleshoot-403-errors.html

Each of those examples is vendored, by the setting its list item names, with the message as its lines join and the
reason it ends with; a reason worded as one of the IAM user guide's denials by a policy type also gives the policy
type and the denial (`noAllow` or `explicitDeny`), an implicit denial's action as `{action}`.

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
S3_PAGE = "https://docs.aws.amazon.com/AmazonS3/latest/userguide/troubleshoot-403-errors.html"
SOURCES = (PAGE, S3_PAGE)
REPO_ROOT = Path(__file__).resolve().parents[2]
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
OUTPUT = REPO_ROOT / "src/main/resources/aws/iam-access-denied-messages.json"
FIELDS = ("policyTypes", "blockPublicAccess")
EXAMPLE_HEADING_RE = re.compile(r'<h3 id="access-denied-(?P<type>[a-z0-9-]+?)-examples-(?P<denial>implicit|explicit)'
                                r'(?:\.title)?"[^>]*>(?P<heading>.*?)</h3>', re.S)
NEXT_HEADING_RE = re.compile(r"<h[1-3][ >]")
PRE_RE = re.compile(r"<pre[^>]*>(.*?)</pre>", re.S)
IMPLICIT_RE = re.compile(r"^because no (?P<name>.+?) allows the (?P<action>\S+) action$")
EXPLICIT_RE = re.compile(r"^(?P<reason>with an explicit deny in (?:an?|the) (?P<name>.+?))(?:: (?P<arn>arn:\S+))?$")
# What an implicit denial's reason names the refused action by, in place of the example's.
ACTION_PLACEHOLDER = "{action}"
DENIALS = {"implicit": "noAllow", "explicit": "explicitDeny"}
# The S3 page's section of Block Public Access denials, up to the next heading.
BPA_SECTION_RE = re.compile(r'<h3 id="access-denied-bpa-examples"[^>]*>.*?(?=<h[1-3][ >])', re.S)
# A setting's list item: its name in code, then a dash.
BPA_SETTING_RE = re.compile(r'<p>\s*<code class="code">(?P<setting>[A-Z][A-Za-z]+)</code>\s*(?:&ndash;|\u2013)')
# The first line of an example, saying which call failed, as the AWS CLI prints it.
CLI_ERROR_RE = re.compile(r"^An error occurred \(\w+\) when calling the (?P<operation>\w+) operation:$")
# An example message: the caller, the action, the resource where it names one, then the reason.
S3_MESSAGE_RE = re.compile(r'^User: \S+ is not authorized to perform: (?P<action>[a-z0-9-]+:[A-Za-z]+)'
                           r'(?: on resource: "[^"]+")? (?P<reason>(?:because|with) .+)$')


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


def read_block_public_access(page: str) -> dict[str, dict]:
    """Each Block Public Access setting the S3 page gives an example denial of, by the name its list item gives it,
    with the message its example's lines join to and the reason it ends with; where the example says which call
    failed, the operation it calls and the action its message names, as the page's CopyObject example names
    `s3:CopyObject`; a reason worded as a denial by a policy type gives the type and the denial too. A setting with
    two examples, an example of no setting, or a message worded otherwise is refused."""
    section = BPA_SECTION_RE.search(page)
    if section is None:
        raise ValueError(f"{S3_PAGE} has no 'access-denied-bpa-examples' section: its layout changed")
    found: dict[str, dict] = {}
    for block in PRE_RE.finditer(section.group(0)):
        named = list(BPA_SETTING_RE.finditer(section.group(0), 0, block.start()))
        if not named:
            raise ValueError(f"{S3_PAGE} gives an example message under no Block Public Access setting")
        setting = named[-1].group("setting")
        lines = [line.strip() for line in html.unescape(re.sub(r"<[^>]+>", "", block.group(1))).splitlines()]
        lines = [line for line in lines if line]
        failed = CLI_ERROR_RE.match(lines[0]) if lines else None
        message = " ".join(lines[1:] if failed else lines)
        read = S3_MESSAGE_RE.match(message)
        if read is None:
            raise ValueError(f"{S3_PAGE}'s example of {setting} says '{message}', not 'User: <caller> is not "
                             "authorized to perform: <action> [on resource: \"<resource>\"] <reason>'")
        if setting in found:
            raise ValueError(f"{S3_PAGE} gives two example messages of {setting}")
        reason = read.group("reason")
        said = {"message": message, "reason": reason}
        if failed is not None:
            said = {**said, "operation": failed.group("operation"), "action": read.group("action")}
        implicit, explicit = IMPLICIT_RE.match(reason), EXPLICIT_RE.match(reason)
        if implicit is not None:
            start, end = implicit.span("action")
            said = {**said, "reason": reason[:start] + ACTION_PLACEHOLDER + reason[end:],
                    "policyType": implicit.group("name"), "denial": DENIALS["implicit"]}
        elif explicit is not None:
            said = {**said, "policyType": explicit.group("name"), "denial": DENIALS["explicit"]}
        found[setting] = said
    if not found:
        raise ValueError(f"{S3_PAGE} gives no example message of a Block Public Access setting: its layout changed")
    return dict(sorted(found.items()))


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
                    "`namesPolicyArn` saying whether the line names one. `blockPublicAccess` gives each example "
                    "of the S3 user guide's 403 page of a denial by a Block Public Access setting, by the setting, "
                    "with its message and the reason it ends with, the operation it calls and the action its "
                    "message names where the example says which call failed, and, where the reason is a denial by a "
                    "policy type, the type and the denial, an implicit denial's action as `{action}`.",
        },
        "policyTypes": read_policy_types(fetch(PAGE)),
        "blockPublicAccess": read_block_public_access(fetch(S3_PAGE)),
    }


def fetch_all(fetch=fetch_url) -> dict[str, str]:
    """The troubleshooting pages, by URL."""
    return {url: fetch(url) for url in SOURCES}


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    """Whether the page now gives something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(pages.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "the IAM and S3 user guides' access denied troubleshooting pages", None,
                                lambda built: f"{len(built['policyTypes'])} policy types, "
                                              f"{len(built['blockPublicAccess'])} Block Public Access settings")


if __name__ == "__main__":
    sys.exit(main())
