#!/usr/bin/env python3
"""Vendor what an IAM role's trust policy is read with when Amazon Redshift assumes it into
src/main/resources/aws/redshift-role-trust.json, which RedshiftRoleCaller reads, from the Amazon Redshift Management
Guide:

- "Restricting access to IAM roles" gives the external ID a database user's statement assumes a role with, the ARN of
  the user, in one format for a cluster and one for a serverless workgroup:

      https://docs.aws.amazon.com/redshift/latest/mgmt/authorizing-redshift-service-database-users.html

- "Restricting an IAM role to an AWS Region" gives the service principal that names a Region:

      https://docs.aws.amazon.com/redshift/latest/mgmt/authorizing-redshift-service-regions.html

- "Cross-service confused deputy prevention" prints the trust policy of a role for a cluster and of one for a
  workgroup, whose aws:SourceArn says which the principal beside it is for:

      https://docs.aws.amazon.com/redshift/latest/mgmt/redshift-iam-authentication-access-control.html

- The serverless page on other services names both principals a role for a workgroup trusts:

      https://docs.aws.amazon.com/redshift/latest/mgmt/serverless-security-other-services.html

A format is copied with each value the page marks as replaceable written ${value}. A page that no longer gives what is
read of it is refused. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_redshift_role_trust.py           # rewrite the vendored file from the guide
    python3 tools/aws/fetch_redshift_role_trust.py --verify  # online: the file still says what the guide does
"""
from __future__ import annotations

import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_eks_conditions import fetch_url, text
from fetch_sns_source_keys import code_text

GUIDE = "https://docs.aws.amazon.com/redshift/latest/mgmt/"
USERS = GUIDE + "authorizing-redshift-service-database-users.html"
REGIONS = GUIDE + "authorizing-redshift-service-regions.html"
CONFUSED_DEPUTY = GUIDE + "redshift-iam-authentication-access-control.html"
SERVERLESS = GUIDE + "serverless-security-other-services.html"
PAGES = (USERS, REGIONS, CONFUSED_DEPUTY, SERVERLESS)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "src/main/resources/aws/redshift-role-trust.json"
FIELDS = ("action", "externalIdMember", "regionalPrincipal", "callers")

CODE_BLOCK_RE = re.compile(r"<pre\b[^>]*>(.*?)</pre>", re.S)
PARAGRAPH_RE = re.compile(r"<p>(.*?)</p>", re.S)
REPLACEABLE_RE = re.compile(r'<code class="replaceable">(.*?)</code>', re.S)
USER_ARN_RE = re.compile(r"The ARN for a database user is in the format: (\S+?)\.?$")
SERVERLESS_USER_ARN_RE = re.compile(r"^For Amazon Redshift Serverless use the following ARN format\. (\S+?)\.?$")
REGIONAL_RE = re.compile(r"Each region in the Service list must be in the following format: (\S+?)\.?$")
BOTH_PRINCIPALS_RE = re.compile(r"make sure that it contains (\S+) and (\S+) as principal service names")


def only(url: str, found: list, what: str):
    """The one thing a page was read for; refused when it gives none, or several that differ."""
    if not found or any(other != found[0] for other in found[1:]):
        raise ValueError(f"{url} gives {len(found)} of {what}, not one: its layout changed")
    return found[0]


def marked(markup: str) -> str:
    """A page's markup with each value it marks as replaceable written ${value}."""
    return REPLACEABLE_RE.sub(lambda value: "${" + text(value.group(1)) + "}", markup)


def formats(page: str) -> list[str]:
    """Each paragraph of a page as its text reads, a value the page marks as replaceable written ${value}."""
    return [text(marked(paragraph)
                 # A code element inside a word would leave a space where its markup was.
                 .replace('<code class="code">', "").replace("</code>", ""))
            for paragraph in PARAGRAPH_RE.findall(page)]


