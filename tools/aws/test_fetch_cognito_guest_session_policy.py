#!/usr/bin/env python3
"""Tests for fetch_cognito_guest_session_policy.py, on a page in the Amazon Cognito developer guide's markup."""
from __future__ import annotations

import json

import pytest

import fetch_cognito_guest_session_policy as f

POLICY = {"Version": "2012-10-17", "Statement": [
    {"Effect": "Allow", "Action": ["s3:*", "sagemaker:InvokeEndpoint", "sdb:*"], "Resource": ["*"]}]}
LEFT_OUT = '"sumerian:View*",\n    "sdb:*"'
NAMED = ("This policy limits the scope of unauthenticated users\u2019 permissions with the policy "
         "<code>GuestPolicy</code>.")


def page(policy=POLICY, inline: str = f.INLINE, left_out: str = LEFT_OUT, named: str = NAMED) -> str:
    return (f"<p>The inline session policy for guest users</p><p>{inline} For an overview, see the list.</p>"
            f"<pre><code>{json.dumps(policy, indent=4)}</code></pre>"
            f"<p>{f.EXCEPT}</p><pre><code>{left_out}</code></pre><p>{f.MANAGED} {named}</p>")


def test_the_policy_what_other_regions_leave_out_and_the_managed_policy_are_copied():
    assert f.session_policies(page()) == {"inlinePolicy": POLICY, "exceptInOtherRegions": ["sumerian:View*", "sdb:*"],
                                          "managedPolicy": "GuestPolicy"}


@pytest.mark.parametrize("arguments, problem", [
    ({"inline": "Amazon Cognito adds a policy."}, "wording changed"),
    ({"policy": {"Version": "2012-10-17", "Statement": []}}, "not one statement"),
    ({"policy": {"Statement": [{"Effect": "Deny", "Action": ["s3:*"], "Resource": ["*"]}]}}, "not one statement"),
    ({"left_out": "sdb"}, "gives no JSON"),
    ({"left_out": '"sdb"'}, "not each an action"),
    ({"named": "It limits guests."}, "no longer names the managed policy"),
])
def test_a_reworded_page_is_refused(arguments, problem):
    with pytest.raises(ValueError, match=problem):
        f.build(page(**arguments))


def test_stale_compares_everything_but_the_date():
    built = f.build(page())
    assert not f.stale(dict(built, _source={"retrieved": "2000-01-01"}), page())
    assert f.stale(built, page(left_out='"sdb:*"'))


def test_the_vendored_file_is_what_its_fetcher_writes():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    assert vendored["_source"]["fetcher"] == "tools/aws/fetch_cognito_guest_session_policy.py"
    assert vendored["managedPolicy"] == "AmazonCognitoUnAuthedIdentitiesSessionPolicy"
