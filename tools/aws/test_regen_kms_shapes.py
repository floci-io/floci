"""Tests for regen_kms_shapes.py: the key members KMS refuses an alias in and the key policy names it takes, read
from botocore's documentation, the integer ranges and string patterns its model gives, and the windows the vendored API
reference gives."""
from __future__ import annotations

import json
from copy import deepcopy

import pytest

import regen_kms_shapes as k

KEY_ONLY = ("<p>Identifies the KMS key.</p> <p>Specify the key ID or key ARN of the KMS key.</p> "
            "<p>For example:</p>")
USE_ITS = "<p>To specify a KMS key, use its key ID or key ARN. Alias names are not supported.</p>"
ALIASES = "<p>To specify a KMS key, use its key ID, key ARN, alias name, or alias ARN.</p>"
ERRORS = [{"shape": "NotFoundException"}, {"shape": "InvalidArnException"}]

MODEL = {
    "operations": {
        "EnableKey": {"input": {"shape": "EnableKeyRequest"}, "errors": ERRORS},
        "GetKeyLastUsage": {"input": {"shape": "GetKeyLastUsageRequest"}, "errors": ERRORS},
        "ListAliases": {"input": {"shape": "ListAliasesRequest"}, "errors": ERRORS},
        "Encrypt": {"input": {"shape": "EncryptRequest"}, "errors": ERRORS},
        "CreateAlias": {"input": {"shape": "CreateAliasRequest"}, "errors": [{"shape": "NotFoundException"}]},
        "ListKeys": {},
    },
    "shapes": {
        "EnableKeyRequest": {"type": "structure", "required": ["KeyId"], "members": {
            "KeyId": {"shape": "KeyIdType", "documentation": KEY_ONLY}}},
        "GetKeyLastUsageRequest": {"type": "structure", "required": ["KeyId"], "members": {
            "KeyId": {"shape": "KeyIdType", "documentation": USE_ITS}}},
        "ListAliasesRequest": {"type": "structure", "members": {
            "KeyId": {"shape": "KeyIdType", "documentation": KEY_ONLY},
            "Limit": {"shape": "LimitType", "documentation": "<p>Use this parameter to specify the key ID</p>"}}},
        "EncryptRequest": {"type": "structure", "required": ["KeyId"], "members": {
            "KeyId": {"shape": "KeyIdType", "documentation": ALIASES}}},
        "CreateAliasRequest": {"type": "structure", "required": ["TargetKeyId"], "members": {
            "TargetKeyId": {"shape": "KeyIdType", "documentation": KEY_ONLY}}},
        "KeyIdType": {"type": "string", "min": 1, "max": 2048},
        "LimitType": {"type": "integer"},
    },
}


def read(model: dict = MODEL) -> dict:
    document: dict = {}
    k.key_identifiers(model, document)
    return document["keyIdentifiers"]


def test_a_member_naming_the_key_by_its_key_id_or_key_arn_alone_refuses_an_alias():
    # Either wording, a required member or not; not a member taking an alias. One of an operation the model gives no
    # InvalidArnException but NotFoundException reads an alias as a key ID naming no key.
    assert read() == {"shape": "KeyIdType", "aliasRefused": {
        "EnableKey": ["KeyId"], "GetKeyLastUsage": ["KeyId"], "ListAliases": ["KeyId"]},
        "aliasNamesNoKey": {"CreateAlias": ["TargetKeyId"]}}


def test_a_key_only_member_of_an_operation_giving_neither_error_is_refused():
    unanswered = deepcopy(MODEL)
    unanswered["operations"]["CreateAlias"]["errors"] = [{"shape": "AlreadyExistsException"}]
    with pytest.raises(ValueError, match="CreateAlias names its TargetKeyId's key by its key ID or key ARN alone but "
                                         "gives neither InvalidArnException nor NotFoundException"):
        read(unanswered)


def test_a_model_naming_no_key_that_way_is_refused():
    reworded = deepcopy(MODEL)
    for shape in reworded["shapes"].values():
        for member in shape.get("members", {}).values():
            member["documentation"] = member.get("documentation", "").replace("key ID or key ARN", "key")
    with pytest.raises(ValueError, match="names no member's key by its key ID or key ARN alone"):
        read(reworded)


def test_key_only_members_of_two_shapes_are_refused():
    split = deepcopy(MODEL)
    split["shapes"]["GetKeyLastUsageRequest"]["members"]["KeyId"]["shape"] = "OtherKeyIdType"
    with pytest.raises(ValueError, match="of shapes KeyIdType, OtherKeyIdType, not one"):
        read(split)


