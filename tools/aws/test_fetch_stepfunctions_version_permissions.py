#!/usr/bin/env python3
"""Tests for fetch_stepfunctions_version_permissions.py, on the Step Functions developer guide's page and the AWS
evaluation suite check in their own form."""
from __future__ import annotations

import pytest

import fetch_stepfunctions_version_permissions as f

API = "https://docs.aws.amazon.com/step-functions/latest/apireference/API_"

PUBLISH = (f"+ If you use the `publish` parameter of the [CreateStateMachine]({API}CreateStateMachine.html) and "
           f"[UpdateStateMachine]({API}UpdateStateMachine.html) API actions to publish a new state machine version, "
           f"you also need the `ALLOW` permission on the [PublishStateMachineVersion]"
           f"({API}PublishStateMachineVersion.html) API action.\n")
QUALIFIER = ("You can use a qualifier to further scope down the authorization permission needed by a version or an "
             "alias. A qualifier refers to a version number or an alias name. You use the qualifier to qualify a "
             "state machine. The following example is a state machine ARN that uses an alias named `PROD` as the "
             "qualifier.\n\n```json\narn:aws:states:{{region}}:{{account-id}}:stateMachine:{{myStateMachine}}:"
             "{{PROD}}\n```\n\n")
KEY = ("You scope down the permissions using the optional context key named `states:StateMachineQualifier` in an "
       "IAM policy's `Condition` statement. For example, the following IAM policy ...\n\n")
LISTED = ("The following list specifies the API actions on which you can scope down the permissions with the "
          "`StateMachineQualifier` context key.\n"
          f"+ [CreateStateMachineAlias]({API}CreateStateMachineAlias.html)\n"
          f"+ [DescribeStateMachine]({API}DescribeStateMachine.html)\n"
          f"+ [UpdateStateMachineAlias]({API}UpdateStateMachineAlias.html)\n")
CHECK = '''"""create-and-update-alias-qualifier-condition-needs-name-and-every-version."""
_ACTIONS = ["states:CreateStateMachineAlias", "states:UpdateStateMachineAlias"]


def run(ctx) -> None:
    """A states:StateMachineQualifier condition authorizing CreateStateMachineAlias/
    UpdateStateMachineAlias must list BOTH the alias name being written AND every version in its
    routingConfiguration: either missing is denied, and only granting both lets the call through."""
'''


def pages(page: str = PUBLISH + QUALIFIER + KEY + LISTED, check: str = CHECK):
    return {f.PAGE: page, f.CHECK: check}.__getitem__


def test_the_publish_parameter_needs_publishing_a_version_on_each_operation_it_names():
    built = f.build(pages())
    assert [entry["operation"] for entry in built["required"]] == ["CreateStateMachine", "UpdateStateMachine"]
    assert all(entry["permissions"] == [{"action": "states:PublishStateMachineVersion", "member": "publish"}]
               for entry in built["required"])
    assert built["required"][0]["paragraph"].startswith(
        "If you use the `publish` parameter of the CreateStateMachine and UpdateStateMachine API actions")


def test_the_qualifier_key_is_read_with_its_example_and_the_operations_listed_for_it():
    key = f.build(pages())["keys"][0]
    assert key["key"] == "states:StateMachineQualifier"
    assert key["qualifier"] == {"sentence": "A qualifier refers to a version number or an alias name.",
                                "example": "arn:aws:states:region:account-id:stateMachine:myStateMachine:PROD",
                                "exampleQualifier": "PROD"}
    assert key["operations"] == ["CreateStateMachineAlias", "DescribeStateMachine", "UpdateStateMachineAlias"]


def test_the_check_says_writing_an_alias_gives_its_name_and_every_version_of_the_member_it_names():
    written = f.build(pages())["keys"][0]["written"]
    assert written["operations"] == ["CreateStateMachineAlias", "UpdateStateMachineAlias"]
    assert written["versionsIn"] == "routingConfiguration"
    assert written["check"] == f.CHECK


@pytest.mark.parametrize("page", [
    # The publish sentence, the qualifier's meaning, its example or its list gone, or said twice.
    QUALIFIER + KEY + LISTED,
    PUBLISH + KEY + LISTED,
    PUBLISH + QUALIFIER.replace("named `PROD` as", "named `DEV` as") + KEY + LISTED,
    PUBLISH + QUALIFIER + KEY,
    PUBLISH + PUBLISH + QUALIFIER + KEY + LISTED,
    # A list item naming no API, or the list of another key.
    PUBLISH + QUALIFIER + KEY + LISTED + "+ Some other text\n",
    PUBLISH + QUALIFIER + KEY + LISTED.replace("`StateMachineQualifier`", "`Other`"),
])
def test_a_page_whose_wording_changed_fails(page):
    with pytest.raises(ValueError):
        f.build(pages(page))


@pytest.mark.parametrize("check", [
    # The sentence changed, the grant names other actions, or an operation the page does not list.
    CHECK.replace("must list BOTH", "must list"),
    CHECK.replace('"states:UpdateStateMachineAlias"', '"states:DeleteStateMachineAlias"'),
    CHECK.replace("_ACTIONS", "_GRANTED"),
])
def test_a_check_whose_layout_changed_fails(check):
    with pytest.raises(ValueError):
        f.build(pages(check=check))


def test_a_check_about_an_operation_the_page_does_not_list_fails():
    page = PUBLISH + QUALIFIER + KEY + LISTED.replace(f"+ [UpdateStateMachineAlias]({API}UpdateStateMachineAlias.html)\n",
                                                      "")
    with pytest.raises(ValueError, match="does not list"):
        f.build(pages(page))


def test_the_file_is_stale_only_when_the_pages_say_otherwise():
    vendored = f.build(pages())
    assert not f.stale(vendored, PUBLISH + QUALIFIER + KEY + LISTED, CHECK)
    assert f.stale(vendored, PUBLISH + QUALIFIER + KEY + LISTED.replace(
        f"+ [DescribeStateMachine]({API}DescribeStateMachine.html)\n", ""), CHECK)


def test_both_pages_are_fetched_in_the_order_stale_takes_them():
    assert f.fetch_all(pages()) == (PUBLISH + QUALIFIER + KEY + LISTED, CHECK)
