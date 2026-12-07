"""Matching rule and vendored coverage for the IAM condition keys requests carry."""
import json
import subprocess

import pytest

import regen_iam_condition_keys
from regen_iam_condition_keys import OUTPUT, action_keys, classify, pairs_of, require_named_listed

MODEL = {"operations": {
    "AttachRolePolicy": {"input": {"shape": "AttachInput"}},
    "GetPolicy": {"input": {"shape": "AttachInput"}},
    "GetRole": {"input": {"shape": "GetInput"}},
    "CreateServiceSpecificCredential": {"input": {"shape": "CredentialInput"}},
    "CreateDelegationRequest": {"input": {"shape": "DelegationInput"}},
    "ListDelegationRequests": {"input": {"shape": "ListDelegationInput"}},
    "DeleteUserPolicy": {"input": {"shape": "UserInput"}},
    "ListRoles": {"input": {"shape": "ListInput"}},
}, "shapes": {
    "AttachInput": {"type": "structure", "members": {"PolicyArn": {"shape": "Arn"}}},
    "GetInput": {"type": "structure", "members": {"RoleName": {"shape": "Name"}}},
    "UserInput": {"type": "structure", "members": {"UserName": {"shape": "Name"},
                                                   "PolicyName": {"shape": "Name"}}},
    "ListInput": {"type": "structure", "members": {"PathPrefix": {"shape": "Name"}}},
    "CredentialInput": {"type": "structure", "members": {"CredentialAgeDays": {"shape": "Days"},
                                                         "ServiceName": {"shape": "Name"}}},
    "DelegationInput": {"type": "structure", "members": {"Permissions": {"shape": "Permission"},
                                                         "SessionDuration": {"shape": "Days"}}},
    "Permission": {"type": "structure", "members": {"PolicyTemplateArn": {"shape": "Arn"}}},
    "ListDelegationInput": {"type": "structure", "members": {"OwnerId": {"shape": "Arn"}}},
    "DelegationRequest": {"type": "structure", "members": {"OwnerId": {"shape": "Arn"},
                                                           "Permissions": {"shape": "Permission"}}},
    "Arn": {"type": "string"}, "Name": {"type": "string"}, "Days": {"type": "integer"},
}}


def test_resource_and_action_keys_are_combined_and_unrelated_global_keys_dropped():
    reference = {"Resources": [{"Name": "role", "ConditionKeys": ["iam:PermissionsBoundary", "aws:ResourceTag/${TagKey}"]}],
                 "ConditionKeys": [{"Name": "iam:PermissionsBoundary", "Types": ["ARN"]},
                                   {"Name": "iam:PolicyARN", "Types": ["ARN"]},
                                   {"Name": "iam:Unused", "Types": ["String"]}],
                 "Actions": [{"Name": "AttachRolePolicy", "ActionConditionKeys": ["iam:PolicyARN", "aws:TagKeys"],
                              "Resources": [{"Name": "role"}]}]}
    assert action_keys(reference) == (
        [("iam:AttachRolePolicy", "aws:ResourceTag/${TagKey}"),
         ("iam:AttachRolePolicy", "iam:PermissionsBoundary"), ("iam:AttachRolePolicy", "iam:PolicyARN")],
        {"iam:PermissionsBoundary": ["ARN"], "iam:PolicyARN": ["ARN"]})


def test_member_is_matched_ignoring_case_only_on_actions_listing_the_key():
    read, from_target, _, _, not_read = classify([("iam:AttachRolePolicy", "iam:PolicyARN")],
                                           {"iam:PolicyARN": ["ARN"]}, MODEL)
    assert read == [{"action": "iam:AttachRolePolicy", "key": "iam:PolicyARN", "member": "PolicyArn"}]
    assert from_target == not_read == []


# The entity key the reference gives, and the members the request-resources table names each action's role or user by.
ENTITIES = {"iam:PermissionsBoundary": ["role", "user"]}
TARGETS = {"iam:GetRole": {"role": {"RoleName"}}, "iam:DeleteUserPolicy": {"user": {"UserName"}},
           "iam:ListRoles": {}}


