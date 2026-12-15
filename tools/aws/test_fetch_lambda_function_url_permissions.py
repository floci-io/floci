#!/usr/bin/env python3
"""Tests for fetch_lambda_function_url_permissions.py, on a page in the AWS Lambda developer guide's markup."""
from __future__ import annotations

import json

import pytest

import fetch_lambda_function_url_permissions as f

IAM_PARAGRAPH = ('If you choose the <code class="code">AWS_IAM</code> auth type, users who need to invoke your Lambda\n'
                 '      function URL must have the <code class="code">lambda:InvokeFunctionUrl</code> and\n'
                 '        <code class="code">lambda:InvokeFunction</code> permissions. Depending on who makes the '
                 'invocation request, you might have to grant this permission using a <a href="./x.html">'
                 'resource-based policy</a>.')
NONE_PARAGRAPH = ('If you choose the <code class="code">NONE</code> auth type, Lambda doesn\'t use IAM to '
                  'authenticate requests to your function URL. However, your function must have a resource-based '
                  'policy that allows <code class="code">lambda:InvokeFunctionUrl</code> and '
                  '<code class="code">lambda:InvokeFunction</code> .')


def statements(auth_type: str, principal: str) -> list[dict]:
    return [{"Effect": "Allow", "Principal": principal, "Action": "lambda:InvokeFunctionUrl",
             "Resource": "arn:aws:lambda:us-east-1:123456789012:function:my-function",
             "Condition": {"StringEquals": {"lambda:FunctionUrlAuthType": auth_type}}},
            {"Effect": "Allow", "Principal": principal, "Action": "lambda:InvokeFunction",
             "Resource": "arn:aws:lambda:us-east-1:123456789012:function:my-function",
             "Condition": {"Bool": {"lambda:InvokedViaFunctionUrl": "true"}}}]


def example(policy: list[dict] | str) -> str:
    code = policy if isinstance(policy, str) else json.dumps({"Version": "2012-10-17", "Statement": policy}, indent=2)
    # The page sets a value the reader replaces apart, inside the code.
    code = code.replace("function:my-function", 'function:<code class="replaceable">my-function</code>')
    return ('<pre class="programlisting" data-example-id="abc"><div class="code-btn-container"><div class="btn-copy-'
            'code" title="Copy"><awsui-icon name="copy"></awsui-icon></div></div><!--DEBUG: json-->'
            f'<code class="json">{code}</code></pre>')


def section(section_id: str, auth_type: str, paragraphs: list[str], policy: list[dict] | str) -> str:
    return (f'<h2 id="{section_id}">Using the <code class="code">{auth_type}</code> auth type</h2>'
            + "".join(f"<p>{paragraph}</p>" for paragraph in paragraphs) + example(policy))


DASH = chr(0x2013)
ACTIONS = [f'<code class="code">lambda:InvokeFunctionUrl</code> {DASH} Invoke a Lambda Event Function using the '
           f'function URL.',
           f'<code class="code">lambda:CreateFunctionUrlConfig</code> {DASH} Create a function URL and set its '
           f'<code class="code">AuthType</code>.',
           f'<code class="code">lambda:UpdateFunctionUrlConfig</code> {DASH} Update a function URL configuration and '
           f'its <code class="code">AuthType</code>.',
           f'<code class="code">lambda:DeleteFunctionUrlConfig</code> {DASH} Delete a function URL.']
KEYS = [f'<code class="code">lambda:FunctionUrlAuthType</code> {DASH} Defines an enum value describing the auth type '
        f'that your function URL uses. The value can be either <code class="code">AWS_IAM</code> or '
        f'<code class="code">NONE</code>.',
        f'<code class="code">lambda:InvokedViaFunctionUrl</code> {DASH} Restricts the '
        f'<code class="code">lambda:InvokeFunction</code> action to calls made through the function URL.']


def items(entries: list[str]) -> str:
    return ('<div class="itemizedlist"><ul class="itemizedlist">'
            + "".join(f'<li class="listitem">\n        <p>{entry}</p>\n      </li>' for entry in entries)
            + "</ul></div>")


def governance(actions: list[str] = ACTIONS, keys: list[str] = KEYS) -> str:
    return ('<h2 id="urls-governance">Governance and access control</h2><p>Lambda supports the following actions:</p>'
            + items(actions) + '<h3 id="urls-condition-keys">Condition keys</h3><p>Lambda supports these keys:</p>'
            + items(keys))


def page(iam: str | None = None, none: str | None = None, governed: str | None = None) -> str:
    return ('<h2 class="awsdocs-topiclist-title">Topics</h2>'
            + (iam if iam is not None else section("urls-auth-iam", "AWS_IAM", [IAM_PARAGRAPH],
                                                   statements("AWS_IAM", {"AWS": "arn:aws:iam::444455556666:role/x"})))
            + (none if none is not None else section("urls-auth-none", "NONE", [NONE_PARAGRAPH],
                                                     statements("NONE", "*")))
            + (governed if governed is not None else governance()))


