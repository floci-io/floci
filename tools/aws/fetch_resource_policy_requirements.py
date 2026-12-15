#!/usr/bin/env python3
"""Vendor the resource types whose own policy must allow a request, which identity policies cannot grant without it,
those whose grants allow their grantees, and the permissions a type's policy does not give, into
src/main/resources/aws/resource-policy-requirements.json, which the IAM enforcement reads.

Within one account a request is allowed when either the caller's identity policies or the resource's policy allow it
(IAM User Guide, "Policy evaluation logic"). A KMS key is the exception, as its developer guide's "Key policies in AWS
KMS" page says in the paragraph this script copies as it stands:

    Unless the key policy explicitly allows it, you cannot use IAM policies to allow access to a KMS key. Without
    permission from the key policy, IAM policies that allow permissions have no effect.

    https://docs.aws.amazon.com/kms/latest/developerguide/key-policies.html

AWS's emulator evaluation suite asserts the same against real AWS, a user whose identity policy alone allows
kms:Encrypt being refused "because no resource-based policy allows the kms:Encrypt action" until the key policy
delegates the action to the account (behavioral/iam__kms).

A grant on a KMS key allows its grantee what neither policy does, as the guide's "Grants in AWS KMS" page says:

    When you create a grant for a KMS key, the grant allows the grantee principal to call the specified grant
    operations on the KMS key provided that all conditions specified in the grant are met.

    https://docs.aws.amazon.com/kms/latest/developerguide/grants.html

and one permission is not the key policy's to give, as its "Retiring and revoking grants" page says, the grant itself
naming who may retire it:

    Principals specified in the grant can retire a grant without the kms:RetireGrant permission. [...] The
    kms:RetireGrant permission is not effective in a key policy or resource control policy.

    https://docs.aws.amazon.com/kms/latest/developerguide/grant-delete.html

Each page is granted for the one resource type it speaks of, by the namespace and type the Service Reference names it
with, which the IAM request resources table must give an ARN format; a permission a page says the type's policy does
not give is read from its sentence, and must be one the table has an operation of that type's ask for. A page whose
paragraph no longer says every sentence is refused rather than read short. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_resource_policy_requirements.py           # rewrite the vendored file
    python3 tools/aws/fetch_resource_policy_requirements.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import html
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_eks_conditions import fetch_url

REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "src/main/resources/aws/resource-policy-requirements.json"
# The Service Reference's ARN formats, which a granted type must have one of.
REQUEST_RESOURCES = REPO_ROOT / "src/main/resources/aws/iam-request-resources.json"
KEY_POLICIES = "https://docs.aws.amazon.com/kms/latest/developerguide/key-policies.html"
GRANTS = "https://docs.aws.amazon.com/kms/latest/developerguide/grants.html"
RETIRING = "https://docs.aws.amazon.com/kms/latest/developerguide/grant-delete.html"
# The sections of the output: the types whose own policy must allow a request, the types whose grants allow their
# grantees, and the permissions a type's policy does not give.
REQUIREMENTS, GRANTED, NOT_EFFECTIVE = "requirements", "grants", "notEffective"
# Each page, granted for the one type its paragraph speaks of, in the section it speaks to, with the sentences that
# paragraph must say.
PAGES = {
    KEY_POLICIES: {
        "section": REQUIREMENTS,
        "namespace": "kms",
        "resourceType": "key",
        "says": (
            "Unless the key policy explicitly allows it, you cannot use IAM policies to allow access to a KMS key.",
            "Without permission from the key policy, IAM policies that allow permissions have no effect.",
        ),
    },
    GRANTS: {
        "section": GRANTED,
        "namespace": "kms",
        "resourceType": "key",
        "says": (
            "When you create a grant for a KMS key, the grant allows the grantee principal to call the specified "
            "grant operations on the KMS key provided that all conditions specified in the grant are met.",
        ),
    },
    RETIRING: {
        "section": NOT_EFFECTIVE,
        "namespace": "kms",
        "resourceType": "key",
        "says": (
            "Principals specified in the grant can retire a grant without the kms:RetireGrant permission.",
            "The kms:RetireGrant permission is not effective in a key policy or resource control policy.",
        ),
    },
}
SOURCES = tuple(PAGES)
# What --verify compares, the file's date aside.
FIELDS = (REQUIREMENTS, GRANTED, NOT_EFFECTIVE)
PARAGRAPH = re.compile(r"<p>(.*?)</p>", re.S)
# The sentence of a page saying which permission a type's policy does not give.
NOT_EFFECTIVE_SENTENCE = re.compile(r"^The (\S+:\S+) permission is not effective in a ")


def text(fragment: str) -> str:
    """A fragment of the page as text: tags dropped, spaces collapsed and none left before a stop."""
    plain = re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", " ", fragment))).strip()
    return re.sub(r" ([.,)])", r"\1", plain).replace("( ", "(")


def paragraph(url: str, page: str, says: tuple[str, ...]) -> str:
    """The one paragraph of the page saying every one of `says`."""
    found = [words for words in (text(body) for body in PARAGRAPH.findall(page)) if all(said in words for said in says)]
    if len(found) != 1:
        raise ValueError(f"{url} says {list(says)} in {len(found)} paragraphs, not one: its wording changed")
    return found[0]


def formats(document: dict) -> dict[str, dict[str, str]]:
    return document.get("arnFormats", {})


def not_effective_action(url: str, says: tuple[str, ...], resource_type: str, request_resources: dict) -> str:
    """The permission `says` gives as one the type's policy does not give, which must be one the IAM request resources
    table has an operation of `resource_type` ask for."""
    actions = [found.group(1) for found in map(NOT_EFFECTIVE_SENTENCE.match, says) if found]
    if len(actions) != 1:
        raise ValueError(f"{url} names {len(actions)} permissions a policy does not give, not one")
    operation = request_resources.get("operations", {}).get(actions[0], {})
    if resource_type not in operation.get("types", []):
        raise ValueError(f"{url} says {actions[0]} is not effective in a policy of {resource_type}, which no "
                         f"operation the IAM request resources table has asks {actions[0]} on")
    return actions[0]


def build(fetch, request_resources: dict | None = None) -> dict:
    if request_resources is None:
        request_resources = json.loads(REQUEST_RESOURCES.read_text(encoding="utf-8"))
    known = formats(request_resources)
    sections: dict[str, list[dict]] = {section: [] for section in FIELDS}
    for url, grant in PAGES.items():
        namespace, resource_type = grant["namespace"], grant["resourceType"]
        if resource_type not in known.get(namespace, {}):
            raise ValueError(f"{url} is granted for {namespace}'s {resource_type}, which the IAM request resources "
                             f"table gives no ARN format")
        entry = {
            "namespace": namespace,
            "resourceType": resource_type,
            "page": url,
            "paragraph": paragraph(url, fetch(url), grant["says"]),
            "says": list(grant["says"]),
        }
        if grant["section"] == NOT_EFFECTIVE:
            entry["action"] = not_effective_action(url, grant["says"], resource_type, request_resources)
        sections[grant["section"]].append(entry)
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "By the Service Reference's namespace and type, with the paragraph of the AWS page saying so, "
                    "copied as it stands: each resource type whose own policy must allow a request, which identity "
                    "policies cannot grant without it within the account either (requirements); each whose grants "
                    "allow their grantees what policies do not (grants); and each permission a type's policy does "
                    "not give (notEffective).",
        },
        **sections,
    }


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "the AWS pages", None,
                                lambda built: ", ".join(f"{len(built[section])} {section}" for section in FIELDS))


if __name__ == "__main__":
    sys.exit(main())
