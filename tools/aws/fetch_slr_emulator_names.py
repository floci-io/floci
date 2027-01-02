#!/usr/bin/env python3
"""Vendor the service-linked role names AWS's emulator gives each service principal into tools/slr/emulator.json, the
`emulator` source of the service-linked role table.

AWS's emulator keeps, in its IAM crate, the role each service principal's service-linked role is called, one row a
principal, "each with the name its own documentation gives":

    /// The role name AWS PUBLISHES for a service principal's service-linked role.
    ...
    pub const PUBLISHED_SERVICE_LINKED_ROLE_NAMES: &[(&str, &str)] = &[
        ("access-analyzer.amazonaws.com", "AWSServiceRoleForAccessAnalyzer"),
        ...
        ("es.amazonaws.com", "AWSServiceRoleForAmazonElasticsearchService"),

    https://github.com/aws/aws-emulator/blob/main/services/service-com-amazonaws-iam-awsidentitymanagementv20100508/
    src/state/service_linked_role_catalog.rs (CC0-1.0)

It gives the principal of roles AWS's pages name without one: the OpenSearch Service developer guide says only that
"your accounts might also contain a legacy service-linked role called AWSServiceRoleForAmazonElasticsearchService, which
works with the deprecated Elasticsearch API endpoints", and the emulator gives that role to es.amazonaws.com.

This script copies every row of the table, as the file holds it at the head commit of the emulator's branch. A file
without the table, a row that is not two strings, or a principal given twice is refused, so a change of layout fails
rather than dropping a role. Nothing in the output is written by hand: tools/slr/service_linked_roles.py reads it to
name the roles no recording, policy document or page of AWS's documentation names.

Run from anywhere in the repo:
    python3 tools/aws/fetch_slr_emulator_names.py           # rewrite the vendored file from the emulator
    python3 tools/aws/fetch_slr_emulator_names.py --verify  # online: the file still says what the emulator does
"""
from __future__ import annotations

import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path
from typing import Callable

import vendored_sources
from fetch_eks_conditions import fetch_url

EMULATOR = "https://github.com/aws/aws-emulator"
CRATE = "services/service-com-amazonaws-iam-awsidentitymanagementv20100508"
# The branch's head commit as GitHub's API answers it: the catalog is read at it, and linked at the branch, so a refresh
# reading the same table at a later commit changes nothing but `_source`.
HEAD = "https://api.github.com/repos/aws/aws-emulator/commits/main"
RAW = f"https://raw.githubusercontent.com/aws/aws-emulator/main/{CRATE}/src/"
CATALOG = RAW + "state/service_linked_role_catalog.rs"
TABLE_RE = re.compile(r"\bpub\s+const\s+PUBLISHED_SERVICE_LINKED_ROLE_NAMES\s*:\s*&\[\(&str,\s*&str\)\]\s*=\s*&\["
                      r"(?P<rows>.*?)^\];", re.S | re.M)
COMMENT_RE = re.compile(r"//[^\n]*")
ROW_RE = re.compile(r'\(\s*"(?P<principal>[^"\\]+)"\s*,\s*"(?P<role>[^"\\]+)"\s*,?\s*\)\s*,?')
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/slr/emulator.json"
FIELDS = ("roles",)


def read_roles(source: str) -> dict[str, str]:
    """Each principal of the emulator's table with the role name it gives it, refusing a file without the table, a
    row that is not two strings and a principal given twice."""
    table = TABLE_RE.search(source)
    if table is None:
        raise ValueError(f"{CATALOG} holds no PUBLISHED_SERVICE_LINKED_ROLE_NAMES table")
    rows = COMMENT_RE.sub("", table.group("rows"))
    roles: dict[str, str] = {}
    for row in ROW_RE.finditer(rows):
        if row.group("principal") in roles:
            raise ValueError(f"{CATALOG} gives {row.group('principal')} twice")
        roles[row.group("principal")] = row.group("role")
    left = ROW_RE.sub("", rows).strip()
    if left:
        raise ValueError(f"{CATALOG} holds a row that is not two strings: {left[:80]!r}")
    if not roles:
        raise ValueError(f"{CATALOG} gives no service-linked role")
    return dict(sorted(roles.items()))


def sources(fetch: Callable[[str], str]) -> dict[str, str]:
    """The branch's head commit under HEAD, and the catalog read at that commit, under its branch URL."""
    commit = json.loads(fetch(HEAD)).get("sha")
    if not isinstance(commit, str) or not re.fullmatch(r"[0-9a-f]{40}", commit):
        raise ValueError("GitHub names no commit at the head of the emulator's branch")
    return {HEAD: commit, CATALOG: fetch(CATALOG.replace("/main/", f"/{commit}/", 1))}


def build(read: Callable[[str], str]) -> dict:
    return {
        "_source": {
            "emulator": f"{EMULATOR}/blob/main/{CRATE}/src/state/service_linked_role_catalog.rs",
            "commit": read(HEAD),
            "license": "CC0-1.0",
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "`roles`: each service principal of AWS's emulator's PUBLISHED_SERVICE_LINKED_ROLE_NAMES, with the "
                    "name of the service-linked role it gives it, every row of the table.",
        },
        "roles": read_roles(read(CATALOG)),
    }


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, sources, FIELDS, fetch, build,
                                "AWS's emulator", "slr-table", lambda built: f"{len(built['roles'])} roles")


if __name__ == "__main__":
    sys.exit(main())