POLICY_NAME = ("<p>Specifies the name of the key policy. If no policy name is specified, the default value is "
               "<code>default</code>. Valid values are <code>default</code> and <code>AWS_RAM</code>.</p>")
PUT_POLICY_NAME = ("<p>The name of the key policy. If no policy name is specified, the default value is "
                   "<code>default</code>. Valid values are <code>default</code> and <code>AWS_RAM</code>, but you can "
                   "set only the <code>default</code> key policy.</p>")
POLICY_MODEL = {
    "operations": {
        "GetKeyPolicy": {"input": {"shape": "GetKeyPolicyRequest"}},
        "PutKeyPolicy": {"input": {"shape": "PutKeyPolicyRequest"}},
        "ScheduleKeyDeletion": {"input": {"shape": "ScheduleKeyDeletionRequest"}},
        "ListKeys": {},
    },
    "shapes": {
        "GetKeyPolicyRequest": {"type": "structure", "members": {
            "PolicyName": {"shape": "PolicyNameType", "documentation": POLICY_NAME}}},
        "PutKeyPolicyRequest": {"type": "structure", "members": {
            "PolicyName": {"shape": "PolicyNameType", "documentation": PUT_POLICY_NAME},
            "Policy": {"shape": "PolicyType", "documentation": "<p>The key policy.</p>"}}},
        "ScheduleKeyDeletionRequest": {"type": "structure", "members": {
            "PendingWindowInDays": {"shape": "PendingWindowInDaysType"},
            "Note": {"shape": "PolicyType"}}},
        "PolicyNameType": {"type": "string", "min": 1, "max": 128},
        "PolicyType": {"type": "string"},
        "PendingWindowInDaysType": {"type": "integer", "min": 1, "max": 365},
    },
}
WINDOW = {"operation": "ScheduleKeyDeletion", "parameter": "PendingWindowInDays", "min": 7, "max": 30, "default": 30,
          "sentences": ["If you include a value, it must be between 7 and 30, inclusive.",
                        "If you do not include a value, it defaults to 30."]}


def policy_names(model: dict = POLICY_MODEL) -> dict:
    document: dict = {}
    k.key_policy_names(model, document)
    return document["keyPolicyNames"]


def test_a_member_documenting_its_key_policy_names_gives_them_its_default_and_the_ones_it_can_set():
    assert policy_names() == {
        "GetKeyPolicy": {"member": "PolicyName", "valid": ["default", "AWS_RAM"], "default": "default"},
        "PutKeyPolicy": {"member": "PolicyName", "valid": ["default", "AWS_RAM"], "default": "default",
                         "settable": ["default"]}}


def test_key_policy_names_without_a_default_among_them_are_refused():
    reworded = deepcopy(POLICY_MODEL)
    member = reworded["shapes"]["GetKeyPolicyRequest"]["members"]["PolicyName"]
    member["documentation"] = member["documentation"].replace("<code>default</code>.", "<code>other</code>.", 1)
    with pytest.raises(ValueError, match="GetKeyPolicy.PolicyName gives no default among its key policy names"):
        policy_names(reworded)


def test_key_policy_names_no_request_can_be_limited_to_setting_are_refused():
    reworded = deepcopy(POLICY_MODEL)
    member = reworded["shapes"]["PutKeyPolicyRequest"]["members"]["PolicyName"]
    member["documentation"] = member["documentation"].replace("you can set only the", "you may write the")
    with pytest.raises(ValueError, match="documents no key policy names a request can set"):
        policy_names(reworded)


def test_a_model_documenting_no_key_policy_names_is_refused():
    reworded = deepcopy(POLICY_MODEL)
    for request in ("GetKeyPolicyRequest", "PutKeyPolicyRequest"):
        reworded["shapes"][request]["members"]["PolicyName"]["documentation"] = "<p>The name.</p>"
    with pytest.raises(ValueError, match="documents no member's key policy names"):
        policy_names(reworded)


def windows(entries: list[dict], model: dict = POLICY_MODEL) -> dict:
    document: dict = {}
    k.ranges(model, document)
    k.parameter_windows(model, document, entries)
    return document


def test_the_model_gives_each_integer_member_its_range():
    assert windows([])["ranges"] == {"ScheduleKeyDeletion": {"PendingWindowInDays": {"min": 1, "max": 365}}}


