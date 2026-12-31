#!/usr/bin/env python3
"""Tests for fetch_ec2_attribute_key.py, on a page in the EC2 user guide's markup."""
from __future__ import annotations

import pytest

import fetch_ec2_attribute_key as f

DEFINITION = ("<p>The <code>ec2:Attribute</code> condition key can be used for conditions that filter access by an "
              "attribute of a resource.</p>")
SUPPORTS = ("<p>This condition key supports only properties that are of a primitive data type (such as strings or "
            "integers), or complex <code>AttributeValue</code> objects that contain only a <code>Value</code> property "
            "(such as the <code>Description</code> or <code>ImdsSupport</code> objects of the <a>ModifyImageAttribute"
            "</a> API action). The condition key can't be used with complex objects that contain multiple properties, "
            "such as the <code>LaunchPermission</code> object of <a>ModifyImageAttribute</a>.</p>")
NAMED = ("<p>For example, the following policy uses the <code>ec2:Attribute/Description</code> condition key to "
         "filter access by the complex <code>Description</code> object of the <b>ModifyImageAttribute</b> API action. "
         "The condition key allows only requests that modify an image's description to either "
         "<code>Production</code> or <code>Development</code>.</p>")
PRIMITIVE = ("<p>The following example policy uses the <code>ec2:Attribute</code> condition key to filter access by "
             "the primitive <code>Attribute</code> property of the <b>ModifyImageAttribute</b> API action. The "
             "condition key denies all requests that attempt to modify an image's description.</p>")
NEXT = '<h3 id="imageId-key">ec2:ResourceID condition keys</h3><p>The ec2:Attribute key is no subject here.</p>'


def policy(key: str, effect: str, values: str) -> str:
    """A code block of a policy comparing `key` to `values` on ModifyImageAttribute, in the guide's markup."""
    return ('<pre class="programlisting"><div class="code-btn-container"><div class="btn-copy-code" title="Copy">'
            '</div></div><!--DEBUG: cli (json)--><code class="json "><code class="userinput"><span>{</span>'
            '"Version":"2012-10-17","Statement": [<span>{</span>"Effect": "' + effect + '",'
            '"Action": "ec2:ModifyImageAttribute",'
            '"Resource": "arn:aws:ec2:<code class="replaceable">us-east-1</code>::image/ami-*",'
            '"Condition": <span>{</span>"StringEquals": <span>{</span>"' + key + '": ' + values
            + '}}}]}</code></code></pre>')


NAMED_POLICY = policy("ec2:Attribute/Description", "Allow", '["Production", "Development"]')
PRIMITIVE_POLICY = policy("ec2:Attribute", "Deny", '"Description"')
SECTION = (DEFINITION, SUPPORTS, NAMED, NAMED_POLICY, PRIMITIVE, PRIMITIVE_POLICY)


def page(*parts: str) -> str:
    body = "".join(parts or SECTION)
    return f'<div id="main-col-body"><h3 id="attribute-key">ec2:Attribute condition key</h3>{body}{NEXT}</div>'


def test_the_section_gives_what_an_object_holds_its_value_in_and_each_example_property():
    built = f.build(lambda url: page())
    assert built["key"] == "ec2:Attribute"
    assert built["supports"]["object"] == "AttributeValue"
    assert built["supports"]["value"] == "Value"
    assert built["excludes"]["object"] == "LaunchPermission"
    assert [(example["key"], example["property"], example["kind"]) for example in built["examples"]] == [
        ("ec2:Attribute/Description", "Description", "object"), ("ec2:Attribute", "Attribute", "primitive")]
    assert built["supports"]["sentence"].startswith("This condition key supports only properties that are of a primitive")
    # Each example's policy, as the page gives it, its markup gone.
    named, primitive = built["examples"]
    assert named["policy"]["Statement"][0]["Condition"] == {
        "StringEquals": {"ec2:Attribute/Description": ["Production", "Development"]}}
    assert primitive["policy"]["Statement"][0] == {
        "Effect": "Deny", "Action": "ec2:ModifyImageAttribute", "Resource": "arn:aws:ec2:us-east-1::image/ami-*",
        "Condition": {"StringEquals": {"ec2:Attribute": "Description"}}}


@pytest.mark.parametrize("parts", [
    (DEFINITION, SUPPORTS, NAMED, NAMED_POLICY, PRIMITIVE),
    (DEFINITION, SUPPORTS, NAMED, NAMED_POLICY, PRIMITIVE, PRIMITIVE_POLICY, PRIMITIVE_POLICY),
])
def test_an_example_without_its_one_policy_is_refused(parts):
    with pytest.raises(ValueError, match="policies comparing ec2:Attribute,"):
        f.build(lambda url: page(*parts))


def test_a_policy_that_is_no_json_document_is_refused():
    with pytest.raises(ValueError, match="no JSON document"):
        f.build(lambda url: page(*SECTION[:-1], PRIMITIVE_POLICY.replace('"Deny",', '"Deny"')))


def test_a_policys_statements_and_the_strings_each_compares_a_key_to_are_read_from_either_form():
    one = {"Statement": {"Effect": "Deny", "Condition": {"StringEquals": {"ec2:Attribute": "Description"}}}}
    listed = {"Statement": [
        {"Effect": "Allow", "Condition": {"StringEquals": {"ec2:Attribute": ["EnableDnsSupport", 1]},
                                          "Bool": {"aws:SecureTransport": "true"}}},
        "not a statement", {"Effect": "Allow", "Condition": ["not", "a", "map"]}]}
    assert f.statements(one) == [one["Statement"]]
    assert f.compared(f.statements(one)[0]) == {"ec2:Attribute": ["Description"]}
    assert len(f.statements(listed)) == 2
    assert f.compared(f.statements(listed)[0]) == {"ec2:Attribute": ["EnableDnsSupport"],
                                                   "aws:SecureTransport": ["true"]}
    assert f.compared(f.statements(listed)[1]) == {}
    assert f.compared_keys(listed) == {"ec2:Attribute", "aws:SecureTransport"}
    assert f.statements({}) == []


def test_a_curly_apostrophe_reads_as_the_page_spells_it():
    built = f.build(lambda url: page(DEFINITION, SUPPORTS.replace("can't", "can’t"), *SECTION[2:]))
    assert built["excludes"]["sentence"].startswith("The condition key can’t be used")


@pytest.mark.parametrize("missing", [DEFINITION, SUPPORTS, NAMED, PRIMITIVE])
def test_a_page_no_longer_saying_one_of_the_sentences_is_refused(missing):
    parts = [part for part in SECTION if part != missing]
    with pytest.raises(ValueError):
        f.build(lambda url: page(*parts))


def test_an_example_reading_an_object_the_page_does_not_name_is_refused():
    with pytest.raises(ValueError, match="does not name as one taking only"):
        f.build(lambda url: page(DEFINITION, SUPPORTS, NAMED.replace("Description", "Name"), *SECTION[3:]))


def test_a_page_without_the_section_is_refused():
    with pytest.raises(ValueError, match="no section"):
        f.build(lambda url: "<h3 id=\"other\">Other</h3><p>Nothing.</p>")


def test_the_page_read_again_is_not_stale_and_a_changed_one_is():
    page_text = page()
    vendored = f.build(lambda url: page_text)
    assert not f.stale(vendored, page_text)
    assert f.stale(vendored, page(DEFINITION, SUPPORTS.replace("LaunchPermission", "Launch"), *SECTION[2:]))
    assert f.stale(vendored, page(*SECTION[:-1], PRIMITIVE_POLICY.replace('"Description"', '"ImdsSupport"')))
