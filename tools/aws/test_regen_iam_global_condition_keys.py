#!/usr/bin/env python3
"""Tests for regen_iam_global_condition_keys.py."""
from __future__ import annotations

import json

import pytest

import regen_iam_global_condition_keys as r


def source() -> dict:
    return {
        "_source": {"pages": ["https://docs.aws.amazon.com/page.html"]},
        "keys": {
            "aws:PrincipalAccount": {"section": "Properties of the principal", "dataType": "String",
                                     "valueType": "Single-valued", "anonymous": {"included": True},
                                     "anonymousValue": {"value": "anonymous"}},
            "aws:PrincipalType": {"section": "Properties of the principal", "anonymous": {"included": True}},
            "aws:userid": {"section": "Properties of the principal", "anonymous": {"included": True}},
            "aws:username": {"section": "Properties of the principal", "anonymous": {"included": False}},
            "aws:SourceIp": {"section": "Properties of the network", "redactedOnServiceCalls": "... is redacted.",
                             "requesterAddress": "Use this key to compare the requester's IP address with ..."},
            "aws:ViaAWSService": {"section": "Properties of the principal",
                                  "forwardedCallValue": {"value": "true", "sentence": "... returns true when ..."},
                                  "directCallValue": {"value": "false", "sentence": "... returns false when ..."}},
            "aws:RequestedRegion": {"section": "Properties of the request",
                                    "regionCalled": "Use this key to compare the AWS Region that was called ..."},
            "aws:SecureTransport": {"section": "Properties of the request",
                                    "sentOverTls": "Use this key to check whether the request was sent using TLS."},
            "aws:referer": {"section": "Properties of the request", "fromHeader": {"header": "Referer"}},
            "aws:UserAgent": {"section": "Properties of the request", "always": "This key is always included ...",
                              "fromHeader": {"sentence": "... provided by the caller in an HTTP header ..."}},
        },
        "principalValues": {
            "rows": [
                {"principal": "IAM user", "values": {"aws:username": "IAM-user-name", "aws:userid": "unique ID",
                                                     "aws:PrincipalType": "User"}},
                {"principal": "Assumed role", "values": {"aws:username": "(not present)",
                                                         "aws:userid": "role-id:caller-specified-role-name where ...",
                                                         "aws:PrincipalType": "AssumedRole"}},
            ],
            "anonymousCaller": {"values": {
                "aws:username": "(not present)", "aws:userid": "anonymous", "aws:PrincipalType": "Anonymous"}}},
        "headerKeys": [{"key": "aws:UserAgent", "header": "User-Agent", "sentence": "If you match ...",
                        "headerSentence": "This release changes the driver User-Agent header ..."}],
        "calledInResourceRegion": {"s3": {"page": "https://docs.aws.amazon.com/s3.html", "sentence": "... 301 ..."}},
    }


def test_each_key_takes_the_facts_its_entry_and_the_principal_table_give():
    keys = r.build(source(), "tools/aws/regen_iam_global_condition_keys.py")["keys"]
    assert keys["aws:PrincipalAccount"] == {"section": "Properties of the principal", "type": "String",
                                            "valueType": "Single-valued", "anonymous": True,
                                            "anonymousValue": "anonymous"}
    assert keys["aws:PrincipalType"]["anonymousValue"] == "Anonymous"
    assert keys["aws:userid"]["anonymousValue"] == "anonymous"
    assert "anonymousValue" not in keys["aws:username"]
    assert keys["aws:SourceIp"]["redactedOnServiceCalls"] is True
    assert keys["aws:referer"]["header"] == "Referer"
    assert keys["aws:UserAgent"] == {"section": "Properties of the request", "always": True, "header": "User-Agent"}


def test_each_key_takes_what_its_entry_says_gives_its_value():
    built = r.build(source(), "generator")
    keys = built["keys"]
    assert keys["aws:SourceIp"]["valueFrom"] == "requesterAddress"
    assert keys["aws:SecureTransport"]["valueFrom"] == "sentOverTls"
    assert keys["aws:RequestedRegion"]["valueFrom"] == "regionCalled"
    assert keys["aws:ViaAWSService"] == {"section": "Properties of the principal", "forwardedCallValue": "true",
                                         "directCallValue": "false"}
    assert built["calledInResourceRegion"] == ["s3"]


@pytest.mark.parametrize("change, message", [
    (lambda s: s["keys"]["aws:SourceIp"].update(sentOverTls="..."), "takes its value from each of"),
    (lambda s: s["keys"]["aws:UserAgent"].pop("fromHeader"), "does not say the caller provides it in"),
    (lambda s: s["keys"]["aws:UserAgent"]["fromHeader"].update(header="X-Agent"), "does not say the caller"),
    (lambda s: s["headerKeys"].append({"key": "aws:UserAgent", "header": "X-Agent"}), "against both"),
    (lambda s: s["headerKeys"].append({"key": "aws:ClientApp", "header": "User-Agent"}), "has no entry for it"),
])
def test_a_source_that_contradicts_itself_is_refused(change, message):
    changed = source()
    change(changed)
    with pytest.raises(ValueError, match=message):
        r.build(changed, "generator")


def test_each_principal_takes_the_type_its_row_gives():
    assert r.build(source(), "generator")["principalTypes"] == {"Assumed role": "AssumedRole", "IAM user": "User"}


@pytest.mark.parametrize("change, message", [
    (lambda rows: rows[0]["values"].pop("aws:PrincipalType"), "gives 'IAM user' no aws:PrincipalType"),
    (lambda rows: rows[0]["values"].update({"aws:PrincipalType": "(not present)"}), "no aws:PrincipalType"),
    (lambda rows: rows.append({"principal": "IAM user", "values": {"aws:PrincipalType": "Account"}}),
     "gives 'IAM user' both 'User' and 'Account'"),
])
def test_a_principal_without_one_type_is_refused(change, message):
    changed = source()
    change(changed["principalValues"]["rows"])
    with pytest.raises(ValueError, match=message):
        r.build(changed, "generator")


def test_two_anonymous_values_that_differ_are_refused():
    changed = source()
    changed["principalValues"]["anonymousCaller"]["values"]["aws:PrincipalAccount"] = "unknown"
    with pytest.raises(ValueError, match="aws:PrincipalAccount has the anonymous value"):
        r.build(changed, "generator")


def test_a_value_for_a_key_anonymous_requests_do_not_include_is_refused():
    changed = source()
    changed["principalValues"]["anonymousCaller"]["values"]["aws:username"] = "anonymous"
    with pytest.raises(ValueError, match="anonymous requests do not include it"):
        r.build(changed, "generator")


def test_check_compares_the_file_with_what_its_source_gives(tmp_path, monkeypatch):
    src = tmp_path / "source.json"
    src.write_text(json.dumps(source()))
    monkeypatch.setattr(r, "SOURCE", src)
    monkeypatch.setattr(r, "REPO_ROOT", tmp_path)
    output = tmp_path / "iam-global-condition-keys.json"
    assert r.main(["--output", str(output)]) == 0
    assert r.main(["--check", "--output", str(output)]) == 0
    output.write_text(output.read_text().replace('"always": true', '"always": false'))
    assert r.main(["--check", "--output", str(output)]) == 1


def test_the_generated_table_is_what_the_vendored_pages_give():
    assert r.main(["--check"]) == 0
