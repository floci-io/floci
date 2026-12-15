#!/usr/bin/env python3
"""Tests for fetch_required_together_permissions.py, on pages in the AWS CodeArtifact user guide's markup."""
from __future__ import annotations

import pytest

import fetch_required_together_permissions as f

TOKENS, EXAMPLES = f.PAGES
BOTH = ('<p>Both the <code class="code">sts:GetServiceBearerToken</code> and the <code class="code">'
        'codeartifact:GetAuthorizationToken</code> permissions are required \n                to call the CodeArtifact '
        '<code class="code">GetAuthorizationToken</code> API.</p>')
THE = ('<p>The <code class="code">codeartifact:GetAuthorizationToken</code> and <code class="code">'
       'sts:GetServiceBearerToken</code> permissions are required to call the GetAuthorizationToken API.</p>')
POLICY = ('<pre class="programlisting"><div class="code-btn-container"><div class="btn-copy-code" title="Copy">'
          '</div></div><!--DEBUG: cli ()--><code class="json">{\n  "Version":"2012-10-17",\n  "Statement": [\n'
          '    {\n      "Action": [\n        "codeartifact:*"\n      ],\n      "Effect": "Allow",\n'
          '      "Resource": "*"\n    },\n    {\n      "Effect": "Allow",\n'
          '      "Action": "sts:GetServiceBearerToken",\n'
          '      "Resource": "*",\n      "Condition": {\n        "StringEquals": {\n'
          '          "sts:AWSServiceName": "codeartifact.amazonaws.com"\n        }\n      }\n    }\n  ]\n}'
          '</code></pre>')
CLI = ('<pre class="programlisting"><code class="bash">aws codeartifact get-authorization-token --domain my_domain'
       '</code></pre>')


def page(*parts: str) -> str:
    return "<html><body><h1>AWS CodeArtifact</h1>" + "".join(parts) + "</body></html>"


def served(tokens: str | None = None, examples: str | None = None):
    return {TOKENS: page(BOTH, CLI) if tokens is None else tokens,
            EXAMPLES: page(THE, POLICY) if examples is None else examples}.__getitem__


def test_each_sentence_is_copied_with_its_operation_and_actions_and_each_example_granting_one():
    built = f.build(served())
    assert built["_source"]["pages"] == [TOKENS, EXAMPLES]
    assert built["_source"]["fetcher"] == "tools/aws/fetch_required_together_permissions.py"
    assert built["requiredTogether"] == [
        {"page": TOKENS,
         "sentence": "Both the sts:GetServiceBearerToken and the codeartifact:GetAuthorizationToken permissions are "
                     "required to call the CodeArtifact GetAuthorizationToken API.",
         "operation": "GetAuthorizationToken",
         "actions": ["sts:GetServiceBearerToken", "codeartifact:GetAuthorizationToken"]},
        {"page": EXAMPLES,
         "sentence": "The codeartifact:GetAuthorizationToken and sts:GetServiceBearerToken permissions are required "
                     "to call the GetAuthorizationToken API.",
         "operation": "GetAuthorizationToken",
         "actions": ["codeartifact:GetAuthorizationToken", "sts:GetServiceBearerToken"]},
    ]
    # The statement granting codeartifact:* names no action of a sentence by its name.
    assert built["examples"] == [{"page": EXAMPLES, "action": "sts:GetServiceBearerToken",
                                  "condition": {"StringEquals": {"sts:AWSServiceName": "codeartifact.amazonaws.com"}}}]


def test_a_statement_denying_an_action_or_a_code_block_that_is_no_policy_is_no_example():
    denied = POLICY.replace('"Effect": "Allow",\n      "Action": "sts', '"Effect": "Deny",\n      "Action": "sts')
    built = f.build(served(examples=page(THE, denied, CLI, '<pre class="programlisting">{"Statement": 1}</pre>')))
    assert built["examples"] == []


@pytest.mark.parametrize("tokens, examples, message", [
    (page(CLI), page(CLI), "says two permissions are required"),
    (page(BOTH.replace("are required", "are needed")), page(), "says two permissions are required"),
    (page(BOTH.replace("codeartifact:GetAuthorizationToken", "sts:GetServiceBearerToken")), page(),
     "names one permission twice"),
])
def test_pages_whose_wording_changed_are_refused(tokens, examples, message):
    with pytest.raises(ValueError, match=message):
        f.build(served(tokens, examples))


def test_the_file_is_stale_when_a_page_says_something_else():
    vendored = f.build(served())
    assert not f.stale(vendored, served())
    assert f.stale(vendored, served(tokens=page(BOTH.replace("sts:GetServiceBearerToken", "sts:GetBearerToken"))))
    assert f.stale(vendored, served(examples=page(THE, POLICY.replace("codeartifact.amazonaws.com",
                                                                      "codeartifact.amazonaws.com.cn"))))
    # The date it was read on alone is no change.
    vendored["_source"]["retrieved"] = "2000-01-01"
    assert not f.stale(vendored, served())
