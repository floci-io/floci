#!/usr/bin/env python3
"""Tests for fetch_sts_oidc_claim_keys.py, on pages in the IAM User Guide's markup."""
from __future__ import annotations

import json

import pytest

import fetch_sts_oidc_claim_keys as f

APPLIES = "Use this mapping if your IdP is not listed in the tab options."
OTHERWISE = ('If no value is set for <code class="code">azp</code>, the <code class="code">aud</code>\n'
             '   condition key maps to the <code class="code">aud</code> claim.')
AUDIENCE = ('If your OIDC identity provider is setting both <code class="code">aud</code> and <code class="code">azp'
            '</code>\n claims in the token, AWS STS will use the value in the <code class="code">azp</code> claim as '
            'the\n <code class="code">aud</code> claim.')
MATCHED = 'If <code class="code">azp</code> is set, AWS STS matches it against the\n   registered client IDs.'
HEADER = "<th>AWS STS condition key</th><th>IdP JWT claim</th><th>Available in session</th>"
ROWS = [("amr", "<p>amr</p>", "Yes"), ("aud", f"<p>azp</p><p>{OTHERWISE}</p><p>{MATCHED}</p>", "Yes"),
        ("sub", "<p>sub</p>", "Yes")]
CLIENT_IDS = ('For identity providers that use the default mapping, the following table shows\n which claim AWS STS '
              'matches against the client IDs that you registered for the IAM\n OIDC identity provider, and which '
              'claim each condition key contains.')
CLIENT_HEADER = ('<th>ID token</th><th>Claim matched against client IDs</th><th>\n<code class="code">aud</code> '
                 'condition key</th><th>\n<code class="code">oaud</code> condition key</th>')
CLIENT_ROWS = [
    ('No <code class="code">azp</code> claim (single <code class="code">aud</code> value)', "aud", "aud", "aud"),
    ('<code class="code">azp</code> claim present', "azp", "azp",
     '<code class="code">aud</code> (first value if multi-valued)'),
    ('No <code class="code">azp</code> claim (more than one <code class="code">aud</code> value)',
     'None. The request fails with <code class="code">InvalidIdentityToken</code>.', "Not applicable",
     "Not applicable"),
]
MISMATCH = ('If the\n<code class="code">azp</code> claim doesn\'t match a registered client ID, the request fails with\n'
            '<code class="code">InvalidIdentityToken</code>, even if the <code class="code">aud</code> claim matches.')


def row(key: str, claim: str, session: str) -> str:
    return (f'<tr><td tabindex="-1"><p>{key}</p></td><td tabindex="-1">{claim}</td>'
            f'<td tabindex="-1"><p>{session}</p></td></tr>')


def client_row(*cells: str) -> str:
    return "<tr>" + "".join(f'<td tabindex="-1"><p>{cell}</p></td>' for cell in cells) + "</tr>"


def keys_page(applies: str = APPLIES, header: str = HEADER, rows=ROWS, tab: str = "default",
              section: str = "condition-keys-wif", client_ids: str = CLIENT_IDS, client_header: str = CLIENT_HEADER,
              client_rows=CLIENT_ROWS, mismatch: str = MISMATCH) -> str:
    body = "".join(row(*each) for each in rows)
    clients = "".join(client_row(*each) for each in client_rows)
    return (f'<h2 id="{section}">Available keys for AWS OIDC federation</h2><awsdocs-tabs><dl>'
            f'<dt>Default</dt><dd tab-id="{tab}"><p>Default lists the standard OIDC claims. {applies} </p>'
            f'<table id="d0e1"><thead><tr>{header}</tr></thead>{body}</table>'
            # A code example's own tabs, nested in the Default tab, which do not end it.
            f'<awsdocs-tabs><dl><dt>JSON</dt><dd tab-id="json"><pre>{{}}</pre></dd></dl></awsdocs-tabs>'
            f'<p>More on the keys.</p><dl><dt>aud</dt><dd><p>{client_ids}</p>'
            f'<table id="d0e2"><thead><tr>{client_header}</tr></thead>{clients}</table>'
            f'<p>A token with more than one aud value must contain an azp claim. {mismatch} To accept the token, add '
            f'the azp value as a client ID.</p></dd></dl></dd>'
            f'<dt>AWS STS</dt><dd tab-id="aws-sts"><p>Use this mapping if your IdP is not listed in the tab options.'
            f'</p><table><thead><tr>{HEADER}</tr></thead>{row("jti", "<p>jti</p>", "No")}</table></dd></dl>'
            f'</awsdocs-tabs><h2 id="condition-keys-wif-more-info">More information</h2>')


def provider_page(sentence: str = AUDIENCE) -> str:
    return (f'<div class="awsdocs-note-text"><p>If your IdP JWT token includes the <code class="code">azp</code> '
            f'claim, enter this value as the Audience value.</p><p>{sentence}</p></div>')


def test_the_default_tab_s_rows_and_the_audience_sentence_are_copied_as_the_pages_give_them():
    built = f.build(keys_page(), provider_page())
    assert built["default"] == {"sentence": APPLIES, "keys": [
        {"key": "amr", "claim": "amr", "inSession": True},
        {"key": "aud", "claim": "azp", "inSession": True, "otherwise": "aud",
         "otherwiseSentence": "If no value is set for azp, the aud condition key maps to the aud claim.",
         "matched": True, "matchedSentence": "If azp is set, AWS STS matches it against the registered client IDs."},
        {"key": "sub", "claim": "sub", "inSession": True}]}
    assert built["audience"] == {"claim": "aud", "preferred": "azp", "sentence": "If your OIDC identity provider is "
                                 "setting both aud and azp claims in the token, AWS STS will use the value in the azp "
                                 "claim as the aud claim."}


