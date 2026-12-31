"""The actions of the S3 Control tag condition key table, those that take an S3 key the S3 user guide equates with a
global key (s3:ResourceAccount), an S3 key AWS's pages say holds how the request was signed or sent (s3:authType and
the rest), or s3:ExistingObjectTag/<key>."""
import json
import subprocess

import pytest

from regen_s3control_tag_condition_keys import (OUTPUT, action_keys, equated_keys, existing_object_tag, signing_keys,
                                                validate)

SIGNING = {"s3:authType": {"valueFrom": "authenticationMethod", "values": {"queryString": "REST-QUERY-STRING"}}}
EXISTING = {"key": "s3:ExistingObjectTag/<key>", "prefix": "s3:ExistingObjectTag/", "onOverwriteOrDelete": False}


def test_only_the_resource_account_key_is_kept_from_the_action_and_its_resources():
    reference = {"Name": "s3", "Resources": [{"Name": "job", "ConditionKeys": ["aws:RequestTag/${TagKey}", "s3:JobSuspendedCause", "s3:ResourceAccount"]}],
                 "Actions": [{"Name": "TagResource", "ActionConditionKeys": ["aws:TagKeys", "s3:authType"]},
                             {"Name": "PutJobTagging", "Resources": [{"Name": "job"}]},
                             {"Name": "ListAccessPoints", "ActionConditionKeys": ["s3:authType"]}]}
    assert action_keys(reference, signing={}) == {"s3:PutJobTagging": ["s3:ResourceAccount"]}


def test_a_signing_key_is_kept_where_the_action_takes_it():
    reference = {"Name": "s3", "Resources": [{"Name": "object", "ConditionKeys": ["s3:ResourceAccount"]}],
                 "Actions": [{"Name": "GetObject", "ActionConditionKeys": ["s3:authType", "s3:signatureAge"],
                              "Resources": [{"Name": "object"}]},
                             {"Name": "ListAccessPoints", "ActionConditionKeys": ["s3:authType"]},
                             {"Name": "PutAccessPointPublicAccessBlock"}]}
    assert action_keys(reference, signing=SIGNING) == {"s3:GetObject": ["s3:ResourceAccount", "s3:authType"],
                                                       "s3:ListAccessPoints": ["s3:authType"]}


def test_the_signing_keys_come_from_the_pages_of_the_namespace():
    source = {"keys": [{"key": "s3:authType", "valueFrom": "authenticationMethod",
                        "values": {"postForm": "POST"}, "sentences": ["POST is the s3:authType value for POST"]},
                       {"key": "s3express:authType", "valueFrom": "authenticationMethod",
                        "values": {"postForm": "POST"}, "sentences": []}]}
    assert signing_keys(source) == {"s3:authType": {"valueFrom": "authenticationMethod",
                                                    "values": {"postForm": "POST"}}}


def test_the_existing_object_tag_key_is_kept_beside_the_resource_account_key():
    reference = {"Name": "s3", "Resources": [{"Name": "object", "ConditionKeys": ["s3:ResourceAccount"]}],
                 "Actions": [{"Name": "GetObject", "ActionConditionKeys": ["s3:ExistingObjectTag/<key>"],
                              "Resources": [{"Name": "object"}]},
                             {"Name": "GetObjectAttributes", "ActionConditionKeys": ["s3:ExistingObjectTag/<key>"]},
                             {"Name": "PutObject", "ActionConditionKeys": ["s3:RequestObjectTag/<key>"]}]}
    assert action_keys(reference, signing={}) == {"s3:GetObject": ["s3:ResourceAccount", "s3:ExistingObjectTag/<key>"],
                                      "s3:GetObjectAttributes": ["s3:ExistingObjectTag/<key>"]}


