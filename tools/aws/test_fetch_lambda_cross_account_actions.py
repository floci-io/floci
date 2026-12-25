#!/usr/bin/env python3
"""Tests for fetch_lambda_cross_account_actions.py, on a page in the layout of the AWS Lambda Developer Guide."""
from __future__ import annotations

import json

import pytest

import fetch_lambda_cross_account_actions as f
import vendored_sources

PAGE = '''# Working with resource-based policies in Lambda

With resource-based permissions policies, you can grant other AWS accounts, users, organizations, and AWS services \
access to your Lambda Event Functions. A resource-based policy is a JSON document.

## Adding resource-based permissions to an Event Function
<a name="access-control-resource-based-add"></a>

+ **Full JSON policy** – Use the [PutResourcePolicy](https://docs.aws.amazon.com/lambda/latest/api/\
API_PutResourcePolicy.html) API action to add a complete JSON policy document.

## Example resource-based policies
<a name="access-control-resource-based-examples"></a>

```json
{
    "Version": "2012-10-17",
    "Statement": [
        {
            "Effect": "Allow",
            "Principal": "*",
            "Action": "lambda:InvokeFunction",
            "Resource": "arn:aws:lambda:us-east-2:111122223333:function:my-function"
        },
        {
            "Effect": "Deny",
            "Principal": "*",
            "Action": ["lambda:CreateAlias", "lambda:DeleteAlias"],
            "Resource": "arn:aws:lambda:us-east-2:111122223333:function:my-function"
        }
    ]
}
```

## Supported API actions
<a name="permissions-resource-api"></a>

The following Lambda API actions support resource-based policies:
+ [GetAlias](https://docs.aws.amazon.com/lambda/latest/api/API_GetAlias.html)
+ [Invoke](https://docs.aws.amazon.com/lambda/latest/api/API_Invoke.html)
+ [InvokeFunctionUrl](urls-auth.md) (permission only)
+ [CreateAlias](https://docs.aws.amazon.com/lambda/latest/api/API_CreateAlias.html)'''
SENTENCE = "The following Lambda API actions support resource-based policies"


def fetch(page: str = PAGE):
    return lambda url: page


def test_the_whole_list_is_read_an_action_of_no_operation_apart():
    built = f.build(fetch())
    assert built["grants"] == ("With resource-based permissions policies, you can grant other AWS accounts, users, "
                               "organizations, and AWS services access to your Lambda Event Functions.")
    assert built["quote"] == SENTENCE
    # PutResourcePolicy, which another section names, is none of them.
    assert built["operations"] == ["CreateAlias", "GetAlias", "Invoke"]
    assert built["permissions"] == ["InvokeFunctionUrl"]
    assert built["namespace"] == "lambda"
    assert built["_source"]["pages"] == [f.PAGE]


def test_the_list_ends_with_its_section():
    page = PAGE + "\n\n## See also\n+ [Security](security.md)\n"
    assert f.build(fetch(page))["operations"] == ["CreateAlias", "GetAlias", "Invoke"]


@pytest.mark.parametrize("changed, refusal", [
    (lambda page: page.replace("you can grant other AWS accounts", "you can grant"), "no longer says a resource-based"),
    (lambda page: page.replace("## Supported API actions", "## Actions"), "has no section"),
    (lambda page: page.replace(SENTENCE, "These actions support them"), "no longer says which actions"),
    (lambda page: page.replace("(permission only)", ""), "neither an operation"),
    (lambda page: page.replace("API_GetAlias.html", "API_ListAliases.html"), "neither an operation"),
    (lambda page: page.replace("+ [Invoke]", "+ `lambda:Invoke` [Invoke]"), "neither an operation"),
    (lambda page: page[:page.index("+ [GetAlias]")], "lists no operation"),
    (lambda page: page.replace("lambda:DeleteAlias", "s3:GetObject"), "not actions of one namespace"),
    (lambda page: page.replace("lambda:InvokeFunction", "*"), "not actions of one namespace"),
    (lambda page: page.replace('"Action"', '"NotAction"'), "not actions of one namespace"),
])
def test_a_page_worded_or_laid_out_otherwise_is_refused(changed, refusal):
    with pytest.raises(ValueError, match=refusal):
        f.build(fetch(changed(PAGE)))


@pytest.mark.parametrize("changed", [
    lambda page: page.replace("+ [Invoke](https://docs.aws.amazon.com/lambda/latest/api/API_Invoke.html)\n", ""),
    lambda page: page.replace("+ [InvokeFunctionUrl](urls-auth.md) (permission only)\n", ""),
    lambda page: page.replace("AWS accounts, users,", "AWS accounts,"),
    lambda page: page.replace('"lambda:', '"other:'),
])
def test_the_vendored_file_is_stale_once_the_page_says_something_else(changed) -> None:
    built = f.build(fetch())
    assert not vendored_sources.stale(built, f.build(fetch()), f.FIELDS)
    assert vendored_sources.stale(built, f.build(fetch(changed(PAGE))), f.FIELDS)


def test_verify_compares_the_vendored_file_with_a_stub_page(capsys):
    # The stub page lists three operations, the vendored file the guide's own.
    assert f.main(["--verify"], fetch=fetch(PAGE)) == 1
    assert "no longer matches" in capsys.readouterr().err


def test_the_vendored_file_holds_the_guides_list():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    assert vendored["grants"].startswith("With resource-based permissions policies, you can grant other AWS accounts")
    assert vendored["quote"] == SENTENCE
    assert vendored["namespace"] == "lambda"
    assert len(vendored["operations"]) == 28
    assert {"GetAlias", "GetPolicy", "ListVersionsByFunction", "GetFunctionConfiguration",
            "UpdateFunctionCode"} <= set(vendored["operations"])
    assert vendored["permissions"] == ["InvokeFunctionUrl"]
