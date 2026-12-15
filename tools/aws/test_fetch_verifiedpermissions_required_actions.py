#!/usr/bin/env python3
"""Tests for fetch_verifiedpermissions_required_actions.py, on pages in the Verified Permissions API reference's
markup."""
from __future__ import annotations

import json

import pytest

import fetch_verifiedpermissions_required_actions as f

OWN = 'The <code class="code">BatchGetPolicy</code> operation doesn\'t have its own IAM permission.'
INCLUDE = ('To authorize this operation for AWS principals, include the permission\n                <code '
           'class="code">verifiedpermissions:GetPolicy</code> in their IAM policies.')
REFERENCE = {
    "Actions": [{"Name": "GetPolicy"}, {"Name": "IsAuthorized"}],
    "Operations": [
        {"Name": "BatchGetPolicy", "AuthorizedActions": []},
        # An action of its own name authorizes it.
        {"Name": "GetPolicy", "AuthorizedActions": []},
        # The reference lists what authorizes it.
        {"Name": "BatchThing", "AuthorizedActions": [{"Name": "IsAuthorized", "Service": "verifiedpermissions"}]},
    ],
}


def page(own: str = OWN, include: str = INCLUDE) -> str:
    return (f'<div id="main-col-body"><h1>BatchGetPolicy</h1><p>Retrieves information about a group (batch) of '
            f'policies.</p><div class="awsdocs-note"><div class="awsdocs-note-title"><awsui-icon name="status-info">'
            f'</awsui-icon><h6>Note</h6></div><div class="awsdocs-note-text"><p>{own} {include}</p></div></div>'
            f'</div><div class="prev-next">')


def test_only_an_operation_listed_with_no_authorized_action_and_none_of_its_name_is_read():
    assert f.operations(REFERENCE) == ["BatchGetPolicy"]


def test_the_note_is_copied_as_it_stands_with_the_action_it_names():
    assert f.build(REFERENCE, {"BatchGetPolicy": page()})["required"] == [{
        "operation": "BatchGetPolicy",
        "sentences": ["The BatchGetPolicy operation doesn't have its own IAM permission.",
                      "To authorize this operation for AWS principals, include the permission "
                      "verifiedpermissions:GetPolicy in their IAM policies."],
        "action": "verifiedpermissions:GetPolicy"}]


@pytest.mark.parametrize("kwargs", [
    {"own": OWN.replace("doesn't have", "does not have")},
    {"own": OWN.replace("BatchGetPolicy", "BatchIsAuthorized")},
    {"include": INCLUDE.replace("include the permission", "grant")},
    {"include": "See the IAM policies."},
    {"own": OWN + " " + INCLUDE + " " + OWN},
])
def test_a_reworded_note_is_refused(kwargs):
    with pytest.raises(ValueError, match="not once followed by the permission that authorizes it"):
        f.build(REFERENCE, {"BatchGetPolicy": page(**kwargs)})


def test_stale_compares_everything_but_the_date():
    built = f.build(REFERENCE, {"BatchGetPolicy": page()})
    assert not f.stale(dict(built, _source={"retrieved": "2000-01-01"}), REFERENCE, {"BatchGetPolicy": page()})
    assert f.stale(built, REFERENCE, {"BatchGetPolicy": page(include=INCLUDE.replace("GetPolicy", "ListPolicies"))})


def test_the_vendored_file_is_what_its_fetcher_writes():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    assert [(row["operation"], row["action"]) for row in vendored["required"]] == [
        ("BatchGetPolicy", "verifiedpermissions:GetPolicy"),
        ("BatchIsAuthorized", "verifiedpermissions:IsAuthorized"),
        ("BatchIsAuthorizedWithToken", "verifiedpermissions:IsAuthorizedWithToken")]
    assert vendored["_source"]["fetcher"] == "tools/aws/fetch_verifiedpermissions_required_actions.py"