def test_the_model_gives_each_string_member_its_pattern():
    model = deepcopy(MODEL)
    model["shapes"]["ListAliasesRequest"]["members"]["Marker"] = {"shape": "MarkerType"}
    model["shapes"]["MarkerType"] = {"type": "string", "min": 1, "max": 1024, "pattern": "[\\u0020-\\u00FF]*"}
    document: dict = {}
    k.patterns(model, document)
    assert document["patterns"] == {"ListAliases": {"Marker": "[\\u0020-\\u00FF]*"}}


def test_the_model_gives_each_string_member_its_length():
    # KeyIdType gives a length, MarkerType a minimum alone; the integer LimitType gives none.
    model = deepcopy(MODEL)
    model["shapes"]["ListAliasesRequest"]["members"]["Marker"] = {"shape": "MarkerType"}
    model["shapes"]["MarkerType"] = {"type": "string", "min": 1, "pattern": "[\\u0020-\\u00FF]*"}
    document: dict = {}
    k.lengths(model, document)
    assert document["lengths"]["ListAliases"] == {"KeyId": {"min": 1, "max": 2048}, "Marker": {"min": 1}}
    assert document["lengths"]["EnableKey"] == {"KeyId": {"min": 1, "max": 2048}}


def test_a_string_member_of_a_structure_the_input_carries_is_named_by_its_path():
    model = deepcopy(MODEL)
    model["shapes"]["ListAliasesRequest"]["members"]["Credential"] = {"shape": "CredentialType"}
    model["shapes"]["CredentialType"] = {"type": "structure", "members": {
        "AccessKeyId": {"shape": "AccessKeyIdType"}, "Limit": {"shape": "LimitType"}}}
    model["shapes"]["AccessKeyIdType"] = {"type": "string", "min": 20, "max": 30, "pattern": "^[A-Z2-7]+$"}
    document: dict = {}
    k.lengths(model, document)
    k.patterns(model, document)
    assert document["lengths"]["ListAliases"]["Credential.AccessKeyId"] == {"min": 20, "max": 30}
    assert document["patterns"] == {"ListAliases": {"Credential.AccessKeyId": "^[A-Z2-7]+$"}}


def test_the_model_gives_each_enum_string_member_its_values():
    model = deepcopy(MODEL)
    model["shapes"]["ListAliasesRequest"]["members"]["Connectivity"] = {"shape": "ConnectivityType"}
    model["shapes"]["ConnectivityType"] = {"type": "string", "enum": ["PUBLIC_ENDPOINT", "VPC_ENDPOINT_SERVICE"]}
    document: dict = {}
    k.enums(model, document)
    assert document["enums"] == {"ListAliases": {"Connectivity": ["PUBLIC_ENDPOINT", "VPC_ENDPOINT_SERVICE"]}}


def test_a_string_member_the_model_marks_sensitive_is_listed_by_its_path():
    model = deepcopy(MODEL)
    model["shapes"]["ListAliasesRequest"]["members"]["Credential"] = {"shape": "CredentialType"}
    model["shapes"]["CredentialType"] = {"type": "structure", "members": {"Secret": {"shape": "SecretType"}}}
    model["shapes"]["SecretType"] = {"type": "string", "min": 43, "sensitive": True}
    document: dict = {}
    k.sensitive(model, document)
    assert document["sensitive"] == {"ListAliases": ["Credential.Secret"]}


def test_a_vendored_window_inside_the_members_range_is_kept_with_its_default():
    assert windows([WINDOW])["parameterWindows"] == {
        "ScheduleKeyDeletion": {"PendingWindowInDays": {"min": 7, "max": 30, "default": 30}}}


def test_a_window_on_a_member_the_model_gives_no_integer_range_is_refused():
    with pytest.raises(ValueError, match="takes no integer Note with a range"):
        windows([{**WINDOW, "parameter": "Note"}])


def test_a_window_outside_the_members_range_or_a_default_outside_the_window_is_refused():
    with pytest.raises(ValueError, match="takes 7 to 400, outside its range"):
        windows([{**WINDOW, "max": 400}])
    with pytest.raises(ValueError, match="defaults to 31, outside what it takes"):
        windows([{**WINDOW, "default": 31}])


ALIAS_QUOTA = {"name": "Aliases per KMS key", "value": 50, "appliesTo": "Customer created aliases", "adjustable": True,
               "operations": ["CreateAlias", "UpdateAlias"]}
