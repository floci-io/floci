#!/usr/bin/env python3
"""Tests for guide_corpus.py, on fragments in an AWS user guide's markup."""
from __future__ import annotations

import json

import guide_corpus as g

URL = "https://docs.aws.amazon.com/example/latest/userguide/page.html"
PAGE = ('<h2 id="trust">Trust</h2>'
        '<p>The policy must grant the permissions:</p><div class="itemizedlist"><ul class="itemizedlist">'
        '<li class="listitem"><p><code class="code">sts:AssumeRole</code></p></li>'
        '<li class="listitem"><p><code class="code">sts:TagSession</code></p></li></ul></div>'
        '<p>Use the <code class="code">aws:SourceArn</code> key.</p>'
        '<ul><li>An item with no paragraph</li></ul>'
        '<h2 id="defaults">Defaults</h2>'
        '<p>Default mapping rules in a JSON format:</p>'
        '<pre class="programlisting">"attributeMappings": [{"certificateField": "x509Subject"}]</pre>'
        '<p>A block that is no JSON:</p><pre>// a comment\n"key": "value"</pre>'
        '<table><thead><tr><th>Name</th><th>Value</th></tr></thead>'
        '<tr><td>a</td><td><code>b</code></td></tr></table>')


def test_every_paragraph_and_item_without_one_is_a_statement_with_the_actions_and_keys_it_names():
    said = g.statements(PAGE, URL)

    assert [statement["text"] for statement in said] == [
        "The policy must grant the permissions:", "sts:AssumeRole", "sts:TagSession", "Use the aws:SourceArn key.",
        "An item with no paragraph", "Default mapping rules in a JSON format:", "A block that is no JSON:"]
    assert said[1] == {"page": URL, "section": "trust", "heading": "Trust", "text": "sts:AssumeRole",
                       "actions": ["sts:AssumeRole"]}
    assert said[3]["actions"] == ["aws:SourceArn"]
    assert said[5]["section"] == "defaults"


def test_a_list_led_by_a_paragraph_ending_in_a_colon_is_copied_with_its_lead_and_items():
    assert g.lists(PAGE, URL) == [{"page": URL, "section": "trust", "heading": "Trust",
                                   "lead": "The policy must grant the permissions:",
                                   "items": [{"text": "sts:AssumeRole", "actions": ["sts:AssumeRole"]},
                                             {"text": "sts:TagSession", "actions": ["sts:TagSession"]}]}]


def test_a_code_block_holds_the_json_its_text_or_its_members_are():
    found = g.blocks(PAGE, URL)

    assert found[0]["lead"] == "Default mapping rules in a JSON format:"
    assert found[0]["json"] == {"attributeMappings": [{"certificateField": "x509Subject"}]}
    assert "json" not in found[1]
    assert found[1]["text"] == '// a comment\n"key": "value"'


def test_a_table_is_copied_with_its_header_and_its_rows():
    assert g.tables(PAGE, URL) == [{"page": URL, "section": "defaults", "heading": "Defaults",
                                    "header": ["Name", "Value"], "rows": [["a", "b"]]}]


def test_the_corpus_is_every_kind_of_every_page_in_its_order():
    other = URL.replace("page", "other")
    held = g.corpus({URL: PAGE, other: "<p>Other</p>"})

    assert set(held) == {"statements", "lists", "blocks", "tables"}
    assert held["statements"][-1] == {"page": other, "section": None, "heading": None, "text": "Other",
                                      "actions": []}


def test_a_page_is_read_from_its_main_body_to_its_copyright_footer():
    page = ('<p>View a markdown version of this page</p><div id="main-col-body"><p>Said</p></div>'
            '<awsdocs-copyright></awsdocs-copyright><p>Thanks for letting us know</p>')

    assert [entry["text"] for entry in g.corpus({URL: page})["statements"]] == ["Said"]
    assert g.body("<p>Said</p>") == "<p>Said</p>"


def test_the_guide_is_every_page_its_table_of_contents_lists():
    guide = "https://docs.aws.amazon.com/example/latest/userguide/"
    toc = json.dumps({"contents": [{"title": "Page", "href": "page.html"},
                                   {"title": "Other", "href": "other.html"}]})
    served = {guide + "toc-contents.json": toc, guide + "page.html": PAGE, guide + "other.html": "<p>Other</p>"}

    assert g.fetch_guide(guide, served.__getitem__) == {guide + "page.html": PAGE,
                                                         guide + "other.html": "<p>Other</p>"}
