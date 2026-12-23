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


def seen(api, form, resource="arn", typed=True, check="behavioral/x/check.py"):
    return {"check": check, "api": api, "action": "ses:SendEmail", "resource": resource,
            "actionHasResourceType": typed, "form": form}


BOTOCORE = {
    "ses": {"signingName": "ses", "protocol": "query", "apiVersion": "2010-12-01"},
    "sesv2": {"signingName": "ses", "protocol": "rest-json", "apiVersion": "2019-09-27"},
    "secretsmanager": {"signingName": "secretsmanager", "protocol": "json", "apiVersion": "2017-10-17"},
}


def source(observations: list[dict]) -> dict:
    return {"_source": {"suite": "https://github.com/suite", "commit": "f" * 40}, "observations": observations}


def test_an_api_takes_the_form_every_message_of_it_agrees_on_by_the_resource_refused():
    forms = r.forms([seen("ses", V1), seen("ses", V1, check="behavioral/y/check.py"),
                     seen("sesv2", V2, resource=None, typed=False)])
    assert forms == {"ses": {"arn": V1}, "sesv2": {"*": V2}}


def test_two_forms_of_one_api_on_one_resource_give_it_none():
    assert r.forms([seen("ses", V1), seen("ses", GUIDE), seen("ses", NONE, resource="*")]) == {"ses": {"*": NONE}}


def test_a_message_naming_no_resource_of_a_typed_action_or_one_in_words_or_no_api_gives_none():
    assert r.forms([seen("ses", NONE, resource=None, typed=True), seen("ses", V1, resource="named"),
                    seen(None, V1), seen("ses", NONE, resource=None, typed=None)]) == {}


def test_a_message_of_an_api_worded_in_no_form_read_gives_that_api_none():
    unread = {**seen("ses", None, resource=None, typed=None), "message": "User: {} is not authorized to perform: x"}
    assert r.forms([seen("ses", V1), seen("ses", NONE, resource="*"), unread, seen("sesv2", V2, resource="*"),
                    {**unread, "api": None}]) == {"sesv2": {"*": V2}}


def test_each_api_is_named_with_those_signed_alike():
    built = r.build(source([seen("ses", V1), seen("secretsmanager", NONE, resource="*")]), BOTOCORE, "botocore")
    assert built["apis"] == {
        "secretsmanager": {**BOTOCORE["secretsmanager"], "signedAlike": [], "forms": {"*": NONE}},
        "ses": {**BOTOCORE["ses"], "signedAlike": ["rest-json/2019-09-27"], "forms": {"arn": V1}},
    }
    assert built["_source"]["commit"] == "f" * 40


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
        "glue": {"signingName": "glue", "protocol": "json", "apiVersion": "2017-03-31"},
        "ses": {"signingName": "ses", "protocol": "query", "apiVersion": "2010-12-01"},
        "sesv2": {"signingName": "ses", "protocol": "rest-json", "apiVersion": "2019-09-27"},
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
    assert r.main(["--botocore-data", str(data)]) == 0
    assert r.main(["--check", "--botocore-data", str(data)]) == 0
    output.write_text(output.read_text().replace("on resource '{resource}'", "on resource {resource}"))
    assert r.main(["--check", "--botocore-data", str(data)]) == 1


def test_the_table_gives_ses_its_forms():
    table = json.loads(r.OUTPUT.read_text(encoding="utf-8"))["apis"]
    assert table["ses"]["forms"] == {"arn": V1}
    assert table["sesv2"]["forms"] == {"*": V2}
    assert table["ses"]["signingName"] == table["sesv2"]["signingName"] == "ses"
