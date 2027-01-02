#!/usr/bin/env python3
"""Tests for fetch_iam_delegation_owner_permissions.py, on pages in the layout of the IAM guide's."""

from __future__ import annotations

import json

import pytest

import fetch_iam_delegation_owner_permissions as f


def row(permission: str, description: str) -> str:
    return f'<tr>\n <td tabindex="-1">{permission}</td>\n <td tabindex="-1">{description}</td>\n</tr>'


GUIDE = "<table>" + "".join((
    row("iam:GetDelegationRequest", "View details of a delegation request"),
    row("iam:AcceptDelegationRequest", "Approve a delegation request"),
    row("iam:RejectDelegationRequest", "Reject a delegation request"),
    row("iam:ListDelegationRequests", "List delegation requests for your account"),
)) + ("</table><p>By default, IAM principals who initiate a delegation request are automatically granted permissions to "
      "manage\n that specific request. They can view request details, reject a request, and list delegation requests "
      "that they own.</p><div class=\"awsdocs-note\"><p>The maximum duration for delegated access is 12 hours. "
      "However, root users can only approve delegation requests with a duration of 4 hours or less.</p></div>")
SUMMARY = ("<h1>GetHumanReadableSummary</h1><p>such that a party who has permissions to call <code>GetDelegationRequest"
           "</code> for a given delegation request will always be able to retrieve the human readable summary for that "
           "request.</p>")
OWNER = "iam:DelegationRequestOwner"


def action(name: str, *types: str) -> dict:
    return {"Name": name, "ActionConditionKeys": [OWNER], "Resources": [{"Name": kind} for kind in types]}


REFERENCE = {"Actions": [*(action(name, "delegation-request") for name in (
    "GetDelegationRequest", "AcceptDelegationRequest", "RejectDelegationRequest", "GetHumanReadableSummary")),
    action("ListDelegationRequests")], "ConditionKeys": [{"Name": OWNER, "Types": ["ARN"]}]}


def pages(guide: str = GUIDE, summary: str = SUMMARY, reference: dict = REFERENCE):
    return {f.GUIDE: guide, f.SUMMARY: summary, f.REFERENCE: json.dumps(reference)}.__getitem__


def test_an_owner_has_the_permissions_the_note_names_and_the_summary_with_reading():
    built = f.build(pages())

    assert built["resourceType"] == "delegation-request"
    assert built["onRequest"] == ["iam:GetDelegationRequest", "iam:GetHumanReadableSummary",
                                  "iam:RejectDelegationRequest"]
    assert built["onOwner"] == {"iam:ListDelegationRequests": OWNER}
    assert built["rootApprovalMaximum"] == 4 * 3600


@pytest.mark.parametrize("changed, message", [
    ({"guide": GUIDE.replace("automatically granted", "given")}, "no longer says what the owner"),
    ({"guide": GUIDE.replace("reject a request", "cancel a request")}, "says an owner can 'cancel a request'"),
    ({"guide": GUIDE + row("iam:TagDelegationRequest", "View tags")}, "says an owner can 'view request details'"),
    ({"guide": GUIDE.replace("4 hours or less", "a few hours")}, "the longest delegation the root user may approve"),
    ({"summary": SUMMARY.replace("a party", "one")}, "no longer says whose permission gives the summary"),
    ({"summary": SUMMARY.replace("GetDelegationRequest", "AcceptDelegationRequest")}, "does not give an owner"),
    ({"reference": {**REFERENCE, "Actions": REFERENCE["Actions"][1:]}}, "has no action iam:GetDelegationRequest"),
    ({"reference": {**REFERENCE, "ConditionKeys": [{"Name": OWNER, "Types": ["String"]}]}}, "not one that holds an ARN"),
    ({"reference": {**REFERENCE, "Actions": [*REFERENCE["Actions"][1:], action("GetDelegationRequest", "role")]}},
     "the resource types"),
])
def test_refuses_a_page_that_no_longer_gives_what_is_read(changed, message):
    with pytest.raises(ValueError, match=message):
        f.build(pages(**changed))


def test_writes_the_file_then_verifies_it(tmp_path, monkeypatch, capsys):
    monkeypatch.setattr(f, "OUTPUT", tmp_path / "iam-delegation-owner-permissions.json")
    monkeypatch.setattr(f.vendored_sources, "REPO_ROOT", tmp_path)

    assert f.main([], fetch=pages()) == 0
    assert f.main(["--verify"], fetch=pages()) == 0
    assert f.main(["--verify"], fetch=pages(guide=GUIDE.replace("reject a request, ", ""))) == 1
    assert "no longer matches" in capsys.readouterr().err
