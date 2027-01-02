#!/usr/bin/env python3
"""Vendor the AWS KMS permissions the AWS KMS developer guide says a Parameter Store caller needs for a SecureString
parameter into tools/aws/sources/ssm-kms-permissions.json, a source of the IAM tables.

Parameter Store "relies on AWS KMS to encrypt and decrypt SecureString parameter values", calling AWS KMS on the
caller's behalf, and neither the Service Reference nor botocore says which calls those are. The guide's page on Parameter
Store does:

    To encrypt a standard SecureString parameter value, the user needs kms:Encrypt permission. To encrypt an advanced
    SecureString parameter value, the user needs kms:GenerateDataKey permission. To decrypt either type of
    SecureString parameter value, the user needs kms:Decrypt permission.

    https://docs.aws.amazon.com/kms/latest/developerguide/services-parameter-store.html

This script copies each of those sentences with the use, the tier and the action it names, and the page's sentences on
the things that decide a check beside them, each with what it names: the operation that writes a value of each tier
and the parameter of it giving the tier ("To create an advanced SecureString parameter, use the PutParameter operation
in the Systems Manager API. Set the value of Tier parameter to Advanced."), the parameter a read decrypts with ("set
the WithDecryption parameter of GetParameter to true. When you use WithDecryption, Parameter Store calls the AWS KMS
Decrypt operation on your behalf"), which the page says once for each tier in the same words, and the encryption
context Parameter Store sends ("Key: PARAMETER_ARN", "Value: The Amazon Resource Name (ARN) of the parameter that is
being encrypted").

A sentence in any other form is refused, so a reworded page fails rather than dropping a check. Nothing in the output is
written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_ssm_kms_permissions.py           # rewrite the vendored file
    python3 tools/aws/fetch_ssm_kms_permissions.py --verify  # online: the file still says what the page does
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

PAGE = "https://docs.aws.amazon.com/kms/latest/developerguide/services-parameter-store.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/ssm-kms-permissions.json"

# What a caller needs to encrypt a value of each tier, and to decrypt one of either.
PERMISSION_RE = re.compile(r"^To (?P<use>encrypt|decrypt) (?:an? (?P<tier>standard|advanced)|(?P<either>either) type "
                           r"of) SecureString parameter value, the user needs (?P<action>kms:[A-Za-z]+) "
                           r"permission\.$")
PERMISSION_START_RE = re.compile(r"^To (?:encrypt|decrypt) .*SecureString parameter value")
# Each use of a value the page gives a permission for, by the tiers PERMISSION_RE reads: encrypting a value of each
# tier, and decrypting one of either.
PERMISSION_USES = {("encrypt", "standard"), ("encrypt", "advanced"), ("decrypt", "either")}
# The operation that writes a value of each tier, and the sentence after it giving the parameter of its request that
# holds the tier and the value it holds for that tier, the default's or one set.
CREATE_RE = re.compile(r"^To create an? (?P<tier>standard|advanced) SecureString parameter, use the "
                       r"(?P<operation>[A-Z][A-Za-z]+) operation in the Systems Manager API\.$")
CREATE_START_RE = re.compile(r"^To create an? [a-z]+ SecureString parameter")
TIER_RE = re.compile(r"^(?:Omit the (?P<default>[A-Z][A-Za-z]+) parameter or specify a value of "
                     r"(?P<default_value>[A-Z][A-Za-z-]+), which is the default|Set the value of "
                     r"(?P<member>[A-Z][A-Za-z]+) parameter to (?P<value>[A-Z][A-Za-z-]+))\.$")
# The parameter a read decrypts with, and the AWS KMS operation Parameter Store calls for it.
OPTION_RE = re.compile(r"^To decrypt the parameter value before returning it, set the (?P<member>[A-Z][A-Za-z]+) "
                       r"parameter of (?P<operation>[A-Z][A-Za-z]+) to (?P<value>true|false)\.$")
CALLS_RE = re.compile(r"^When you use (?P<member>[A-Z][A-Za-z]+), Parameter Store calls the AWS KMS "
                      r"(?P<operation>[A-Z][A-Za-z]+) operation on your behalf to decrypt the parameter value\.$")
# The encryption context: what the page calls it, the key of its one pair, and whose ARN that pair holds.
CONTEXT_RE = re.compile(r"^Parameter Store uses the following (?P<named>[a-z]+(?: [a-z]+)*) in its cryptographic "
                        r"operations:$")
CONTEXT_KEY_RE = re.compile(r"^Key: (?P<key>[A-Z][A-Z0-9_]*)$")
CONTEXT_VALUE_RE = re.compile(r"^Value: The Amazon Resource Name \(ARN\) of the (?P<arn>[a-z]+) that is being "
                              r"encrypted\.$")
SENTENCE_RE = re.compile(r"(?<=\.)\s+(?=[A-Z])")


def text(fragment: str) -> str:
    """A fragment of the page as text, its tags dropped and its spaces, non-breaking ones too, collapsed."""
    return re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", "", fragment))).strip()


def body(page: str) -> str:
    """The page's own content, its navigation and scripts left out."""
    match = re.search(r'<div id="main-col-body">(?P<body>.*?)(?:<div class="prev-next"|$)', page, re.S)
    return re.sub(r"<(script|style)\b.*?</\1>", "", match.group("body") if match else page, flags=re.S)


