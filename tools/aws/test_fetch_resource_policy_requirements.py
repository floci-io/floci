#!/usr/bin/env python3
"""Tests for fetch_resource_policy_requirements.py, on pages laid out as the KMS developer guide's are."""

from __future__ import annotations

import json

import pytest

import fetch_resource_policy_requirements as f

PAGE = '''<h1 class="topictitle" id="key-policies">Key policies in AWS KMS</h1>
<p>A key policy is a resource policy for an AWS KMS key.</p>
<p>Unless the key policy explicitly allows it, you cannot use IAM policies to <em>allow</em> access to a KMS key. Without
    permission from the key policy,
    IAM policies that allow permissions have no effect. (You can use an IAM policy to <em>deny</em> a permission.)</p>
<p>Unlike IAM policies, which are global, key policies are Regional.</p>'''

GRANTS_PAGE = '''<h1 class="topictitle" id="grants">Grants in AWS KMS</h1>
<p>Grants are a very flexible and useful access control mechanism. When you create a grant for a KMS key, the grant
    allows the grantee principal to call the specified grant operations on the KMS key provided that all
    conditions specified in the grant are met.</p>
<p>A grant can allow access to a KMS key, but not deny access.</p>'''

RETIRING_PAGE = '''<h1 class="topictitle" id="grant-delete">Retiring and revoking grants</h1>
<p>A grant can be retired by any of the following:</p>
<p>There is a <code class="code">kms:RetireGrant</code> permission that can be used in IAM policies, but it has
    limited utility. Principals specified in the grant can retire a grant without the
    <code class="code">kms:RetireGrant</code> permission. The <code class="code">kms:RetireGrant</code> permission alone
    does not allow principals to retire a grant. The <code class="code">kms:RetireGrant</code> permission is not
    effective in a key policy or resource control policy.</p>'''

FORMATS = {
    "arnFormats": {"kms": {"key": "arn:${Partition}:kms:${Region}:${Account}:key/${KeyId}"}},
    "operations": {"kms:RetireGrant": {"action": "kms:RetireGrant", "types": ["key"]}},
}


def built(page: str = PAGE, formats: dict = FORMATS, grants: str = GRANTS_PAGE, retiring: str = RETIRING_PAGE) -> dict:
    return f.build({f.KEY_POLICIES: page, f.GRANTS: grants, f.RETIRING: retiring}.__getitem__, formats)


def test_the_paragraph_saying_both_sentences_grants_its_type():
    (requirement,) = built()["requirements"]
    assert (requirement["namespace"], requirement["resourceType"], requirement["page"]) == ("kms", "key",
                                                                                           f.KEY_POLICIES)
    assert requirement["paragraph"].startswith("Unless the key policy explicitly allows it, you cannot use IAM "
                                               "policies to allow access to a KMS key. Without permission")
    assert requirement["says"] == list(f.PAGES[f.KEY_POLICIES]["says"])


def test_the_grants_page_lets_the_grants_of_its_type_allow_their_grantees():
    (grants,) = built()["grants"]
    assert (grants["namespace"], grants["resourceType"], grants["page"]) == ("kms", "key", f.GRANTS)
    assert grants["paragraph"].startswith("Grants are a very flexible and useful access control mechanism. When you "
                                          "create a grant for a KMS key, the grant allows the grantee principal")


def test_the_retiring_page_names_the_permission_the_key_policy_does_not_give():
    (permission,) = built()["notEffective"]
    assert (permission["namespace"], permission["resourceType"], permission["action"]) == ("kms", "key",
                                                                                           "kms:RetireGrant")
    assert permission["paragraph"].endswith("The kms:RetireGrant permission is not effective in a key policy or "
                                            "resource control policy.")


def test_a_permission_no_operation_of_the_type_asks_for_is_refused():
    formats = {**FORMATS, "operations": {"kms:RetireGrant": {"action": "kms:RetireGrant", "types": ["alias"]}}}
    with pytest.raises(ValueError, match="which no operation the IAM request resources table has asks"):
        built(formats=formats)


def test_a_page_no_longer_saying_a_sentence_is_refused():
    with pytest.raises(ValueError, match="in 0 paragraphs"):
        built(PAGE.replace("have no effect", "still apply"))
    with pytest.raises(ValueError, match="in 0 paragraphs"):
        built(grants=GRANTS_PAGE.replace("provided that all", "whether or not the"))
    with pytest.raises(ValueError, match="in 0 paragraphs"):
        built(retiring=RETIRING_PAGE.replace("is not\n    effective", "is effective"))


def test_a_page_saying_it_twice_is_refused():
    paragraph = PAGE.split("\n", 2)[2].rsplit("\n", 1)[0]
    with pytest.raises(ValueError, match="in 2 paragraphs"):
        built(PAGE + "\n" + paragraph)


def test_a_type_the_service_reference_gives_no_arn_format_is_refused():
    with pytest.raises(ValueError, match="gives no ARN format"):
        built(formats={"arnFormats": {"kms": {"alias": "arn:${Partition}:kms:${Region}:${Account}:alias/${Alias}"}}})


def test_the_vendored_file_grants_what_the_fetcher_does():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    for section in f.FIELDS:
        assert [(entry["namespace"], entry["resourceType"], entry["page"]) for entry in vendored[section]] == [
            (grant["namespace"], grant["resourceType"], url) for url, grant in f.PAGES.items()
            if grant["section"] == section], section
    assert [entry["action"] for entry in vendored[f.NOT_EFFECTIVE]] == ["kms:RetireGrant"]
