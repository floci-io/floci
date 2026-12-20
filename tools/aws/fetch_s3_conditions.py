#!/usr/bin/env python3
"""Vendor the resource of another service each Amazon S3 condition key holds the ARN of into
tools/aws/sources/s3-condition-keys.json, a source of the request condition key table.

AWS's Service Reference gives PutObject, CopyObject and CreateMultipartUpload the key
`s3:x-amz-server-side-encryption-aws-kms-key-id`, typed as an ARN, and the request header of that name gives it, but
botocore documents the header as the KMS key "ID (Key ID, Key ARN, or Key Alias)". The Service Authorization
Reference's table of the keys S3 defines names the key without saying whose ARN it holds:

    s3:x-amz-server-side-encryption-aws-kms-key-id  Filters access by AWS KMS customer managed CMK for server-side
                                                    encryption

    https://docs.aws.amazon.com/service-authorization/latest/reference/list_amazons3.html

The S3 user guide's page on SSE-KMS says it, with the format of that ARN, and says the key S3 uses is the one the policy
is checked on:

    To require that a particular AWS KMS key be used to encrypt the objects in a bucket, you can use the
    s3:x-amz-server-side-encryption-aws-kms-key-id condition key. To specify the KMS key, you must use a key Amazon
    Resource Name (ARN) that is in the arn:aws:kms:region:acct-id:key/key-id format.

    Regardless, the AWS KMS key ID that Amazon S3 uses for object encryption must match the AWS KMS key ID in the
    policy, otherwise Amazon S3 denies the request.

    https://docs.aws.amazon.com/AmazonS3/latest/userguide/UsingKMSEncryption.html

The format's service (`kms`) is a service the reference lists by its prefix, whose page gives the resource type whose
ARN the format is:

    AWS Key Management Service (kms)

    https://docs.aws.amazon.com/service-authorization/latest/reference/reference_policies_actions-resources-contextkeys.html

    key  arn:${Partition}:kms:${Region}:${Account}:key/${KeyId}

    https://docs.aws.amazon.com/service-authorization/latest/reference/list_kms.html

This script copies, for each S3 key the guide gives such a format, the key's row, the format and the two sentences,
the service's name and prefix, and the one resource type whose ARN the format is, each its own variable standing for
a part the guide marks as a placeholder, with that ARN. A key the reference's table does not give, a format of a
service whose page this script does not read, or a format that is the ARN of no type, of several, or of one of more
than one variable of its own, fails the run, as does a page saying the sentences in other words. Nothing in the
output is written by hand; regen_request_condition_keys.py reads it to give the key the ARN of the resource that
service finds by what the request gives.

Run from anywhere in the repo:
    python3 tools/aws/fetch_s3_conditions.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_s3_conditions.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_eks_conditions import fetch_url, key_rows, text

REFERENCE = "https://docs.aws.amazon.com/service-authorization/latest/reference/"
PAGE = REFERENCE + "list_amazons3.html"
GUIDE = "https://docs.aws.amazon.com/AmazonS3/latest/userguide/UsingKMSEncryption.html"
INDEX = REFERENCE + "reference_policies_actions-resources-contextkeys.html"
# The page of each other service a format of GUIDE names, all read before the file is built.
SERVICE_PAGES = (REFERENCE + "list_kms.html",)
PAGES = (PAGE, GUIDE, INDEX, *SERVICE_PAGES)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/s3-condition-keys.json"
# What --verify compares, the file's date aside.
FIELDS = ("keys",)

KEY_RE = re.compile(r"^s3:[A-Za-z0-9-]+$")
# The guide's sentence giving a key the format of the ARN a policy names it by, its placeholders marked replaceable.
FORMAT_RE = re.compile(
    r'you can use the <code class="code">(?P<key>s3:[A-Za-z0-9-]+)</code> condition key\. (?P<sentence>To specify the '
    r'KMS key, you must use a key Amazon Resource Name \(ARN\) that is in the <code class="code">'
    r'(?P<format>(?:[^<]|<code class="replaceable">[^<]+</code>)+)</code> format\.)')
# The guide's sentence saying the key S3 uses is the one checked against the policy.
USED_RE = re.compile(r"Regardless, the AWS KMS key ID that Amazon S3 uses for object encryption must match the AWS KMS "
                     r"key ID in the policy, otherwise Amazon S3 denies the request\.")
PLACEHOLDER_RE = re.compile(r'<code class="replaceable">([^<]+)</code>')
# Each service the reference lists, by its page, its name and its prefix.
SERVICE_RE = re.compile(r'<a href="\./(?P<page>list_[a-z0-9-]+\.html)">(?P<name>[^<(]+?) \((?P<prefix>[a-z0-9-]+)\)</a>')
# The prefix a service's page gives itself.
PREFIX_RE = re.compile(r'service prefix: <code class="code">(?P<prefix>[a-z0-9-]+)</code>')
# A resource type, as the first cell of a row of a page's table of resource types names it, and a variable of its ARN;
# the partition, Region and account are no resource's own.
TYPE_RE = re.compile(r"^[a-z][A-Za-z0-9-]*$")
VARIABLE_RE = re.compile(r"\$\{(?P<name>[A-Za-z]+)\}")
PLACED = {"Partition", "Region", "Account"}


def typed(page: str, url: str, value: str) -> list[tuple[str, str]]:
    """Each resource type of a service's page whose ARN `value` is, each variable standing for any value that holds no
    `:` or `/`, with its ARN."""
    types = []
    for name, arn in key_rows(page, TYPE_RE, url):
        pattern = "".join(re.escape(part) if index % 2 == 0 else "[^:/]+"
                          for index, part in enumerate(re.split(r"(\$\{[A-Za-z]+\})", arn)))
        if arn.startswith("arn:") and re.fullmatch(pattern, value):
            types.append((name, arn))
    return types


def build(fetch) -> dict:
    services = {found.group("prefix"): (found.group("name"), REFERENCE + found.group("page"))
                for found in SERVICE_RE.finditer(fetch(INDEX))}
    rows = dict(key_rows(fetch(PAGE), KEY_RE, PAGE))
    guide = re.sub(r"\s+", " ", fetch(GUIDE))
    used = USED_RE.search(guide)
    if not services or not rows or used is None:
        raise ValueError(f"{INDEX} lists no services, {PAGE} gives no keys, or {GUIDE} does not say the key S3 uses "
                         f"is the one the policy names: their layout changed")
    keys = []
    for found in FORMAT_RE.finditer(guide):
        key = found.group("key")
        if key not in rows:
            raise ValueError(f"{GUIDE} gives {key} a format, which {PAGE} gives no row: their layout changed")
        policy_format = text(PLACEHOLDER_RE.sub(r"\1", found.group("format")))
        prefix = policy_format.split(":")[2] if policy_format.count(":") >= 5 else None
        if prefix not in services:
            raise ValueError(f"{GUIDE} gives {key} the format {policy_format}, of no service {INDEX} lists")
        service, url = services[prefix]
        if url not in SERVICE_PAGES:
            raise ValueError(f"{GUIDE} gives {key} the ARN of a resource of {service}, whose page {url} this script "
                             f"does not read: add it to SERVICE_PAGES")
        other = fetch(url)
        given = PREFIX_RE.search(other)
        if given is None or given.group("prefix") != prefix:
            raise ValueError(f"{url} gives itself the prefix {given and given.group('prefix')}, not {prefix} as "
                             f"{INDEX} does: their layout changed")
        resources = typed(other, url, policy_format)
        own = [variable for variable in VARIABLE_RE.findall(resources[0][1]) if variable not in PLACED] \
            if resources else []
        if len(resources) != 1 or len(own) != 1:
            raise ValueError(f"{url} gives {len(resources)} resource types whose ARN {GUIDE}'s format for {key}, "
                             f"{policy_format}, is, not one ending in one variable: their layout changed")
        keys.append({"key": key, "service": service, "namespace": prefix, "type": resources[0][0],
                     "arn": resources[0][1], "row": rows[key], "policyFormat": policy_format,
                     "formatSentence": text(PLACEHOLDER_RE.sub(r"\1", found.group("sentence"))),
                     "usedSentence": used.group(0)})
    if not keys:
        raise ValueError(f"{GUIDE} gives no key the format of an ARN: its layout changed")
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each S3 key the S3 user guide gives the format of the ARN a policy names it by, with the key's row "
                    "of the Service Authorization Reference's table of condition keys, the guide's sentence giving "
                    "the format and its sentence saying the key S3 uses is the one the policy is checked on, the "
                    "service of the format's prefix as the reference's list gives it, and the resource type whose ARN "
                    "the format is, its page's table of resource types naming it with its ARN, each copied as it "
                    "stands.",
        },
        "keys": sorted(keys, key=lambda entry: entry["key"]),
    }


def stale(vendored: dict, page: str, guide: str, index: str, *service_pages: str) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside: what
    regen_request_condition_keys.py --verify asks of every condition source."""
    read = dict(zip(PAGES, (page, guide, index, *service_pages)))
    return vendored_sources.stale(vendored, build(read.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, PAGES, FIELDS, fetch, build,
                                "the Service Authorization Reference and the S3 user guide",
                                "request-condition-keys-sync", lambda built: f"{len(built['keys'])} keys")


if __name__ == "__main__":
    sys.exit(main())
