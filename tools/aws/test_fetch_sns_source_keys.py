"""Tests for fetch_sns_source_keys.py, offline, on pages in the guide's layout."""
from __future__ import annotations

import json

import pytest

import fetch_sns_source_keys as f

USE_CASES = f.KEYS_PAGE
OTHER = f.GUIDE + "other.html"
TOC = json.dumps({"contents": [{"title": "Access", "href": "sns-access-policy-use-cases.html", "contents": [
    {"title": "Other", "href": "other.html"},
    {"title": "Use cases again", "href": "sns-access-policy-use-cases.html"}]}]})
HOLDS = ('<p>The <code class="code">aws:SourceAccount</code> and\n          <code class="code">aws:SourceOwner</code> '
         'condition keys are each set by some\n        AWS services when they publish to an Amazon SNS topic. When '
         'supported, the value will be the\n        12-digit AWS account ID on whose behalf the service is publishing '
         'data. Some services\n        support one, and some support the other.</p>')
SES = {"Sid": "__default_statement_ID", "Effect": "Allow", "Principal": {"Service": "ses.amazonaws.com"},
       "Action": "sns:Publish", "Resource": "arn:aws:sns:us-east-2:444455556666:MyTopic",
       "Condition": {"StringEquals": {"aws:SourceOwner": "111122223333"}}}
ANYONE = {"Effect": "Allow", "Principal": {"AWS": "*"}, "Action": "sns:Publish",
          "Condition": {"StringEquals": {"AWS:SourceOwner": "111122223333"}}}
UNCONDITIONED = {"Effect": "Allow", "Principal": {"Service": "events.amazonaws.com"}, "Action": "sns:Publish"}
DENIED = {"Effect": "Deny", "Principal": {"Service": "s3.amazonaws.com"}, "Action": "sns:Publish",
          "Condition": {"StringNotEquals": {"aws:SourceAccount": "111122223333"}}}
# A policy element the guide prints on its own, without the document around it.
BARE = {"Effect": "Allow", "Principal": {"Service": "service.amazonaws.com"}, "Action": ["kms:Decrypt"],
        "Condition": {"StringEquals": {"aws:SourceAccount": "customer-account-id"}}}


def block(document: dict) -> str:
    """A policy as the guide prints one, its braces wrapped in spans."""
    text = json.dumps(document, indent=2).replace("{", "<span>{</span>").replace('"', "&quot;")
    return f'<pre class="programlisting" data-example-id="x"><code class="json ">{text}</code></pre>'


USE_CASES_PAGE = ("<html><body>" + HOLDS + block({"Version": "2012-10-17", "Statement": [SES, ANYONE]})
                  + '<pre class="programlisting"><code>aws sns publish</code></pre></body></html>')
OTHER_PAGE = "<html><body>" + block({"Statement": UNCONDITIONED}) + block({"Statement": [DENIED]}) + block(BARE) + (
    "</body></html>")


def fetcher(pages: dict[str, str]):
    return lambda url: pages[url]


def test_the_paragraph_and_each_statement_granting_a_service_under_its_keys_are_copied():
    built = f.build(fetcher({f.TOC_PAGE: TOC, USE_CASES: USE_CASES_PAGE, OTHER: OTHER_PAGE}))
    assert built["keys"] == {
        "page": USE_CASES,
        "sentence": "The aws:SourceAccount and aws:SourceOwner condition keys are each set by some AWS services when "
                    "they publish to an Amazon SNS topic. When supported, the value will be the 12-digit AWS account "
                    "ID on whose behalf the service is publishing data. Some services support one, and some support "
                    "the other.",
        "keys": ["aws:SourceAccount", "aws:SourceOwner"]}
    assert built["statements"] == [{"page": USE_CASES, "statement": SES}, {"page": OTHER, "statement": BARE}]
    assert built["_source"]["pages"] == [f.KEYS_PAGE, f.TOC_PAGE]


def test_a_statement_denying_a_service_under_a_key_grants_it_nothing():
    assert f.page_statements(OTHER, block({"Statement": [DENIED]}), ["aws:SourceAccount"]) == []
    allowed = dict(DENIED, Effect="Allow")
    assert f.page_statements(OTHER, block({"Statement": [allowed]}), ["aws:SourceAccount"]) == [
        {"page": OTHER, "statement": allowed}]


def test_every_page_the_table_of_contents_lists_is_read_once():
    assert f.guide_pages(TOC) == [USE_CASES, OTHER]


def test_a_condition_is_read_by_any_operator_and_letter_case():
    statement = {"Condition": {"ArnLike": {"aws:SourceArn": "x"}, "StringLike": {"AWS:SOURCEOWNER": "1"}}}
    assert f.conditioned_on(statement, ["aws:SourceAccount", "aws:SourceOwner"]) == ["aws:SourceOwner"]
    assert f.conditioned_on({"Condition": "none"}, ["aws:SourceOwner"]) == []


@pytest.mark.parametrize("page, message", [
    (USE_CASES_PAGE.replace("on whose behalf", "for whom"), "was reworded"),
    (USE_CASES_PAGE.replace('<code class="code">aws:SourceOwner</code>', "aws:SourceOwner"), "not the keys"),
])
def test_a_page_no_longer_saying_what_the_keys_hold_is_refused(page, message):
    with pytest.raises(ValueError, match=message):
        f.build(fetcher({f.TOC_PAGE: TOC, USE_CASES: page, OTHER: OTHER_PAGE}))


def test_a_guide_granting_no_service_under_the_keys_is_refused():
    bare = "<html><body>" + HOLDS + block({"Statement": [ANYONE]}) + "</body></html>"
    denying = "<html><body>" + block({"Statement": [UNCONDITIONED, DENIED]}) + "</body></html>"
    with pytest.raises(ValueError, match="grants a service under aws:SourceAccount, aws:SourceOwner"):
        f.build(fetcher({f.TOC_PAGE: TOC, USE_CASES: bare, OTHER: denying}))
    with pytest.raises(ValueError, match="lists no page"):
        f.build(fetcher({f.TOC_PAGE: json.dumps({"contents": []}), USE_CASES: USE_CASES_PAGE}))
