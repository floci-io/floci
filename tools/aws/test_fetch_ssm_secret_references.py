#!/usr/bin/env python3
"""Tests for fetch_ssm_secret_references.py, on pages in the Systems Manager and Amazon ECS guides' markup."""
from __future__ import annotations

import pytest

import fetch_ssm_secret_references as f

PAGE = ("<p>Reference a secret by using the AWS CLI, AWS Tools for Windows PowerShell, or the SDK. When you\n"
        "    reference a Secrets Manager secret, the name must begin with the following\n    reserved path: "
        "<code>/aws/reference/secretsmanager/</code>. By specifying this path, Systems Manager knows.</p>"
        '<ul><li><p>You can only retrieve Secrets Manager secrets by using the <a href="x">GetParameter</a> and '
        '<a href="y">GetParameters</a> API operations.</p></li></ul>'
        "<p>If you reference a Secrets Manager secret in a Parameter Store parameter, and\n    you don&#39;t have "
        "permission to access that secret, then the reference fails.</p>")
ECS = ('<ul><li><p><code class="code">ssm:GetParameters</code> \u2014 Required if you are referencing a Systems Manager '
       'Parameter Store parameter in a task definition.</p></li><li><p><code class="code">'
       "secretsmanager:GetSecretValue</code> \u2014 Required if you are referencing a\n    Secrets Manager secret either "
       "directly or if your Systems Manager Parameter Store parameter\n    is referencing a Secrets Manager secret in "
       "a task definition. Adds the permission.</p></li></ul>")


def pages(page: str = PAGE, ecs: str = ECS):
    return {f.PAGE: page, f.ECS: ecs}.__getitem__


def test_the_path_the_operations_the_refusal_and_the_permission_are_read_with_their_sentences():
    built = f.build(pages())
    assert built["path"] == {"path": "/aws/reference/secretsmanager/",
                             "sentence": "When you reference a Secrets Manager secret, the name must begin with the "
                                         "following reserved path: /aws/reference/secretsmanager/."}
    assert built["operations"]["operations"] == ["GetParameter", "GetParameters"]
    assert built["refusal"] == {"sentence": "If you reference a Secrets Manager secret in a Parameter Store "
                                            "parameter, and you don't have permission to access that secret, then "
                                            "the reference fails."}
    assert built["permission"]["action"] == "secretsmanager:GetSecretValue"
    assert built["permission"]["sentence"].startswith("secretsmanager:GetSecretValue \u2014 Required if")


@pytest.mark.parametrize("page, ecs, what", [
    (PAGE.replace("must begin with", "begins with"), ECS, "the name of a parameter"),
    (PAGE.replace("You can only retrieve", "You can retrieve"), ECS, "the operations reading a secret"),
    (PAGE + PAGE, ECS, "the name of a parameter"),
    (PAGE.replace("then the reference fails", "then it fails"), ECS, "that a reference"),
    (PAGE, ECS.replace("is referencing a Secrets Manager secret", "references a secret"), "the permission"),
])
def test_a_page_saying_it_otherwise_or_twice_is_refused(page, ecs, what):
    with pytest.raises(ValueError, match=what):
        f.build(pages(page, ecs))


def test_the_file_is_stale_when_a_page_says_something_else():
    vendored = f.build(pages())
    assert not f.stale(vendored, PAGE, ECS)
    assert f.stale(vendored, PAGE.replace("<a href=\"y\">GetParameters</a>", "GetParametersByPath"), ECS)
    assert f.stale(vendored, PAGE, ECS.replace("secretsmanager:GetSecretValue", "secretsmanager:DescribeSecret"))
