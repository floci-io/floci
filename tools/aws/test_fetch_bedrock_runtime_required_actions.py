#!/usr/bin/env python3
"""Tests for fetch_bedrock_runtime_required_actions.py, on the Service Reference and pages in the Amazon Bedrock API
reference's markup."""
from __future__ import annotations

import pytest

import fetch_bedrock_runtime_required_actions as f


def operation(name: str, *actions: str, client: str = "bedrock-runtime") -> dict:
    return {"Name": name, "SDK": [{"Name": client, "Package": "Boto3"}],
            "AuthorizedActions": [{"Service": "bedrock", "Name": action} for action in actions]}


REFERENCE = {
    "Actions": [{"Name": name} for name in ("ApplyGuardrail", "InvokeModel", "InvokeTool", "RetrieveAndGenerate")],
    "Operations": [
        operation("Converse", "ApplyGuardrail", "InvokeModel", "InvokeTool"),
        # An operation of its own action's name, one listed with one action, and one of another client have no page
        # read.
        operation("InvokeModel", "ApplyGuardrail", "InvokeModel"),
        operation("InvokeModelWithBidirectionalStream", "InvokeModel"),
        operation("RetrieveAndGenerateStream", "RetrieveAndGenerate", "InvokeModel", client="bedrock-agent-runtime"),
    ],
}
REQUIRES = ('<p>This operation requires permission for the <code class="code">bedrock:InvokeModel</code> action on '
            'both the inference target and the project.\n      If you omit <code class="code">projectIdentifier</code> '
            'or specify <code class="code">default</code>, this includes permission on the default project for your '
            'account.</p>')
DENY = ('<div class="awsdocs-note-text"><p>To deny all inference access to resources that you specify in the modelId '
        'field, you\n need to deny access to the <code class="code">bedrock:InvokeModel</code> and\n <code class="code">'
        'bedrock:InvokeModelWithResponseStream</code> actions.</p></div>')


def page(*paragraphs: str) -> str:
    return (f'<div id="main-col-body"><h1>Converse</h1><p>Sends messages to the specified model.</p>'
            f'{"".join(paragraphs)}</div><div class="prev-next"></div>')


def test_the_action_an_operation_requires_is_read_with_its_sentence():
    built = f.build(REFERENCE, {"Converse": page(REQUIRES, DENY)})
    assert built["required"] == [{
        "operation": "Converse",
        "sentence": "This operation requires permission for the bedrock:InvokeModel action on both the inference "
                    "target and the project.",
        "action": "bedrock:InvokeModel"}]
    assert f.operations(REFERENCE) == ["Converse"]


def test_what_a_request_leaving_a_member_out_acts_on_is_read_with_its_sentence():
    built = f.build(REFERENCE, {"Converse": page(REQUIRES, DENY)})
    assert built["omitted"] == [{
        "operation": "Converse",
        "sentence": "If you omit projectIdentifier or specify default, this includes permission on the default "
                    "project for your account.",
        "member": "projectIdentifier", "value": "default", "type": "project"}]
    # A page saying it nowhere gives nothing, and the same words in another paragraph are not its requirement's.
    alone = ('<p>This operation requires permission for the <code class="code">bedrock:InvokeModel</code> '
             'action.</p>')
    assert f.read_omitted("Converse", page(alone)) == []
    assert f.read_omitted("Converse", page(alone, "<p>If you omit modelId, nothing is sent.</p>")) == []


def test_a_reworded_sentence_on_a_member_left_out_is_refused():
    with pytest.raises(ValueError, match="leaving a member out acts on in no wording it used"):
        f.build(REFERENCE, {"Converse": page(REQUIRES.replace("this includes permission on",
                                                              "you need permission on"))})


def test_the_member_naming_what_inference_actions_deny_is_read_with_its_sentence():
    built = f.build(REFERENCE, {"Converse": page(REQUIRES, DENY)})
    assert built["specified"] == [{
        "operation": "Converse",
        "sentence": "To deny all inference access to resources that you specify in the modelId field, you need to "
                    "deny access to the bedrock:InvokeModel and bedrock:InvokeModelWithResponseStream actions.",
        "member": "modelId", "actions": ["bedrock:InvokeModel", "bedrock:InvokeModelWithResponseStream"]}]
    assert f.read_specified("Converse", page(REQUIRES)) == []
    with pytest.raises(ValueError, match="naming what inference actions deny in no wording it used"):
        f.read_specified("Converse", page(DENY.replace("resources that you specify in", "resources named by")))


def test_a_sentence_naming_no_target_is_read_too():
    said = page('<p>This operation requires permission for the <code class="code">bedrock:InvokeModel</code> '
                'action.</p>')
    assert f.read_required("Converse", said)["action"] == "bedrock:InvokeModel"


def test_a_page_whose_layout_or_wording_changed_is_refused():
    # A sentence AWS rewords is refused rather than leaving the operation checked as an action AWS does not publish.
    with pytest.raises(ValueError, match="in no wording it used"):
        f.build(REFERENCE, {"Converse": page(REQUIRES.replace("requires permission for the",
                                                              "requires the permission"))})
    # A page saying it nowhere, or twice, is refused too.
    with pytest.raises(ValueError, match="gives 0 sentences"):
        f.build(REFERENCE, {"Converse": page(DENY)})
    with pytest.raises(ValueError, match="gives 2 sentences"):
        f.build(REFERENCE, {"Converse": page(REQUIRES, REQUIRES)})


def test_the_file_is_stale_when_the_reference_or_a_page_says_something_else():
    pages = {"Converse": page(REQUIRES)}
    vendored = f.build(REFERENCE, pages)
    assert not f.stale(vendored, REFERENCE, pages)
    assert f.stale(vendored, REFERENCE, {"Converse": page(REQUIRES.replace("bedrock:InvokeModel",
                                                                           "bedrock:InvokeTool"))})
