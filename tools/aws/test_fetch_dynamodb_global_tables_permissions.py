#!/usr/bin/env python3
"""Tests for fetch_dynamodb_global_tables_permissions.py, on a page in the Amazon DynamoDB developer guide's markup."""
from __future__ import annotations

import pytest

import fetch_dynamodb_global_tables_permissions as f


def listed(*actions: str) -> str:
    return '<div class="itemizedlist"><ul class="itemizedlist">' + "".join(
        f'<li class="listitem"><p><code class="code">{action}</code></p></li>' for action in actions) + "</ul></div>"


PAGE = ('<html><body><div id="main-col-body"><h1>DynamoDB global tables security</h1>'
        '<p>You can use <code class="code">dynamodb:UpdateTable</code> elsewhere.</p>'
        '<h2 id="globaltables-iam">How global tables use AWS IAM</h2>'
        '<h3 id="globaltables-creation-iam">Creating global tables and adding replicas</h3>'
        '<h4 id="globaltables-creation-iam-all-types">Permissions for creating global tables</h4>'
        '<p>You must have the following permissions on the table resource in the Regions for the replicas to be '
        'added:</p>' + listed("dynamodb:CreateTable", "dynamodb:CreateTableReplica", "dynamodb:Query")
        + '<pre class="programlisting">{"Action": ["dynamodb:Scan"]}</pre>'
        '<h3 id="globaltables-update-iam">Updating global tables</h3>'
        '<div class="itemizedlist"><ul class="itemizedlist"><li class="listitem"><p>To update Time to Live settings '
        'with the <a href="x"><code class="code">UpdateTimeToLive</code></a> API, you must have the following '
        'permission on the table resource in all Regions containing replicas:</p>'
        + listed("dynamodb:UpdateTimeToLive") + '</li></ul></div>'
        '<h3 id="globaltables-disassociate-iam">Disassociating a replica</h3>'
        '<p>To disassociate a replica, you need both <code class="code">dynamodb:UpdateTable</code> and '
        '<code class="code">dynamodb:DisassociateTableReplica</code> on its table. Disassociation keeps its data.</p>'
        '<h2 id="globaltables-kms">How global tables use AWS KMS</h2>'
        '<p>You must have the following permissions:</p>' + listed("kms:Decrypt")
        + '</div></body></html>')
URL = f.SOURCES[0]


def test_each_sentence_naming_an_action_or_before_a_list_of_them_is_copied_with_its_heading():
    assert f.read_page(PAGE, URL) == {"page": URL, "requirements": [
        {"section": "Permissions for creating global tables",
         "text": "You must have the following permissions on the table resource in the Regions for the replicas to be "
                 "added:",
         "code": [], "actions": ["dynamodb:CreateTable", "dynamodb:CreateTableReplica", "dynamodb:Query"]},
        {"section": "Updating global tables",
         "text": "To update Time to Live settings with the UpdateTimeToLive API, you must have the following "
                 "permission on the table resource in all Regions containing replicas:",
         "code": ["UpdateTimeToLive"], "actions": ["dynamodb:UpdateTimeToLive"]},
        # The paragraph's second sentence names no action, and the policy and the next section are not read.
        {"section": "Disassociating a replica",
         "text": "To disassociate a replica, you need both dynamodb:UpdateTable and dynamodb:DisassociateTableReplica "
                 "on its table.",
         "code": ["dynamodb:UpdateTable", "dynamodb:DisassociateTableReplica"], "actions": []}]}


def test_a_page_whose_layout_changed_is_refused():
    with pytest.raises(ValueError, match="0 sections"):
        f.read_page(PAGE.replace("How global tables use AWS IAM", "Using IAM"), URL)
    with pytest.raises(ValueError, match="names no permission"):
        f.read_page('<html><body><div><h2>How global tables use AWS IAM</h2><p>Nothing here.</p>'
                    '<h2>Next</h2></div></body></html>', URL)


def test_the_file_is_stale_when_a_page_says_something_else():
    pages = {url: PAGE for url in f.SOURCES}
    vendored = f.build(pages.__getitem__)
    assert not f.stale(vendored, pages)
    assert f.stale(vendored, {**pages, f.SOURCES[1]: PAGE.replace("dynamodb:Query", "dynamodb:Scan")})
