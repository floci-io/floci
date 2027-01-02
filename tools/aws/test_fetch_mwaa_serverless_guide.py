#!/usr/bin/env python3
"""Tests for fetch_mwaa_serverless_guide.py, on pages in the Amazon MWAA Serverless User Guide's markup."""
from __future__ import annotations

import json

import pytest

import fetch_mwaa_serverless_guide as f

EVENTS = f.GUIDE + "workflows-event-driven.html"
ROLES = f.GUIDE + "get-started-execution-role.html"
SESSION = ('<code class="code">userIdentity.arn</code> is the delivery role, with a session name that starts with\n'
           '<code class="code">AssumedByEventBridge</code>, for example\n<code class="code">arn:aws:sts::<code '
           'class="replaceable">111122223333</code>:assumed-role/<code class="replaceable">my-workflow-events-role'
           '</code>/AssumedByEventBridge.<code class="replaceable">a1b2c3d4</code></code>.')
POLICY = json.dumps({"Version": "2012-10-17", "Statement": [
    {"Effect": "Allow", "Action": "airflow-serverless:StartWorkflowRun", "Resource": "*"}]})


def page(*parts: str) -> str:
    return f'<div id="main-col-body">{"".join(parts)}</div><div class="prev-next"></div>'


def toc(*urls: str) -> str:
    return json.dumps({"contents": [{"title": url, "href": url.removeprefix(f.GUIDE)} for url in urls]})


def guide(session: str = SESSION) -> dict[str, str]:
    return {
        f.TOC_PAGE: toc(EVENTS, ROLES),
        EVENTS: page('<h2 id="workflows-event-driven-identify">Identify runs started by events</h2>',
                     '<div class="itemizedlist"><ul class="itemizedlist"><li class="listitem">',
                     f"<p>{session}</p>", "</li></ul></div>"),
        ROLES: page('<h2 id="role">Execution roles</h2>',
                    '<p>The role needs <code class="code">airflow-serverless:StartWorkflowRun</code> and the '
                    '<code class="code">aws:SourceArn</code> key.</p><p>Use the following policy.</p>',
                    f'<pre class="programlisting"><code class="json">{POLICY}</code></pre>'),
    }


def test_the_session_name_starts_with_the_literal_part_of_the_examples_session_name():
    built = f.build(guide().__getitem__)

    assert built["deliveryRoleSession"] == {
        "page": EVENTS, "section": "workflows-event-driven-identify", "title": "Identify runs started by events",
        "text": "userIdentity.arn is the delivery role, with a session name that starts with AssumedByEventBridge, "
                "for example arn:aws:sts:: 111122223333:assumed-role/ my-workflow-events-role /AssumedByEventBridge. "
                "a1b2c3d4.",
        "startsWith": "AssumedByEventBridge",
        "example": "arn:aws:sts::111122223333:assumed-role/my-workflow-events-role/AssumedByEventBridge.a1b2c3d4",
        "prefix": "AssumedByEventBridge."}
    assert built["_source"]["pages"] == [f.TOC_PAGE]


def test_every_paragraph_naming_an_action_or_key_and_every_policy_is_kept():
    built = f.build(guide().__getitem__)

    assert [statement["names"] for statement in built["statements"]] == [
        ["airflow-serverless:StartWorkflowRun", "aws:SourceArn"]]
    assert built["statements"][0]["section"] == "role"
    assert built["policies"] == [{"page": ROLES, "section": "role", "title": "Execution roles",
                                  "lead": "Use the following policy.", "document": json.loads(POLICY)}]


def test_a_guide_wording_the_session_otherwise_is_refused():
    with pytest.raises(ValueError, match="0 times"):
        f.build(guide(SESSION.replace("starts with", "begins with")).__getitem__)


def test_an_example_whose_literal_part_starts_otherwise_is_refused():
    with pytest.raises(ValueError, match="does not start with"):
        f.build(guide(SESSION.replace("/AssumedByEventBridge.", "/ByEventBridge.")).__getitem__)