QUOTA_MODEL = {"operations": {
    "CreateAlias": {"errors": [{"shape": "AlreadyExistsException"}, {"shape": "LimitExceededException"}]},
    "UpdateAlias": {"errors": [{"shape": "NotFoundException"}, {"shape": "LimitExceededException"}]},
    "CreateGrant": {"errors": [{"shape": "LimitExceededException"}]}}}


def quotas(entries: list[dict], model: dict = QUOTA_MODEL) -> dict:
    document: dict = {}
    k.resource_quotas(model, document, entries)
    return document["resourceQuotas"]


def test_each_operation_a_quota_is_met_by_takes_it_and_a_quota_met_by_none_is_left_out():
    grants = {"name": "Grants per KMS key", "value": 50000, "appliesTo": "Customer managed keys", "adjustable": True,
              "operations": []}
    aliases = {"name": "Aliases per KMS key", "value": 50, "appliesTo": "Customer created aliases"}
    assert quotas([ALIAS_QUOTA, grants]) == {"CreateAlias": aliases, "UpdateAlias": aliases}


def test_an_operation_answering_no_limit_error_or_meeting_two_quotas_is_refused():
    with pytest.raises(ValueError, match="gives no DeleteAlias answering LimitExceededException"):
        quotas([{**ALIAS_QUOTA, "operations": ["DeleteAlias"]}])
    refusing = deepcopy(QUOTA_MODEL)
    refusing["operations"]["UpdateAlias"]["errors"] = [{"shape": "NotFoundException"}]
    with pytest.raises(ValueError, match="gives no UpdateAlias answering LimitExceededException"):
        quotas([ALIAS_QUOTA], refusing)
    with pytest.raises(ValueError, match="says CreateAlias meets the quotas 'Aliases per KMS key' and 'Other'"):
        quotas([ALIAS_QUOTA, {**ALIAS_QUOTA, "name": "Other", "operations": ["CreateAlias"]}])


MANAGED = {"keys": [{"key": "kms:CallerAccount", "callerAccount": True, "row": "x"},
                    {"key": "kms:EncryptionContextKeys", "row": "y"}],
           "managedKeys": {
               "service": "Amazon EBS",
               "statement": {"Sid": "Allow access through EBS", "Effect": "Allow", "Principal": {"AWS": "*"},
                             "Condition": {"StringEquals": {"kms:CallerAccount": "111122223333",
                                                            "kms:ViaService": "ec2.us-west-2.amazonaws.com"}},
                             "Action": ["kms:Decrypt"], "Resource": "*"},
               "viaServiceSentence": "All AWS managed keys use a kms:ViaService condition key in their key policy "
                                     "document. This condition allows the KMS key to be used only for requests that "
                                     "come from the service that created the KMS key.",
               "viaServices": [{"service": "Amazon Elastic Block Store (Amazon EBS)",
                                "viaService": "ec2.AWS_region.amazonaws.com (EBS only)"},
                               {"service": "Amazon OpenSearch Service",
                                "viaService": "es.AWS_region.amazonaws.com, aoss.AWS_region.amazonaws.com"},
                               {"service": "AWS Systems Manager", "viaService": "ssm.AWS_region.amazonaws.com"}],
               "aliasFormat": "aws/service-name"}}


def managed_key_policy(vendored: dict = MANAGED) -> dict:
    document: dict = {}
    k.managed_key_policy(document, vendored)
    return document["managedKeyPolicy"]


EXAMPLE_POLICY = {"Version": "2012-10-17", "Id": "key-default-1", "Statement": [{
    "Sid": "Enable IAM User Permissions", "Effect": "Allow", "Principal": {"AWS": "arn:aws:iam::111122223333:root"},
    "Action": "kms:*", "Resource": "*"}]}


def default_key_policy(*policies: dict) -> dict:
    document: dict = {}
    k.default_key_policy({"examples": {"GetKeyPolicy": [{"output": {"Policy": json.dumps(policy)}}
                                                       for policy in policies]}}, document)
    return document["defaultKeyPolicy"]


def test_the_default_key_policy_is_the_example_s_for_any_account_and_partition():
    statement = {**EXAMPLE_POLICY["Statement"][0], "Principal": {"AWS": "arn:${Partition}:iam::${Account}:root"}}

    assert default_key_policy(EXAMPLE_POLICY, EXAMPLE_POLICY) == {**EXAMPLE_POLICY, "Statement": [statement]}


