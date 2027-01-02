#!/usr/bin/env python3
"""Tests for regen_iam_access_denied_forms.py."""
from __future__ import annotations

import json

import pytest

import regen_iam_access_denied_forms as r

V1 = "User '{caller}' is not authorized to perform '{action}' on resource '{resource}'"
V2 = "User '{caller}' is not authorized to perform '{action}'"
GUIDE = "User: {caller} is not authorized to perform: {action} on resource: {resource} {reason}"
NONE = "User: {caller} is not authorized to perform: {action} {reason}"
OPERATION = "User: {caller} is not authorized to perform this operation"


def seen(api, form, resource="arn", typed=True, check="behavioral/x/check.py", action="ses:SendEmail"):
    return {"check": check, "api": api, "action": action, "resource": resource,
            "actionHasResourceType": typed, "form": form}


def whole(**forms) -> dict:
    return {api: {"forms": given, "actions": {}} for api, given in forms.items()}


BOTOCORE = {
    "ses": {"signingName": "ses", "protocol": "query", "apiVersion": "2010-12-01", "endpoint": "email"},
    "sesv2": {"signingName": "ses", "protocol": "rest-json", "apiVersion": "2019-09-27", "endpoint": "email"},
    "secretsmanager": {"signingName": "secretsmanager", "protocol": "json", "apiVersion": "2017-10-17",
                       "endpoint": "secretsmanager"},
    "events": {"signingName": "events", "protocol": "json", "apiVersion": "2015-10-07", "endpoint": "events"},
    "eventbridgev2": {"signingName": "events", "protocol": "smithy-rpc-v2-cbor", "apiVersion": "2025-05-15",
                      "endpoint": "eventsv2"},
}


def named(api: str) -> dict:
    return {key: BOTOCORE[api][key] for key in ("signingName", "protocol", "apiVersion")}


def source(observations: list[dict]) -> dict:
    return {"_source": {"suite": "https://github.com/suite", "commit": "f" * 40}, "observations": observations}


def test_an_api_takes_the_form_every_message_of_it_agrees_on_by_the_resource_refused():
    forms = r.forms([seen("ses", V1), seen("ses", V1, check="behavioral/y/check.py"),
                     seen("sesv2", V2, resource=None, typed=False)])
    assert forms == whole(ses={"arn": V1}, sesv2={"*": V2})


def test_two_forms_of_one_action_on_one_resource_give_it_none():
    assert r.forms([seen("ses", V1), seen("ses", GUIDE), seen("ses", NONE, resource="*")]) == whole(ses={"*": NONE})


def test_where_an_api_s_forms_disagree_each_action_takes_the_one_its_own_agree_on():
    forms = r.forms([seen("sesv2", V1), seen("sesv2", GUIDE, action="ses:CreateContactList"),
                     seen("sesv2", GUIDE, action="ses:DeleteContact"), seen("sesv2", V1, action="SES:SENDEMAIL")])
    assert forms == {"sesv2": {"forms": {}, "actions": {"SES:SENDEMAIL": {"arn": V1},
                                                        "ses:CreateContactList": {"arn": GUIDE},
                                                        "ses:DeleteContact": {"arn": GUIDE}}}}


def test_a_message_naming_no_reason_agrees_with_the_form_naming_one():
    without = GUIDE.removesuffix(" {reason}")
    assert r.forms([seen("kafka", GUIDE), seen("kafka", without, action="kafka:DescribeClusterV2")]) == whole(
        kafka={"arn": GUIDE})
    assert r.forms([seen("lambda-microvms", without)]) == whole(**{"lambda-microvms": {"arn": without}})


def test_a_message_naming_no_resource_of_a_typed_action_gives_only_that_action_a_form():
    forms = r.forms([seen("lambda-microvms", OPERATION, resource=None, action="lambda:ListMicrovmImageBuilds"),
                     seen("lambda-microvms", GUIDE, action="lambda:DeleteMicrovmImage")])
    assert forms == {"lambda-microvms": {"forms": {"arn": GUIDE}, "actions": {
        "lambda:ListMicrovmImageBuilds": {"*": OPERATION, "arn": OPERATION}}}}


def test_an_api_s_form_names_the_action_so_this_operation_on_every_message_goes_to_each_action():
    forms = r.forms([seen("x", OPERATION, resource=None, typed=False, action="x:ListThings"),
                     seen("x", OPERATION, resource=None, typed=False, action="x:ListOthers")])
    assert forms == {"x": {"forms": {}, "actions": {"x:ListOthers": {"*": OPERATION}, "x:ListThings": {"*": OPERATION}}}}