def test_permissions_boundary_without_a_request_member_is_read_from_the_named_role_or_user():
    pairs = [("iam:GetRole", "iam:PermissionsBoundary"), ("iam:DeleteUserPolicy", "iam:PermissionsBoundary")]
    read, from_target, _, _, not_read = classify(pairs, {"iam:PermissionsBoundary": ["ARN"]}, MODEL,
                                                 entities=ENTITIES, targets=TARGETS)
    assert read == not_read == []
    assert from_target == [
        {"action": "iam:DeleteUserPolicy", "key": "iam:PermissionsBoundary", "target": "UserName"},
        {"action": "iam:GetRole", "key": "iam:PermissionsBoundary", "target": "RoleName"}]


def test_a_key_the_reference_does_not_give_an_entity_is_not_read_from_one():
    read, from_target, _, _, not_read = classify([("iam:GetRole", "iam:PermissionsBoundary")],
                                                 {"iam:PermissionsBoundary": ["ARN"]}, MODEL, targets=TARGETS)
    assert read == from_target == []
    assert not_read == [{"action": "iam:GetRole", "key": "iam:PermissionsBoundary",
                         "reason": "no member named after the key"}]


def test_permissions_boundary_on_an_operation_naming_no_role_or_user_fails():
    with pytest.raises(ValueError, match="iam:ListRoles: the request names no IAM entity"):
        classify([("iam:ListRoles", "iam:PermissionsBoundary")], {"iam:PermissionsBoundary": ["ARN"]}, MODEL,
                 entities=ENTITIES, targets=TARGETS)


def test_a_request_naming_two_entities_a_key_could_be_read_from_fails():
    with pytest.raises(ValueError, match="more than one IAM entity"):
        classify([("iam:GetRole", "iam:PermissionsBoundary")], {"iam:PermissionsBoundary": ["ARN"]}, MODEL,
                 entities=ENTITIES, targets={"iam:GetRole": {"role": {"RoleName"}, "user": {"UserName"}}})


def test_the_target_is_the_member_the_request_resources_table_names_the_resource_by_not_a_new_name():
    targets = regen_iam_condition_keys.entity_targets({"operations": {
        "iam:UpdateUser": {"action": "iam:UpdateUser", "resources": [
            {"type": "user", "fill": {"UserNameWithPath": "UserName"}},
            {"type": "user", "fill": {"UserNameWithPath": "NewUserName"}, "renames": "UserName"}]},
        "iam:GetPolicy": {"action": "iam:GetPolicy", "resources": [{"types": ["policy"], "arn": "PolicyArn"}]},
        "s3:GetObject": {"resources": [{"type": "object", "fill": {"Key": "Key"}}]}}})
    assert targets == {"iam:UpdateUser": {"user": {"UserName"}}}


def test_unread_pairs_name_their_reason():
    pairs = [("iam:GetRole", "iam:RoleTemplateARN"), ("iam:PassRole", "iam:PassedToService"),
             ("iam:CreateServiceSpecificCredential", "iam:CredentialAgeDays")]
    types = {"iam:RoleTemplateARN": ["ARN"],
             "iam:PassedToService": ["String"], "iam:CredentialAgeDays": ["Numeric"]}
    read, from_target, _, _, not_read = classify(pairs, types, MODEL)
    assert read == from_target == []
    assert {(e["action"], e["key"]): e["reason"] for e in not_read} == {
        ("iam:CreateServiceSpecificCredential", "iam:CredentialAgeDays"): "the key's type is Numeric",
        ("iam:GetRole", "iam:RoleTemplateARN"): "no member named after the key",
        ("iam:PassRole", "iam:PassedToService"): "no SDK operation of this name"}


# The request members the vendored pages give, and the reference's types of their keys.
NAMED = {("iam:CreateDelegationRequest", "iam:DelegationDuration"): "SessionDuration",
         ("iam:CreateDelegationRequest", "iam:TemplateArn"): "Permissions.PolicyTemplateArn",
         ("iam:CreateServiceSpecificCredential", "iam:ServiceSpecificCredentialAgeDays"): "CredentialAgeDays",
         ("iam:CreateServiceSpecificCredential", "iam:ServiceSpecificCredentialServiceName"): "ServiceName",
         ("iam:ListDelegationRequests", "iam:DelegationRequestOwner"): "OwnerId"}
NAMED_TYPES = {"iam:DelegationDuration": ["String"], "iam:TemplateArn": ["ARN"],
               "iam:DelegationRequestOwner": ["ARN"],
               "iam:ServiceSpecificCredentialAgeDays": ["Numeric"],
               "iam:ServiceSpecificCredentialServiceName": ["String"]}


