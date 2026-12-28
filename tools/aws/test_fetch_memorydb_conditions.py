#!/usr/bin/env python3
"""Tests for fetch_memorydb_conditions.py, on pages in AWS's markup and a model in botocore's."""
from __future__ import annotations

import json

import pytest

import fetch_memorydb_conditions as f

TLS_ROW = ("Filters access by the TLSEnabled parameter present in the request or defaults to true value if parameter "
           "is not present")
MODE_ROW = "Filters access by the UserAuthenticationMode.Type parameter in the request"
ROWS = {"memorydb:TLSEnabled": TLS_ROW, "memorydb:UserAuthenticationMode": MODE_ROW}
MODEL = {
    "operations": {name: {"input": {"shape": name + "Request"}}
                   for name in ("CreateCluster", "DeleteCluster", "CreateUser", "UpdateUser")},
    "shapes": {
        "CreateClusterRequest": {"members": {"ClusterName": {"shape": "String"}, "TLSEnabled": {"shape": "Boolean"}}},
        "DeleteClusterRequest": {"members": {"ClusterName": {"shape": "String"}}},
        "CreateUserRequest": {"members": {"UserName": {"shape": "String"},
                                          "AuthenticationMode": {"shape": "AuthenticationMode"}}},
        "UpdateUserRequest": {"members": {"UserName": {"shape": "String"},
                                          "AuthenticationMode": {"shape": "AuthenticationMode"}}},
        "AuthenticationMode": {"type": "structure", "members": {"Type": {"shape": "InputAuthenticationType"},
                                                                "Passwords": {"shape": "PasswordListInput"}}},
        "InputAuthenticationType": {"type": "string", "enum": ["password", "iam"]},
        "PasswordListInput": {"type": "list"}, "String": {"type": "string"}, "Boolean": {"type": "boolean"}}}
REFERENCE = {
    "ConditionKeys": [{"Name": "aws:TagKeys"}, {"Name": "memorydb:TLSEnabled"},
                      {"Name": "memorydb:UserAuthenticationMode"}],
    "Resources": [{"Name": "cluster", "ConditionKeys": ["aws:ResourceTag/${TagKey}"]},
                  {"Name": "multiregioncluster", "ConditionKeys": ["memorydb:TLSEnabled"]}],
    "Actions": [
        {"Name": "CreateCluster", "ActionConditionKeys": ["memorydb:TLSEnabled"],
         "Resources": [{"Name": "multiregioncluster"}]},
        {"Name": "DeleteCluster", "Resources": [{"Name": "cluster"}, {"Name": "multiregioncluster"}]},
        {"Name": "DescribeClusters", "Resources": [{"Name": "cluster"}]},
        {"Name": "CreateUser", "ActionConditionKeys": ["memorydb:UserAuthenticationMode"], "Resources": []},
        {"Name": "UpdateUser", "ActionConditionKeys": ["memorydb:UserAuthenticationMode"], "Resources": []}]}
SENTENCE = "Specify that the users can be created with a specific type authentication mode (IAM for example)."
POLICIES = [
    {"Statement": [{"Effect": "Allow", "Action": ["memorydb:Createuser"], "Resource": ["arn:aws:memorydb:*:*:user/*"],
                    "Condition": {"StringEquals": {"memorydb:UserAuthenticationMode": "iam"}}}]},
    {"Statement": [{"Effect": "Deny", "Action": ["memorydb:CreateUser"], "Resource": "*",
                    "Condition": {"StringEqualsIgnoreCase": {"memorydb:UserAuthenticationMode": "password"}}}]}]


def pages(rows: dict[str, str] = ROWS, policies: list[dict] = POLICIES) -> dict[str, str]:
    return {
        # The page's table of actions names other actions in its first cells too.
        f.KEYS_PAGE: "<table><tr><td><a>memorydb:TagResource</a></td><td></td></tr></table><table>"
                     + "".join(f"<tr><td><a>{key}</a></td><td>{row}</td><td>String</td></tr>"
                               for key, row in rows.items()) + "</table>",
        f.REFERENCE: json.dumps(REFERENCE),
        f.GUIDE_PAGE: f"<ol><li><p><b>memorydb:UserAuthenticationMode:</b> \u2014 {SENTENCE}</p></li></ol>"
                      + "".join(f"<pre><code class=\"json\">{json.dumps(policy)}</code></pre>" for policy in policies)}


