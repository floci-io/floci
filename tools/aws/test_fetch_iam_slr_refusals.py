#!/usr/bin/env python3
"""Tests for fetch_iam_slr_refusals.py, on checks in the layout of AWS's evaluation suite's checks of IAM around
service-linked roles."""

from __future__ import annotations

import json

import pytest

import fetch_iam_slr_refusals as f

# A check of one call's answers, laid out as the suite's CreateRole check is: a table of what each request is
# answered, the requests beside it, one accepted, and the loop making them.
TABLED = '''
CHECK = "create-role-reserved"

_EXPECTED = {
    "ordinary": "OK",
    "reserved-path": ("InvalidInput", "Paths beginning with '/aws-service-role' are reserved for AWS Service Linked Roles"),
    "reserved-name-prefix": ("InvalidInput", "Role name prefix AWSServiceRoleFor can only be used for AWS Service Linked Roles"),
}


def run(ctx):
    iam = ctx.client("iam")
    requests = {
        "ordinary": (ctx.unique_name("sim2real-ordinary-"), "/sim2real/"),
        "reserved-path": (ctx.unique_name("sim2real-reserved-"), "/aws-service-role/"),
        "reserved-name-prefix": (ctx.unique_name("AWSServiceRoleForSim2real"), "/"),
    }
    for label, (name, path) in requests.items():
        try:
            iam.create_role(RoleName=name, Path=path, AssumeRolePolicyDocument="{}")
        except Exception:
            pass
        iam.delete_role(RoleName=name)
'''

# A check asserting the code and the message of each refusal, laid out as the suite's are: the message built as an
# f-string of the role's name, then compared, beside a control refusal whose message holds a value no request passes.
ASSERTED = '''
CHECK = "service-linked-role-protected"


def _error(fn):
    return "code", "message"


def run(ctx):
    iam = ctx.client("iam")
    role_name = "AWSServiceRoleForExample"
    role_id = iam.get_role(RoleName=role_name)["Role"]["RoleId"]
    control_code, control_message = _error(lambda: iam.delete_role_permissions_boundary(RoleName="ordinary"))
    assert control_code == "NoSuchEntity"
    expected_control = f"Principal {role_id} does not have scope"
    assert control_message == expected_control
    code_delete, msg_delete = _error(lambda: iam.delete_role(RoleName=role_name))
    assert code_delete == "UnmodifiableEntity", "the role should be protected"
    want = (f"Cannot perform the operation on the protected role '{role_name}' - "
            "this role is only modifiable by AWS")
    assert msg_delete == want
    code_attach, msg_attach = _error(lambda: iam.attach_role_policy(RoleName=role_name, PolicyArn="arn"))
    assert code_attach == "UnmodifiableEntity"
    assert msg_attach == want
'''

MODEL = {
    "operations": {"CreateRole": {}, "DeleteRole": {}, "AttachRolePolicy": {}, "DeleteRolePermissionsBoundary": {}},
    "shapes": {
        "InvalidInputException": {"type": "structure", "exception": True,
                                  "error": {"code": "InvalidInput", "httpStatusCode": 400, "senderFault": True}},
        "UnmodifiableEntityException": {"type": "structure", "exception": True,
                                        "error": {"code": "UnmodifiableEntity", "httpStatusCode": 400,
                                                  "senderFault": True}},
        "NoSuchEntityException": {"type": "structure", "exception": True,
                                  "error": {"code": "NoSuchEntity", "httpStatusCode": 404, "senderFault": True}},
    },
}


def built(tabled: str = TABLED, asserted: str = ASSERTED) -> list[dict]:
    served = {f.RAW + name: (tabled if name == f.CHECKS[0] else asserted) for name in f.CHECKS}
    return f.build(served.__getitem__, MODEL, "botocore test")["refusals"]


def test_a_tabled_refusal_is_about_the_member_its_message_names_the_start_of():
    create = [entry for entry in built() if entry["operation"] == "CreateRole"]
    assert [(entry["when"], entry["message"]) for entry in create] == [
        ({"member": "Path", "prefix": "/aws-service-role"},
         "Paths beginning with '/aws-service-role' are reserved for AWS Service Linked Roles"),
        ({"member": "RoleName", "prefix": "AWSServiceRoleFor"},
         "Role name prefix AWSServiceRoleFor can only be used for AWS Service Linked Roles"),
    ]
    assert {(entry["code"], entry["status"]) for entry in create} == {("InvalidInput", 400)}


def test_an_asserted_refusal_names_its_operation_and_the_member_its_message_holds():
    protected = "Cannot perform the operation on the protected role '{RoleName}' - this role is only modifiable by AWS"
    by_operation = {entry["operation"]: entry for entry in built() if "when" not in entry}
    assert by_operation["DeleteRole"]["message"] == protected
    assert by_operation["AttachRolePolicy"]["message"] == protected
    assert by_operation["DeleteRole"]["status"] == 400
    # The control's message holds the role's id, which the request does not pass, so it is left out.
    assert "DeleteRolePermissionsBoundary" not in by_operation


def test_the_same_refusal_asserted_by_several_checks_is_one_entry_naming_each():
    entries = [entry for entry in built() if entry["operation"] == "DeleteRole"]
    assert len(entries) == 1
    assert entries[0]["checks"] == ["service-linked-role-protected"]


def test_a_code_asserted_before_the_call_is_not_taken_for_its_answer():
    reordered = ASSERTED.replace('''    code_attach, msg_attach = _error(lambda: iam.attach_role_policy(RoleName=role_name, PolicyArn="arn"))
    assert code_attach == "UnmodifiableEntity"''', '''    code_attach = "x"
    assert code_attach == "UnmodifiableEntity"
    code_attach, msg_attach = _error(lambda: iam.attach_role_policy(RoleName=role_name, PolicyArn="arn"))''')
    assert "AttachRolePolicy" not in {entry["operation"] for entry in built(asserted=reordered)}


def test_a_message_whose_word_begins_no_refused_value_stops_the_build():
    with pytest.raises(ValueError, match="names no single start"):
        built(tabled=TABLED.replace("Paths beginning with '/aws-service-role'", "Paths of service roles"))


def test_a_tabled_check_without_an_accepted_request_stops_the_build():
    with pytest.raises(ValueError, match="no single request the call accepts"):
        built(tabled=TABLED.replace('"ordinary": "OK",', '"ordinary": ("InvalidInput", "x"),'))


def test_a_check_that_no_longer_asserts_a_refusal_stops_the_build():
    with pytest.raises(ValueError, match="no refusal found"):
        built(asserted='CHECK = "empty"\n\ndef run(ctx):\n    pass\n')


def test_an_operation_the_model_does_not_have_stops_the_build():
    renamed = ASSERTED.replace("iam.delete_role(", "iam.delete_rolez(")
    with pytest.raises(ValueError, match="botocore's IAM model has no"):
        built(asserted=renamed)


def test_the_vendored_file_holds_the_refusals_the_java_reads():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    operations = {entry["operation"] for entry in vendored["refusals"]}
    assert {"CreateRole", "DeleteRole", "AttachRolePolicy", "PutRolePolicy", "UpdateAssumeRolePolicy",
            "DeleteRolePermissionsBoundary"} <= operations
    for entry in vendored["refusals"]:
        assert entry["checks"], entry
        assert ("when" in entry) == (entry["operation"] == "CreateRole"), entry