def test_a_key_the_vendored_pages_give_a_request_member_reads_it_a_nested_one_included():
    read, from_target, _, _, not_read = classify(sorted(NAMED), NAMED_TYPES, MODEL, named=NAMED)
    assert from_target == not_read == []
    assert {(e["action"], e["key"]): e["member"] for e in read} == NAMED


def test_a_vendored_member_missing_from_botocore_fails():
    model = json.loads(json.dumps(MODEL))
    del model["shapes"]["Permission"]["members"]["PolicyTemplateArn"]
    with pytest.raises(ValueError, match="Permissions.PolicyTemplateArn for iam:TemplateArn is not in botocore"):
        classify(sorted(NAMED), NAMED_TYPES, model, named=NAMED)


def test_a_vendored_member_whose_type_does_not_fit_the_key_fails():
    types = dict(NAMED_TYPES, **{"iam:ServiceSpecificCredentialAgeDays": ["String"],
                                 "iam:ServiceSpecificCredentialServiceName": ["Numeric"]})
    with pytest.raises(ValueError, match="ServiceName is string, which does not fit"):
        classify(sorted(NAMED), types, MODEL, named=NAMED)


def test_a_vendored_pair_the_reference_no_longer_lists_fails():
    with pytest.raises(ValueError, match="the vendored pages give request members to pairs the reference does not"):
        require_named_listed(sorted(NAMED)[1:], NAMED)


def test_the_vendored_file_gives_each_pair_the_table_reads_by_another_name():
    named, entities = regen_iam_condition_keys.load_key_members()
    assert named == NAMED
    assert entities == ENTITIES


def test_vendored_table_reads_ten_keys_on_fifteen_actions_and_the_boundary_of_fifteen_targets():
    document = json.loads(OUTPUT.read_text())
    assert {(e["action"], e["key"]) for e in document["read"]} == {
        *(("iam:" + verb + kind + "Policy", "iam:PolicyARN")
          for verb in ("Attach", "Detach") for kind in ("Group", "Role", "User")),
        ("iam:CreateRole", "iam:PermissionsBoundary"), ("iam:CreateUser", "iam:PermissionsBoundary"),
        ("iam:PutRolePermissionsBoundary", "iam:PermissionsBoundary"),
        ("iam:PutUserPermissionsBoundary", "iam:PermissionsBoundary"),
        ("iam:CreateServiceLinkedRole", "iam:AWSServiceName"),
        ("iam:CreateDelegationRequest", "iam:NotificationChannel"),
        ("iam:CreateDelegationRequest", "iam:DelegationDuration"),
        ("iam:CreateDelegationRequest", "iam:TemplateArn"),
        ("iam:CreateServiceSpecificCredential", "iam:ServiceSpecificCredentialAgeDays"),
        ("iam:CreateServiceSpecificCredential", "iam:ServiceSpecificCredentialServiceName"),
        ("iam:GenerateOrganizationsAccessReport", "iam:OrganizationsPolicyId"),
        ("iam:ListDelegationRequests", "iam:DelegationRequestOwner")}
    assert not [e for e in document["notRead"] if e["key"] == "iam:PermissionsBoundary"]
    targets = {e["action"]: e["target"] for e in document["fromTarget"] if e["key"] == "iam:PermissionsBoundary"}
    assert len(targets) == 15
    assert targets["iam:GetRole"] == "RoleName" and targets["iam:DeleteUserPermissionsBoundary"] == "UserName"


def test_check_fails_on_a_hand_edited_target(tmp_path, monkeypatch):
    pytest.importorskip("botocore")
    document = json.loads(OUTPUT.read_text())
    document["fromTarget"][0]["target"] = "UserName"
    edited = tmp_path / "iam-condition-keys.json"
    edited.write_text(json.dumps(document))
    monkeypatch.setattr(regen_iam_condition_keys, "OUTPUT", edited)
    with pytest.raises(ValueError, match="differ from pinned botocore"):
        regen_iam_condition_keys.main(["--check"])


