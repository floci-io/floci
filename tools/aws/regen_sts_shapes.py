#!/usr/bin/env python3
"""Vendor STS request constraints from botocore's Apache-2.0 service model.

`StsRequestShapes` checks every operation the model gives a request against the vendored file through the shared
`QueryConstraintCheck`, the same walk IAM reads its own file with: required members, lengths, patterns, enum values and
ranges, as the model states them. What STS answers a member breaking one is read from
src/main/resources/aws/iam-validation-answers.json (tools/aws/validation_answers.py): the order it lists an enum's
values in and the pattern text it quotes, in the shapes, and, under `answers`, that it answers a list of scalars as a
whole and the lists whose members it holds not null.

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

`durations` gives, by operation, the request member whose documentation says how long a session lasts when the
request leaves it out, that default, and the most a root user's session may last where the documentation restricts it:

    By default, the value is set to 3600 seconds.
    ... with 43,200 seconds (12 hours) as the default.
    If not specified, the default duration is 300 seconds (5 minutes).
    Sessions obtained using root user credentials are restricted to a maximum of 3,600 seconds (one hour).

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
import validation_answers
from regen_iam_passed_roles import signing_name
from regen_partitions import resolve_botocore_data
from request_shapes import REPO_ROOT

OUTPUT = REPO_ROOT / "src/main/resources/aws/sts-request-shapes.json"
MODEL = Path("sts/2011-06-15")
IAM_MODEL = Path("iam/2010-05-08")

SERVICE = "sts"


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


# How the model documents the duration a session request takes when it names none, each operation in one of these
# sentences, and the most a root user's session may last.
DURATION_DEFAULT_RES = (
    re.compile(r"\bBy default, the value is set to (?P<seconds>[\d,]+) seconds\."),
    re.compile(r"\bwith (?P<seconds>[\d,]+) seconds \([^)]*\) as the default\."),
    re.compile(r"\bIf not specified, the default duration is (?P<seconds>[\d,]+) seconds\b"),
)
ROOT_DURATION_RE = re.compile(r"\bSessions (?:obtained using root user credentials|for Amazon Web Services account "
                              r"owners) are restricted to a maximum of (?P<seconds>[\d,]+) seconds\b")


def _seconds(pattern: re.Pattern, text: str) -> set[int]:
    return {int(said.group("seconds").replace(",", "")) for said in pattern.finditer(text)}


def durations(model: dict, document: dict) -> None:
    """Adds `durations` to `document`: by operation, the request member whose documentation gives the duration a
    session takes by default, that default, and the root user's maximum where the documentation gives one. Refused
    where a request documents two such members, or one member two defaults or two maximums, or a maximum and no
    default, or no request documents a default at all."""
    found: dict[str, dict] = {}
    for operation, spec in sorted(model["operations"].items()):
        if "input" not in spec:
            continue
        members = model["shapes"][spec["input"]["shape"]].get("members", {})
        named = {}
        for name, member in sorted(members.items()):
            text = _text(member.get("documentation", ""))
            defaults = set().union(*(_seconds(pattern, text) for pattern in DURATION_DEFAULT_RES))
            roots = _seconds(ROOT_DURATION_RE, text)
            if roots and not defaults:
                raise ValueError(f"{operation}'s {name} documents a root maximum and no default")
            if defaults:
                named[name] = (defaults, roots)
        if not named:
            continue
        if len(named) != 1 or any(len(defaults) != 1 or len(roots) > 1 for defaults, roots in named.values()):
            raise ValueError(f"{operation}'s request documents durations {named}, not one member with one default")
        member, (defaults, roots) = next(iter(named.items()))
        found[operation] = {"member": member, "default": next(iter(defaults))}
        if roots:
            found[operation]["rootMaximum"] = next(iter(roots))
    if not found:
        raise ValueError("botocore's STS model documents no request member with a default duration")
    document["durations"] = found


def session_namespaces(model: dict, iam_model: dict, document: dict) -> None:
    """Adds `sessionNamespaces` to `document`: the namespace the session limits' IAM operations are authorized under,
    and their STS operations', each its model's signing name."""
    document["sessionNamespaces"] = {"iam": signing_name(iam_model), "sts": signing_name(model)}


def prepare(model: dict) -> dict:
    """`model` with each enum in the order STS lists it in and each pattern in the text STS quotes it in."""
    answers = validation_answers.recorded(SERVICE)
    return validation_answers.quoted_patterns(validation_answers.enum_orders(model, answers), answers)


def readings(model: dict, document: dict) -> None:
    """Adds how STS answers a list of scalars (`answers`), the `sessionLimits` of the vendored API reference, their
    `sessionNamespaces`, and the model's `policyArnLimits`, `durations` and `mfaMembers` to `document`."""
    document["answers"] = validation_answers.whole_lists(model, validation_answers.recorded(SERVICE))
    vendored = json.loads(fetch_sts_session_limits.OUTPUT.read_text(encoding="utf-8"))
    session_limits(model, document, vendored["limits"])
    session_namespaces(model, request_shapes.load_model(resolve_botocore_data(None)[0], IAM_MODEL), document)
    policy_arn_limits(model, document)
    durations(model, document)
    mfa_members(model, document)


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT,
                               description=__doc__, constraints=True, prepare=prepare, extend=readings)


if __name__ == "__main__":
    sys.exit(main())
