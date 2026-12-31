"""Tests for regen_role_trust_policies.py."""
from __future__ import annotations

import copy
import json

import pytest

import regen_role_trust_policies as r

SOURCE = json.loads(r.SOURCE.read_text(encoding="utf-8"))


def changed(change) -> dict:
    source = copy.deepcopy(SOURCE)
    change(source)
    return source


def test_the_generated_table_is_what_the_vendored_pages_give():
    assert r.main(["--check"]) == 0


def test_the_examples_own_values_are_named_and_the_rest_is_as_printed():
    table = r.build(SOURCE, "generator")
    policies = table["policies"]
    assert policies["serviceLinked"]["Statement"] == [
        {"Action": ["sts:AssumeRole"], "Effect": "Allow", "Principal": {"Service": ["{service}"]}}]
    assert policies["managementAccount"]["Statement"] == [
        {"Effect": "Allow", "Principal": {"AWS": "{account}"}, "Action": "sts:AssumeRole"}]
    assert policies["samlProvider"]["Statement"]["Principal"] == {"Federated": "{provider}"}
    assert table["identityCenterProvider"] == "AWSSSO_{id}_DO_NOT_DELETE"
    assert table["identityCenterRolePrefix"] == "AWSReservedSSO_"
    assert set(table["audiences"]) == {"aws", "aws-cn"}


def test_a_condition_that_is_not_empty_is_kept():
    condition = {"Bool": {"aws:MultiFactorAuthPresent": "true"}}
    source = changed(lambda s: s["managementAccount"]["policy"]["Statement"][0].update(Condition=condition))
    assert r.build(source, "generator")["policies"]["managementAccount"]["Statement"][0]["Condition"] == condition


@pytest.mark.parametrize("change, message", [
    (lambda s: s["serviceLinked"].update(service="es.amazonaws.com"), "holds no service"),
    (lambda s: s["managementAccount"]["policy"]["Statement"][0].update(Principal={"AWS": "*"}), "holds no account"),
    (lambda s: s["samlProviders"].update(provider="arn:aws:iam::*:saml-provider/AWSSSO"), "names no SAML provider"),
    (lambda s: s["samlProviders"]["policies"][1]["policy"]["Statement"].update(Action="sts:TagSession"),
     "different trust policies"),
])
def test_a_source_that_no_longer_gives_a_role_s_own_value_is_refused(change, message):
    with pytest.raises(ValueError, match=message):
        r.build(changed(change), "generator")


def test_check_refuses_a_file_its_source_does_not_give(tmp_path):
    output = tmp_path / "role-trust-policies.json"
    output.write_text(r.OUTPUT.read_text(encoding="utf-8").replace("AWSSSO_", "OTHER_"))
    assert r.main(["--check", "--output", str(output)]) == 1
