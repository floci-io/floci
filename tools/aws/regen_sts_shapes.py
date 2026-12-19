#!/usr/bin/env python3
"""Vendor STS request constraints from botocore's Apache-2.0 service model.

`StsRequestShapes` checks the operations listed here against the vendored file through the shared
`QueryConstraintCheck`, the same walk IAM reads its own file with: required members, lengths,
patterns, enum values and ranges, as the model states them. The list grows an operation at a time,
each one taken off the hand-written checks in the same change, so a wave is always reviewable
against the messages it replaces.

Beside them, `sessionLimits` gives, by the operation creating a session, whether MFA information lets the session call
IAM's operations and the STS operations it can call, from the API reference sentences
`tools/aws/fetch_sts_session_limits.py` vendors:

    You cannot call any IAM API operations unless MFA authentication information is included in the request.
    You cannot call any AWS STS API except AssumeRole, GetCallerIdentity, GetScopedCredentials, GetWebIdentityToken,
    or GetDelegatedAccessToken.

Run from anywhere in the repo:
    python3 tools/aws/regen_sts_shapes.py            # rewrite the vendored file in place
    python3 tools/aws/regen_sts_shapes.py --check    # exit 1 when the vendored file is stale
"""
from __future__ import annotations

import json
import sys
from pathlib import Path

import fetch_sts_session_limits
import request_shapes
from request_shapes import REPO_ROOT

OUTPUT = REPO_ROOT / "src/main/resources/aws/sts-request-shapes.json"
MODEL = Path("sts/2011-06-15")

# Every operation STS models with a constraint of its own, which is all eleven but
# `GetCallerIdentity`, whose request carries no member at all.
#
# `GetAccessKeyInfo` was the parity case: its hand-written check already answered `accessKeyId` in
# Smithy's form, from the same bounds and the same pattern. `GetSessionToken` and
# `GetWebIdentityToken` came next, for members read by nothing at all. The seven below answered an
# absent member through `validateRequired`, which named the parameter as the request writes it and
# read a blank value as an absent one, so taking them over rewords those answers onto the form the
# model and the rest of this package give, which is what `docs/services/sts.md` records.
OPERATIONS = (
    "GetAccessKeyInfo",
    "GetSessionToken",
    "GetWebIdentityToken",
    "AssumeRole",
    "AssumeRoleWithSAML",
    "AssumeRoleWithWebIdentity",
    "AssumeRoot",
    "DecodeAuthorizationMessage",
    "GetDelegatedAccessToken",
    "GetFederationToken",
)


def session_limits(model: dict, document: dict, limits: dict) -> None:
    """Adds `sessionLimits` to `document`: by the operation creating a session, whether MFA information lets the
    session call IAM's operations, and the STS operations it can call, in name order. Refused when the operation, or one
    it can call, is no operation of the model's."""
    found: dict[str, dict] = {}
    for operation, limit in sorted(limits.items()):
        unknown = sorted({operation, *limit["stsOperations"]} - set(model["operations"]))
        if unknown:
            raise ValueError(f"botocore's STS model has no operation {', '.join(unknown)}, which the API reference "
                             f"names for {operation}'s sessions")
        found[operation] = {"iamWithMfa": limit["iamWithMfa"], "stsOperations": sorted(limit["stsOperations"])}
    if not found:
        raise ValueError("the vendored API reference gives no session limits")
    document["sessionLimits"] = found


def readings(model: dict, document: dict) -> None:
    """Adds the `sessionLimits` of the vendored API reference to `document`."""
    vendored = json.loads(fetch_sts_session_limits.OUTPUT.read_text(encoding="utf-8"))
    session_limits(model, document, vendored["limits"])


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT,
                               description=__doc__, operations=OPERATIONS, extend=readings)


if __name__ == "__main__":
    sys.exit(main())
