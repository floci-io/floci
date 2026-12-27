#!/usr/bin/env python3
"""Vendor the resource types AWS Organizations tag policies take, as the Organizations user guide lists them, into
src/main/resources/aws/tag-policy-resource-types.json, which TagPolicyResourceTypes reads.

The guide's page of the services and resource types that support enforcement has one table, a row a resource type:

                                                            Basic Compliance Rules        Required Tag Keys
    Service       Tag Policies JSON syntax  CloudFormation  Reporting     Enforcement     Reporting    Enforce
                                            Alias           Mode          Mode            Mode         for IaC
    Amazon S3     s3:bucket                 AWS::S3::Bucket Yes           Yes             Yes          Yes
                  s3:ALL_SUPPORTED          N/A             No            Yes             Yes          Yes
    https://docs.aws.amazon.com/organizations/latest/userguide/orgs_manage_policies_supported-resources-enforcement.html

Every row is copied: the CloudFormation types of each resource type in `cloudFormationTypes`, none for N/A, and the
resource types with a Yes in each of the four columns in a list of their own. A Yes with an asterisk is one the page
limits to resources deployed by infrastructure as code, which `requiredTagReportingForIacOnly` lists too. A row, a
header or a cell of another form is refused, so a page laid out otherwise loses nothing unseen.

Run from anywhere in the repo:
    python3 tools/aws/fetch_tag_policy_resource_types.py           # rewrite the vendored file
    python3 tools/aws/fetch_tag_policy_resource_types.py --verify  # online: the vendored file matches the page
"""
from __future__ import annotations

import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_eks_conditions import fetch_url
from fetch_glue_catalog_arns import tables
from fetch_iam_identifiers import text

PAGE = ("https://docs.aws.amazon.com/organizations/latest/userguide/"
        "orgs_manage_policies_supported-resources-enforcement.html")
REPO_ROOT = Path(__file__).resolve().parents[2]
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
OUTPUT = REPO_ROOT / "src/main/resources/aws/tag-policy-resource-types.json"
HEADERS = [["", "", "", "Basic Compliance Rules", "Required Tag Keys"],
           ["Service", "Tag Policies JSON syntax", "CloudFormation Alias", "Reporting Mode", "Enforcement Mode",
            "Reporting Mode", "Enforce for IaC"]]
# The columns after the CloudFormation types, in their order.
MODES = ("complianceReporting", "complianceEnforcement", "requiredTagReporting", "requiredTagEnforcementForIac")
IAC_ONLY = "requiredTagReportingForIacOnly"
FIELDS = ("cloudFormationTypes", *MODES, IAC_ONLY)
CLOUDFORMATION_RE = re.compile(r"^[A-Za-z0-9]+::[A-Za-z0-9]+::[A-Za-z0-9]+$")
# The page gives GuardDuty's publishing destination by its CloudFormation type in this column too.
TYPE_RE = re.compile(r"^[a-z0-9-]+:[A-Za-z0-9_./:-]+$|" + CLOUDFORMATION_RE.pattern)
NO_TYPE = "N/A"
ANSWERS = {"Yes": True, "Yes *": True, "No": False}


def rows(page: str) -> list[list[str]]:
    """The rows of the page's table, as the markup of their cells without the service's."""
    found = tables(page)
    if len(found) != 1 or [[text(cell) for cell in row] for row in found[0][:2]] != HEADERS:
        raise ValueError(f"{PAGE} has no single table with the columns {HEADERS[1]}: its layout changed")
    # The service's cell spans its rows, so only the first of them has it.
    return [cells[1:] if len(cells) == len(HEADERS[1]) else cells for cells in found[0][2:]]


def resource_types(page: str) -> dict:
    """The fields of the vendored file, each in the order of the resource types' names."""
    types: dict[str, list[str]] = {}
    listed: dict[str, list[str]] = {field: [] for field in (*MODES, IAC_ONLY)}
    for cells in rows(page):
        given = [text(cell) for cell in cells]
        names = [text(name) for name in re.findall(r"<li[^>]*>(.*?)</li>", cells[1], re.S)] if len(cells) == 6 else []
        if (len(cells) != 6 or not TYPE_RE.match(given[0]) or given[0] in types or not names
                or " ".join(names) != given[1]
                or not (names == [NO_TYPE] or all(CLOUDFORMATION_RE.match(name) for name in names))
                or any(answer not in ANSWERS for answer in given[2:])
                or any(answer.endswith("*") for mode, answer in zip(MODES, given[2:])
                       if mode != "requiredTagReporting")):
            raise ValueError(f"{PAGE} gives a row of its table as {given}: its layout changed")
        types[given[0]] = [] if names == [NO_TYPE] else names
        for mode, answer in zip(MODES, given[2:]):
            if ANSWERS[answer]:
                listed[mode].append(given[0])
            if answer.endswith("*"):
                listed[IAC_ONLY].append(given[0])
    if not types:
        raise ValueError(f"{PAGE} lists no resource type: its layout changed")
    return {"cloudFormationTypes": dict(sorted(types.items())),
            **{field: sorted(found) for field, found in listed.items()}}


def build(fetch) -> dict:
    return {
        "_source": {
            "pages": [PAGE],
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Every row of the AWS Organizations user guide's table of the resource types tag policies take: "
                    "the CloudFormation types of each (`cloudFormationTypes`), and the resource types with a Yes in "
                    "the reporting and the enforcement column of the basic compliance rules (`complianceReporting`, "
                    "`complianceEnforcement`) and of the required tag keys (`requiredTagReporting`, "
                    "`requiredTagEnforcementForIac`). `requiredTagReportingForIacOnly` are those the page limits to "
                    "resources deployed by infrastructure as code.",
        },
        **resource_types(fetch(PAGE)),
    }


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, (PAGE,), FIELDS, fetch, build,
                                "the Organizations user guide's page of the resource types tag policies take", None,
                                lambda built: f"{len(built['cloudFormationTypes'])} resource types")


if __name__ == "__main__":
    sys.exit(main())
