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

and whether the operation itself takes long-term credentials alone:

    The GetSessionToken operation must be called by using the long-term AWS security credentials of an IAM user.

`sessionNamespaces` gives the namespaces those sentences' IAM and AWS STS operations are authorized under: the signing
name of botocore's IAM model, and of its STS model.

`policyArnLimits` gives, by operation, the request member naming managed session policies and how many it may name, as
the model documents that member on each operation that has it:

    You can provide up to 10 managed policy ARNs.

And `mfaMembers` gives, by action, the members of each request that passes MFA information, as the model documents
them: the device as "The identification number of the MFA device ...", its code as "The value provided by the MFA
device ...". The model gives AssumeRole's and GetSessionToken's, as the IAM User Guide has it: "the AWS STS API
operations that support the MFA parameters: AssumeRole or GetSessionToken". An action is the model's signing name and
the operation (`sts:AssumeRole`), as IAM names STS's: botocore's `signingName`, or its `endpointPrefix` where the model
gives none, as STS's does.

Run from anywhere in the repo:
    python3 tools/aws/regen_sts_shapes.py            # rewrite the vendored file in place
    python3 tools/aws/regen_sts_shapes.py --check    # exit 1 when the vendored file is stale
"""
from __future__ import annotations

import json
import re
import sys
from pathlib import Path

import fetch_sts_session_limits
import request_shapes
from regen_iam_passed_roles import signing_name
from regen_partitions import resolve_botocore_data
from request_shapes import REPO_ROOT

OUTPUT = REPO_ROOT / "src/main/resources/aws/sts-request-shapes.json"
MODEL = Path("sts/2011-06-15")
IAM_MODEL = Path("iam/2010-05-08")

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
    """Adds `sessionLimits` to `document`: by the operation creating a session, whether it takes long-term
    credentials alone, whether MFA information lets the session call IAM's operations, and the STS operations it can call, in name order. Refused when the operation, or one
    it can call, is no operation of the model's."""
    found: dict[str, dict] = {}
    for operation, limit in sorted(limits.items()):
        unknown = sorted({operation, *limit["stsOperations"]} - set(model["operations"]))
        if unknown:
            raise ValueError(f"botocore's STS model has no operation {', '.join(unknown)}, which the API reference "
                             f"names for {operation}'s sessions")
        found[operation] = {"longTermCaller": limit["longTermCaller"], "iamWithMfa": limit["iamWithMfa"],
                            "stsOperations": sorted(limit["stsOperations"])}
    if not found:
        raise ValueError("the vendored API reference gives no session limits")
    document["sessionLimits"] = found


# How the model documents a request member passing MFA information: the device, then the code it gives.
MFA_DEVICE_RE = re.compile(r"^The identification number of the MFA device\b")
MFA_CODE_RE = re.compile(r"^The value provided by the MFA device\b")


def _text(documentation: str) -> str:
    return re.sub(r"\s+", " ", re.sub(r"<[^>]+>", " ", documentation)).strip()


def mfa_members(model: dict, document: dict) -> None:
    """Adds `mfaMembers` to `document`: by action, the request members passing an MFA device and its code, for each
    operation whose request documents both. Refused where a request documents one alone, or one of them twice, or no
    request documents them at all."""
    namespace = signing_name(model)
    found: dict[str, dict] = {}
    for operation, spec in sorted(model["operations"].items()):
        if "input" not in spec:
            continue
        members = model["shapes"][spec["input"]["shape"]].get("members", {})
        named = {role: [name for name, member in sorted(members.items())
                        if pattern.match(_text(member.get("documentation", "")))]
                 for role, pattern in (("device", MFA_DEVICE_RE), ("code", MFA_CODE_RE))}
        if not any(named.values()):
            continue
        if any(len(names) != 1 for names in named.values()):
            raise ValueError(f"{operation}'s request documents MFA members {named}, not one device and one code")
        found[f"{namespace}:{operation}"] = {role: names[0] for role, names in named.items()}
    if not found:
        raise ValueError("botocore's STS model documents no request passing MFA information")
    document["mfaMembers"] = found


# How the model documents the number of managed session policies a request member may name.
POLICY_ARN_LIMIT_RE = re.compile(r"\bYou can provide up to (?P<limit>\d+) managed policy ARNs\.")


def policy_arn_limits(model: dict, document: dict) -> None:
    """Adds `policyArnLimits` to `document`: by operation, the request member whose documentation says how many managed
    policy ARNs it may name, and that number. Refused where a request documents two such members, or one member two
    numbers, or no request documents one at all."""
    found: dict[str, dict] = {}
    for operation, spec in sorted(model["operations"].items()):
        if "input" not in spec:
            continue
        members = model["shapes"][spec["input"]["shape"]].get("members", {})
        named = {name: {int(said.group("limit")) for said in POLICY_ARN_LIMIT_RE.finditer(
                     _text(member.get("documentation", "")))}
                 for name, member in sorted(members.items())}
        named = {name: limits for name, limits in named.items() if limits}
        if not named:
            continue
        if len(named) != 1 or any(len(limits) != 1 for limits in named.values()):
            raise ValueError(f"{operation}'s request documents managed policy ARN limits {named}, not one member "
                             f"with one number")
        member, limits = next(iter(named.items()))
        found[operation] = {"member": member, "limit": next(iter(limits))}
    if not found:
        raise ValueError("botocore's STS model documents no request member naming managed policy ARNs up to a number")
    document["policyArnLimits"] = found


def session_namespaces(model: dict, iam_model: dict, document: dict) -> None:
    """Adds `sessionNamespaces` to `document`: the namespace the session limits' IAM operations are authorized under,
    and their STS operations', each its model's signing name."""
    document["sessionNamespaces"] = {"iam": signing_name(iam_model), "sts": signing_name(model)}


def readings(model: dict, document: dict) -> None:
    """Adds the `sessionLimits` of the vendored API reference, their `sessionNamespaces`, and the model's
    `policyArnLimits` and `mfaMembers` to `document`."""
    vendored = json.loads(fetch_sts_session_limits.OUTPUT.read_text(encoding="utf-8"))
    session_limits(model, document, vendored["limits"])
    session_namespaces(model, request_shapes.load_model(resolve_botocore_data(None)[0], IAM_MODEL), document)
    policy_arn_limits(model, document)
    mfa_members(model, document)


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT,
                               description=__doc__, operations=OPERATIONS, extend=readings)


if __name__ == "__main__":
    sys.exit(main())
