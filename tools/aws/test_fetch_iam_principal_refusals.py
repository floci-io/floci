"""Tests for fetch_iam_principal_refusals.py: what IAM answers a policy document naming a principal it refuses."""

from __future__ import annotations

import ast
import io
import json
import tarfile

import pytest

import fetch_iam_principal_refusals as f

COMMIT = "0123456789abcdef0123456789abcdef01234567"


def trust(principal: dict, element: str = "Principal") -> str:
    return json.dumps({"Version": "2012-10-17", "Statement": [
        {"Effect": "Allow", element: principal, "Action": "sts:AssumeRole"}]})


def refusal(code: str, message: str, status: int = 400) -> dict:
    return {"status": status, "body": {"ErrorResponse": {"Error": {"Type": "Sender", "Code": code,
                                                                   "Message": message}}}}


def step(operation: str, body: dict, output: dict) -> dict:
    return {"service": "iam", "operation": operation, "input": {"body": body}, "output": output}


GHOST = "arn:aws:iam::{{account}}:user/{{ghost_user}}"
RECORDING = {"id": "iam-trust", "steps": [
    step("CreateRole", {"AssumeRolePolicyDocument": trust({"AWS": GHOST})},
         refusal("MalformedPolicyDocument", f'Invalid principal in policy: "AWS":"{GHOST}"')),
    step("CreateRole", {"AssumeRolePolicyDocument": trust({"Service": "lambda"})},
         refusal("MalformedPolicyDocument", 'Invalid principal in policy: "SERVICE":"lambda"')),
    step("CreateRole", {"AssumeRolePolicyDocument": trust({"Service": "lambda.amazonaws.com"})},
         {"status": 200, "body": {}}),
    # The wildcard the document names is in the message by coincidence: the message names the simulated resource.
    step("SimulatePrincipalPolicy", {"PolicySourceArn": "arn:aws:iam::{{account}}:user/dev",
                                     "ResourcePolicy": trust({"AWS": "*"})},
         refusal("InvalidInput", "Invalid Entity Arn: * does not clearly define entity type and name.")),
    # A refusal naming no principal of the document.
    step("CreateRole", {"AssumeRolePolicyDocument": trust({"AWS": "arn:aws:iam::{{account}}:root"})},
         refusal("MalformedPolicyDocument", "Has prohibited field Resource")),
]}
CHECK = '''
_UNRESOLVED = "MalformedPolicyDocument"


def run(ctx):
    iam = ctx.client("iam")
    ghost_arn = f"arn:aws:iam::{ctx.account}:role/ghost"
    ghost_doc = json.dumps({"Statement": [{"Effect": "Allow", "Principal": {"AWS": ["arn:x", ghost_arn]},
                                          "Action": "sts:AssumeRole"}]})
    try:
        iam.update_assume_role_policy(RoleName="target", PolicyDocument=ghost_doc)
        code = None
    except ClientError as exc:
        err = exc.response.get("Error", {})
        code, message = err.get("Code"), err.get("Message") or ""
    assert code == _UNRESOLVED, code
    assert message == f'Invalid principal in policy: "AWS":"{ghost_arn}"', message
'''
MODEL = {
    "operations": {name: {} for name in ("CreateRole", "UpdateAssumeRolePolicy", "SimulatePrincipalPolicy")},
    "shapes": {
        "MalformedPolicyDocumentException": {"type": "structure", "exception": True,
                                             "error": {"code": "MalformedPolicyDocument", "httpStatusCode": 400}},
        "InvalidInputException": {"type": "structure", "exception": True,
                                  "error": {"code": "InvalidInput", "httpStatusCode": 400}},
    },
}


def archive(files: dict[str, str]) -> bytes:
    buffer = io.BytesIO()
    with tarfile.open(fileobj=buffer, mode="w:gz", format=tarfile.PAX_FORMAT,
                      pax_headers={"comment": COMMIT}) as tar:
        for path, source in files.items():
            data = source.encode()
            info = tarfile.TarInfo("suite-main/" + path)
            info.size = len(data)
            tar.addfile(info, io.BytesIO(data))
    return buffer.getvalue()


