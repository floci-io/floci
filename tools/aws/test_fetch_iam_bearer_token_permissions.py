#!/usr/bin/env python3
"""Tests for fetch_iam_bearer_token_permissions.py, on a page in the Amazon Bedrock guide's markup."""
from __future__ import annotations

import pytest

import fetch_iam_bearer_token_permissions as f

PAGE = f.PAGES[0]
PAIRS = ('<p>Each action has a corresponding <code class="code">bearerTokenType</code> condition key that you can use '
         'with <a href="https://docs.aws.amazon.com/IAM/latest/UserGuide/reference_policies_elements_condition_operators'
         '.html#Conditions_String">string condition operators</a> to specify the type of bearer token for which to '
         'apply the permission. Use <code class="code">bedrock:bearerTokenType</code> with <code class="code">'
         'bedrock:CallWithBearerToken</code> and <code class="code">bedrock-mantle:bearerTokenType</code> with <code '
         'class="code">bedrock-mantle:CallWithBearerToken</code>. You can specify one of the following values:</p>')
SHORT = ('<p><code class="code">SHORT_TERM</code> – Specifies short-term Amazon Bedrock API keys in the '
         'condition.</p>')
LONG = '<p><code class="code">LONG_TERM</code> – Specifies long-term Amazon Bedrock API keys in the condition.</p>'


def page(pairs: str = PAIRS, values: tuple[str, ...] = (SHORT, LONG)) -> str:
    return ("<html><body><h1>Control permissions for generating and using Amazon Bedrock API keys</h1>"
            "<p>Amazon Bedrock API keys can be used with two endpoints, each controlled by a separate IAM action.</p>"
            + pairs + "".join(f'<div class="itemizedlist"><ul><li class="listitem">{value}</li></ul></div>'
                              for value in values) + "</body></html>")


def served(content: str | None = None):
    return {PAGE: page() if content is None else content}.__getitem__


def test_each_action_is_copied_with_its_condition_key_and_the_values_for_each_kind_of_key():
    built = f.build(served())
    assert built["_source"]["pages"] == [PAGE]
    assert built["_source"]["fetcher"] == "tools/aws/fetch_iam_bearer_token_permissions.py"
    assert built["bearerTokens"] == [{
        "page": PAGE,
        "sentence": "Use bedrock:bearerTokenType with bedrock:CallWithBearerToken and bedrock-mantle:bearerTokenType "
                    "with bedrock-mantle:CallWithBearerToken.",
        "pairs": [{"action": "bedrock:CallWithBearerToken", "conditionKey": "bedrock:bearerTokenType"},
                  {"action": "bedrock-mantle:CallWithBearerToken", "conditionKey": "bedrock-mantle:bearerTokenType"}],
        "values": [
            {"sentence": "SHORT_TERM – Specifies short-term Amazon Bedrock API keys in the condition.",
             "value": "SHORT_TERM", "term": "short-term"},
            {"sentence": "LONG_TERM – Specifies long-term Amazon Bedrock API keys in the condition.",
             "value": "LONG_TERM", "term": "long-term"},
        ],
    }]


@pytest.mark.parametrize("changed, message", [
    (page(pairs=PAIRS.replace("Each action has", "Every action has")), "in 0 sentences"),
    (page(pairs=PAIRS.replace(" with <code", " for <code")), "in 0 sentences"),
    (page(pairs=PAIRS + PAIRS), "in 2 sentences"),
    (page(pairs=PAIRS.replace('"code">bedrock-mantle:bearerTokenType', '"code">bedrock:bearerTokenType')),
     "a key of another namespace"),
    (page(pairs=PAIRS.replace("bedrock-mantle:", "bedrock:")), "one action with two condition keys"),
    (page(values=(SHORT,)), "not one for short-term keys and one for long-term keys"),
    (page(values=(SHORT, SHORT)), "not one for short-term keys and one for long-term keys"),
    (page(values=(SHORT, LONG.replace("LONG_TERM", "SHORT_TERM"))),
     "not one for short-term keys and one for long-term keys"),
    (page(values=(SHORT, LONG.replace("Specifies", "Names"))),
     "not one for short-term keys and one for long-term keys"),
])
def test_a_page_whose_wording_changed_is_refused(changed, message):
    with pytest.raises(ValueError, match=message):
        f.build(served(changed))


def test_the_file_is_stale_when_the_page_says_something_else():
    vendored = f.build(served())
    assert not f.stale(vendored, served())
    assert f.stale(vendored, served(page(values=(SHORT.replace("SHORT_TERM", "TEMPORARY"), LONG))))
    assert f.stale(vendored, served(page(pairs=PAIRS.replace(
        ' and <code class="code">bedrock-mantle:bearerTokenType</code> with <code class="code">'
        'bedrock-mantle:CallWithBearerToken</code>', ""))))
    # The date it was read on alone is no change.
    vendored["_source"]["retrieved"] = "2000-01-01"
    assert not f.stale(vendored, served())


def test_verify_fails_on_a_stale_file_and_cannot_run_without_the_guide(tmp_path, monkeypatch, capsys):
    pages = {PAGE: page()}
    output = tmp_path / "iam-bearer-token-permissions.json"
    monkeypatch.setattr(f, "OUTPUT", output)
    monkeypatch.setattr(f.vendored_sources, "REPO_ROOT", tmp_path)
    assert f.main([], fetch=pages.__getitem__) == 0
    assert f.main(["--verify"], fetch=pages.__getitem__) == 0
    pages[PAGE] = page(values=(SHORT, LONG.replace("LONG_TERM", "PERMANENT")))
    assert f.main(["--verify"], fetch=pages.__getitem__) == 1

    def unreachable(url: str) -> str:
        raise OSError("unreachable")
    assert f.main(["--verify"], fetch=unreachable) == 2
    assert "could not read the Amazon Bedrock guide" in capsys.readouterr().err