def test_check_fails_on_a_hand_edited_member(tmp_path, monkeypatch):
    pytest.importorskip("botocore")
    document = json.loads(OUTPUT.read_text())
    document["read"][0]["member"] = "PolicyName"
    edited = tmp_path / "iam-condition-keys.json"
    edited.write_text(json.dumps(document))
    monkeypatch.setattr(regen_iam_condition_keys, "OUTPUT", edited)
    with pytest.raises(ValueError, match="differ from pinned botocore"):
        regen_iam_condition_keys.main(["--check"])


def reference_from_document(document):
    actions = {}
    formats = {}
    for entry in document["fromResource"]:
        name = entry["action"].removeprefix("iam:")
        action = actions.setdefault(name, {"Name": name, "ActionConditionKeys": [], "Resources": []})
        action["Resources"].append({"Name": entry["type"], "ConditionKeys": [entry["key"]]})
        formats[entry["type"]] = entry["arn"]
    for entry in (document["read"] + document["fromTarget"] + document["fromResourceTags"] + document["fromMapKeys"]
                  + document["notRead"]):
        name = entry["action"].removeprefix("iam:")
        action = actions.setdefault(name, {"Name": name, "ActionConditionKeys": [], "Resources": []})
        if entry.get("resources"):
            for resource in entry["resources"]:
                action["Resources"].append({"Name": resource, "ConditionKeys": [entry["key"]]})
        else:
            action["ActionConditionKeys"].append(entry["key"])
    for entry in document["requestTags"]:
        name = entry["action"].removeprefix("iam:")
        action = actions.setdefault(name, {"Name": name, "ActionConditionKeys": [], "Resources": []})
        action["Annotations"] = {"Properties": {"IsTaggingOnly": True}}
        action["ActionConditionKeys"].append(entry["key"])
    return {"Resources": [{"Name": name, "ARNFormats": [arn], "ConditionKeys": []}
                          for name, arn in sorted(formats.items())],
            "Actions": list(actions.values()),
            "ConditionKeys": [{"Name": key, "Types": types} for key, types in document["types"].items()]}


def test_verify_fails_on_a_pair_the_table_does_not_name(tmp_path):
    document = json.loads(OUTPUT.read_text())
    reference = reference_from_document(document)
    source = tmp_path / "iam.json"
    source.write_text(json.dumps(reference))
    assert regen_iam_condition_keys.main(["--verify", "--source", str(source)]) == 0
    reference["Actions"].append({"Name": "GetRole", "ActionConditionKeys": ["iam:PolicyARN"]})
    source.write_text(json.dumps(reference))
    with pytest.raises(ValueError, match="differ from AWS Service Reference"):
        regen_iam_condition_keys.main(["--verify", "--source", str(source)])


def test_verify_fails_when_resource_type_changes_but_condition_keys_do_not(tmp_path):
    reference = reference_from_document(json.loads(OUTPUT.read_text()))
    action = next(a for a in reference["Actions"] if a["Name"] == "GetUser")
    for resource in action["Resources"]:
        resource["Name"] = "role"
    source = tmp_path / "iam.json"
    source.write_text(json.dumps(reference))
    with pytest.raises(ValueError, match="targets differ from AWS Service Reference"):
        regen_iam_condition_keys.main(["--verify", "--source", str(source)])


@pytest.mark.parametrize("changed", [
    "src/main/resources/aws/iam-condition-keys.json",
    "src/main/resources/aws/iam-request-resources.json",
    "src/main/resources/aws/iam-tag-on-create.json",
    "tools/aws/regen_iam_condition_keys.py",
    "tools/aws/test_regen_iam_condition_keys.py",
    "tools/aws/fetch_iam_account_property_namespaces.py",
    "tools/aws/sources/iam-account-property-namespaces.json",
    "tools/aws/test_fetch_iam_account_property_namespaces.py",
    "tools/aws/fetch_iam_condition_key_members.py",
    "tools/aws/sources/iam-condition-key-members.json",
    "tools/aws/test_fetch_iam_condition_key_members.py",
    "tools/aws/fetch_eks_conditions.py",
    "tools/aws/regen_partitions.py",
    "tools/aws/regen_query_services.py",
    "",
])
def test_aggregate_gate_checks_condition_data_and_imports(tmp_path, changed):
    result = run_aggregate_gate(tmp_path, changed, fail=True)
    assert "checked:iam-condition-keys-verify" in result.stdout
    assert result.returncode != 0
    assert "the IAM condition key table" in result.stdout


