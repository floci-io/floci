#!/usr/bin/env python3
"""Tests for fetch_s3_conditions.py, on pages in the markup of the Service Authorization Reference and the S3 user
guide."""
from __future__ import annotations

import pytest

import fetch_s3_conditions as f

KEY = "s3:x-amz-server-side-encryption-aws-kms-key-id"
KEY_ARN = "arn:${Partition}:kms:${Region}:${Account}:key/${KeyId}"
ROW = "Filters access by AWS KMS customer managed CMK for server-side encryption"
FORMAT = ('arn:aws:kms:<code class="replaceable">region</code>:<code class="replaceable">acct-id</code>:key/'
          '<code class="replaceable">key-id</code>')
USED = ("Regardless, the AWS KMS key ID that Amazon S3 uses for object encryption must match the AWS KMS key ID in the "
        "policy, otherwise Amazon S3 denies the request.")


def row(first: str, second: str) -> str:
    return f'<tr><td><a id="key-{first}">{first}</a></td><td><p>{second}</p></td><td>ARN</td></tr>'


def page(prefix: str, keys: str = "", types: str = "") -> str:
    return (f'<p>(service prefix: <code class="code">{prefix}</code>)</p>'
            f"<table><tr><th>Resource types</th><th>ARN</th></tr>{types}</table>"
            f"<table><tr><th>Condition keys</th><th>Description</th><th>Type</th></tr>{keys}</table>")


def guide(policy_format: str = FORMAT, used: str = USED) -> str:
    # The guide's line breaks and indentation, which the script reads as single spaces.
    return (f'<p>To require that a particular AWS KMS key be used to encrypt the objects in a\n            bucket, you '
            f'can use the <code class="code">{KEY}</code>\n            condition key. To specify the KMS key, you must '
            f'use a key Amazon Resource Name (ARN)\n            that is in the\n                    '
            f'<code class="code">{policy_format}</code>\n            format. AWS Identity and Access Management does '
            f'not validate if the string exists. </p><div><p>Note {used}</p></div>')


KEYS = (row(KEY, ROW) + row("s3:x-amz-server-side-encryption", "Filters access by server-side encryption")
        + row("s3:versionid", "Filters access by a specific object version"))
TYPES = (row("alias", "arn:${Partition}:kms:${Region}:${Account}:alias/${Alias}") + row("key", KEY_ARN))
INDEX = ('<a href="./list_amazons3.html">Amazon S3 (s3)</a>'
         '<a href="./list_kms.html">AWS Key Management Service (kms)</a>')
SAME = ("Each Amazon S3 condition key maps to the same name request header allowed by the API on which the condition "
        "can be set.")
BEHAVIOUR = "Amazon S3\u2010specific condition keys dictate the behavior of the same name request headers."
EXAMPLE = ("For example, the condition key s3:VersionId used to grant conditional permission for the "
           "s3:GetObjectVersion permission defines behavior of the versionId query parameter that you set in a GET "
           "Object request.")


def named(same: str = SAME, example: str = EXAMPLE) -> str:
    # The page's markup: the keys and actions in code, the sentences broken across lines.
    marked = example.replace("s3:VersionId", '<code class="code">s3:VersionId</code>\n   ').replace(
        "s3:GetObjectVersion", '<code class="code">s3:GetObjectVersion</code>')
    return f"<p>{same}\n            {BEHAVIOUR} {marked}</p>"


def pages(s3: str | None = None, user_guide: str | None = None, index: str = INDEX, kms: str | None = None,
          same_name: str | None = None):
    return {f.PAGE: page("s3", KEYS) if s3 is None else s3, f.GUIDE: guide() if user_guide is None else user_guide,
            f.INDEX: index, f.SERVICE_PAGES[0]: page("kms", types=TYPES) if kms is None else kms,
            f.NAMED_PAGE: named() if same_name is None else same_name}.__getitem__


def test_a_key_the_guide_gives_the_format_of_another_services_arn_is_read_as_that_services_type():
    # The format is the ARN of KMS's key, not its alias, with the guide's placeholders for the key's variables.
    assert f.build(pages())["keys"] == [
        {"key": KEY, "service": "AWS Key Management Service", "namespace": "kms", "type": "key", "arn": KEY_ARN,
         "row": ROW, "policyFormat": "arn:aws:kms:region:acct-id:key/key-id",
         "formatSentence": "To specify the KMS key, you must use a key Amazon Resource Name (ARN) that is in the "
                           "arn:aws:kms:region:acct-id:key/key-id format.",
         "usedSentence": USED}]


