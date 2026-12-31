#!/usr/bin/env python3
"""Tests for fetch_verifiedpermissions_alias_permissions.py, on pages in the Verified Permissions User Guide's
markup."""
from __future__ import annotations

import json

import pytest

import fetch_verifiedpermissions_alias_permissions as f

USE = ('You can use a policy store alias to reference a policy store in any operation that accepts a <code '
       'class="code">policyStoreId</code> field as input.')
AUTHORIZES = ('When you do, Amazon Verified Permissions authorizes <code class="code">'
              'verifiedpermissions:GetPolicyStoreAlias</code> against the policy store alias and the requested\n'
              '            operation against the associated policy store.')


def page(use: str = USE, authorizes: str = AUTHORIZES, section: str = "alias-access-limiting") -> str:
    return (f'<div id="main-col-body"><h1 id="policy-store-aliases-control-access">Controlling access to policy store '
            f'aliases</h1><h2 id="alias-access-delete">verifiedpermissions:DeletePolicyStoreAlias</h2><p>{USE}</p>'
            f'<h2 id="{section}">Limiting Policy store alias Permissions</h2><p>{use}\n          {authorizes}</p>'
            f'<p>For example, if the <code class="code">IsAuthorized</code> operation is performed using a policy '
            f'store alias, the principal needs both:</p></div>')


def test_the_sentences_are_copied_as_they_stand_with_what_they_name():
    assert f.build(page())["aliases"] == [{
        "member": "policyStoreId",
        "alias": "policy store alias",
        "resource": "policy store",
        "action": "verifiedpermissions:GetPolicyStoreAlias",
        "sentences": [
            "You can use a policy store alias to reference a policy store in any operation that accepts a "
            "policyStoreId field as input.",
            "When you do, Amazon Verified Permissions authorizes verifiedpermissions:GetPolicyStoreAlias against the "
            "policy store alias and the requested operation against the associated policy store."]}]


@pytest.mark.parametrize("kwargs, problem", [
    ({"section": "alias-access-other"}, "has no section alias-access-limiting"),
    ({"use": USE.replace("You can use", "You may use")}, "not once each"),
    ({"authorizes": AUTHORIZES.replace("authorizes", "checks")}, "not once each"),
    ({"authorizes": AUTHORIZES + " " + AUTHORIZES}, "not once each"),
    ({"authorizes": AUTHORIZES.replace("against the policy store alias", "against the policy alias")},
     "names the policy store alias of a policy store and then authorizes the policy alias"),
])
def test_a_reworded_page_is_refused(kwargs, problem):
    with pytest.raises(ValueError, match=problem):
        f.build(page(**kwargs))


def test_stale_compares_everything_but_the_date():
    built = f.build(page())
    assert not f.stale(dict(built, _source={"retrieved": "2000-01-01"}), page())
    assert f.stale(built, page(authorizes=AUTHORIZES.replace("GetPolicyStoreAlias", "DescribePolicyStoreAlias")))


def test_the_vendored_file_is_what_its_fetcher_writes():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    assert [(row["member"], row["action"]) for row in vendored["aliases"]] == [
        ("policyStoreId", "verifiedpermissions:GetPolicyStoreAlias")]
    assert vendored["_source"]["fetcher"] == "tools/aws/fetch_verifiedpermissions_alias_permissions.py"
