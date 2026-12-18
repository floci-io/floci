"""What a session GetFederationToken or GetSessionToken creates can call is read from the vendored API reference,
against botocore's STS operations."""
from __future__ import annotations

import pytest

import regen_sts_shapes as s

MODEL = {"operations": {name: {} for name in (
    "AssumeRole", "GetCallerIdentity", "GetFederationToken", "GetSessionToken", "GetWebIdentityToken")}}
LIMITS = {
    "GetSessionToken": {"iamWithMfa": True, "stsOperations": ["GetWebIdentityToken", "AssumeRole"],
                        "sentences": ["..."]},
    "GetFederationToken": {"iamWithMfa": False, "stsOperations": ["GetCallerIdentity"], "sentences": ["..."]},
}


def read(limits: dict = LIMITS) -> dict:
    document = {}
    s.session_limits(MODEL, document, limits)
    return document["sessionLimits"]


def test_each_session_keeps_its_mfa_reading_and_the_sts_operations_it_can_call_in_name_order():
    assert read() == {
        "GetFederationToken": {"iamWithMfa": False, "stsOperations": ["GetCallerIdentity"]},
        "GetSessionToken": {"iamWithMfa": True, "stsOperations": ["AssumeRole", "GetWebIdentityToken"]},
    }


def test_an_operation_the_model_does_not_define_is_refused():
    with pytest.raises(ValueError, match="has no operation GetScopedCredentials, which the API reference names for "
                                         "GetFederationToken's sessions"):
        read({**LIMITS, "GetFederationToken": {**LIMITS["GetFederationToken"],
                                               "stsOperations": ["GetCallerIdentity", "GetScopedCredentials"]}})
    with pytest.raises(ValueError, match="has no operation GetOtherToken"):
        read({"GetOtherToken": LIMITS["GetSessionToken"]})


def test_no_limits_are_refused():
    with pytest.raises(ValueError, match="gives no session limits"):
        read({})


def test_the_vendored_file_holds_what_the_generator_reads_from_the_vendored_reference():
    assert s.fetch_sts_session_limits.OUTPUT.exists()
    assert s.main(["--check"]) == 0
