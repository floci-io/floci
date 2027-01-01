"""Tests for validation_answers: the readings of what AWS's evaluation suite records a Query service answering a member
breaking its constraints, against a model written as botocore writes one.

Run with: pytest tools/aws -q  (or: make aws-data-test)
"""
from __future__ import annotations

import copy
import json

import pytest

import validation_answers as v

MODEL = {
    "operations": {
        "Untag": {"input": {"shape": "UntagRequest"}},
        "Alias": {"input": {"shape": "AliasRequest"}},
        "Get": {"input": {"shape": "GetRequest"}},
        "Ping": {},
    },
    "shapes": {
        "UntagRequest": {"type": "structure", "required": ["TagKeys"], "members": {
            "Name": {"shape": "nameType"}, "TagKeys": {"shape": "tagKeyListType"}, "arn": {"shape": "nameType"}}},
        "tagKeyListType": {"type": "list", "member": {"shape": "tagKeyType"}, "max": 50},
        "tagKeyType": {"type": "string", "min": 1, "max": 128, "pattern": "[a-z]+"},
        "nameType": {"type": "string", "min": 1, "max": 64, "pattern": "[a-z,]+"},
        "AliasRequest": {"type": "structure", "required": ["AccountAlias"], "members": {
            "AccountAlias": {"shape": "aliasType"}}},
        "aliasType": {"type": "string", "min": 3, "max": 63, "pattern": "^[a-z0-9]([a-z0-9]|-(?!-)){1,61}[a-z0-9]$"},
        "GetRequest": {"type": "structure", "members": {
            "Status": {"shape": "statusType"}, "Filter": {"shape": "filterListType"},
            "Document": {"shape": "documentType"}}},
        "statusType": {"type": "string", "enum": ["Active", "Expired", "Inactive"]},
        "filterListType": {"type": "list", "member": {"shape": "statusType"}},
        "documentType": {"type": "string", "pattern": "[\\u0009\\u0020-\\u00FF]+"},
    },
}
WHOLE_TAG_KEYS = {"path": "tagKeys", "quoted": False, "constraints": [{"members": [
    {"maxLength": 128}, {"minLength": 1}, {"pattern": "[a-z]+"}, {"notNull": True}]}]}


def answers(violations: dict | None = None, sentences: dict | None = None, checks: list | None = None,
            empty: dict | None = None) -> dict:
    return {"violations": violations or {}, "sentences": sentences or {}, "answers": {}, "checks": checks or [],
            "emptyLists": empty or {}}


def test_a_scalar_is_a_shape_naming_no_other_shape_and_holding_no_members():
    assert v.scalar(MODEL["shapes"]["tagKeyType"]) and v.scalar(MODEL["shapes"]["statusType"])
    assert not v.scalar(MODEL["shapes"]["tagKeyListType"])
    assert not v.scalar(MODEL["shapes"]["UntagRequest"])
    assert not v.scalar({"type": "structure", "members": {}})


def test_a_path_resolves_through_structures_and_a_list_s_members_to_the_shape_it_names():
    assert v.resolve(MODEL, "Untag", "tagKeys") == "tagKeyListType"
    assert v.resolve(MODEL, "Untag", "tagKeys.3.member") == "tagKeyType"
    assert v.resolve(MODEL, "Untag", "name") == "nameType"
    # A member named with its first letter lower in the model is read as named, before it is read raised.
    assert v.resolve(MODEL, "Untag", "arn") == "nameType"
    assert v.resolve(MODEL, "Untag", "tagKeys.member") is None
    assert v.resolve(MODEL, "Untag", "other") is None
    assert v.resolve(MODEL, "Ping", "name") is None
    assert v.resolve(MODEL, "Missing", "name") is None


def test_the_service_s_answers_carry_the_checks_asserted_on_one_of_its_operations(tmp_path, monkeypatch):
    monkeypatch.setattr(v, "REPO_ROOT", tmp_path)
    path = tmp_path / "answers.json"
    path.write_text(json.dumps({"services": {"iam": answers(), "sts": answers()}, "checks": [
        {"field": "violations", "path": "name", "operations": ["iam:Untag", "sts:AssumeRole", "iam:Get"]},
        {"field": "violations", "path": "roleArn", "operations": ["sts:AssumeRole"]}]}), encoding="utf-8")

    assert v.recorded("iam", path)["checks"] == [
        {"field": "violations", "path": "name", "operations": ["Untag", "Get"]}]
    with pytest.raises(SystemExit, match="holds no answer of autoscaling"):
        v.recorded("autoscaling", path)


def test_an_enum_is_reordered_as_a_refusal_lists_it_directly_or_nested_under_its_list():
    model = copy.deepcopy(MODEL)
    reordered = v.enum_orders(model, answers({"Get": [
        {"path": "status", "quoted": False, "constraints": [{"enum": ["Expired", "Active", "Inactive"]}]},
        {"path": "filter", "quoted": False,
         "constraints": [{"members": [{"enum": ["Expired", "Active", "Inactive"]}]}]},
    ]}))

    assert reordered["shapes"]["statusType"]["enum"] == ["Expired", "Active", "Inactive"]
    # The model handed in is read again for the staleness check, so it is left as it was.
    assert model == MODEL
    assert v.enum_orders(MODEL, answers()) == MODEL


