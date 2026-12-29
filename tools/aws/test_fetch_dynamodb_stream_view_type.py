"""Tests for fetch_dynamodb_stream_view_type.py, on pages in the layout of the AWS documentation."""
import json
import re

import pytest

import fetch_dynamodb_stream_view_type as f
import vendored_sources

PAGES = {
    f.GUIDE: """
<p>Every stream is uniquely identified by an Amazon Resource Name (ARN).</p>
<div class="awsdocs-note-text"><p>It is not possible to edit a <code class="code">StreamViewType</code> once a stream has
                    been setup. If you need to make changes to a stream after it has been setup, you
                    must disable the current stream and create a new one.</p></div>
""",
    f.TEMPLATE_REFERENCE: """
<p>When you remove the <code class="code">StreamSpecification</code> property from the template, DynamoDB disables the
stream. When you modify the <code class="code">StreamViewType</code> property, DynamoDB creates a new stream and retains
the old stream's resource policy. The old stream and its resource policy are deleted after the 24-hour retention
period.</p>
""",
    f.GLOBAL_TABLE_REFERENCE: """
<p>You can only modify this value for a <code class="code">AWS::DynamoDB::GlobalTable</code> resource configured for
multi-Region eventual consistency (MREC, the default) if that resource contains only one entry in
<code class="code">Replicas</code>. You must specify a value for this property for a
<code class="code">AWS::DynamoDB::GlobalTable</code> resource configured for MREC with more than one entry in
<code class="code">Replicas</code>. For Multi-Region Strong Consistency (MRSC), Streams are not required and can be
changed for existing tables.</p>
""",
}


def test_copies_the_rules_as_the_pages_say_them():
    built = f.build(PAGES.__getitem__)
    assert built["edit"] == {"page": f.GUIDE, "sentences": [
        "It is not possible to edit a StreamViewType once a stream has been setup.",
        "If you need to make changes to a stream after it has been setup, you must disable the current stream and "
        "create a new one."]}
    assert built["templateChange"] == {"page": f.TEMPLATE_REFERENCE, "sentences": [
        "When you modify the StreamViewType property, DynamoDB creates a new stream and retains the old stream's "
        "resource policy.",
        "The old stream and its resource policy are deleted after the 24-hour retention period."]}
    assert built["globalTableChange"] == {"page": f.GLOBAL_TABLE_REFERENCE, "sentences": [
        "You can only modify this value for a AWS::DynamoDB::GlobalTable resource configured for multi-Region eventual "
        "consistency (MREC, the default) if that resource contains only one entry in Replicas.",
        "You must specify a value for this property for a AWS::DynamoDB::GlobalTable resource configured for MREC with "
        "more than one entry in Replicas.",
        "For Multi-Region Strong Consistency (MRSC), Streams are not required and can be changed for existing tables."]}


@pytest.mark.parametrize("url", f.SOURCES)
def test_refuses_a_page_that_no_longer_states_its_rule(url):
    pages = {**PAGES, url: "<p>You can edit a StreamViewType at any time.</p>"}
    with pytest.raises(ValueError, match="its wording changed"):
        f.build(pages.__getitem__)


@pytest.mark.parametrize("url", f.SOURCES)
def test_refuses_a_page_that_lost_the_last_sentence_of_its_rule(url):
    shorter = re.sub(r"(?<=\.)\s+[A-Z][^.]*\.</p>", "</p>", PAGES[url])
    assert shorter != PAGES[url]
    with pytest.raises(ValueError, match="without the rest of the rule"):
        f.build({**PAGES, url: shorter}.__getitem__)


def test_the_vendored_file_holds_the_rules():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    assert not vendored_sources.stale(vendored, f.build(PAGES.__getitem__), f.FIELDS)
