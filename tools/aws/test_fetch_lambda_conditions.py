#!/usr/bin/env python3
"""Tests for fetch_lambda_conditions.py, on a page in the Service Authorization Reference's markup."""
from __future__ import annotations

import pytest

import fetch_lambda_conditions as f


def row(key: str, description: str) -> str:
    return f'<tr><td><a id="{key}"></a>{key}</td><td>{description}</td><td>String</td></tr>'


REQUEST = row("lambda:Request/WebFunctionAuthType",
              "Filters access by the auth type specified in the request. Available during CreateWebFunction, "
              "CreateWebFunctionEndpoint, and UpdateWebFunctionEndpoint operations")
STORED = row("lambda:Resource/WebFunctionAuthType",
             "Filters access by the auth type configured on the web function endpoint resource. Available during "
             "InvokeWebFunctionEndpoint and GetWebFunctionEndpoint operations")
OTHER = row("lambda:FunctionUrlAuthType",
            "Filters access by authorization type specified in request. Available during CreateFunctionUrlConfig "
            "operations")


def page(rows: str = REQUEST + STORED + OTHER) -> str:
    return f"<table><tr><th>Condition keys</th><th>Description</th><th>Type</th></tr>{rows}</table>"


def test_a_key_on_what_the_request_specifies_is_read_with_the_member_its_words_name():
    keys = {entry["key"]: entry for entry in f.build(lambda url: page())["keys"]}
    request = keys["lambda:Request/WebFunctionAuthType"]
    assert request["member"] == "authType"
    assert request["operations"] == ["CreateWebFunction", "CreateWebFunctionEndpoint", "UpdateWebFunctionEndpoint"]
    assert "stored" not in request


def test_a_key_on_what_a_resource_is_configured_with_is_read_with_the_resource_and_the_member():
    stored = {entry["key"]: entry for entry in f.build(lambda url: page())["keys"]}[
        "lambda:Resource/WebFunctionAuthType"]
    assert stored["stored"] == "web function endpoint"
    assert stored["operations"] == ["InvokeWebFunctionEndpoint", "GetWebFunctionEndpoint"]
    assert stored["member"] == "authType"


def test_a_row_in_neither_form_is_not_read():
    assert "lambda:FunctionUrlAuthType" not in {entry["key"] for entry in f.build(lambda url: page())["keys"]}


@pytest.mark.parametrize("words, member", [("auth type", "authType"), ("type", "type"),
                                           ("web function auth type", "webFunctionAuthType")])
def test_words_name_a_member_joined_in_camel_case(words, member):
    assert f.camel_case(words) == member


def test_a_page_whose_layout_changed_is_refused():
    with pytest.raises(ValueError, match="no table"):
        f.build(lambda url: "<table><tr><th>Key</th></tr></table>")
    with pytest.raises(ValueError, match="gives no key"):
        f.build(lambda url: page(OTHER))
    with pytest.raises(ValueError, match="operations as"):
        f.build(lambda url: page(REQUEST.replace("CreateWebFunction,", "create web function,")))


def test_the_file_is_stale_when_the_page_says_something_else():
    vendored = f.build(lambda url: page())
    assert not f.stale(vendored, page())
    assert f.stale(vendored, page(REQUEST.replace("auth type specified", "auth mode specified") + STORED))
