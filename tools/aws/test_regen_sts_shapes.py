"""What a session GetFederationToken or GetSessionToken creates can call is read from the vendored API reference,
against botocore's STS operations."""
from __future__ import annotations

import pytest

import regen_sts_shapes as s

MODEL = {"operations": {name: {} for name in (
    "AssumeRole", "GetCallerIdentity", "GetFederationToken", "GetSessionToken", "GetWebIdentityToken")}}
LIMITS = {
    "GetSessionToken": {"longTermCaller": True, "iamWithMfa": True,
                        "stsOperations": ["GetWebIdentityToken", "AssumeRole"],
                        "sentences": ["..."]},
    "GetFederationToken": {"longTermCaller": True, "iamWithMfa": False, "stsOperations": ["GetCallerIdentity"],
                           "sentences": ["..."]},
}


def read(limits: dict = LIMITS) -> dict:
    document = {}
    s.session_limits(MODEL, document, limits)
    return document["sessionLimits"]


def test_each_session_keeps_its_mfa_reading_and_the_sts_operations_it_can_call_in_name_order():
    assert read() == {
        "GetFederationToken": {"longTermCaller": True, "iamWithMfa": False, "stsOperations": ["GetCallerIdentity"]},
        "GetSessionToken": {"longTermCaller": True, "iamWithMfa": True,
                            "stsOperations": ["AssumeRole", "GetWebIdentityToken"]},
    }


def test_an_operation_the_model_does_not_define_is_refused():
    with pytest.raises(ValueError, match="has no operation GetScopedCredentials, which the API reference names for "
                                         "GetFederationToken's sessions"):
        read({**LIMITS, "GetFederationToken": {**LIMITS["GetFederationToken"],
                                               "stsOperations": ["GetCallerIdentity", "GetScopedCredentials"]}})
    with pytest.raises(ValueError, match="has no operation GetOtherToken"):
        read({"GetOtherToken": LIMITS["GetSessionToken"]})


def test_the_session_limits_namespaces_are_each_models_signing_name():
    document = {}
    s.session_namespaces({"metadata": {"endpointPrefix": "sts"}},
                         {"metadata": {"endpointPrefix": "iam", "signingName": "iam"}}, document)
    assert document["sessionNamespaces"] == {"iam": "iam", "sts": "sts"}


def test_no_limits_are_refused():
    with pytest.raises(ValueError, match="gives no session limits"):
        read({})


def test_the_vendored_file_holds_what_the_generator_reads_from_the_vendored_reference():
    assert s.fetch_sts_session_limits.OUTPUT.exists()
    assert s.main(["--check"]) == 0


def mfa_model(**requests: dict) -> dict:
    """A model whose operations' requests hold the members given, each documented as given."""
    return {"metadata": {"endpointPrefix": "sts"},
            "operations": {name: {"input": {"shape": name + "Request"}} for name in requests} | {"Bare": {}},
            "shapes": {name + "Request": {"type": "structure", "members": {
                member: {"shape": "String", "documentation": documentation}
                for member, documentation in members.items()}} for name, members in requests.items()}}


DEVICE = "<p>The identification number of the MFA device that is associated with the user.</p>"
CODE = "<p>The value provided by the MFA device, if MFA is required.</p>"


def test_the_members_passing_an_mfa_device_and_its_code_are_read_by_action_from_their_documentation():
    document = {}
    s.mfa_members(mfa_model(AssumeRole={"RoleArn": "<p>The role.</p>", "SerialNumber": DEVICE, "TokenCode": CODE},
                            GetSessionToken={"Device": DEVICE, "Code": CODE},
                            GetCallerIdentity={}), document)
    assert document["mfaMembers"] == {"sts:AssumeRole": {"device": "SerialNumber", "code": "TokenCode"},
                                      "sts:GetSessionToken": {"device": "Device", "code": "Code"}}


