#!/usr/bin/env python3
"""Vendor the IAM and STS operations the STS API reference says a GetFederationToken or GetSessionToken session cannot
call, from each operation's page.

Each page lists the exceptions to the services its credentials reach, as GetSessionToken's does:

    The temporary security credentials created by GetSessionToken can be used to make API calls to any AWS service
    with the following exceptions:
      - You cannot call any IAM API operations unless MFA authentication information is included in the request.
      - You cannot call any AWS STS API except AssumeRole, GetCallerIdentity, GetScopedCredentials,
        GetWebIdentityToken, or GetDelegatedAccessToken.

    https://docs.aws.amazon.com/STS/latest/APIReference/API_GetSessionToken.html

This copies each exception as written, and reads from it whether MFA information lets the session call IAM's
operations and the STS operations it can call. An exception it cannot read is refused, so a new one is never dropped.

Each page also says whose credentials call the operation itself, which is copied as well:

    The GetSessionToken operation must be called by using the long-term AWS security credentials of an IAM user.

Run from anywhere in the repo:
    python3 tools/aws/fetch_sts_session_limits.py            # rewrite the vendored file in place
    python3 tools/aws/fetch_sts_session_limits.py --verify   # exit 1 when the pages no longer say what it holds
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

from fetch_iam_identifiers import text
from fetch_sqs_redrive_permissions import fetch_url

PAGES = {operation: f"https://docs.aws.amazon.com/STS/latest/APIReference/API_{operation}.html"
         for operation in ("GetFederationToken", "GetSessionToken")}
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/sts-session-limits.json"
# The list of exceptions, after the paragraph that opens it.
EXCEPTIONS_RE = re.compile(r"with the following exceptions:</p>\s*<div class=\"itemizedlist\">\s*<ul[^>]*>"
                           r"(?P<items>.*?)</ul>", re.S)
ITEM_RE = re.compile(r"<li\b[^>]*>(?P<item>.*?)</li>", re.S)
IAM_RE = re.compile(r"^You cannot call any IAM (?:API )?operations(?: using the AWS CLI or the AWS API\."
                    r"(?: This limitation does not apply to console sessions\.)?| (?P<mfa>unless MFA authentication "
                    r"information is included in the request)\.)$")
STS_RE = re.compile(r"^You cannot call any AWS STS (?:API|operations) except (?P<operations>[A-Z][A-Za-z]+"
                    r"(?:, [A-Z][A-Za-z]+)*,? or [A-Z][A-Za-z]+)\.$")


# The sentence saying the operation takes long-term credentials alone, in the words of either page.
CALLER_RE = re.compile(r"(?:You must call the (?P<called>[A-Z][A-Za-z]+) operation|The (?P<named>[A-Z][A-Za-z]+) operation "
                       r"must be called by) using the long-term (?:AWS )?security credentials of an IAM user\.")


def written(fragment: str) -> str:
    """A fragment of the page as text, as it reads: no space before the punctuation a tag left it beside."""
    return re.sub(r"\s+([.,])", r"\1", text(fragment))


def limits(operation: str, page: str) -> dict:
    """Whether MFA information lets the session `operation` creates call IAM's operations, the STS operations it can
    call, and the sentences saying so. Refused when the page gives either exception other than once, or one more."""
    found = EXCEPTIONS_RE.search(page)
    if found is None:
        raise ValueError(f"{PAGES[operation]} lists no exceptions: its layout or wording changed")
    iam, sts = [], []
    for item in ITEM_RE.finditer(found.group("items")):
        sentence = written(item.group("item"))
        if (hit := IAM_RE.match(sentence)) is not None:
            iam.append(hit)
        elif (hit := STS_RE.match(sentence)) is not None:
            sts.append(hit)
        else:
            raise ValueError(f"{PAGES[operation]} lists an exception this does not read: {sentence}")
    if len(iam) != 1 or len(sts) != 1:
        raise ValueError(f"{PAGES[operation]} lists {len(iam)} IAM and {len(sts)} STS exceptions, not one of each")
    callers = list(CALLER_RE.finditer(written(page)))
    if [hit.group("called") or hit.group("named") for hit in callers] != [operation]:
        raise ValueError(f"{PAGES[operation]} does not say once that {operation} is called with long-term credentials")
    return {"longTermCaller": True,
            "iamWithMfa": iam[0].group("mfa") is not None,
            "stsOperations": re.split(r",? or |, ", sts[0].group("operations")),
            "sentences": [callers[0].group(0), iam[0].group(0), sts[0].group(0)]}


def build(pages: dict[str, str]) -> dict:
    return {"_source": {"pages": [PAGES[operation] for operation in sorted(PAGES)],
                        "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
                        "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
                        "note": "By the operation creating the session, whether only long-term credentials call "
                                "it, whether MFA information lets the session call IAM's operations and the STS "
                                "operations it can call, with the sentences saying so, copied as written."},
            "limits": {operation: limits(operation, pages[operation]) for operation in sorted(PAGES)}}


def fetch_all(fetch=fetch_url) -> dict[str, str]:
    return {operation: fetch(url) for operation, url in PAGES.items()}


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    return vendored.get("limits") != build(pages)["limits"]


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true")
    args = parser.parse_args(argv)
    try:
        pages = fetch_all(fetch)
        built = build(pages)
    except (OSError, ValueError) as error:
        print(f"error: {error}", file=sys.stderr)
        return 2
    if args.verify:
        if stale(json.loads(OUTPUT.read_text(encoding="utf-8")), pages):
            print(f"error: {OUTPUT} differs from the STS API reference", file=sys.stderr)
            return 1
    else:
        OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    return 0


if __name__ == "__main__":
    sys.exit(main())
