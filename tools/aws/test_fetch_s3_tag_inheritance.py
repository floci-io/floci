#!/usr/bin/env python3
"""Tests for fetch_s3_tag_inheritance.py, on pages in the Amazon S3 User Guide's markup."""
from __future__ import annotations

import json

import pytest

import fetch_s3_tag_inheritance as f

PARENT = ('<p>In your IAM policies, you can control access to S3 resources based on the bucket\'s tags by\n using '
          '<a href="x">condition keys</a>.</p>')
ABAC = ('<p>Use this condition key to compare the tag key-value pair. S3 evaluates this condition key only after you '
        'enable ABAC on your bucket. For example, you could require it.</p>')
EXAMPLE = ('<pre class="programlisting"><code>{\n "Version": "2012-10-17",\n "Statement": [{"Sid": '
           '"DenyObjectOperations", "Effect": "Deny", "Principal": "*", "Action": ["s3:ListBucket", "s3:GetObject", '
           '"s3:PutObject"],\n "Resource": "arn:aws:s3:::aws-s3-demo/*", "Condition": {"StringEquals": '
           '{"aws:ResourceTag/project": "${aws:PrincipalTag/project}"}}}]\n}</code></pre>')


def page(*parts: str) -> str:
    return f'<div id="main-col-body">{"".join(parts)}</div><div class="prev-next"></div>'


def test_the_parent_sentence_the_abac_sentence_and_the_object_example_are_copied_as_they_stand():
    # No type is read from the sentence's words: the generator takes the parent from the example's object.
    built = f.build(page(PARENT), page(ABAC, EXAMPLE))
    assert built["parents"] == [{"sentence": "In your IAM policies, you can control access to S3 resources based on "
                                 "the bucket's tags by using condition keys."}]
    assert built["abac"] == f.ABAC
    assert built["objectExample"] == {"actions": ["s3:ListBucket", "s3:GetObject", "s3:PutObject"],
                                      "resource": "arn:aws:s3:::aws-s3-demo/*",
                                      "conditionKeys": ["aws:ResourceTag/project"]}


def test_a_reworded_page_is_refused():
    with pytest.raises(ValueError, match="by a parent's tags"):
        f.build(page(PARENT.replace("S3 resources", "buckets")), page(ABAC, EXAMPLE))
    with pytest.raises(ValueError, match="no longer says 'S3 evaluates"):
        f.build(page(PARENT), page(ABAC.replace("only after", "once"), EXAMPLE))
    with pytest.raises(ValueError, match="object operation"):
        f.build(page(PARENT), page(ABAC, EXAMPLE.replace("aws-s3-demo/*", "aws-s3-demo")))


def test_stale_compares_everything_but_the_date():
    built = f.build(page(PARENT), page(ABAC, EXAMPLE))
    assert not f.stale(dict(built, _source={"retrieved": "2000-01-01"}), page(PARENT), page(ABAC, EXAMPLE))
    assert f.stale(built, page(PARENT.replace("the bucket's", "the resource's")), page(ABAC, EXAMPLE))


def test_the_vendored_file_names_no_type_and_gives_an_object_as_its_example():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    assert [sorted(parent) for parent in vendored["parents"]] == [["sentence"]]
    assert vendored["objectExample"]["resource"] == "arn:aws:s3:::aws-s3-demo/*"
    assert vendored["abac"] == f.ABAC