def test_a_key_whose_row_gives_a_default_is_read_where_a_request_has_it_and_holds_the_value_elsewhere():
    entries = [entry for entry in f.build(pages(), MODEL)["keys"] if entry["key"] == "memorydb:TLSEnabled"]
    assert entries == [
        {"key": "memorydb:TLSEnabled", "member": "TLSEnabled", "operations": ["CreateCluster"], "default": "true",
         "row": TLS_ROW},
        # The row's type lists the key on DeleteCluster, whose request has no TLSEnabled; DescribeClusters, on a
        # cluster alone, is not listed.
        {"key": "memorydb:TLSEnabled", "operationValues": {"DeleteCluster": "true"}, "row": TLS_ROW}]


def test_a_key_whose_row_names_a_field_is_read_at_the_field_holding_the_values_the_guide_gives_it():
    entries = [entry for entry in f.build(pages(), MODEL)["keys"] if entry["key"] == "memorydb:UserAuthenticationMode"]
    assert entries == [{"key": "memorydb:UserAuthenticationMode", "path": "AuthenticationMode.Type",
                        "operations": ["CreateUser", "UpdateUser"], "row": MODE_ROW, "sentence": SENTENCE,
                        "values": ["iam", "password"]}]


@pytest.mark.parametrize("key, row", [
    ("memorydb:TLSEnabled", "Filters access by the TLSEnabled parameter in the request"),
    ("memorydb:TLSEnabled", TLS_ROW.replace("TLSEnabled", "TlsMode")),
    ("memorydb:UserAuthenticationMode", "Filters access by the authentication mode of the user"),
    ("memorydb:UserAuthenticationMode", MODE_ROW.replace("UserAuthenticationMode", "UserAccessMode")),
    ("memorydb:UserAuthenticationMode", MODE_ROW.replace(".Type", ".Kind"))])
def test_a_row_reworded_or_naming_no_member_is_refused(key, row):
    with pytest.raises(ValueError, match="its wording changed"):
        f.build(pages({**ROWS, key: row}), MODEL)


def test_a_key_the_reference_lists_with_no_row_is_refused():
    with pytest.raises(ValueError, match="has no row for memorydb:UserAuthenticationMode"):
        f.build(pages({"memorydb:TLSEnabled": TLS_ROW}), MODEL)


def test_a_value_the_guide_gives_that_botocore_does_not_hold_is_refused():
    reworded = json.loads(json.dumps(POLICIES).replace('"password"', '"no-password-required"'))
    with pytest.raises(ValueError, match="its wording changed"):
        f.build(pages(policies=reworded), MODEL)


def test_a_guide_with_no_policy_or_sentence_on_the_key_is_refused():
    elsewhere = [{"Statement": [{**POLICIES[0]["Statement"][0], "Action": ["memorydb:DeleteUser"]}]}]
    with pytest.raises(ValueError, match="its layout changed"):
        f.build(pages(policies=elsewhere), MODEL)
    given = pages()
    with pytest.raises(ValueError, match="its layout changed"):
        f.build({**given, f.GUIDE_PAGE: given[f.GUIDE_PAGE].replace("\u2014", "-")}, MODEL)


def test_main_writes_the_file_and_verify_refuses_a_page_that_moved(tmp_path, monkeypatch):
    output = tmp_path / "memorydb-condition-keys.json"
    monkeypatch.setattr(f, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f, "OUTPUT", output)
    monkeypatch.setattr(f, "build", lambda given, model: {"_source": {}, "keys": given[f.KEYS_PAGE]})
    monkeypatch.setattr(f, "memorydb_model", lambda: MODEL)
    assert f.main([], lambda url: "a") == 0
    assert f.main(["--verify"], lambda url: "a") == 0
    assert f.main(["--verify"], lambda url: "b") == 1


def test_the_pages_are_taken_one_by_one_as_the_generator_gives_them(monkeypatch):
    monkeypatch.setattr(f, "memorydb_model", lambda: MODEL)
    given = pages()
    vendored = f.build(given, MODEL)
    assert f.fetch_all(given.__getitem__) == tuple(given[page] for page in f.PAGES)
    assert not f.stale(vendored, *(given[page] for page in f.PAGES))
    assert f.stale({**vendored, "keys": []}, *(given[page] for page in f.PAGES))