def test_the_vendored_table_holds_the_equated_signing_and_existing_object_tag_keys_alone():
    document = json.loads(OUTPUT.read_text())
    assert validate(document) == []
    assert set(document) == {"_source", "equatedKeys", "signingKeys", "existingObjectTag", "actions"}
    assert document["existingObjectTag"] == existing_object_tag() == EXISTING
    assert document["equatedKeys"] == equated_keys() == {"s3:ResourceAccount": "aws:ResourceAccount"}
    assert document["signingKeys"] == signing_keys()
    assert set(document["signingKeys"]) == {"s3:TlsVersion", "s3:authType", "s3:signatureAge", "s3:signatureversion",
                                            "s3:x-amz-content-sha256"}
    assert document["signingKeys"]["s3:authType"]["values"] == {
        "authorizationHeader": "REST-HEADER", "postForm": "POST", "queryString": "REST-QUERY-STRING"}
    assert document["actions"]["s3:GetObject"] == [
        "s3:ResourceAccount", "s3:TlsVersion", "s3:authType", "s3:signatureAge", "s3:signatureversion",
        "s3:x-amz-content-sha256", "s3:ExistingObjectTag/<key>"]
    assert "s3:ResourceAccount" in document["actions"]["s3:TagResource"]
    assert "s3:PutAccessPointPublicAccessBlock" not in document["actions"]


def test_a_table_with_another_key_is_refused():
    equated = {"s3:ResourceAccount": "aws:ResourceAccount"}
    assert validate({"equatedKeys": equated, "signingKeys": SIGNING, "existingObjectTag": EXISTING,
                     "actions": {"s3:TagResource": ["aws:TagKeys"]}}) == [
        "s3:TagResource lists a key other than s3:ResourceAccount or s3:authType or s3:ExistingObjectTag/<key>"]
    assert validate({"equatedKeys": equated, "signingKeys": SIGNING, "actions": {}}) == [
        "actions is missing or empty"]


@pytest.mark.parametrize("existing", [None, "s3:ExistingObjectTag/<key>", {"key": "s3:ExistingObjectTag/<key>"},
                                      {"key": "s3:ExistingObjectTag/<key>", "prefix": "s3:ExistingObjectTag"},
                                      {"key": "s3:ExistingObjectTag/<key>", "prefix": "s3:ExistingObjectTag/"},
                                      {**EXISTING, "onOverwriteOrDelete": "false"}])
def test_a_table_without_the_existing_object_tag_key_and_its_prefix_is_refused(existing):
    document = {"equatedKeys": {"s3:ResourceAccount": "aws:ResourceAccount"}, "signingKeys": SIGNING,
                "actions": {"s3:GetObject": ["s3:ResourceAccount"]}}
    if existing is not None:
        document["existingObjectTag"] = existing
    assert validate(document) == ["existingObjectTag is no key of the namespace with the start of each tag's key"]


def test_the_existing_object_tag_key_is_the_one_the_guide_says_holds_the_existing_tags():
    note = {"sentence": "this condition key is not supported.",
            "overwriteOrDeleteSentence": "you cannot create a policy to grant or deny a user permissions to delete or "
                                         "overwrite an object based on its existing tags."}
    source = {"keys": [{"key": "s3:RequestObjectTag/<key>", "holds": "requestTags"},
                       {"key": "s3:ExistingObjectTag/<key>", "holds": "existingTags", "notSupported": note}]}
    assert existing_object_tag(source) == EXISTING
    # A key whose note does not say no policy decides an object's deletion or overwrite by it is read by those checks.
    source["keys"][1]["notSupported"] = {"sentence": note["sentence"]}
    assert existing_object_tag(source) == {**EXISTING, "onOverwriteOrDelete": True}
    with pytest.raises(ValueError, match="not one key for each tag"):
        existing_object_tag({"keys": [{"key": "s3:ExistingObjectTagKeys", "holds": "existingTags"}]})
    with pytest.raises(ValueError, match="not one key for each tag"):
        existing_object_tag({"keys": source["keys"][:1]})


@pytest.mark.parametrize("signing", [None, {}, [], {"s3:authType": "REST-HEADER"}])
def test_a_table_without_signing_keys_is_refused(signing):
    document = {"equatedKeys": {"s3:ResourceAccount": "aws:ResourceAccount"},
                "actions": {"s3:GetObject": ["s3:ResourceAccount"]}}
    if signing is not None:
        document["signingKeys"] = signing
    assert validate(document) in (["signingKeys is missing or empty"], [
        "signingKeys gives s3:authType no value source of s3-signing-condition-keys.json"])