@pytest.mark.parametrize("changed", [
    "docs/services/iam.md",
    "src/main/resources/aws/dynamodb-condition-keys.json",
    "src/main/resources/aws/iam-condition-keys.json.bak",
])
def test_aggregate_gate_does_not_check_unrelated_condition_data(tmp_path, changed):
    result = run_aggregate_gate(tmp_path, changed, fail=True)
    assert "checked:iam-condition-keys-verify" not in result.stdout
    assert result.returncode == 0


def test_aggregate_gate_accepts_successful_condition_check(tmp_path):
    result = run_aggregate_gate(tmp_path, "src/main/resources/aws/iam-condition-keys.json", fail=False)
    assert "checked:iam-condition-keys-verify" in result.stdout
    assert result.returncode == 0


def run_aggregate_gate(tmp_path, changed, fail):
    recursive_make = tmp_path / "check-gate"
    recursive_make.write_text(
        '#!/bin/sh\nprintf "checked:%s\\n" "$2"\n'
        + ('[ "$2" != iam-condition-keys-verify ]\n' if fail else 'exit 0\n'))
    recursive_make.chmod(0o700)
    return subprocess.run(
        ["make", "--no-print-directory", "iam-data-verify", "CHANGED=" + changed,
         "MAKE=" + str(recursive_make)],
        cwd=OUTPUT.parents[4], capture_output=True, text=True, check=False)


def test_resource_tags_use_the_same_target_route():
    model = json.loads(json.dumps(MODEL))
    for name in ("CreateRole", "AddRoleToInstanceProfile"):
        model["operations"][name] = {"input": {"shape": "GetInput"}}
    for name in ("CreateUser", "CreateAccessKey", "GetUser"):
        model["operations"][name] = {"input": {"shape": "UserInput"}}
    reference = {"ConditionKeys": [], "Resources": [
        {"Name": name, "ConditionKeys": sorted(regen_iam_condition_keys.RESOURCE_TAG_KEYS)}
        for name in ("role", "user", "instance-profile")], "Actions": [
            {"Name": name, "Resources": [{"Name": resource}]} for name, resource in (
                ("GetRole", "role"), ("CreateRole", "role"), ("PassRole", "role"),
                ("GetUser", "user"), ("CreateUser", "user"), ("CreateAccessKey", "user"),
                ("AddRoleToInstanceProfile", "instance-profile"))]}
    pairs, types = action_keys(reference)
    named_by = {"iam:" + name: {resource: {resource.capitalize() + "Name"}} for name, resource in (
        ("GetRole", "role"), ("CreateRole", "role"), ("GetUser", "user"), ("CreateUser", "user"),
        ("CreateAccessKey", "user"), ("AddRoleToInstanceProfile", "instance-profile"))}
    read, targets, _, _, not_read = classify(pairs, types, model, regen_iam_condition_keys.resource_tag_types(reference),
                                             creates={"iam:CreateRole", "iam:CreateUser"}, entities=ENTITIES,
                                             targets=named_by)
    assert read == []
    assert {(e["action"], e["target"]) for e in targets} == {
        ("iam:GetRole", "RoleName"), ("iam:GetUser", "UserName"), ("iam:CreateAccessKey", "UserName")}
    assert {e["action"]: e["reason"].split(";")[0] for e in not_read} == {
        "iam:PassRole": "no SDK operation of this name",
        "iam:CreateRole": "the target does not exist before creation",
        "iam:CreateUser": "the target does not exist before creation",
        "iam:AddRoleToInstanceProfile": "no member names a stored role or user whose resource tags can be read"}
    reference["Actions"][0]["Resources"][0]["ConditionKeys"] = []
    assert not [pair for pair in action_keys(reference)[0] if pair[0] == "iam:GetRole"]


