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


def exceptions(*items: dict) -> dict:
    return {"s3": {"items": list(items)}}


def test_an_access_point_policy_takes_the_origins_and_the_set_keys_its_page_lists():
    found = r.access_point_policies({**source(), "accessPointExceptions": exceptions(
        {"text": "An access point that has a VPC network origin is always considered non-public", "keys": [],
         "nonPublicOrigin": "VPC"},
        {"text": "An access point policy that grants access to a set of access points using s3:DataAccessPointArn",
         "keys": ["s3:DataAccessPointArn"], "publicSet": ["s3:DataAccessPointArn"]})},
        r.trusted_keys(source(), MEASURED))
    assert found == {"s3": {"nonPublicNetworkOrigins": ["VPC"], "publicSetKeys": ["s3:DataAccessPointArn"]}}
    assert r.access_point_policies(source(), r.trusted_keys(source(), MEASURED)) == {}


def test_a_set_key_the_service_does_not_trust_is_refused():
    with pytest.raises(ValueError, match="a set of access points but trusts no such key"):
        r.access_point_policies({**source(), "accessPointExceptions": exceptions(
            {"text": "...", "keys": ["s3:DataAccessPointAccount"], "publicSet": ["s3:DataAccessPointAccount"]})},
            r.trusted_keys(source(), MEASURED))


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


def operation(method: str, uri: str) -> dict:
    return {"http": {"method": method, "requestUri": uri}}


def documented(*paragraphs: str) -> dict:
    return {"shape": "Setting", "documentation": "".join(f"<p>{paragraph}</p>" for paragraph in paragraphs)}


# botocore's two models documenting the settings, as the S3 and S3 Control models do: their old REST names included.
MODELS = {"s3": {
    "s3": {"operations": {"CreateBucket": operation("PUT", "/{Bucket}"),
                          "PutBucketAcl": operation("PUT", "/{Bucket}?acl"),
                          "PutObject": operation("PUT", "/{Bucket}/{Key+}"),
                          "PutObjectAcl": operation("PUT", "/{Bucket}/{Key+}?acl"),
                          "PutBucketPolicy": operation("PUT", "/{Bucket}?policy"),
                          "CopyObject": operation("PUT", "/{Bucket}/{Key+}"),
                          "GetBucketAcl": operation("GET", "/{Bucket}?acl"),
                          "GetObjectAcl": operation("GET", "/{Bucket}/{Key+}?acl")},
           "shapes": {"PublicAccessBlockConfiguration": {"members": {
               "BlockPublicAcls": documented("Specifies whether Amazon S3 should block public access control lists "
                                             "(ACLs) for this bucket. Setting this element to <code>TRUE</code> causes "
                                             "the following behavior:",
                                             "PUT Bucket ACL and PUT Object ACL calls fail if the specified ACL is "
                                             "public."),
               "BlockPublicPolicy": documented("Setting this element to <code>TRUE</code> causes Amazon S3 to reject "
                                               "calls to PUT Bucket policy if the specified bucket policy allows "
                                               "public access.")}}}},
    "s3control": {"operations": {"PutAccessPointPolicy": operation("PUT", "/v20180820/accesspoint/{name}/policy")},
                  "shapes": {}},
}}


def settings() -> dict:
    return {"rows": [
        {"setting": "BlockPublicAcls", "sentences": [
            {"text": "...", "operations": ["PutObject"]},
            {"text": "...", "operations": ["PUT Bucket"], "level": "account"},
            {"text": "...", "passthrough": True}]},
        {"setting": "IgnorePublicAcls", "sentences": [
            {"text": "...", "allows": ["PutObject"],
             "opposedTo": {"setting": "BlockPublicAcls", "rejects": ["PutObject"]}},
            {"text": "...", "passthrough": True}]},
        {"setting": "BlockPublicPolicy", "sentences": [
            {"text": "...", "operations": ["PutAccessPointPolicy"], "level": "bucket",
             "scope": "for all of the bucket's same-account access points"},
            {"text": "...", "operations": ["PutAccessPointPolicy", "PutBucketPolicy"], "level": "access point",
             "scope": "that are made through the access point"}]}],
        "effective": [{"text": "...", "operations": ["GetBucketAcl", "GetObjectAcl"],
                       "settings": ["IgnorePublicAcls"]}]}


EMULATOR = {"refuses": {"BlockPublicAcls": {"s3": ["copy_object.rs", "put_object.rs"], "s3control": []},
                        "BlockPublicPolicy": {"s3": ["put_bucket_policy.rs"],
                                              "s3control": ["put_access_point_policy.rs"]}}}


PUBLIC_ACLS = {"page": "...", "text": "...", "groups": ["AllUsers", "AuthenticatedUsers"],
               "predefinedGroups": {"page": "...", "uris": ["http://acs.amazonaws.com/groups/global/AuthenticatedUsers",
                                                            "http://acs.amazonaws.com/groups/global/AllUsers",
                                                            "http://acs.amazonaws.com/groups/s3/LogDelivery"]}}


