#!/usr/bin/env python3
"""Vendor what AWS says an Amazon MWAA environment encrypted with a customer managed key asks AWS KMS for, and what the
principal creating it needs, into tools/aws/sources/mwaa-kms-permissions.json, a source of the IAM tables.

Neither the Service Reference nor botocore says so. The MWAA user guide does, in two pages:

    To use a customer managed key, the IAM principal must have permission to access AWS KMS resources using the key
    stored in your account.
    https://docs.aws.amazon.com/mwaa/latest/userguide/access-policies.html

    When you create an Amazon MWAA environment and specify a customer-managed KMS key, Amazon MWAA attaches the grant
    policies to your customer-managed KMS key.
    https://docs.aws.amazon.com/mwaa/latest/userguide/custom-keys-certs.html

and the AWS KMS developer guide gives the name Amazon MWAA sends its requests from:

    Services that support the kms:ViaService condition key
    https://docs.aws.amazon.com/kms/latest/developerguide/conditions-kms.html

This script copies, as they stand: the first sentence with the AWS KMS actions of each policy after it, every one the
same; the second with each grant the page gives, its name, principals and operations; and the ViaService name. The
policy is for creating and managing environments, so it also lists actions no creation makes; which of them one does is
the generator's to read from the CloudFormation handler's permissions. A page in any other form is refused. Nothing in
the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_mwaa_kms_permissions.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_mwaa_kms_permissions.py --verify  # online: the file still says what they do
"""
from __future__ import annotations

import argparse
import html
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

from fetch_eks_conditions import fetch_url

GUIDE = "https://docs.aws.amazon.com/mwaa/latest/userguide/"
POLICIES_PAGE = GUIDE + "access-policies.html"
GRANTS_PAGE = GUIDE + "custom-keys-certs.html"
VIA_SERVICE_PAGE = "https://docs.aws.amazon.com/kms/latest/developerguide/conditions-kms.html"
PAGES = (POLICIES_PAGE, GRANTS_PAGE, VIA_SERVICE_PAGE)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/mwaa-kms-permissions.json"

BLOCK_RE = re.compile(r"<p>(?P<paragraph>.*?)</p>|<pre\b[^>]*>(?P<code>.*?)</pre>", re.S)
CALLER_RE = re.compile(r"To use a customer managed key, the IAM principal must have permission to access AWS KMS "
                       r"resources using the key stored in your account\.")
ATTACHES_RE = re.compile(r"When you create an Amazon MWAA environment and specify a customer-managed KMS key, Amazon "
                         r"MWAA attaches the grant policies to your customer-managed KMS key\.")
COUNT_RE = re.compile(r"Amazon MWAA uses and attaches (?P<count>[a-z]+) grant policies to your customer-managed KMS key\.")
COUNTS = ("zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine")
GRANT_MEMBERS = ["Name", "GranteePrincipal", "RetiringPrincipal", "Operations"]
VIA_ROW_RE = re.compile(r"<tr>\s*<td[^>]*>(?P<service>(?:(?!</td>).)*?\(MWAA\)\s*)</td>\s*<td[^>]*>(?P<via>.*?)</td>",
                        re.S)


def text(fragment: str) -> str:
    """A fragment of the page as text, its tags and comments left out and its spaces collapsed."""
    return re.sub(r"\s+", " ", html.unescape(re.sub(r"<!--.*?-->|<[^>]+>", "", fragment, flags=re.S))).strip()


def _one(page: str, content: str, pattern: re.Pattern) -> re.Match:
    found = [match for block in BLOCK_RE.finditer(content) if block.group("paragraph") is not None
             for match in [pattern.search(text(block.group("paragraph")))] if match]
    if len(found) != 1:
        raise ValueError(f"{page} gives {len(found)} sentences like {pattern.pattern!r}, not one: its wording changed")
    return found[0]


