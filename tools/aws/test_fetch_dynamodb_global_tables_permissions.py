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
# The legacy version's page, its permissions under its title, its role's name an empty code element as the page has it.
LEGACY_PAGE = ('<html><body><div id="main-col-body"><h1 class="topictitle">Using IAM with global tables</h1>'
               '<p>When you create a global table for the first time, Amazon DynamoDB automatically creates an AWS '
               'Identity and Access Management (IAM) service-linked role for you. This role is named <a href="x"><span>'
               '<code class="code"></code></span></a>, and it allows DynamoDB to manage cross-Region replication for '
               'global tables on your behalf.</p>'
               '<p>To create and maintain global tables in DynamoDB, you must have the <code class="code">'
               'dynamodb:CreateGlobalTable</code> permission to access each of the following:</p>'
               '<div class="itemizedlist"><ul class="itemizedlist"><li class="listitem"><p>The global table itself.'
               '</p></li></ul></div>'
               '<h2 id="access-policy-example1">Example: Allow the CreateGlobalTable action</h2>'
               '<p>Before you can add a replica to a global table, you must have the <code class="code">'
               'dynamodb:CreateGlobalTable</code> permission for the global table and for each of its replica tables.'
               '</p><pre class="programlisting">{"Action": ["dynamodb:CreateGlobalTable"]}</pre>'
               '</div></body></html>')
LEGACY_URL = f.SOURCES[2]
PAGES = {f.SOURCES[0]: PAGE, f.SOURCES[1]: PAGE, LEGACY_URL: LEGACY_PAGE}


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


def test_a_list_ending_a_paragraph_keeps_the_paragraphs_sentences_before_it():
    """The global tables page names the role iam:CreateServiceLinkedRole creates in the sentence before the one the
    action's list follows."""
    page = PAGE.replace(
        '<p>You must have the following permissions on the table resource',
        '<div class="itemizedlist"><ul class="itemizedlist"><li class="listitem"><p>Global tables require cross-Region '
        'replication, which DynamoDB manages through the <code class="code">'
        'AWSServiceRoleForDynamoDBReplication</code> '
        'service-linked role (SLR). The following permission allows DynamoDB to create this role automatically when '
        'you create a global table for the first time:</p>' + listed("iam:CreateServiceLinkedRole")
        + '</li></ul></div><p>You must have the following permissions on the table resource')

    [role, replicas, *_] = f.read_page(page, URL)["requirements"]

    assert role == {"section": "Permissions for creating global tables",
                    "text": "The following permission allows DynamoDB to create this role automatically when you "
                            "create a global table for the first time:",
                    "code": [], "actions": ["iam:CreateServiceLinkedRole"],
                    "lead": ["Global tables require cross-Region replication, which DynamoDB manages through the "
                             "AWSServiceRoleForDynamoDBReplication service-linked role (SLR)."]}
    assert "lead" not in replicas


def test_the_legacy_page_is_read_under_its_title_and_its_examples_under_theirs():
    """A list that is not of actions is no action's list, and the sentence naming the role names no action."""
    assert f.read_page(LEGACY_PAGE, LEGACY_URL) == {"page": LEGACY_URL, "requirements": [
        {"section": "Using IAM with global tables",
         "text": "To create and maintain global tables in DynamoDB, you must have the dynamodb:CreateGlobalTable "
                 "permission to access each of the following:",
         "code": ["dynamodb:CreateGlobalTable"], "actions": []},
        {"section": "Example: Allow the CreateGlobalTable action",
         "text": "Before you can add a replica to a global table, you must have the dynamodb:CreateGlobalTable "
                 "permission for the global table and for each of its replica tables.",
         "code": ["dynamodb:CreateGlobalTable"], "actions": []}]}


def test_a_page_whose_layout_changed_is_refused():
    with pytest.raises(ValueError, match="0 sections"):
        f.read_page(PAGE.replace("How global tables use AWS IAM", "Using IAM"), URL)
    with pytest.raises(ValueError, match="names no permission"):
        f.read_page('<html><body><div><h2>How global tables use AWS IAM</h2><p>Nothing here.</p>'
                    '<h2>Next</h2></div></body></html>', URL)


def test_the_file_is_stale_when_a_page_says_something_else():
    vendored = f.build(PAGES.__getitem__)
    assert not f.stale(vendored, PAGES)
    assert f.stale(vendored, {**PAGES, f.SOURCES[1]: PAGE.replace("dynamodb:Query", "dynamodb:Scan")})
    assert f.stale(vendored, {**PAGES, LEGACY_URL: LEGACY_PAGE.replace("each of its replica", "its replica")})