@pytest.mark.parametrize("recorded, problem", [
    ([["Expired", "Active"]], "declares"),
    ([["Expired", "Active", "Inactive", "Enabled"]], "declares"),
    ([["Expired", "Active", "Inactive"], ["Inactive", "Active", "Expired"]], "two orders"),
])
def test_an_enum_recorded_in_no_reordering_of_the_model_s_values_or_in_two_orders_is_refused(recorded, problem):
    found = {"Get": [{"path": "status", "quoted": False, "constraints": [{"enum": values}]} for values in recorded]}
    with pytest.raises(SystemExit, match=problem):
        v.enum_orders(MODEL, answers(found))


def test_a_refusal_naming_no_member_of_the_request_is_refused():
    with pytest.raises(SystemExit, match="does not have"):
        v.enum_orders(MODEL, answers({"Get": [{"path": "other", "quoted": False, "constraints": [{"enum": []}]}]}))


def test_a_check_s_answer_is_read_on_each_operation_whose_request_resolves_its_path():
    checks = [{"field": "violations", "path": "status", "operations": ["Untag", "Get"],
               "constraints": [{"enum": ["Inactive", "Expired", "Active"]}]},
              {"field": "sentences", "member": "Status", "template": "t", "operations": ["Get"]}]
    assert v.enum_orders(MODEL, answers(checks=checks))["shapes"]["statusType"]["enum"] == [
        "Inactive", "Expired", "Active"]
    assert [operation for operation, _, _ in v.violations(MODEL, answers(checks=checks), checked=False)] == []


def test_a_pattern_quoted_in_another_text_is_kept_beside_the_model_s():
    quoted = v.quoted_patterns(MODEL, answers({"Get": [
        {"path": "document", "quoted": True, "constraints": [{"pattern": "[\\u0009\\u0020-\\u007E\\u00A1-\\u00FF]+"}]},
    ], "Untag": [
        {"path": "name", "quoted": False, "constraints": [{"pattern": "[a-z,]+"}]},
        WHOLE_TAG_KEYS,
        # A check formatting the pattern states no text.
        {"path": "name", "quoted": False, "constraints": [{"pattern": "{}"}]},
    ]}))

    assert quoted["shapes"]["documentType"] == {**MODEL["shapes"]["documentType"],
                                                "quotedPattern": "[\\u0009\\u0020-\\u007E\\u00A1-\\u00FF]+"}
    assert "quotedPattern" not in quoted["shapes"]["nameType"]
    assert "quotedPattern" not in quoted["shapes"]["tagKeyType"]
    assert "quotedPattern" not in MODEL["shapes"]["documentType"]


@pytest.mark.parametrize("found, problem", [
    ({"Get": [{"path": "status", "quoted": True, "constraints": [{"pattern": "[A-Z]+"}]}]}, "declares no pattern"),
    ({"Untag": [{"path": "name", "quoted": True, "constraints": [{"pattern": "[a-z]*"}]},
                {"path": "name", "quoted": True, "constraints": [{"pattern": "[a-z]+"}]}]}, "recorded quoted as"),
])
def test_a_pattern_quoted_for_a_shape_declaring_none_or_in_two_texts_is_refused(found, problem):
    with pytest.raises(SystemExit, match=problem):
        v.quoted_patterns(MODEL, answers(found))


def test_a_list_of_scalars_answered_as_a_whole_is_read_with_the_lists_holding_their_members_not_null():
    found = {"Untag": [WHOLE_TAG_KEYS], "Get": [{"path": "filter", "quoted": False, "constraints": [
        {"members": [{"enum": ["Inactive", "Active", "Expired"]}]}]}]}

    assert v.whole_lists(MODEL, answers(found)) == {"wholeLists": True, "notNullMembers": ["tagKeyListType"]}


def test_a_bound_a_check_formats_stands_for_the_model_s():
    found = {"Untag": [{"path": "tagKeys", "quoted": False, "constraints": [{"members": [
        {"maxLength": None}, {"minLength": 1}, {"pattern": "{}"}]}]}]}

    assert v.whole_lists(MODEL, answers(found)) == {"wholeLists": True, "notNullMembers": []}


