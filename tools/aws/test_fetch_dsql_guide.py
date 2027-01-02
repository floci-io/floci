#!/usr/bin/env python3
"""Tests for fetch_dsql_guide.py, on pages in the Amazon Aurora DSQL User Guide's markup."""
from __future__ import annotations

import json

import pytest

import fetch_dsql_guide as f

ATTACH = f.GUIDE + "rbp-attach-policy.html"
VIEW = f.GUIDE + "rbp-view-policy.html"
ATTACH_PAGE = (
    '<div id="main-col-body"><h1 class="topictitle" id="rbp-attach-policy">Adding and editing resource-based policies '
    'for clusters</h1><p>When you attach a policy or create a cluster with one, the policy must meet these '
    'requirements:</p><div class="itemizedlist"><ul class="itemizedlist"><li class="listitem"><p>It\u2019s no longer '
    'than 20,480 characters.</p></li><li class="listitem"><p>It doesn\u2019t deny you both <code class="code">'
    'dsql:PutClusterPolicy</code> and <code class="code">dsql:DeleteClusterPolicy</code>.</p></li></ul></div>'
    '<p>The last requirement makes sure that you can still change or remove the policy after you attach it. To attach '
    'a policy that denies you both actions anyway, set <code class="code">bypassPolicyLockoutSafetyCheck</code> to '
    '<code class="code">true</code>, or pass <code class="code">--bypass-policy-lockout-safety-check</code> in the AWS '
    'CLI.</p></div><awsdocs-copyright></awsdocs-copyright>')
VIEW_PAGE = '<div id="main-col-body"><p>You can view the policy attached to a cluster.</p></div>'
PAGES = {ATTACH: ATTACH_PAGE, VIEW: VIEW_PAGE}
TOC = json.dumps({"contents": [{"title": "Add and edit policies", "href": "rbp-attach-policy.html"},
                               {"title": "View Policy", "href": "rbp-view-policy.html"}]})


def test_the_actions_a_policy_may_not_deny_all_of_and_the_member_attaching_it_anyway_are_what_the_guide_says():
    built = f.build(PAGES)

    assert built["policyLockout"] == {
        "page": ATTACH, "sentence": "It doesn\u2019t deny you both dsql:PutClusterPolicy and dsql:DeleteClusterPolicy.",
        "actions": ["dsql:PutClusterPolicy", "dsql:DeleteClusterPolicy"], "bypass": "bypassPolicyLockoutSafetyCheck"}
    assert [statement["page"] for statement in built["corpus"]["statements"]].count(VIEW) == 1
    assert built["_source"]["pages"] == [f.GUIDE + "toc-contents.json"]


@pytest.mark.parametrize("said, reworded", [
    ("the policy must meet these requirements:", "the policy must meet these conditions:"),
    ("doesn\u2019t deny you both", "doesn\u2019t deny you"),
    ('<code class="code">dsql:DeleteClusterPolicy</code>', "dsql:DeleteClusterPolicy"),
    ("denies you both actions anyway, set", "denies you both actions, set"),
])
def test_a_guide_wording_any_of_it_otherwise_is_refused(said, reworded):
    assert said in ATTACH_PAGE
    with pytest.raises(ValueError):
        f.build({**PAGES, ATTACH: ATTACH_PAGE.replace(said, reworded)})


def test_a_member_named_on_another_page_is_not_read_as_this_pages():
    moved = ATTACH_PAGE.replace("To attach a policy that denies you both actions anyway", "To attach it anyway")
    elsewhere = VIEW_PAGE.replace("</div>", "<p>To attach a policy that denies you both actions anyway, set "
                                            "<code>bypassPolicyLockoutSafetyCheck</code> to true.</p></div>")
    with pytest.raises(ValueError, match="the member attaching a policy"):
        f.build({ATTACH: moved, VIEW: elsewhere})


def test_the_whole_guide_is_fetched_by_its_table_of_contents(tmp_path, monkeypatch):
    served = {f.GUIDE + "toc-contents.json": TOC, **PAGES}
    monkeypatch.setattr(f, "OUTPUT", tmp_path / "dsql-guide.json")
    monkeypatch.setattr(f, "REPO_ROOT", tmp_path)

    assert f.main([], fetch=served.__getitem__) == 0
    written = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    assert written["policyLockout"] == f.build(PAGES)["policyLockout"]
    assert f.main(["--verify"], fetch=served.__getitem__) == 0


def test_stale_reads_the_fields_and_not_the_date():
    built = f.build(PAGES)
    vendored = json.loads(json.dumps({**built, "_source": {**built["_source"], "retrieved": "2000-01-01"}}))

    assert not f.stale(vendored, PAGES)
    assert f.stale({**vendored, "policyLockout": {}}, PAGES)


def test_the_vendored_file_is_what_its_fetcher_writes():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))

    assert vendored["_source"]["fetcher"] == "tools/aws/fetch_dsql_guide.py"
    assert vendored["policyLockout"]["actions"] == ["dsql:PutClusterPolicy", "dsql:DeleteClusterPolicy"]
    assert vendored["policyLockout"]["bypass"] == "bypassPolicyLockoutSafetyCheck"
