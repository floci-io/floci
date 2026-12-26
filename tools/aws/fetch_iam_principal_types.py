#!/usr/bin/env python3
"""Vendor the principal types a policy's Principal or NotPrincipal may name into
tools/aws/sources/iam-principal-types.json, the source of src/main/resources/aws/iam-principal-types.json.

Neither the Service Reference nor botocore lists them. The IAM User Guide's grammar of the JSON policy language does,
in the rule for an entry of a principal map:

    <principal_map_entry> = ("AWS" | "Federated" | "Service" | "CanonicalUser") :
        [<principal_id_string>, <principal_id_string>, ...]

    https://docs.aws.amazon.com/IAM/latest/UserGuide/reference_policies_grammar.html

This script copies that rule with the types it names, in its order. A rule in any other form, or given other than
once, is refused, so a reworded page fails rather than dropping a type.

It also copies which principals a policy names by an ARN that IAM resolves when the policy is saved, which the user
guide's page on the Principal element says for each, beside the form it gives the principal in:

    "Principal": { "AWS": "arn:aws:iam::AWS-account-ID:role/role-name" }
    ... If your Principal element in a role trust policy contains an ARN that points to a specific IAM role, then that
    ARN transforms to the role's unique principal ID when you save the policy.

    https://docs.aws.amazon.com/IAM/latest/UserGuide/reference_policies_elements_principal.html

Each such sentence is copied with the entity it names and the form the page last gives before it. A page giving none,
an entity twice or a sentence with no form before it is refused.

It also copies each entity the same page says a policy cannot name as a principal (`neverPrincipals`):

    You cannot identify a user group as a principal in a policy (such as a resource-based policy) because groups relate
    to permissions, not authentication, and principals are authenticated IAM entities.

with the sentence saying so. A page saying so of none, or of an entity twice, is refused. S3 refuses a bucket policy
naming a group ("Invalid principal in policy", as AWS's evaluation suite's check
bucket-policy-group-principal-rejected-while-group-policy-grants-member asserts). A principal that does not exist has
no unique id to be resolved to, which is why S3 refuses a bucket policy naming a role that does not exist ("Invalid
principal in policy", recorded on AWS).

It also copies the principal the CloudFront Developer Guide gives a CloudFront origin access identity in, on its page on
restricting access to an Amazon S3 origin (`originAccessIdentity`):

    To specify an OAI as the Principal in an Amazon S3 bucket policy, use the OAI's Amazon Resource Name (ARN), which
    includes the OAI's ID. For example:
    "Principal": { "AWS": "arn:aws:iam::cloudfront:user/CloudFront Origin Access Identity <origin access identity ID>" }

    https://docs.aws.amazon.com/AmazonCloudFront/latest/DeveloperGuide/private-content-restricting-access-to-s3.html

with the sentence saying so. A page saying so other than once is refused. S3 resolves such a principal against
CloudFront and refuses one CloudFront holds no identity for ("Invalid principal in policy", as AWS's evaluation suite's
check bucket-policy-rejects-an-origin-identity-that-does-not-exist asserts). Nothing in the output is written by hand.
regen_iam_principal_types.py generates the file the policy checks read from it.

Run from anywhere in the repo:
    python3 tools/aws/fetch_iam_principal_types.py           # rewrite the vendored file
    python3 tools/aws/fetch_iam_principal_types.py --verify  # online: the file still says what the page does
"""
from __future__ import annotations

import html
import re
import sys
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources

PAGE = "https://docs.aws.amazon.com/IAM/latest/UserGuide/reference_policies_grammar.html"
PRINCIPAL_PAGE = "https://docs.aws.amazon.com/IAM/latest/UserGuide/reference_policies_elements_principal.html"
ORIGIN_PAGE = ("https://docs.aws.amazon.com/AmazonCloudFront/latest/DeveloperGuide/"
               "private-content-restricting-access-to-s3.html")
PAGES = (PAGE, PRINCIPAL_PAGE, ORIGIN_PAGE)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/iam-principal-types.json"
FIELDS = ("principalTypes", "resolvedOnSave", "neverPrincipals", "originAccessIdentity")

RULE_RE = re.compile(r'<principal_map_entry> = \((?P<types>"\w+"(?: \| "\w+")*)\) :')
TYPE_RE = re.compile(r'"(\w+)"')
# The user guide's note that IAM resolves a principal's ARN to its unique id when the policy is saved, for the entity it
# names, its two wordings as the page gives them for a role and a user.
RESOLVED_RE = re.compile(r"If your Principal element in a role trust policy contains an ARN that points to a "
                         r"specific IAM (?P<entity>\w+), then (?:that ARN|IAM) transforms (?:the ARN )?to the "
                         r"(?P=entity)'s unique principal ID when you save the policy\.")
# The user guide's note that a policy cannot name an IAM entity as a principal, for the entity it names.
NEVER_RE = re.compile(r"You cannot identify a user (?P<entity>\w+) as a principal in a policy \([^)]*\) because "
                      r"[^.]*\.")