def format_in(url: str, page: str, pattern: re.Pattern, what: str) -> str:
    given = only(url, [found.group(1) for found in map(pattern.search, formats(page)) if found], what)
    if "${" not in given:
        raise ValueError(f"{url} gives {what} as {given}, which marks nothing as replaceable: its markup changed")
    return given


def statements(page: str) -> list[dict]:
    """The statements of each code block of a page that is a policy."""
    found = []
    for block in CODE_BLOCK_RE.findall(page):
        try:
            document = json.loads(code_text(block))
        except json.JSONDecodeError:
            continue
        given = document.get("Statement") if isinstance(document, dict) else None
        found.extend([given] if isinstance(given, dict) else given or [])
    return found


def conditions(statement: dict) -> dict[str, object]:
    """The condition keys of a statement with their values, its operators aside."""
    return {key: value for keys in (statement.get("Condition") or {}).values() for key, value in keys.items()}


def source_principals(page: str) -> dict[str, str]:
    """The service principal of each policy with an aws:SourceArn, by the service of that ARN."""
    found: dict[str, set[str]] = {}
    for statement in statements(page):
        source = conditions(statement).get("aws:SourceArn")
        if source is not None:
            found.setdefault(source.split(":")[2], set()).add(statement["Principal"]["Service"])
    if len(found) != 2 or any(len(principals) != 1 for principals in found.values()):
        raise ValueError(f"{CONFUSED_DEPUTY} gives the source ARNs {found}, not one principal for a cluster and one "
                         "for a workgroup: its layout changed")
    return {service: next(iter(principals)) for service, principals in found.items()}


def external_id_member(page: str) -> str:
    """The request member the condition key of the external ID holds: the key's name after its service prefix."""
    keys = [key for statement in statements(page) for key, value in conditions(statement).items()
            if all(":dbuser:" in arn for arn in (value if isinstance(value, list) else [value]))]
    return only(USERS, keys, "the condition key holding a database user's ARN").split(":", 1)[1]


def build(fetch) -> dict:
    pages = {url: fetch(url) for url in PAGES}
    principals = source_principals(pages[CONFUSED_DEPUTY])
    both = only(SERVERLESS, [set(found.groups()) for found in BOTH_PRINCIPALS_RE.finditer(text(pages[SERVERLESS]))],
                "the principals a role for a workgroup trusts")
    if both != set(principals.values()):
        raise ValueError(f"{SERVERLESS} names the principals {sorted(both)}, {CONFUSED_DEPUTY} "
                         f"{sorted(principals.values())}")
    user_arns = {
        False: format_in(USERS, pages[USERS], USER_ARN_RE, "a database user's ARN"),
        True: format_in(USERS, pages[USERS], SERVERLESS_USER_ARN_RE, "a serverless database user's ARN"),
    }
    callers = {}
    for service, principal in sorted(principals.items()):
        # The database user's ARN is always one of Amazon Redshift's: the service it does not name is Serverless.
        serverless = service != user_arns[False].split(":")[2]
        callers[service] = {"principals": sorted(both) if serverless else [principal],
                            "externalId": user_arns[serverless]}
    actions = [statement["Action"] for url in (USERS, REGIONS, CONFUSED_DEPUTY) for statement in statements(pages[url])
               if "Service" in (statement.get("Principal") or {})]
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "What Amazon Redshift assumes an IAM role with, from its Management Guide: the action its trust "
                    "policies allow, the request member holding the external ID, the service principal naming a "
                    "Region, and, by the service of the cluster's or the workgroup's ARN, the principals a role for "
                    "it trusts and the ARN of a database user its external ID is.",
        },
        "action": only(GUIDE, actions, "the action of its trust policies"),
        "externalIdMember": external_id_member(pages[USERS]),
        "regionalPrincipal": format_in(REGIONS, pages[REGIONS], REGIONAL_RE, "the principal of a Region"),
        "callers": callers,
    }


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, PAGES, FIELDS, fetch, build,
                                "the Amazon Redshift Management Guide", None,
                                lambda built: ", ".join(sorted(built["callers"])))


if __name__ == "__main__":
    sys.exit(main())