@pytest.mark.parametrize("found, problem", [
    ({"Untag": [{"path": "tagKeys.1.member", "quoted": False, "constraints": [{"maxLength": 128}]}]},
     "at its index"),
    ({"Untag": [{"path": "name", "quoted": False, "constraints": [{"members": [{"maxLength": 64}]}]}]},
     "no list of scalars"),
    ({"Untag": [{"path": "tagKeys", "quoted": False, "constraints": [{"members": [{"maxLength": 127}]}]}]},
     "not the constraints"),
    ({"Untag": [{"path": "tagKeys", "quoted": False, "constraints": [{"members": [
        {"minLength": 1}, {"maxLength": 128}, {"pattern": "[a-z]+"}]}]}]}, "not the constraints"),
    ({"Untag": [{"path": "name", "quoted": False, "constraints": [{"maxLength": 64}]}]}, "as a whole"),
])
def test_a_list_answered_at_an_index_or_nested_otherwise_than_the_model_or_never_is_refused(found, problem):
    with pytest.raises(SystemExit, match=problem):
        v.whole_lists(MODEL, answers(found))


def test_quoting_is_read_by_the_operation_each_recording_answers_and_not_from_a_check():
    found = {"Untag": [{"path": "name", "quoted": True, "value": "A", "constraints": [{"pattern": "[a-z,]+"}]}],
             "Get": [{"path": "status", "quoted": False, "constraints": [{"enum": ["Active", "Expired", "Inactive"]}]}]}
    checks = [{"field": "violations", "path": "name", "quoted": False, "operations": ["Untag"],
               "constraints": [{"maxLength": 64}]}]

    assert v.quoting(MODEL, answers(found, checks=checks)) == {"Get": False, "Untag": True}
    with pytest.raises(SystemExit, match="both writing the value"):
        v.quoting(MODEL, answers({"Untag": found["Untag"] + [dict(found["Untag"][0], quoted=False)]}))


SENTENCE = ("The specified value for {member} is invalid. It must be a minimum length of 3 characters and maximum "
            "length of 63 characters, contain only digits, lowercase letters, and hyphens (-), but cannot begin or end "
            "with a hyphen.")


def test_a_sentence_is_read_by_the_operation_and_member_it_answers_a_pattern_breach_of():
    found = {"Alias": [{"member": "AccountAlias", "template": SENTENCE, "value": "q7"},
                       {"member": "AccountAlias", "template": SENTENCE, "value": "-alias"},
                       {"member": "AccountAlias", "template": SENTENCE}]}
    # The operation also answers a length in the validation layer's form, which is no pattern of the member's.
    walk = {"Alias": [{"path": "accountAlias", "quoted": False, "constraints": [{"maxLength": 63}]}]}

    assert v.sentences(MODEL, answers(walk, found)) == {"Alias": {"AccountAlias": SENTENCE}}


@pytest.mark.parametrize("violations, sentences, problem", [
    ({}, {"Get": [{"member": "Status", "template": SENTENCE}]}, "holds to no pattern"),
    ({}, {"Get": [{"member": "Other", "template": SENTENCE}]}, "does not have"),
    ({}, {"Alias": [{"member": "AccountAlias", "template": SENTENCE},
                    {"member": "AccountAlias", "template": SENTENCE + " Again."}]}, "two sentences"),
    ({}, {"Alias": [{"member": "AccountAlias", "template": SENTENCE, "value": "my-alias"}]}, "pattern in botocore"),
    ({"Alias": [{"path": "accountAlias", "quoted": False, "constraints": [{"pattern": "{}"}]}]},
     {"Alias": [{"member": "AccountAlias", "template": SENTENCE}]}, "both with its sentence"),
])
def test_a_sentence_of_no_patterned_member_in_two_texts_for_a_value_it_holds_or_beside_its_walk_form_is_refused(
        violations, sentences, problem):
    with pytest.raises(SystemExit, match=problem):
        v.sentences(MODEL, answers(violations, sentences))


EMPTY = {"member": "TagKeys", "code": "InvalidInput", "message": "The provided tag keys must not be null/empty.",
         "status": 400, "sources": ["wire/iam/untag.json"]}


def test_a_list_sent_empty_is_answered_by_the_operation_and_member_recorded_answering_it():
    assert v.empty_lists(MODEL, answers(empty={"Untag": [EMPTY, dict(EMPTY, sources=["untag.rs"])]})) == {
        "Untag": {"TagKeys": {"code": "InvalidInput", "message": EMPTY["message"], "status": 400}}}


@pytest.mark.parametrize("entry, problem", [
    (dict(EMPTY, member="Name"), "does not have as a list"),
    (dict(EMPTY, member="Other"), "does not have as a list"),
    (dict(EMPTY, status=409), "two ways"),
])
def test_a_list_sent_empty_recorded_on_no_list_of_the_request_or_answered_two_ways_is_refused(entry, problem):
    with pytest.raises(SystemExit, match=problem):
        v.empty_lists(MODEL, answers(empty={"Untag": [EMPTY, entry] if problem == "two ways" else [entry]}))


def test_a_model_pattern_s_code_point_escapes_are_read_as_python_reads_them():
    pattern = v.java_pattern(MODEL["shapes"]["documentType"]["pattern"])

    assert pattern.fullmatch("a\tb") and not pattern.fullmatch("a\nb")
