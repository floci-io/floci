#!/usr/bin/env python3
"""Tests for fetch_s3_policy_refusals.py, on pages in the layout of the S3 user guide's, checks in the layout of AWS's
evaluation suite's checks of the size of a bucket policy and a record in the layout of AWS's emulator's."""

from __future__ import annotations

import json

import pytest

import fetch_s3_policy_refusals as f

TOC = json.dumps({"contents": [
    {"title": "Adding a bucket policy", "href": "add-bucket-policy.html"},
    {"title": "Access points", "href": "access-points.html", "contents": [
        {"title": "Restrictions", "href": "access-points-restrictions.html"}]},
    {"title": "Access Grants", "href": "access-grants.html"},
]})
PAGES = {
    "add-bucket-policy.html": '<div class="awsdocs-note-text"><p>Bucket policies are limited to 20 KB in size.</p>'
                              '</div>',
    "access-points.html": "<p>Use access points to manage access.</p>",
    "access-points-restrictions.html": "<ul><li><p>After you create an access point, you can't change its VPC "
                                       "configuration.</p></li><li><p>Access point policies are limited to 20 KB in "
                                       "size.</p></li></ul>",
    "access-grants.html": "<p>You can use S3 Access Grants to specify varying object-level permissions at scale; "
                          "whereas, bucket policies are limited to 20 KB in size. Granting permissions to objects "
                          "might not be practical, especially since bucket policies are limited to 20 KB in "
                          "size.</p>",
}

# A check of a policy past the size, laid out as the suite's are: the size and the refusal defined at its top, and the
# answer of the call compared with the refusal, beside a refusal of another call naming no size.
CHECK = '''
CHECK = "bucket-policy-over-twenty-kb-rejected"
_MAX_BYTES = 20480
_POLICY_TOO_LARGE = (
    "MalformedPolicy",
    f"Normalized policy document exceeds the maximum allowed size of {_MAX_BYTES} bytes",
)


def _error(fn):
    return "code", "message"


def run(ctx):
    s3 = ctx.client("s3")
    got = _error(lambda: s3.put_bucket_policy(Bucket="b", Policy="{}"))
    assert got == _POLICY_TOO_LARGE, f"expected {_POLICY_TOO_LARGE!r}"
    absent = _error(lambda: s3.get_bucket_policy(Bucket="b"))
    assert absent == ("NoSuchBucketPolicy", "The bucket policy does not exist")
'''
OTHER_CHECK = CHECK.replace("bucket-policy-over-twenty-kb-rejected", "bucket-policy-size-ignores-whitespace") \
    .replace("_MAX_BYTES", "_LIMIT").replace("_POLICY_TOO_LARGE", "_TOO_LARGE")

MODEL = {"operations": {"PutBucketPolicy": {}, "GetBucketPolicy": {}}, "shapes": {}}

# A record laid out as the emulator's are: what AWS sent, beside what the emulator did, and a replay quoting a detail.
RECORD = """Issue-Corpus-Kind: wire

## Description
Cause 1 of 5: a policy whose Action applies to no resource in its statement is accepted. AWS: 400 Code \
'MalformedPolicy', Message 'Action does not apply to any resource(s) in statement', with <Detail> 'Action "<action>" \
in Statement "<sid>"' where action and sid come from the submitted document. Recorded behavior only.

Replay: body empty where AWS returns MalformedPolicy with Detail 'Action "s3:GetObject" in Statement "Allow"'.
"""


def served(pages: dict[str, str] | None = None, check: str = CHECK, other: str = OTHER_CHECK,
           record: str = RECORD):
    read = {f.TOC_PAGE: TOC, **{f.GUIDE + name: page for name, page in (pages or PAGES).items()},
            f.RAW + f.CHECKS[0]: check, f.RAW + f.CHECKS[1]: other, f.RECORD: record}
    return read.__getitem__


def built(pages: dict[str, str] | None = None, check: str = CHECK, other: str = OTHER_CHECK,
          record: str = RECORD) -> dict:
    return f.build(served(pages, check, other, record), MODEL, "botocore test")


def test_each_kind_of_policy_is_limited_to_the_size_its_sentences_give():
    limits = {entry["kind"]: entry for entry in built()["limits"]}
    assert list(limits) == ["access point", "bucket"]
    assert limits["access point"]["kilobytes"] == 20
    assert limits["access point"]["pages"] == [f.GUIDE + "access-points-restrictions.html"]
    assert limits["bucket"]["pages"] == [f.GUIDE + "add-bucket-policy.html", f.GUIDE + "access-grants.html"]
    assert len(limits["bucket"]["sentences"]) == 3


