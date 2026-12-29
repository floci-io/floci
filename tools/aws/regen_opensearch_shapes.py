#!/usr/bin/env python3
"""Vendor OpenSearch Service request constraints from botocore's Apache-2.0 service model.

OpenSearchRequestShapes checks the operations listed here through RequestConstraintCheck using the model's
types, required members, bounds, patterns and enums.

Run from anywhere in the repo:
    python3 tools/aws/regen_opensearch_shapes.py
    python3 tools/aws/regen_opensearch_shapes.py --check
"""
from __future__ import annotations

import sys
from pathlib import Path

import request_shapes

OUTPUT = request_shapes.REPO_ROOT / "src/main/resources/aws/opensearch-request-shapes.json"
MODEL = Path("opensearch/2021-01-01")

OPERATIONS = (
    "AcceptInboundConnection",
    "AssociatePackage",
    "AssociatePackages",
    "AuthorizeVpcEndpointAccess",
    "CreateOutboundConnection",
    "CreatePackage",
    "DeletePackage",
    "DescribeInboundConnections",
    "DescribeOutboundConnections",
    "DescribePackages",
    "DissociatePackage",
    "DissociatePackages",
    "GetPackageVersionHistory",
    "ListDomainsForPackage",
    "ListPackagesForDomain",
    "RevokeVpcEndpointAccess",
    "UpdatePackage",
    "UpdatePackageScope",
)


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT,
                               description=__doc__, operations=OPERATIONS)


if __name__ == "__main__":
    sys.exit(main())