def paragraphs(page: str) -> list[list[str]]:
    """The sentences of each of the page's paragraphs."""
    return [SENTENCE_RE.split(text(paragraph))
            for paragraph in re.findall(r"<p\b[^>]*>(.*?)</p>", body(page), re.S)]


def sentences(page: str) -> list[str]:
    """Each sentence of the page's paragraphs."""
    return [sentence for paragraph in paragraphs(page) for sentence in paragraph]


def matching(page: str, pattern: re.Pattern) -> list[tuple[re.Match, str]]:
    """Each sentence of the page `pattern` reads, with what it names."""
    return [(match, sentence) for sentence in sentences(page) for match in [pattern.search(sentence)] if match]


def one(page: str, pattern: re.Pattern, what: str) -> tuple[re.Match, str]:
    """The one sentence of the page saying `what`, with what it names."""
    found = matching(page, pattern)
    if len(found) != 1:
        raise ValueError(f"{PAGE} gives {len(found)} sentences on {what}, not one: its wording changed")
    return found[0]


def agreeing(page: str, pattern: re.Pattern, what: str) -> tuple[re.Match, str]:
    """The sentence of the page saying `what`, which it may say more than once, but only in the same words."""
    found = matching(page, pattern)
    if not found or len({sentence for _, sentence in found}) != 1:
        raise ValueError(f"{PAGE} gives {len({sentence for _, sentence in found})} different sentences on {what}, "
                         f"not one: its wording changed")
    return found[0]


def permissions(page: str) -> list[dict]:
    """What a caller needs to encrypt a value of each tier and to decrypt one of either, in the order the page gives
    them, each with its sentence. A sentence on these permissions in another form is refused, as is the page giving
    one twice or leaving any of them out."""
    found = []
    for sentence in sentences(page):
        if not PERMISSION_START_RE.search(sentence):
            continue
        match = PERMISSION_RE.fullmatch(sentence)
        if match is None:
            raise ValueError(f"{PAGE} says '{sentence}', which is not one use of a SecureString value and the KMS "
                             f"action it needs: its wording changed")
        found.append({"use": match.group("use"), "tier": match.group("tier") or match.group("either"),
                      "action": match.group("action"), "sentence": sentence})
    named = [(each["use"], each["tier"]) for each in found]
    if len(set(named)) != len(named) or set(named) != PERMISSION_USES:
        raise ValueError(f"{PAGE} gives the permissions {named}, not one to encrypt a value of each tier and one to "
                         f"decrypt either, each once: its wording changed")
    return found


