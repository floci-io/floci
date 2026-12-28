#!/usr/bin/env python3
"""Tests for fetch_sns_topic_policy_actions.py, on pages in the layout of the Amazon SNS Developer Guide and a source in
the layout of AWS's emulator of SNS."""
from __future__ import annotations

import json

import pytest

import fetch_sns_topic_policy_actions as f
import vendored_sources

PERMISSIONS = '''# Amazon SNS API permissions: Actions and resources reference

The following list grants information specific to the Amazon SNS implementation of access control:
+ Each policy must have a unique policy `Id`

## Policy quotas
<a name="sns-policy-quotas"></a>

| Name | Maximum quota |
| --- | --- |
| Bytes | 30 kb |

## Valid Amazon SNS policy actions
<a name="sns-valid-policy-actions"></a>

Amazon SNS supports the actions shown in the following table.


| Action | Description |
| --- | --- |
| sns:AddPermission | Grants permission to add permissions to the topic policy. |
| sns:GetTopicAttributes  | Grants permission to receive all of the topic attributes. |
| sns:Publish  | Grants permission to both publish and publish batch to a topic or endpoint. |

## Service-specific keys
<a name="sns-service-specific-keys"></a>

| Key | Description |
| --- | --- |
| sns:Endpoint | The URL, email address, or ARN from a Subscribe request. |
'''
TABLE_SENTENCE = "Amazon SNS supports the actions shown in the following table."
USE_CASES = '''# Example cases for Amazon SNS access control

## Grant AWS account access to a topic
<a name="sns-grant-aws-account-access-to-topic"></a>

For example, if you call `AddPermission` on the topic arn:aws:sns:us-east-2:444455556666:MyTopic, specify AWS \
account ID 1111-2222-3333, the `Publish` action, and the label `grant-1234-publish`, Amazon SNS will generate and \
insert the following policy statement into the topic's access control policy:

After this statement is added, the AWS account 1111-2222-3333 will have permission to publish messages to
the topic.

## Limit subscriptions to HTTPS
<a name="sns-limit-subscriptions-to-https"></a>

After this statement is added, the AWS account 1111-2222-3333 will have permission to subscribe to the \
topic.
'''
GRANTS = ("After this statement is added, the AWS account 1111-2222-3333 will have permission to publish messages to "
          "the topic.")
STATE = '''/// The action a policy statement of this service may name, which names no API operation
/// of it at all.
///
/// Recorded evidence: a topic access policy whose statement allows `SNS:Subscribe`,
/// `SNS:Receive` and `SNS:GetTopicAttributes` is accepted.
pub const RECEIVE_ACTION: &str = "Receive";

/// Every action name Amazon SNS defines ("Receive" is one of them).
pub const ACTION_NAMES: &[&str] = &[
    "AddPermission",
    "Publish",
    "PublishBatch",
    RECEIVE_ACTION,
    "Subscribe",
];
'''
EVIDENCE = ("Recorded evidence: a topic access policy whose statement allows `SNS:Subscribe`, `SNS:Receive` and "
            "`SNS:GetTopicAttributes` is accepted.")
MODEL = {"operations": {name: {} for name in ("AddPermission", "Publish", "PublishBatch", "Subscribe")}}


def fetch(permissions: str = PERMISSIONS, use_cases: str = USE_CASES, state: str = STATE):
    return {f.PERMISSIONS: permissions, f.USE_CASES: use_cases, f.STATE: state}.__getitem__


def build(**changed) -> dict:
    return f.build(fetch(**changed), MODEL, "botocore test")


def test_the_table_the_grant_and_each_action_beyond_the_models_operations_are_read():
    built = build()
    assert built["namespace"] == "sns"
    assert built["quote"] == TABLE_SENTENCE
    # sns:Endpoint, a key of the next section's table, is none of them.
    assert built["actions"] == ["AddPermission", "GetTopicAttributes", "Publish"]
    # The sentence of the grant's own section, its line break read as a space, not the one of the next section.
    assert built["grants"] == GRANTS
    # PublishBatch is an operation of the model, so only Receive is an action beyond them.
    assert built["policyOnly"] == [{"action": "Receive", "evidence": EVIDENCE}]
    assert built["_source"]["pages"] == [f.PERMISSIONS, f.USE_CASES]
    assert built["_source"]["files"] == [f.STATE]


