#!/usr/bin/env python3
"""Tests for fetch_ec2_equated_condition_keys.py, on pages in the EC2 user guide's markup."""
from __future__ import annotations

import json

import pytest

import fetch_ec2_equated_condition_keys as f

POLICIES = ("<h2>Condition keys</h2>"
            "<p>All Amazon EC2 actions support the <code class=\"code\">aws:RequestedRegion</code> and\n\t\t\t\t\t"
            "<code class=\"code\">ec2:Region</code> condition keys. For more information, see "
            "<a href=\"./ExamplePolicies_EC2.html#iam-example-region\">Example: Restrict access to a specific "
            "Region</a>.</p>")
EXAMPLES = ("<h2 id=\"iam-example-region\">Restrict access to a specific Region</h2>"
            "<p>The following policy denies users permission to use all Amazon EC2 API actions unless the\n      "
            "Region is Europe (Frankfurt). It uses the global condition key\n        "
            "<code class=\"code\">aws:RequestedRegion"
            "</code>, which is supported by all Amazon EC2 API actions.</p>"
            "<pre class=\"programlisting\"><code>{}</code></pre>"
            "<p>Alternatively, you can use the condition key <code class=\"code\">ec2:Region</code>, which is specific "
            "to\n            Amazon EC2 and is supported by all Amazon EC2 API actions.</p>")


POLICIES_PAGE = f.GUIDE + "iam-policies-for-amazon-ec2.html"
EXAMPLES_PAGE = f.GUIDE + "ExamplePolicies_EC2.html"
# A page equating no key, which the guide's table of contents lists too.
CONCEPTS = "<p>Amazon EC2 provides on-demand, scalable computing capacity in the Amazon Web Services (AWS) Cloud.</p>"
TOC = json.dumps({"contents": [{"title": "What is Amazon EC2?", "href": "concepts.html"}, {
    "title": "Identity and access management", "href": "security-iam.html", "contents": [
        {"title": "IAM policies", "href": "iam-policies-for-amazon-ec2.html"},
        {"title": "Example policies", "href": "ExamplePolicies_EC2.html"}]}]})


def pages(policies: str = POLICIES, examples: str = EXAMPLES, toc: str = TOC) -> dict[str, str]:
    return {f.TOC_PAGE: toc, f.GUIDE + "concepts.html": CONCEPTS, f.GUIDE + "security-iam.html": CONCEPTS,
            POLICIES_PAGE: policies, EXAMPLES_PAGE: examples}


def test_a_key_named_beside_a_global_key_every_action_supports_is_vendored_with_each_sentence():
    assert f.build(pages().__getitem__)["keys"] == [{
        "key": "ec2:Region", "equals": "aws:RequestedRegion", "sentences": [
            {"page": POLICIES_PAGE,
             "sentence": "All Amazon EC2 actions support the aws:RequestedRegion and ec2:Region condition keys."},
            {"page": EXAMPLES_PAGE,
             "sentence": "Alternatively, you can use the condition key ec2:Region, which is specific to Amazon EC2 and "
                         "is supported by all Amazon EC2 API actions.",
             "after": "It uses the global condition key aws:RequestedRegion, which is supported by all Amazon EC2 API "
                      "actions."}]}]


@pytest.mark.parametrize("sentence, pair", [
    ("All Amazon EC2 actions support the aws:RequestedRegion and ec2:Region condition keys.",
     ("ec2:Region", "aws:RequestedRegion")),
    # Either order names the EC2 key and the global key alike.
    ("All Amazon EC2 API actions support the ec2:Region and the aws:RequestedRegion condition keys.",
     ("ec2:Region", "aws:RequestedRegion")),
    # Two global keys, or two keys of a service, equate no service key with a global one.
    ("All Amazon EC2 actions support the aws:RequestedRegion and aws:SourceIp condition keys.", None),
    ("All Amazon EC2 actions support the ec2:Region and ec2:ResourceTag condition keys.", None),
    ("Some Amazon EC2 actions support the aws:RequestedRegion and ec2:Region condition keys.", None),
])
def test_only_a_service_key_and_a_global_key_every_action_supports_are_equated(sentence, pair):
    assert f.both(sentence) == pair


def test_a_key_to_use_instead_is_equated_with_the_global_key_the_sentence_before_it_names():
    assert f.instead("Alternatively, you can use the condition key ec2:Region.",
                     "It uses the global condition key aws:RequestedRegion.") == ("ec2:Region", "aws:RequestedRegion")
    assert f.instead("Use the condition key ec2:Region.", "It uses the global condition key aws:RequestedRegion.") \
        is None


@pytest.mark.parametrize("before", [None, "The following policy denies all EC2 actions.",
                                    "It uses the global condition key ec2:Tenancy."])
def test_a_key_to_use_instead_of_no_global_key_named_is_refused_as_changed(before):
    with pytest.raises(ValueError, match="wording changed"):
        f.instead("Alternatively, you can use the condition key ec2:Region.", before)


def test_a_guide_none_of_whose_pages_equates_a_key_is_refused_as_changed():
    plain = "<p>Use the aws:RequestedRegion condition key in your IAM policy.</p>"
    with pytest.raises(ValueError, match="wording changed"):
        f.build(pages(policies=plain, examples=plain).__getitem__)
    with pytest.raises(ValueError, match="lists no page"):
        f.build(pages(toc=json.dumps({"contents": []})).__getitem__)


def test_every_page_the_table_of_contents_lists_is_read_once():
    asked = []
    read = pages()

    def fetch(url):
        asked.append(url)
        return read[url]

    [fetched] = f.fetch_all(fetch)
    assert asked == [f.TOC_PAGE, f.GUIDE + "concepts.html", f.GUIDE + "security-iam.html", POLICIES_PAGE,
                     EXAMPLES_PAGE]
    assert fetched == read


def test_the_file_is_stale_when_a_page_says_something_else():
    vendored = f.build(pages().__getitem__)
    assert not f.stale(vendored, pages())
    assert f.stale(vendored, pages(policies=POLICIES.replace("ec2:Region", "ec2:RegionName")))
    # A page the table of contents adds that equates another key makes it stale too.
    added = json.loads(TOC)
    added["contents"].append({"title": "Placement", "href": "placement.html"})
    moved = pages(toc=json.dumps(added))
    moved[f.GUIDE + "placement.html"] = ("<p>All Amazon EC2 actions support the aws:SourceVpc and ec2:Vpc condition "
                                         "keys.</p>")
    assert f.stale(vendored, moved)


def test_the_vendored_file_equates_the_region_keys_on_the_pages_of_the_guide_saying_so():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    assert [(entry["key"], entry["equals"]) for entry in vendored["keys"]] == [("ec2:Region", "aws:RequestedRegion")]
    assert [sentence["page"] for sentence in vendored["keys"][0]["sentences"]] == [POLICIES_PAGE, EXAMPLES_PAGE]
    assert vendored["_source"]["pages"] == [f.TOC_PAGE]
