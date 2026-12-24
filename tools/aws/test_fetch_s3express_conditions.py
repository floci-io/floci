#!/usr/bin/env python3
"""Tests for fetch_s3express_conditions.py, on pages in the markup of the Service Authorization Reference and the S3
user guide."""
from __future__ import annotations

import json

import pytest

import fetch_s3express_conditions as f
from test_fetch_s3_conditions import FORMAT, INDEX, KEY_ARN, LISTED, PERMISSION, TYPES, page, row

KEY = "s3express:x-amz-server-side-encryption-aws-kms-key-id"
ROW = "Filters access by AWS KMS customer managed key for server-side encryption"
FIELDS = "s3express:InventoryAccessibleOptionalFields"
FIELDS_ROW = ("Filters access by restricting which optional metadata fields a user can add when configuring S3 "
              "Inventory reports")
KEYS = row(KEY, ROW) + row(FIELDS, FIELDS_ROW) + row("s3express:SessionMode", "Filters access by the permission")
USED = ("The AWS KMS key ID that Amazon S3 uses for object encryption must match the AWS KMS key ID in the policy, "
        "otherwise Amazon S3 denies the request.")
REQUIRED = ('For example, when you use the <code class="code">CreateSession</code> API operation to grant permission '
            'to upload a new object (<code class="code">PutObject</code>, <code class="code">CopyObject</code>, and '
            '<code class="code">CreateMultipartUpload</code>), the following bucket policy denies the upload object '
            'permission (<code class="code">s3express:CreateSession</code>) to everyone if the <code class="code">'
            'CreateSession</code> request doesn\'t include an <code class="code">'
            'x-amz-server-side-encryption-aws-kms-key-id</code> header that requests SSE-KMS.')
POLICY = {"Version": "2012-10-17", "Statement": [{
    "Effect": "Deny", "Principal": "*", "Action": "s3express:CreateSession",
    "Resource": "arn:aws:s3express:us-east-1:111122223333:bucket/amzn-s3-demo-bucket--usw2-az1--x-s3",
    "Condition": {"Null": {KEY: "true"}}}]}
NOTE = ('For directory buckets, use the <code class="code">s3express:InventoryAccessibleOptionalFields</code> '
        'condition key instead of <code class="code">s3:InventoryAccessibleOptionalFields</code>.')


def guide(required: str = REQUIRED, policy: dict = POLICY) -> str:
    return (f"<p>To require SSE-KMS of all objects in a particular directory bucket, you can use a bucket policy. "
            f"{required}</p>\n<pre class=\"programlisting\"><code class=\"json \">{json.dumps(policy)}</code></pre>"
            f'<p>To require that a particular AWS KMS key be used to encrypt the objects in a bucket, you can use the '
            f'<code class="code">{KEY}</code> condition key. To specify the KMS key, you must use a key Amazon '
            f'Resource Name (ARN) that is in the <code class="code">{FORMAT}</code> format. AWS Identity and Access '
            f"Management does not validate if the string exists. {USED}</p>")


def policies(note: str = NOTE) -> str:
    return (f"<p>{PERMISSION} You can control whether users can include these optional metadata fields in their "
            f'reports by using the <code class="code">s3:InventoryAccessibleOptionalFields</code> condition key. '
            f"{LISTED}</p><div><p>{note} For more information, see Configuring Amazon S3 Inventory.</p></div>")


def pages(user_guide: str | None = None, examples: str | None = None):
    return {f.PAGE: page("s3express", KEYS), f.GUIDE: guide() if user_guide is None else user_guide,
            f.INDEX: INDEX, f.SERVICE_PAGES[0]: page("kms", types=TYPES),
            f.POLICIES_PAGE: policies() if examples is None else examples}.__getitem__


def test_the_sse_kms_page_gives_its_key_kmss_type_and_the_header_its_policy_requires():
    keys = f.build(pages())["keys"]

    assert keys[1] == {
        "key": KEY, "service": "AWS Key Management Service", "namespace": "kms", "type": "key", "arn": KEY_ARN,
        "row": ROW, "policyFormat": "arn:aws:kms:region:acct-id:key/key-id",
        "formatSentence": "To specify the KMS key, you must use a key Amazon Resource Name (ARN) that is in the "
                          "arn:aws:kms:region:acct-id:key/key-id format.",
        "usedSentence": USED}
    assert {name: value for name, value in keys[2].items() if name != "sentence"} == {
        "key": KEY, "row": ROW, "header": "x-amz-server-side-encryption-aws-kms-key-id",
        "operations": ["CreateSession"], "action": "s3express:CreateSession", "condition": {"Null": {KEY: "true"}}}
    assert keys[2]["sentence"].startswith("For example, when you use the CreateSession API operation to grant "
                                          "permission to upload a new object (PutObject, CopyObject, and ")


def test_the_note_gives_directory_buckets_key_the_member_of_s3s_key_it_is_used_instead_of():
    assert f.build(pages())["keys"][0] == {
        "key": FIELDS, "row": FIELDS_ROW, "member": "OptionalFields", "operations": ["PutBucketInventoryConfiguration"],
        "instead": "s3:InventoryAccessibleOptionalFields",
        "sentences": ["For a list of the optional metadata fields available in S3 Inventory, see OptionalFields in "
                      "the Amazon Simple Storage Service API Reference.",
                      "For directory buckets, use the s3express:InventoryAccessibleOptionalFields condition key "
                      "instead of s3:InventoryAccessibleOptionalFields."]}


@pytest.mark.parametrize("user_guide, examples, message", [
    (guide(required=REQUIRED.replace("doesn't include", "omits")), None, "0 sentences naming the header"),
    (guide(policy={**POLICY, "Statement": [{**POLICY["Statement"][0], "Effect": "Allow"}]}), None,
     "does not deny s3express:CreateSession on one key being null alone"),
    (guide(policy={**POLICY, "Statement": [{**POLICY["Statement"][0], "Condition": {
        "Null": {KEY: "true"}, "StringEquals": {"s3express:SessionMode": "ReadOnly"}}}]}), None, "null alone"),
    (guide().replace(USED, "S3 uses the key."), None, "does not say the key S3 uses"),
    (None, policies(note=NOTE.replace("s3:InventoryAccessibleOptionalFields", "s3:x-amz-acl")),
     "names s3:x-amz-acl, not s3:InventoryAccessibleOptionalFields"),
    (None, policies(note="Directory buckets take another key."), "0 notes on the key directory buckets use"),
    (None, policies(note=NOTE.replace(FIELDS, "s3express:OtherFields")), "gives no row"),
])
def test_pages_saying_something_else_are_refused(user_guide, examples, message):
    with pytest.raises(ValueError, match=message):
        f.build(pages(user_guide, examples))


def test_the_file_is_stale_when_the_pages_say_something_else():
    built = f.build(pages())
    read = [pages()(url) for url in f.PAGES]

    assert not f.stale(built, *read)
    read[f.PAGES.index(f.GUIDE)] = guide(required=REQUIRED.replace("CreateSession</code> request", "PutObject</code> "
                                                                                                    "request"))
    assert f.stale(built, *read)
