"""Tests for regen_kms_shapes.py: the key members KMS refuses an alias in, read from botocore's documentation."""
from __future__ import annotations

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
    # Either wording, a required member or not; not a member taking an alias, nor one of an operation the model
    # gives no InvalidArnException, which KMS could not answer it with.
    assert read() == {"shape": "KeyIdType", "aliasRefused": {
        "EnableKey": ["KeyId"], "GetKeyLastUsage": ["KeyId"], "ListAliases": ["KeyId"]}}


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