@pytest.mark.parametrize("facts", [
    {"valueFrom": "requestBody"},
    {"valueFrom": "header"},
    {"valueFrom": "signatureAge", "values": {"queryString": "REST-QUERY-STRING"}},
    {"valueFrom": "authenticationMethod", "values": {"browserForm": "POST"}},
    {"valueFrom": "tlsVersion", "methods": ["telnet"]},
    {"valueFrom": "tlsVersion", "comment": "an invented fact"},
])
def test_a_signing_key_with_facts_its_value_source_has_no_use_for_is_refused(facts):
    document = {"equatedKeys": {"s3:ResourceAccount": "aws:ResourceAccount"}, "signingKeys": {"s3:authType": facts},
                "actions": {"s3:GetObject": ["s3:authType"]}}
    assert len(validate(document)) == 1
    assert validate(document)[0].startswith("signingKeys gives s3:authType")


@pytest.mark.parametrize("equated", [None, {}, {"s3:ResourceAccount": "s3:BucketOwner"},
                                     {"lambda:SourceAccount": "aws:SourceAccount"}])
def test_a_table_without_s3_keys_each_equal_to_a_global_key_is_refused(equated):
    document = {"signingKeys": SIGNING, "actions": {"s3:GetObject": ["s3:ResourceAccount"]}}
    if equated is not None:
        document["equatedKeys"] = equated
    assert validate(document) == ["equatedKeys is no map from each S3 key to the global key it equals"]


def test_the_keys_come_from_the_guide_sentences_of_the_namespace():
    # A key the guide equates is taken where the reference lists it, and the sentences of another namespace's key
    # give the table nothing.
    source = {"keys": [{"key": "s3:BucketOwnerAccount", "equals": "aws:ResourceAccount", "sentences": []},
                       {"key": "s3express:ResourceAccount", "equals": "aws:ResourceAccount", "sentences": []}]}
    equated = equated_keys(source)
    assert equated == {"s3:BucketOwnerAccount": "aws:ResourceAccount"}
    reference = {"Name": "s3", "Resources": [{"Name": "object", "ConditionKeys": ["s3:BucketOwnerAccount",
                                                                                  "s3:ResourceAccount"]}],
                 "Actions": [{"Name": "GetObject", "Resources": [{"Name": "object"}]}]}
    assert action_keys(reference, equated, {}) == {"s3:GetObject": ["s3:BucketOwnerAccount"]}


def test_the_sentences_are_verified_as_each_fetcher_verifies_them(monkeypatch):
    import fetch_s3_equated_condition_keys as equated
    import fetch_s3_object_tag_keys as object_tags
    import fetch_s3_signing_condition_keys as signing
    import regen_s3control_tag_condition_keys as regen
    for fetcher in (equated, signing, object_tags):
        monkeypatch.setattr(fetcher, "read_pages", lambda name=fetcher.OUTPUT.name: [name])
        monkeypatch.setattr(fetcher, "problems", lambda pages: [f"stale on {' and '.join(pages)}"])
    assert regen.verify_sentences() == ["stale on s3-equated-condition-keys.json",
                                        "stale on s3-signing-condition-keys.json",
                                        "stale on s3-object-tag-keys.json"]

    def unreachable():
        raise OSError("offline")
    monkeypatch.setattr(signing, "read_pages", unreachable)
    assert regen.verify_sentences() == ["stale on s3-equated-condition-keys.json",
                                        "could not read the pages of s3-signing-condition-keys.json (offline)",
                                        "stale on s3-object-tag-keys.json"]


@pytest.mark.parametrize("changed", [
    "src/main/resources/aws/s3control-tag-condition-keys.json",
    "tools/aws/regen_s3control_tag_condition_keys.py",
    "tools/aws/test_regen_s3control_tag_condition_keys.py",
    "tools/aws/sources/s3-equated-condition-keys.json",
    "tools/aws/fetch_s3_equated_condition_keys.py",
    "tools/aws/test_fetch_s3_equated_condition_keys.py",
    "tools/aws/sources/s3-signing-condition-keys.json",
    "tools/aws/fetch_s3_signing_condition_keys.py",
    "tools/aws/test_fetch_s3_signing_condition_keys.py",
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
    assert action_keys(reference, signing={}) == {
        "s3:GetObject": ["s3:ResourceAccount"], "s3:ListBucket": ["s3:ResourceAccount"]}