@pytest.mark.parametrize("arguments, problem", [
    ({"section": "condition-keys-oidc"}, "has no section condition-keys-wif"),
    ({"tab": "standard"}, "has no default tab"),
    ({"applies": "Use this mapping for any IdP."}, "which IdPs its default mapping is for"),
    ({"header": "<th>Key</th><th>Claim</th>"}, "heads its table"),
    ({"rows": [("amr", "<p>amr</p>", "Sometimes")]}, "not a key, a claim and Yes or No"),
    ({"rows": [("amr", "<p>amr</p><p>a</p><p>b</p><p>c</p>", "Yes")]}, "is not a key, its claim"),
    ({"rows": [("aud", f"<p>azp</p><p>{OTHERWISE.replace('maps to', 'is')}</p>", "Yes")]}, "no longer names"),
    ({"rows": [("oaud", f"<p>azp</p><p>{OTHERWISE}</p>", "No")]}, "no longer names"),
    ({"rows": [("sub", "<p>sub</p>", "Yes"), ("sub", "<p>aud</p>", "No")]}, "gives no keys, or one twice"),
])
def test_a_reworded_keys_page_is_refused(arguments, problem):
    with pytest.raises(ValueError, match=problem):
        f.build(keys_page(**arguments), provider_page())


def test_a_reworded_provider_page_is_refused():
    with pytest.raises(ValueError, match="which claim AWS STS reads a token's audience from"):
        f.build(keys_page(), provider_page(AUDIENCE.replace("azp</code> claim as", "aud</code> claim as")))
    with pytest.raises(ValueError, match="which claim AWS STS reads a token's audience from"):
        f.build(keys_page(), provider_page(AUDIENCE + "</p><p>" + AUDIENCE))


def test_the_client_id_table_gives_each_token_its_matched_claim_or_its_refusal_and_each_key_its_claim():
    built = f.build(keys_page(), provider_page())["clientIds"]
    assert built["sentence"].startswith("For identity providers that use the default mapping, the following table")
    assert built["tokens"] == [
        {"token": "No azp claim (single aud value)", "absent": "azp", "single": "aud", "matched": "aud",
         "keys": {"aud": {"claim": "aud"}, "oaud": {"claim": "aud"}}},
        {"token": "azp claim present", "present": "azp", "matched": "azp",
         "keys": {"aud": {"claim": "azp"}, "oaud": {"claim": "aud", "first": True}}},
        {"token": "No azp claim (more than one aud value)", "absent": "azp", "several": "aud",
         "refused": "InvalidIdentityToken"}]
    assert built["mismatch"] == {"claim": "azp", "refused": "InvalidIdentityToken", "other": "aud", "sentence": (
        "If the azp claim doesn't match a registered client ID, the request fails with InvalidIdentityToken, even if "
        "the aud claim matches.")}


@pytest.mark.parametrize("arguments, problem", [
    ({"client_ids": "The following table shows the claims."}, "which claim AWS STS matches against the registered"),
    ({"mismatch": MISMATCH.replace("even if", "unless")}, "whose matched claim is no registered client ID"),
    ({"client_header": "<th>Token</th><th>Claim</th>"}, "has no one table headed"),
    ({"client_header": CLIENT_HEADER.replace("condition key", "key")}, "not each a condition key"),
    ({"client_rows": [("A token", "aud", "aud", "aud")]}, "leaves out or sets no claim"),
    ({"client_rows": [("azp claim present", "azp", "azp (every value)", "aud")]}, "not a claim nor not applicable"),
    ({"client_rows": [("azp claim present", "None. The request fails with X.", "azp", "aud")]},
     "neither a claim with each key held nor a refusal"),
    ({"client_rows": [("azp claim present", "azp", "Not applicable", "aud")]},
     "neither a claim with each key held nor a refusal"),
    ({"client_rows": [("azp claim present", "azp", "azp")]}, "is not a token, its claim matched"),
    ({"client_rows": [("azp claim present", "azp", "azp", "aud")] * 2}, "or one twice"),
    ({"rows": [("aud", f"<p>azp</p><p>{MATCHED.replace('matches it', 'reads it')}</p>", "Yes")]},
     "nor says AWS STS matches azp"),
    ({"rows": [("aud", f"<p>azp</p><p>{MATCHED}</p><p>{MATCHED}</p>", "Yes")]}, "nor says AWS STS matches azp"),
])
def test_a_reworded_client_id_table_or_row_is_refused(arguments, problem):
    with pytest.raises(ValueError, match=problem):
        f.build(keys_page(**arguments), provider_page())


def test_stale_compares_everything_but_the_date():
    built = f.build(keys_page(), provider_page())
    assert not f.stale(dict(built, _source={"retrieved": "2000-01-01"}), keys_page(), provider_page())
    assert f.stale(built, keys_page(rows=ROWS[:2]), provider_page())


def test_the_vendored_file_is_what_its_fetcher_writes():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    assert [(entry["key"], entry["claim"], entry.get("otherwise")) for entry in vendored["default"]["keys"]] == [
        ("amr", "amr", None), ("aud", "azp", "aud"), ("email", "email", None), ("oaud", "aud", None),
        ("sub", "sub", None)]
    assert (vendored["audience"]["claim"], vendored["audience"]["preferred"]) == ("aud", "azp")
    assert [(token["token"], token.get("matched"), token.get("refused")) for token in vendored["clientIds"]["tokens"]] \
        == [("No azp claim (single aud value)", "aud", None), ("azp claim present", "azp", None),
            ("No azp claim (more than one aud value)", None, "InvalidIdentityToken")]
    assert vendored["_source"]["fetcher"] == "tools/aws/fetch_sts_oidc_claim_keys.py"
