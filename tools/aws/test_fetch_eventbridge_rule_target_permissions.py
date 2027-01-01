#!/usr/bin/env python3
"""Tests for fetch_eventbridge_rule_target_permissions.py, on pages in the EventBridge user guide's markup."""
from __future__ import annotations

import pytest

import fetch_eventbridge_rule_target_permissions as f


def page(title: str, *parts: str) -> str:
    return (f'<h1 class="topictitle" id="x">{title}</h1><div id="main-col-body">{"".join(parts)}</div>'
            f'<div class="prev-next"><a href="./eb-next.html">Next</a></div>')


def listing(text: str) -> str:
    return (f'<pre class="programlisting"><div class="code-btn-container"><div class="btn-copy-code" title="Copy">'
            f'<awsui-icon name="copy"></awsui-icon></div></div><!--DEBUG: cli ()--><code class="nohighlight">{text}'
            f'</code></pre>')


TARGETS = page("Event bus targets",
               '<h2 id="eb-console-targets">Targets in the console</h2><p>Pick a target. Set its '
               '<code class="code">RoleARN</code> in the console.</p>'
               '<h2 id="targets-permissions">Permissions</h2><p>To make API calls on the resources that you own, '
               'EventBridge needs appropriate permissions.\n            Specify an IAM execution role <a href="./eb-'
               'create-rule-wizard.html">using the EventBridge\n console</a>, or by setting the <code class="code">'
               'RoleARN</code> parameter in <a href="https://docs.aws.amazon.com/x"><code class="code">PutTargets'
               '</code></a>.</p>' + listing('{"Action": ["sqs:SendMessage"], "Principal": {"Service": '
                                            '"events.amazonaws.com"}}')
               + '<h2 id="eb-batch">AWS Batch job queues as targets</h2><p>Give the role a '
                 '<code class="code">RoleARN</code>.</p>')
RESOURCE_BASED = page(
    "Using resource-based policies for Amazon EventBridge",
    '<p>For Lambda, EventBridge can use either an IAM execution role or a resource-based policy.</p>'
    '<h2 class="awsdocs-topiclist-title">Topics</h2>'
    '<h2 id="eb-lambda-permissions">AWS Lambda permissions</h2><p>Add the following permission.</p>'
    + listing('<span>{</span>\n  "Action": "lambda:InvokeFunction",\n  "Resource": "arn:aws:lambda:<code '
              'class="replaceable">region</code>:function:f",\n  "Principal": <span>{</span>\n    "Service": '
              '"events.amazonaws.com"\n  },\n  "Condition": <span>{</span> "ArnLike": <span>{</span> '
              '"AWS:SourceArn": "arn:aws:events:r:a:rule/n" } }\n}')
    + listing('aws lambda add-permission --action "lambda:InvokeFunction" --principal "events.amazonaws.com"')
    + '<h2 id="eb-cloudwatchlogs-permissions">CloudWatch Logs &amp; more</h2>'
    + listing('{"Version":"2012-10-17",\t\t \t \t "Statement": [{"Effect": "Allow", "Principal": {"Service": '
              '["events.amazonaws.com", "delivery.logs.amazonaws.com"]}, "Action": ["logs:CreateLogStream", '
              '"logs:PutLogEvents"]}, {"Effect": "Allow", "Principal": {"AWS": "arn:aws:iam::1:root"}, '
              '"Action": "logs:GetLogEvents"}]}')
    + listing('{\\"Sid\\":\\"PublishEventsToMyTopic\\",\\"Action\\":\\"sns:Publish\\"}')
    + '<h2 id="eb-pipes-identity-diff">EventBridge Pipes specifics</h2><p>Pipes has no resource-based policy.</p>')



def element(name: str, value: str) -> str:
    return f'<li class="listitem"><p><b>{name}</b>: {value}</p></li>'


def statement(*elements: str) -> str:
    return f'<div class="itemizedlist"><ul class="itemizedlist">{"".join(elements)}</ul></div>'


