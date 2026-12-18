#!/usr/bin/env python3
"""Tests for regen_iam_no_auth_operations.py, on models in botocore's shape."""
from __future__ import annotations

import json

import pytest

import regen_iam_no_auth_operations as r

UNSIGNED = {"authtype": "none", "auth": ["smithy.api#noAuth"]}
SIGNED = {"auth": ["aws.auth#sigv4"]}


BEARER = {"auth": ["aws.auth#sigv4", "smithy.api#httpBearerAuth"]}


def model(protocols: list[str], operations: dict, target: str | None = None, **metadata_members) -> dict:
    metadata = {"protocol": protocols[0], "protocols": protocols, **metadata_members}
    if target is not None:
        metadata["targetPrefix"] = target
    return {"metadata": metadata, "operations": operations}


MODELS = {
    "pool": model(["json"], {"SignIn": UNSIGNED, "GetUser": UNSIGNED, "AdminGetUser": SIGNED}, "PoolService"),
    "admin": model(["json"], {"GetUser": SIGNED}, "AdminService"),
    "tokens": model(["query"], {"AssumeWithToken": UNSIGNED, "AssumeSigned": SIGNED}),
    "users": model(["query"], {"GetUser": SIGNED}),
    "portal": model(["rest-json"], {"ListAccounts": UNSIGNED, "Configure": SIGNED}),
    "storage": model(["rest-xml"], {"PutThing": SIGNED}),
}


def test_each_unsigned_operation_is_kept_by_what_an_unsigned_request_names_it_with():
    built = r.build(MODELS, "botocore test")
    assert built["targets"] == {"PoolService": ["GetUser", "SignIn"]}
    assert built["query"] == ["AssumeWithToken"]
    assert built["rest"] == {"portal": ["ListAccounts"]}
    assert built["_source"] == {"generator": "tools/aws/regen_iam_no_auth_operations.py", "botocore": "botocore test"}


@pytest.mark.parametrize("operation", [{"authtype": "none"}, {"auth": ["smithy.api#noAuth"]}])
def test_either_form_of_the_trait_marks_an_operation_unsigned(operation):
    assert r.served_unsigned(operation)


@pytest.mark.parametrize("operation", [{}, {"authtype": "v4"}, {"auth": ["aws.auth#sigv4", "smithy.api#noAuth"]}])
def test_an_operation_that_may_be_signed_is_not_kept(operation):
    assert not r.served_unsigned(operation)


def test_a_model_speaking_json_and_query_is_kept_under_both():
    built = r.build({"both": model(["json", "query"], {"Open": UNSIGNED}, "BothService")}, "botocore test")
    assert built["targets"] == {"BothService": ["Open"]} and built["query"] == ["Open"]


@pytest.mark.parametrize("protocols", [["ec2"], ["smithy-rpc-v2-cbor", "json"]])
def test_an_unsigned_operation_over_a_protocol_the_filter_does_not_match_fails(protocols):
    with pytest.raises(ValueError, match="which IamEnforcementFilter does not match"):
        r.build({"other": model(protocols, {"Open": UNSIGNED}, "OtherService")}, "botocore test")


def test_a_json_model_naming_no_target_prefix_fails():
    with pytest.raises(ValueError, match="names no target prefix"):
        r.build({"pool": model(["json"], {"SignIn": UNSIGNED})}, "botocore test")


@pytest.mark.parametrize("protocols", [["query"], ["ec2"]])
def test_a_query_name_another_action_model_signs_fails(protocols):
    models = dict(MODELS, other=model(protocols, {"AssumeWithToken": SIGNED}))
    with pytest.raises(ValueError, match="tokens serves AssumeWithToken unsigned, and other signs"):
        r.build(models, "botocore test")


def test_a_query_name_a_json_model_signs_is_kept():
    models = dict(MODELS, other=model(["json"], {"AssumeWithToken": SIGNED}, "OtherService"))
    assert r.build(models, "botocore test")["query"] == ["AssumeWithToken"]


