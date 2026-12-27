#!/usr/bin/env python3
"""Tests for fetch_instance_scheduler_permissions.py, on pages in the Instance Scheduler on AWS implementation guide's
markup."""
from __future__ import annotations

import pytest

import fetch_instance_scheduler_permissions as f

REFUSED = ('<h3 id="problem-rds-instances-not-stopping-when-create-rds-snapshots-is-enabled">Problem: RDS Instances '
           'not stopping when Create RDS Snapshots is Enabled</h3>\n'
           '<p>RDS Instances are not being stopped and the solution\u2019s scheduler logs are reporting (AccessDenied) '
           'errors when calling the  <code class="code">StopDBInstance</code> operation due to not having '
           '<code class="code">rds:CreateDBSnapshot</code> permission.</p>\n'
           '<h3 id="resolution-3">Resolution</h3>\n'
           '<p>Update the solution to v3.0.5 or newer or alternatively add the <code class="code">rds:CreateDBSnapshot'
           '</code> permission to the solution\u2019s scheduler role in each scheduled account.</p>\n')
OTHER = ('<h3 id="problem-instances-not-being-scheduled">Problem: Instances not being scheduled</h3>\n'
         '<p>Check the schedule\u2019s periods.</p>\n')


def page(*problems: str) -> str:
    return (f'<div id="main-col-body"><h1>Troubleshooting</h1><p>Problems and their resolutions.</p>'
            f'{"".join(problems)}</div><div class="prev-next"></div>')


def test_a_problem_reporting_a_refusal_is_read_with_its_operation_and_action():
    assert f.build({f.PAGE: page(OTHER, REFUSED)}.__getitem__)["refusals"] == [{
        "problem": "Problem: RDS Instances not stopping when Create RDS Snapshots is Enabled",
        "paragraph": "RDS Instances are not being stopped and the solution\u2019s scheduler logs are reporting "
                     "(AccessDenied) errors when calling the StopDBInstance operation due to not having "
                     "rds:CreateDBSnapshot permission.",
        "operation": "StopDBInstance", "action": "rds:CreateDBSnapshot"}]


@pytest.mark.parametrize("changed, message", [
    (page(OTHER), "reports no request refused"),
    (page(REFUSED.replace("due to not having", "because it lacks")), "reports AccessDenied in no wording"),
    (page(REFUSED.replace('<h3 id="problem-rds', '<h3 id="issue-rds')), "reports no request refused"),
])
def test_a_page_whose_layout_or_wording_changed_is_refused(changed, message):
    with pytest.raises(ValueError, match=message):
        f.build({f.PAGE: changed}.__getitem__)


def test_the_file_is_stale_when_the_page_says_something_else():
    vendored = f.build({f.PAGE: page(REFUSED)}.__getitem__)
    assert not f.stale(vendored, f.fetch_all({f.PAGE: page(REFUSED)}.__getitem__))
    assert f.stale(vendored, {f.PAGE: page(REFUSED.replace("rds:CreateDBSnapshot</code> permission.</p>",
                                                           "rds:CreateDBClusterSnapshot</code> permission.</p>"))})


def test_verify_fails_on_a_stale_file(tmp_path, monkeypatch):
    served = {f.PAGE: page(REFUSED)}
    monkeypatch.setattr(f, "OUTPUT", tmp_path / "instance-scheduler-permissions.json")
    monkeypatch.setattr(f.vendored_sources, "REPO_ROOT", tmp_path)
    assert f.main([], fetch=served.__getitem__) == 0
    assert f.main(["--verify"], fetch=served.__getitem__) == 0
    served[f.PAGE] = page(REFUSED.replace("StopDBInstance", "RebootDBInstance"))
    assert f.main(["--verify"], fetch=served.__getitem__) == 1
