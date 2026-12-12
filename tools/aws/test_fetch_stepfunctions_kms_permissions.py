"""Tests for fetch_stepfunctions_kms_permissions.py."""
import json

import pytest

import fetch_stepfunctions_kms_permissions as f


def table(resource: str, *rows: tuple[str, str]) -> str:
    body = "".join(f"<tr><td><code>{api}</code></td><td>{needed}</td></tr>" for api, needed in rows)
    return (f"<table><tr><th>APIs using {resource}'s AWS KMS key</th><th>Required by Caller</th></tr>{body}</table>")


OPTION = ("<p>Read the table. For your convenience, some API actions have an option (<code>METADATA_ONLY</code>) to "
          "return only metadata, removing the requirement for AWS KMS permissions.</p>")
CONTEXT = ("<p>Step Functions provides an encryption context in AWS KMS cryptographic operations, where the key is "
           "<code>aws:states:stateMachineArn</code> for State Machines or <code>aws:states:activityArn</code> for "
           "Activities, and the value is the resource Amazon Resource Name (ARN).</p>")
MACHINES = table("State Machine",
                 ("CreateStateMachine", "<code>kms:DescribeKey</code>, <code>kms:GenerateDataKey</code>"),
                 ("StartExecution", "--"), ("DescribeExecution", "<code>kms:Decrypt</code>"))
ACTIVITIES = table("Activity", ("CreateActivity", "kms:DescribeKey"), ("GetActivityTask", "kms:Decrypt"))
OTHER = "<table><tr><th>Dependency key</th><th>Required</th></tr><tr><td>CreateAlias</td><td>maybe</td></tr></table>"


def page(*parts: str) -> str:
    return f'<html><div id="main-col-body">{"".join(parts)}<div class="prev-next"></div></html>'


ROLE_START = ("<p>To successfully start an execution for Standard workflows and Asynchronous Express workflows with "
              "customer managed keys, your execution role requires <code>kms:Decrypt</code> and "
              "<code>kms:GenerateDataKey</code> permissions. ")
ROLE_SYNC = ("The execution role for Synchronous Express execution requires <code>kms:Decrypt</code>. When you create "
             "a role, these are included.</p>")
ROLE_ACTIVITY = ("<p>When customer managed key encryption is enabled on an Activity Task, the state machine execution "
                 "role will require kms:GenerateDataKey and kms:Decrypt permission for the activity key. The feature "
                 "adds them.</p>")
ROLE = ROLE_START + ROLE_SYNC + ROLE_ACTIVITY
PAGE = page(OPTION, OTHER, ROLE, MACHINES, ACTIVITIES, CONTEXT)


def test_both_tables_are_copied_whole_with_the_option_and_the_context():
    built = f.build(PAGE)
    assert [(found["resource"], found["operations"]) for found in built["tables"]] == [
        ("State Machine", {"CreateStateMachine": ["kms:DescribeKey", "kms:GenerateDataKey"], "StartExecution": [],
                           "DescribeExecution": ["kms:Decrypt"]}),
        ("Activity", {"CreateActivity": ["kms:DescribeKey"], "GetActivityTask": ["kms:Decrypt"]})]
    assert built["tables"][0]["heading"] == "APIs using State Machine's AWS KMS key"
    assert built["option"]["option"] == "METADATA_ONLY"
    assert built["option"]["sentence"].startswith("For your convenience, some API actions have an option")
    assert built["context"]["named"] == "encryption context"
    assert built["context"]["keys"] == {"State Machines": "aws:states:stateMachineArn",
                                        "Activities": "aws:states:activityArn"}
    assert built["context"]["arn"] == "resource"


def test_what_the_execution_role_needs_is_copied_with_the_kinds_each_sentence_names():
    role = f.build(PAGE)["executionRole"]
    assert [(needed["kinds"], needed["resource"], needed["actions"]) for needed in role] == [
        (["Standard", "Asynchronous Express"], "State Machine", ["kms:Decrypt", "kms:GenerateDataKey"]),
        (["Synchronous Express"], "State Machine", ["kms:Decrypt"]),
        (["Activity Task"], "Activity", ["kms:GenerateDataKey", "kms:Decrypt"])]
    assert role[1]["sentence"] == "The execution role for Synchronous Express execution requires kms:Decrypt."


@pytest.mark.parametrize("changed", [
    # No table of APIs, or none whose caller needs anything.
    page(OPTION, OTHER, ROLE, CONTEXT),
    page(OPTION, ROLE, table("Activity", ("CreateActivity", "--")), CONTEXT),
    # One table's head reworded, one table gone, and one given twice.
    PAGE.replace("APIs using Activity's AWS KMS key", "APIs using an activity's KMS key"),
    page(OPTION, ROLE, MACHINES, CONTEXT),
    page(OPTION, ROLE, MACHINES, ACTIVITIES, ACTIVITIES, CONTEXT),
    # Another column, another cell, and an API given twice.
    PAGE.replace("Required by Caller", "Required by Role"),
    PAGE.replace("<td>kms:DescribeKey</td>", "<td>kms:DescribeKey</td><td>optional</td>"),
    PAGE.replace("<td>kms:DescribeKey</td>", "<td>the key's description</td>"),
    PAGE.replace("<td>kms:DescribeKey</td>", "<td></td>"),
    PAGE.replace("GetActivityTask", "CreateActivity"),
    # The option and the context, reworded or said twice.
    PAGE.replace("removing the requirement", "lifting the requirement"),
    PAGE.replace(OPTION, OPTION + OPTION),
    PAGE.replace("and the value is the resource", "and the value holds the resource"),
    PAGE.replace("</code> for Activities", "</code>, for Activities"),
    # What the execution role needs, reworded, gone or said twice.
    PAGE.replace("your execution role requires", "your execution role should have"),
    PAGE.replace("<code>kms:Decrypt</code> and", "<code>kms:Decrypt</code>, optionally"),
    PAGE.replace("Synchronous Express execution requires", "a synchronous execution requires"),
    PAGE.replace(ROLE_ACTIVITY, ""),
    PAGE.replace(ROLE_ACTIVITY, ROLE_ACTIVITY + ROLE_ACTIVITY),
])
def test_a_page_in_another_form_fails_rather_than_dropping_a_check(changed):
    assert changed != PAGE
    with pytest.raises(ValueError):
        f.build(changed)


def test_the_file_is_stale_when_the_page_says_something_else_its_date_aside():
    vendored = json.loads(json.dumps(f.build(PAGE)))
    vendored["_source"]["retrieved"] = "2000-01-01"
    assert not f.stale(vendored, PAGE)
    assert f.stale(vendored, PAGE.replace("<td>--</td>", "<td>kms:Decrypt</td>"))


def test_a_page_that_cannot_be_read_is_not_the_files_fault(capsys):
    def unreachable(url):
        raise OSError("timed out")

    assert f.main(["--verify"], fetch=unreachable) == 2
    assert "could not read" in capsys.readouterr().err
