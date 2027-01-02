#!/usr/bin/env python3
"""Tests for fetch_redshift_database_guide.py, on pages in the Amazon Redshift Database Developer Guide's markup."""
from __future__ import annotations

import json

import pytest

import fetch_redshift_database_guide as f

ROLE = f.GUIDE + "federated-create-secret-iam-role.html"
OTHER = f.GUIDE + "c_intro.html"
SECRET = "arn:aws:secretsmanager:us-west-2:123456789012:secret:my-rds-secret-VNenFy"
POLICY = json.dumps({"Version": "2012-10-17", "Statement": [
    {"Sid": "AccessSecret", "Effect": "Allow",
     "Action": ["secretsmanager:GetResourcePolicy", "secretsmanager:GetSecretValue",
                "secretsmanager:DescribeSecret", "secretsmanager:ListSecretVersionIds"], "Resource": SECRET},
    {"Sid": "VisualEditor1", "Effect": "Allow",
     "Action": ["secretsmanager:GetRandomPassword", "secretsmanager:ListSecrets"], "Resource": "*"}]}, indent=1)
SENTENCE = ("To retrieve the secret, you need list and read actions. We recommend that you restrict the resource to "
            "the specific secret that you created.")


def section(anchor: str, sentence: str, lead: str, policy: str) -> str:
    return (f'<h2 id="{anchor}">Create a role</h2><p>{sentence}</p><p>{lead}</p><div class="programlisting"><pre '
            f'class="programlisting"><code class="json">{policy}</code></pre></div>')


def page(*sections: str) -> str:
    return f'<div id="main-col-body">{"".join(sections)}</div><awsdocs-copyright></awsdocs-copyright>'


PAGES = {OTHER: page(section("other", "Redshift is a warehouse.", f.FEDERATED_SECRET_LEAD, POLICY)),
         ROLE: page(section("federated-create-secret-prerequisites", SENTENCE, f.FEDERATED_SECRET_LEAD, POLICY))}


def test_the_policy_of_a_federated_querys_role_is_the_one_led_in_the_section_saying_it_reads_the_secret():
    built = f.build(PAGES)

    assert built["federatedSecretPolicy"] == {
        "page": ROLE, "lead": f.FEDERATED_SECRET_LEAD,
        "sentence": "To retrieve the secret, you need list and read actions.", "statements": [
            {"actions": ["secretsmanager:GetResourcePolicy", "secretsmanager:GetSecretValue",
                         "secretsmanager:DescribeSecret", "secretsmanager:ListSecretVersionIds"],
             "resources": [SECRET]},
            {"actions": ["secretsmanager:GetRandomPassword", "secretsmanager:ListSecrets"], "resources": ["*"]}]}
    assert built["_source"]["pages"] == [f.GUIDE + "toc-contents.json"]


def test_a_guide_wording_the_sentence_otherwise_is_refused():
    reworded = {ROLE: page(section("s", "You need to read the secret.", f.FEDERATED_SECRET_LEAD, POLICY))}
    with pytest.raises(ValueError, match="in 0 places"):
        f.build(reworded)


def test_a_section_leading_no_policy_with_its_lead_is_refused():
    reworded = {ROLE: page(section("s", SENTENCE, "Use this policy.", POLICY))}
    with pytest.raises(ValueError, match="leads 0 policies"):
        f.build(reworded)


def test_a_vendored_file_is_stale_only_when_the_guide_gives_something_else():
    vendored = json.loads(json.dumps(f.build(PAGES)))
    vendored["_source"]["retrieved"] = "2000-01-01"
    changed = page(section("federated-create-secret-prerequisites", SENTENCE, f.FEDERATED_SECRET_LEAD,
                           POLICY.replace("ListSecrets", "BatchGetSecretValue")))

    assert not f.stale(vendored, PAGES)
    assert f.stale(vendored, {**PAGES, ROLE: changed})


def test_main_fetches_every_page_the_table_of_contents_lists(tmp_path, monkeypatch):
    toc = json.dumps({"contents": [{"href": url.removeprefix(f.GUIDE)} for url in PAGES]})
    served = {f.GUIDE + "toc-contents.json": toc, **PAGES}
    monkeypatch.setattr(f, "OUTPUT", tmp_path / "redshift-database-guide.json")
    monkeypatch.setattr(f, "REPO_ROOT", tmp_path)

    assert f.main([], fetch=served.__getitem__) == 0
    assert f.main(["--verify"], fetch=served.__getitem__) == 0