ROLES = page(
    "Roles for sending events",
    '<h2 id="eb-other">Before</h2><p>Nothing here.</p>'
    '<h2 id="eb-target-permissions">Permissions required for EventBridge to access targets using IAM roles</h2>'
    '<p>Permission requirements vary by target type:</p><div class="table-container"><table><thead><tr>'
    '<th>Target type</th><th>Permission requirement</th></tr></thead>'
    '<tr><td tabindex="-1"><p>CloudWatch Logs</p></td><td tabindex="-1"><p>Does not use roles.</p></td></tr>'
    '<tr><td tabindex="-1"><p>EventBridge event bus</p></td><td tabindex="-1"><p>Targets must have an IAM role that '
    'grants\n <code class="code">events:PutEvents</code> on the target event bus.</p></td></tr></table></div>'
    '<h3 id="eb-target-permissions-kinesis">Kinesis streams</h3><p>If the target is a Kinesis stream, the role must '
    'include a policy with the following statement:</p>'
    + statement(element("Effect", '<code class="code">Allow</code>'),
                element("Action", '<code class="code">kinesis:PutRecord</code>'),
                element("Resource", '<code class="code">*</code>'))
    + '<h3 id="eb-target-permissions-sys">Systems Manager run commands</h3><p>If you specify tags, the role must '
      'include the following statement:</p>'
    + statement(element("Effect", '<code class="code">Allow</code>'),
                element("Action", '<code class="code">ssm:SendCommand</code>'),
                '<li class="listitem"><p><b>Resources</b>:</p><div class="itemizedlist"><ul class="itemizedlist">'
                '<li class="listitem"><p><code class="code">arn:aws:ssm:<code class="replaceable">region</code>:'
                '*:document/<code class="replaceable">name</code></code></p></li></ul></div></li>',
                '<li class="listitem"><p><b>Condition</b>:</p><pre class="programlisting"><code class="json">'
                '"StringEquals": <span>{</span> "aws:ResourceTag/k": ["v"] }</code></pre></li>')
    + '<h3 id="eb-target-permissions-ec2">Amazon ECS tasks</h3><p>If the target is an Amazon ECS task, the role '
      'must include the following policy.</p>'
    + listing('{"Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Action": ["ecs:RunTask"], "Resource": '
              '["arn:aws:ecs:*:1:task-definition/t"], "Condition": {"ArnLike": {"ecs:cluster": '
              '"arn:aws:ecs:*:1:cluster/c"}}}, {"Effect": "Allow", "Action": "iam:PassRole", "Resource": ["*"]}]}')
    + '<p>The following policy relays events to Kinesis.</p>'
    + listing('{"Statement": [{"Effect": "Allow", "Action": ["kinesis:PutRecord"], "Resource": "*"}, '
              '{"Effect": "Allow", "Principal": {"Service": "events.amazonaws.com"}, "Action": "sqs:SendMessage"}]}')
    + '<h2 id="eb-customer-managed-policies">After</h2>'
    + statement(element("Effect", "Allow"), element("Action", "events:PutRule")))


def pages(**changed: str) -> dict[str, str]:
    return {f.TARGETS: TARGETS, f.RESOURCE_BASED: RESOURCE_BASED, f.ROLES: ROLES, **changed}


def build(**changed: str) -> dict:
    return f.build(pages(**changed).__getitem__)


def test_the_sentences_of_the_permissions_section_naming_role_arn_are_kept():
    assert build()["roles"] == [{"sentence": "Specify an IAM execution role using the EventBridge console, or by "
                                             "setting the RoleARN parameter in PutTargets."}]


def test_each_section_is_kept_with_the_statements_of_its_listings_that_have_a_service_principal():
    assert build()["resourcePolicies"] == [
        {"section": "eb-lambda-permissions", "title": "AWS Lambda permissions",
         "statements": [{"principals": ["events.amazonaws.com"], "actions": ["lambda:InvokeFunction"]}]},
        {"section": "eb-cloudwatchlogs-permissions", "title": "CloudWatch Logs & more",
         "statements": [{"principals": ["events.amazonaws.com", "delivery.logs.amazonaws.com"],
                         "actions": ["logs:CreateLogStream", "logs:PutLogEvents"]}]}]
    assert build()["_source"]["pages"] == [f.TARGETS, f.RESOURCE_BASED, f.ROLES]


