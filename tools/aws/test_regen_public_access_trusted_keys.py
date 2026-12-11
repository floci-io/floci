#!/usr/bin/env python3
"""Tests for regen_public_access_trusted_keys.py."""
from __future__ import annotations

import json

import pytest

import regen_public_access_trusted_keys as r


def source() -> dict:
    return {
        "_source": {"pages": ["https://docs.aws.amazon.com/page.html"]},
        "lists": {
            "s3": {"items": [
                {"text": "An AWS principal (e.g. aws:PrincipalOrgID)", "keys": ["aws:PrincipalOrgID"]},
                {"text": "aws:SourceOwner", "keys": ["aws:SourceOwner"]},
                {"text": "s3:DataAccessPointArn", "keys": ["s3:DataAccessPointArn"],
                 "fixedAccount": "this value can contain a wildcard ..., as long as the account ID is fixed."}]},
            "dsql": {"items": [{"text": "aws:UserId", "keys": ["aws:UserId"]}]},
        },
        "named": {"s3": [{"keys": ["aws:PrincipalOrgID", "aws:PrincipalArn"]}]},
        "dataTypes": {
            "aws:PrincipalOrgID": {"type": "String"}, "aws:PrincipalArn": {"type": "ARN"},
            "s3:DataAccessPointArn": {"type": "ARN"}, "aws:UserId": {"type": "String"},
            "aws:SourceIp": {"type": "IP address"},
        },
    }


MEASURED = {
    "dsql": {"keys": ["aws:SourceIp"], "recorded": "PutClusterPolicy kept it."},
    "s3": {"fixedAccount": ["aws:PrincipalArn"], "recorded": "GetBucketPolicyStatus answered false."},
}


def test_a_service_trusts_its_list_its_named_keys_and_what_was_measured():
    keys = r.trusted_keys(source(), MEASURED)
    assert sorted(keys["s3"]) == ["aws:PrincipalArn", "aws:PrincipalOrgID", "aws:SourceOwner", "s3:DataAccessPointArn"]
    assert keys["dsql"] == {"aws:SourceIp": {"type": "IP address"}, "aws:UserId": {"type": "String"}}


def test_a_key_gets_the_type_aws_gives_it_and_none_when_aws_gives_none():
    keys = r.trusted_keys(source(), MEASURED)["s3"]
    assert keys["aws:PrincipalOrgID"] == {"type": "String"}
    assert keys["aws:SourceOwner"] == {}


def test_the_fixed_account_allowance_comes_from_the_page_or_a_measurement():
    keys = r.trusted_keys(source(), MEASURED)["s3"]
    assert keys["s3:DataAccessPointArn"] == {"type": "ARN", "fixedAccount": True}
    assert keys["aws:PrincipalArn"] == {"type": "ARN", "fixedAccount": True}
    assert "fixedAccount" not in r.trusted_keys(source(), {})["s3"]["aws:PrincipalArn"]


def test_an_allowance_for_a_key_the_service_does_not_trust_is_refused():
    with pytest.raises(ValueError, match="trusts no such key"):
        r.trusted_keys(source(), {"dsql": {"fixedAccount": ["aws:PrincipalArn"], "recorded": "x"}})


def test_the_check_fails_when_the_file_is_not_what_its_sources_give(tmp_path):
    output = tmp_path / "public-access-trusted-keys.json"
    assert r.main(["--output", str(output)]) == 0
    assert r.main(["--check", "--output", str(output)]) == 0
    file = json.loads(output.read_text(encoding="utf-8"))
    file["services"]["s3"]["aws:PrincipalOrgPaths"] = {"type": "String (list)"}
    output.write_text(json.dumps(file, indent=2) + "\n", encoding="utf-8")
    assert r.main(["--check", "--output", str(output)]) == 1


def test_the_committed_file_is_what_its_sources_give():
    assert r.main(["--check"]) == 0