def test_every_api_version_of_every_model_is_read(tmp_path):
    protocols = {"pool": ["json"], "users": ["query"], "portal": ["rest-json"]}
    for client, version, operations in (("pool", "2015-01-01", {"Old": UNSIGNED}),
                                        ("pool", "2016-01-01", {"SignIn": UNSIGNED}),
                                        ("users", "2010-01-01", {"GetUser": SIGNED, "OldToken": UNSIGNED}),
                                        ("users", "2011-06-15", {"GetUser": SIGNED}),
                                        ("portal", "2018-01-01", {"GetOldRole": UNSIGNED}),
                                        ("portal", "2019-06-10", {"GetRole": UNSIGNED})):
        directory = tmp_path / client / version
        directory.mkdir(parents=True)
        (directory / "service-2.json").write_text(json.dumps(model(protocols[client], operations, "PoolService")))
    (tmp_path / "endpoints.json").write_text("{}")
    (tmp_path / "_retry").mkdir()
    models = r.load_models(tmp_path)
    assert sorted(models) == ["pool", "pool@2015-01-01", "portal", "portal@2018-01-01", "users", "users@2010-01-01"]
    # An SDK built on an older API version still sends its operations, under the client's own name.
    doc = r.build(models, "botocore test")
    assert doc["targets"] == {"PoolService": ["Old", "SignIn"]}
    assert doc["query"] == ["OldToken"]
    assert doc["rest"] == {"portal": ["GetOldRole", "GetRole"]}


def test_an_operation_taking_a_bearer_token_is_kept_by_its_client():
    # Its own auth, its model's when it gives none, or a model signed bearer.
    models = {"runtime": model(["rest-json"], {"Converse": {}, "Signed": SIGNED}, auth=BEARER["auth"]),
              "keys": model(["rest-json"], {"Invoke": BEARER, "Configure": SIGNED}),
              "studio": model(["rest-json"], {"GetSpace": {}}, signatureVersion="bearer"),
              "plain": model(["rest-xml"], {"PutThing": SIGNED})}
    assert r.build(models, "botocore test")["bearer"] == {"keys": ["Invoke"], "runtime": ["Converse"],
                                                          "studio": ["GetSpace"]}


@pytest.mark.parametrize("protocols", [["json"], ["query"], ["smithy-rpc-v2-cbor"]])
def test_a_bearer_token_over_a_protocol_other_than_rest_fails(protocols):
    with pytest.raises(ValueError, match="runtime takes a bearer token for Converse over"):
        r.build({"runtime": model(protocols, {"Converse": BEARER}, "Runtime")}, "botocore test")


def test_api_versions_of_one_client_disagreeing_on_a_bearer_token_fail():
    models = {"svc": model(["rest-json"], {"Converse": SIGNED}),
              "svc@2010-01-01": model(["rest-json"], {"Converse": BEARER})}
    with pytest.raises(ValueError, match="svc@2010-01-01 takes a bearer token for Converse and svc does not"):
        r.build(models, "botocore test")


@pytest.mark.parametrize("protocols", [["json"], ["query"], ["rest-json"]])
def test_api_versions_of_one_client_disagreeing_on_signing_an_operation_fail(protocols):
    # Each table names an operation by its client and name alone, so a request's API version cannot tell them apart.
    models = {"svc": model(protocols, {"GetToken": SIGNED}, "Svc"),
              "svc@2010-01-01": model(protocols, {"GetToken": UNSIGNED}, "Svc")}
    with pytest.raises(ValueError, match="svc@2010-01-01 serves GetToken unsigned and svc signs it"):
        r.build(models, "botocore test")
    # Another client signing the same name over JSON or REST is told apart by its target prefix or its routes.
    assert r.build({"svc@2010-01-01": models["svc@2010-01-01"], "other": model(["json"], {"GetToken": SIGNED}, "O")},
                   "botocore test")


def test_check_fails_on_a_stale_file_and_passes_on_a_fresh_one(tmp_path, monkeypatch):
    data = tmp_path / "data"
    (data / "pool" / "2016-01-01").mkdir(parents=True)
    (data / "pool" / "2016-01-01" / "service-2.json").write_text(json.dumps(MODELS["pool"]))
    output = tmp_path / "out.json"
    assert r.main(["--botocore-data", str(data), "--output", str(output)]) == 0
    assert r.main(["--botocore-data", str(data), "--output", str(output), "--check"]) == 0
    output.write_text(output.read_text().replace('"SignIn"', '"SignOut"'))
    assert r.main(["--botocore-data", str(data), "--output", str(output), "--check"]) == 1


def test_the_vendored_file_is_well_formed():
    vendored = json.loads(r.OUTPUT.read_text(encoding="utf-8"))
    assert set(vendored) == {"_source", "targets", "query", "rest", "bearer"}
    assert vendored["targets"] and all(vendored["targets"].values())
    assert vendored["query"] == sorted(vendored["query"])