def test_a_page_naming_no_role_arn_or_giving_no_statement_is_refused():
    with pytest.raises(ValueError, match="names no RoleARN in its Permissions section"):
        build(**{f.TARGETS: TARGETS.replace('id="targets-permissions"', 'id="targets-access"')})
    with pytest.raises(ValueError, match="gives no section a policy statement with a service principal"):
        build(**{f.RESOURCE_BASED: page("Resource-based", '<h2 id="eb-x">X</h2><p>No policy.</p>')})


def test_both_pages_are_read_and_a_page_now_saying_otherwise_is_stale():
    read = []

    def fetch(url: str) -> str:
        read.append(url)
        return pages()[url]

    vendored = build()
    assert not f.stale(vendored, fetch)
    assert read == [f.TARGETS, f.RESOURCE_BASED, f.ROLES, f.ROLES]
    widened = RESOURCE_BASED.replace('"Action": "lambda:InvokeFunction"', '"Action": ["lambda:InvokeFunction", '
                                                                          '"lambda:InvokeAsync"]')
    assert f.stale(vendored, pages(**{f.RESOURCE_BASED: widened}).__getitem__)


def test_each_row_of_the_table_of_target_types_is_kept_with_the_actions_its_requirement_names_in_code():
    assert build()["targetTypes"] == [
        {"targetType": "CloudWatch Logs", "requirement": "Does not use roles.", "actions": []},
        {"targetType": "EventBridge event bus", "requirement": "Targets must have an IAM role that grants "
                                                               "events:PutEvents on the target event bus.",
         "actions": ["events:PutEvents"]}]


def test_every_statement_of_the_section_is_kept_listed_or_in_a_listing_with_its_subsection_and_sentence():
    assert build()["roleStatements"] == [
        {"section": "eb-target-permissions-kinesis", "title": "Kinesis streams",
         "sentence": "If the target is a Kinesis stream, the role must include a policy with the following statement:",
         "actions": ["kinesis:PutRecord"], "resources": ["*"], "conditions": {}},
        {"section": "eb-target-permissions-sys", "title": "Systems Manager run commands",
         "sentence": "If you specify tags, the role must include the following statement:",
         "actions": ["ssm:SendCommand"], "resources": ["arn:aws:ssm:region:*:document/name"],
         "conditions": {"StringEquals": {"aws:ResourceTag/k": ["v"]}}},
        {"section": "eb-target-permissions-ec2", "title": "Amazon ECS tasks",
         "sentence": "If the target is an Amazon ECS task, the role must include the following policy.",
         "actions": ["ecs:RunTask"], "resources": ["arn:aws:ecs:*:1:task-definition/t"],
         "conditions": {"ArnLike": {"ecs:cluster": "arn:aws:ecs:*:1:cluster/c"}}},
        {"section": "eb-target-permissions-ec2", "title": "Amazon ECS tasks",
         "sentence": "If the target is an Amazon ECS task, the role must include the following policy.",
         "actions": ["iam:PassRole"], "resources": ["*"], "conditions": {}},
        {"section": "eb-target-permissions-ec2", "title": "Amazon ECS tasks",
         "sentence": "The following policy relays events to Kinesis.",
         "actions": ["kinesis:PutRecord"], "resources": ["*"], "conditions": {}}]


def test_a_roles_page_without_the_section_its_table_or_a_statement_is_refused():
    with pytest.raises(ValueError, match="has no section eb-target-permissions"):
        build(**{f.ROLES: ROLES.replace('id="eb-target-permissions"', 'id="eb-roles"')})
    with pytest.raises(ValueError, match="gives 0 tables of target types, not one"):
        build(**{f.ROLES: ROLES.replace("<table>", "<div>").replace("</table>", "</div>")})
    bare = page("Roles", '<h2 id="eb-target-permissions">Permissions</h2><table><tr><td>Logs</td><td>None.</td></tr>'
                         '</table><h3 id="eb-x">X</h3><p>Nothing to grant.</p>')
    with pytest.raises(ValueError, match="gives no statement for a role in its section"):
        build(**{f.ROLES: bare})
    with pytest.raises(ValueError, match="whose effect is 'Deny'"):
        build(**{f.ROLES: ROLES.replace('<code class="code">Allow</code>', '<code class="code">Deny</code>', 1)})


def test_the_vendored_file_names_its_fetcher():
    assert build()["_source"]["fetcher"] == "tools/aws/fetch_eventbridge_rule_target_permissions.py"
