#!/usr/bin/env python3
"""Vendor what the AWS Secrets Manager user guide says a read of a secret asks AWS KMS for as its caller into
tools/aws/sources/secretsmanager-kms-permissions.json, a source of the IAM tables.

botocore documents requests that name a secret as needing "kms:Decrypt permission on its key" (CloudWatch Logs'
`HttpAuthentication`), and neither it nor the Service Reference says what that request to AWS KMS carries, which a
policy's conditions read. The guide's page on encryption does:

    When Secrets Manager uses a KMS key in cryptographic operations, it acts on behalf of the user who is accessing or
    updating the secret value.
    To allow the KMS key to be used only for requests that originate in Secrets Manager, in the permissions policy, you
    can use the kms:ViaService condition key with the secretsmanager.<Region>.amazonaws.com value.
    Secrets Manager calls the Decrypt operation in response to the following Secrets Manager operations.
    GetSecretValue and BatchGetSecretValue – Secrets Manager decrypts the secret value before returning it to the caller.
    In its GenerateDataKey and Decrypt requests to AWS KMS, Secrets Manager uses an encryption context with two
    name–value pairs that identify the secret and its version
    The key is SecretARN. The value is the Amazon Resource Name (ARN) of the secret.

    https://docs.aws.amazon.com/secretsmanager/latest/userguide/security-encryption.md

This script copies each of those sentences with what it names. A sentence in any other form is refused, so a reworded
page fails rather than dropping a check. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_secretsmanager_kms_permissions.py           # rewrite the vendored file
    python3 tools/aws/fetch_secretsmanager_kms_permissions.py --verify  # online: the file still says what the page does
"""
from __future__ import annotations

import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_eks_conditions import fetch_url

PAGE = "https://docs.aws.amazon.com/secretsmanager/latest/userguide/security-encryption.md"
SOURCES = (PAGE,)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/secretsmanager-kms-permissions.json"
# What --verify compares, the file's date aside.
FIELDS = ("caller", "viaService", "decrypt", "context")

LINK_RE = re.compile(r"\[(?P<text>[^\]]*)\]\([^)]*\)")
CALLER_RE = re.compile(r"When Secrets Manager uses a KMS key in cryptographic operations, it acts on behalf of the "
                       r"user who is accessing or updating the secret value\.")
VIA_RE = re.compile(r"To allow the KMS key to be used only for requests that originate in Secrets Manager, in the "
                    r"permissions policy, you can use the (?P<key>[a-z0-9-]+:[A-Za-z]+) condition key with the "
                    r"`(?P<endpoint>[a-z0-9-]+)\.\{\{<Region>\}\}\.amazonaws\.com` value\.")
CALLS_RE = re.compile(r"Secrets Manager calls the (?P<operation>Decrypt) operation in response to the "
                      r"following Secrets Manager operations\.")
READS_RE = re.compile(r"\+ (?P<operations>[A-Z][A-Za-z]+(?: and [A-Z][A-Za-z]+)*) – Secrets Manager decrypts the "
                      r"secret value before returning it to the caller\.")
CONTEXT_RE = re.compile(r"In its (?P<operations>[A-Z][A-Za-z]+(?: and [A-Z][A-Za-z]+)*) requests to AWS KMS, Secrets "
                        r"Manager uses an (?P<named>[a-z]+(?: [a-z]+)*) with two name–value pairs that identify the "
                        r"secret and its version")
ARN_PAIR_RE = re.compile(r"The key is `(?P<key>[A-Za-z]+)`\. The value is the Amazon Resource Name \(ARN\) of the "
                         r"(?P<arn>[a-z]+)\.")
VERSION_PAIR_RE = re.compile(r"The key is `(?P<key>[A-Za-z]+)`\. The value is the version ID\.")


def sentence(pattern: re.Pattern, page: str) -> re.Match:
    """The one place the page says what `pattern` reads."""
    found = list(pattern.finditer(page))
    if len(found) != 1:
        raise ValueError(f"{PAGE} says '{pattern.pattern}' {len(found)} times, not once: its wording changed")
    return found[0]


def build(fetch) -> dict:
    page = LINK_RE.sub(lambda link: link.group("text"), fetch(PAGE))
    caller, via, calls, reads, context, arn, version = (
        sentence(pattern, page) for pattern in (CALLER_RE, VIA_RE, CALLS_RE, READS_RE, CONTEXT_RE, ARN_PAIR_RE,
                                                VERSION_PAIR_RE))
    if reads.start() < calls.end() or "\n\n" in page[calls.end():reads.start()].strip():
        raise ValueError(f"{PAGE} does not list '{reads.group(0)}' under '{calls.group(0)}': its layout changed")
    return {
        "_source": {
            "page": PAGE,
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The page's sentences on whom Secrets Manager calls AWS KMS for, the service endpoint its "
                    "requests come through, the reads it decrypts a secret for, and the encryption context it sends, "
                    "as they stand, their links as text, with what each names.",
        },
        "caller": {"sentence": caller.group(0)},
        "viaService": {"key": via.group("key"), "endpoint": via.group("endpoint"), "sentence": via.group(0)},
        "decrypt": {"kmsOperation": calls.group("operation"), "operations": reads.group("operations").split(" and "),
                    "sentences": [calls.group(0), reads.group(0)]},
        "context": {"named": context.group("named"), "kmsOperations": context.group("operations").split(" and "),
                    "key": arn.group("key"), "arn": arn.group("arn"), "versionKey": version.group("key"),
                    "sentences": [context.group(0), arn.group(0), version.group(0)]},
    }


def fetch_all(fetch=fetch_url) -> dict[str, str]:
    """The page, by URL."""
    return {url: fetch(url) for url in SOURCES}


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    """Whether the page now gives something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(pages.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "the AWS Secrets Manager user guide", "iam-authorized-actions-sync",
                                lambda built: f"{len(built['decrypt']['operations'])} reads decrypting a secret")


if __name__ == "__main__":
    sys.exit(main())