def test_an_action_the_emulator_lists_that_is_an_operation_of_the_model_is_not_one_beyond_them():
    model = {"operations": {**MODEL["operations"], "Receive": {}}}
    assert f.build(fetch(), model, "botocore test")["policyOnly"] == []


@pytest.mark.parametrize("source, changed, refusal", [
    ("permissions", lambda page: page.replace("## Valid Amazon SNS policy actions", "## Actions"), "has no section"),
    ("permissions", lambda page: page.replace(TABLE_SENTENCE, "These are the actions."), "no longer says which"),
    ("permissions", lambda page: page.replace("sns:GetTopicAttributes", "s3:GetObject"), "not of one namespace"),
    ("permissions", lambda page: page.replace("| sns:AddPermission", "| `sns:AddPermission`"), "which is no action"),
    ("permissions", lambda page: page.replace("| sns:Publish", "| Publish"), "which is no action"),
    ("use_cases", lambda page: page.replace("## Grant AWS account access to a topic", "## Grants"), "has no section"),
    ("use_cases", lambda page: page.replace("will have permission to publish", "may publish"), "no longer says what"),
    ("state", lambda source: source.replace("ACTION_NAMES", "NAMES"), "has no constant ACTION_NAMES"),
    ("state", lambda source: source.replace("    RECEIVE_ACTION,", "    receive(),"), "neither a string"),
    ("state", lambda source: source.replace("    RECEIVE_ACTION,", "    OTHER_ACTION,"), "does not define"),
    ("state", lambda source: source.replace("    RECEIVE_ACTION,", '    "Receive",'), "by no constant of its own"),
    ("state", lambda source: source.replace("Recorded evidence:", "Seen:"), "records nothing of SNS:Receive"),
    ("state", lambda source: source.replace("`SNS:Receive` and", "and"), "records nothing of SNS:Receive"),
    ("state", lambda source: source.replace(STATE[STATE.index("    \"AddPermission\""):STATE.index("];")], ""),
     "lists nothing"),
])
def test_a_source_worded_or_laid_out_otherwise_is_refused(source, changed, refusal):
    with pytest.raises(ValueError, match=refusal):
        build(**{source: changed({"permissions": PERMISSIONS, "use_cases": USE_CASES, "state": STATE}[source])})


def test_a_doc_comment_above_the_constants_own_is_not_read_as_its_own():
    # A blank line ends the documentation, so what the comment above it records is not the constant's.
    state = STATE.replace("/// `SNS:Receive` and `SNS:GetTopicAttributes` is accepted.\n",
                          "/// `SNS:Receive` and `SNS:GetTopicAttributes` is accepted.\n\n// a note\n")
    with pytest.raises(ValueError, match="records nothing of SNS:Receive"):
        build(state=state)


@pytest.mark.parametrize("source, changed", [
    ("permissions", lambda page: "\n".join(line for line in page.splitlines() if "sns:Publish" not in line)),
    ("use_cases", lambda page: page.replace("publish messages to\nthe topic", "publish to the topic")),
    ("state", lambda source: source.replace("is accepted.", "is accepted on AWS.")),
])
def test_the_vendored_file_is_stale_once_a_source_says_something_else(source, changed):
    built = build()
    assert not vendored_sources.stale(built, build(), f.FIELDS)
    sources = {"permissions": PERMISSIONS, "use_cases": USE_CASES, "state": STATE}
    assert vendored_sources.stale(built, build(**{source: changed(sources[source])}), f.FIELDS)


def test_verify_compares_the_vendored_file_with_stub_sources(capsys):
    # The stub table lists three actions, the vendored file the guide's own.
    assert f.main(["--verify"], fetch=fetch()) == 1
    assert "no longer matches" in capsys.readouterr().err


def test_the_vendored_file_holds_the_guides_table_and_receive():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    assert vendored["namespace"] == "sns"
    assert vendored["quote"] == TABLE_SENTENCE
    assert {"AddPermission", "DeleteTopic", "GetTopicAttributes", "ListSubscriptionsByTopic", "ListTagsForResource",
            "Publish", "RemovePermission", "SetTopicAttributes", "Subscribe"} <= set(vendored["actions"])
    assert vendored["grants"] == GRANTS
    assert [each["action"] for each in vendored["policyOnly"]] == ["Receive"]
