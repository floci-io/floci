"""Tests for regen_lambda_permission_conditions.py."""
from __future__ import annotations

import copy
import json

import pytest

import regen_lambda_permission_conditions as r

IOT = "https://docs.aws.amazon.com/lambda/latest/dg/services-iot.html"
EXAMPLE = {
    "page": IOT,
    "command": "aws lambda add-permission --function-name my-function \\\n--statement-id iot-events --action "
               "\"lambda:InvokeFunction\" --principal iot.amazonaws.com \\\n--source-arn arn:aws:iot:us-east-1:"
               "123456789012:rule/my-rule \\\n--source-account 123456789012",
    "statement": {"Sid": "iot-events", "Effect": "Allow", "Principal": {"Service": "iot.amazonaws.com"},
                  "Condition": {"ArnLike": {"AWS:SourceArn": "arn:aws:iot:us-east-1:123456789012:rule/my-rule"},
                                "StringEquals": {"AWS:SourceAccount": "123456789012"}}}}
MODEL = {"operations": {"AddPermission": {"input": {"shape": "AddPermissionRequest"}}},
         "shapes": {"AddPermissionRequest": {"type": "structure", "members": {
             **{name: {"shape": "String"} for name in ("FunctionName", "StatementId", "Action", "Principal",
                                                       "SourceArn", "SourceAccount", "PrincipalOrgID",
                                                       "EventSourceToken")},
             "InvokedViaFunctionUrl": {"shape": "Flag"}}},
                    "String": {"type": "string"}, "Flag": {"type": "boolean"}}}
GLOBAL_TYPES = {"aws:SourceArn": "ARN", "aws:SourceAccount": "String", "aws:PrincipalOrgID": "String"}
URLS = "https://docs.aws.amazon.com/lambda/latest/dg/urls-auth.html"
POLICY = {
    "page": URLS,
    "command": "aws lambda add-permission --function-name my-function \\\n  --statement-id UrlPolicyInvokeFunction "
               "\\\n  --action lambda:InvokeFunction \\\n  --principal 444455556666 \\\n  "
               "--invoked-via-function-url",
    "statement": {"Effect": "Allow", "Principal": "*", "Action": "lambda:InvokeFunction",
                  "Condition": {"Bool": {"lambda:InvokedViaFunctionUrl": "true"}}}}
INVOKED = {"key": "lambda:InvokedViaFunctionUrl", "types": ["Bool"], "actions": ["lambda:InvokeFunction"]}
TOKEN = {"key": "lambda:EventSourceToken", "types": ["String"], "actions": ["lambda:InvokeFunction"]}


def source(*examples: dict, policies: tuple[dict, ...] = (), keys: tuple[dict, ...] = ()) -> dict:
    return {"_source": {"pages": []}, "examples": list(examples or [EXAMPLE]), "policies": list(policies),
            "keys": list(keys)}


def build(vendored: dict) -> dict:
    return r.build(vendored, MODEL, GLOBAL_TYPES, "generator", "botocore")


def test_each_key_of_a_printed_condition_is_the_condition_of_the_member_named_as_it_is():
    built = build(source())
    assert built["conditions"] == {"SourceAccount": {"operator": "StringEquals", "key": "AWS:SourceAccount",
                                                     "type": "string"},
                                   "SourceArn": {"operator": "ArnLike", "key": "AWS:SourceArn", "type": "string"}}
    assert built["_source"]["pages"] == [IOT]


def test_an_example_without_a_condition_gives_nothing():
    bare = copy.deepcopy(EXAMPLE)
    del bare["statement"]["Condition"]
    assert build(source(bare))["conditions"] == {}


def test_the_value_a_condition_holds_is_not_read():
    # The API Gateway page gives --source-arn ".../default/GET/" and prints ".../default/GET".
    trailing = _changed(lambda e: e.update(command=e["command"].replace("rule/my-rule", "rule/my-rule/")))
    assert build(source(trailing))["conditions"]["SourceArn"] == {
        "operator": "ArnLike", "key": "AWS:SourceArn", "type": "string"}