def test_each_auth_type_is_copied_with_its_paragraph_its_actions_and_its_example():
    built = f.build(page())
    assert built["authTypes"] == [
        {"authType": "AWS_IAM",
         "required": {"paragraph": "If you choose the AWS_IAM auth type, users who need to invoke your Lambda function "
                                   "URL must have the lambda:InvokeFunctionUrl and lambda:InvokeFunction permissions. "
                                   "Depending on who makes the invocation request, you might have to grant this "
                                   "permission using a resource-based policy.",
                      "actions": ["lambda:InvokeFunctionUrl", "lambda:InvokeFunction"]},
         "example": statements("AWS_IAM", {"AWS": "arn:aws:iam::444455556666:role/x"})},
        {"authType": "NONE",
         "required": {"paragraph": "If you choose the NONE auth type, Lambda doesn't use IAM to authenticate requests "
                                   "to your function URL. However, your function must have a resource-based policy "
                                   "that allows lambda:InvokeFunctionUrl and lambda:InvokeFunction.",
                      "actions": ["lambda:InvokeFunctionUrl", "lambda:InvokeFunction"]},
         "example": statements("NONE", "*")}]
    assert built["_source"]["page"] == f.PAGE


def test_a_key_describing_what_a_url_has_is_copied_with_the_operations_setting_the_member_its_words_name():
    assert f.build(page())["keys"] == [
        {"key": "lambda:FunctionUrlAuthType", "operations": ["CreateFunctionUrlConfig", "UpdateFunctionUrlConfig"],
         "member": "AuthType",
         "row": f"lambda:FunctionUrlAuthType {DASH} Defines an enum value describing the auth type that your function "
                f"URL uses. The value can be either AWS_IAM or NONE.",
         "says": [f"lambda:CreateFunctionUrlConfig {DASH} Create a function URL and set its AuthType.",
                  f"lambda:UpdateFunctionUrlConfig {DASH} Update a function URL configuration and its AuthType."]}]


@pytest.mark.parametrize(("changed", "message"), [
    (page(iam=""), "has no section 'urls-auth-iam'"),
    (page(none=section("urls-auth-none", "NONE", ["Lambda checks nothing."], statements("NONE", "*"))),
     "in 0 paragraphs, not one"),
    (page(none=section("urls-auth-none", "NONE", [NONE_PARAGRAPH, NONE_PARAGRAPH], statements("NONE", "*"))),
     "in 2 paragraphs, not one"),
    # A list the pattern reads only the start of is no match, rather than a shorter list of actions.
    (page(iam=section("urls-auth-iam", "AWS_IAM", [IAM_PARAGRAPH.replace(
        "</code> and\n", "</code>, <code class=\"code\">lambda:GetFunctionUrlConfig</code>, and\n")],
        statements("AWS_IAM", {"AWS": "arn:aws:iam::444455556666:role/x"}))), "in 0 paragraphs, not one"),
    (page(none=section("urls-auth-none", "NONE", [NONE_PARAGRAPH], "{not json")), "is no policy"),
    (page(none=section("urls-auth-none", "NONE", [NONE_PARAGRAPH], [{"Effect": "Allow", "Action": ["a", "b"]}])),
     "do not each name one lambda: action"),
    (page(none=f'<h2 id="urls-auth-none">Using the <code class="code">NONE</code> auth type</h2>'
               f'<p>{NONE_PARAGRAPH}</p>'), "gives no example policy"),
    (page(governed=""), "has no governance section"),
    # The key's words name a member no action sets any more.
    (page(governed=governance(actions=[ACTIONS[0], ACTIONS[3]])), "which no action it lists sets"),
    # No key describes what a URL has any more.
    (page(governed=governance(keys=KEYS[1:])), "describes no key of a URL that an action sets"),
])
def test_a_page_whose_layout_or_wording_changed_is_refused(changed, message):
    with pytest.raises(ValueError, match=message):
        f.build(changed)


def test_the_file_is_stale_when_the_page_says_something_else():
    vendored = f.build(page())
    assert not f.stale(vendored, page())
    assert f.stale(vendored, page(none=section("urls-auth-none", "NONE", [NONE_PARAGRAPH], statements("NONE", "x"))))
    assert f.stale(vendored, page(governed=governance(actions=ACTIONS[:2])))
    # The date it was read on alone is no change.
    vendored["_source"]["retrieved"] = "2000-01-01"
    assert not f.stale(vendored, page())


def test_verify_fails_on_a_stale_file_and_cannot_run_without_the_guide(tmp_path, monkeypatch, capsys):
    served = {f.PAGE: page()}
    output = tmp_path / "lambda-function-url-permissions.json"
    monkeypatch.setattr(f, "OUTPUT", output)
    monkeypatch.setattr(f, "REPO_ROOT", tmp_path)
    assert f.main([], fetch=served.__getitem__) == 0
    assert f.main(["--verify"], fetch=served.__getitem__) == 0
    served[f.PAGE] = page(none=section("urls-auth-none", "NONE", [NONE_PARAGRAPH], statements("NONE", "x")))
    assert f.main(["--verify"], fetch=served.__getitem__) == 1

    def unreachable(url: str) -> str:
        raise OSError("unreachable")
    assert f.main(["--verify"], fetch=unreachable) == 2
    assert "could not read the AWS Lambda developer guide" in capsys.readouterr().err
