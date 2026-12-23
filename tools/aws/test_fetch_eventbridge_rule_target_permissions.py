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


def pages(**changed: str) -> dict[str, str]:
    return {f.TARGETS: TARGETS, f.RESOURCE_BASED: RESOURCE_BASED, **changed}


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
    assert build()["_source"]["pages"] == [f.TARGETS, f.RESOURCE_BASED]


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
    assert read == [f.TARGETS, f.RESOURCE_BASED]
    widened = RESOURCE_BASED.replace('"Action": "lambda:InvokeFunction"', '"Action": ["lambda:InvokeFunction", '
                                                                          '"lambda:InvokeAsync"]')
    assert f.stale(vendored, pages(**{f.RESOURCE_BASED: widened}).__getitem__)


def test_the_vendored_file_names_its_fetcher():
    assert build()["_source"]["fetcher"] == "tools/aws/fetch_eventbridge_rule_target_permissions.py"
