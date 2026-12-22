"""Tests for fetch_stepfunctions_task_permissions.py."""
import json

import pytest

import fetch_stepfunctions_task_permissions as f

API_DOCS = "https://docs.aws.amazon.com/emr/latest/APIReference/"


def row(api: str, operation: str, label: str, differences: str) -> str:
    return (f'<tr><td><em>{api}</em></td><td><a href="{API_DOCS}API_{operation}.html">{label}</a></td>'
            f"<td>{differences}</td></tr>")


def integration_page(service: str, name: str, *rows: str) -> str:
    return (f'<p>"Resource": "arn:aws:states:::{service}:startJobRun"</p>'
            f"<table><tr><th>{name} Service Integration API</th><th>Corresponding {name} API</th>"
            f"<th>Differences</th></tr>{''.join(rows)}</table>")


FLEET = ("The request is the same. At runtime the InstanceFleetId is determined automatically by the service "
         "integration by calling ListInstanceFleets and parsing the result.")
EMR = integration_page("elasticmapreduce", "Amazon EMR",
                       row("createCluster", "RunJobFlow", "runJobFlow", "createCluster uses the same request syntax."),
                       row("modifyInstanceFleetByName", "ModifyInstanceFleet", "modifyInstanceFleet", FLEET))
SERVERLESS = integration_page("emr-serverless", "EMR Serverless",
                              row("startJobRun", "StartJobRun", "startJobRun", "No differences."))

POLICY = """{
  "Version": "2012-10-17",
  "Statement": [
    {"Effect": "Allow", "Action": ["states:InvokeHTTPEndpoint"],
     "Resource": ["arn:aws:states:us-east-2:123456789012:stateMachine:{{myStateMachine}}"],
     "Condition": {"StringEquals": {"states:HTTPMethod": "GET"},
                   "StringLike": {"states:HTTPEndpoint": "https://api.stripe.com/*"}}},
    {"Effect": "Allow", "Action": ["events:RetrieveConnectionCredentials"],
     "Resource": ["arn:aws:events:us-east-2:123456789012:connection/oauth_connection/aeabd89e"]},
    {"Effect": "Allow", "Action": ["secretsmanager:GetSecretValue", "secretsmanager:DescribeSecret"],
     "Resource": ["arn:aws:secretsmanager:*:*:secret:events!connection/*"]}
  ]
}"""
SCOPE = ("You can scope `states:InvokeHTTPEndpoint` permissions to a specific state machine by specifying a state "
         "machine ARN in the policy statement's `Resource` field, but further scoping the permissions using an "
         "`aws:ResourceTag/${TagKey}` condition key is not supported at this time.")
# A field's heading ends in a Markdown line break, two spaces.
REQUIRED = "**(Required)**  "
HTTP = f"""# Call HTTPS APIs

```
"Resource": "arn:aws:states:::http:invoke"
```

## HTTP Task fields

`ApiEndpoint` {REQUIRED}
The URL of the API.

```
"ApiEndpoint":"https://api.stripe.com/v1/customers"
```

`Method` {REQUIRED}
The HTTP method.

```
"Method": "GET"
```

## IAM permissions to run an HTTP Task

Your state machine execution role must have the following permissions for an HTTP Task to call an HTTPS API:
+ `states:InvokeHTTPEndpoint`
+ `events:RetrieveConnectionCredentials`
+ `secretsmanager:GetSecretValue`
+ `secretsmanager:DescribeSecret`

The following IAM policy example grants them.

```json
{POLICY}
```

{SCOPE}

## Next
"""

TRUST = """The `sts:ExternalId` field further controls who can assume the role.

```json
{
  "Version": "2012-10-17",
  "Statement": [{"Effect": "Allow", "Principal": {"AWS": "arn:aws:iam::111122223333:role/ExecutionRole"},
                 "Action": "sts:AssumeRole",
                 "Condition": {"StringEquals": {
                   "sts:ExternalId": "arn:aws:states:us-east-2:111122223333:stateMachine:testCrossAccount"}}}]
}
```
"""
PAGES = {f.INTEGRATION_PAGES[0]: EMR, f.INTEGRATION_PAGES[1]: SERVERLESS, f.HTTP_PAGE: HTTP,
         f.ROLE_PAGES[0]: TRUST, f.ROLE_PAGES[1]: "Set the role up.\n\n" + TRUST}


def with_page(url: str, page: str) -> dict:
    return f.build({**PAGES, url: page}.__getitem__)


def test_each_integration_api_is_copied_with_its_operations_and_the_call_it_makes_first():
    integrations = f.build(PAGES.__getitem__)["integrations"]
    assert [(each["service"], each["apis"]) for each in integrations] == [
        ("elasticmapreduce", [
            {"api": "createCluster", "operations": ["RunJobFlow"]},
            {"api": "modifyInstanceFleetByName", "operations": ["ModifyInstanceFleet"],
             "calledFirst": {"operation": "ListInstanceFleets", "member": "InstanceFleetId",
                             "sentence": FLEET.split(". ", 1)[1]}}]),
        ("emr-serverless", [{"api": "startJobRun", "operations": ["StartJobRun"]}])]


