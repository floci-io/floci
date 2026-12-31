#!/usr/bin/env python3
"""Tests for fetch_iam_shared_oidc_providers.py, on a page in the IAM User Guide's markup."""
from __future__ import annotations

import json

import pytest

import fetch_iam_shared_oidc_providers as f

HEADER = "<th>OIDC IdP</th><th>OIDC URL</th><th>Tenancy Claim</th><th>Required Claims</th>"
COGNITO = ("Amazon Cognito", ["cognito-identity.amazonaws.com"], "aud", ["cognito-identity.amazonaws.com:aud"])
SENTINEL = ("Azure Sentinel", ["https://sts.windows.net/33e0"], "sts:RoleSessionName", ["sts:RoleSessionName"])
GITHUB = ("GitHub actions", ["https://token.example.com"], "sub or ref",
          ["token.example.com:sub", "token.example.com:ref"])
SEVERAL = ("IBM Turbonomic SaaS*", ["https://a.example.com/1", "https://a.example.com/2"], "sub",
           ["a.example.com/1:sub", "a.example.com/2:sub"])
ROWS = [COGNITO, SENTINEL, GITHUB, SEVERAL]


def page(rows=ROWS, header: str = HEADER) -> str:
    def codes(values: list[str]) -> str:
        return "<p>or</p>".join(f'<p><code class="code">{value}</code></p>' for value in values)

    body = "".join(f'<tr><td tabindex="-1"><a href="#"><span>{name}</span></a></td><td tabindex="-1">{codes(urls)}</td>'
                   f'<td tabindex="-1">{claim}</td><td tabindex="-1">{codes(keys)}</td></tr>'
                   for name, urls, claim, keys in rows)
    return (f"<table><thead><tr><th>Characteristic</th></tr></thead></table>"
            f"<table><thead><tr>{header}</tr></thead>{body}</table>")


def test_each_issuer_has_the_keys_required_of_it():
    assert f.providers(page()) == [
        {"provider": "Amazon Cognito", "tenancyClaim": "aud",
         "required": {"cognito-identity.amazonaws.com": ["cognito-identity.amazonaws.com:aud"]}},
        {"provider": "Azure Sentinel", "tenancyClaim": "sts:RoleSessionName",
         "required": {"sts.windows.net/33e0": ["sts:RoleSessionName"]}},
        {"provider": "GitHub actions", "tenancyClaim": "sub or ref",
         "required": {"token.example.com": ["token.example.com:sub", "token.example.com:ref"]}},
        {"provider": "IBM Turbonomic SaaS", "tenancyClaim": "sub",
         "required": {"a.example.com/1": ["a.example.com/1:sub"], "a.example.com/2": ["a.example.com/2:sub"]}}]


@pytest.mark.parametrize("arguments, problem", [
    ({"header": HEADER.replace("Required", "Needed")}, "no one table"),
    ({"rows": []}, "gives no provider"),
    ({"rows": [COGNITO, COGNITO]}, "one URL twice"),
    ({"rows": [("Amazon Cognito", ["not a url"], "aud", COGNITO[3])]}, "not each one"),
    ({"rows": [("Amazon Cognito", COGNITO[1], "aud", ["other.example.com:aud"])]}, "not of its URLs"),
])
def test_a_reworded_page_is_refused(arguments, problem):
    with pytest.raises(ValueError, match=problem):
        f.build(page(**arguments))


def test_stale_compares_everything_but_the_date():
    built = f.build(page())
    assert not f.stale(dict(built, _source={"retrieved": "2000-01-01"}), page())
    assert f.stale(built, page(rows=ROWS[:2]))


def test_the_vendored_file_is_what_its_fetcher_writes():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    assert vendored["_source"]["fetcher"] == "tools/aws/fetch_iam_shared_oidc_providers.py"
    assert vendored["providers"][0]["required"] == {
        "cognito-identity.amazonaws.com": ["cognito-identity.amazonaws.com:aud"]}