def test_a_resource_tag_key_on_a_resource_the_request_resources_table_resolves_is_read_from_its_tags():
    # GetPolicy names its policy by PolicyArn, no role or user: the request-resources table resolves it to a policy,
    # which it gives aws:ResourceTag/, so the key is read from the tags IAM holds on it. CreatePolicy makes one, which
    # the tag-on-create table lists; ListPolicies' resource the table does not resolve.
    model = json.loads(json.dumps(MODEL))
    for name in ("GetPolicy", "CreatePolicy", "ListPolicies"):
        model["operations"][name] = {"input": {"shape": "GetInput"}}
    reference = {"ConditionKeys": [], "Resources": [
        {"Name": "policy", "ConditionKeys": ["aws:ResourceTag/${TagKey}"]}], "Actions": [
            {"Name": name, "Resources": [{"Name": "policy"}]} for name in ("GetPolicy", "CreatePolicy", "ListPolicies")]}
    pairs, types = action_keys(reference)
    tagged = regen_iam_condition_keys.tagged_resources({
        "resourceTagKeys": {"iam": {"policy": ["aws:ResourceTag/"], "group": []}},
        "operations": {name: {"action": name, "resources": [{"types": ["policy"], "arn": "PolicyArn"}]}
                       for name in ("iam:GetPolicy", "iam:CreatePolicy")}})
    # A tagging operation the table lists for its own action alone tags a policy that exists: no create.
    creates = regen_iam_condition_keys.tag_on_create_actions({"operations": {
        "iam:CreatePolicy": {"tagging": ["iam:TagPolicy"]}, "iam:TagPolicy": {"tagging": []},
        "s3:X": {"tagging": ["s3:Y"]}}})
    assert creates == {"iam:CreatePolicy"}
    _, targets, _, from_tags, not_read = classify(pairs, types, model, regen_iam_condition_keys.resource_tag_types(
        reference), tagged=tagged, creates=creates)
    assert targets == []
    assert from_tags == [{"action": "iam:GetPolicy", "key": "aws:ResourceTag/${TagKey}", "resources": ["policy"]}]
    assert {(e["action"], e["reason"].split(";")[0]) for e in not_read} == {
        ("iam:CreatePolicy", "the target does not exist before creation"),
        ("iam:ListPolicies", "no member names a stored role or user whose resource tags can be read")}


def test_a_tagging_action_botocore_does_not_model_carries_no_request_tags():
    model = {"operations": {"ApplyLabels": {"input": {"shape": "Input"}}}, "shapes": {
        "Input": {"members": {"Labels": {"shape": "List"}}},
        "List": {"type": "list", "member": {"shape": "Tag"}},
        "Tag": {"type": "structure", "members": {"Key": {"shape": "S"}, "Value": {"shape": "S"}}},
        "S": {"type": "string"}}}
    tagging = {"Annotations": {"Properties": {"IsTaggingOnly": True}}, "ActionConditionKeys": ["aws:TagKeys"]}
    reference = {"Actions": [dict(tagging, Name="ApplyLabels", ActionConditionKeys=["aws:RequestTag/${TagKey}"]),
                             dict(tagging, Name="TagNewThing")]}
    assert regen_iam_condition_keys.request_tag_context(reference, model) == [
        {"action": "iam:ApplyLabels", "key": "aws:RequestTag/${TagKey}", "member": "Labels", "keyMember": "Key",
         "valueMember": "Value"}]


def tag_model():
    return {"operations": {"ApplyLabels": {"input": {"shape": "Input"}},
                           "RemoveLabels": {"input": {"shape": "RemoveInput"}}}, "shapes": {
        "Input": {"members": {"Labels": {"shape": "List", "locationName": "WireTags"}}},
        "RemoveInput": {"members": {"Names": {"shape": "Keys"}}},
        "List": {"type": "list", "member": {"shape": "Tag"}},
        "Keys": {"type": "list", "member": {"shape": "String"}},
        "Tag": {"type": "structure", "members": {"TagKey": {"shape": "String", "locationName": "Name"},
                                                  "TagValue": {"shape": "String", "locationName": "Text"}}},
        "String": {"type": "string"}}}