def settings_source(table: dict | None = None, emulated: dict | None = None, public_acls: dict | None = None) -> dict:
    return {**source(), "settings": {"s3": table or settings()}, "emulator": {"s3": emulated or EMULATOR},
            "publicAcls": {"s3": public_acls or PUBLIC_ACLS}}


def test_a_name_is_the_operation_it_spells_its_words_joined_or_its_route_on_the_resource():
    models = MODELS["s3"]
    assert r.operation_named(models, "PutObject") == "PutObject"
    assert r.operation_named(models, "PUT Bucket ACL") == "PutBucketAcl"
    assert r.operation_named(models, "PUT Bucket") == "CreateBucket"
    with pytest.raises(ValueError, match="no one operation"):
        r.operation_named(models, "GET Bucket")


def test_each_setting_refuses_what_botocore_the_table_and_the_emulator_say_in_the_scope_they_say_it():
    found = r.block_public_access(settings_source(), MODELS)["s3"]
    assert found["settings"] == {
        "BlockPublicAcls": {"passthrough": True, "refuses": {
            "CopyObject": [{}], "CreateBucket": [{}], "PutBucketAcl": [{}], "PutObject": [{}], "PutObjectAcl": [{}]}},
        "BlockPublicPolicy": {"passthrough": False, "refuses": {
            "PutAccessPointPolicy": [{}, {"scope": "for all of the bucket's same-account access points"},
                                     {"scope": "that are made through the access point"}],
            "PutBucketPolicy": [{}, {"scope": "that are made through the access point"}]}}}
    assert found["effectivePermissions"] == {"IgnorePublicAcls": ["GetBucketAcl", "GetObjectAcl"]}


def test_a_call_two_settings_are_said_to_refuse_is_refused():
    table = settings()
    table["rows"][2]["sentences"][1]["operations"] = ["PutAccessPointPolicy", "PutObject"]
    with pytest.raises(ValueError, match="each said to refuse one call"):
        r.block_public_access(settings_source(table), MODELS)


def test_the_grantees_making_an_acl_public_are_the_uris_of_the_groups_the_sentence_names():
    found = r.block_public_access(settings_source(), MODELS)["s3"]
    assert found["publicAclGrantees"] == ["http://acs.amazonaws.com/groups/global/AllUsers",
                                          "http://acs.amazonaws.com/groups/global/AuthenticatedUsers"]


def test_a_group_the_list_of_predefined_groups_gives_no_one_uri_is_refused():
    unlisted = {**PUBLIC_ACLS, "groups": ["AllUsers", "EveryoneElse"]}
    with pytest.raises(ValueError, match="gives EveryoneElse 0 URIs, not one"):
        r.block_public_access(settings_source(public_acls=unlisted), MODELS)


def test_a_setting_said_to_reject_a_call_the_table_never_has_it_refuse_is_refused():
    table = settings()
    table["rows"][1]["sentences"][0]["opposedTo"]["rejects"] = ["PutObjectAcl"]
    del table["rows"][0]["sentences"][0]
    with pytest.raises(ValueError, match="rejects PutObjectAcl but names no such call"):
        r.block_public_access(settings_source(table), MODELS)


def test_an_emulator_handler_no_operation_of_its_model_names_is_refused():
    emulated = {"refuses": {"BlockPublicAcls": {"s3": ["put_object_tagging.rs"]}}}
    with pytest.raises(ValueError, match="0 operations named put_object_tagging.rs"):
        r.block_public_access(settings_source(emulated=emulated), MODELS)


def test_a_refusal_the_emulator_words_with_a_constant_is_that_message_for_the_handlers_operation():
    worded = "public ACLs are prevented by the BlockPublicAcls setting in S3 Block Public Access."
    emulated = {**EMULATOR, "messages": {"BlockPublicAcls": {"s3": {"copy_object.rs": worded}}}}
    found = r.block_public_access(settings_source(emulated=emulated), MODELS)["s3"]["settings"]
    assert found["BlockPublicAcls"]["messages"] == {"CopyObject": worded}
    assert "messages" not in found["BlockPublicPolicy"]
    unrefused = {**EMULATOR, "messages": {"BlockPublicPolicy": {"s3": {"copy_object.rs": worded}}}}
    with pytest.raises(ValueError, match="which it does not say refuses the setting"):
        r.block_public_access(settings_source(emulated=unrefused), MODELS)


def test_effective_permissions_said_of_more_than_one_setting_are_refused():
    table = settings()
    table["effective"][0]["settings"] = ["IgnorePublicAcls", "BlockPublicAcls"]
    with pytest.raises(ValueError, match="not one setting"):
        r.block_public_access(settings_source(table), MODELS)


def test_the_check_reads_past_where_botocore_was_found(tmp_path):
    output = tmp_path / "public-access-trusted-keys.json"
    assert r.main(["--output", str(output)]) == 0
    file = json.loads(output.read_text(encoding="utf-8"))
    file["_source"]["botocore"] = "botocore 1.45.5 (installed package)"
    output.write_text(json.dumps(file, indent=2) + "\n", encoding="utf-8")
    assert r.main(["--check", "--output", str(output)]) == 0
