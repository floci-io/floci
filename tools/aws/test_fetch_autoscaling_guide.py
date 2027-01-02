#!/usr/bin/env python3
"""Tests for fetch_autoscaling_guide.py, on pages in the Amazon EC2 Auto Scaling User Guide's markup."""
from __future__ import annotations

import json

import pytest

import fetch_autoscaling_guide as f

ROLE = f.GUIDE + "autoscaling-service-linked-role.html"
OTHER = f.GUIDE + "what-is-amazon-ec2-auto-scaling.html"


def items(*texts: str) -> str:
    return '<div class="itemizedlist"><ul class="itemizedlist">' + "".join(
        f'<li class="listitem"><p>{text}</p></li>' for text in texts) + "</ul></div>"


ROLE_PAGE = (
    '<div id="main-col-body"><h1 class="topictitle" id="autoscaling-service-linked-role">Service-linked roles</h1>'
    '<h2 id="permissions">Permissions granted by the service-linked role</h2>'
    "<p>Amazon EC2 Auto Scaling uses the service-linked role named <code>AWSServiceRoleForAutoScaling</code> or your "
    "custom suffix service-linked role.</p>"
    "<p>The service-linked role trusts the following service to assume the role:</p>"
    + items("<code>autoscaling.amazonaws.com</code>")
    + "<p>The role permissions policy, <code>AutoScalingServiceRolePolicy</code>, allows Amazon EC2 Auto Scaling to "
      "complete the following actions:</p>"
    + items("<code>ec2</code> \u2013 Create, describe, modify, start/stop, and terminate EC2 instances.",
            "<code>sns</code> \u2013 Publish notifications to Amazon SNS when instances launch or terminate.")
    + "</div><awsdocs-copyright></awsdocs-copyright>")
OTHER_PAGE = '<div id="main-col-body"><p>Amazon EC2 Auto Scaling helps you keep instances running.</p></div>'
PAGES = {OTHER: OTHER_PAGE, ROLE: ROLE_PAGE}
TOC = json.dumps({"contents": [{"title": "What is", "href": "what-is-amazon-ec2-auto-scaling.html"},
                               {"title": "Service-linked roles", "href": "autoscaling-service-linked-role.html"}]})


def test_the_service_linked_role_and_what_its_policy_allows_are_what_the_guide_says():
    built = f.build(PAGES)

    assert built["serviceLinkedRole"] == {
        "page": ROLE, "role": "AWSServiceRoleForAutoScaling", "principal": "autoscaling.amazonaws.com",
        "policy": "AutoScalingServiceRolePolicy",
        "permissions": [{"namespace": "ec2", "purpose": "Create, describe, modify, start/stop, and terminate EC2 "
                                                        "instances."},
                        {"namespace": "sns", "purpose": "Publish notifications to Amazon SNS when instances launch "
                                                        "or terminate."}],
        "notifications": {"namespace": "sns", "sentence": "sns \u2013 Publish notifications to Amazon SNS when "
                                                          "instances launch or terminate."}}
    assert [statement["page"] for statement in built["corpus"]["statements"]].count(OTHER) == 1
    assert built["_source"]["pages"] == [f.GUIDE + "toc-contents.json"]


@pytest.mark.parametrize("said, reworded", [
    ("uses the service-linked role named", "uses the role named"),
    ("trusts the following service to assume the role:", "trusts this service:"),
    ("<code>autoscaling.amazonaws.com</code>", "Auto Scaling"),
    ("allows Amazon EC2 Auto Scaling to complete the following actions:", "allows these actions:"),
    ("<code>ec2</code> \u2013 Create", "Create"),
    ("Publish notifications to Amazon SNS", "Send notifications to Amazon SNS"),
])
def test_a_guide_wording_any_of_it_otherwise_is_refused(said, reworded):
    assert said in ROLE_PAGE
    with pytest.raises(ValueError):
        f.build({**PAGES, ROLE: ROLE_PAGE.replace(said, reworded)})


def test_a_role_named_on_two_pages_is_refused():
    with pytest.raises(ValueError, match="in 2 places"):
        f.build({OTHER: ROLE_PAGE, ROLE: ROLE_PAGE})


def test_the_whole_guide_is_fetched_by_its_table_of_contents(tmp_path, monkeypatch):
    served = {f.GUIDE + "toc-contents.json": TOC, **PAGES}
    monkeypatch.setattr(f, "OUTPUT", tmp_path / "autoscaling-guide.json")
    monkeypatch.setattr(f, "REPO_ROOT", tmp_path)

    assert f.main([], fetch=served.__getitem__) == 0
    assert json.loads(f.OUTPUT.read_text(encoding="utf-8"))["serviceLinkedRole"] == f.build(PAGES)[
        "serviceLinkedRole"]
    assert f.main(["--verify"], fetch=served.__getitem__) == 0
    changed = {**served, ROLE: ROLE_PAGE.replace("AWSServiceRoleForAutoScaling", "AWSServiceRoleForScaling")}
    assert f.main(["--verify"], fetch=changed.__getitem__) == 1


def test_stale_reads_the_fields_and_not_the_date():
    built = f.build(PAGES)
    vendored = json.loads(json.dumps({**built, "_source": {**built["_source"], "retrieved": "2000-01-01"}}))

    assert not f.stale(vendored, PAGES)
    assert f.stale({**vendored, "serviceLinkedRole": {}}, PAGES)


def test_the_vendored_file_is_what_its_fetcher_writes():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))

    assert vendored["_source"]["fetcher"] == "tools/aws/fetch_autoscaling_guide.py"
    assert vendored["serviceLinkedRole"]["policy"] == "AutoScalingServiceRolePolicy"
    assert vendored["serviceLinkedRole"]["notifications"]["namespace"] == "sns"
