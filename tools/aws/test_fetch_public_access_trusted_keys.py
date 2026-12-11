#!/usr/bin/env python3
"""Tests for fetch_public_access_trusted_keys.py, on pages in the AWS guides' markup."""
from __future__ import annotations

import json

import pytest

import fetch_public_access_trusted_keys as f


def items(*bodies: str) -> str:
    """An itemized list as the guides lay one out."""
    return ('<div class="itemizedlist"><ul class="itemizedlist">'
            + "".join(f'<li class="listitem">{body}</li>' for body in bodies) + "</ul></div>")


def key(name: str) -> str:
    return f'<p><code class="code">{name}</code></p>'


NOTE = ('<div class="awsdocs-note"><div class="awsdocs-note-title"><div class="awsdocs-block-title">Note</div></div>'
        '<div class="awsdocs-note-text"><p>When used in a bucket policy, this value can contain a wildcard for the access '
        'point name\n without rendering the policy public, as long as the account ID is fixed. For\n example, allowing '
        'access to <code class="code">arn:aws:s3:us-west-2:123456789012:accesspoint/*</code> would permit access.</p>'
        '</div></div>')
S3 = ('<html><body><h3 id="public-bucket-policies">Bucket policies</h3><p>When evaluating a bucket policy, Amazon S3 '
      'begins by assuming that the policy is public. To be\n considered non-public, a bucket policy must grant access '
      'only to fixed values\n (values that don\'t contain a wildcard or <a href="x">an AWS Identity and Access '
      'Management\n Policy Variable</a>) for one or more of the following:</p>'
      + items('<p>An AWS principal, user, role, or service principal (e.g.\n<code class="code">aws:PrincipalOrgID'
              '</code>)</p>',
              '<p>A set of CIDR blocks, using <code class="code">aws:SourceIp</code>.</p><div class="awsdocs-note">'
              '<div class="awsdocs-note-text"><p>Values broader than <code class="code">/8</code> are public.</p>'
              '</div></div>',
              '<p><code class="code">aws:userid</code>, outside the pattern\n"<code class="code">AROLEID:*</code>"</p>',
              key("aws:SourceOwner"), key("s3:DataAccessPointArn") + NOTE)
      + "<p>For more information about bucket policies, see Bucket policies.</p></body></html>")
LAMBDA = ('<html><body><h4 id="web-functions-permissions-resource-policy-public-trusted-keys">Use a trusted condition '
          'key</h4><p>Constrain one of the following condition keys to a fixed value. These keys\n identify the '
          'authenticated caller and cannot be set by the requester.</p>'
          + items(key("aws:PrincipalArn"), key("aws:PrincipalIsAWSService"), key("lambda:SourceFunctionArn"))
          + "<p>Naming a trusted key is not sufficient on its own.</p>" + items("<p>String values must not.</p>")
          + "</body></html>")
DSQL = ('<html><body><p>Along with evaluation of the principal specified in the resource-based policy, the following '
        'trusted condition keys are used to complete the evaluation of a resource-based policy for non-public '
        'access:</p>' + items(key("aws:PrincipalAccount"), key("aws:UserId")) + "</body></html>")
IAM = ('<html><body><p>In a policy that allows <code class="code">"Principal": "*"</code>, also include\n'
       '<code class="code">aws:PrincipalOrgID</code>, <code class="code">aws:PrincipalAccount</code>, or\n'
       '<code class="code">aws:PrincipalArn</code>. S3 Block Public Access decides whether a\n policy is public from a '
       'fixed list of condition keys like these, so a policy limited only by agent keys counts as public.</p>'
       '</body></html>')


def section(name: str, data_type: str) -> str:
    return (f'<h2 id="condition-keys-{name.lower()}">aws:{name}</h2><div class="itemizedlist"><ul>'
            f'<li class="listitem"><p><b>Data type</b> &ndash; {data_type}</p></li></ul></div>')


GLOBAL = ("<html><body>" + section("PrincipalArn", "ARN") + section("PrincipalOrgID", "String")
          + section("PrincipalAccount", "String") + section("PrincipalIsAWSService", "Boolean")
          + section("SourceIp", "IP address") + section("UserId", "String") + "</body></html>")
REFERENCES = {
    "s3": {"ConditionKeys": [{"Name": "s3:DataAccessPointArn", "Types": ["ARN"]}]},
    "lambda": {"ConditionKeys": [{"Name": "lambda:SourceFunctionArn", "Types": ["ARN"]}]},
}


def pages(overrides: dict[str, str] | None = None):
    served = {f.S3_PAGE: S3, f.LAMBDA_PAGE: LAMBDA, f.DSQL_PAGE: DSQL, f.IAM_WORKLOAD_PAGE: IAM, f.GLOBAL_KEYS_PAGE: GLOBAL}
    served.update({f.REFERENCE.format(namespace=namespace): json.dumps(reference)
                   for namespace, reference in REFERENCES.items()})
    served.update(overrides or {})
    return lambda url: served[url]


