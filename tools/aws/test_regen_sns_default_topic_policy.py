"""Tests for regen_sns_default_topic_policy.py, offline, on sources in the vendored file's layout."""
from __future__ import annotations

import copy
import json

import pytest

import regen_sns_default_topic_policy as r

TOPIC = "arn:aws:sns:us-west-2:123456789012:my-topic"
STATEMENT = {"Sid": "__default_statement_ID", "Effect": "Allow", "Principal": {"AWS": "*"},
             "Action": ["SNS:Subscribe", "SNS:Publish"], "Resource": TOPIC,
             "Condition": {"StringEquals": {"AWS:SourceOwner": "0123456789012"}}}
POLICY = {"Version": "2008-10-17", "Id": "__default_policy_ID", "Statement": [STATEMENT]}
OUTPUT = {"page": r.GUIDE + "example.html", "command": "aws sns get-topic-attributes",
          "attributes": {"Owner": "123456789012", "Policy": POLICY, "TopicArn": TOPIC}}
EVENTS = "https://docs.aws.amazon.com/eventbridge/latest/userguide/"
# The same statement, its actions in another order, for a topic of its own, the owner's account under the key.
PRINTED = {"page": EVENTS + "eb-troubleshooting.html", "statement": {
    **STATEMENT, "Action": ["SNS:Publish", "SNS:Subscribe"], "Resource": "arn:aws:sns:us-east-1:444455556666:T",
    "Condition": {"StringEquals": {"AWS:SourceOwner": "444455556666"}}}}
# Another output and another statement: another principal, another key; neither is read.
OTHER_OUTPUT = {**OUTPUT, "page": EVENTS + "eb-use-resource-based.html"}
SES = {"page": r.GUIDE + "use-cases.html", "statement": {
    **STATEMENT, "Principal": {"Service": "ses.amazonaws.com"}, "Resource": "arn:aws:sns:us-east-2:1:T",
    "Condition": {"StringEquals": {"AWS:SourceOwner": "111122223333"}}}}
SOURCE = {"outputs": [OUTPUT, OTHER_OUTPUT], "statements": [PRINTED, SES]}


def test_the_policy_is_the_sns_guides_with_the_places_of_the_topic_and_its_owner():
    built = r.build(SOURCE, "gen")
    assert built["policy"] == POLICY
    assert built["topicArn"] == [["Statement", 0, "Resource"]]
    assert built["owner"] == [["Statement", 0, "Condition", "StringEquals", "AWS:SourceOwner"]]
    assert built["_source"]["pages"] == [PRINTED["page"], OUTPUT["page"]]


def test_a_value_the_output_names_as_its_owner_is_the_owners_without_other_printings():
    named = copy.deepcopy(OUTPUT)
    named["attributes"]["Policy"]["Statement"][0]["Condition"]["StringEquals"]["AWS:SourceOwner"] = "123456789012"
    built = r.build({"outputs": [named], "statements": []}, "gen")
    assert built["owner"] == [["Statement", 0, "Condition", "StringEquals", "AWS:SourceOwner"]]
    assert built["_source"]["pages"] == [OUTPUT["page"]]


def test_a_condition_value_naming_neither_is_refused_without_a_printing_giving_the_owner():
    with pytest.raises(ValueError, match="no other printing"):
        r.build({"outputs": [OUTPUT], "statements": [SES]}, "gen")
    other = copy.deepcopy(PRINTED)
    other["statement"]["Condition"]["StringEquals"]["AWS:SourceOwner"] = "999999999999"
    with pytest.raises(ValueError, match="not the account of its topic"):
        r.build({"outputs": [OUTPUT], "statements": [PRINTED, other]}, "gen")


def test_no_output_in_the_sns_guide_or_two_different_policies_are_refused():
    with pytest.raises(ValueError, match="prints the attributes"):
        r.build({"outputs": [OTHER_OUTPUT], "statements": [PRINTED]}, "gen")
    different = copy.deepcopy(OUTPUT)
    different["attributes"]["Policy"]["Version"] = "2012-10-17"
    with pytest.raises(ValueError, match="different policies"):
        r.build({"outputs": [OUTPUT, different], "statements": [PRINTED]}, "gen")


def test_check_compares_the_file_with_what_its_source_gives(tmp_path, monkeypatch):
    src = tmp_path / "source.json"
    src.write_text(json.dumps(SOURCE))
    monkeypatch.setattr(r, "SOURCE", src)
    monkeypatch.setattr(r, "REPO_ROOT", tmp_path)
    output = tmp_path / "sns-default-topic-policy.json"
    assert r.main(["--output", str(output)]) == 0
    assert r.main(["--check", "--output", str(output)]) == 0
    output.write_text(output.read_text().replace("SNS:Publish", "SNS:Receive"))
    assert r.main(["--check", "--output", str(output)]) == 1


def test_the_generated_table_is_what_the_vendored_guides_give():
    assert r.main(["--check"]) == 0
