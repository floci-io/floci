#!/usr/bin/env python3
"""Tests for regen_iam_no_auth_operations.py, on models in botocore's shape."""
from __future__ import annotations

import json

import pytest

import regen_iam_no_auth_operations as r

UNSIGNED = {"authtype": "none", "auth": ["smithy.api#noAuth"]}
SIGNED = {"auth": ["aws.auth#sigv4"]}


def model(protocols: list[str], operations: dict, target: str | None = None) -> dict:
    metadata = {"protocol": protocols[0], "protocols": protocols}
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


def test_the_latest_version_of_every_model_is_read(tmp_path):
    for client, version, operations in (("pool", "2015-01-01", {"Old": UNSIGNED}),
                                        ("pool", "2016-01-01", {"SignIn": UNSIGNED}),
                                        ("users", "2010-01-01", {"GetUser": SIGNED})):
        directory = tmp_path / client / version
        directory.mkdir(parents=True)
        protocols = ["json"] if client == "pool" else ["query"]
        (directory / "service-2.json").write_text(json.dumps(model(protocols, operations, "PoolService")))
    (tmp_path / "endpoints.json").write_text("{}")
    (tmp_path / "_retry").mkdir()
    models = r.load_models(tmp_path)
    assert sorted(models) == ["pool", "users"]
    assert r.build(models, "botocore test")["targets"] == {"PoolService": ["SignIn"]}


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
    assert set(vendored) == {"_source", "targets", "query", "rest"}
    assert vendored["targets"] and all(vendored["targets"].values())
    assert vendored["query"] == sorted(vendored["query"])
