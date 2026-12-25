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
    "scheduler": {"Actions": [keyed("TagResource", tagging=True)]},
}


def test_the_request_keys_of_each_tagging_only_action_and_of_each_type_listing_any_are_copied():
    found = f.request_keys(KEYED)
    # Tagging-only actions, one that lists none among them; not another action listing request-tag keys (CreateBucket).
    assert found["actions"] == {"s3:TagResource": [REQUEST_TAG, TAG_KEYS], "s3:UntagResource": [TAG_KEYS],
                                "scheduler:TagResource": []}
    # Only the types listing a request-tag key, each with those, in the table's order.
    assert found["types"] == {"s3": {"accessgrant": [REQUEST_TAG, TAG_KEYS]}}


@pytest.fixture
def served(monkeypatch, tmp_path):
    """The Service Reference of `KEYED`'s namespaces, with the tables that name them: those with an action a vendored
    source gives a side that are mapped. SQS is mapped and has none, and Wickr has one and is not mapped, so a read of
    either fails."""
    for name, table in {
            "REQUEST_RESOURCES": {"arnFormats": {"s3": {}, "scheduler": {}, "sqs": {}}},
            "PERMISSIONS": {"operations": [{"side": "tag", "example": {"permissions": ["tag:TagResources",
                                                                                       "s3:TagResource"]}}]},
            "SMITHY": {"operations": [{"side": "tag", "member": "tagApi", "default": "TagResource"}],
                       "services": [{"namespace": "scheduler", "tagEnabled": {}},
                                    {"namespace": "wickr", "tagEnabled": {}}]}}.items():
        path = tmp_path / f"{name}.json"
        path.write_text(json.dumps(table))
        monkeypatch.setattr(f, name, path)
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


def test_only_the_mapped_namespaces_with_an_action_on_a_side_are_read(served):
    assert set(f.read_all(served.__getitem__)) == set(served)
    built = f.build(served.__getitem__)
    assert {field: built[field] for field in f.FIELDS} == f.request_keys(KEYED)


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
    named = {entry[side] for entries in table["namespaces"].values() for entry in entries.values()
             for side in ("tag", "untag") if side in entry}
    assert named <= set(vendored["actions"])
    assert {action.split(":", 1)[0] for action in vendored["actions"]} == set(f.namespaces())
    assert vendored["actions"]["transfer:UntagResource"] == [TAG_KEYS]
