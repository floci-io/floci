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
OPTIMIZED = f"""# Integrating optimized services

**AWS SDK integrations in Step Functions**

| Integrated service | Request Response | Run a Job - *.sync* | Wait for Callback - *.waitForTaskToken* | 
| --- | --- | --- | --- | 
| [Over 400 services](supported-services-awssdk.md#list) | Standard & Express | Not supported | Standard | 

{f.OPTIMIZED_MARK}


{f.OPTIMIZED_HEAD} 
| --- | --- | --- | --- | 
| [Amazon ECS/Fargate](connect-ecs.md) | Standard & Express | Standard | Standard | 
| [AWS Lambda](connect-lambda.md) | Standard & Express | Not supported | Standard | 
| [Amazon EMR](connect-emr.md) | Standard & Express | Standard | Not supported | 
| [Amazon EMR on EKS](connect-emr-eks.md) | Standard & Express | Standard | Not supported | 

Next.
"""
SYNC_GUIDE = """# How Step Functions generates IAM policies

## Additional permissions for tasks using .sync

Polling requires permission for `Describe` or `Get` API actions. For example, for Amazon ECS the state machine must \
have allow permission for `ecs:DescribeTasks`.

Alternatively, you might use events sent from AWS services to Amazon EventBridge. Events are routed to Step Functions \
by EventBridge with a managed rule, so the role requires permissions for `events:PutTargets`, `events:PutRule`, and \
`events:DescribeRule`. If these permissions are missing from the role, there may be a delay.

## Permissions for cancelling workflows

Cancelling a task requires permission to `Cancel`, `Stop`, `Terminate`, or `Delete` API actions, such as \
`batch:TerminateJob` or `eks:DeleteCluster`.
"""


def policy(*actions: str, resource: str = "*") -> str:
    return ("```json\n" + json.dumps({"Version": "2012-10-17", "Statement": [
        {"Effect": "Allow", "Action": list(actions), "Resource": resource}]}) + "\n```\n")


ECS_SYNC = f"""# Run Amazon ECS tasks

"Resource": "arn:aws:states:::ecs:runTask.sync",

## IAM policies for calling Amazon ECS/AWS Fargate

*Static resources*

#### [ Run a Job (.sync) ]

{policy("ecs:RunTask", "ecs:StopTask", "ecs:DescribeTasks")}
#### [ Request Response and Callback (.waitForTaskToken) ]

{policy("ecs:RunTask")}
## Next
"""
EMR_SYNC = f"""# Amazon EMR

"Resource": "arn:aws:states:::elasticmapreduce:addStep.sync",

## IAM policies for calling Amazon EMR

### `addStep`

*Static resources*

{policy("elasticmapreduce:AddJobFlowSteps", "elasticmapreduce:DescribeStep", "elasticmapreduce:CancelSteps")}
```json


```

### `cancelStep`

{policy("elasticmapreduce:CancelSteps")}"""
POINTER = ("To learn about configuring IAM permissions when using Step Functions with other AWS services, see "
           "[How Step Functions generates IAM policies for integrated services](service-integration-iam-templates.md).")
EMR_EKS_SYNC = f"""# Create and manage Amazon EMR clusters on EKS

"Resource": "arn:aws:states:::emr-containers:startJobRun.sync",

{POINTER}
"""
MAP = """# IAM policies for using Distributed Map states

## Example of IAM policy for running a Distributed Map state

```json
{"Version": "2012-10-17", "Statement": [
  {"Effect": "Allow", "Action": ["states:StartExecution"],
   "Resource": ["arn:aws:states:{{us-east-1}}:{{123456789012}}:stateMachine:{{myStateMachineName}}"]}]}
```

## Examples of IAM policies for reading data from Amazon S3 datasets

```
"Action": [ "s3:GetObject" ],
```

## Example of IAM policy for writing data to an Amazon S3 bucket

```json
{"Version": "2012-10-17", "Statement": [
  {"Effect": "Allow", "Action": ["s3:PutObject"], "Resource": ["arn:aws:s3:::bucket/csvJobs/*"]}]}
```

### IAM permissions for AWS KMS key encrypted Amazon S3 bucket

```json
{"Version": "2012-10-17", "Statement": {"Effect": "Allow", "Action": ["kms:Decrypt"],
 "Resource": ["arn:aws:kms:us-east-1:123456789012:key/111aa2bb"]}}
```
"""
# Two pages of the guide as its table of contents lists them, naming the resources a state calls.
TOC = json.dumps({"contents": [{"title": "Amazon SQS", "href": "connect-sqs.html"},
                               {"title": "ItemReader", "href": "input-output-itemreader.html"},
                               {"title": "AWS Lambda", "href": "connect-lambda.html"}]})
