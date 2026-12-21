#!/usr/bin/env python3
"""Vendor what the AWS STS API reference and the IAM User Guide say the claims naming, limiting and authorizing a web
identity session do into tools/aws/sources/sts-web-identity-session-claims.json, a source of the IAM authorized actions
table.

AssumeRoleWithWebIdentity's page gives, under its RoleSessionName parameter, the claim a token names its session in,
which wins over the parameter, which the two must agree on, and what STS answers otherwise:

    Your identity provider can name the session instead, by including the https://aws.amazon.com/role_session_name
    claim in the identity token. When the token carries that claim, its value names the session; otherwise the
    RoleSessionName parameter names it. You must supply one or the other, and if you supply both they must match
    exactly, including letter case. AWS STS returns ValidationError when the request omits the RoleSessionName
    parameter and the token carries no role_session_name claim, or when the two disagree.

    The role_session_name claim must meet the same length and character constraints as the RoleSessionName
    parameter. AWS STS returns InvalidIdentityToken when the claim falls outside them.

and, under its DurationSeconds parameter, the claim a token limits its session with:

    Your identity provider can limit the session instead, by including the https://aws.amazon.com/session_duration
    claim in the identity token. When the token carries that claim, AWS STS uses the lower of the claim and the
    duration the request asks for, so the session_duration claim can shorten a session but never lengthen one.

    The session_duration claim must be a whole number of seconds from 900 seconds (15 minutes) to 43200 seconds
    (12 hours), supplied either as a JSON number or as a numeric string. AWS STS returns InvalidIdentityToken when
    the claim falls outside that range or is not a whole number.

and, under its RoleArn parameter, the claim a token limits the roles it assumes with:

    Your identity provider can limit which roles you can assume, by including the https://aws.amazon.com/roles claim
    in the identity token. When the token carries that claim, the claim's list of role ARNs must include the value of
    this parameter. Otherwise, AWS STS returns InvalidIdentityToken. When the token does not carry the claim, only the
    role's trust policy limits which roles you can assume. When the claim authorizes the role, AWS STS sets the
    sts:RoleAuthorizedByIdp condition key to true for the request.

    https://docs.aws.amazon.com/STS/latest/APIReference/API_AssumeRoleWithWebIdentity.html

The IAM User Guide's entry for that key gives the claim's two formats, each with an example, and the key's value
either way:

    AWS STS supports two formats for the claim value: JSON array (recommended): ... Semicolon-delimited string: ...
    The value is true when the token includes the https://aws.amazon.com/roles claim and the requested role ARN
    matches a value in the claim. The value is false when the token does not include the claim.

    https://docs.aws.amazon.com/IAM/latest/UserGuide/reference_policies_iam-condition-keys.html#ck_roleauthorizedbyidp

This script copies those sentences as they stand, with what they name: each claim, the parameter it stands beside, the
error codes, the duration claim's least and most seconds, the roles claim's key and its two values, and the delimiter
the delimited format's example puts between the ARNs its array example lists. A page wording any of them otherwise, or
naming another parameter, claim or code in them, is refused, so a reworded page fails rather than giving a claim.
Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_sts_web_identity_session_claims.py           # rewrite the vendored file
    python3 tools/aws/fetch_sts_web_identity_session_claims.py --verify  # online: the file still says what the page does
"""
from __future__ import annotations

import argparse
import html
import json
import re
import sys
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

PAGE = "https://docs.aws.amazon.com/STS/latest/APIReference/API_AssumeRoleWithWebIdentity.html"
GUIDE = "https://docs.aws.amazon.com/IAM/latest/UserGuide/reference_policies_iam-condition-keys.html"
GUIDE_ENTRY = "ck_roleauthorizedbyidp"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/sts-web-identity-session-claims.json"

CLAIM = r"(?P<claim>https://aws\.amazon\.com/(?P<short>[a-z][a-z0-9_]*))"
CODE = r"(?P<code>[A-Z][A-Za-z]*)"
# The RoleSessionName parameter's sentences on the claim naming the session.
NAME_CLAIM_RE = re.compile(rf"^Your identity provider can name the session instead, by including the {CLAIM} claim "
                           r"in the identity token\.$")
NAME_WINS_RE = re.compile(r"^When the token carries that claim, its value names the session; otherwise the "
                          r"(?P<member>[A-Z][A-Za-z]*) parameter names it\.$")
NAME_AGREE_RE = re.compile(r"^You must supply one or the other, and if you supply both they must match exactly, "
                           r"including letter case\.$")
