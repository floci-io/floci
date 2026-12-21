#!/usr/bin/env python3
"""Tests for fetch_dms_tag_keys.py, on pages in the AWS DMS User Guide's markup."""
from __future__ import annotations

import json

import pytest

import fetch_dms_tag_keys as f

PREFIXED = 'The tag keys are prefixed with "dms", the resource type, and the "tag" prefix.'
FORMAT = "dms:<span>{</span>resource type}-tag/<span>{</span>tag key}=<span>{</span>tag value}"
MATCHES = "The following conditional statement matches a resource with the given tag."
REQUEST = 'In this case, the tag prefix is "req".'


def page(prefixed: str = PREFIXED, listing: str = FORMAT, matches: str = MATCHES, request: str = REQUEST,
         section: str = "CHAP_Security.FineGrainedAccess.Tags") -> str:
    return (f'<h2 id="CHAP_Security.FineGrainedAccess.Names">Using resource names to control access</h2>'
            f'<p>{PREFIXED.replace("tag keys", "names")}</p>'
            f'<h2 id="{section}">Using tags to control access</h2>'
            f'<p>You can also define your own tags. These tags are matched by using IAM "Conditional" statements in\n'
            f'   policies, and are referenced using a specific conditional tag. {prefixed} The following shows the tag\n'
            f'   format.</p>'
            f'<pre class="programlisting"><div class="code-btn-container"><div class="btn-copy-code" title="Copy">'
            f'</div></div><code class="">{listing}</code></pre>'
            f'<p>For example, suppose that you want to define a policy that only allows an API call to succeed for a\n'
            f'   replication instance that contains the tag "stage=production". {matches}</p>'
            f'<p>In addition to tags already assigned to AWS DMS resources, policies can also be written to limit the\n'
            f'   tag keys and values that can be applied to a given resource. {request} </p>'
            f'<h2 id="CHAP_Security.FineGrainedAccess.Encryption">Encryption</h2>'
            f'<pre><code>dms:{{resource type}}-label/{{tag key}}={{tag value}}</code></pre>')


def test_the_format_and_its_sentences_are_copied_as_the_page_gives_them():
    built = f.build(page())
    assert {key: value for key, value in built.items() if key != "_source"} == {
        "namespace": "dms", "sentence": PREFIXED, "format": "dms:{resource type}-tag/{tag key}={tag value}",
        "prefix": "dms:", "suffix": "-tag/", "matches": MATCHES,
        "request": {"type": "req", "sentences": [
            "In addition to tags already assigned to AWS DMS resources, policies can also be written to limit the tag "
            "keys and values that can be applied to a given resource.", REQUEST]}}


@pytest.mark.parametrize("arguments, problem", [
    ({"section": "CHAP_Security.FineGrainedAccess.Tagging"}, "has no section"),
    ({"prefixed": PREFIXED.replace("the resource type", "the type")}, "what a key for a resource's tag is prefixed"),
    ({"prefixed": PREFIXED + " " + PREFIXED}, "what a key for a resource's tag is prefixed"),
    ({"listing": FORMAT.replace("resource type", "type")}, "the format of a key for a resource's tag"),
    ({"listing": FORMAT.replace("dms:", "rds:")}, "lists the format rds:"),
    ({"listing": FORMAT.replace("-tag/", "-label/")}, "lists the format dms:{resource type}-label/"),
    ({"matches": MATCHES.replace("matches", "may match")}, "what a key for a resource's tag matches"),
    ({"request": REQUEST.replace("prefix is", "prefix could be")}, "the prefix of a key for the tags of a request"),
])
def test_a_reworded_page_is_refused(arguments, problem):
    with pytest.raises(ValueError, match=problem.replace("{", r"\{")):
        f.build(page(**arguments))


def test_stale_compares_everything_but_the_date():
    built = f.build(page())
    assert not f.stale(dict(built, _source={"retrieved": "2000-01-01"}), page())
    assert f.stale(dict(built, request={"type": "rq", "sentences": built["request"]["sentences"]}), page())


def test_the_vendored_file_is_what_its_fetcher_writes():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    assert (vendored["namespace"], vendored["prefix"], vendored["suffix"], vendored["request"]["type"]) == (
        "dms", "dms:", "-tag/", "req")
    assert vendored["format"] == "dms:{resource type}-tag/{tag key}={tag value}"
    assert vendored["_source"]["fetcher"] == "tools/aws/fetch_dms_tag_keys.py"
