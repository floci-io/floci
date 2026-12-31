#!/usr/bin/env python3
"""Tests for fetch_s3tables_tag_keys.py, on pages in the S3 User Guide's markup."""
from __future__ import annotations

import json

import pytest

import fetch_s3tables_tag_keys as f

ON_CREATE = "When you create a table bucket with tags, this condition key acts on the tags in the request."
CREATED_BY = ('This condition key applies when tag keys are passed in a <code class="code">TagResource</code> or '
              '<code class="code">CreateTableBucket</code> API operation request, or when tagging or creating a table '
              'bucket with tags using the Amazon S3 Console, the AWS Command Line Interface (CLI), or the AWS SDKs.')
# The aws:TagKeys section, which names the operations too, three of them, and is not read.
TAG_KEYS = ('<h4 id="table-bucket-condition-key-tag-keys">aws:TagKeys</h4><p>This condition key applies when tag keys '
            'are passed in a <code class="code">TagResource</code>, <code class="code">UntagResource</code>, or '
            '<code class="code">CreateTableBucket</code> API operations or when tagging, untagging, or creating a '
            'table bucket with tags.</p>')


def page(on_create: str = ON_CREATE, created_by: str = CREATED_BY, heading: str = "s3tables:TableBucketTag/tag-key",
         key_section: str = "table-bucket-condition-key") -> str:
    return (f'<div id="main-col-body"><h1 id="table-bucket-tagging">Tagging table buckets</h1>'
            f'<h4 id="table-bucket-condition-key-request-tag">aws:RequestTag/key-name</h4>'
            f'<p>Use this condition key to compare the tag key-value pair passed in the request.</p>'
            f'<p>{created_by}</p>{TAG_KEYS}'
            f'<h4 id="{key_section}">{heading}</h4>'
            f'<p>Use this condition key to grant permissions to specific data in table buckets using tags. The '
            f'exceptions are: </p><div class="itemizedlist"><ul class="itemizedlist"><li class="listitem"><p>'
            f'{on_create}</p></li></ul></div>'
            f'<h4 id="example-table-buckets-abac-policies">Example ABAC policies for table buckets</h4></div>')


def test_the_key_and_the_operation_creating_its_resource_are_copied_as_the_page_gives_them():
    assert f.build(page())["keys"] == [{
        "key": "s3tables:TableBucketTag/", "operation": "CreateTableBucket", "sentence": ON_CREATE,
        "operationSentence": "This condition key applies when tag keys are passed in a TagResource or "
                             "CreateTableBucket API operation request, or when tagging or creating a table bucket "
                             "with tags using the Amazon S3 Console, the AWS Command Line Interface (CLI), or the AWS "
                             "SDKs."}]


@pytest.mark.parametrize("arguments, problem", [
    ({"key_section": "table-bucket-key"}, "has no section table-bucket-condition-key"),
    ({"heading": "aws:ResourceTag/key-name"}, "which is no S3 Tables tag key"),
    ({"on_create": "When you create a table with tags, this condition key acts on the tags applied to the table "
                   "bucket."}, "what the key acts on when a resource is created with tags"),
    ({"on_create": ON_CREATE + "</p></li><li><p>" + ON_CREATE}, "what the key acts on when a resource is created"),
    ({"created_by": CREATED_BY.replace("tagging or creating", "creating or tagging")},
     "which operation creates a resource with tags"),
    ({"on_create": ON_CREATE.replace("table bucket", "namespace")}, "names the operation creating a table bucket"),
])
def test_a_reworded_page_is_refused(arguments, problem):
    with pytest.raises(ValueError, match=problem):
        f.build(page(**arguments))


def test_stale_compares_everything_but_the_date():
    built = f.build(page())
    assert not f.stale(dict(built, _source={"retrieved": "2000-01-01"}), page())
    assert f.stale(built, page(created_by=CREATED_BY.replace("CreateTableBucket", "CreateBucket")))


def test_the_vendored_file_is_what_its_fetcher_writes():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    assert [(entry["key"], entry["operation"]) for entry in vendored["keys"]] == [
        ("s3tables:TableBucketTag/", "CreateTableBucket")]
    assert vendored["keys"][0]["sentence"] == ON_CREATE
    assert vendored["_source"]["fetcher"] == "tools/aws/fetch_s3tables_tag_keys.py"