NAME_REFUSED_RE = re.compile(rf"^AWS STS returns {CODE} when the request omits the (?P<member>[A-Z][A-Za-z]*) "
                             r"parameter and the token carries no (?P<short>[a-z][a-z0-9_]*) claim, or when the two "
                             r"disagree\.$")
NAME_CONSTRAINED_RE = re.compile(r"^The (?P<short>[a-z][a-z0-9_]*) claim must meet the same length and character "
                                 r"constraints as the (?P<member>[A-Z][A-Za-z]*) parameter\.$")
NAME_INVALID_RE = re.compile(rf"^AWS STS returns {CODE} when the claim falls outside them\.$")
# The DurationSeconds parameter's sentences on the claim limiting the session.
DURATION_CLAIM_RE = re.compile(rf"^Your identity provider can limit the session instead, by including the {CLAIM} "
                               r"claim in the identity token\.$")
DURATION_LOWER_RE = re.compile(r"^When the token carries that claim, AWS STS uses the lower of the claim and the "
                               r"duration the request asks for, so the (?P<short>[a-z][a-z0-9_]*) claim can shorten a "
                               r"session but never lengthen one\.$")
DURATION_RANGE_RE = re.compile(r"^The (?P<short>[a-z][a-z0-9_]*) claim must be a whole number of seconds from "
                               r"(?P<least>[1-9][0-9]*) seconds \([^)]*\) to (?P<most>[1-9][0-9]*) seconds \([^)]*\), "
                               r"supplied either as a JSON number or as a numeric string\.$")
DURATION_INVALID_RE = re.compile(rf"^AWS STS returns {CODE} when the claim falls outside that range or is not a "
                                 r"whole number\.$")
# The RoleArn parameter's sentences on the claim limiting the roles a token assumes.
ROLE_CLAIM_RE = re.compile(rf"^Your identity provider can limit which roles you can assume, by including the {CLAIM} "
                           r"claim in the identity token\.$")
ROLE_INCLUDED_RE = re.compile(r"^When the token carries that claim, the claim's list of role ARNs must include the value "
                              r"of this parameter\.$")
ROLE_INVALID_RE = re.compile(rf"^Otherwise, AWS STS returns {CODE}\.$")
ROLE_UNCLAIMED_RE = re.compile(r"^When the token does not carry the claim, only the role's trust policy limits which "
                               r"roles you can assume\.$")
ROLE_KEY_RE = re.compile(r"^When the claim authorizes the role, AWS STS sets the (?P<key>sts:[A-Za-z]+) condition key "
                         r"to (?P<value>true|false) for the request\.$")
# The IAM User Guide's entry for that key.
GUIDE_FORMATS_RE = re.compile(r"^AWS STS supports two formats for the claim value:$")
GUIDE_AUTHORIZED_RE = re.compile(rf"^The value is (?P<value>true|false) when the token includes the {CLAIM} claim and "
                                 r"the requested role ARN matches a value in the claim\.$")
GUIDE_UNCLAIMED_RE = re.compile(r"^The value is (?P<value>true|false) when the token does not include the claim\.$")
GUIDE_INVALID_RE = re.compile(rf"^When the token includes the claim but the requested role ARN does not match a value "
                              rf"in the claim, the AssumeRoleWithWebIdentity call returns an {CODE} error\.$")
ARRAY_LABEL = "JSON array (recommended):"
DELIMITED_LABEL_RE = re.compile(r"^[A-Z][a-z]+-delimited string:$")


def _text(fragment: str) -> str:
    return re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", "", fragment))).strip()


def parameter(page: str, name: str) -> list[str]:
    """The sentences of the request parameter's description, each paragraph's in turn."""
    found = re.findall(r"<dt>\s*<span class=\"term\">\s*<b>\s*" + re.escape(name) + r"\s*</b>\s*</span>\s*</dt>\s*"
                       r"<dd>(.*?)</dd>", page, re.S)
    if len(found) != 1:
        raise ValueError(f"{PAGE} describes the {name} parameter {len(found)} times, not once: its layout changed")
    return [sentence for paragraph in re.findall(r"<p\b[^>]*>(.*?)</p>", found[0], re.S)
            for sentence in re.split(r"(?<=\.)\s+(?=[A-Z])", _text(paragraph)) if sentence]


def _one(pattern: re.Pattern, sentences: list[str], what: str, page: str = PAGE) -> re.Match:
    found = [match for match in map(pattern.match, sentences) if match is not None]
    if len(found) != 1:
        raise ValueError(f"{page} no longer says in one sentence {what}: its wording changed")
    return found[0]


def _same(matches: list[re.Match], field: str, value: str, what: str, page: str = PAGE) -> None:
    if any(match.group(field) != value for match in matches):
        raise ValueError(f"{page} names {what} otherwise in its sentences on it: its wording changed")


