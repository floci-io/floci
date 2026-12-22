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
             name: {"shape": "String"} for name in ("FunctionName", "StatementId", "Action", "Principal", "SourceArn",
                                                    "SourceAccount", "PrincipalOrgID")}}}}


def source(*examples: dict) -> dict:
    return {"_source": {"pages": []}, "examples": list(examples or [EXAMPLE])}


def test_each_key_of_a_printed_condition_is_the_condition_of_the_member_named_as_it_is():
    built = r.build(source(), MODEL, "generator", "botocore")
    assert built["conditions"] == {"SourceAccount": {"operator": "StringEquals", "key": "AWS:SourceAccount"},
                                   "SourceArn": {"operator": "ArnLike", "key": "AWS:SourceArn"}}
    assert built["_source"]["pages"] == [IOT]


def test_an_example_without_a_condition_gives_nothing():
    bare = copy.deepcopy(EXAMPLE)
    del bare["statement"]["Condition"]
    assert r.build(source(bare), MODEL, "generator", "botocore")["conditions"] == {}


def test_the_options_of_a_command_are_read_as_the_shell_reads_them():
    assert r.options(EXAMPLE["command"]) == ["function-name", "statement-id", "action", "principal", "source-arn",
                                             "source-account"]
    assert r.options("aws lambda add-permission --invoked-via-function-url --principal '*'") == [
        "invoked-via-function-url", "principal"]


def test_the_value_a_condition_holds_is_not_read():
    # The API Gateway page gives --source-arn ".../default/GET/" and prints ".../default/GET".
    trailing = _changed(lambda e: e.update(command=e["command"].replace("rule/my-rule", "rule/my-rule/")))
    assert r.build(source(trailing), MODEL, "generator", "botocore")["conditions"]["SourceArn"] == {
        "operator": "ArnLike", "key": "AWS:SourceArn"}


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
        r.build(source(example), MODEL, "generator", "botocore")


def test_two_examples_giving_a_member_two_conditions_are_refused():
    other = _changed(lambda e: e["statement"]["Condition"].update(
        {"ArnEquals": e["statement"]["Condition"].pop("ArnLike")}))
    with pytest.raises(ValueError, match="SourceArn is .* in one example and .*ArnEquals"):
        r.build(source(EXAMPLE, other), MODEL, "generator", "botocore")


def test_check_compares_the_file_with_what_its_sources_give(tmp_path, monkeypatch):
    src = tmp_path / "source.json"
    src.write_text(json.dumps(source()))
    monkeypatch.setattr(r, "SOURCE", src)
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
