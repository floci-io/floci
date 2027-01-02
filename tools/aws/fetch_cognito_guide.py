#!/usr/bin/env python3
"""Vendor the Amazon Cognito Developer Guide into tools/aws/sources/cognito-guide.json, a source of the IAM authorized
actions table, with what it and AWS's evaluation suite say of the session an identity pool opens for an identity.

The guide is read whole, every page its table of contents lists (`guide_corpus`), and these are derived from it:

- `identitySession`: the principal an identity pool assumes a role through and the action it assumes it with ("The
  role's trust policy must allow the sts:AssumeRoleWithWebIdentity action for the cognito-identity.amazonaws.com
  principal"); the operation of the enhanced flow that does so ("The GetCredentialsForIdentity API ... is functionally
  equivalent to calling GetOpenIdToken, then AssumeRoleWithWebIdentity"); the members of the guide's example requests
  of the action, each example as it stands (`examples`); the member taking the identity pool's token ("You can submit
  this token as the WebIdentityToken parameter in an AssumeRoleWithWebIdentity request"); the session policies a
  guest's request adds, by the guest policy each is ("The scope-down policy adds an Inline session policy and an AWS
  managed session policy"); and the name of the session, as AWS's evaluation suite measures it. The guide's example
  of the request is a basic-flow call an app makes itself, so its RoleSessionName is the app's: the suite's checks of
  GetCredentialsForIdentity compare the session the enhanced flow opens with a name, and the session name is that
  name, with the member of the guide's example request that passes it;
- `guestSessionPolicy`: the inline policy of the Regions enabled by default ("Amazon Cognito adds the following inline
  policy to sessions for your users in AWS Regions that are enabled by default"), the actions every other Region's
  leaves out of it ("For all other Regions, the inline scope-down policy includes everything listed in the default
  Regions except for the following Action statements"), and the AWS managed policy applied beside it ("Amazon Cognito
  also applies an AWS managed policy as a session policy to the enhanced-flow sessions of unauthenticated guests").

Each is read from a sentence the guide words exactly so, and a guide that words one otherwise is refused, so a reworded
guide fails rather than giving a session. Nothing in the output is written by hand.

Sources:
    https://docs.aws.amazon.com/cognito/latest/developerguide/toc-contents.json
    https://github.com/aws/aws-emulator-evaluation-suite/tree/main/behavioral (CC0-1.0)

Run from anywhere in the repo:
    python3 tools/aws/fetch_cognito_guide.py           # rewrite the vendored file
    python3 tools/aws/fetch_cognito_guide.py --verify  # online: the file still says what the guide and suite do
"""
from __future__ import annotations

import argparse
import ast
import json
import re
import sys
from collections.abc import Callable, Mapping
from datetime import datetime, timezone
from pathlib import Path

import guide_corpus
from fetch_access_denied_forms import ARCHIVE, SUITE, checks, fetch_archive
from vendored_sources import fetch_url

GUIDE = "https://docs.aws.amazon.com/cognito/latest/developerguide/"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/cognito-guide.json"
# What a refresh compares: the guide and what is read of it, not the date or the suite's commit.
FIELDS = ("identitySession", "guestSessionPolicy", "corpus")

TRUST_RE = re.compile(r"\bThe role's trust policy must allow the (?P<action>[a-z0-9-]+:[A-Za-z]+) action for the "
                      r"(?P<principal>[a-z0-9-]+(?:\.[a-z0-9-]+)+) principal\b")
ENHANCED_RE = re.compile(r"\bThe (?P<operation>[A-Z][A-Za-z]+) API can be called after you establish an identity ID\. "
                         r"This operation is functionally equivalent to calling (?P<token>[A-Z][A-Za-z]+), then "
                         r"(?P<assume>[A-Z][A-Za-z]+)\.")
TOKEN_RE = re.compile(r"^The response to a (?P<operation>[A-Z][A-Za-z]+) API request is a token that Amazon Cognito "
                      r"generates\. You can submit this token as the (?P<member>[A-Z][A-Za-z]+) parameter in an "
                      r"(?P<assume>[A-Z][A-Za-z]+) request\.$")
POLICIES_RE = re.compile(r"\bThe scope-down policy adds an (?P<inlinePolicy>Inline session policy) and an AWS "
                         r"(?P<managedPolicy>managed session policy) to the IAM policies\b")
REQUEST_LEAD_RE = re.compile(r"^(?P<assume>[A-Z][A-Za-z]+)\(\) - Your app calls AWS STS directly to exchange the "
                             r"Amazon Cognito OpenID token for temporary AWS credentials$")