def test_examples_printing_no_one_default_key_policy_are_refused():
    with pytest.raises(ValueError, match="print 0 key policies, not one"):
        default_key_policy()
    with pytest.raises(ValueError, match="print 2 key policies, not one"):
        default_key_policy(EXAMPLE_POLICY, {**EXAMPLE_POLICY, "Id": "key-consolepolicy-3"})
    role = [{**EXAMPLE_POLICY["Statement"][0], "Principal": {"AWS": "arn:aws:iam::111122223333:role/ExampleAdminRole"}}]
    with pytest.raises(ValueError, match="is not the default key policy"):
        default_key_policy({**EXAMPLE_POLICY, "Statement": role})
    with pytest.raises(ValueError, match="is not the default key policy"):
        default_key_policy({**EXAMPLE_POLICY, "Statement": EXAMPLE_POLICY["Statement"] * 2})


def test_an_aws_managed_key_s_statement_names_its_caller_s_account_and_its_service_s_via_service_name():
    assert managed_key_policy() == {
        "statement": {"Effect": "Allow", "Principal": {"AWS": "*"},
                      "Condition": {"StringEquals": {"kms:CallerAccount": "${Account}",
                                                     "kms:ViaService": "${ViaService}"}},
                      "Action": ["kms:Decrypt"], "Resource": "*"},
        "aliasPrefix": "aws/",
        # A ViaService name the table gives one service alone ("(EBS only)") is that service's.
        "viaServices": {"aoss": "aoss", "ebs": "ec2", "es": "es", "ssm": "ssm"}}
    # The vendored file is left as it was.
    assert MANAGED["managedKeys"]["statement"]["Sid"] == "Allow access through EBS"


def test_a_statement_or_a_guide_naming_no_caller_s_account_or_no_via_service_name_of_its_table_is_refused():
    changed = deepcopy(MANAGED)
    changed["managedKeys"]["viaServiceSentence"] = "AWS managed keys use a condition key."
    with pytest.raises(ValueError, match="names no key every AWS managed key's policy uses"):
        managed_key_policy(changed)
    changed = deepcopy(MANAGED)
    changed["keys"][0]["callerAccount"] = False
    with pytest.raises(ValueError, match="holds no one caller's account"):
        managed_key_policy(changed)
    changed = deepcopy(MANAGED)
    del changed["managedKeys"]["statement"]["Condition"]["StringEquals"]["kms:ViaService"]
    with pytest.raises(ValueError, match="holds no one caller's account and no kms:ViaService"):
        managed_key_policy(changed)
    changed = deepcopy(MANAGED)
    changed["managedKeys"]["statement"]["Condition"]["StringEquals"]["kms:ViaService"] = "rds.us-west-2.amazonaws.com"
    with pytest.raises(ValueError, match="no ViaService name of the guide's table"):
        managed_key_policy(changed)
    changed = deepcopy(MANAGED)
    changed["managedKeys"]["aliasFormat"] = "service-name"
    with pytest.raises(ValueError, match="holds no prefix before the service's name"):
        managed_key_policy(changed)


ATTESTED_MODEL = {
    "operations": {"Decrypt": {"input": {"shape": "DecryptRequest"}}, "ListKeys": {}},
    "shapes": {
        "DecryptRequest": {"type": "structure", "members": {"Recipient": {"shape": "RecipientInfo"}}},
        "RecipientInfo": {"type": "structure", "members": {"AttestationDocument": {"shape": "DocumentType"}}},
        "DocumentType": {"type": "blob", "min": 1, "max": 262144},
    },
}


def test_the_attestation_document_is_the_one_the_operations_taking_a_recipient_hold():
    document: dict = {}
    k.attestation(ATTESTED_MODEL, document, {"keys": [{"operations": ["Decrypt"]}], "document": {"digest": "SHA384"}})
    assert document["attestation"] == {
        "recipient": "Recipient", "member": "AttestationDocument", "operations": ["Decrypt"], "shape": "DocumentType",
        "length": {"min": 1, "max": 262144}, "age": "age_in_seconds", "serviceNames": "service_names",
        "digest": "SHA384"}


def test_an_attestation_key_on_other_operations_than_the_ones_taking_a_recipient_is_refused():
    with pytest.raises(ValueError, match="on other operations than the ones taking a Recipient: Decrypt"):
        k.attestation(ATTESTED_MODEL, {}, {"keys": [{"operations": ["Decrypt", "Encrypt"]}], "document": {}})