def test_a_refusal_naming_the_caller_s_account_in_its_place_is_no_form_of_the_caller_s():
    account = "User with accountId: {account} is not authorized to perform: {action} on resource: {resource}"
    forms = r.forms([seen("logs", account, action="logs:PutSubscriptionFilter"),
                     seen("logs", GUIDE, action="logs:PutLogEvents")])
    assert forms == {"logs": {"forms": {}, "actions": {"logs:PutLogEvents": {"arn": GUIDE}}}}


def test_a_message_naming_its_resource_in_words_or_no_api_gives_none():
    assert r.forms([seen("ses", V1), seen("ses", V1, resource="named"), seen(None, V1)]) == {}


def test_a_message_naming_no_action_of_its_own_is_any_action_s():
    forms = r.forms([seen("ses", V1), seen("ses", GUIDE, action="ses:ListIdentities"),
                     seen("ses", NONE, resource=None, typed=None, action=None)])
    assert forms == {}


def test_a_message_of_an_api_worded_in_no_form_read_gives_that_api_none():
    unread = {**seen("ses", None, resource=None, typed=None, action=None),
              "message": "User: {} is not authorized to perform: x"}
    assert r.forms([seen("ses", V1), seen("ses", NONE, resource="*"), unread, seen("sesv2", V2, resource="*"),
                    {**unread, "api": None}]) == whole(sesv2={"*": V2})


class Measured:
    """A vendored source recording refusals, as REFUSAL_SOURCES registers one."""
    OUTPUT = None

    @staticmethod
    def refusals(vendored: dict) -> list[dict]:
        return [{"api": "sesv2", "page": vendored["page"], "message": message} for message in vendored["messages"]]


def test_each_refusal_a_registered_source_records_is_read_as_the_suite_s_are(tmp_path):
    vendored = tmp_path / "measured.json"
    vendored.write_text(json.dumps({"page": "https://example/capture.json", "messages": [
        "User 'arn:aws:sts::000000000000:assumed-role/r/s' is not authorized to perform 'ses:SendEmail' on resource "
        "'arn:aws:ses:us-east-1:000000000000:identity/{FromEmailAddress}'"]}))
    Measured.OUTPUT = vendored
    assert r.refused((Measured,)) == [{"check": "https://example/capture.json", "api": "sesv2",
                                       "action": "ses:SendEmail", "resource": "arn", "actionHasResourceType": None,
                                       "form": V1}]
    vendored.write_text(json.dumps({"page": "https://example/capture.json", "messages": ["User is not authorized"]}))
    with pytest.raises(SystemExit, match="worded in no form read"):
        r.refused((Measured,))


def test_the_ses_address_source_s_refusals_are_registered():
    assert r.fetch_ses_address_conditions in r.REFUSAL_SOURCES
    assert {(entry["api"], entry["action"], entry["form"]) for entry in r.refused()} == {
        ("sesv2", "ses:SendEmail", V1)}


def test_each_api_is_named_with_those_signed_alike():
    built = r.build(source([seen("ses", V1), seen("secretsmanager", NONE, resource="*")]), BOTOCORE, "botocore",
                    [seen("sesv2", V1), seen("sesv2", V2, resource="*", action="ses:GetAccount")])
    assert built["apis"] == {
        "secretsmanager": {**named("secretsmanager"), "signedAlike": [], "forms": {"*": NONE}},
        "ses": {**named("ses"), "signedAlike": ["rest-json/2019-09-27"], "forms": {"arn": V1}},
        "sesv2": {**named("sesv2"), "signedAlike": ["query/2010-12-01"], "forms": {"*": V2, "arn": V1}},
    }
    assert built["_source"]["commit"] == "f" * 40
    assert built["_source"]["refusals"] == ["tools/aws/sources/ses-address-condition-keys.json"]


def test_an_unversioned_api_signed_as_another_is_told_apart_by_its_endpoint():
    built = r.build(source([seen("events", GUIDE), seen("eventbridgev2", GUIDE)]), BOTOCORE, "botocore")["apis"]
    assert (built["events"]["endpoint"], built["eventbridgev2"]["endpoint"]) == ("events", "eventsv2")
    shared = {**BOTOCORE, "eventbridgev2": {**BOTOCORE["eventbridgev2"], "endpoint": "events"}}
    assert "endpoint" not in r.build(source([seen("events", GUIDE)]), shared, "botocore")["apis"]["events"]


