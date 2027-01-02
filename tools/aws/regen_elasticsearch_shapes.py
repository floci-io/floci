#!/usr/bin/env python3
"""Vendor legacy Elasticsearch Service request constraints from botocore's Apache-2.0 service model.

OpenSearchRequestShapes checks the operations listed here through RequestConstraintCheck using the model's
types, required members, bounds, patterns and enums.

Run from anywhere in the repo:
    python3 tools/aws/regen_elasticsearch_shapes.py
    python3 tools/aws/regen_elasticsearch_shapes.py --check
"""
from __future__ import annotations

import sys
from pathlib import Path

import request_shapes

OUTPUT = request_shapes.REPO_ROOT / "src/main/resources/aws/elasticsearch-request-shapes.json"
MODEL = Path("es/2015-01-01")

OPERATIONS = (
    "AssociatePackage",
    "CreateOutboundCrossClusterSearchConnection",
    "CreatePackage",
    "DeletePackage",
    "DescribeInboundCrossClusterSearchConnections",
    "DescribeOutboundCrossClusterSearchConnections",
    "DescribePackages",
    "DescribeReservedElasticsearchInstanceOfferings",
    "DescribeReservedElasticsearchInstances",
    "DissociatePackage",
    "GetPackageVersionHistory",
    "ListDomainsForPackage",
    "ListPackagesForDomain",
    "PurchaseReservedElasticsearchInstanceOffering",
    "UpdateClone",
    "UpdatePackage",
)


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT,
                               description=__doc__, operations=OPERATIONS)


if __name__ == "__main__":
    sys.exit(main())