@pytest.mark.parametrize("requests, problem", [
    ({"AssumeRole": {"SerialNumber": DEVICE}}, "not one device and one code"),
    ({"AssumeRole": {"SerialNumber": DEVICE, "Other": DEVICE, "TokenCode": CODE}}, "not one device and one code"),
    ({"AssumeRole": {"RoleArn": "<p>The role.</p>"}}, "documents no request passing MFA information"),
])
def test_mfa_members_that_are_not_one_device_and_one_code_are_refused(requests, problem):
    with pytest.raises(ValueError, match=problem):
        s.mfa_members(mfa_model(**requests), {})


LIMIT = "<p>The ARNs of the IAM managed policies. You can provide up to {} managed policy ARNs. However, ...</p>"


def test_the_managed_policy_arns_each_request_may_name_are_read_by_operation_from_their_documentation():
    document = {}
    s.policy_arn_limits(mfa_model(AssumeRole={"RoleArn": "<p>The role.</p>", "PolicyArns": LIMIT.format(10)},
                                  GetFederationToken={"Name": "<p>A name.</p>", "Arns": LIMIT.format(5)},
                                  GetCallerIdentity={}), document)
    assert document["policyArnLimits"] == {"AssumeRole": {"member": "PolicyArns", "limit": 10},
                                           "GetFederationToken": {"member": "Arns", "limit": 5}}


@pytest.mark.parametrize("requests, problem", [
    ({"AssumeRole": {"PolicyArns": LIMIT.format(10), "Other": LIMIT.format(10)}}, "not one member with one number"),
    ({"AssumeRole": {"PolicyArns": LIMIT.format(10) + LIMIT.format(5)}}, "not one member with one number"),
    ({"AssumeRole": {"RoleArn": "<p>The role.</p>"}}, "documents no request member naming managed policy ARNs"),
])
def test_managed_policy_arn_limits_that_are_not_one_member_with_one_number_are_refused(requests, problem):
    with pytest.raises(ValueError, match=problem):
        s.policy_arn_limits(mfa_model(**requests), {})


ROLE_DEFAULT = "<p>The duration. By default, the value is set to {} seconds.</p>"
TOKEN_DEFAULT = ("<p>Acceptable durations range from 900 seconds (15 minutes) to 129,600 seconds (36 hours), with "
                 "{} seconds (12 hours) as the default. Sessions obtained using root user credentials are restricted "
                 "to a maximum of {} seconds (one hour).</p>")
JWT_DEFAULT = "<p>If not specified, the default duration is {} seconds (5 minutes).</p>"


def test_the_default_duration_of_each_session_and_its_root_maximum_are_read_from_their_documentation():
    document = {}
    s.durations(mfa_model(AssumeRole={"RoleArn": "<p>The role.</p>", "DurationSeconds": ROLE_DEFAULT.format(3600)},
                          GetFederationToken={"DurationSeconds": TOKEN_DEFAULT.format("43,200", "3,600")},
                          GetWebIdentityToken={"Lifetime": JWT_DEFAULT.format(300)},
                          GetCallerIdentity={}), document)
    assert document["durations"] == {
        "AssumeRole": {"member": "DurationSeconds", "default": 3600},
        "GetFederationToken": {"member": "DurationSeconds", "default": 43200, "rootMaximum": 3600},
        "GetWebIdentityToken": {"member": "Lifetime", "default": 300}}


@pytest.mark.parametrize("requests, problem", [
    ({"AssumeRole": {"DurationSeconds": ROLE_DEFAULT.format(3600), "Other": ROLE_DEFAULT.format(900)}},
     "not one member with one default"),
    ({"AssumeRole": {"DurationSeconds": ROLE_DEFAULT.format(3600) + JWT_DEFAULT.format(300)}},
     "not one member with one default"),
    ({"AssumeRole": {"DurationSeconds": "<p>Sessions obtained using root user credentials are restricted to a maximum "
                                        "of 3,600 seconds (one hour).</p>"}}, "a root maximum and no default"),
    ({"AssumeRole": {"RoleArn": "<p>The role.</p>"}}, "documents no request member with a default duration"),
])
def test_durations_that_are_not_one_member_with_one_default_are_refused(requests, problem):
    with pytest.raises(ValueError, match=problem):
        s.durations(mfa_model(**requests), {})
