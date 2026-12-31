#!/usr/bin/env python3
"""Tests for fetch_dms_guide.py, on pages in the AWS Database Migration Service User Guide's markup."""
from __future__ import annotations

import json

import pytest

import fetch_dms_guide as f

SECRETS = f.GUIDE + "security_iam_secretsmanager.html"
OTHER = f.GUIDE + "CHAP_Introduction.html"
SECRET = "arn:aws:secretsmanager:us-east-2:123456789012:secret:MySQLTestSecret-qeHamH"
KEY = "arn:aws:kms:us-east-2:123456789012:key/761138dc-0542-4e58-947f-4a3a8458d0fd"
POLICY = json.dumps({"Version": "2012-10-17", "Statement": [
    {"Effect": "Allow", "Action": "secretsmanager:GetSecretValue", "Resource": SECRET},
    {"Effect": "Allow", "Action": ["kms:Decrypt", "kms:DescribeKey"], "Resource": KEY}]}, indent=1)


def page(lead: str, policy: str) -> str:
    return (f'<div id="main-col-body"><h1 id="t">Secrets</h1><p>{lead}</p><div class="programlisting"><pre '
            f'class="programlisting"><code class="json">{policy}</code></pre></div></div>'
            '<awsdocs-copyright></awsdocs-copyright>')


PAGES = {OTHER: '<div id="main-col-body"><h1 id="i">What is AWS DMS?</h1><p>AWS DMS migrates data.</p></div>'
                '<awsdocs-copyright></awsdocs-copyright>',
         SECRETS: page(f.SECRET_ROLE_LEAD, POLICY)}


def test_the_policy_of_the_role_reading_an_endpoints_secret_is_the_one_the_guide_leads_with_its_sentence():
    built = f.build(PAGES)

    assert built["secretAccessRolePolicy"] == {"page": SECRETS, "lead": f.SECRET_ROLE_LEAD, "statements": [
        {"actions": ["secretsmanager:GetSecretValue"], "resources": [SECRET]},
        {"actions": ["kms:Decrypt", "kms:DescribeKey"], "resources": [KEY]}]}
    assert built["_source"]["pages"] == [f.GUIDE + "toc-contents.json"]
    assert [entry["page"] for entry in built["corpus"]["statements"]] == [OTHER, SECRETS]


def test_a_guide_wording_the_lead_otherwise_is_refused():
    with pytest.raises(ValueError, match="gives 0 blocks"):
        f.build({SECRETS: page("Use the following policy.", POLICY)})


def test_a_guide_giving_the_lead_twice_is_refused():
    with pytest.raises(ValueError, match="gives 2 blocks"):
        f.build({SECRETS: page(f.SECRET_ROLE_LEAD, POLICY), OTHER: page(f.SECRET_ROLE_LEAD, POLICY)})


def test_a_policy_allowing_no_action_is_refused():
    with pytest.raises(ValueError, match="allowing no action"):
        f.build({SECRETS: page(f.SECRET_ROLE_LEAD, json.dumps({"Statement": []}))})


def test_a_vendored_file_is_stale_only_when_the_guide_gives_something_else():
    vendored = json.loads(json.dumps(f.build(PAGES)))
    vendored["_source"]["retrieved"] = "2000-01-01"

    assert not f.stale(vendored, PAGES)
    assert f.stale(vendored, {**PAGES, SECRETS: page(f.SECRET_ROLE_LEAD, POLICY.replace("DescribeKey", "Encrypt"))})


def test_main_fetches_every_page_the_table_of_contents_lists(tmp_path, monkeypatch):
    toc = json.dumps({"contents": [{"href": url.removeprefix(f.GUIDE)} for url in PAGES]})
    served = {f.GUIDE + "toc-contents.json": toc, **PAGES}
    monkeypatch.setattr(f, "OUTPUT", tmp_path / "dms-guide.json")
    monkeypatch.setattr(f, "REPO_ROOT", tmp_path)

    assert f.main([], fetch=served.__getitem__) == 0
    assert f.main(["--verify"], fetch=served.__getitem__) == 0
    assert json.loads((tmp_path / "dms-guide.json").read_text())["secretAccessRolePolicy"]["page"] == SECRETS