# The CloudFront Developer Guide's sentence on naming an origin access identity in a bucket policy, and the principal it
# gives one in.
ORIGIN_RE = re.compile(r"(?P<sentence>To specify an OAI as the Principal in an Amazon S3 bucket policy, use the OAI's "
                       r"Amazon Resource Name \(ARN\), which includes the OAI's ID\.) For example: ?\"Principal\": \{ "
                       r"\"AWS\": \"(?P<principal>arn:[^\"]+)\" \}")
# A principal the page gives as one ARN of the AWS principal type.
PRINCIPAL_FORM_RE = re.compile(r'"Principal": \{ "AWS": "(?P<arn>arn:[^"\s]+)" \}')


def text(page: str) -> str:
    """The page's text, its markup taken out and its white space one space, as a reader reads it."""
    return " ".join(html.unescape(re.sub(r"<[^>]+>", "", page)).split())


def resolved_on_save(page: str) -> list[dict]:
    """Each entity the page says IAM resolves the ARN of when the policy is saved, with the form it last gives a
    principal in before saying so and the sentence it says so in."""
    read = text(page)
    resolved = []
    for sentence in RESOLVED_RE.finditer(read):
        forms = list(PRINCIPAL_FORM_RE.finditer(read, 0, sentence.start()))
        if not forms:
            raise ValueError(f"{PRINCIPAL_PAGE} says IAM resolves an {sentence.group('entity')}'s ARN when a policy "
                             f"is saved with no principal given before it: its layout changed")
        resolved.append({"entity": sentence.group("entity"), "principal": forms[-1].group("arn"),
                         "sentence": sentence.group(0)})
    if not resolved:
        raise ValueError(f"{PRINCIPAL_PAGE} says of no principal that IAM resolves its ARN when a policy is saved: "
                         "its wording changed")
    entities = [entry["entity"] for entry in resolved]
    if len(set(entities)) != len(entities):
        raise ValueError(f"{PRINCIPAL_PAGE} says IAM resolves the ARN of an entity twice: {entities}")
    return resolved


def never_principals(page: str) -> list[dict]:
    """Each entity the page says a policy cannot name as a principal, with the sentence it says so in."""
    never = [{"entity": sentence.group("entity"), "sentence": sentence.group(0)}
             for sentence in NEVER_RE.finditer(text(page))]
    if not never:
        raise ValueError(f"{PRINCIPAL_PAGE} says of no entity that a policy cannot name it as a principal: its wording "
                         "changed")
    entities = [entry["entity"] for entry in never]
    if len(set(entities)) != len(entities):
        raise ValueError(f"{PRINCIPAL_PAGE} says twice that a policy cannot name an entity: {entities}")
    return never


def origin_access_identity(page: str) -> dict:
    """The principal the page gives a CloudFront origin access identity in, with the sentence saying so."""
    found = list(ORIGIN_RE.finditer(text(page)))
    if len(found) != 1:
        raise ValueError(f"{ORIGIN_PAGE} gives the principal of an origin access identity {len(found)} times, not "
                         "once: its wording changed")
    return {"principal": found[0].group("principal"), "sentence": found[0].group("sentence")}


def build(fetch) -> dict:
    found = list(RULE_RE.finditer(text(fetch(PAGE))))
    if len(found) != 1:
        raise ValueError(f"{PAGE} gives the rule for a principal map entry {len(found)} times, not once: "
                         "its wording changed")
    rule = found[0]
    principal_page = fetch(PRINCIPAL_PAGE)
    resolved = resolved_on_save(principal_page)
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The principal types a policy's Principal or NotPrincipal may name, in the order the IAM User "
                    "Guide's policy grammar gives them, with its rule for an entry of a principal map; and each "
                    "principal whose ARN its page on the Principal element says IAM resolves when the policy is "
                    "saved, with the form it gives the principal in; and each entity that page says a policy cannot "
                    "name as a principal; and the principal the CloudFront Developer Guide gives an origin access "
                    "identity in, naming it in a bucket policy.",
        },
        "principalTypes": {"types": TYPE_RE.findall(rule.group("types")), "rule": rule.group(0)},
        "resolvedOnSave": resolved,
        "neverPrincipals": never_principals(principal_page),
        "originAccessIdentity": origin_access_identity(fetch(ORIGIN_PAGE)),
    }


def fetch_url(url: str) -> str:
    request = urllib.request.Request(url, headers={"User-Agent": "floci-tools"})
    with urllib.request.urlopen(request, timeout=60) as response:
        return response.read().decode("utf-8")


def fetch_all(fetch=fetch_url) -> dict:
    """Every page the file is read from, by its URL."""
    return {url: fetch(url) for url in PAGES}


def stale(vendored: dict, pages: dict) -> bool:
    """Whether the pages, by their URL, now give something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(pages.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, PAGES, FIELDS, fetch, build,
                                "the IAM User Guide's policy grammar, its page on the Principal element and the "
                                "CloudFront Developer Guide's page on an S3 origin",
                                "iam-principal-types-sync",
                                lambda built: f"{len(built['principalTypes']['types'])} principal types, "
                                              f"{len(built['resolvedOnSave'])} resolved when a policy is saved, "
                                              f"{len(built['neverPrincipals'])} never a principal, the principal of "
                                              f"an origin access identity")


if __name__ == "__main__":
    sys.exit(main())