def test_tag_request_actions_and_members_are_inferred_without_operation_or_member_names():
    model = tag_model()
    reference = {"Actions": [
        {"Name": "ApplyLabels", "Annotations": {"Properties": {"IsTaggingOnly": True}},
         "ActionConditionKeys": sorted(regen_iam_condition_keys.REQUEST_TAG_KEYS)},
        {"Name": "RemoveLabels", "Annotations": {"Properties": {"IsTaggingOnly": True}},
         "ActionConditionKeys": ["aws:TagKeys"]},
        {"Name": "CreateRole", "ActionConditionKeys": sorted(regen_iam_condition_keys.REQUEST_TAG_KEYS)}]}
    entries = regen_iam_condition_keys.request_tag_context(reference, model)
    assert entries == [
        {"action": "iam:ApplyLabels", "key": "aws:RequestTag/${TagKey}", "member": "WireTags",
         "keyMember": "Name", "valueMember": "Text"},
        {"action": "iam:ApplyLabels", "key": "aws:TagKeys", "member": "WireTags",
         "keyMember": "Name", "valueMember": "Text"},
        {"action": "iam:RemoveLabels", "key": "aws:TagKeys", "member": "Names"}]
    regen_iam_condition_keys.validate_request_tags(entries, model)
    entries[0]["valueMember"] = "Wrong"
    with pytest.raises(ValueError, match="differ from pinned botocore"):
        regen_iam_condition_keys.validate_request_tags(entries, model)


@pytest.mark.parametrize("mutation", ["missing", "ambiguous", "wrong-type"])
def test_tag_request_shape_drift_fails_instead_of_silently_dropping_context(mutation):
    model = tag_model()
    if mutation == "missing":
        model["shapes"]["Input"]["members"].clear()
    elif mutation == "ambiguous":
        model["shapes"]["Input"]["members"]["OtherTags"] = {"shape": "List"}
    else:
        model["shapes"]["String"]["type"] = "integer"
    with pytest.raises(ValueError, match="expected one request tag list"):
        regen_iam_condition_keys.request_tag_entry("iam:ApplyLabels", "aws:RequestTag/${TagKey}", model)


def test_vendored_request_tags_cover_all_twenty_tagging_actions():
    document = json.loads(OUTPUT.read_text())
    assert {e["action"] for e in document["requestTags"]} == {
        "iam:" + verb + resource for verb in ("Tag", "Untag") for resource in (
            "InstanceProfile", "MFADevice", "OpenIDConnectProvider", "Policy", "Role",
            "SAMLProvider", "ServerCertificate", "User", "WorkloadIdentityProvider", "WorkloadIdentityTemplate")}


def test_check_rejects_hand_edited_tag_fields(tmp_path, monkeypatch):
    document = json.loads(OUTPUT.read_text())
    document["requestTags"][0]["keyMember"] = "Wrong"
    edited = tmp_path / "iam-condition-keys.json"
    edited.write_text(json.dumps(document))
    monkeypatch.setattr(regen_iam_condition_keys, "OUTPUT", edited)
    with pytest.raises(ValueError, match="request tag members differ"):
        regen_iam_condition_keys.main(["--check"])


def test_a_key_published_on_a_resource_type_is_read_from_that_resources_record():
    """The seven delegation actions the reference gives the key through delegation-request read it from the
    stored request, at the member MEASURED names, rather than being left unread."""
    document = json.loads(OUTPUT.read_text())
    rows = {entry["action"]: entry for entry in document["fromResource"]}
    assert set(rows) == {f"iam:{name}" for name in (
        "AcceptDelegationRequest", "AssociateDelegationRequest", "CreateDelegationRequest",
        "GetDelegationRequest", "GetHumanReadableSummary", "RejectDelegationRequest", "SendDelegationToken")}
    for entry in rows.values():
        assert entry["key"] == "iam:DelegationRequestOwner"
        assert entry["type"] == "delegation-request"
        assert entry["member"] == "OwnerId"
        assert entry["arn"] == "arn:${Partition}:iam::${Account}:delegation-request/${DelegationRequestId}"
    unread = {(e["action"], e["key"]) for e in document["notRead"]}
    assert not [pair for pair in unread if pair[1] == "iam:DelegationRequestOwner"]
    assert ("iam:ListDelegationRequests", "iam:DelegationRequestOwner") in {
        (e["action"], e["key"]) for e in document["read"]}


