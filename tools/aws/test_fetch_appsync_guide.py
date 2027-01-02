#!/usr/bin/env python3
"""Tests for fetch_appsync_guide.py, on pages in the AWS AppSync GraphQL Developer Guide's markup."""
from __future__ import annotations

import json

import pytest

import fetch_appsync_guide as f

LAMBDA = f.GUIDE + "tutorial-lambda-resolvers.html"
LAMBDA_JS = f.GUIDE + "tutorial-lambda-resolvers-js.html"
AURORA = f.GUIDE + "aurora-serverless-tutorial-js.html"
LAMBDA_POLICY = json.dumps({"Version": "2012-10-17", "Statement": [
    {"Effect": "Allow", "Action": ["lambda:InvokeFunction"],
     "Resource": "arn:aws:lambda:us-east-1:111122223333:function:LAMBDA_FUNCTION"}]}, indent=1)
AURORA_POLICY = json.dumps({"Version": "2012-10-17", "Statement": [
    {"Effect": "Allow", "Action": ["rds-data:ExecuteStatement"],
     "Resource": ["arn:aws:rds:us-east-1:111122223333:cluster:appsync-tutorial"]},
    {"Effect": "Allow", "Action": ["secretsmanager:GetSecretValue"],
     "Resource": ["arn:aws:secretsmanager:us-east-1:111122223333:secret:appsync-tutorial-rds-secret"]}]}, indent=1)


def page(lead: str, policy: str) -> str:
    return (f'<div id="main-col-body"><h1 id="t">Tutorial</h1><p>{lead}</p><div class="programlisting"><pre '
            f'class="programlisting"><code class="json">{policy}</code></pre></div></div>'
            '<awsdocs-copyright></awsdocs-copyright>')


PAGES = {LAMBDA: page(f.ROLE_LEADS[0], LAMBDA_POLICY), LAMBDA_JS: page(f.ROLE_LEADS[0], LAMBDA_POLICY),
         AURORA: page(f.ROLE_LEADS[1], AURORA_POLICY)}
TOC = json.dumps({"contents": [{"href": url.removeprefix(f.GUIDE)} for url in PAGES]})


def test_the_policies_of_a_data_sources_role_are_what_the_guide_leads_them_with():
    built = f.build(PAGES)

    assert built["dataSourceRolePolicies"] == [
        {"pages": [LAMBDA_JS, LAMBDA], "lead": f.ROLE_LEADS[0], "statements": [
            {"actions": ["lambda:InvokeFunction"],
             "resources": ["arn:aws:lambda:us-east-1:111122223333:function:LAMBDA_FUNCTION"]}]},
        {"pages": [AURORA], "lead": f.ROLE_LEADS[1], "statements": [
            {"actions": ["rds-data:ExecuteStatement"],
             "resources": ["arn:aws:rds:us-east-1:111122223333:cluster:appsync-tutorial"]},
            {"actions": ["secretsmanager:GetSecretValue"],
             "resources": ["arn:aws:secretsmanager:us-east-1:111122223333:secret:appsync-tutorial-rds-secret"]}]}]
    assert built["_source"]["pages"] == [f.GUIDE + "toc-contents.json"]


def test_a_guide_wording_a_lead_otherwise_is_refused():
    reworded = {**PAGES, AURORA: page("Create a role with this policy:", AURORA_POLICY)}
    with pytest.raises(ValueError, match="leads no policy"):
        f.build(reworded)


def test_pages_giving_one_lead_different_policies_are_refused():
    other = LAMBDA_POLICY.replace("lambda:InvokeFunction", "lambda:InvokeAsync")
    with pytest.raises(ValueError, match="give it differently"):
        f.build({**PAGES, LAMBDA_JS: page(f.ROLE_LEADS[0], other)})


def test_a_policy_that_is_no_json_or_allows_nothing_is_refused():
    with pytest.raises(ValueError, match="no JSON"):
        f.build({**PAGES, AURORA: page(f.ROLE_LEADS[1], "{not json")})
    nothing = json.dumps({"Statement": [{"Effect": "Deny", "Action": "rds-data:*", "Resource": "*"}]})
    with pytest.raises(ValueError, match="allowing no action"):
        f.build({**PAGES, AURORA: page(f.ROLE_LEADS[1], nothing)})


def test_the_whole_guide_is_fetched_by_its_table_of_contents(tmp_path, monkeypatch):
    served = {f.GUIDE + "toc-contents.json": TOC, **PAGES}
    monkeypatch.setattr(f, "OUTPUT", tmp_path / "appsync-guide.json")
    monkeypatch.setattr(f, "REPO_ROOT", tmp_path)

    assert f.main([], fetch=served.__getitem__) == 0
    assert json.loads(f.OUTPUT.read_text(encoding="utf-8"))["dataSourceRolePolicies"] == f.build(PAGES)[
        "dataSourceRolePolicies"]
    assert f.main(["--verify"], fetch=served.__getitem__) == 0
    changed = {**served, AURORA: page(f.ROLE_LEADS[1], AURORA_POLICY.replace("ExecuteStatement", "BatchExecute"))}
    assert f.main(["--verify"], fetch=changed.__getitem__) == 1


def test_the_vendored_file_is_what_its_fetcher_writes():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))

    assert vendored["_source"]["fetcher"] == "tools/aws/fetch_appsync_guide.py"
    assert [policy["lead"] for policy in vendored["dataSourceRolePolicies"]] == list(f.ROLE_LEADS)
