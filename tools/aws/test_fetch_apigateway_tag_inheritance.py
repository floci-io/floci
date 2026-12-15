#!/usr/bin/env python3
"""Tests for fetch_apigateway_tag_inheritance.py, on pages in the API Gateway Developer Guide's markup."""
from __future__ import annotations

import json

import pytest

import fetch_apigateway_tag_inheritance as f

RULE = ('<p>Tags cannot be set directly on other resources. However, in the <a href="https://docs.aws.amazon.com/'
        'apigateway/latest/api/API_Operations.html">Amazon API Gateway V1 API</a>, child resources inherit the\n'
        '            tags that are set on parent resources. For example:</p>')
LISTED = ('<li class="listitem"><p>If a tag is set on a <code class="code">RestApi</code> resource, that tag is '
          'inherited by\n the following child resources of that <code class="code">RestApi</code> for <a href="x">'
          'Attribute-based access\n control</a>:</p><div class="itemizedlist"><ul class="itemizedlist">'
          '<li class="listitem"><p><code class="code">Method</code></p></li><li class="listitem"><p><code class="code">'
          'Stage</code></p></li></ul></div></li>')
INLINE = ('<li class="listitem"><p>If a tag is set on a <code class="code">DomainName</code>, that tag is inherited by '
          'any <code class="code">BasePathMapping</code>,\n <code class="code">ApiMapping</code>, and '
          '<code class="code">RoutingRule</code> resources under it.</p></li>')
SINGLE = ('<li class="listitem"><p>If a tag is set on a <code class="code">UsagePlan</code>, that tag is inherited by '
          'any <code class="code">UsagePlanKey</code> resources under it.</p></li>')
NOTE = '<div class="awsdocs-note"><div class="awsdocs-note-title">Note</div> Tag inheritance applies only.</div>'
PRECEDENCE = ('<p>If a stage receives a tag both ways, the tag that was set directly on the stage\n takes precedence. '
              'For example, suppose a stage inherits the following tags.</p>')


def page(*parts: str) -> str:
    return f'<div id="main-col-body">{"".join(parts)}</div><div class="prev-next"></div>'


def test_the_rule_its_parents_and_the_precedence_are_copied_as_they_stand():
    built = f.build(page(RULE, f'<ul class="itemizedlist">{LISTED}{INLINE}{SINGLE}</ul>', NOTE, PRECEDENCE))
    assert built["rule"] == f.RULE
    assert built["precedence"] == f.PRECEDENCE
    assert [(parent["type"], parent["children"]) for parent in built["parents"]] == [
        ("RestApi", ["Method", "Stage"]), ("DomainName", ["BasePathMapping", "ApiMapping", "RoutingRule"]),
        ("UsagePlan", ["UsagePlanKey"])]
    assert built["parents"][2]["sentence"] == ("If a tag is set on a UsagePlan, that tag is inherited by any "
                                               "UsagePlanKey resources under it.")


def test_a_reworded_page_is_refused():
    parents = f'<ul class="itemizedlist">{LISTED}{INLINE}</ul>'
    with pytest.raises(ValueError, match="no longer says 'Tags cannot be set directly"):
        f.build(page(RULE.replace("inherit the", "take the"), parents, PRECEDENCE))
    with pytest.raises(ValueError, match="no longer says 'If a stage receives"):
        f.build(page(RULE, parents, PRECEDENCE.replace("takes precedence", "wins")))
    with pytest.raises(ValueError, match="in no shape it used"):
        f.build(page(RULE, f'<ul class="itemizedlist">{INLINE.replace("resources under it", "under it")}</ul>',
                     PRECEDENCE))
    with pytest.raises(ValueError, match="lists no children"):
        f.build(page(RULE, f'<ul class="itemizedlist">{LISTED.split("<div")[0]}</li></ul>', PRECEDENCE))
    with pytest.raises(ValueError, match="names no parent"):
        f.build(page(RULE, PRECEDENCE))


def test_stale_compares_everything_but_the_date():
    sent = page(RULE, f'<ul class="itemizedlist">{LISTED}{INLINE}</ul>', PRECEDENCE)
    built = f.build(sent)
    assert not f.stale(dict(built, _source={"retrieved": "2000-01-01"}), sent)
    assert f.stale(built, page(RULE, f'<ul class="itemizedlist">{LISTED}{INLINE}{SINGLE}</ul>', PRECEDENCE))


def test_the_vendored_file_names_the_parents_the_page_does():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    assert [parent["type"] for parent in vendored["parents"]] == ["RestApi", "DomainName", "UsagePlan"]
    assert vendored["rule"] == f.RULE and vendored["precedence"] == f.PRECEDENCE