def session_name(page: str) -> dict:
    """The claim naming the session, the parameter it stands beside, and the codes STS refuses with."""
    sentences = parameter(page, "RoleSessionName")
    claim = _one(NAME_CLAIM_RE, sentences, "which claim names the session")
    wins = _one(NAME_WINS_RE, sentences, "that the claim names the session over the parameter")
    agree = _one(NAME_AGREE_RE, sentences, "that the claim and the parameter must agree")
    refused = _one(NAME_REFUSED_RE, sentences, "what STS answers a request naming no session or two")
    constrained = _one(NAME_CONSTRAINED_RE, sentences, "what the claim naming the session must meet")
    invalid = _one(NAME_INVALID_RE, sentences, "what STS answers a claim outside the parameter's constraints")
    _same([wins, refused, constrained], "member", "RoleSessionName", "the parameter naming the session")
    _same([refused, constrained], "short", claim.group("short"), "the claim naming the session")
    return {"member": "RoleSessionName", "claim": claim.group("claim"), "refused": refused.group("code"),
            "invalid": invalid.group("code"),
            "sentences": [match.group(0) for match in (claim, wins, agree, refused, constrained, invalid)]}


def session_duration(page: str) -> dict:
    """The claim limiting the session, the parameter it stands beside, its least and most seconds, and the code STS
    refuses a claim outside them with."""
    sentences = parameter(page, "DurationSeconds")
    claim = _one(DURATION_CLAIM_RE, sentences, "which claim limits the session")
    lower = _one(DURATION_LOWER_RE, sentences, "that the lower of the claim and the request's duration applies")
    bounds = _one(DURATION_RANGE_RE, sentences, "the seconds the claim limiting the session takes")
    invalid = _one(DURATION_INVALID_RE, sentences, "what STS answers a claim outside those seconds")
    _same([lower, bounds], "short", claim.group("short"), "the claim limiting the session")
    least, most = int(bounds.group("least")), int(bounds.group("most"))
    if least >= most:
        raise ValueError(f"{PAGE} gives the claim limiting the session {least} to {most} seconds, no range")
    return {"member": "DurationSeconds", "claim": claim.group("claim"), "least": least, "most": most,
            "invalid": invalid.group("code"),
            "sentences": [match.group(0) for match in (claim, lower, bounds, invalid)]}


def guide_entry(guide: str) -> tuple[str, str]:
    """The key the IAM User Guide's entry for the roles claim's key names, and the entry's description."""
    found = re.findall(r"<dt>((?:(?!</dt>).)*id=\"" + GUIDE_ENTRY + r"\"(?:(?!</dt>).)*)</dt>\s*<dd>(.*?)</dd>",
                       guide, re.S)
    if len(found) != 1:
        raise ValueError(f"{GUIDE} describes the key {GUIDE_ENTRY} {len(found)} times, not once: its layout changed")
    return _text(found[0][0]), found[0][1]


def _examples(entry: str) -> tuple[list[str], str, str]:
    """The roles claim's array example, the label of the delimited format, and the delimiter its example puts between
    the array example's ARNs."""
    labels = [_text(label) for label in re.findall(r"<p>\s*<b>(.*?)</b>\s*</p>", entry, re.S)]
    examples = []
    for code in re.findall(r"<pre\b[^>]*>.*?<code[^>]*>(.*?)</code>\s*</pre>", entry, re.S):
        try:
            examples.append(json.loads("{" + html.unescape(re.sub(r"<[^>]+>", "", code)) + "}"))
        except ValueError:
            continue
    claimed = [example for example in examples if len(example) == 1 and next(iter(example)).startswith("https://")]
    delimited = [label for label in labels if DELIMITED_LABEL_RE.match(label)]
    if ARRAY_LABEL not in labels or len(delimited) != 1 or len(claimed) != 2:
        raise ValueError(f"{GUIDE} no longer gives the roles claim as a JSON array and a delimited string, each with an "
                         f"example: its wording changed")
    (array_claim, array), (string_claim, string) = (next(iter(example.items())) for example in claimed)
    if array_claim != string_claim or not isinstance(array, list) or len(array) < 2 \
            or not all(isinstance(arn, str) and arn.startswith("arn:") for arn in array) \
            or not isinstance(string, str) or not string.startswith(array[0]) or not string.endswith(array[-1]):
        raise ValueError(f"{GUIDE} gives the roles claim's two examples with other claims or other ARNs")
    delimiter = string[len(array[0]):len(string) - len(array[-1])] if len(array) == 2 else None
    if not delimiter or len(delimiter) != 1 or delimiter.isalnum() or delimiter.join(array) != string:
        raise ValueError(f"{GUIDE} gives the roles claim's delimited example with no single delimiter between the "
                         f"ARNs its array example lists")
    return array, delimited[0], delimiter


