"""Tests for regen_sns_publisher_keys.py."""
from __future__ import annotations

import copy
import json

import pytest

import regen_sns_publisher_keys as r

USE_CASES = "https://docs.aws.amazon.com/sns/latest/dg/sns-access-policy-use-cases.html"
SES = {"Effect": "Allow", "Principal": {"Service": "ses.amazonaws.com"}, "Action": "sns:Publish",
       "Condition": {"StringEquals": {"aws:SourceOwner": "111122223333"}}}
S3 = {"Effect": "Allow", "Principal": {"Service": "s3.amazonaws.com"}, "Action": "sns:Publish",
      "Condition": {"StringEquals": {"AWS:SourceAccount": "444455556666"}}}
SOURCE = {"_source": {"pages": [USE_CASES]},
          "keys": {"page": USE_CASES, "keys": ["aws:SourceAccount", "aws:SourceOwner"],
                   "sentence": "When supported, the value will be the 12-digit AWS account ID on whose behalf the "
                               "service is publishing data."},
          "statements": [{"page": USE_CASES, "statement": SES}, {"page": USE_CASES, "statement": S3}]}
GLOBAL_KEYS = {"keys": {"aws:SourceAccount": {}, "aws:SourceArn": {}}}


def changed(change) -> dict:
    source = copy.deepcopy(SOURCE)
    change(source)
    return source


def test_a_key_the_global_page_does_not_describe_gives_the_services_granted_under_it():
    built = r.build(SOURCE, GLOBAL_KEYS, "generator")
    assert built["keys"] == {"aws:SourceOwner": {"valueOf": "aws:SourceAccount",
                                                 "principals": {"ses.amazonaws.com": ["sns"]}}}
    assert built["_source"]["pages"] == [USE_CASES]


def test_the_actions_of_every_statement_granting_a_principal_under_the_key_are_read():
    other = copy.deepcopy(SES)
    other.update(Action=["SNS:Publish", "sqs:SendMessage"], Principal={"Service": ["ses.amazonaws.com"]})
    built = r.build(changed(lambda s: s["statements"].append({"page": USE_CASES, "statement": other})),
                    GLOBAL_KEYS, "generator")
    assert built["keys"]["aws:SourceOwner"]["principals"] == {"ses.amazonaws.com": ["sns", "sqs"]}


@pytest.mark.parametrize("condition", [
    {"Null": {"aws:SourceOwner": "false"}},
    {"StringEquals": {"aws:SourceOwner": "account_id"}},
    {"StringEquals": {"aws:SourceAccount": "111122223333"}},
])
def test_a_statement_not_comparing_the_key_with_a_value_of_the_form_it_holds_grants_nothing(condition):
    other = dict(SES, Condition=condition, Principal={"Service": "events.amazonaws.com"})
    built = r.build(changed(lambda s: s["statements"].append({"page": USE_CASES, "statement": other})),
                    GLOBAL_KEYS, "generator")
    assert built["keys"]["aws:SourceOwner"]["principals"] == {"ses.amazonaws.com": ["sns"]}


def test_a_statement_denying_the_action_grants_nothing():
    denied = dict(SES, Effect="Deny")
    with pytest.raises(ValueError, match="no statement of the guide grants a service under aws:SourceOwner"):
        r.build(changed(lambda s: s["statements"].__setitem__(0, {"page": USE_CASES, "statement": denied})),
                GLOBAL_KEYS, "generator")


@pytest.mark.parametrize("source, global_keys, message", [
    (SOURCE, {"keys": {}}, "names no key of the global condition keys page"),
    (SOURCE, {"keys": {"aws:SourceAccount": {}, "aws:SourceOwner": {}}},
     "names aws:SourceAccount, aws:SourceOwner of the global condition keys page"),
    (changed(lambda s: s["statements"].pop(0)), GLOBAL_KEYS, "no statement of the guide grants a service under "
                                                             "aws:SourceOwner"),
    (changed(lambda s: s["keys"].update(sentence="When supported, the value will be the AWS account ID.")),
     GLOBAL_KEYS, "no longer says the keys hold"),
    (changed(lambda s: s["statements"][0]["statement"].update(Action="*")), GLOBAL_KEYS,
     "grants under aws:SourceOwner no action of a namespace"),
])
def test_a_paragraph_or_a_grant_the_table_cannot_be_given_from_is_refused(
        source, global_keys, message):
    with pytest.raises(ValueError, match=message):
        r.build(source, global_keys, "generator")


def test_check_compares_the_file_with_what_its_sources_give(tmp_path, monkeypatch):
    src = tmp_path / "source.json"
    src.write_text(json.dumps(SOURCE))
    keys = tmp_path / "global.json"
    keys.write_text(json.dumps(GLOBAL_KEYS))
    monkeypatch.setattr(r, "SOURCE", src)
    monkeypatch.setattr(r, "GLOBAL_KEYS", keys)
    monkeypatch.setattr(r, "REPO_ROOT", tmp_path)
    output = tmp_path / "sns-publisher-keys.json"
    assert r.main(["--output", str(output)]) == 0
    assert r.main(["--check", "--output", str(output)]) == 0
    output.write_text(output.read_text().replace("ses.amazonaws.com", "events.amazonaws.com"))
    assert r.main(["--check", "--output", str(output)]) == 1


def test_the_generated_table_is_what_the_vendored_guide_gives():
    assert r.main(["--check"]) == 0
