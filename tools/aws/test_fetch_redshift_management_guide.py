#!/usr/bin/env python3
"""Tests for fetch_redshift_management_guide.py, on pages in the Amazon Redshift Management Guide's markup."""
from __future__ import annotations

import json

import pytest

import fetch_redshift_management_guide as f

ACCESS = f.GUIDE + "data-api-iam.html"
SECRET_ITEM = (f"{f.SECRET_REQUIREMENT_OPENING}confirm the policy allows use of the "
               "<code class=\"code\">secretsmanager:GetSecretValue</code> action to retrieve the secret tagged with "
               "the key <code class=\"code\">RedshiftDataFullAccess</code>.")
CLUSTER_ITEM = ("If you use temporary credentials to authenticate to a cluster, confirm the policy allows the use of "
                "the <code class=\"code\">redshift:GetClusterCredentials</code> action.")


def page(lead: str, *items: str) -> str:
    listed = "".join(f"<li><p>{item}</p></li>" for item in items)
    return (f'<div id="main-col-body"><h1 id="t">Authorizing access</h1><p>{lead}</p><ul>{listed}</ul></div>'
            '<awsdocs-copyright></awsdocs-copyright>')


PAGES = {ACCESS: page(f.DATA_API_USER_LEAD, SECRET_ITEM, CLUSTER_ITEM)}


def test_the_requirement_for_a_secret_is_the_item_of_the_led_list_opening_with_its_words():
    built = f.build(PAGES)

    assert built["dataApiSecretRequirement"] == {
        "page": ACCESS, "lead": f.DATA_API_USER_LEAD,
        "text": "If you use AWS Secrets Manager to authenticate, confirm the policy allows use of the "
                "secretsmanager:GetSecretValue action to retrieve the secret tagged with the key "
                "RedshiftDataFullAccess.",
        "actions": ["secretsmanager:GetSecretValue"]}
    assert built["_source"]["pages"] == [f.GUIDE + "toc-contents.json"]


def test_a_guide_wording_the_lead_otherwise_is_refused():
    with pytest.raises(ValueError, match="leads 0 lists"):
        f.build({ACCESS: page("The policy needs the following:", SECRET_ITEM)})


def test_a_list_with_no_item_for_a_secret_is_refused():
    with pytest.raises(ValueError, match="gives 0 requirements"):
        f.build({ACCESS: page(f.DATA_API_USER_LEAD, CLUSTER_ITEM)})


def test_an_item_for_a_secret_naming_no_action_is_refused():
    unnamed = f"{f.SECRET_REQUIREMENT_OPENING}confirm the policy allows reading the secret."
    with pytest.raises(ValueError, match="not one naming its actions"):
        f.build({ACCESS: page(f.DATA_API_USER_LEAD, unnamed, CLUSTER_ITEM)})


def test_a_vendored_file_is_stale_only_when_the_guide_gives_something_else():
    vendored = json.loads(json.dumps(f.build(PAGES)))
    vendored["_source"]["retrieved"] = "2000-01-01"
    changed = page(f.DATA_API_USER_LEAD, SECRET_ITEM.replace("GetSecretValue", "BatchGetSecretValue"), CLUSTER_ITEM)

    assert not f.stale(vendored, PAGES)
    assert f.stale(vendored, {ACCESS: changed})


def test_main_fetches_every_page_the_table_of_contents_lists(tmp_path, monkeypatch):
    toc = json.dumps({"contents": [{"href": url.removeprefix(f.GUIDE)} for url in PAGES]})
    served = {f.GUIDE + "toc-contents.json": toc, **PAGES}
    monkeypatch.setattr(f, "OUTPUT", tmp_path / "redshift-management-guide.json")
    monkeypatch.setattr(f, "REPO_ROOT", tmp_path)

    assert f.main([], fetch=served.__getitem__) == 0
    assert f.main(["--verify"], fetch=served.__getitem__) == 0
