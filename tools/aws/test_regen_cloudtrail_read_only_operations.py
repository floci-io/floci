#!/usr/bin/env python3
"""Tests for regen_cloudtrail_read_only_operations.py, on a service reference in AWS's shape."""
from __future__ import annotations

import json

import pytest

import regen_cloudtrail_read_only_operations as r


def action(name: str, *levels: str) -> dict:
    return {"Name": name, "Annotations": {"Properties": {level: level in levels for level in (
        "IsList", "IsPermissionManagement", "IsTaggingOnly", "IsWrite")}}}


REFERENCE = {
    "Actions": [action("AddTags", "IsTaggingOnly"), action("CreateTrail", "IsWrite"), action("ListTrails", "IsList"),
                action("SearchSampleQueries"), action("StartQuery", "IsWrite")],
    "Operations": [
        {"Name": "CreateTrail", "AuthorizedActions": [{"Name": "CreateTrail", "Service": "cloudtrail"},
                                                      {"Name": "PassRole", "Service": "iam"}]},
        {"Name": "ListTrails", "AuthorizedActions": [{"Name": "ListTrails", "Service": "cloudtrail"}]},
    ],
}
MODEL = {"operations": {name: {} for name in ("StartQuery", "SearchSampleQueries", "ListTrails", "CreateTrail",
                                              "AddTags")}}


def built() -> dict:
    return r.build(MODEL, REFERENCE, "botocore", "generator")


def test_an_operation_is_read_only_when_its_actions_change_nothing():
    assert built()["readOnly"] == {"AddTags": False, "CreateTrail": False, "ListTrails": True,
                                   "SearchSampleQueries": True, "StartQuery": False}


def test_an_operation_the_reference_authorizes_with_no_action_is_refused():
    with pytest.raises(ValueError, match="NewOperation"):
        r.build({"operations": {"NewOperation": {}}}, REFERENCE, "botocore", "generator")


def test_the_check_passes_on_a_fresh_file_and_reports_a_missing_operation_or_flag():
    assert r.check(built(), MODEL) == []
    assert r.check({}, MODEL) == ["the file carries no readOnly object"]
    missing = built()
    del missing["readOnly"]["StartQuery"]
    assert r.check(missing, MODEL) == ["the operations differ from botocore's, or are not sorted"]
    unflagged = built()
    unflagged["readOnly"]["StartQuery"] = "false"
    assert r.check(unflagged, MODEL) == ["StartQuery carries no readOnly flag"]


def test_the_verification_reports_a_flag_the_reference_does_not_give():
    assert r.verify(built(), REFERENCE) == []
    changed = built()
    changed["readOnly"]["StartQuery"] = True
    assert r.verify(changed, REFERENCE) == [
        "StartQuery is vendored readOnly True, the service reference gives False"]


def test_the_vendored_file_is_botocores_operations():
    data, _ = r.resolve_botocore_data(None)
    assert r.check(json.loads(r.OUTPUT.read_text(encoding="utf-8")), r.load_model(data, r.MODEL)) == []
