#!/usr/bin/env python3
"""Tests for fetch_guide_permissions.py, on pages in the Amazon RDS and Aurora user guides' markup."""
from __future__ import annotations

import json

import fetch_guide_permissions as f

RDS, AURORA = f.GUIDES["rds"]
PAGE = RDS + "blue-green-deployments-authorizing-access.html"
GROUPS = AURORA + "databaseclustergroups-iam.html"
TOC = json.dumps({"contents": [{"title": "Blue/green", "href": "blue-green-deployments-authorizing-access.html"},
                               {"title": "Groups", "href": "databaseclustergroups-iam.html"}]})
SWITCHOVER = ('<p>The user who switches over a blue/green deployment must have permissions to perform the following '
              'RDS operation<span>s</span>:</p><div class="itemizedlist">\n <ul class="itemizedlist"><li '
              'class="listitem">\n <p><code class="code">rds:SwitchoverBlueGreenDeployment</code></p>\n </li><li '
              'class="listitem">\n <p><code class="code">rds:ModifyDBInstance</code> </p>\n </li></ul></div>')
# A list one of whose items says more than an action, which is no list of actions.
PROSE = ('<p>Include in the policy the following:</p><ul><li><p><code class="code">s3:GetObject</code> to read'
         '</p></li></ul>')
# A list a condition leads, which names no deed of a user's.
VPC = ('<p>To move a DB cluster out of a VPC, you need permission for the following actions on the DB cluster:</p>'
       '<ul><li><p><code class="code">rds:ModifyDBCluster</code></p></li></ul>')
WILDCARDS = ('<p>Amazon RDS provisions and modifies resources in the staging environment on your behalf. Therefore, '
             'attached IAM policies can\'t contain partial resource name patterns such as <code class="code">'
             'my-db-prefix-*</code>. Only wildcards (<code class="code">*</code>) are supported.</p>')
AUTHORIZES = ('<p>Adding a cluster to a group also authorizes against both. A <code class="code">ModifyDBClusterGroup'
              '</code> call that changes the engine version also authorizes <code class="code">rds:ModifyDBCluster'
              '</code> on each member cluster. CreateDBClusterGroup also needs more.</p>')


def served(pages: dict[str, str]):
    return {RDS + "toc-contents.json": TOC, AURORA + "toc-contents.json": TOC,
            **{guide + name: "" for guide in (RDS, AURORA)
               for name in ("blue-green-deployments-authorizing-access.html", "databaseclustergroups-iam.html")},
            **pages}.__getitem__


def test_each_list_of_actions_is_copied_with_the_paragraph_leading_it_and_the_deed_of_a_users():
    assert f.action_lists(SWITCHOVER + PROSE + VPC, PAGE) == [{
        "page": PAGE,
        "lead": "The user who switches over a blue/green deployment must have permissions to perform the following "
                "RDS operations:",
        "deed": "switches over", "thing": "blue/green deployment",
        "actions": ["rds:SwitchoverBlueGreenDeployment", "rds:ModifyDBInstance"]}, {
        "page": PAGE,
        "lead": "To move a DB cluster out of a VPC, you need permission for the following actions on the DB cluster:",
        "actions": ["rds:ModifyDBCluster"]}]


def test_each_sentence_authorizing_an_action_on_each_thing_is_copied_with_what_it_names():
    assert f.authorizing_sentences(AUTHORIZES, GROUPS) == [{
        "page": GROUPS,
        "sentence": "A ModifyDBClusterGroup call that changes the engine version also authorizes rds:ModifyDBCluster "
                    "on each member cluster.",
        "operation": "ModifyDBClusterGroup", "setting": "engine version", "action": "rds:ModifyDBCluster",
        "each": "member cluster"}]


def test_each_paragraph_saying_only_wildcards_are_supported_is_copied():
    assert f.wildcard_paragraphs(WILDCARDS + SWITCHOVER, PAGE) == [{
        "page": PAGE,
        "paragraph": "Amazon RDS provisions and modifies resources in the staging environment on your behalf. "
                     "Therefore, attached IAM policies can't contain partial resource name patterns such as "
                     "my-db-prefix-*. Only wildcards (*) are supported."}]


def test_every_page_of_each_guide_is_read_and_a_change_is_stale():
    given = served({PAGE: WILDCARDS + SWITCHOVER, GROUPS.replace(AURORA, RDS): "",
                    AURORA + "databaseclustergroups-iam.html": AUTHORIZES})
    guides = f.fetch_all(given)
    assert sorted(guides["rds"]) == sorted([RDS + "blue-green-deployments-authorizing-access.html",
                                            RDS + "databaseclustergroups-iam.html",
                                            AURORA + "blue-green-deployments-authorizing-access.html", GROUPS])
    built = f.build(guides)
    assert built["_source"]["fetcher"] == "tools/aws/fetch_guide_permissions.py"
    assert [entry["actions"] for entry in built["namespaces"]["rds"]["lists"]] == [
        ["rds:SwitchoverBlueGreenDeployment", "rds:ModifyDBInstance"]]
    assert [entry["operation"] for entry in built["namespaces"]["rds"]["sentences"]] == ["ModifyDBClusterGroup"]
    assert [entry["page"] for entry in built["namespaces"]["rds"]["wildcards"]] == [PAGE]
    assert not f.stale(built, guides)
    assert f.stale(built, {"rds": {**guides["rds"], PAGE: SWITCHOVER}})


def test_main_writes_the_file_and_verify_refuses_a_guide_that_moved(tmp_path, monkeypatch):
    output = tmp_path / "guide-permissions.json"
    monkeypatch.setattr(f, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f, "OUTPUT", output)
    monkeypatch.setattr(f, "build", lambda guides: {"_source": {}, "namespaces": {
        namespace: {"lists": sorted(pages.values())} for namespace, pages in guides.items()}})
    assert f.main([], served({PAGE: SWITCHOVER})) == 0
    assert f.main(["--verify"], served({PAGE: SWITCHOVER})) == 0
    assert f.main(["--verify"], served({PAGE: PROSE})) == 1
