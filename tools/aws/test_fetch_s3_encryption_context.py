"""Tests for fetch_s3_encryption_context.py."""
import json

import pytest

import fetch_s3_encryption_context as f


def page(*paragraphs: str) -> str:
    body = "".join(f"<p>{paragraph}</p>" for paragraph in paragraphs)
    return f'<html><div id="main-col-body">{body}<div class="prev-next"></div></html>'


CONTEXT = page(
    "By default, Amazon S3 uses the object or bucket Amazon Resource Name (ARN) as the encryption context pair:",
    "If you use SSE-KMS without enabling an S3 Bucket Key, the object ARN is used as the encryption context.",
    "<code>arn:aws:s3:::<i>object_ARN</i></code>",
    "If you use SSE-KMS and enable an <a>S3 Bucket Key</a>, the bucket ARN is used as the encryption context.",
    "You can optionally provide an additional encryption context pair by using the "
    "<code>x-amz-server-side-encryption-context</code> header in an <code>s3:PutObject</code> request.",
    "When it processes your PUT request, Amazon S3 appends the default encryption context of "
    "<code>aws:s3:arn</code> to the one that you provide.",
    "If an AWS KMS key Amazon Resource Name (ARN) or alias is not provided at request time or through the bucket's "
    "default encryption configuration, the AWS managed key (<code>aws/s3</code>) from the uploading account is used "
    "for encryption and required for decryption.")
BUCKET_KEY = page(
    "Regardless of your S3 Bucket Key setting, you can include the "
    "<code>x-amz-server-side-encryption-bucket-key-enabled</code> header with a <code>true</code> or "
    "<code>false</code> value in your request, to override the bucket setting.",
    "<a>PutBucketEncryption</a> <a>ServerSideEncryptionRule</a> accepts the <code>BucketKeyEnabled</code> "
    "parameter for enabling and disabling an S3 Bucket Key.")
PUT_OBJECT = page(
    "Specifies the AWS KMS Encryption Context as an additional encryption context to use for object encryption. "
    "The value of this header is a Base64 encoded string of a UTF-8 encoded JSON, which contains the encryption "
    "context as key-value pairs.")
PAGES = {f.CONTEXT_PAGE: CONTEXT, f.BUCKET_KEY_PAGE: BUCKET_KEY, f.PUT_OBJECT_PAGE: PUT_OBJECT}


def test_each_sentence_is_copied_with_what_it_names():
    built = f.build(PAGES)
    assert [(value["bucketKey"], value["arn"]) for value in built["values"]] == [(False, "object"), (True, "bucket")]
    assert built["values"][1]["sentence"] == ("If you use SSE-KMS and enable an S3 Bucket Key, the bucket ARN is used "
                                              "as the encryption context.")
    assert built["key"]["key"] == "aws:s3:arn"
    assert (built["header"]["header"], built["header"]["operation"]) == ("x-amz-server-side-encryption-context",
                                                                         "PutObject")
    assert (built["encoding"]["encoding"], built["encoding"]["document"]) == ("Base64", "JSON")
    assert built["bucketKeyHeader"]["header"] == "x-amz-server-side-encryption-bucket-key-enabled"
    assert built["bucketKeyRule"]["element"] == "BucketKeyEnabled"
    assert (built["defaultKey"]["alias"], built["defaultKey"]["account"]) == ("aws/s3", "uploading")


@pytest.mark.parametrize("pages", [
    # The ARN without an S3 Bucket Key, nowhere.
    {**PAGES, f.CONTEXT_PAGE: CONTEXT.replace("without enabling", "with")},
    # The AWS managed key a write naming none is encrypted under, nowhere.
    {**PAGES, f.CONTEXT_PAGE: CONTEXT.replace("from the uploading account", "from the bucket owner's account")},
    # The key of the pair, nowhere.
    {**PAGES, f.CONTEXT_PAGE: CONTEXT.replace("appends the default", "adds the default")},
    # The header choosing a Bucket Key, said twice in different words.
    {**PAGES, f.BUCKET_KEY_PAGE: BUCKET_KEY.replace(
        '<div class="prev-next">', "<p>Regardless of your S3 Bucket Key setting, you can include the x-amz-bucket-key "
                                   "header with a true or false value in your request, to override the bucket "
                                   'setting.</p><div class="prev-next">')},
])
def test_a_page_not_saying_one_thing_once_fails_rather_than_being_read_wrong(pages):
    with pytest.raises(ValueError):
        f.build(pages)


def test_the_file_is_stale_when_the_pages_say_something_else_its_date_aside():
    vendored = json.loads(json.dumps(f.build(PAGES)))
    vendored["_source"]["retrieved"] = "2000-01-01"
    assert not f.stale(vendored, *f.fetch_all(PAGES.__getitem__))
    assert f.stale(vendored, {**PAGES, f.CONTEXT_PAGE: CONTEXT.replace("aws:s3:arn", "aws:s3:key")})