def test_a_measured_entry_is_refused_without_a_link_or_a_member_botocore_holds(monkeypatch):
    """MEASURED is admitted on AWS's own word: the evidence links to itself and botocore's record of the
    type holds the member it names, as a string."""
    reference = reference_from_document(json.loads(OUTPUT.read_text()))
    measured = regen_iam_condition_keys.measured_resources(reference)
    assert measured, "the reference publishes the key on a resource type"

    monkeypatch.setitem(regen_iam_condition_keys.MEASURED, "iam:DelegationRequestOwner",
                        ("OwnerId", "a sentence with no link to AWS"))
    with pytest.raises(ValueError, match="no link to the evidence"):
        regen_iam_condition_keys.require_measured_admitted(MODEL, measured)

    monkeypatch.setitem(regen_iam_condition_keys.MEASURED, "iam:DelegationRequestOwner",
                        ("OwnedBy", "https://docs.aws.amazon.com/IAM/latest/UserGuide/"))
    with pytest.raises(ValueError, match="which botocore's delegation-request record does not hold"):
        regen_iam_condition_keys.require_measured_admitted(MODEL, measured)

    monkeypatch.setitem(regen_iam_condition_keys.MEASURED, "iam:DelegationRequestOwner",
                        ("Permissions", "https://docs.aws.amazon.com/IAM/latest/UserGuide/"))
    with pytest.raises(ValueError, match="not a string member"):
        regen_iam_condition_keys.require_measured_admitted(MODEL, measured)


ACCOUNT_PROPERTIES = {"operations": {
    "PutAccountProperties": {"input": {"shape": "PutPropertiesInput"}},
    "GetAccountProperties": {"input": {"shape": "GetPropertiesInput"}},
}, "shapes": {
    "PutPropertiesInput": {"type": "structure", "members": {"Properties": {"shape": "PropertiesMap"}}},
    "GetPropertiesInput": {"type": "structure", "members": {}},
    "PropertiesMap": {"type": "map", "key": {"shape": "Key"}, "value": {"shape": "Key"}},
    "Key": {"type": "string"},
}}
VENDORED = {"keys": [{"operation": "PutAccountProperties", "member": "Properties", "key": "iam:AccountPropertyNamespaces",
                      "format": "Namespace/PropertyName", "separator": "/", "part": "Namespace",
                      "row": "Each key uses the format Namespace/PropertyName."}]}
NAMESPACES = {"iam:AccountPropertyNamespaces": ["ArrayOfString"]}
PAIRS = [("iam:GetAccountProperties", "iam:AccountPropertyNamespaces"),
         ("iam:PutAccountProperties", "iam:AccountPropertyNamespaces")]


def test_a_key_the_vendored_pages_place_in_a_map_keys_part_is_read_from_that_part():
    map_keys = regen_iam_condition_keys.map_key_parts(PAIRS, NAMESPACES, ACCOUNT_PROPERTIES, VENDORED)
    assert map_keys == [{"action": "iam:PutAccountProperties", "key": "iam:AccountPropertyNamespaces",
                         "member": "Properties", "keyMember": "key", "format": "Namespace/PropertyName",
                         "separator": "/", "part": "Namespace"}]
    # The operation whose request names no properties keeps the key unread.
    rest = regen_iam_condition_keys.unclaimed(PAIRS, map_keys)
    assert rest == [("iam:GetAccountProperties", "iam:AccountPropertyNamespaces")]
    assert classify(rest, NAMESPACES, ACCOUNT_PROPERTIES)[-1][0]["action"] == "iam:GetAccountProperties"


def test_a_pair_the_reference_does_not_list_is_refused():
    with pytest.raises(ValueError, match="which the reference does not list"):
        regen_iam_condition_keys.map_key_parts(PAIRS[:1], NAMESPACES, ACCOUNT_PROPERTIES, VENDORED)


@pytest.mark.parametrize("shape, types, message", [
    ({"type": "list", "member": {"shape": "Key"}}, NAMESPACES, "not a map of string keys"),
    ({"type": "map", "key": {"shape": "Key"}, "value": {"shape": "Key"}},
     {"iam:AccountPropertyNamespaces": ["ArrayOfARN"]}, "does not fit"),
])
def test_a_member_or_key_a_map_key_part_does_not_fit_is_refused(shape, types, message):
    model = json.loads(json.dumps(ACCOUNT_PROPERTIES))
    model["shapes"]["PropertiesMap"] = shape
    with pytest.raises(ValueError, match=message):
        regen_iam_condition_keys.map_key_parts(PAIRS, types, model, VENDORED)


def test_a_member_botocore_does_not_model_is_refused():
    vendored = {"keys": [{**VENDORED["keys"][0], "member": "Settings"}]}
    with pytest.raises(ValueError, match="Settings is not in botocore"):
        regen_iam_condition_keys.map_key_parts(PAIRS, NAMESPACES, ACCOUNT_PROPERTIES, vendored)
