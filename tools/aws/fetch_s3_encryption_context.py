#!/usr/bin/env python3
"""Vendor what the S3 documentation says S3 sends AWS KMS as the encryption context of an object's key into
tools/aws/sources/s3-encryption-context.json, a source of the IAM tables.

A request on an object encrypted with an AWS KMS customer managed key has S3 ask KMS for kms:GenerateDataKey or
kms:Decrypt as the caller, and a key policy or an IAM policy may limit those by the encryption context the request
carries (`kms:EncryptionContext:aws:s3:arn`). Neither botocore nor the Service Reference says what S3 puts in it; the S3
user guide's page on SSE-KMS does:

    By default, Amazon S3 uses the object or bucket Amazon Resource Name (ARN) as the encryption context pair:
    If you use SSE-KMS without enabling an S3 Bucket Key, the object ARN is used as the encryption context.
    If you use SSE-KMS and enable an S3 Bucket Key, the bucket ARN is used as the encryption context.
    You can optionally provide an additional encryption context pair by using the x-amz-server-side-encryption-context
    header in an s3:PutObject request.
    When it processes your PUT request, Amazon S3 appends the default encryption context of aws:s3:arn to the one that
    you provide.

    https://docs.aws.amazon.com/AmazonS3/latest/userguide/UsingKMSEncryption.html

its page on S3 Bucket Keys says which requests choose one, and how a bucket's setting is given:

    Regardless of your S3 Bucket Key setting, you can include the x-amz-server-side-encryption-bucket-key-enabled
    header with a true or false value in your request, to override the bucket setting.
    PutBucketEncryption ServerSideEncryptionRule accepts the BucketKeyEnabled parameter for enabling and disabling an
    S3 Bucket Key.

    https://docs.aws.amazon.com/AmazonS3/latest/userguide/bucket-key.html

the same page says which key a write naming none is encrypted under, and in which account:

    If an AWS KMS key Amazon Resource Name (ARN) or alias is not provided at request time or through the bucket's
    default encryption configuration, the AWS managed key (aws/s3) from the uploading account is used for encryption
    and required for decryption.

and the PutObject API reference says how the additional pairs are written in their header:

    The value of this header is a Base64 encoded string of a UTF-8 encoded JSON, which contains the encryption context
    as key-value pairs.

    https://docs.aws.amazon.com/AmazonS3/latest/API/API_PutObject.html

This script copies each of those sentences as it stands, with what it names: the context's key, the ARN each Bucket Key
choice puts in it, the header of the additional pairs and the operation the guide names it for, how that header is
encoded, the header choosing a Bucket Key, the bucket rule's element, and the AWS managed key a write naming no key
is encrypted under with the account it is in. A page saying none of them, or saying one
twice in different words, fails rather than being read wrong. Nothing in the output is written by hand; the generator
reads the headers against botocore's members.

Run from anywhere in the repo:
    python3 tools/aws/fetch_s3_encryption_context.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_s3_encryption_context.py --verify  # online: the file still says what the pages do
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

CONTEXT_PAGE = "https://docs.aws.amazon.com/AmazonS3/latest/userguide/UsingKMSEncryption.html"
BUCKET_KEY_PAGE = "https://docs.aws.amazon.com/AmazonS3/latest/userguide/bucket-key.html"
PUT_OBJECT_PAGE = "https://docs.aws.amazon.com/AmazonS3/latest/API/API_PutObject.html"
PAGES = (CONTEXT_PAGE, BUCKET_KEY_PAGE, PUT_OBJECT_PAGE)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/s3-encryption-context.json"

HEADER = r"x-amz-[a-z0-9-]+"
# The ARN the context holds with an S3 Bucket Key or without one.
VALUE_RE = re.compile(r"If you use SSE-KMS (?P<choice>without enabling|and enable) an S3 Bucket Key, the "
                      r"(?P<arn>object|bucket) ARN is used as the encryption context\.")
# The key the context's default pair is written under.
KEY_RE = re.compile(r"When it processes your PUT request, Amazon S3 appends the default encryption context of "
                    r"(?P<key>[a-z0-9]+(?::[a-z0-9]+)+) to the one that you provide\.")
# The header carrying the pairs a caller adds, and the operation the guide names it for.
HEADER_RE = re.compile(rf"You can optionally provide an additional encryption context pair by using the "
                       rf"(?P<header>{HEADER}) header in an s3:(?P<operation>[A-Za-z]+) request\.")
# How that header writes the pairs.
ENCODING_RE = re.compile(r"The value of this header is a (?P<encoding>Base64) encoded string of a UTF-8 encoded "
                         r"(?P<document>JSON), which contains the encryption context as key-value pairs\.")
# The header choosing a Bucket Key for one request, over the bucket's setting.
BUCKET_KEY_HEADER_RE = re.compile(rf"Regardless of your S3 Bucket Key setting, you can include the "
                                  rf"(?P<header>{HEADER}) header with a true or false value in your request, to "
                                  rf"override the bucket setting\.")
# The AWS managed key a write naming no key, nor a bucket default naming one, is encrypted under, and whose account.
DEFAULT_KEY_RE = re.compile(r"If an AWS KMS key Amazon Resource Name \(ARN\) or alias is not provided at request "
                            r"time or through the bucket's default encryption configuration, the AWS managed key \( ?"
                            r"(?P<alias>aws/[a-z0-9]+) ?\) from the (?P<account>uploading) account is used for "
                            r"encryption and required for decryption\.")
# The bucket encryption rule's element giving the bucket's setting.
RULE_RE = re.compile(r"PutBucketEncryption ServerSideEncryptionRule accepts the (?P<element>[A-Z][A-Za-z]+) "
                     r"parameter for enabling and disabling an S3 Bucket Key\.")


def text(page: str) -> str:
    """The page's main column as one line of text, spaces (non-breaking ones too) collapsed and none left before a
    comma or a period that a tag closing there leaves."""
    match = re.search(r'<div id="main-col-body">(.*?)<div class="prev-next"', page, re.S)
    body = match.group(1) if match else page
    body = re.sub(r"<(script|style).*?</\1>", "", body, flags=re.S)
    flat = re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", " ", body)).replace(" ", " "))
    return re.sub(r" ([,.])", r"\1", flat)


def one(pattern: re.Pattern, page: str, url: str) -> re.Match:
    """The one sentence of `page` `pattern` matches; a page saying it nowhere, or twice in different words, fails."""
    found = list(pattern.finditer(page))
    if not found or len({match.group(0) for match in found}) > 1:
        raise ValueError(f"{url} says {len(found)} different times what {pattern.pattern[:60]}... reads")
    return found[0]


def build(pages: dict[str, str]) -> dict:
    context, bucket_key, put_object = (text(pages[url]) for url in PAGES)
    values = {}
    for match in VALUE_RE.finditer(context):
        bucket_key_enabled = match.group("choice") == "and enable"
        if values.get(bucket_key_enabled, {}).get("arn", match.group("arn")) != match.group("arn"):
            raise ValueError(f"{CONTEXT_PAGE} gives two ARNs for one Bucket Key choice")
        values[bucket_key_enabled] = {"bucketKey": bucket_key_enabled, "arn": match.group("arn"),
                                      "sentence": match.group(0)}
    if set(values) != {False, True}:
        raise ValueError(f"{CONTEXT_PAGE} does not say what the context holds with and without an S3 Bucket Key")
    key = one(KEY_RE, context, CONTEXT_PAGE)
    header = one(HEADER_RE, context, CONTEXT_PAGE)
    encoding = one(ENCODING_RE, put_object, PUT_OBJECT_PAGE)
    chosen = one(BUCKET_KEY_HEADER_RE, bucket_key, BUCKET_KEY_PAGE)
    rule = one(RULE_RE, bucket_key, BUCKET_KEY_PAGE)
    default_key = one(DEFAULT_KEY_RE, context, CONTEXT_PAGE)
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each sentence of the pages saying what S3 sends AWS KMS as an object's encryption context, "
                    "copied as it stands, with what it names: the ARN each S3 Bucket Key choice puts in it, the key of "
                    "that pair, the header of the pairs a caller adds and the operation the guide names it for, how "
                    "that header is encoded, the header choosing an S3 Bucket Key, the bucket rule's element, and the "
                    "AWS managed key a write naming no key is encrypted under, with whose account it is in.",
        },
        "values": [values[False], values[True]],
        "key": {"key": key.group("key"), "sentence": key.group(0)},
        "header": {"header": header.group("header"), "operation": header.group("operation"),
                   "sentence": header.group(0)},
        "encoding": {"encoding": encoding.group("encoding"), "document": encoding.group("document"),
                     "sentence": encoding.group(0)},
        "bucketKeyHeader": {"header": chosen.group("header"), "sentence": chosen.group(0)},
        "bucketKeyRule": {"element": rule.group("element"), "sentence": rule.group(0)},
        "defaultKey": {"alias": default_key.group("alias"), "account": default_key.group("account"),
                       "sentence": default_key.group(0)},
    }


def fetch_url(url: str) -> str:
    request = urllib.request.Request(url, headers={"User-Agent": "floci-tools"})
    with urllib.request.urlopen(request, timeout=60) as response:
        return response.read().decode("utf-8")


def fetch_all(fetch=fetch_url) -> tuple[dict[str, str]]:
    """Each page the file is built from, by its address."""
    return ({url: fetch(url) for url in PAGES},)


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    built = build(pages)
    return any(vendored.get(key) != built[key] for key in built if key != "_source")


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the pages")
    args = parser.parse_args(argv)
    pages = fetch_all(fetch)[0]
    built = build(pages)
    if args.verify:
        if stale(json.loads(OUTPUT.read_text(encoding="utf-8")), pages):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what its pages do", file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches its pages")
        return 0
    OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