def tiers(page: str) -> list[dict]:
    """The operation that writes a value of each tier the permissions name, and the parameter of its request holding
    the tier with the value it holds for that tier, the default or one set, in the order the page gives them, each with
    its two sentences: the one naming the operation and the one after it in its paragraph. A sentence naming the
    operation in another form, or followed by one giving no parameter and value, is refused, as is a tier given twice
    or left out, or the tiers given different operations or parameters."""
    found = []
    for paragraph in paragraphs(page):
        for index, sentence in enumerate(paragraph):
            if not CREATE_START_RE.search(sentence):
                continue
            created = CREATE_RE.fullmatch(sentence)
            given = TIER_RE.fullmatch(paragraph[index + 1]) if created and index + 1 < len(paragraph) else None
            if given is None:
                raise ValueError(f"{PAGE} says '{sentence}', which is not the operation writing a value of one tier "
                                 f"followed by the parameter holding the tier: its wording changed")
            found.append({"tier": created.group("tier"), "operation": created.group("operation"),
                          "member": given.group("default") or given.group("member"),
                          "value": given.group("default_value") or given.group("value"),
                          "default": given.group("default") is not None,
                          "sentences": [sentence, paragraph[index + 1]]})
    named = [each["tier"] for each in found]
    written = {(each["operation"], each["member"]) for each in found}
    if len(set(named)) != len(named) or set(named) != {tier for use, tier in PERMISSION_USES if use == "encrypt"} \
            or len(written) != 1:
        raise ValueError(f"{PAGE} gives the tiers {named} written as {sorted(written)}, not each tier the permissions "
                         f"name once, by one operation and parameter: its wording changed")
    return found


def option(page: str) -> dict:
    """The parameter a read decrypts with, the operation the page names it for, the value it takes, and the AWS KMS
    operation Parameter Store then calls, with both sentences. Both must name the same parameter."""
    given, given_sentence = agreeing(page, OPTION_RE, "the parameter a read decrypts with")
    calls, calls_sentence = agreeing(page, CALLS_RE, "the AWS KMS operation a read decrypts with")
    if given.group("member") != calls.group("member"):
        raise ValueError(f"{PAGE} names the parameter a read decrypts with {given.group('member')} and "
                         f"{calls.group('member')}, not one: its wording changed")
    return {"member": given.group("member"), "operation": given.group("operation"), "value": given.group("value"),
            "kmsOperation": calls.group("operation"), "sentences": [given_sentence, calls_sentence]}


def context(page: str) -> dict:
    """The encryption context Parameter Store sends: what the page calls it, the key of its pair, and whose ARN that
    pair holds, with the sentences saying so."""
    named, named_sentence = one(page, CONTEXT_RE, "the encryption context Parameter Store sends")
    key, key_sentence = one(page, CONTEXT_KEY_RE, "the key of the encryption context")
    value, value_sentence = one(page, CONTEXT_VALUE_RE, "the value of the encryption context")
    return {"named": named.group("named"), "key": key.group("key"), "arn": value.group("arn"),
            "sentences": [named_sentence, key_sentence, value_sentence]}


def build(page: str) -> dict:
    return {
        "_source": {
            "page": PAGE,
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The page's sentences on the AWS KMS permissions a Parameter Store caller needs to encrypt and "
                    "decrypt a SecureString value, on the operation that writes a value of each tier and the parameter "
                    "giving the tier, on the parameter a read decrypts with and the AWS KMS operation Parameter Store "
                    "then calls, and on the encryption context it sends, as they stand, with what each names.",
        },
        "permissions": permissions(page),
        "tiers": tiers(page),
        "option": option(page),
        "context": context(page),
    }


def stale(vendored: dict, page: str) -> bool:
    """Whether the page now gives something other than the vendored file, its date aside."""
    built = build(page)
    return any(vendored.get(key) != built[key] for key in built if key != "_source")


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the page")
    args = parser.parse_args(argv)
    try:
        page = fetch(PAGE)
    except OSError as e:
        print(f"error: could not read {PAGE} ({e})", file=sys.stderr)
        return 2
    if args.verify:
        if stale(json.loads(OUTPUT.read_text(encoding="utf-8")), page):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what {PAGE} does: run "
                  f"tools/aws/fetch_ssm_kms_permissions.py and then make iam-authorized-actions-sync",
                  file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches {PAGE}")
        return 0
    built = build(page)
    OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(built['permissions'])} permissions)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
