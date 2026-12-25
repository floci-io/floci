#!/usr/bin/env python3
"""Tests for fetch_tagging_api_request_keys.py, on Service Reference documents in AWS's shape."""
from __future__ import annotations

import json

import pytest

import fetch_tagging_api_request_keys as f
import vendored_sources

REQUEST_TAG, TAG_KEYS = f.REQUEST_TAG_KEYS


def keyed(name: str, *keys: str, tagging: bool = False) -> dict:
    return {"Name": name, "Annotations": {"Properties": {"IsTaggingOnly": tagging}}, "ActionConditionKeys": list(keys)}


KEYED = {
    "s3": {"Actions": [keyed("TagResource", REQUEST_TAG, TAG_KEYS, "s3:Other", tagging=True),
                       keyed("UntagResource", TAG_KEYS, tagging=True), keyed("GetBucketTagging"),
                       keyed("CreateBucket", REQUEST_TAG, TAG_KEYS)],
           "Resources": [{"Name": "bucket", "ConditionKeys": ["aws:ResourceTag/${TagKey}"]},
                         {"Name": "accessgrant", "ConditionKeys": [TAG_KEYS, REQUEST_TAG]}]},
    "apigateway": {"Actions": [keyed("PUT", REQUEST_TAG, TAG_KEYS), keyed("GET")]},
}


def test_the_request_keys_of_each_action_the_tagging_table_may_name_and_of_each_type_listing_any_are_copied():
    found = f.request_keys(KEYED, {"s3:GetBucketTagging"}, {"apigateway"})
    # Tagging-only actions, an action a type also needs (with none), and every action of a namespace authorized by
    # method; not another action listing request-tag keys (CreateBucket).
    assert found["actions"] == {"apigateway:GET": [], "apigateway:PUT": [REQUEST_TAG, TAG_KEYS],
                                "s3:GetBucketTagging": [], "s3:TagResource": [REQUEST_TAG, TAG_KEYS],
                                "s3:UntagResource": [TAG_KEYS]}
    # Only the types listing a request-tag key, each with those, in the table's order.
    assert found["types"] == {"s3": {"accessgrant": [REQUEST_TAG, TAG_KEYS]}}


@pytest.mark.parametrize("also, refusal", [
    ({"s3:GetBucketPolicy"}, "lists no s3:GetBucketPolicy"),
    ({"glue:GetConnection"}, "namespaces this file does not read"),
])
def test_an_action_a_type_also_needs_that_the_reference_does_not_give_is_refused(also, refusal):
    with pytest.raises(ValueError, match=refusal):
        f.request_keys(KEYED, also, set())


@pytest.fixture
def served(monkeypatch, tmp_path):
    """The Service Reference of `KEYED`'s namespaces, with the request resources table that maps them and the vendored
    sources naming what a type also needs."""
    table, authorized, permissions, exceptions = (tmp_path / name for name in (
        "table.json", "authorized.json", "permissions.json", "exceptions.json"))
    table.write_text(json.dumps({"arnFormats": {
        "s3": {"bucket": "arn:${Partition}:s3:::${BucketName}"},
        "apigateway": {"Tags": "arn:${Partition}:apigateway:${Region}::/tags/${Tag}"}}}))
    authorized.write_text(json.dumps({"authorizedByMethod": {"apigateway": ["TagResource", "UntagResource"]}}))
    permissions.write_text(json.dumps({"operations": [{"also": [{"action": "s3:GetBucketTagging"}]}]}))
    exceptions.write_text(json.dumps({"exceptions": [{"kind": "also", "action": "apigateway:PUT"},
                                                     {"kind": "anyOf", "actions": ["s3:NotRead"]}]}))
    monkeypatch.setattr(f, "REQUEST_RESOURCES", table)
    monkeypatch.setattr(f, "AUTHORIZED_ACTIONS", authorized)
    monkeypatch.setattr(f, "PERMISSIONS", permissions)
    monkeypatch.setattr(f, "EXCEPTIONS", exceptions)
    return {f.SERVICE.format(namespace=namespace): json.dumps(document) for namespace, document in KEYED.items()}


def test_the_request_tag_keys_are_the_ones_the_global_condition_key_table_gives(tmp_path):
    table = tmp_path / "global.json"
    table.write_text(json.dumps({"keys": {
        "aws:SourceArn": {"valueFrom": "sourceArn"},
        "aws:RequestTag/tag-key": {"valueFrom": "requestTag", "tagKeyPrefix": "aws:RequestTag/"},
        "aws:TagKeys": {"valueFrom": "requestTagKeys"}}}))
    assert f.request_tag_keys(table) == ("aws:RequestTag/${TagKey}", "aws:TagKeys")
    table.write_text(json.dumps({"keys": {
        "aws:RequestTag/tag-key": {"valueFrom": "requestTag", "tagKeyPrefix": "aws:Tag/"},
        "aws:TagList": {"valueFrom": "requestTagKeys"}}}))
    assert f.request_tag_keys(table) == ("aws:Tag/${TagKey}", "aws:TagList")
    assert f.REQUEST_TAG_KEYS == f.request_tag_keys()


def test_the_namespaces_authorized_by_method_are_the_authorized_actions_tables(served):
    assert f.method_namespaces() == {"apigateway"}
    assert "s3" not in f.method_namespaces()


def test_the_namespaces_and_the_actions_a_type_also_needs_come_from_the_vendored_files(served):
    built = f.build(served.__getitem__)
    assert {field: built[field] for field in f.FIELDS} == f.request_keys(KEYED, {"s3:GetBucketTagging"},
                                                                         {"apigateway"})


def test_verify_fails_once_the_reference_lists_another_key(served, monkeypatch, tmp_path, capsys):
    output = tmp_path / "tools/aws/sources/tagging-api-request-keys.json"
    output.parent.mkdir(parents=True)
    monkeypatch.setattr(f, "OUTPUT", output)
    monkeypatch.setattr(vendored_sources, "REPO_ROOT", tmp_path)
    assert f.main([], fetch=served.__getitem__) == 0
    assert f.main(["--verify"], fetch=served.__getitem__) == 0
    url = f.SERVICE.format(namespace="s3")
    changed = {**served, url: served[url].replace('"s3:Other"', '"s3:Another"')}
    assert f.main(["--verify"], fetch=changed.__getitem__) == 0  # no request-tag key
    changed = {**served, url: served[url].replace(json.dumps(REQUEST_TAG) + ", ", "", 1)}
    assert f.main(["--verify"], fetch=changed.__getitem__) == 1
    assert "no longer matches the Service Reference" in capsys.readouterr().err


def test_the_vendored_file_holds_the_request_keys_of_every_action_the_tagging_table_names():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    table = json.loads((f.REPO_ROOT / "src/main/resources/aws/iam-tagging-api-actions.json").read_text("utf-8"))
    named = {action for entries in table["namespaces"].values() for entry in entries.values()
             for action in [*entry["tag"], *entry["untag"], *(a for side in (entry.get("also") or {}).values()
                                                              for a in side)]}
    assert named <= set(vendored["actions"])
    assert vendored["actions"]["kinesisvideo:UntagStream"] == [TAG_KEYS]
