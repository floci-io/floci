#!/usr/bin/env python3
"""Tests for fetch_appsync_graphql_permissions.py, on the AWS AppSync developer guide's page in its markup."""
from __future__ import annotations

import json

import pytest

import fetch_appsync_graphql_permissions as f
import vendored_sources

API = "arn:aws:appsync:us-west-2:123456789012:apis/YourGraphQLApiId"


def policy(*resources: str, effect: str = "Allow") -> str:
    """A policy as the page shows it, its braces in spans and its angle brackets escaped."""
    document = json.dumps({"Version": "2012-10-17", "Statement": [
        {"Effect": effect, "Action": ["appsync:GraphQL"], "Resource": list(resources)}]}, indent=3)
    escaped = document.replace("<", "&lt;").replace(">", "&gt;").replace("{", "<span>{</span>", 1)
    return ('<pre class="programlisting"><div class="btn"></div><!--DEBUG: cli (json)--><code class="json ">'
            f'<code class="userinput">{escaped}</code></code></pre>')


def page(*blocks: str) -> str:
    return ('<h2 id="api-key">API_KEY authorization</h2><p>Keys.</p>' + policy("arn:aws:s3:::other")
            + '<h2 id="aws-iam-authorization">AWS_IAM authorization</h2><p>Signed.</p>' + "".join(blocks)
            + '<h2 id="oidc">OPENID_CONNECT authorization</h2>' + policy("arn:aws:s3:::other"))


PAGE = page("<p>All data\n   operations:</p>", policy(API + "/*"), "<p>Certain <code>Query</code> fields.</p>",
            policy(API + "/types/Query/fields/<Field-1>"), "<pre>type Query { posts: [Post] }</pre>")


def test_each_policy_of_the_section_is_copied_with_the_sentence_before_it():
    built = f.build({f.PAGE: PAGE}.__getitem__)
    assert built["policies"] == [
        {"sentence": "All data operations:", "actions": ["appsync:GraphQL"], "resources": [API + "/*"]},
        {"sentence": "Certain Query fields.", "actions": ["appsync:GraphQL"],
         "resources": [API + "/types/Query/fields/<Field-1>"]}]
    assert not f.stale(built, {f.PAGE: PAGE})


@pytest.mark.parametrize("changed, message", [
    (page("<p>Signed.</p>"), "no policy"), ("<h2>Security</h2>", "0 AWS_IAM authorization sections"),
    (page(policy(API, effect="Deny")), "allows nothing"),
    (page('<pre>{"Statement": [</pre>'), "no JSON")])
def test_a_page_laid_out_otherwise_fails(changed, message):
    with pytest.raises(ValueError, match=message):
        f.build({f.PAGE: changed}.__getitem__)


def test_verify_compares_the_vendored_file_with_the_page(tmp_path, monkeypatch):
    monkeypatch.setattr(vendored_sources, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f, "OUTPUT", tmp_path / "graphql.json")
    assert f.main([], lambda url: PAGE) == 0
    assert len(json.loads(f.OUTPUT.read_text())["policies"]) == 2
    assert f.main(["--verify"], lambda url: PAGE) == 0
    assert f.main(["--verify"], lambda url: PAGE.replace("Certain", "Some")) == 1