REQUEST_RE = re.compile(r"^POST (?P<action>[a-z0-9-]+:[A-Za-z]+)\s*(?P<body>\{.*\})\s*$", re.S)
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
# How a boto3 client names an operation's method: its words, lowercased and joined by underscores.
WORD_RE = re.compile(r"[A-Z][a-z0-9]*")


def _is_actions(value) -> bool:
    return (isinstance(value, list) and bool(value) and len(set(map(str, value))) == len(value)
            and all(isinstance(action, str) and ACTION_RE.match(action) for action in value))


def guest_session_policy(corpus: dict, said: list[str]) -> dict:
    """The inline policy of the Regions enabled by default, the actions every other Region's leaves out, and the name
    of the managed policy applied beside either."""
    inline = [block for block in corpus["blocks"] if (block["lead"] or "").startswith(INLINE)]
    policy = inline[0].get("json") if len(inline) == 1 else None
    statements = policy.get("Statement") if isinstance(policy, dict) else None
    if not (isinstance(statements, list) and len(statements) == 1 and isinstance(statements[0], dict)
            and set(statements[0]) == {"Effect", "Action", "Resource"} and statements[0]["Effect"] == "Allow"
            and _is_actions(statements[0]["Action"])):
        raise ValueError("the guide gives no one inline policy of one statement allowing actions: it was reworded")
    try:
        excepted = json.loads(f"[{guide_corpus.block(corpus, EXCEPT, 'actions other Regions leave out')['text']}]")
    except json.JSONDecodeError as e:
        raise ValueError(f"the guide's actions other Regions leave out are no JSON ({e}): it was reworded") from e
    if not _is_actions(excepted):
        raise ValueError(f"the guide leaves {excepted} out of the other Regions' policy, which are not each an action")
    managed = [paragraph for paragraph in said if paragraph.startswith(MANAGED)]
    named = MANAGED_RE.search(managed[0].replace("\u2019", "'")) if len(managed) == 1 else None
    if named is None:
        raise ValueError(f"the guide no longer names the managed policy after '{MANAGED}': it was reworded")
    return {"inlinePolicy": policy, "exceptInOtherRegions": excepted, "managedPolicy": named.group("name")}


def method(operation: str) -> str:
    """The boto3 client method of `operation`."""
    return "_".join(word.lower() for word in WORD_RE.findall(operation))


def compared_names(source: str) -> set[str]:
    """The names a check compares something with: each string a module-level name of the check is bound to, where the
    check formats that name last into a string it writes."""
    tree = ast.parse(source)
    bound = {target.id: node.value.value for node in tree.body if isinstance(node, ast.Assign)
             and isinstance(node.value, ast.Constant) and isinstance(node.value.value, str)
             for target in node.targets if isinstance(target, ast.Name)}
    return {bound[last.value.id] for node in ast.walk(tree) if isinstance(node, ast.JoinedStr) and node.values
            for last in [node.values[-1]] if isinstance(last, ast.FormattedValue)
            and isinstance(last.value, ast.Name) and last.value.id in bound}


def measured_session(suite: tuple[str, dict[str, str]], operation: str, examples: list[dict]) -> tuple[str, str, list]:
    """The member of the guide's example requests passing the session name and the name, as the suite's checks of
    `operation` compare its session with it, and those checks' paths: the one value an example request gives a member
    that the checks compare a session with."""
    _, sources = suite
    called = f".{method(operation)}("
    read = {path: compared_names(source) for path, source in sources.items() if called in source}
    found = {(member, value) for member, value in ((member, value) for example in examples
                                                     for member, value in example.items())
             if any(value in names for names in read.values())}
    if len(found) != 1:
        raise ValueError(f"the suite's checks of {operation} compare a session with {len(found)} names of the guide's "
                         f"example requests, not one: {sorted(found)}")
    member, value = found.pop()
    return member, value, sorted(path for path, names in read.items() if value in names)


