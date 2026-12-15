#!/usr/bin/env python3
"""Vendor what the IAM user guide says about the session tags a federated assume passes into
tools/aws/sources/sts-session-tags.json, a source of the authorized actions table.

AWS's Service Reference gives AssumeRoleWithSAML and AssumeRoleWithWebIdentity the keys `aws:RequestTag/${TagKey}`
and `aws:TagKeys` but lists no authorized actions for either operation, and botocore models no tags on their requests:
an identity provider passes them in the assertion or the token. The IAM user guide's page on session tags says where,
and what passing them needs:

    When using session tags, trust policies for all roles connected to the identity provider (IdP) passing tags must
    have the sts:TagSession permission.

    To pass SAML attributes as session tags, include the Attribute element with the Name attribute set to
    https://aws.amazon.com/SAML/Attributes/PrincipalTag:{TagKey}.

    The nested claim format uses a structure within the https://aws.amazon.com/tags namespace in the JWT.

    https://docs.aws.amazon.com/IAM/latest/UserGuide/id_session-tags.html

This script copies those sentences as they stand, with what each names: the SAML attribute or the token claim each
"Passing session tags using <Operation>" section carries the tags in (`federated`), the action a role an identity
provider is connected to needs of its trust policy, the key a request passing tags carries them as and the key the
session's later requests carry them as. A section naming neither is not read here. Nothing in the output is written by
hand; regen_iam_authorized_actions.py reads it.

Run from anywhere in the repo:
    python3 tools/aws/fetch_sts_session_tags.py           # rewrite the vendored file from the page
    python3 tools/aws/fetch_sts_session_tags.py --verify  # online: the file still says what the page does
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

PAGE = "https://docs.aws.amazon.com/IAM/latest/UserGuide/id_session-tags.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/sts-session-tags.json"

OPERATION_HEADING_RE = re.compile(r"^Passing session tags using (?P<operation>[A-Z][A-Za-z]+)$")
# The attribute and the claim are read from the markup, where the page nests the tag key's placeholder and a link
# inside the code element naming them.
def _markup(sentence: str) -> str:
    """A sentence's pattern as the page's markup carries it, any whitespace between its words."""
    return sentence.replace(" ", r"\s+")


ATTRIBUTE_RE = re.compile(_markup(r"\bTo pass SAML attributes as session tags, include the <code[^>]*>Attribute</code> "
                                  r"element with the <code[^>]*>Name</code> attribute set to "
                                  r"<code[^>]*>(?P<attribute>.*?)</code>\."), re.S)
CLAIM_RE = re.compile(_markup(r"\bThe nested claim format uses a structure within the <code[^>]*>(?P<claim>.*?)</code> "
                              r"namespace in the JWT\."), re.S)
IDP_RE = re.compile(r"\bWhen using session tags, trust policies for all roles connected to the identity provider "
                    r"\(IdP\) passing tags must have the (?P<action>sts:[A-Za-z]+) permission\.")
REQUEST_KEY_RE = re.compile(r"\b(?P<key>aws:RequestTag) [–-] Compares the tag key-value pair passed in the request "
                            r"with the tag pair you specified in the policy\.")
SESSION_KEY_RE = re.compile(r"\bWhen you use the session credentials to make a subsequent request, the request "
                            r"context includes the (?P<key>aws:PrincipalTag) context key\.")


def text(fragment: str) -> str:
    """A fragment of a page as text, spaces collapsed, and none left before a mark an inline tag ends ahead of."""
    collapsed = re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", " ", fragment))).strip()
    return re.sub(r" (?=[.,;)])", "", re.sub(r"\( ", "(", collapsed))


def code_text(fragment: str) -> str:
    """A code element's text, whatever markup the page puts inside it."""
    return re.sub(r"\s+", "", html.unescape(re.sub(r"<[^>]+>", "", fragment)))


def body(page: str) -> str:
    """The page's own content, its navigation left out."""
    match = re.search(r'<div id="main-col-body">(?P<body>.*?)(?:<div class="prev-next"|$)', page, re.S)
    return match.group("body") if match else page


def sections(page: str) -> dict[str, str]:
    """Each second-level section of the page as its markup, under its heading as text."""
    parts = re.split(r"<h2[^>]*>(.*?)</h2>", body(page), flags=re.S)
    return {text(parts[i]): parts[i + 1] for i in range(1, len(parts) - 1, 2)}


def _sentence(pattern: re.Pattern, where: str, what: str) -> re.Match:
    found = pattern.search(where)
    if found is None:
        raise ValueError(f"{PAGE} no longer says {what}: its layout or its wording changed")
    return found


def build(fetch) -> dict:
    page = fetch(PAGE)
    whole = text(body(page))
    federated = []
    for heading, markup in sections(page).items():
        operation = OPERATION_HEADING_RE.match(heading)
        if operation is None:
            continue
        attribute = ATTRIBUTE_RE.search(markup)
        claim = CLAIM_RE.search(markup)
        if attribute is not None:
            federated.append({"operation": operation.group("operation"),
                              "attribute": code_text(attribute.group("attribute")),
                              "row": text(attribute.group(0).replace(attribute.group("attribute"),
                                                                     code_text(attribute.group("attribute"))))})
        elif claim is not None:
            federated.append({"operation": operation.group("operation"), "claim": code_text(claim.group("claim")),
                              "row": text(claim.group(0))})
    if not federated:
        raise ValueError(f"{PAGE} names no attribute or claim an identity provider passes tags in: its layout changed")
    idp = _sentence(IDP_RE, whole, "which action a role an identity provider passes tags to needs of its trust")
    request = _sentence(REQUEST_KEY_RE, whole, "which key the tags a request passes are present as")
    session = _sentence(SESSION_KEY_RE, whole, "which key a session's later requests carry its tags as")
    return {
        "_source": {
            "page": PAGE,
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The page's sentences on the session tags a federated assume passes, copied as they stand, with "
                    "what each names: the SAML attribute or the token claim each operation's section carries them "
                    "in, the action a role an identity provider is connected to needs of its trust policy, and the "
                    "keys a request and the session's later requests carry them as.",
        },
        "federated": sorted(federated, key=lambda entry: entry["operation"]),
        "permission": {"action": idp.group("action"), "identityProvider": idp.group(0)},
        "requestKey": {"key": request.group("key"), "sentence": request.group(0)},
        "sessionKey": {"key": session.group("key"), "sentence": session.group(0)},
    }


def fetch_url(url: str) -> str:
    request = urllib.request.Request(url, headers={"User-Agent": "floci-tools"})
    with urllib.request.urlopen(request, timeout=60) as response:
        return response.read().decode("utf-8")


def stale(vendored: dict, page: str) -> bool:
    """Whether the page now gives something other than the vendored file, its date aside."""
    built = build(lambda url: page)
    return {key: value for key, value in vendored.items() if key != "_source"} != {
        key: value for key, value in built.items() if key != "_source"}


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the page")
    args = parser.parse_args(argv)
    try:
        page = fetch(PAGE)
    except OSError as e:
        print(f"error: could not read the IAM user guide's session tags page ({e})", file=sys.stderr)
        return 2
    if args.verify:
        vendored = json.loads(OUTPUT.read_text(encoding="utf-8"))
        if stale(vendored, page):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the IAM user guide does: run "
                  f"tools/aws/fetch_sts_session_tags.py and then make iam-authorized-actions-sync", file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the IAM user guide")
        return 0
    built = build(lambda url: page)
    OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(built['federated'])} operations)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