def test_each_list_item_keeps_its_words_and_the_keys_it_names_in_code():
    listed = f.read_list(S3, f.S3_PAGE, f.LISTS["s3"][1])
    assert listed["sentence"].startswith("When evaluating a bucket policy")
    assert [(item["text"], item["keys"]) for item in listed["items"]] == [
        ("An AWS principal, user, role, or service principal (e.g. aws:PrincipalOrgID)", ["aws:PrincipalOrgID"]),
        ("A set of CIDR blocks, using aws:SourceIp.", ["aws:SourceIp"]),
        ('aws:userid, outside the pattern "AROLEID:*"', ["aws:userid"]),
        ("aws:SourceOwner", ["aws:SourceOwner"]),
        ("s3:DataAccessPointArn", ["s3:DataAccessPointArn"])]


def test_an_item_whose_note_allows_a_wildcard_with_a_fixed_account_keeps_that_sentence():
    listed = f.read_list(S3, f.S3_PAGE, f.LISTS["s3"][1])
    assert listed["items"][-1]["fixedAccount"] == ("When used in a bucket policy, this value can contain a wildcard for "
                                                   "the access point name without rendering the policy public, as long "
                                                   "as the account ID is fixed.")
    assert all("fixedAccount" not in item for item in listed["items"][:-1])


def test_only_the_list_after_the_paragraph_is_read():
    listed = f.read_list(LAMBDA, f.LAMBDA_PAGE, f.LISTS["lambda"][1])
    assert [key for item in listed["items"] for key in item["keys"]] == [
        "aws:PrincipalArn", "aws:PrincipalIsAWSService", "lambda:SourceFunctionArn"]


def test_a_sentence_elsewhere_keeps_the_keys_it_names_and_not_its_other_code():
    named = f.read_named(IAM, f.IAM_WORKLOAD_PAGE, f.NAMED["s3"][0][1])
    assert named["keys"] == ["aws:PrincipalOrgID", "aws:PrincipalAccount", "aws:PrincipalArn"]
    assert named["sentence"].startswith('In a policy that allows "Principal": "*", also include aws:PrincipalOrgID,')


def test_a_reworded_page_is_refused():
    with pytest.raises(ValueError, match="was reworded"):
        f.read_list(S3.replace("To be\n considered non-public", "To count as private"), f.S3_PAGE, f.LISTS["s3"][1])
    with pytest.raises(ValueError, match="names no condition key"):
        f.read_list(DSQL.replace("aws:", "global "), f.DSQL_PAGE, f.LISTS["dsql"][1])
    with pytest.raises(ValueError, match="was reworded"):
        f.read_named(IAM.replace("fixed list", "set"), f.IAM_WORKLOAD_PAGE, f.NAMED["s3"][0][1])


def test_every_key_named_gets_the_data_type_aws_gives_it():
    built = f.build(pages())
    assert built["dataTypes"]["aws:PrincipalArn"] == {"type": "ARN", "source": f.GLOBAL_KEYS_PAGE}
    assert built["dataTypes"]["aws:SourceIp"]["type"] == "IP address"
    assert built["dataTypes"]["aws:userid"]["type"] == "String"
    assert built["dataTypes"]["lambda:SourceFunctionArn"] == {
        "type": "ARN", "source": f.REFERENCE.format(namespace="lambda")}
    assert "aws:SourceOwner" not in built["dataTypes"]
    assert built["undocumented"] == ["aws:SourceOwner"]


def test_a_named_key_whose_section_gives_no_data_type_is_refused():
    untyped = GLOBAL.replace('<p><b>Data type</b> &ndash; IP address</p>', "<p>Use it for addresses.</p>")
    with pytest.raises(ValueError, match="aws:SourceIp a section but no data type"):
        f.build(pages({f.GLOBAL_KEYS_PAGE: untyped}))


def test_a_list_that_does_not_follow_the_paragraph_is_refused():
    moved = LAMBDA.replace("cannot be set by the requester.</p>", "cannot be set by the requester.</p><p>Also:</p>")
    with pytest.raises(ValueError, match="no list of keys right after"):
        f.read_list(moved, f.LAMBDA_PAGE, f.LISTS["lambda"][1])


def test_a_service_key_the_reference_gives_no_single_type_is_refused():
    with pytest.raises(ValueError, match="no single type"):
        f.build(pages({f.REFERENCE.format(namespace="s3"): json.dumps({"ConditionKeys": []})}))


def test_the_file_is_stale_when_a_page_says_something_else():
    vendored = f.build(pages())
    assert not f.stale(vendored, f.build(pages()))
    assert f.stale(vendored, f.build(pages({f.DSQL_PAGE: DSQL.replace("aws:UserId", "aws:SourceVpce")})))
    assert f.stale(vendored, f.build(pages({f.GLOBAL_KEYS_PAGE: GLOBAL.replace("&ndash; ARN", "&ndash; String")})))
