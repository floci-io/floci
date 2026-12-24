#!/usr/bin/env python3
"""Tests for fetch_s3express_access_points.py, on pages in the S3 and IAM user guides' markup."""
from __future__ import annotations

import json

import pytest

import fetch_s3express_access_points as f

PERMIT = ('<p>For an application or user to access objects through an access point, both the access point and the '
          'underlying bucket policy must permit the request.</p>')
EXAMPLE_ARN = ('<p>Access point aliases are not supported in policies. Following is an example of an access point '
               'ARN:</p><pre class="programlisting"><code class="nohighlight">\n  arn:aws:s3express:'
               '<code class="replaceable">region</code>:<code class="replaceable">account-id</code>:accesspoint/'
               '<code class="replaceable">myaccesspoint</code>--<code class="replaceable">zoneID</code>--xa-s3\n'
               '</code></pre>')
KEYS = ('<dl><dt><span class="term"><b><code class="code">s3express:DataAccessPointArn</code></b></span></dt><dd><p>'
        'This example shows how to filter access by the Amazon resource name (ARN) of an access point and matches all '
        'access points for AWS account <code class="replaceable">111122223333</code>:</p></dd>'
        '<dt><span class="term"><b><code class="code">s3express:DataAccessPointAccount</code></b></span></dt><dd><p>'
        'This example shows a string operator that you can use to match on the account ID of the owner of an access '
        'point. The following example matches all access points.</p></dd>'
        '<dt><span class="term"><b><code class="code">s3express:AccessPointNetworkOrigin</code></b></span></dt><dd>'
        '<p>This example shows a string operator that you can use to match on the network origin, either '
        '<code>Internet</code> or <code>VPC</code>.</p></dd>'
        '<dt><span class="term"><b><code class="code">s3express:Permissions</code></b></span></dt><dd><p>You can use '
        '<code class="code">s3express:Permissions</code> to restrict access to specific API operations in access '
        'point scope. The following API operations are supported:</p><div class="itemizedlist"><ul>'
        '<li class="listitem"><p><code class="code">PutObject</code></p></li><li class="listitem"><p>'
        '<code class="code">ListBucket</code> (required for <code class="code">ListObjectsV2</code>)</p></li></ul>'
        '</div></dd></dl>')
LISTED = ('<p>You can use access points to access an object using the following S3 data operations.</p>'
          '<div class="itemizedlist">\n <ul class="itemizedlist"><li class="listitem"><p><a href="x">CreateSession</a>'
          '</p></li><li class="listitem"><p><a href="x">PutObject</a></p></li></ul></div>')
ARNS = ('<h2 id="arns-syntax">ARN format</h2><dl><dt><span class="term"><code class="replaceable">region</code></span>'
        '</dt><dd><p>The Region code. For example, us-east-2.</p></dd><dt><span class="term"><code class="replaceable">'
        'account-id</code></span></dt><dd><p>The ID of the AWS account that owns the resource, without the hyphens. '
        'For example, 123456789012.</p></dd></dl>')


def pages(**changed: str) -> tuple[str, str, str]:
    given = {"policies": PERMIT + EXAMPLE_ARN + KEYS, "listing": LISTED, "arns": ARNS, **changed}
    return given["policies"], given["listing"], given["arns"]


def test_each_sentence_format_key_and_operation_is_copied_as_it_stands():
    built = f.content(*pages())
    assert built["permit"] == [{"page": f.POLICIES, "sentence": "For an application or user to access objects through "
                                "an access point, both the access point and the underlying bucket policy must permit "
                                "the request.", "through": "access point", "underlying": ["bucket"]}]
    assert built["formats"] == [{"page": f.POLICIES, "sentence": "Following is an example of an access point ARN:",
                                 "thing": "access point",
                                 "format": "arn:aws:s3express:{region}:{account-id}:accesspoint/{myaccesspoint}--"
                                           "{zoneID}--xa-s3"}]
    assert [(row["placeholder"], row["sentence"]) for row in built["defined"]] == [
        ("region", "The Region code."),
        ("account-id", "The ID of the AWS account that owns the resource, without the hyphens.")]
    assert [(row["key"], row["matches"]) for row in built["keys"]] == [
        ("s3express:DataAccessPointArn", "the Amazon resource name (ARN) of an access point"),
        ("s3express:DataAccessPointAccount", "the account ID of the owner of an access point"),
        ("s3express:AccessPointNetworkOrigin", "the network origin, either Internet or VPC")]
    assert [(row["key"], row["permissions"]) for row in built["scoped"]] == [
        ("s3express:Permissions", ["PutObject", "ListBucket (required for ListObjectsV2 )"])]
    assert [row["operation"] for row in built["operations"]] == ["CreateSession", "PutObject"]


def test_a_key_defined_in_other_words_is_refused():
    other = KEYS.replace("how to filter access by the Amazon resource name (ARN) of an access point and matches",
                         "an access point")
    with pytest.raises(ValueError, match="s3express:DataAccessPointArn in words this script does not read"):
        f.content(*pages(policies=PERMIT + EXAMPLE_ARN + other))


@pytest.mark.parametrize("changed, refusal", [
    ({"policies": EXAMPLE_ARN + KEYS}, "says nothing must permit a request through an access point"),
    ({"policies": PERMIT + KEYS}, "gives no example access point ARN"),
    ({"listing": "<p>You can use access points.</p>"}, "lists no operation an access point takes"),
    ({"listing": LISTED.replace("PutObject", "Put objects")}, "lists 'Put objects', no operation's name"),
    ({"arns": ARNS.replace("account-id", "owner")}, "defines no account-id part of an ARN"),
])
def test_a_page_saying_none_of_it_is_refused(changed, refusal):
    with pytest.raises(ValueError, match=refusal):
        f.content(*pages(**changed))


def test_the_file_is_stale_once_a_page_says_otherwise():
    vendored = f.content(*pages())
    assert not f.stale(vendored, *pages())
    assert f.stale(vendored, *pages(listing=LISTED.replace("PutObject", "GetObject")))


def test_the_vendored_file_holds_the_directory_bucket_pages():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    assert vendored["permit"][0]["underlying"] == ["bucket"]
    assert [row["thing"] for row in vendored["formats"]] == ["access point"]
    assert {row["key"] for row in vendored["keys"]} == {
        "s3express:DataAccessPointArn", "s3express:DataAccessPointAccount", "s3express:AccessPointNetworkOrigin"}
    assert "CreateSession" in {row["operation"] for row in vendored["operations"]}