DIRECT = ('Alternatively, you can invoke a Lambda function by specifying a function ARN directly in the "Resource" '
          'field.')
LAMBDA_PAGE = f"""<div id="main-col-body"><h2 id="connect-lambda-direct">Directly specified function resource</h2>
<p>Use <code>arn:aws:states:::lambda:invoke</code>.</p>
<p>{DIRECT} When you invoke a Lambda function in this way, you can't specify a task token.</p>
<awsdocs-copyright></awsdocs-copyright></div>"""
SQS_PAGE = """<div id="main-col-body"><h2 id="connect-sqs-api">Optimized Amazon SQS APIs</h2>
<p>Even if the native service API is in camelCase, for example the API action <code>startSyncExecution</code>.</p>
<pre class="programlisting">{"Resource": "arn:aws:states:::sqs:sendMessage.waitForTaskToken"}</pre>
<pre class="programlisting">{"Resource": "arn:aws:states:::sqs:sendMessage", \
"Other": "arn:aws:states:::aws-sdk:sqs:sendMessage"}</pre>
<awsdocs-copyright></awsdocs-copyright></div>"""
READER_PAGE = """<div id="main-col-body"><h2 id="itemreader">ItemReader</h2>
<p>Use the <code>arn:aws:states:::s3:listObjectsV2</code> resource to list a bucket, and
<code>arn:aws:states:::s3:getObject</code> to read an object.</p>
<pre class="programlisting">{"Resource": "arn:${AWS::Partition}:states:::s3:getObject"}</pre>
<awsdocs-copyright></awsdocs-copyright></div>"""
PAGES = {f.INTEGRATION_PAGES[0]: EMR, f.INTEGRATION_PAGES[1]: SERVERLESS, f.HTTP_PAGE: HTTP,
         f.ROLE_PAGES[0]: TRUST, f.ROLE_PAGES[1]: "Set the role up.\n\n" + TRUST, f.OPTIMIZED_PAGE: OPTIMIZED,
         f.SYNC_PAGE: SYNC_GUIDE, f.GUIDE + "connect-ecs.md": ECS_SYNC, f.GUIDE + "connect-emr.md": EMR_SYNC,
         f.GUIDE + "connect-emr-eks.md": EMR_EKS_SYNC, f.MAP_PAGE: MAP, f.TOC: TOC,
         f.GUIDE + "connect-sqs.html": SQS_PAGE, f.GUIDE + "input-output-itemreader.html": READER_PAGE,
         f.GUIDE + "connect-lambda.html": LAMBDA_PAGE}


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


def test_each_sync_integration_is_copied_with_every_policy_by_its_heading_and_tab():
    tasks = f.build(PAGES.__getitem__)["syncTasks"]
    assert [(each["page"], each["service"], each["sync"]) for each in tasks["integrations"]] == [
        (f.GUIDE + "connect-ecs.md", "ecs", ["runTask"]),
        (f.GUIDE + "connect-emr.md", "elasticmapreduce", ["addStep"]),
        (f.GUIDE + "connect-emr-eks.md", "emr-containers", ["startJobRun"])]
    ecs, emr, emr_eks = tasks["integrations"]
    assert [(each["heading"], each.get("tab"), each.get("pattern"), each["statements"][0]["actions"])
            for each in ecs["policies"]] == [
        (None, "Run a Job (.sync)", "sync", ["ecs:RunTask", "ecs:StopTask", "ecs:DescribeTasks"]),
        (None, "Request Response and Callback (.waitForTaskToken)", "other", ["ecs:RunTask"])]
    # A heading in code names its API; an empty block is no policy.
    assert [(each["heading"], each.get("api"), "pattern" in each) for each in emr["policies"]] == [
        ("`addStep`", "addStep", False), ("`cancelStep`", "cancelStep", False)]
    # A page with no IAM section gives no policy, and where it says its permissions are instead.
    assert (emr_eks["policies"], emr_eks["permissionsAt"]) == ([], POINTER)


