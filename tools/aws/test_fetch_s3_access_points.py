#!/usr/bin/env python3
"""Tests for fetch_s3_access_points.py, on pages in the Amazon S3 User Guide's markup."""
from __future__ import annotations

import json

import pytest

import fetch_s3_access_points as f

PERMIT = ('<p>For an application or user to be able to access objects through an access point, both the access point '
          'and the underlying bucket or Amazon FSx file system must permit the request.</p>')
KEYS = ('<dl><dt><code class="code">s3:DataAccessPointArn</code></dt><dd><p>This example shows a string that you can '
        'use to match on an access point ARN. The following example matches all access points.</p></dd>'
        '<dt><code class="code">s3:DataAccessPointAccount</code></dt><dd><p>This example shows a string operator '
        'that you can use to match on the account ID of the owner of an access point.</p></dd>'
        '<dt><code class="code">s3:AccessPointNetworkOrigin</code></dt><dd><p>This example shows a string operator '
        'that you can use to match on the network origin, either <code>Internet</code> or <code>VPC</code>.</p>'
        '</dd></dl>')
EXAMPLE = ('<h6 class="awsdocs-block-title">Example 1 \u2013 Service control policy to prevent internet access points'
           '</h6><pre class="programlisting"><code>{\n "Version": "2012-10-17",\n "Statement": [{"Effect": "Deny", '
           '"Action": "s3:CreateAccessPoint", "Resource": "*", "Condition": {"StringNotEquals": '
           '{"s3:AccessPointNetworkOrigin": "VPC"}}}]\n}</code></pre>')
ENCODES = ('<p>Access point ARNs are similar to bucket ARNs, but they are explicitly typed and encode the access '
           'point\'s AWS Region and the AWS account ID of the access point\'s owner.</p>')
FORMATS = ('<p>Access point ARNs use the following format:</p><pre class="programlisting"><code>arn:aws:s3:'
           '<code class="replaceable">region</code>:<code class="replaceable">account-id</code>:accesspoint/'
           '<code class="replaceable">resource</code></code></pre>'
           '<p>ARNs for objects accessed through an access point use the following format:</p>'
           '<pre class="programlisting"><code>arn:aws:s3:<code class="replaceable">region</code>:'
           '<code class="replaceable">account-id</code>:accesspoint/<code class="replaceable">access-point-name</code>'
           '/object/<code class="replaceable">resource</code></code></pre>')
TABLE = ('<table><tr><th>S3 operation</th><th>Access point attached to an S3 bucket</th>'
         '<th>Access point attached to an FSx for ONTAP or FSx for OpenZFS volume</th></tr>'
         '<tr><td><p><code class="code"><a href="x">GetObject</a></code></p></td><td><p>Supported</p></td>'
         '<td><p>Supported</p></td></tr>'
         '<tr><td><p><code class="code"><a href="x">ListObjectsV2</a></code></p></td><td><p>Supported</p></td>'
         '<td><p>Supported. For supported combinations, see its guide.</p></td></tr>'
         '<tr><td><p><code class="code"><a href="x">PutBucketPolicy</a></code></p></td><td><p>Not supported</p></td>'
         '<td><p>Not supported</p></td></tr></table>')
TAGGING = ('<p>The aws:ResourceTag condition key can only be used for S3 actions performed via an access point ARN '
           'for general purpose buckets and covers the underlying access point tags only.</p>'
           '<p>You can create an access point with tags. To allow tagging during the <code class="code">'
           'CreateAccessPoint</code> API operation, you must create a policy that includes both the '
           '<code class="code">s3:TagResource</code> and <code class="code">s3:CreateAccessPoint</code> actions.</p>')


def pages(**changed: str) -> tuple[str, str, str, str]:
    given = {"policies": PERMIT + KEYS + EXAMPLE, "naming": ENCODES + FORMATS, "compatibility": TABLE,
             "tagging": TAGGING, **changed}
    return given["policies"], given["naming"], given["compatibility"], given["tagging"]