def test_a_sentence_limiting_a_kind_after_other_words_is_of_the_longest_kind_a_sentence_opens_with():
    assert f.kind_of("especially since bucket", {"bucket", "table bucket and table access"}) == "bucket"
    assert f.kind_of("since table bucket and table access", {"bucket", "table bucket and table access"}) == \
        "table bucket and table access"
    assert f.kind_of("Bucket", set()) == "bucket"
    assert f.kind_of("especially since object", {"bucket"}) is None


def test_a_kind_no_sentence_opens_with_stops_the_build():
    pages = {**PAGES, "add-bucket-policy.html": "<p>Note that bucket policies are limited to 20 KB in size.</p>"}
    with pytest.raises(ValueError, match="no sentence opens with"):
        built(pages)


def test_a_sentence_limiting_policies_in_other_words_stops_the_build():
    pages = {**PAGES, "access-points.html": "<p>Access point policies are limited in size to 20 KB.</p>"}
    with pytest.raises(ValueError, match="in words this does not read"):
        built(pages)


def test_a_kind_given_two_sizes_stops_the_build():
    pages = {**PAGES, "access-points.html": "<p>Access point policies are limited to 40 KB in size.</p>"}
    with pytest.raises(ValueError, match="limit access point policies to 40 and 20 KB"):
        built(pages)


def test_a_refusal_naming_a_size_is_the_operation_the_check_calls_with_the_size_written_as_a_placeholder():
    assert built()["refusals"] == [{
        "operation": "PutBucketPolicy",
        "code": "MalformedPolicy",
        "message": "Normalized policy document exceeds the maximum allowed size of {limit} bytes",
        "limit": 20480,
        "checks": ["bucket-policy-over-twenty-kb-rejected", "bucket-policy-size-ignores-whitespace"],
    }]


def test_two_checks_asserting_two_sizes_are_two_refusals():
    other = OTHER_CHECK.replace("_LIMIT = 20480", "_LIMIT = 10240")
    assert [entry["limit"] for entry in built(other=other)["refusals"]] == [10240, 20480]


def test_a_check_asserting_no_refusal_naming_a_size_stops_the_build():
    with pytest.raises(ValueError, match="no refusal of a policy past a size found"):
        built(other=OTHER_CHECK.replace("{_LIMIT}", "20480"))


def test_an_operation_the_model_does_not_have_stops_the_build():
    with pytest.raises(ValueError, match="botocore's S3 model has no operation"):
        built(check=CHECK.replace("s3.put_bucket_policy(", "s3.put_bucket_policyz("))


def test_a_message_holding_a_brace_stops_the_build():
    with pytest.raises(ValueError, match="holds a brace"):
        built(check=CHECK.replace("Normalized policy", "Normalized {{policy}}"))


def test_a_detail_aws_sent_names_each_value_from_the_document_as_a_placeholder():
    assert built()["details"] == [{
        "status": 400,
        "code": "MalformedPolicy",
        "message": "Action does not apply to any resource(s) in statement",
        "detail": 'Action "{action}" in Statement "{sid}"',
    }]


def test_a_detail_naming_values_it_does_not_hold_stops_the_build():
    with pytest.raises(ValueError, match="its detail holds"):
        built(record=RECORD.replace("where action and sid", "where action and principal"))


def test_a_detail_given_in_other_words_stops_the_build():
    with pytest.raises(ValueError, match="in words this does not read"):
        built(record=RECORD.replace("come from the submitted document", "are taken from the document"))


def test_a_record_giving_no_detail_stops_the_build():
    with pytest.raises(ValueError, match="gives no detail AWS sent"):
        built(record="## Description\nNothing.\n")


def test_the_vendored_file_holds_the_refusal_and_the_limits_the_java_reads():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    refusals = {entry["operation"]: entry for entry in vendored["refusals"]}
    assert refusals["PutBucketPolicy"]["limit"] == 20480
    assert {entry["kind"] for entry in vendored["limits"]} >= {"bucket", "access point"}
    assert {entry["message"] for entry in vendored["details"]} == {
        "Action does not apply to any resource(s) in statement"}