def test_the_page_on_s3_and_iam_gives_every_key_the_request_member_of_its_name():
    # The service the sentence names is the one of the reference's page, and the example's key is spelled as the
    # reference's table spells it.
    assert f.build(pages())["sameName"] == {
        "service": "Amazon S3", "namespace": "s3", "location": "header", "sentence": SAME,
        "behaviourSentence": BEHAVIOUR,
        "example": {"key": "s3:versionid", "action": "s3:GetObjectVersion", "parameter": "versionId",
                    "request": "GET Object", "sentence": EXAMPLE}}


def test_a_page_on_s3_and_iam_saying_something_else_is_refused():
    with pytest.raises(ValueError, match="does not say what in a request gives each key"):
        f.build(pages(same_name=named(same=SAME.replace("same name", "matching"))))
    with pytest.raises(ValueError, match="does not say what in a request gives each key"):
        f.build(pages(same_name=named(example=EXAMPLE.replace("query parameter", "parameter"))))
    # Another service's keys, or an example key or action the reference does not give.
    with pytest.raises(ValueError, match="not of Amazon S3"):
        f.build(pages(same_name=named(same=SAME.replace("Amazon S3", "Amazon S3 Glacier"))))
    with pytest.raises(ValueError, match="not a key"):
        f.build(pages(same_name=named(example=EXAMPLE.replace("s3:VersionId", "s3:Version"))))
    with pytest.raises(ValueError, match="not a key"):
        f.build(pages(same_name=named(example=EXAMPLE.replace("s3:GetObjectVersion", "s3x:GetObjectVersion"))))


def test_a_page_whose_layout_changed_is_refused():
    with pytest.raises(ValueError, match="lists no services"):
        f.build(pages(index=""))
    with pytest.raises(ValueError, match="does not say the key S3 uses"):
        f.build(pages(user_guide=guide(used=USED.replace("must match", "should match"))))
    with pytest.raises(ValueError, match="gives no key the format of an ARN"):
        f.build(pages(user_guide=guide().replace("you must use a key", "you use a key")))
    with pytest.raises(ValueError, match="which .* gives no row"):
        f.build(pages(s3=page("s3", row("s3:x-amz-server-side-encryption", "Filters access by encryption"))))
    with pytest.raises(ValueError, match="not kms"):
        f.build(pages(kms=page("awskms", types=TYPES)))
    # A format of a service the reference does not list, or whose page the script does not read.
    with pytest.raises(ValueError, match="of no service"):
        f.build(pages(user_guide=guide(FORMAT.replace(":kms:", ":kmx:"))))
    with pytest.raises(ValueError, match="add it to SERVICE_PAGES"):
        f.build(pages(index=INDEX.replace("list_kms.html", "list_awskms.html")))


def test_a_format_that_is_the_arn_of_no_one_type_of_one_variable_is_refused():
    with pytest.raises(ValueError, match="gives 0 resource types"):
        f.build(pages(kms=page("kms", types=TYPES.replace("key/", "keys/"))))
    with pytest.raises(ValueError, match="gives 2 resource types"):
        f.build(pages(kms=page("kms", types=TYPES + row("any", "arn:${Partition}:kms:${Region}:${Account}:"
                                                              "${Kind}/${Id}"))))
    with pytest.raises(ValueError, match="not one ending in one variable"):
        f.build(pages(kms=page("kms", types=row("key", "arn:${Partition}:kms:${Region}:${Account}:"
                                                       "${Kind}/${KeyId}"))))


def test_the_file_is_stale_when_the_pages_say_something_else():
    vendored = f.build(pages())
    kms = page("kms", types=TYPES)
    assert not f.stale(vendored, page("s3", KEYS), guide(), INDEX, kms, named())
    assert f.stale(vendored, page("s3", KEYS.replace("customer managed", "managed")), guide(), INDEX, kms, named())
    assert f.stale(vendored, page("s3", KEYS), guide(), INDEX, page("kms", types=TYPES.replace("KeyId", "Id")),
                   named())
    assert f.stale(vendored, page("s3", KEYS), guide(), INDEX, kms, named(example=EXAMPLE.replace("GET", "HEAD")))
