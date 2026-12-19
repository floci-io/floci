"""The actions of the S3 Control tag condition key table, those that take s3:ResourceAccount or
s3:ExistingObjectTag/<key>."""
import json
import subprocess

import pytest

from regen_s3control_tag_condition_keys import OUTPUT, action_keys, validate


def test_only_the_resource_account_key_is_kept_from_the_action_and_its_resources():
    reference = {"Name": "s3", "Resources": [{"Name": "job", "ConditionKeys": ["aws:RequestTag/${TagKey}", "s3:JobSuspendedCause", "s3:ResourceAccount"]}],
                 "Actions": [{"Name": "TagResource", "ActionConditionKeys": ["aws:TagKeys", "s3:authType"]},
                             {"Name": "PutJobTagging", "Resources": [{"Name": "job"}]},
                             {"Name": "ListAccessPoints", "ActionConditionKeys": ["s3:authType"]}]}
    assert action_keys(reference) == {"s3:PutJobTagging": ["s3:ResourceAccount"]}


def test_the_existing_object_tag_key_is_kept_beside_the_resource_account_key():
    reference = {"Name": "s3", "Resources": [{"Name": "object", "ConditionKeys": ["s3:ResourceAccount"]}],
                 "Actions": [{"Name": "GetObject", "ActionConditionKeys": ["s3:ExistingObjectTag/<key>"],
                              "Resources": [{"Name": "object"}]},
                             {"Name": "GetObjectAttributes", "ActionConditionKeys": ["s3:ExistingObjectTag/<key>"]},
                             {"Name": "PutObject", "ActionConditionKeys": ["s3:RequestObjectTag/<key>"]}]}
    assert action_keys(reference) == {"s3:GetObject": ["s3:ResourceAccount", "s3:ExistingObjectTag/<key>"],
                                      "s3:GetObjectAttributes": ["s3:ExistingObjectTag/<key>"]}


def test_the_vendored_table_holds_the_two_keys_alone():
    document = json.loads(OUTPUT.read_text())
    assert validate(document) == []
    assert set(document) == {"_source", "actions"}
    assert document["actions"]["s3:GetObject"] == ["s3:ResourceAccount", "s3:ExistingObjectTag/<key>"]
    assert document["actions"]["s3:TagResource"] == ["s3:ResourceAccount"]
    assert "s3:PutAccessPointPublicAccessBlock" not in document["actions"]


def test_a_table_with_another_key_is_refused():
    assert validate({"actions": {"s3:TagResource": ["aws:TagKeys"]}}) == [
        "s3:TagResource lists a key other than s3:ResourceAccount or s3:ExistingObjectTag/<key>"]
    assert validate({"actions": {}}) == ["actions is missing or empty"]


@pytest.mark.parametrize("changed", [
    "src/main/resources/aws/s3control-tag-condition-keys.json",
    "tools/aws/regen_s3control_tag_condition_keys.py",
    "tools/aws/test_regen_s3control_tag_condition_keys.py",
    "tools/aws/regen_iam_tag_on_create.py",
    "",
])
def test_aggregate_gate_checks_the_table_and_its_imports(tmp_path, changed):
    result = run_aggregate_gate(tmp_path, changed, fail=True)
    assert "checked:s3control-tag-condition-keys-verify" in result.stdout
    assert result.returncode != 0
    assert "the S3 Control tag condition key table" in result.stdout


@pytest.mark.parametrize("changed", [
    "docs/services/s3.md",
    "src/main/resources/aws/dynamodb-condition-keys.json",
    "src/main/resources/aws/s3control-tag-condition-keys.json.bak",
])
def test_aggregate_gate_does_not_check_the_table_for_unrelated_files(tmp_path, changed):
    result = run_aggregate_gate(tmp_path, changed, fail=True)
    assert "checked:s3control-tag-condition-keys-verify" not in result.stdout
    assert result.returncode == 0


def run_aggregate_gate(tmp_path, changed, fail):
    recursive_make = tmp_path / "check-gate"
    recursive_make.write_text(
        '#!/bin/sh\nprintf "checked:%s\\n" "$2"\n'
        + ('[ "$2" != s3control-tag-condition-keys-verify ]\n' if fail else 'exit 0\n'))
    recursive_make.chmod(0o700)
    return subprocess.run(
        ["make", "--no-print-directory", "iam-data-verify", "CHANGED=" + changed,
         "MAKE=" + str(recursive_make)],
        cwd=OUTPUT.parents[4], capture_output=True, text=True, check=False)


def test_resource_account_only_action_and_resource_coverage():
    reference = {"Name": "s3", "Resources": [
        {"Name": "object", "ConditionKeys": ["s3:ResourceAccount"]}], "Actions": [
        {"Name": "GetObject", "Resources": [{"Name": "object"}]},
        {"Name": "ListBucket", "ActionConditionKeys": ["s3:ResourceAccount"]},
        {"Name": "PutAccessPointPublicAccessBlock"}]}
    assert action_keys(reference) == {
        "s3:GetObject": ["s3:ResourceAccount"], "s3:ListBucket": ["s3:ResourceAccount"]}
