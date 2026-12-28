#!/usr/bin/env python3
"""Vendor the ACM request constraints of the search, domain validation and resource tag operations from botocore's
Apache-2.0 service model.

AcmRequestShapes checks the operations listed here through RequestConstraintCheck using the model's types, required
members, bounds, patterns and enums.

Run from anywhere in the repo:
    python3 tools/aws/regen_acm_shapes.py
    python3 tools/aws/regen_acm_shapes.py --check
"""
from __future__ import annotations

import sys
from pathlib import Path

import request_shapes

OUTPUT = request_shapes.REPO_ROOT / "src/main/resources/aws/acm-request-shapes.json"
MODEL = Path("acm/2015-12-08")

OPERATIONS = (
    "ListCertificateDomainValidations",
    "ListTagsForResource",
    "SearchCertificates",
    "TagResource",
    "UntagResource",
)

# The order AWS lists the values of a violated enum in, from the answers recorded in
# github.com/aws/aws-emulator-evaluation-suite, wire/acm. The other enums keep the model's order.
ENUM_ORDER = {
    "CertificateStatus": ["VALIDATION_TIMED_OUT", "PENDING_VALIDATION", "EXPIRED", "INACTIVE", "ISSUED", "FAILED",
                          "REVOKED"],
    "CertificateType": ["PRIVATE", "IMPORTED", "AMAZON_ISSUED"],
    "SearchCertificatesSortBy": [
        "EXPORT_OPTION", "CERTIFICATE_KEY_PAIR_ORIGIN", "RENEWAL_ELIGIBILITY", "VALIDATION_METHOD", "ISSUED_AT",
        "CREATED_AT", "NOT_BEFORE", "IN_USE", "IMPORTED_AT", "KEY_ALGORITHM", "NOT_AFTER", "ACME_ACCOUNT_ID", "STATUS",
        "EXPORTED", "REVOKED_AT", "CERTIFICATE_ARN", "MANAGED_BY", "ACME_ENDPOINT_ARN", "RENEWAL_STATUS", "TYPE",
        "COMMON_NAME"],
}
# The enums no answer is recorded for, whose values keep the model's order.
UNRECORDED = frozenset({
    "CertificateExport", "CertificateKeyPairOrigin", "CertificateManagedBy", "ComparisonOperator",
    "ExtendedKeyUsageName", "KeyAlgorithm", "KeyUsageName", "RenewalStatus", "RootHierarchyType",
    "SearchCertificatesSortOrder", "ValidationMethod",
})


def prepare(model: dict) -> dict:
    names = [name for name in request_shapes.reachable(model, OPERATIONS) if name not in UNRECORDED]
    request_shapes.order_enum_values(model, ENUM_ORDER, names)
    return request_shapes.drop_timestamp_members(model)


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT,
                               description=__doc__, operations=OPERATIONS,
                               prepare=prepare)


if __name__ == "__main__":
    sys.exit(main())