def test_an_api_with_one_measured_message_answers_every_refusal_with_it():
    cited = "measured, https://example/capture"
    built = r.build(source([seen("ses", V1)]), BOTOCORE, "botocore", None, {"sesv2": ("Access denied.", cited)})
    assert built["apis"]["sesv2"]["forms"] == {"*": "Access denied.", "arn": "Access denied."}
    for messages, error in (({"ses": ("Access denied.", cited)}, "is not needed"),
                            ({"sesv2": ("Access denied.", "measured")}, "cites no https:// link"),
                            ({"sesv2": (V1, cited)}, "names a part of the refusal"),
                            ({"nosuch": ("Access denied.", cited)}, "botocore does not model")):
        with pytest.raises(SystemExit, match=error):
            r.build(source([seen("ses", V1)]), BOTOCORE, "botocore", None, messages)


def test_an_api_botocore_does_not_model_stops_the_build():
    with pytest.raises(SystemExit, match="botocore does not model"):
        r.build(source([seen("nosuch", V1)]), BOTOCORE, "botocore")


def test_apis_reads_each_models_latest_version(tmp_path):
    for name, version, metadata in (("ses", "2010-12-01", {"protocol": "query", "endpointPrefix": "email",
                                                            "signingName": "ses"}),
                                    ("sesv2", "2019-09-27", {"protocols": ["rest-json"], "endpointPrefix": "email",
                                                              "signingName": "ses"}),
                                    ("glue", "2017-03-31", {"protocol": "json", "endpointPrefix": "glue"})):
        model = tmp_path / name / version
        model.mkdir(parents=True)
        (model / "service-2.json").write_text(json.dumps({"metadata": {**metadata, "apiVersion": version}}))
    assert r.apis(tmp_path) == {
        "glue": {"signingName": "glue", "protocol": "json", "apiVersion": "2017-03-31", "endpoint": "glue"},
        "ses": {"signingName": "ses", "protocol": "query", "apiVersion": "2010-12-01", "endpoint": "email"},
        "sesv2": {"signingName": "ses", "protocol": "rest-json", "apiVersion": "2019-09-27", "endpoint": "email"},
    }


def test_check_compares_the_table_with_what_its_source_gives(tmp_path, monkeypatch):
    data = tmp_path / "botocore"
    model = data / "ses" / "2010-12-01"
    model.mkdir(parents=True)
    (model / "service-2.json").write_text(json.dumps({"metadata": {
        "protocol": "query", "endpointPrefix": "email", "signingName": "ses", "apiVersion": "2010-12-01"}}))
    src = tmp_path / "source.json"
    src.write_text(json.dumps(source([seen("ses", V1)])))
    output = tmp_path / "forms.json"
    monkeypatch.setattr(r, "SOURCE", src)
    monkeypatch.setattr(r, "OUTPUT", output)
    monkeypatch.setattr(r, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(r, "REFUSAL_SOURCES", ())
    monkeypatch.setattr(r, "MEASURED_MESSAGES", {})
    assert r.main(["--botocore-data", str(data)]) == 0
    assert r.main(["--check", "--botocore-data", str(data)]) == 0
    output.write_text(output.read_text().replace("on resource '{resource}'", "on resource {resource}"))
    assert r.main(["--check", "--botocore-data", str(data)]) == 1


def test_the_table_gives_ses_its_forms():
    table = json.loads(r.OUTPUT.read_text(encoding="utf-8"))["apis"]
    assert table["ses"]["forms"] == {"arn": V1}
    assert table["sesv2"]["forms"] == {}
    assert table["sesv2"]["actions"]["ses:SendEmail"] == {"arn": V1}
    assert table["sesv2"]["actions"]["ses:ApplyTrackingConfigurationOverrides"] == {"*": V2}
    assert table["sesv2"]["actions"]["ses:PutSuppressedDestination"] == {"*": GUIDE}
    assert table["ses"]["signingName"] == table["sesv2"]["signingName"] == "ses"


def test_the_table_gives_eventbridge_v2_its_message():
    table = json.loads(r.OUTPUT.read_text(encoding="utf-8"))["apis"]
    assert table["eventbridgev2"]["forms"] == {"*": "Access denied.", "arn": "Access denied."}
    assert table["events"]["forms"] == {"arn": GUIDE}


def test_the_table_gives_no_form_naming_an_account():
    table = json.loads(r.OUTPUT.read_text(encoding="utf-8"))["apis"]
    assert "{account}" not in json.dumps(table)
    assert "logs:PutSubscriptionFilter" not in table["logs"]["actions"]


def test_the_table_gives_lambda_microvms_its_operation_form():
    actions = json.loads(r.OUTPUT.read_text(encoding="utf-8"))["apis"]["lambda-microvms"]["actions"]
    assert actions["lambda:ListMicrovmImageBuilds"] == {"*": OPERATION, "arn": OPERATION}
