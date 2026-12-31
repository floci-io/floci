#!/usr/bin/env python3
"""Vendor what names an Amazon EKS access entry within its cluster into
tools/aws/sources/eks-access-entry-principals.json, a source of the request-resources table.

AWS's Service Reference gives the access entry an ARN ending in an id EKS mints
(`access-entry/${ClusterName}/${IamIdentityType}/${IamIdentityAccountID}/${IamIdentityName}/${UUID}`), and the requests
acting on one (DescribeAccessEntry, UpdateAccessEntry, AssociateAccessPolicy, ...) name it by its cluster and the ARN
of an IAM principal, which botocore documents as the principal's, not as the entry's name. The EKS user guide says that
ARN names one entry of the cluster:

    An access entry includes the Amazon Resource Name (ARN) of one, and only one, existing IAM principal. An IAM
    principal can't be included in more than one access entry.
    https://docs.aws.amazon.com/eks/latest/userguide/creating-access-entries.html

and the API reference's page on the AccessEntry data type names the member holding that ARN:

    principalArn  The ARN of the IAM principal for the access entry.
    https://docs.aws.amazon.com/eks/latest/APIReference/API_AccessEntry.html

This script copies those sentences as they stand, with what they name: the resource type, the guide's noun as the
Service Reference spells a type (`access-entry`), the data type the reference page is on, and the member it describes
as the ARN of the guide's principal for the guide's noun. Nothing in the output is written by hand;
regen_iam_request_resources.py reads it, checked against the Service Reference and botocore.

Run from anywhere in the repo:
    python3 tools/aws/fetch_eks_access_entry_principals.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_eks_access_entry_principals.py --verify  # online: the file still says what they do
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

from fetch_eks_conditions import fetch_url
from fetch_iam_identifiers import text

GUIDE_PAGE = "https://docs.aws.amazon.com/eks/latest/userguide/creating-access-entries.html"
DATA_TYPE_PAGE = "https://docs.aws.amazon.com/eks/latest/APIReference/API_AccessEntry.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/eks-access-entry-principals.json"

# The guide's sentence giving a resource one principal's ARN, which no other resource of its kind includes.
ONE_PRINCIPAL_RE = re.compile(r"\bAn (?P<type>[a-z]+(?: [a-z]+)*) includes the Amazon Resource Name \(ARN\) of one, and "
                              r"only one, existing (?P<principal>[A-Za-z]+(?: [A-Za-z]+)*)\. An (?P=principal) can[’']t "
                              r"be included in more than one (?P=type)\.")
DATA_TYPE_RE = re.compile(r'<h1 class="topictitle" id="API_(?P<shape>[A-Za-z]+)">(?P=shape)</h1>')
# A member of the data type: its name in bold in its term, then its description.
MEMBER_RE = re.compile(r'<dt\b[^>]*><span class="term">\s*<b>\s*(?P<member>[A-Za-z0-9]+)\s*</b>\s*</span></dt>\s*'
                       r'<dd>(?P<description>.*?)</dd>', re.S)


def build(guide: str, data_type: str) -> dict:
    one = ONE_PRINCIPAL_RE.search(text(guide))
    if one is None:
        raise ValueError(f"{GUIDE_PAGE} no longer says which principal's ARN an access entry includes: its layout or "
                         f"its wording changed")
    shape = DATA_TYPE_RE.search(data_type)
    if shape is None:
        raise ValueError(f"{DATA_TYPE_PAGE} no longer names its data type: its layout changed")
    described = f"The ARN of the {one.group('principal')} for the {one.group('type')}."
    members = [match.group("member") for match in MEMBER_RE.finditer(data_type)
               if text(match.group("description")).startswith(described)]
    if len(members) != 1:
        raise ValueError(f"{DATA_TYPE_PAGE} describes {len(members)} members as \"{described}\", not one: its layout "
                         f"or its wording changed")
    return {
        "_source": {
            "pages": [GUIDE_PAGE, DATA_TYPE_PAGE],
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The guide's sentence giving a resource one principal's ARN that no other resource of its kind "
                    "includes, and the data type's member the API reference describes as that ARN, copied as they "
                    "stand, with the type, the data type and the member they name.",
        },
        "entries": [{"type": "-".join(one.group("type").split()), "shape": shape.group("shape"),
                     "member": members[0], "sentence": one.group(0), "described": described}],
    }


def fetch_all(fetch=fetch_url) -> tuple[str, str]:
    return fetch(GUIDE_PAGE), fetch(DATA_TYPE_PAGE)


def stale(vendored: dict, guide: str, data_type: str) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    return vendored.get("entries") != build(guide, data_type)["entries"]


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
        if stale(json.loads(OUTPUT.read_text(encoding="utf-8")), *pages):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the EKS user guide and API reference "
                  f"do: run tools/aws/fetch_eks_access_entry_principals.py and then make iam-request-resources-sync",
                  file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the EKS user guide and API reference")
        return 0
    OUTPUT.write_text(json.dumps(built, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(built['entries'])} entries)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
