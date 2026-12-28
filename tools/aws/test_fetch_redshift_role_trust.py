#!/usr/bin/env python3
"""Tests for fetch_redshift_role_trust.py, on pages in the layout of the Amazon Redshift Management Guide's."""

from __future__ import annotations

import json

import pytest

import fetch_redshift_role_trust as f


def value(name: str) -> str:
    return f'<code class="replaceable">{name}</code>'


def policy(principal, **condition) -> str:
    statement = {"Effect": "Allow", "Principal": {"Service": principal}, "Action": "sts:AssumeRole"}
    if condition:
        statement["Condition"] = condition
    return f"<pre>{json.dumps({'Statement': [statement]})}</pre>"


USER = f"arn:aws:redshift:{value('region')}:{value('account-id')}:dbuser:"
USERS = f"""
<p>Identify the ARN. The ARN for a database user is in the
   format: <code class="code">{USER}{value('cluster-name')}/{value('user-name')}</code>.</p>
<p>For Amazon Redshift Serverless use the following ARN format.
   <code class="code">{USER}serverless-{value('account-id')}-{value('workgroup-id')}/{value('user-name')}</code></p>
""" + policy("redshift.amazonaws.com") + policy("redshift.amazonaws.com", StringEquals={
    "sts:ExternalId": ["arn:aws:redshift:us-west-2:123456789012:dbuser:my-cluster/user1"]})
REGIONS = f"""
<p>Each region in the <code class="code">Service</code> list must be in the following format:
   <code class="code">redshift.{value('region')}.amazonaws.com</code>.</p>
""" + policy(["redshift.us-east-1.amazonaws.com"])
CONFUSED_DEPUTY = policy("redshift.amazonaws.com", ArnLike={
    "aws:SourceArn": "arn:aws:redshift:us-east-1:123456789012:cluster:my-cluster"}) + policy(
    "redshift-serverless.amazonaws.com", ArnLike={
        "aws:SourceArn": "arn:aws:redshift-serverless:us-east-1:123456789012:workgroup/my-workgroup"})
SERVERLESS = """<p>make sure that it contains <code class="code">redshift-serverless.amazonaws.com</code> and
    <code class="code">redshift.amazonaws.com</code> as principal service names.</p>"""


def guide(**changed):
    pages = {f.USERS: changed.get("users", USERS), f.REGIONS: changed.get("regions", REGIONS),
             f.CONFUSED_DEPUTY: changed.get("deputy", CONFUSED_DEPUTY),
             f.SERVERLESS: changed.get("serverless", SERVERLESS)}
    return pages.__getitem__


def test_reads_the_formats_and_the_principals():
    built = f.build(guide())

    assert built["action"] == "sts:AssumeRole"
    assert built["externalIdMember"] == "ExternalId"
    assert built["regionalPrincipal"] == "redshift.${region}.amazonaws.com"
    assert built["callers"] == {
        "redshift": {
            "principals": ["redshift.amazonaws.com"],
            "externalId": "arn:aws:redshift:${region}:${account-id}:dbuser:${cluster-name}/${user-name}"},
        "redshift-serverless": {
            "principals": ["redshift-serverless.amazonaws.com", "redshift.amazonaws.com"],
            "externalId": "arn:aws:redshift:${region}:${account-id}:dbuser:"
                          "serverless-${account-id}-${workgroup-id}/${user-name}"}}


@pytest.mark.parametrize("changed, message", [
    ({"users": USERS.replace("is in the\n   format", "looks like")}, "0 of a database user's ARN"),
    ({"users": USERS.replace("use the following ARN format", "use this")}, "0 of a serverless database user's ARN"),
    ({"users": USERS.replace(f"{USER}{value('cluster-name')}/{value('user-name')}",
                             "arn:aws:redshift:region:account-id:dbuser:cluster-name/user-name")},
     "marks nothing as replaceable"),
    ({"users": USERS.replace("sts:ExternalId", "sts:RoleSessionName", 1) + policy("redshift.amazonaws.com",
        StringEquals={"sts:ExternalId": "arn:aws:redshift:us-west-2:123456789012:dbuser:my-cluster/user1"})},
     "of the condition key holding a database user's ARN, not one"),
    ({"regions": REGIONS.replace("must be in", "has")}, "0 of the principal of a Region"),
    ({"deputy": CONFUSED_DEPUTY.replace("redshift-serverless:us-east-1", "redshift:us-east-1")},
     "not one principal for a cluster and one for a workgroup"),
    ({"serverless": SERVERLESS.replace("make sure", "check")}, "0 of the principals a role for a workgroup trusts"),
    ({"serverless": SERVERLESS.replace("redshift.amazonaws.com", "redshift-data.amazonaws.com")},
     "names the principals"),
    ({"regions": REGIONS.replace("sts:AssumeRole", "sts:TagSession")}, "of the action of its trust policies, not one"),
])
def test_refuses_a_page_that_no_longer_gives_what_is_read(changed, message):
    with pytest.raises(ValueError, match=message):
        f.build(guide(**changed))


def test_writes_the_file_then_verifies_it(tmp_path, monkeypatch, capsys):
    monkeypatch.setattr(f, "OUTPUT", tmp_path / "redshift-role-trust.json")
    monkeypatch.setattr(f.vendored_sources, "REPO_ROOT", tmp_path)

    assert f.main([], fetch=guide()) == 0
    assert f.main(["--verify"], fetch=guide()) == 0
    changed = USERS.replace(":dbuser:", ":user:")
    assert f.main(["--verify"], fetch=guide(users=changed.replace(":user:my-cluster", ":dbuser:my-cluster"))) == 1
    assert "no longer matches" in capsys.readouterr().err