def test_the_http_task_is_copied_with_its_permissions_policy_scope_and_field_examples():
    task = f.build(PAGES.__getitem__)["httpTask"]
    assert task["resource"] == "http:invoke"
    assert task["permissions"] == ["states:InvokeHTTPEndpoint", "events:RetrieveConnectionCredentials",
                                   "secretsmanager:GetSecretValue", "secretsmanager:DescribeSecret"]
    assert task["policy"][0] == {
        "actions": ["states:InvokeHTTPEndpoint"],
        "resources": ["arn:aws:states:us-east-2:123456789012:stateMachine:myStateMachine"],
        "conditions": {"StringEquals": {"states:HTTPMethod": "GET"},
                       "StringLike": {"states:HTTPEndpoint": "https://api.stripe.com/*"}}}
    assert [statement["actions"] for statement in task["policy"][1:]] == [
        ["events:RetrieveConnectionCredentials"], ["secretsmanager:GetSecretValue", "secretsmanager:DescribeSecret"]]
    assert task["scopes"] == [{"action": "states:InvokeHTTPEndpoint", "resource": "state machine", "sentence": SCOPE}]
    assert task["fields"] == {"ApiEndpoint": ["https://api.stripe.com/v1/customers"], "Method": ["GET"]}


def test_each_trust_policy_is_copied_with_its_sentence():
    roles = f.build(PAGES.__getitem__)["assumedRoles"]
    assert [role["page"] for role in roles] == list(f.ROLE_PAGES)
    assert roles[0]["statement"] == {
        "actions": ["sts:AssumeRole"], "principal": {"AWS": "arn:aws:iam::111122223333:role/ExecutionRole"},
        "conditions": {"StringEquals": {
            "sts:ExternalId": "arn:aws:states:us-east-2:111122223333:stateMachine:testCrossAccount"}}}
    assert roles[0]["sentence"] == f.ROLE_SENTENCE


@pytest.mark.parametrize("url,changed", [
    # An integration page naming no service, or two; its table gone, given twice or headed otherwise.
    (f.INTEGRATION_PAGES[0], EMR.replace("arn:aws:states:::elasticmapreduce:", "")),
    (f.INTEGRATION_PAGES[0], EMR + '<p>"arn:aws:states:::ecs:runTask"</p>'),
    (f.INTEGRATION_PAGES[0], EMR.split("<table>")[0]),
    (f.INTEGRATION_PAGES[0], EMR + EMR),
    (f.INTEGRATION_PAGES[0], EMR.replace("<th>Differences</th>", "<th>Notes</th>")),
    # A row without its link, with a label the link does not give, or with a call worded otherwise or said twice.
    (f.INTEGRATION_PAGES[0], EMR.replace(f'<a href="{API_DOCS}API_RunJobFlow.html">runJobFlow</a>', "runJobFlow")),
    (f.INTEGRATION_PAGES[0], EMR.replace(">runJobFlow</a></td>", ">runJobFlow</a> and more</td>")),
    (f.INTEGRATION_PAGES[0], EMR.replace("by calling ListInstanceFleets and parsing", "by calling ListInstanceFleets")),
    (f.INTEGRATION_PAGES[0], EMR.replace(FLEET, FLEET + " " + FLEET.split(". ", 1)[1])),
    # The HTTP Task's lead, list, policy, fields or resource changed.
    (f.HTTP_PAGE, HTTP.replace("must have the following permissions", "needs these permissions")),
    (f.HTTP_PAGE, HTTP.replace("+ `events:RetrieveConnectionCredentials`", "+ events:RetrieveConnectionCredentials")),
    (f.HTTP_PAGE, HTTP.replace("```json", "```")),
    (f.HTTP_PAGE, HTTP.replace(f"```json\n{POLICY}\n```", f"```json\n{POLICY}\n```\n\n```json\n{POLICY}\n```")),
    (f.HTTP_PAGE, HTTP.replace('"Effect": "Allow", "Action": ["events', '"Effect": "Deny", "Action": ["events')),
    (f.HTTP_PAGE, HTTP.replace('"ApiEndpoint":"', '"Endpoint":"').replace('"Method": "GET"', '"Verb": "GET"')),
    (f.HTTP_PAGE, HTTP.replace("http:invoke", "http:call")),
    # A trust policy's sentence gone or said twice, or its policy naming no principal.
    (f.ROLE_PAGES[0], TRUST.replace("further controls", "controls")),
    (f.ROLE_PAGES[0], TRUST + TRUST),
    (f.ROLE_PAGES[0], TRUST.replace('"Principal": {"AWS": "arn:aws:iam::111122223333:role/ExecutionRole"},', "")),
])
def test_a_page_in_another_form_fails_rather_than_dropping_a_check(url, changed):
    assert changed != PAGES[url]
    with pytest.raises(ValueError):
        with_page(url, changed)


def test_the_file_is_stale_when_a_page_says_something_else_its_date_aside():
    vendored = json.loads(json.dumps(f.build(PAGES.__getitem__)))
    vendored["_source"]["retrieved"] = "2000-01-01"
    assert not f.stale(vendored, PAGES)
    assert f.stale(vendored, {**PAGES, f.HTTP_PAGE: HTTP.replace('"Method": "GET"', '"Method": "POST"')})


def test_a_page_that_cannot_be_read_is_not_the_files_fault(capsys):
    def unreachable(url):
        raise OSError("timed out")

    assert f.main(["--verify"], fetch=unreachable) == 2
    assert "could not read" in capsys.readouterr().err