def test_each_sentence_format_key_example_and_row_is_copied_as_it_stands():
    built = f.content(*pages())
    assert built["permit"] == [{"page": f.POLICIES, "sentence": "For an application or user to be able to access "
                                "objects through an access point, both the access point and the underlying bucket or "
                                "Amazon FSx file system must permit the request.",
                                "through": "access point", "underlying": ["bucket", "Amazon FSx file system"]}]
    assert [(row["things"], row["format"]) for row in built["formats"]] == [
        ("Access point ARNs", "arn:aws:s3:{region}:{account-id}:accesspoint/{resource}"),
        ("ARNs for objects accessed through an access point",
         "arn:aws:s3:{region}:{account-id}:accesspoint/{access-point-name}/object/{resource}")]
    assert built["encodes"][0]["encoded"] == ["the access point's AWS Region",
                                              "the AWS account ID of the access point's owner"]
    assert {row["key"]: row["matches"] for row in built["keys"]} == {
        "s3:DataAccessPointArn": "an access point ARN",
        "s3:DataAccessPointAccount": "the account ID of the owner of an access point",
        "s3:AccessPointNetworkOrigin": "the network origin, either Internet or VPC"}
    assert built["examples"] == [{"page": f.POLICIES, "title": "Service control policy to prevent internet access "
                                  "points", "policies": [{"Version": "2012-10-17", "Statement": [
                                      {"Effect": "Deny", "Action": "s3:CreateAccessPoint", "Resource": "*",
                                       "Condition": {"StringNotEquals": {"s3:AccessPointNetworkOrigin": "VPC"}}}]}]}]
    # Every column's cell, the FSx volume's as well as the bucket's.
    fsx = "Access point attached to an FSx for ONTAP or FSx for OpenZFS volume"
    assert [(row["operation"], row["column"], row["said"]) for row in built["operations"]] == [
        ("GetObject", "Access point attached to an S3 bucket", "Supported"),
        ("GetObject", fsx, "Supported"),
        ("ListObjectsV2", "Access point attached to an S3 bucket", "Supported"),
        ("ListObjectsV2", fsx, "Supported. For supported combinations, see its guide."),
        ("PutBucketPolicy", "Access point attached to an S3 bucket", "Not supported"),
        ("PutBucketPolicy", fsx, "Not supported")]


def test_the_tagging_page_gives_whose_tags_a_key_covers_and_what_tagging_during_a_create_needs():
    built = f.content(*pages())
    assert built["resourceTags"] == [{"page": f.TAGGING, "sentence": "The aws:ResourceTag condition key can only be "
                                      "used for S3 actions performed via an access point ARN for general purpose "
                                      "buckets and covers the underlying access point tags only.",
                                      "key": "aws:ResourceTag", "via": "access point ARN", "covers": "access point"}]
    assert [(row["operation"], row["actions"]) for row in built["tagOnCreate"]] == [
        ("CreateAccessPoint", ["s3:TagResource", "s3:CreateAccessPoint"])]


def test_a_reworded_page_is_refused():
    with pytest.raises(ValueError, match="must permit"):
        f.content(*pages(policies=PERMIT.replace("must permit", "may permit") + KEYS + EXAMPLE))
    with pytest.raises(ValueError, match="without saying what it matches on"):
        f.content(*pages(policies=PERMIT + KEYS.replace("use to match on", "use for") + EXAMPLE))
    with pytest.raises(ValueError, match="ARN formats"):
        f.content(*pages(naming=ENCODES))
    with pytest.raises(ValueError, match="no table of S3 operations"):
        f.content(*pages(compatibility=TABLE.replace("S3 operation", "Operation")))
    with pytest.raises(ValueError, match="a row of 2 cells under 3 headings"):
        f.content(*pages(compatibility=TABLE.replace("<td><p>Supported</p></td></tr>", "</tr>", 1)))
    with pytest.raises(ValueError, match="whose tags a key covers"):
        f.content(*pages(tagging=TAGGING.replace("tags only", "tags")))
    with pytest.raises(ValueError, match="tagging during an operation"):
        f.content(*pages(tagging=TAGGING.replace("includes both", "includes")))


def test_stale_compares_everything_but_the_date():
    built = f.content(*pages())
    assert not f.stale(dict(built, _source={"retrieved": "2000-01-01"}), *pages())
    assert f.stale(built, *pages(compatibility=TABLE.replace("Not supported", "Supported")))


def test_verify_reads_every_page_and_says_whether_the_file_still_matches(tmp_path, monkeypatch, capsys):
    output = tmp_path / "s3-access-points.json"
    monkeypatch.setattr(f, "OUTPUT", output)
    monkeypatch.setattr(f, "REPO_ROOT", tmp_path)
    served = dict(zip(f.PAGES, pages()))
    assert f.main([], fetch=served.__getitem__) == 0
    assert f.main(["--verify"], fetch=served.__getitem__) == 0
    served[f.COMPATIBILITY] = TABLE.replace("Not supported", "Supported")
    assert f.main(["--verify"], fetch=served.__getitem__) == 1
    assert "no longer says what the S3 user guide does" in capsys.readouterr().err


def test_the_vendored_file_gives_both_formats_every_key_and_the_tagging_sentences():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    assert {row["things"] for row in vendored["formats"]} == {"Access point ARNs",
                                                             "ARNs for objects accessed through an access point"}
    assert {row["key"] for row in vendored["keys"]} == {"s3:DataAccessPointArn", "s3:DataAccessPointAccount",
                                                       "s3:AccessPointNetworkOrigin"}
    assert [row["operation"] for row in vendored["tagOnCreate"]] == ["CreateAccessPoint"]
    assert [row["covers"] for row in vendored["resourceTags"]] == ["access point"]
    assert {"ListObjects", "ListObjectsV2"} <= {row["operation"] for row in vendored["operations"]}
    assert {row["column"] for row in vendored["operations"]} == {
        "Access point attached to an S3 bucket", "Access point attached to an FSx for ONTAP or FSx for OpenZFS volume",
        "Access point attached to an Amazon S3 recovery point in AWS Backup"}
    assert [row["underlying"] for row in vendored["permit"]] == [["bucket", "Amazon FSx file system"]]
