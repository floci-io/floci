#!/usr/bin/env python3
"""Vendor the session policies Amazon Cognito limits an identity pool's guests with into
tools/aws/sources/cognito-guest-session-policy.json, a source of the IAM authorized actions table.

The Amazon Cognito developer guide's page on IAM roles gives the inline policy whole, for the Regions enabled by
default, and what every other Region's leaves out of it:

    Amazon Cognito adds the following inline policy to sessions for your users in AWS Regions that are enabled by
    default. ...
    {"Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Action": ["cloudwatch:*", ...], "Resource": ["*"]}]}
    For all other Regions, the inline scope-down policy includes everything listed in the default Regions except for
    the following Action statements.
    "cognito-sync:*", "sumerian:View*", ...

and names the AWS managed policy it applies beside it:

    Amazon Cognito also applies an AWS managed policy as a session policy to the enhanced-flow sessions of
    unauthenticated guests. This policy limits the scope of unauthenticated users' permissions with the policy
    AmazonCognitoUnAuthedIdentitiesSessionPolicy.

This script copies the policy, the actions left out and the managed policy's name. A page that words any of them
otherwise is refused, so a reworded page fails rather than giving a policy. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_cognito_guest_session_policy.py           # rewrite the vendored file
    python3 tools/aws/fetch_cognito_guest_session_policy.py --verify  # online: the file still says what the page does
"""
from __future__ import annotations

import argparse
import html
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

from vendored_sources import fetch_url

PAGE = "https://docs.aws.amazon.com/cognito/latest/developerguide/iam-roles.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/cognito-guest-session-policy.json"
# The sentences the inline policy, the actions other Regions leave out of it and the managed policy's name follow.
INLINE = ("Amazon Cognito adds the following inline policy to sessions for your users in AWS Regions that are enabled "
          "by default.")
EXCEPT = ("For all other Regions, the inline scope-down policy includes everything listed in the default Regions "
          "except for the following Action statements.")
MANAGED = ("Amazon Cognito also applies an AWS managed policy as a session policy to the enhanced-flow sessions of "
           "unauthenticated guests.")
MANAGED_RE = re.compile(r"This policy limits the scope of unauthenticated users' permissions with the policy "
                        r"(?P<name>[A-Za-z0-9]+)\.")
ACTION_RE = re.compile(r"^[a-z0-9-]+:[A-Za-z*]+$")
PARAGRAPH_RE = re.compile(r"<p\b[^>]*>(?P<body>.*?)</p>", re.S)
PRE_RE = re.compile(r"<pre\b[^>]*>(?P<pre>.*?)</pre>", re.S)


def _text(fragment: str) -> str:
    text = html.unescape(re.sub(r"<[^>]+>", "", fragment)).replace("\u2019", "'")
    return re.sub(r"\s+", " ", text).strip()


def _paragraph(page: str, sentence: str) -> tuple[str, int]:
    """The one paragraph of the page that starts with `sentence`, and where it ends."""
    found = [(text, paragraph.end()) for paragraph in PARAGRAPH_RE.finditer(page)
             for text in [_text(paragraph.group("body"))] if text.startswith(sentence)]
    if len(found) != 1:
        raise ValueError(f"{PAGE} no longer says once '{sentence}': its wording changed")
    return found[0]


def _example(page: str, sentence: str) -> str:
    """The first code block after the paragraph that starts with `sentence`."""
    pre = PRE_RE.search(page, _paragraph(page, sentence)[1])
    if pre is None:
        raise ValueError(f"{PAGE} gives no code after '{sentence}': its layout changed")
    return _text(pre.group("pre"))


def _json(text: str, sentence: str):
    try:
        return json.loads(text)
    except ValueError as e:
        raise ValueError(f"{PAGE} gives no JSON after '{sentence}' ({e}): its layout changed") from e


def _is_actions(value) -> bool:
    return (isinstance(value, list) and bool(value) and len(set(map(str, value))) == len(value)
            and all(isinstance(action, str) and ACTION_RE.match(action) for action in value))


def session_policies(page: str) -> dict:
    """The inline policy of the Regions enabled by default, the actions every other Region's leaves out, and the name
    of the managed policy applied beside either."""
    policy = _json(_example(page, INLINE), INLINE)
    statements = policy.get("Statement") if isinstance(policy, dict) else None
    if not (isinstance(statements, list) and len(statements) == 1 and isinstance(statements[0], dict)
            and set(statements[0]) == {"Effect", "Action", "Resource"} and statements[0]["Effect"] == "Allow"
            and _is_actions(statements[0]["Action"])):
        raise ValueError(f"{PAGE} gives an inline policy that is not one statement allowing actions: it changed")
    excepted = _json(f"[{_example(page, EXCEPT)}]", EXCEPT)
    if not _is_actions(excepted):
        raise ValueError(f"{PAGE} leaves {excepted} out of the other Regions' policy, which are not each an action")
    named = MANAGED_RE.search(_paragraph(page, MANAGED)[0])
    if named is None:
        raise ValueError(f"{PAGE} no longer names the managed policy after '{MANAGED}': its wording changed")
    return {"inlinePolicy": policy, "exceptInOtherRegions": excepted, "managedPolicy": named.group("name")}


def build(page: str) -> dict:
    return {
        "_source": {
            "page": PAGE,
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The session policies Amazon Cognito limits an identity pool's guests with, as the page gives "
                    "them: the inline one of the Regions enabled by default, the actions every other Region's leaves "
                    "out of it, and the AWS managed one applied beside it.",
        },
        **session_policies(page),
    }


def stale(vendored: dict, page: str) -> bool:
    """Whether the page now gives something other than the vendored file, its date aside."""
    return {key: value for key, value in vendored.items() if key != "_source"} != session_policies(page)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the page")
    args = parser.parse_args(argv)
    try:
        page = fetch(PAGE)
    except OSError as e:
        print(f"error: could not read the Amazon Cognito developer guide ({e})", file=sys.stderr)
        return 2
    if args.verify:
        if stale(json.loads(OUTPUT.read_text(encoding="utf-8")), page):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the Amazon Cognito developer guide "
                  f"does: run tools/aws/fetch_cognito_guest_session_policy.py and then make "
                  f"iam-authorized-actions-sync", file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the Amazon Cognito developer guide")
        return 0
    built = build(page)
    OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