def caller(content: str) -> dict:
    """The sentence on what the principal needs, and the AWS KMS actions on the key of each policy after it."""
    policies = []
    said = None
    for block in BLOCK_RE.finditer(content):
        if block.group("paragraph") is not None:
            said = CALLER_RE.search(text(block.group("paragraph"))) or said
        elif said is not None:
            statements = [statement for statement in json.loads(text(block.group("code")))["Statement"]
                          if ":key/" in str(statement["Resource"])]
            if len(statements) != 1:
                raise ValueError(f"{POLICIES_PAGE} follows its sentence on a customer managed key with a policy of "
                                 f"{len(statements)} statements on a key, not one: its layout changed")
            policies.append((said.group(0), statements[0]["Action"]))
            said = None
    if not policies or said is not None or any(policy != policies[0] for policy in policies):
        raise ValueError(f"{POLICIES_PAGE} gives the policies {policies} for a customer managed key, not one and the "
                         f"same after each sentence: its layout or its wording changed")
    return {"page": POLICIES_PAGE, "sentence": policies[0][0], "actions": policies[0][1]}


def grants(content: str) -> dict:
    """The sentence on attaching the grants, and each grant the page gives, as many as it says."""
    sentence = _one(GRANTS_PAGE, content, ATTACHES_RE).group(0)
    counted = _one(GRANTS_PAGE, content, COUNT_RE)
    found = []
    for block in BLOCK_RE.finditer(content):
        if block.group("code") is not None and '"GranteePrincipal"' in text(block.group("code")):
            grant = json.loads(text(block.group("code")))
            if list(grant) != GRANT_MEMBERS:
                raise ValueError(f"{GRANTS_PAGE} gives a grant the members {list(grant)}, not {GRANT_MEMBERS}")
            found.append({**grant, "Name": grant["Name"].strip()})
    if COUNTS.index(counted.group("count")) != len(found):
        raise ValueError(f"{GRANTS_PAGE} says there are {counted.group('count')} grants and gives {len(found)}")
    return {"page": GRANTS_PAGE, "sentence": sentence, "count": counted.group(0), "grants": found}


def via_service(content: str) -> dict:
    """The row of the services kms:ViaService names that is Amazon MWAA's."""
    rows = VIA_ROW_RE.findall(content)
    if len(rows) != 1:
        raise ValueError(f"{VIA_SERVICE_PAGE} gives {len(rows)} rows for Amazon MWAA, not one: its layout changed")
    return {"page": VIA_SERVICE_PAGE, "service": text(rows[0][0]), "viaService": text(rows[0][1])}


def build(policies_page: str, grants_page: str, via_service_page: str) -> dict:
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The guide's sentence on what a principal needs of AWS KMS for a customer managed key with its "
                    "policy's actions on the key, the grants Amazon MWAA attaches to the key when it creates an "
                    "environment, and the kms:ViaService name of Amazon MWAA, copied as they stand.",
        },
        "caller": caller(policies_page),
        "grants": grants(grants_page),
        "viaService": via_service(via_service_page),
    }


def fetch_all(fetch=fetch_url) -> tuple[str, ...]:
    return tuple(fetch(page) for page in PAGES)


def stale(vendored: dict, pages: tuple[str, ...]) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    built = build(*pages)
    return any(vendored.get(key) != built[key] for key in built if key != "_source")


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the pages")
    args = parser.parse_args(argv)
    try:
        pages = fetch_all(fetch)
        built = build(*pages)
    except (OSError, ValueError) as error:
        print(f"error: {error}", file=sys.stderr)
        return 2
    if args.verify:
        if stale(json.loads(OUTPUT.read_text(encoding="utf-8")), pages):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the MWAA user guide and the AWS KMS "
                  f"developer guide do: run tools/aws/fetch_mwaa_kms_permissions.py and then make "
                  f"iam-authorized-actions-sync", file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the pages")
        return 0
    OUTPUT.write_text(json.dumps(built, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(built['grants']['grants'])} grants)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
