#!/usr/bin/env python3
"""Tests for fetch_bedrock_guardrail_permissions.py, on the Amazon Bedrock user guide's prerequisites for model
inference in its markup."""
from __future__ import annotations

import json

import pytest

import fetch_bedrock_guardrail_permissions as f
import vendored_sources

USE = '<code class="code">bedrock:GetGuardrail</code> – Required to use a guardrail during model invocation.'
REQUIRED = '<code class="code">bedrock:ApplyGuardrail</code> – Required to apply a guardrail during model invocation.'


def prerequisites(*required: str) -> str:
    said = (*(required or (USE, REQUIRED)),
            '<code class="code">bedrock:ListGuardrails</code> – Required to choose a guardrail in the Amazon Bedrock '
            'console.')
    # As the page nests it: the list opens inside the item introducing it.
    return ('<html><body><ul><li class="listitem"><p>The following actions allow a role to access and apply guardrails '
            'from Amazon Bedrock Guardrails during model invocation:</p><div class="itemizedlist">'
            '<ul class="itemizedlist">'
            + "".join(f'<li class="listitem"><p>{each}</p></li>' for each in said)
            + "</ul></div></li></ul></body></html>")


def test_the_actions_required_to_apply_and_to_use_a_guardrail_are_copied_with_their_sentences():
    built = f.build({f.PREREQUISITES: prerequisites()}.__getitem__)
    assert built["_source"]["pages"] == [f.PREREQUISITES]
    assert built["_source"]["fetcher"] == "tools/aws/fetch_bedrock_guardrail_permissions.py"
    # bedrock:ListGuardrails' item says it is required in the console, not during model invocation.
    assert built["actions"] == [
        {"action": "bedrock:ApplyGuardrail",
         "sentence": "bedrock:ApplyGuardrail – Required to apply a guardrail during model invocation."},
        {"action": "bedrock:GetGuardrail",
         "sentence": "bedrock:GetGuardrail – Required to use a guardrail during model invocation."}]


@pytest.mark.parametrize("page", [
    prerequisites(USE, REQUIRED.replace("during model invocation", "during inference")),
    prerequisites(USE.replace("during model invocation", "during inference"), REQUIRED),
    prerequisites(REQUIRED),
    prerequisites(USE, REQUIRED, REQUIRED.replace("ApplyGuardrail", "ApplyGuardrails")),
    prerequisites(USE, USE.replace("GetGuardrail", "GetGuardrails"), REQUIRED),
])
def test_a_page_whose_wording_changed_is_refused(page):
    with pytest.raises(ValueError, match="not one"):
        f.build({f.PREREQUISITES: page}.__getitem__)


def test_verify_fails_on_a_stale_file_and_cannot_run_without_the_page(tmp_path, monkeypatch, capsys):
    pages_now = {f.PREREQUISITES: prerequisites()}
    output = tmp_path / "bedrock-guardrail-permissions.json"
    monkeypatch.setattr(f, "OUTPUT", output)
    monkeypatch.setattr(vendored_sources, "REPO_ROOT", tmp_path)
    assert f.main([], fetch=pages_now.__getitem__) == 0
    assert [each["action"] for each in json.loads(output.read_text(encoding="utf-8"))["actions"]] == [
        "bedrock:ApplyGuardrail", "bedrock:GetGuardrail"]
    assert f.main(["--verify"], fetch=pages_now.__getitem__) == 0
    assert not f.stale(json.loads(output.read_text(encoding="utf-8")), pages_now)
    pages_now[f.PREREQUISITES] = prerequisites(USE.replace("bedrock:GetGuardrail", "bedrock:UseGuardrail"), REQUIRED)
    assert f.main(["--verify"], fetch=pages_now.__getitem__) == 1

    def unreachable(url: str) -> str:
        raise OSError("unreachable")
    assert f.main(["--verify"], fetch=unreachable) == 2
    assert "could not read the Amazon Bedrock user guide" in capsys.readouterr().err