def build(files: dict[str, str] | None = None) -> dict:
    read = {f.ARCHIVE: f.read_suite(archive(files if files is not None else {
        "wire/iam/trust.json": json.dumps(RECORDING),
        "behavioral/iam/check_ghost.py": CHECK,
    }))}
    return f.build(read.__getitem__, MODEL, "botocore test")


def test_each_refusal_naming_a_principal_and_its_type_gives_its_operations_message():
    refusals = build()["refusals"]

    assert list(refusals) == ["MalformedPolicyDocument"]
    malformed = refusals["MalformedPolicyDocument"]
    assert (malformed["shape"], malformed["status"]) == ("MalformedPolicyDocumentException", 400)
    messages = {operation: {kind: entry["message"] for kind, entry in kinds.items()}
                for operation, kinds in malformed["messages"].items()}
    assert messages == {
        "CreateRole": {"AWS": 'Invalid principal in policy: "AWS":"{principal}"',
                       "Service": 'Invalid principal in policy: "SERVICE":"{principal}"'},
        "UpdateAssumeRolePolicy": {"AWS": 'Invalid principal in policy: "AWS":"{principal}"'},
    }
    assert malformed["messages"]["UpdateAssumeRolePolicy"]["AWS"]["sources"] == [
        f"{f.SUITE}/blob/{COMMIT}/behavioral/iam/check_ghost.py"]


def test_each_refusal_gives_the_elements_of_the_principal_block_its_documents_name_the_principal_under():
    refusals = build()["refusals"]["MalformedPolicyDocument"]["messages"]
    assert {operation: {kind: entry["elements"] for kind, entry in kinds.items()}
            for operation, kinds in refusals.items()} == {
        "CreateRole": {"AWS": ["Principal"], "Service": ["Principal"]},
        "UpdateAssumeRolePolicy": {"AWS": ["Principal"]},
    }
    denied = {"id": "denied", "steps": [step("CreateRole", {"AssumeRolePolicyDocument": trust({"AWS": GHOST},
                                                                                               "NotPrincipal")},
                                             refusal("MalformedPolicyDocument",
                                                     f'Invalid principal in policy: "AWS":"{GHOST}"'))]}
    both = build({"wire/iam/trust.json": json.dumps(RECORDING), "wire/iam/denied.json": json.dumps(denied)})
    assert both["refusals"]["MalformedPolicyDocument"]["messages"]["CreateRole"]["AWS"]["elements"] == [
        "NotPrincipal", "Principal"]


def test_two_messages_for_one_operation_and_type_are_refused():
    other = {"id": "other", "steps": [step("CreateRole", {"AssumeRolePolicyDocument": trust({"AWS": GHOST})},
                                           refusal("MalformedPolicyDocument", f'Bad principal "AWS" {GHOST}'))]}

    with pytest.raises(ValueError, match="two messages of CreateRole"):
        build({"wire/iam/trust.json": json.dumps(RECORDING), "wire/iam/other.json": json.dumps(other)})


def test_a_status_other_than_the_models_is_refused():
    other = {"id": "other", "steps": [step("CreateRole", {"AssumeRolePolicyDocument": trust({"AWS": GHOST})},
                                           refusal("MalformedPolicyDocument",
                                                   f'Invalid principal in policy: "AWS":"{GHOST}"', 403))]}

    with pytest.raises(ValueError, match="status 403"):
        build({"wire/iam/other.json": json.dumps(other)})


def test_a_check_is_read_whole_only_with_a_code_and_a_message_naming_a_principal_type_it_writes():
    codes = {"MalformedPolicyDocument"}
    assert f.may_refuse(ast.parse(CHECK), codes)
    assert not f.may_refuse(ast.parse(CHECK.replace('"MalformedPolicyDocument"', '"Other"')), codes)
    assert not f.may_refuse(ast.parse(CHECK.replace('policy: "AWS"', 'policy: "Role"')), codes)
    assert not f.may_refuse(ast.parse(CHECK.replace('"Principal"', '"Resource"')), codes)


def test_a_suite_recording_no_refusal_of_a_principal_is_refused():
    with pytest.raises(ValueError, match="no refusal of a principal"):
        build({"behavioral/iam/check_other.py": "def run(ctx):\n    assert {'Principal': 1}\n"})
