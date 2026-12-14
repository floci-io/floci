#!/usr/bin/env python3
"""Tests for fetch_bedrock_guardrail_conditions.py, on pages in the markup of the Service Authorization Reference, the
Bedrock API reference and the Bedrock user guide."""
from __future__ import annotations

import pytest

import fetch_bedrock_guardrail_conditions as f

ROW = "Filters access by the GuardrailIdentifier containing the GuardrailArn or the GuardrailArn:NumericVersion"
VERSION = 'The version number for the guardrail. The value can also be <code class="code">DRAFT</code>.'
ARN = ('arn:aws:bedrock:<code class="replaceable">us-east-1</code>:<code class="replaceable">123456789012</code>'
       ':guardrail/<code class="replaceable">guardrail-id</code>')


def row(key: str, description: str) -> str:
    return f'<tr><td><a id="{key}"></a>{key}</td><td>{description}</td><td>ARN</td></tr>'


GUARDRAIL_ARN = "arn:${Partition}:bedrock:${Region}:${Account}:guardrail/${GuardrailId}"
TYPES = (row("guardrail", GUARDRAIL_ARN)
         + row("guardrail-profile", "arn:${Partition}:bedrock:${Region}:${Account}:guardrail-profile/${ResourceId}"))


def keys_page(description: str = ROW, types: str = TYPES) -> str:
    return (f"<table><tr><th>Resource types</th><th>ARN</th></tr>{types}</table>"
            f"<table><tr><th>Condition keys</th><th>Description</th><th>Type</th></tr>"
            f"{row('bedrock:GuardrailIdentifier', description)}"
            f"{row('bedrock:ServiceTier', 'Filters access by the specified ServiceTier')}</table>")


def parameter(name: str, said: str) -> str:
    return (f'<dt id="bedrock-runtime_InvokeModel-request-{name}"><span class="term"><b>'
            f'<a href="#API_runtime_InvokeModel_RequestSyntax">{name}</a></b></span></dt>\n'
            f"<dd>\n<p>{said}</p>\n<p>Pattern: <code>(|([1-9][0-9]{{0,7}})|(DRAFT))</code></p>\n</dd>")


def api_page(version: str = VERSION) -> str:
    return (parameter("guardrailIdentifier", "The unique identifier of the guardrail that you want to use.")
            + parameter("guardrailVersion", version)
            + parameter("trace", "Specifies whether to enable or disable the Bedrock trace."))


def example(number: int, version: str, value: str) -> str:
    return (f'<dt><b><span class="term">Example {number}: Enforce the use of a specific guardrail and its {version} '
            f'version</span></b></dt>\n<dd><p>Use the following policy.</p>\n<dl><dt><b><span class="term"></span>'
            f'</b></dt><dd><pre>"Condition": <span>{{</span>\n  "StringEquals": <span>{{</span>\n'
            f'    "bedrock:GuardrailIdentifier": "{value}"\n}}}}</pre></dd></dl></dd>')


def guide(numeric: str = ARN + ":1", draft: str = ARN) -> str:
    items = "".join(f'<li class="listitem">\n<p><a href="https://docs.aws.amazon.com/{api}.html">{api}</a></p>\n</li>'
                    for api in ("Converse", "ConverseStream", "InvokeModel", "InvokeModelWithResponseStream"))
    return (f"<p>You can apply this enforcement for the following inference APIs:</p>"
            f'<div class="itemizedlist">\n<ul class="itemizedlist">{items}</ul></div>'
            f"{example(1, 'numeric', numeric)}{example(2, 'DRAFT', draft)}"
            f'<dt><b><span class="term">Example 3: Enforce the use of a specific guardrail and any of its numeric '
            f'versions</span></b></dt><dd>"bedrock:GuardrailIdentifier": "{ARN}:*"</dd>')


def pages(keys: str | None = None, api: str | None = None, user_guide: str | None = None):
    return {f.PAGE: keys or keys_page(), f.API_PAGE: api or api_page(), f.GUIDE: user_guide or guide()}.__getitem__


def test_the_key_is_the_identifier_followed_by_the_numeric_version_or_alone_for_draft():
    entry, = f.build(pages())["keys"]
    assert entry["key"] == "bedrock:GuardrailIdentifier"
    assert (entry["member"], entry["separator"], entry["version"]) == ("guardrailIdentifier", ":", "guardrailVersion")
    assert entry["unversioned"] == ["DRAFT"]
    assert entry["operations"] == ["Converse", "ConverseStream", "InvokeModel", "InvokeModelWithResponseStream"]
    assert entry["row"] == ROW
    assert entry["versionSentence"] == "The version number for the guardrail. The value can also be DRAFT."
    assert [example["value"] for example in entry["examples"]] == [
        "arn:aws:bedrock:us-east-1:123456789012:guardrail/guardrail-id:1",
        "arn:aws:bedrock:us-east-1:123456789012:guardrail/guardrail-id"]
    # The one type whose ARN the DRAFT example's value is, the guardrail profile's not.
    assert (entry["type"], entry["arn"]) == ("guardrail", GUARDRAIL_ARN)


def test_a_draft_example_naming_no_one_type_of_one_variable_is_refused():
    with pytest.raises(ValueError, match="gives 0 resource types"):
        f.build(pages(keys=keys_page(types=row("guardrail", GUARDRAIL_ARN.replace("guardrail/", "guardrails/")))))
    with pytest.raises(ValueError, match="gives 2 resource types"):
        f.build(pages(keys=keys_page(types=TYPES + row("any", "arn:${Partition}:bedrock:${Region}:${Account}:"
                                                              "${Kind}/${Id}"))))
    with pytest.raises(ValueError, match="not one ending in one variable"):
        f.build(pages(keys=keys_page(types=row("guardrail", "arn:${Partition}:bedrock:${Region}:${Account}:"
                                                            "${Kind}/${GuardrailId}"))))


def test_a_page_saying_it_in_other_words_is_refused():
    with pytest.raises(ValueError, match="not one"):
        f.build(pages(keys=keys_page(ROW.replace("NumericVersion", "Version"))))
    with pytest.raises(ValueError, match="version number"):
        f.build(pages(api=api_page(VERSION.replace("version number", "version"))))
    with pytest.raises(ValueError, match="inference APIs"):
        f.build(pages(user_guide=guide().replace("following inference APIs", "following APIs")))


def test_an_example_whose_value_is_not_the_drafts_followed_by_the_version_is_refused():
    with pytest.raises(ValueError, match="DRAFT version"):
        f.build(pages(user_guide=guide(numeric=ARN + "/1")))
    with pytest.raises(ValueError, match="DRAFT version"):
        f.build(pages(user_guide=guide(draft=ARN + ":DRAFT")))


def test_the_file_is_stale_when_a_page_says_something_else():
    vendored = f.build(pages())
    assert not f.stale(vendored, keys_page(), api_page(), guide())
    assert f.stale(vendored, keys_page(), api_page(), guide().replace("ConverseStream</a>", "ConverseStreams</a>"))
    assert f.stale(vendored, keys_page(types=TYPES.replace("GuardrailId", "Id")), api_page(), guide())
