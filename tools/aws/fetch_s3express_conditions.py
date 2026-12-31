#!/usr/bin/env python3
"""Vendor what the S3 user guide says of S3 Express One Zone's condition keys into
tools/aws/sources/s3express-condition-keys.json, a source of the request condition key table.

The Service Reference gives CreateSession the key `s3express:x-amz-server-side-encryption-aws-kms-key-id`, typed as an
ARN, and PutInventoryConfiguration the key `s3express:InventoryAccessibleOptionalFields`. The Service Authorization
Reference's table of the keys S3 Express defines names them without saying what in a request gives them:

    s3express:x-amz-server-side-encryption-aws-kms-key-id  Filters access by AWS KMS customer managed key for
                                                           server-side encryption
    s3express:InventoryAccessibleOptionalFields            Filters access by restricting which optional metadata
                                                           fields a user can add when configuring S3 Inventory reports

    https://docs.aws.amazon.com/service-authorization/latest/reference/list_s3express.html

The S3 user guide's page on SSE-KMS in directory buckets says which request's header gives the first, in a sentence
and the bucket policy it introduces, whose Null condition on the key holds where the request carries no such header,
and gives the format of the ARN a policy names it by, and says the key S3 uses is the one the policy is checked on:

    the following bucket policy denies the upload object permission (s3express:CreateSession) to everyone if the
    CreateSession request doesn't include an x-amz-server-side-encryption-aws-kms-key-id header that requests SSE-KMS.

    "Effect":"Deny", "Action":"s3express:CreateSession", ...
    "Condition":{"Null":{"s3express:x-amz-server-side-encryption-aws-kms-key-id":"true"}}

    To require that a particular AWS KMS key be used to encrypt the objects in a bucket, you can use the
    s3express:x-amz-server-side-encryption-aws-kms-key-id condition key. To specify the KMS key, you must use a key
    Amazon Resource Name (ARN) that is in the arn:aws:kms:region:acct-id:key/key-id format.

    The AWS KMS key ID that Amazon S3 uses for object encryption must match the AWS KMS key ID in the policy, otherwise
    Amazon S3 denies the request.

    https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-express-UsingKMSEncryption.html

The format's service (`kms`) is a service the reference lists by its prefix, whose page gives the resource type whose
ARN the format is (`fetch_s3_conditions.typed`):

    AWS Key Management Service (kms)

    https://docs.aws.amazon.com/service-authorization/latest/reference/reference_policies_actions-resources-contextkeys.html

    key  arn:${Partition}:kms:${Region}:${Account}:key/${KeyId}

    https://docs.aws.amazon.com/service-authorization/latest/reference/list_kms.html

The guide's page of example bucket policies says which request member S3's key restricting the optional fields of an
inventory configuration is read from (`fetch_s3_conditions.optional_fields`), and its note says S3 Express's key is the
one used for directory buckets in its place:

    You can control whether users can include these optional metadata fields in their reports by using the
    s3:InventoryAccessibleOptionalFields condition key. For a list of the optional metadata fields available in S3
    Inventory, see OptionalFields in the Amazon Simple Storage Service API Reference.

    For directory buckets, use the s3express:InventoryAccessibleOptionalFields condition key instead of
    s3:InventoryAccessibleOptionalFields.

    https://docs.aws.amazon.com/AmazonS3/latest/userguide/example-bucket-policies.html

This script copies, for the key the SSE-KMS page gives a format, the key's row, the format and the two sentences, the
service's name and prefix, and the one resource type whose ARN the format is, with that ARN; for the key the page's
policy conditions on, the header and the operation the sentence names, with the action the policy denies and the
sentence; and for the key the note names, the member and the operation of the passage on S3's key it is used instead
of, with the note. A key the reference's table does not give, a format that is the ARN of no type of the page this
script reads, a policy denying another action than the sentence or on another condition, and a note naming another
key than the passage's fail the run, as does a page saying the sentences in other words. Nothing in the output is
written by hand; regen_request_condition_keys.py reads it.

Run from anywhere in the repo:
    python3 tools/aws/fetch_s3express_conditions.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_s3express_conditions.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_eks_conditions import fetch_url, key_rows, text
from fetch_s3_conditions import (INDEX, OPTIONAL_FIELDS_RE, PLACED, PLACEHOLDER_RE, POLICIES_PAGE, POLICY_RE,
                                 PREFIX_RE, REFERENCE, SERVICE_PAGES, SERVICE_RE, VARIABLE_RE, typed)

PAGE = REFERENCE + "list_s3express.html"
GUIDE = "https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-express-UsingKMSEncryption.html"
PAGES = (PAGE, GUIDE, INDEX, *SERVICE_PAGES, POLICIES_PAGE)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/s3express-condition-keys.json"
# What --verify compares, the file's date aside.
FIELDS = ("keys",)

KEY_RE = re.compile(r"^s3express:[A-Za-z0-9-]+$")
KEY = r"s3express:[A-Za-z0-9-]+"
# The guide's sentence giving a key the format of the ARN a policy names it by, its placeholders marked replaceable.
FORMAT_RE = re.compile(
    rf'you can use the <code class="code">(?P<key>{KEY})</code> condition key\. (?P<sentence>To specify the KMS key, '
    r'you must use a key Amazon Resource Name \(ARN\) that is in the <code class="code">'
    r'(?P<format>(?:[^<]|<code class="replaceable">[^<]+</code>)+)</code> format\.)')
# The guide's sentence saying the key S3 uses is the one checked against the policy.
USED_RE = re.compile(r"The AWS KMS key ID that Amazon S3 uses for object encryption must match the AWS KMS key ID in "
                     r"the policy, otherwise Amazon S3 denies the request\.")
# The guide's sentence on the bucket policy that follows it, denying an action where a request carries no header.
HEADER_RE = re.compile(
    r'For example, when you use the <code class="code">[A-Z][A-Za-z]+</code> API operation to grant permission to '
    r'upload a new object \([^)]*\), the following bucket policy denies the upload object permission \('
    r'<code class="code">(?P<action>s3express:[A-Z][A-Za-z]+)</code>\) to everyone if the <code class="code">'
    r'(?P<operation>[A-Z][A-Za-z]+)</code> request doesn\'t include an <code class="code">'
    r'(?P<header>x-amz-[a-z0-9-]+)</code> header that requests SSE-KMS\.')
# The example bucket policies page's note naming the key used for directory buckets in place of S3's.
INSTEAD_RE = re.compile(rf'For directory buckets, use the <code class="code">(?P<key>{KEY})</code> condition key '
                        r'instead of <code class="code">(?P<instead>s3:[A-Za-z0-9-]+)</code>\.')


def said(fragment: str) -> str:
    """A fragment of a page as its text reads, without the spaces its markup leaves before punctuation."""
    return re.sub(r"\( ", "(", re.sub(r" ([,.)])", r"\1", text(fragment)))


def row_of(key: str, rows: dict[str, str], page: str) -> str:
    """The reference's row of the key `page` names; a key the reference's table does not give fails the run."""
    if key not in rows:
        raise ValueError(f"{page} names {key}, which {PAGE} gives no row: their layout changed")
    return rows[key]


def kms_format(guide: str, rows: dict[str, str], services: dict[str, tuple[str, str]], fetch) -> dict:
    """The key the SSE-KMS page gives the format of the ARN of another service's resource: its row, the format and the
    page's sentences, the service, and the one resource type of the service's page whose ARN the format is."""
    found, used = list(FORMAT_RE.finditer(guide)), USED_RE.search(guide)
    if len(found) != 1 or used is None:
        raise ValueError(f"{GUIDE} gives {len(found)} keys the format of an ARN, not one, or does not say the key S3 "
                         f"uses is the one the policy names: its layout changed")
    key = found[0].group("key")
    policy_format = text(PLACEHOLDER_RE.sub(r"\1", found[0].group("format")))
    prefix = policy_format.split(":")[2] if policy_format.count(":") >= 5 else None
    if prefix not in services or services[prefix][1] not in SERVICE_PAGES:
        raise ValueError(f"{GUIDE} gives {key} the format {policy_format}, of no service whose page this script reads")
    service, url = services[prefix]
    other = fetch(url)
    given = PREFIX_RE.search(other)
    resources = typed(other, url, policy_format)
    own = [variable for variable in VARIABLE_RE.findall(resources[0][1]) if variable not in PLACED] \
        if resources else []
    if given is None or given.group("prefix") != prefix or len(resources) != 1 or len(own) != 1:
        raise ValueError(f"{url} gives {len(resources)} resource types whose ARN {GUIDE}'s format for {key}, "
                         f"{policy_format}, is, not one ending in one variable: their layout changed")
    return {"key": key, "service": service, "namespace": prefix, "type": resources[0][0], "arn": resources[0][1],
            "row": row_of(key, rows, GUIDE), "policyFormat": policy_format,
            "formatSentence": said(PLACEHOLDER_RE.sub(r"\1", found[0].group("sentence"))),
            "usedSentence": used.group(0)}


def header_key(guide: str, rows: dict[str, str]) -> dict:
    """The key the SSE-KMS page's policy conditions on, given by the header its sentence names on the request of the
    operation it names: the policy following the sentence denies the action the sentence names where the key is null,
    which holds where the request carries no such header."""
    found = list(HEADER_RE.finditer(guide))
    if len(found) != 1:
        raise ValueError(f"{GUIDE} has {len(found)} sentences naming the header a policy requires, not one: its "
                         f"layout changed")
    header = found[0]
    policy = POLICY_RE.search(guide, header.end())
    statements = json.loads(text(policy.group("policy")))["Statement"] if policy else []
    keys = [key for statement in statements
            if statement.get("Effect") == "Deny" and statement.get("Action") == header.group("action")
            for key, null in statement.get("Condition", {}).get("Null", {}).items() if null == "true"]
    if len(statements) != 1 or len(keys) != 1 or set(statements[0].get("Condition", {})) != {"Null"}:
        raise ValueError(f"{GUIDE}'s policy after the sentence naming {header.group('header')} does not deny "
                         f"{header.group('action')} on one key being null alone: its layout changed")
    return {"key": keys[0], "row": row_of(keys[0], rows, GUIDE), "header": header.group("header"),
            "operations": [header.group("operation")], "action": header.group("action"),
            "sentence": said(found[0].group(0)), "condition": statements[0]["Condition"]}


def instead_key(page: str, rows: dict[str, str]) -> dict:
    """The key the example bucket policies page's note says directory buckets use in place of S3's key of the passage
    on optional fields, read as that key is: from the member and on the operation the passage names."""
    flat = re.sub(r"\s+", " ", page)
    passages = list(OPTIONAL_FIELDS_RE.finditer(flat))
    notes = list(INSTEAD_RE.finditer(flat))
    if len(passages) != 1 or len(notes) != 1 or notes[0].start() < passages[0].end():
        raise ValueError(f"{POLICIES_PAGE} has {len(passages)} passages on optional fields and {len(notes)} notes on "
                         f"the key directory buckets use, not one each, the note after: its layout changed")
    passage, note = passages[0], notes[0]
    if note.group("instead") != passage.group("key"):
        raise ValueError(f"{POLICIES_PAGE}'s note names {note.group('instead')}, not {passage.group('key')}, the key "
                         f"of its passage on optional fields")
    key = note.group("key")
    return {"key": key, "row": row_of(key, rows, POLICIES_PAGE), "member": passage.group("member"),
            "operations": [passage.group("operation")], "instead": passage.group("key"),
            "sentences": [said(passage.group("listed")), said(note.group(0))]}


def build(fetch) -> dict:
    services = {found.group("prefix"): (found.group("name"), REFERENCE + found.group("page"))
                for found in SERVICE_RE.finditer(fetch(INDEX))}
    rows = dict(key_rows(fetch(PAGE), KEY_RE, PAGE))
    if not services or not rows:
        raise ValueError(f"{INDEX} lists no services or {PAGE} gives no keys: their layout changed")
    guide = re.sub(r"\s+", " ", fetch(GUIDE))
    keys = [kms_format(guide, rows, services, fetch), header_key(guide, rows), instead_key(fetch(POLICIES_PAGE), rows)]
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The S3 Express key the S3 user guide's page on SSE-KMS in directory buckets gives the format of "
                    "the ARN a policy names it by, with the key's row of the Service Authorization Reference's table "
                    "of condition keys, the page's sentence giving the format and its sentence saying the key S3 uses "
                    "is the one the policy is checked on, the service of the format's prefix as the reference's list "
                    "gives it, and the resource type whose ARN the format is; the key the page's bucket policy "
                    "conditions on being null, with the header and the operation its sentence names and the action it "
                    "denies; and the key the example bucket policies page's note says directory buckets use in place "
                    "of S3's, with the member and the operation of the page's passage on S3's key.",
        },
        "keys": sorted(keys, key=lambda entry: (entry["key"], "header" in entry)),
    }


def stale(vendored: dict, *pages: str) -> bool:
    """Whether the pages, given in the order of PAGES, now give something other than the vendored file, its date
    aside: what regen_request_condition_keys.py --verify asks of every condition source."""
    read = dict(zip(PAGES, pages))
    return vendored_sources.stale(vendored, build(read.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, PAGES, FIELDS, fetch, build,
                                "the Service Authorization Reference and the S3 user guide",
                                "request-condition-keys-sync", lambda built: f"{len(built['keys'])} keys")


if __name__ == "__main__":
    sys.exit(main())
