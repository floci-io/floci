"""The S3 actions a bucket policy may name: those acting on a bucket or an object."""
import json
import subprocess

import pytest

from regen_s3_bucket_policy_actions import OUTPUT, bucket_actions, validate


def test_only_actions_on_a_bucket_or_an_object_are_kept():
    reference = {"Name": "s3", "Actions": [
        {"Name": "ListBucket", "Resources": [{"Name": "accesspoint"}, {"Name": "bucket"}]},
        {"Name": "GetObject", "Resources": [{"Name": "accesspointobject"}, {"Name": "object"}]},
        {"Name": "TagResource", "Resources": [{"Name": "accessgrant"}, {"Name": "bucket"}]},
        {"Name": "ListAllMyBuckets"},
        {"Name": "CreateAccessPoint", "Resources": [{"Name": "accesspoint"}]},
        {"Name": "DescribeJob", "Resources": [{"Name": "job"}]}]}
    assert bucket_actions(reference) == ["s3:GetObject", "s3:ListBucket", "s3:TagResource"]


def test_the_vendored_table_holds_bucket_and_object_actions_alone():
    document = json.loads(OUTPUT.read_text())
    assert validate(document) == []
    assert set(document) == {"_source", "actions"}
    actions = set(document["actions"])
    assert {"s3:GetObject", "s3:ListBucket", "s3:PutBucketPolicy", "s3:TagResource"} <= actions
    assert actions.isdisjoint({"s3:ListAllMyBuckets", "s3:CreateJob", "s3:CreateAccessPoint", "s3:DescribeJob"})


def test_a_malformed_table_is_refused():
    assert validate({"actions": []}) == ["actions is missing or empty"]
    assert validate({"actions": ["sqs:SendMessage"]}) == ["'sqs:SendMessage' is not an s3 action name"]
    assert validate({"actions": ["s3:PutObject", "s3:GetObject"]}) == ["actions are not sorted and unique"]
    assert validate({"actions": ["s3:GetObject", "s3:GetObject"]}) == ["actions are not sorted and unique"]


@pytest.mark.parametrize("changed", [
    "src/main/resources/aws/s3-bucket-policy-actions.json",
    "tools/aws/regen_s3_bucket_policy_actions.py",
    "tools/aws/test_regen_s3_bucket_policy_actions.py",
    "",
])
def test_aggregate_gate_checks_the_table(tmp_path, changed):
    result = run_aggregate_gate(tmp_path, changed)
    assert "checked:s3-bucket-policy-actions-verify" in result.stdout
    assert result.returncode != 0
    assert "the S3 bucket policy action table" in result.stdout


@pytest.mark.parametrize("changed", [
    "docs/services/s3.md",
    "src/main/resources/aws/s3control-tag-condition-keys.json",
    "src/main/resources/aws/s3-bucket-policy-actions.json.bak",
])
def test_aggregate_gate_does_not_check_the_table_for_unrelated_files(tmp_path, changed):
    result = run_aggregate_gate(tmp_path, changed)
    assert "checked:s3-bucket-policy-actions-verify" not in result.stdout


def run_aggregate_gate(tmp_path, changed):
    recursive_make = tmp_path / "check-gate"
    recursive_make.write_text(
        '#!/bin/sh\nprintf "checked:%s\\n" "$2"\n[ "$2" != s3-bucket-policy-actions-verify ]\n')
    recursive_make.chmod(0o700)
    return subprocess.run(
        ["make", "--no-print-directory", "iam-data-verify", "CHANGED=" + changed,
         "MAKE=" + str(recursive_make)],
        cwd=OUTPUT.parents[4], capture_output=True, text=True, check=False)
