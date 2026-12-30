"""Tests for fetch_wafv2_association_permissions.py."""
from __future__ import annotations

import pytest

import fetch_wafv2_association_permissions as f

STATEMENT = '{"Sid": "A", "Effect": "Allow", "Action": %s, "Resource": %s}'
WEB_ACL = STATEMENT % ('["wafv2:AssociateWebACL"]', '["arn:aws:wafv2:{{region}}:{{account-id}}:regional/webacl/*/*"]')
WAF = f"""## Policy actions

#### Permissions for `AssociateWebACL`
<a name="x"></a>

**Note**  
This is no type.

**Amazon Cognito user pool**  
Requires permission.

```json
{WEB_ACL},
{STATEMENT % ('"cognito-idp:AssociateWebACL"', '"arn:aws:cognito-idp:*:{{account-id}}:userpool/*"')}
```

**AWS AppSync GraphQL API**  
 **Old Permission Setting**

```JSON
{STATEMENT % ('["appsync:SetWebACL"]', '"*"')}
```

 **New Permission Setting**

```
{STATEMENT % ('["appsync:AssociateWebACL"]', '"*"')}
```

## Policy resources

**Something else**
"""  # noqa: W291
HOSTING = ("The following IAM permissions are required for associating a web ACL to an Amplify app.\n"
           "+ amplify:AssociateWebACL\n+ wafv2:PutPermissionPolicy\n")


def pages(waf: str = WAF, hosting: str = HOSTING) -> dict[str, str]:
    return {f.WAF_PAGE: waf, f.HOSTING_PAGE: hosting}


def test_every_setting_of_every_type_is_copied():
    built = f.build(pages().__getitem__)
    assert built["operations"] == {"AssociateWebACL": [
        {"type": "Amazon Cognito user pool", "settings": [{"statements": [
            {"actions": ["wafv2:AssociateWebACL"],
             "resources": ["arn:aws:wafv2:{{region}}:{{account-id}}:regional/webacl/*/*"]},
            {"actions": ["cognito-idp:AssociateWebACL"],
             "resources": ["arn:aws:cognito-idp:*:{{account-id}}:userpool/*"]}]}]},
        {"type": "AWS AppSync GraphQL API", "settings": [
            {"setting": "Old Permission Setting",
             "statements": [{"actions": ["appsync:SetWebACL"], "resources": ["*"]}]},
            {"setting": "New Permission Setting",
             "statements": [{"actions": ["appsync:AssociateWebACL"], "resources": ["*"]}]}]}]}
    assert built["association"] == {"page": f.HOSTING_PAGE,
                                    "actions": ["amplify:AssociateWebACL", "wafv2:PutPermissionPolicy"]}


@pytest.mark.parametrize("waf, hosting, message", [
    (WAF.replace("#### Permissions for", "#### What"), HOSTING, "no section"),
    (WAF.replace("## Policy resources", "**Another type**\n\n## Policy resources"), HOSTING, "without statements"),
    (WAF.replace("**Amazon Cognito user pool**", ""), HOSTING, "statements of no type"),
    (WAF.replace(" **New Permission Setting**", ""), HOSTING, "two blocks"),
    (WAF.replace('"Effect": "Allow"', '"Effect": "Deny"'), HOSTING, "does not read"),
    (WAF, HOSTING.replace("required for", "needed for"), "0 times"),
    (WAF, HOSTING.replace("amplify:AssociateWebACL", "this"), "other than actions")])
def test_a_page_of_another_layout_is_refused(waf, hosting, message):
    with pytest.raises(ValueError, match=message):
        f.build(pages(waf, hosting).__getitem__)


def test_a_changed_statement_makes_the_file_stale():
    built = f.build(pages().__getitem__)
    assert f.fetch_all(pages().__getitem__) == pages()
    assert not f.stale(built, pages())
    assert f.stale(built, pages(WAF.replace("appsync:SetWebACL", "appsync:Other")))
