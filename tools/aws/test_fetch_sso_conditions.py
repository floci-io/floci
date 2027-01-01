#!/usr/bin/env python3
"""Tests for fetch_sso_conditions.py, on a page in AWS's markup and a model in botocore's."""
from __future__ import annotations

import json

import pytest

import fetch_sso_conditions as f

ROWS = {
    "aws:ResourceTag/${TagKey}": "Filters access by the tags associated with the resource",
    "sso:ApplicationAccount": "Filters access by the account which creates the application. This condition key is "
                              "not supported for customer managed SAML applications",
    "sso:PrimaryRegion": "Filters access by the primary region of the IAM Identity Center instance",
    "sso:VpceAccessRequired": "Filters access by whether the network configuration that results from the operation "
                              "requires requests to the IAM Identity Center instance to arrive through a VPC endpoint",
    "sso:Unmodeled": "Filters access by the unmodeled thing of the IAM Identity Center instance"}
MODEL = {"shapes": {
    "InstanceMetadata": {"type": "structure", "members": {"PrimaryRegion": {"shape": "String"}}},
    "Application": {"type": "structure", "members": {"ApplicationAccount": {"shape": "String"}}},
    "NetworkConfigurationInfo": {"type": "structure", "members": {"VpceAccessRequired": {"shape": "Boolean"}}},
    "String": {"type": "string"}, "Boolean": {"type": "boolean"}}}


def page(rows: dict[str, str]) -> str:
    """The page's table of actions, whose dependent actions name keys of the namespace too, and its table of keys."""
    actions = ('<table id="d0e2"><thead><tr><th>Actions</th><th>Description</th><th>Resource types (*required)</th>'
               '<th>Condition keys</th><th>Dependent actions</th></tr></thead><tr><td><p>'
               '<a href="#a">sso:PutPermissionsPolicy</a></p></td><td><p></p></td><td><p></p></td></tr></table>')
    keys = "".join(f'<tr><td tabindex="-1"><a id="{key}">{key}</a></td><td tabindex="-1">{row}</td>'
                   f'<td tabindex="-1">String</td></tr>' for key, row in rows.items())
    return (f'<html><body>{actions}<table id="d0e3"><thead><tr><th>Condition keys</th><th>Description</th>'
            f'<th>Type</th></tr></thead>{keys}</table></body></html>')


def test_every_key_of_the_table_is_copied_with_the_member_botocore_names_as_it_and_what_the_row_says_it_is_of():
    built = f.build(page(ROWS), MODEL)
    assert built["keys"] == [
        # The row names its member in other words: no holder.
        {"key": "sso:ApplicationAccount", "member": "ApplicationAccount", "row": ROWS["sso:ApplicationAccount"]},
        {"key": "sso:PrimaryRegion", "member": "PrimaryRegion", "holder": "IAM Identity Center instance",
         "row": ROWS["sso:PrimaryRegion"]},
        # A key botocore names no member as is copied, with no member.
        {"key": "sso:Unmodeled", "row": ROWS["sso:Unmodeled"]},
        {"key": "sso:VpceAccessRequired", "member": "VpceAccessRequired", "row": ROWS["sso:VpceAccessRequired"]}]
    assert built["_source"]["page"] == f.PAGE


def test_words_naming_another_member_give_no_holder():
    rows = {"sso:PrimaryRegion": "Filters access by the home region of the IAM Identity Center instance"}
    assert f.build(page(rows), MODEL)["keys"] == [
        {"key": "sso:PrimaryRegion", "member": "PrimaryRegion", "row": rows["sso:PrimaryRegion"]}]


def test_a_page_with_no_table_of_keys_or_a_model_naming_no_member_as_a_key_stops_the_build():
    with pytest.raises(ValueError, match="no table of IAM Identity Center condition keys"):
        f.build("<html><table><tr><th>Actions</th></tr></table></html>", MODEL)
    with pytest.raises(ValueError, match="names no member as a key"):
        f.build(page(ROWS), {"shapes": {}})


def test_verify_compares_the_keys_and_the_vendored_file_holds_the_primary_region_of_the_instance(monkeypatch):
    monkeypatch.setattr(f, "sso_model", lambda: MODEL)
    built = f.build(page(ROWS), MODEL)
    assert not f.stale({**built, "_source": {"retrieved": "1999-01-01"}}, page(ROWS))
    assert f.stale(built, page({**ROWS, "sso:PrimaryRegion": "Filters access by the primary region"}))
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    assert {"key": "sso:PrimaryRegion", "member": "PrimaryRegion", "holder": "IAM Identity Center instance",
            "row": ROWS["sso:PrimaryRegion"]} in vendored["keys"]


@pytest.mark.parametrize("name, said", [("PrimaryRegion", "primary region"), ("VpceAccessRequired",
                                                                             "vpce access required"),
                                        ("ARN", "arn"), ("DBName", "db name")])
def test_a_members_name_in_words(name, said):
    assert f.words(name) == said