def test_the_guides_sentences_on_a_sync_tasks_permissions_are_copied_with_what_they_name():
    tasks = f.build(PAGES.__getitem__)["syncTasks"]
    assert tasks["polling"]["named"] == ["Describe", "Get"]
    assert tasks["events"]["named"] == ["events:PutTargets", "events:PutRule", "events:DescribeRule"]
    assert tasks["cancelling"]["named"] == ["Cancel", "Stop", "Terminate", "Delete"]
    assert tasks["polling"]["sentence"] == "Polling requires permission for `Describe` or `Get` API actions."


@pytest.mark.parametrize("heading,api", [
    ("`StartQueryExecution`", "StartQueryExecution"), ("IAM policy example for StartJobRun", "StartJobRun"),
    ("Full access IAM policy example to use CreateModelCustomizationJob.sync", "CreateModelCustomizationJob"),
    ("IAM policy example to access a custom model using CreateModelCustomizationJob.sync",
     "CreateModelCustomizationJob"),
    ("Full access IAM policy example to use InvokeModel", None), ("IAM policy examples for Amazon Bedrock", None)])
def test_a_heading_names_the_api_its_policies_are_for(heading, api):
    assert f.heading_api(heading) == api


def test_each_distributed_map_policy_is_copied_with_its_headings():
    policies = f.build(PAGES.__getitem__)["distributedMap"]
    assert [(each["section"], each.get("heading"), each["statements"]) for each in policies] == [
        ("Example of IAM policy for running a Distributed Map state", None,
         [{"actions": ["states:StartExecution"],
           "resources": ["arn:aws:states:us-east-1:123456789012:stateMachine:myStateMachineName"]}]),
        ("Example of IAM policy for writing data to an Amazon S3 bucket", None,
         [{"actions": ["s3:PutObject"], "resources": ["arn:aws:s3:::bucket/csvJobs/*"]}]),
        # A Statement of one statement, not a list of them.
        ("Example of IAM policy for writing data to an Amazon S3 bucket",
         "IAM permissions for AWS KMS key encrypted Amazon S3 bucket",
         [{"actions": ["kms:Decrypt"], "resources": ["arn:aws:kms:us-east-1:123456789012:key/111aa2bb"]}])]


def test_the_whole_guide_is_read_as_the_corpus_gives_it():
    corpus = f.build(PAGES.__getitem__)["corpus"]
    assert [(block["page"], block["text"]) for block in corpus["blocks"]] == [
        (f.GUIDE + "connect-sqs.html", '{"Resource": "arn:aws:states:::sqs:sendMessage.waitForTaskToken"}'),
        (f.GUIDE + "connect-sqs.html",
         '{"Resource": "arn:aws:states:::sqs:sendMessage", "Other": "arn:aws:states:::aws-sdk:sqs:sendMessage"}'),
        (f.GUIDE + "input-output-itemreader.html", '{"Resource": "arn:${AWS::Partition}:states:::s3:getObject"}')]


def test_each_resource_a_state_calls_is_copied_with_its_suffixes_and_pages_an_sdk_integrations_aside():
    assert f.build(PAGES.__getitem__)["resources"] == [
        {"resource": "lambda:invoke", "service": "lambda", "api": "invoke", "suffixes": [],
         "pages": [f.GUIDE + "connect-lambda.html"]},
        {"resource": "s3:getObject", "service": "s3", "api": "getObject", "suffixes": [],
         "pages": [f.GUIDE + "input-output-itemreader.html"]},
        {"resource": "s3:listObjectsV2", "service": "s3", "api": "listObjectsV2", "suffixes": [],
         "pages": [f.GUIDE + "input-output-itemreader.html"]},
        {"resource": "sqs:sendMessage", "service": "sqs", "api": "sendMessage", "suffixes": [".waitForTaskToken"],
         "pages": [f.GUIDE + "connect-sqs.html"]}]


