#!/usr/bin/env python3
"""Tests for fetch_s3_equated_condition_keys.py, on pages in the S3 user guide's markup."""
from __future__ import annotations

import json

import pytest

import fetch_s3_equated_condition_keys as f

POLICY_KEYS = ("<h3>Example 5: Restricting access by the AWS account ID of the bucket owner</h3>"
               "<p>You can use either the <code class=\"code\">aws:ResourceAccount</code> or "
               "<code class=\"code\">s3:ResourceAccount</code> condition key to write IAM or virtual private cloud "
               "(VPC) endpoint policies that restrict user, role, or application access to the Amazon S3 buckets that "
               "are owned by a specific AWS account ID. You can use these condition keys to restrict clients within "
               "your VPC from accessing buckets that you don't own.</p>")
PRIVATELINK = ("<div class=\"awsdocs-note\"><div class=\"awsdocs-note-title\">Note</div>"
               "<p>To specify the AWS account ID of the resource being accessed, you can use either the\n"
               "<code class=\"code\">aws:ResourceAccount</code> or the <code class=\"code\">s3:ResourceAccount</code> "
               "key in your IAM policy. However, be aware that some AWS services rely on access to AWS managed "
               "buckets.</p></div>")


def pages(policy_keys: str = POLICY_KEYS, privatelink: str = PRIVATELINK):
    by_url = dict(zip(f.PAGES, (policy_keys, privatelink)))
    return lambda url: by_url[url]


def test_a_key_named_beside_a_global_key_as_either_of_two_is_vendored_with_each_sentence():
    assert f.build(pages())["keys"] == [{
        "key": "s3:ResourceAccount", "equals": "aws:ResourceAccount", "sentences": [
            {"page": f.PAGES[0], "sentence": "You can use either the aws:ResourceAccount or s3:ResourceAccount "
                                             "condition key to write IAM or virtual private cloud (VPC) endpoint "
                                             "policies that restrict user, role, or application access to the Amazon "
                                             "S3 buckets that are owned by a specific AWS account ID."},
            {"page": f.PAGES[1], "sentence": "To specify the AWS account ID of the resource being accessed, you can use "
                                             "either the aws:ResourceAccount or the s3:ResourceAccount key in your IAM "
                                             "policy."}]}]


@pytest.mark.parametrize("sentence, pair", [
    ("You can use either the aws:ResourceAccount or s3:ResourceAccount condition key.",
     ("s3:ResourceAccount", "aws:ResourceAccount")),
    # Either order names the S3 key and the global key alike.
    ("You can use either the s3:ResourceAccount or the aws:ResourceAccount key.",
     ("s3:ResourceAccount", "aws:ResourceAccount")),
    # Two global keys, or two keys of a service, equate no service key with a global one.
    ("You can use either the aws:SourceAccount or aws:SourceArn condition key.", None),
    ("You can use either the s3:prefix or s3:delimiter condition key.", None),
    ("Use the aws:ResourceAccount condition key.", None),
])
def test_only_a_service_key_and_a_global_key_named_as_either_of_two_are_equated(sentence, pair):
    assert f.equated(sentence) == pair


def test_a_page_naming_no_pair_is_refused_as_changed():
    with pytest.raises(ValueError, match="layout changed"):
        f.build(pages(privatelink="<p>Use the aws:ResourceAccount condition key in your IAM policy.</p>"))


def test_the_file_is_stale_when_a_page_says_something_else():
    vendored = f.build(pages())
    assert not f.stale(vendored, POLICY_KEYS, PRIVATELINK)
    assert f.stale(vendored, POLICY_KEYS.replace("s3:ResourceAccount", "s3:BucketOwnerAccount"), PRIVATELINK)


def test_the_vendored_file_has_no_problem_while_the_pages_say_what_it_does():
    assert f.problems([POLICY_KEYS, PRIVATELINK]) == []
    [problem] = f.problems([POLICY_KEYS.replace("s3:ResourceAccount", "s3:BucketOwnerAccount"), PRIVATELINK])
    assert "no longer says what the S3 user guide does" in problem


def test_the_vendored_file_equates_the_resource_account_keys_on_both_pages():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    assert [(entry["key"], entry["equals"]) for entry in vendored["keys"]] == [
        ("s3:ResourceAccount", "aws:ResourceAccount")]
    assert [sentence["page"] for sentence in vendored["keys"][0]["sentences"]] == list(f.PAGES)
    assert vendored["_source"]["pages"] == list(f.PAGES)