def identity_session(corpus: dict, said: list[str], suite: tuple[str, dict[str, str]]) -> tuple[dict, list[str]]:
    """The session an identity pool opens for an identity, and the paths of the suite's checks measuring its name."""
    trust = guide_corpus.one(TRUST_RE, said, "the action and principal an identity pool assumes a role with")
    action = trust.group("action")
    enhanced = guide_corpus.one(ENHANCED_RE, said, "the operation of the enhanced flow")
    if enhanced.group("assume") != action.split(":", 1)[1]:
        raise ValueError(f"the enhanced flow is {enhanced.group('assume')}, not the action {action} a role allows")
    tokens = [match for match in (TOKEN_RE.match(paragraph) for paragraph in said)
              if match and match.group("operation") == enhanced.group("token")]
    if len(tokens) != 1 or tokens[0].group("assume") != enhanced.group("assume"):
        raise ValueError(f"the guide names the member taking {enhanced.group('token')}'s token {len(tokens)} times")
    examples = []
    for block in guide_corpus.blocks_led(corpus, REQUEST_LEAD_RE):
        request = REQUEST_RE.match(block["text"])
        body = json.loads(request.group("body")) if request else None
        if request is None or request.group("action") != action or not isinstance(body, dict) or not all(
                isinstance(value, str) for value in body.values()):
            raise ValueError(f"an example request of {action} reads otherwise: {block['text']!r}")
        examples.append(body)
    members = list(dict.fromkeys(member for example in examples for member in example))
    if not examples or tokens[0].group("member") not in members:
        raise ValueError(f"the guide's example requests of {action} pass no {tokens[0].group('member')}")
    member, value, measured = measured_session(suite, enhanced.group("operation"), examples)
    policies = guide_corpus.one(POLICIES_RE, said, "the session policies a guest's request adds")
    return {"principal": trust.group("principal"), "action": action, "operation": enhanced.group("operation"),
            "members": members, "examples": examples, "token": tokens[0].group("member"),
            "sessionName": {"member": member, "value": value}, "sessionPolicies": policies.groupdict()}, measured


def build(pages: Mapping[str, str], suite: tuple[str, dict[str, str]]) -> dict:
    corpus = guide_corpus.corpus(pages)
    said = [statement["text"] for statement in corpus["statements"]]
    session, measured = identity_session(corpus, said, suite)
    return {
        "_source": {
            "pages": [GUIDE + "toc-contents.json"],
            "suite": SUITE,
            "commit": suite[0],
            "checks": measured,
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Every page of the Amazon Cognito Developer Guide, its statements, led lists, code blocks and "
                    "tables copied as they stand (corpus), what it says of the session an identity pool opens for an "
                    "identity, the session's name as AWS's evaluation suite measures it, and the session policies of "
                    "an identity pool's guests.",
        },
        "identitySession": session,
        "guestSessionPolicy": guest_session_policy(corpus, said),
        "corpus": corpus,
    }


def suite_checks(operation: str, fetch: Callable[[str], bytes] = fetch_archive) -> tuple[str, dict[str, str]]:
    """The commit of the suite and each of its checks calling `operation`'s client method, by path."""
    called = f".{method(operation)}("
    return checks(fetch(ARCHIVE), lambda batch: (called in source for source in batch))


def fetch_all(fetch: Callable[[str], str] = fetch_url,
              fetch_suite: Callable[[str], bytes] = fetch_archive) -> tuple[dict[str, str], tuple[str, dict[str, str]]]:
    """Every page of the guide, and the suite's checks of the operation of the enhanced flow the guide names."""
    pages = guide_corpus.fetch_guide(GUIDE, fetch)
    said = [statement["text"] for statement in guide_corpus.corpus(pages)["statements"]]
    operation = guide_corpus.one(ENHANCED_RE, said, "the operation of the enhanced flow").group("operation")
    return pages, suite_checks(operation, fetch_suite)


def stale(vendored: Mapping, pages: Mapping[str, str], suite: tuple[str, dict[str, str]]) -> bool:
    """Whether the guide or the suite now gives something other than the vendored file, its date and commit aside."""
    built = build(pages, suite)
    return any(vendored.get(field) != built[field] for field in FIELDS)


def main(argv: list[str] | None = None, fetch: Callable[[str], str] = fetch_url,
         fetch_suite: Callable[[str], bytes] = fetch_archive) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the guide")
    args = parser.parse_args(argv)
    try:
        pages, suite = fetch_all(fetch, fetch_suite)
    except OSError as e:
        print(f"error: could not read the Amazon Cognito Developer Guide or AWS's evaluation suite ({e})",
              file=sys.stderr)
        return 2
    if args.verify:
        if stale(json.loads(OUTPUT.read_text(encoding="utf-8")), pages, suite):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the guide does: run "
                  f"tools/aws/fetch_cognito_guide.py and then make iam-authorized-actions-sync", file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the Amazon Cognito Developer Guide")
        return 0
    built = build(pages, suite)
    OUTPUT.write_text(guide_corpus.dumps(built), encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(pages)} pages)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