def session_role(page: str, guide: str) -> dict:
    """The claim limiting the roles a token assumes, the parameter it is matched with, the code STS refuses a role it
    does not list with, the condition key it sets and the key's two values, and the delimiter of its string format."""
    sentences = parameter(page, "RoleArn")
    claim = _one(ROLE_CLAIM_RE, sentences, "which claim limits the roles a token assumes")
    included = _one(ROLE_INCLUDED_RE, sentences, "that the claim's list must include the role")
    invalid = _one(ROLE_INVALID_RE, sentences, "what STS answers a role the claim does not list")
    unclaimed = _one(ROLE_UNCLAIMED_RE, sentences, "what limits the roles of a token without the claim")
    key = _one(ROLE_KEY_RE, sentences, "the condition key the claim sets")
    term, entry = guide_entry(guide)
    noted = [sentence for paragraph in re.findall(r"<p\b[^>]*>(.*?)</p>", entry, re.S)
             for sentence in re.split(r"(?<=\.)\s+(?=[A-Z])", _text(paragraph)) if sentence]
    formats = _one(GUIDE_FORMATS_RE, noted, "that the roles claim takes two formats", GUIDE)
    authorized = _one(GUIDE_AUTHORIZED_RE, noted, "the key's value when the claim lists the role", GUIDE)
    absent = _one(GUIDE_UNCLAIMED_RE, noted, "the key's value without the claim", GUIDE)
    refused = _one(GUIDE_INVALID_RE, noted, "what STS answers a role the claim does not list", GUIDE)
    _same([authorized], "claim", claim.group("claim"), "the roles claim", GUIDE)
    _same([refused], "code", invalid.group("code"), "the code a role the claim does not list is refused with", GUIDE)
    _same([authorized], "value", key.group("value"), "the key's value when the claim lists the role", GUIDE)
    if authorized.group("value") == absent.group("value"):
        raise ValueError(f"{GUIDE} gives the key one value with the claim and without it")
    if term != key.group("key"):
        raise ValueError(f"{GUIDE} describes {term} at {GUIDE_ENTRY}, not {key.group('key')}")
    array, delimited, delimiter = _examples(entry)
    return {"member": "RoleArn", "claim": claim.group("claim"), "invalid": invalid.group("code"),
            "key": key.group("key"), "authorized": authorized.group("value"), "unclaimed": absent.group("value"),
            "delimiter": delimiter,
            "sentences": [match.group(0) for match in (claim, included, invalid, unclaimed, key)],
            "guideSentences": [formats.group(0), ARRAY_LABEL, delimited, authorized.group(0), absent.group(0),
                               refused.group(0)]}


def build(page: str, guide: str) -> dict:
    return {
        "_source": {
            "pages": [PAGE, GUIDE + "#" + GUIDE_ENTRY],
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The AWS STS API reference's sentences on the token claims naming, limiting and authorizing an "
                    "AssumeRoleWithWebIdentity session, and the IAM User Guide's on the key the roles claim sets, "
                    "copied as they stand with the claims, parameters, error codes, seconds and key values they name.",
        },
        "sessionName": session_name(page),
        "sessionDuration": session_duration(page),
        "sessionRole": session_role(page, guide),
    }


def fetch_url(url: str) -> str:
    request = urllib.request.Request(url, headers={"User-Agent": "floci-tools"})
    with urllib.request.urlopen(request, timeout=60) as response:
        return response.read().decode("utf-8")


def fetch_all(fetch=fetch_url) -> tuple[str, str]:
    """The STS API reference page and the IAM User Guide page, in that order."""
    return fetch(PAGE), fetch(GUIDE)


def stale(vendored: dict, page: str, guide: str) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    built = build(page, guide)
    return any(vendored.get(key) != built[key] for key in built if key != "_source")


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the page")
    args = parser.parse_args(argv)
    try:
        page, guide = fetch_all(fetch)
    except OSError as e:
        print(f"error: could not read {PAGE} or {GUIDE} ({e})", file=sys.stderr)
        return 2
    if args.verify:
        vendored = json.loads(OUTPUT.read_text(encoding="utf-8"))
        if stale(vendored, page, guide):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the AWS STS API reference and the IAM "
                  f"User Guide do: run tools/aws/fetch_sts_web_identity_session_claims.py and then make "
                  f"iam-authorized-actions-sync", file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the AWS STS API reference and the IAM User Guide")
        return 0
    OUTPUT.write_text(json.dumps(build(page, guide), indent=2) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