def test_each_thing_a_state_calls_by_its_arn_named_directly_is_copied_with_the_resource_naming_its_api():
    assert f.build(PAGES.__getitem__)["directResources"] == [
        {"resource": "lambda:invoke", "type": "function", "page": f.GUIDE + "connect-lambda.html", "sentence": DIRECT}]


@pytest.mark.parametrize("page", [
    # The sentence reworded, or on a page naming no resource of its API.
    LAMBDA_PAGE.replace("Alternatively, you can invoke", "You can also invoke"),
    LAMBDA_PAGE.replace("lambda:invoke", "lambda:call"),
])
def test_a_direct_resource_reworded_or_unpaired_fails_rather_than_dropping_a_check(page):
    with pytest.raises(ValueError):
        with_page(f.GUIDE + "connect-lambda.html", page)


def test_a_guide_naming_no_resource_fails_rather_than_dropping_a_check():
    with pytest.raises(ValueError):
        f.build({**PAGES, f.TOC: json.dumps({"contents": [{"title": "Other", "href": "other.html"}]}),
                 f.GUIDE + "other.html": "<p>Nothing here.</p>"}.__getitem__)


def test_every_page_the_table_names_is_read():
    read = []

    def fetch(url):
        read.append(url)
        return PAGES[url]

    assert set(f.fetch_all(fetch)) == set(PAGES)
    assert read.count(f.OPTIMIZED_PAGE) == 1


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
    # The table of optimized integrations gone, headed otherwise, or with a row in another form.
    (f.OPTIMIZED_PAGE, OPTIMIZED.replace(f.OPTIMIZED_MARK, "**Optimized integrations**")),
    (f.OPTIMIZED_PAGE, OPTIMIZED.replace("Run a Job - *.sync*", "Run a Job")),
    (f.OPTIMIZED_PAGE, OPTIMIZED.replace("| Standard | Standard |", "| Standard only | Standard |")),
    (f.OPTIMIZED_PAGE, OPTIMIZED.replace("[Amazon EMR](connect-emr.md)", "Amazon EMR")),
    # A sentence on a .sync task's permissions reworded or said twice.
    (f.SYNC_PAGE, SYNC_GUIDE.replace("Polling requires permission for", "Polling needs")),
    (f.SYNC_PAGE, SYNC_GUIDE.replace("so the role requires permissions for", "so the role needs")),
    (f.SYNC_PAGE, SYNC_GUIDE + "\n" + SYNC_GUIDE.split("## Permissions for cancelling workflows")[1]),
    # A tab of a pattern the script does not read, a policy not ended or not JSON, or no task state resource.
    (f.GUIDE + "connect-ecs.md", ECS_SYNC.replace("[ Run a Job (.sync) ]", "[ Run a Job ]")),
    (f.GUIDE + "connect-emr.md", EMR_SYNC + "```json\n{"),
    (f.GUIDE + "connect-ecs.md", ECS_SYNC.replace('"Effect": "Allow"', '"Effect": "Deny"', 1)),
    (f.GUIDE + "connect-ecs.md", ECS_SYNC.replace('"Resource": "arn:aws:states:::ecs:runTask.sync",', "")),
    # An IAM section giving no policy the script reads, or a page with none not saying where its permissions are.
    (f.GUIDE + "connect-ecs.md", ECS_SYNC.replace("```json", "```text")),
    (f.GUIDE + "connect-emr-eks.md", EMR_EKS_SYNC.replace("](service-integration-iam-templates.md)", "](other.md)")),
    (f.GUIDE + "connect-emr-eks.md", EMR_EKS_SYNC + POINTER + "\n"),
    # A Distributed Map page giving no policy.
    (f.MAP_PAGE, MAP.replace("```json", "```")),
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
