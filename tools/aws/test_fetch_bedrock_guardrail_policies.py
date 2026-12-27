#!/usr/bin/env python3
"""Tests for fetch_bedrock_guardrail_policies.py, on the Amazon Bedrock user guide's page in its markup."""
from __future__ import annotations

import json

import pytest

import fetch_bedrock_guardrail_policies as f
import vendored_sources

SUPPORTED = ('Guardrails only supports the <code class="code">bedrock:ApplyGuardrail</code> and '
             '<code class="code">bedrock:GetGuardrail</code> actions in RBPs.')
ONLY = 'For guardrail-profile resources, only <code class="code">ApplyGuardrail</code> is supported.'


def page(*said: str) -> str:
    return ("<html><body><p>Guardrails does not support sharing outside of your organization.</p><p>"
            + " ".join(said) + "</p></body></html>")


def test_each_types_actions_are_copied_with_their_sentence():
    built = f.build({f.PAGE: page(SUPPORTED, ONLY)}.__getitem__)
    assert built["_source"]["fetcher"] == "tools/aws/fetch_bedrock_guardrail_policies.py"
    assert built["policies"] == [
        {"type": "guardrail", "actions": ["bedrock:ApplyGuardrail", "bedrock:GetGuardrail"],
         "sentence": "Guardrails only supports the bedrock:ApplyGuardrail and bedrock:GetGuardrail actions in RBPs."},
        {"type": "guardrail-profile", "actions": ["bedrock:ApplyGuardrail"],
         "sentence": "For guardrail-profile resources, only ApplyGuardrail is supported."}]
    assert not f.stale(built, {f.PAGE: page(SUPPORTED, ONLY)})
    assert f.stale(built, {f.PAGE: page(SUPPORTED.replace("GetGuardrail", "ListGuardrails"), ONLY)})


def test_three_actions_are_read_as_a_list():
    assert f.named("bedrock:Apply, bedrock:Get, and bedrock:List", None) == [
        "bedrock:Apply", "bedrock:Get", "bedrock:List"]


@pytest.mark.parametrize("said, message", [
    ((SUPPORTED,), "1 lists of the actions a policy supports and 0"),
    ((ONLY,), "0 lists of the actions a policy supports and 1"),
    ((SUPPORTED, SUPPORTED, ONLY), "2 lists"),
    ((SUPPORTED.replace("bedrock:GetGuardrail", "s3:GetObject"), ONLY), "not of one service"),
    ((SUPPORTED.replace("bedrock:GetGuardrail", "every"), ONLY), "which is no action"),
    ((SUPPORTED.replace("bedrock:GetGuardrail", "GetGuardrail"), ONLY), "which is no action")])
def test_a_reworded_page_fails(said, message):
    with pytest.raises(ValueError, match=message):
        f.build({f.PAGE: page(*said)}.__getitem__)


def test_verify_compares_the_vendored_file_with_the_page(tmp_path, monkeypatch, capsys):
    monkeypatch.setattr(vendored_sources, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f, "OUTPUT", tmp_path / "policies.json")
    assert f.main([], lambda url: page(SUPPORTED, ONLY)) == 0
    assert json.loads(f.OUTPUT.read_text())["policies"][1]["type"] == "guardrail-profile"
    assert f.main(["--verify"], lambda url: page(SUPPORTED, ONLY)) == 0
    assert f.main(["--verify"], lambda url: page(SUPPORTED, ONLY.replace("ApplyG", "GetG"))) == 1
    assert "make iam-authorized-actions-sync" in capsys.readouterr().err
