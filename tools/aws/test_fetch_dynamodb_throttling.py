"""Tests for fetch_dynamodb_throttling.py, on pages rebuilt from the vendored file in the layout of the AWS pages."""
import html
import json

import pytest

import fetch_dynamodb_throttling as f
import vendored_sources

VENDORED = json.loads(f.OUTPUT.read_text(encoding="utf-8"))


def page(url, drop_last_of=None):
    paragraphs = []
    for name in f.FIELDS:
        if VENDORED[name]["page"] == url:
            sentences = VENDORED[name]["sentences"][:-1] if name == drop_last_of else VENDORED[name]["sentences"]
            paragraphs.append("<p>" + html.escape("\n      ".join(sentences)) + "</p>")
    return "<p>An unrelated paragraph.</p>\n" + "\n".join(paragraphs)


def test_the_vendored_file_holds_the_rules():
    assert not vendored_sources.stale(VENDORED, f.build(page), f.FIELDS)


def test_reads_a_rule_out_of_markup_and_from_the_middle_of_a_paragraph():
    source = """<p>These are "hot partitions." DynamoDB's partition-level throttling operates <i>independently</i> for
        reads and writes. This is the next sentence.</p>"""
    assert vendored_sources.sentences_from(source, f.KEY_RANGE, *f.RULES["readsAndWritesApart"][1:]) == {"page": f.KEY_RANGE, "sentences": [
        "DynamoDB's partition-level throttling operates independently for reads and writes."]}


@pytest.mark.parametrize("url", f.SOURCES)
def test_refuses_a_page_that_no_longer_states_its_rule(url):
    with pytest.raises(ValueError, match="its wording changed"):
        f.build(lambda asked: "<p>DynamoDB never throttles.</p>" if asked == url else page(asked))


@pytest.mark.parametrize("name", [name for name, (_, _, count) in f.RULES.items() if count > 1])
def test_refuses_a_page_that_lost_the_last_sentence_of_its_rule(name):
    with pytest.raises(ValueError, match="without the rest of the rule"):
        f.build(lambda asked: page(asked, drop_last_of=name))
