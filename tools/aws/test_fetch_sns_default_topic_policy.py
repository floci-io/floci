"""Tests for fetch_sns_default_topic_policy.py, offline, on pages in the guides' layout."""
from __future__ import annotations

import json

import pytest

import fetch_sns_default_topic_policy as f

SNS, EVENTS, CONSOLE = f.GUIDES
EXAMPLE = SNS + "example_sns_GetTopicAttributes_section.html"
TROUBLESHOOTING = EVENTS + "eb-troubleshooting.html"
TOPIC = "arn:aws:sns:us-west-2:123456789012:my-topic"
STATEMENT = {"Sid": "__default_statement_ID", "Effect": "Allow", "Principal": {"AWS": "*"},
             "Action": ["SNS:Subscribe", "SNS:Publish"], "Resource": TOPIC,
             "Condition": {"StringEquals": {"AWS:SourceOwner": "0123456789012"}}}
POLICY = {"Version": "2008-10-17", "Id": "__default_policy_ID", "Statement": [STATEMENT]}
ATTRIBUTES = {"Owner": "123456789012", "Policy": json.dumps(POLICY), "TopicArn": TOPIC}


def toc(*pages: str) -> str:
    return json.dumps({"contents": [{"title": page, "href": page} for page in pages]})


def block(text: str, attributes: str = "") -> str:
    return (f'<pre class="programlisting"{attributes}><code class="nohighlight">'
            + text.replace("&", "&amp;").replace('"', "&quot;").replace("<", "&lt;") + "</code></pre>")


EXAMPLE_PAGE = ("<html><body>" + block('aws sns get-topic-attributes \\\n    --topic-arn "' + TOPIC + '"',
                                       ' data-example-id="8ed2"')
                + "<p>Output:</p>" + block(json.dumps({"Attributes": ATTRIBUTES}, indent=4)) + "</body></html>")
PRINTED = {**STATEMENT, "Resource": "arn:aws:sns:us-east-1:123456789012:MyTopic",
           "Condition": {"StringEquals": {"AWS:SourceOwner": "123456789012"}}}
TROUBLESHOOTING_PAGE = ("<html><body>" + block("aws sns get-topic-attributes --topic-arn x")
                        + block(json.dumps({"Version": "2012-10-17", "Statement": [
                            PRINTED, {"Sid": "Allow_Publish_Events", "Effect": "Allow"}]}), ' data-example-id="cae1"')
                        + "</body></html>")
PAGES = {SNS + "toc-contents.json": toc("example_sns_GetTopicAttributes_section.html"), EXAMPLE: EXAMPLE_PAGE,
         EVENTS + "toc-contents.json": toc("eb-troubleshooting.html"), TROUBLESHOOTING: TROUBLESHOOTING_PAGE,
         CONSOLE + "toc-contents.json": toc("other.html"), CONSOLE + "other.html": "<html></html>"}


def fetcher(pages: dict[str, str]):
    return lambda url: pages[url]


def test_each_output_and_each_other_default_statement_is_copied():
    # A block carrying attributes after its class is read too, as the guides print their examples.
    built = f.build(fetcher(PAGES))
    assert built["outputs"] == [{"page": EXAMPLE, "command": 'aws sns get-topic-attributes \\\n    --topic-arn "'
                                 + TOPIC + '"', "attributes": {**ATTRIBUTES, "Policy": POLICY}}]
    assert built["statements"] == [{"page": TROUBLESHOOTING, "statement": PRINTED}]
    assert built["_source"]["pages"] == f.TOC_PAGES


def test_a_default_statement_is_found_in_a_policy_printed_as_a_string():
    assert f.default_statements({"Attributes": {"Policy": json.dumps(POLICY)}}) == [STATEMENT]
    assert f.default_statements([{"Sid": "other"}, "not json", None]) == []


def test_a_block_that_prints_no_policy_is_no_output():
    assert f.printed_attributes(json.dumps({"Attributes": {"Owner": "123456789012"}})) is None
    assert f.printed_attributes(json.dumps({"Attributes": {"Policy": "not json"}})) is None
    assert f.printed_attributes("aws sns get-topic-attributes") is None


def test_guides_printing_no_output_or_no_other_statement_are_refused():
    with pytest.raises(ValueError, match="prints the attributes"):
        f.build(fetcher({**PAGES, EXAMPLE: "<html></html>"}))
    with pytest.raises(ValueError, match="outside such an output"):
        f.build(fetcher({**PAGES, TROUBLESHOOTING: "<html></html>"}))