def test_a_member_lambda_printed_nothing_for_is_read_from_the_policy_its_command_creates():
    built = build(source(policies=(POLICY,), keys=(INVOKED,)))
    assert built["conditions"]["InvokedViaFunctionUrl"] == {
        "operator": "Bool", "key": "lambda:InvokedViaFunctionUrl", "type": "boolean"}
    assert built["_source"]["pages"] == [IOT, URLS]


def test_the_statement_lambda_printed_wins_over_a_policy():
    policy = _changed(lambda e: e["statement"].update(Condition={"ArnEquals": {
        "aws:SourceArn": "arn:aws:iot:us-east-1:123456789012:rule/my-rule"}}))
    assert build(source(policies=(policy,)))["conditions"]["SourceArn"] == {
        "operator": "ArnLike", "key": "AWS:SourceArn", "type": "string"}


def test_a_member_no_statement_shows_is_the_key_a_granted_action_takes_under_its_type_s_operator():
    assert build(source(keys=(TOKEN,)))["conditions"]["EventSourceToken"] == {
        "operator": "StringEquals", "key": "lambda:EventSourceToken", "type": "string"}


def test_a_key_whose_type_the_statements_give_no_one_operator_is_refused():
    with pytest.raises(ValueError, match="InvokedViaFunctionUrl is .* type Bool the guide's statements give no op"):
        build(source(keys=(INVOKED,)))
    like = _changed(lambda e: e["statement"].update(Condition={"StringLike": {"aws:PrincipalOrgID": "o-a1b2c3d4e5"}}))
    like["command"] += " --principal-org-id o-a1b2c3d4e5"
    with pytest.raises(ValueError, match="type String the guide's statements give StringEquals, StringLike"):
        build(source(policies=(like,), keys=(TOKEN,)))


def _changed(change) -> dict:
    example = copy.deepcopy(EXAMPLE)
    change(example)
    return example


@pytest.mark.parametrize("example, message", [
    (_changed(lambda e: e["statement"]["Condition"]["StringEquals"].update({"AWS:SourceOwner": "999999999999"})),
     "StringEquals AWS:SourceOwner names no member of AddPermission's input"),
    (_changed(lambda e: e.update(command=e["command"].replace("--source-account 123456789012", ""))),
     "(?s)StringEquals AWS:SourceAccount is held though .* does not give SourceAccount"),
])
def test_a_condition_no_member_given_is_named_as_is_refused(example, message):
    with pytest.raises(ValueError, match=message):
        build(source(example))


def test_two_examples_giving_a_member_two_conditions_are_refused():
    other = _changed(lambda e: e["statement"]["Condition"].update(
        {"ArnEquals": e["statement"]["Condition"].pop("ArnLike")}))
    with pytest.raises(ValueError, match="SourceArn is .* in one example and .*ArnEquals"):
        build(source(EXAMPLE, other))


def test_check_compares_the_file_with_what_its_sources_give(tmp_path, monkeypatch):
    src = tmp_path / "source.json"
    src.write_text(json.dumps(source()))
    monkeypatch.setattr(r, "SOURCE", src)
    global_keys = tmp_path / "iam-global-condition-keys.json"
    global_keys.write_text(json.dumps({"keys": {key: {"type": kind} for key, kind in GLOBAL_TYPES.items()}}))
    monkeypatch.setattr(r, "GLOBAL_KEYS", global_keys)
    monkeypatch.setattr(r, "REPO_ROOT", tmp_path)
    output = tmp_path / "lambda-permission-conditions.json"
    assert r.main(["--output", str(output)]) == 0
    assert r.main(["--check", "--output", str(output)]) == 0
    written = json.loads(output.read_text())
    written["_source"]["botocore"] = "botocore 1.45.5 (installed package)"
    output.write_text(json.dumps(written, indent=2) + "\n")
    assert r.main(["--check", "--output", str(output)]) == 0, "where botocore was read from is no part of the data"
    output.write_text(output.read_text().replace("ArnLike", "ArnEquals"))
    assert r.main(["--check", "--output", str(output)]) == 1


def test_the_generated_table_is_what_the_vendored_examples_give():
    assert r.main(["--check"]) == 0
