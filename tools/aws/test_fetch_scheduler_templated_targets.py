#!/usr/bin/env python3
"""Tests for fetch_scheduler_templated_targets.py, on a page in the layout of the EventBridge Scheduler User Guide."""
from __future__ import annotations

import json

import pytest

import fetch_scheduler_templated_targets as f
import vendored_sources

PAGE = '''# Using templated targets in EventBridge Scheduler

 The following is a complete list of all templated targets that EventBridge Scheduler supports.
+ **Amazon ECS** \u2013 [`RunTask`](https://docs.aws.amazon.com/AmazonECS/latest/APIReference/API_RunTask.html)
  + Parameters: [`EcsParameters`](https://docs.aws.amazon.com/scheduler/latest/APIReference/API_EcsParameters.html)
**Important**  
Some note.
+ **EventBridge Custom event bus (eventsv2)** \u2013 [PutEvents](https://docs.aws.amazon.com/eventbridgev2/latest/APIReference/API_PutEvents.html) or [PutRawEvents](https://docs.aws.amazon.com/eventbridgev2/latest/APIReference/API_PutRawEvents.html)
  + Parameters: [`EventBridgePutEventsV2Parameters`](https://docs.aws.amazon.com/scheduler/latest/APIReference/API_V2.html) or [`EventBridgePutRawEventsParameters`](https://docs.aws.amazon.com/scheduler/latest/APIReference/API_Raw.html)
+ **Lambda** \u2013 [`Invoke`](https://docs.aws.amazon.com/lambda/latest/dg/API_Invoke.html)

 Use the following examples to learn how to configure different templated targets.
'''

DEAD_LETTER_PAGE = '''# Configuring a dead-letter queue for EventBridge Scheduler

## Set up execution role permissions

 To let EventBridge Scheduler to deliver dead-letter events to Amazon SQS, your schedule execution role needs the
following permission policy. For more information, see the guide.

```json
{
    "Version":"2012-10-17",
    "Statement": [
        {
            "Action": [
                "sqs:SendMessage"
            ],
            "Effect": "Allow",
            "Resource": "*"
        }
    ]
}
```
'''


def pages(url):
    return DEAD_LETTER_PAGE if url == f.DEAD_LETTER_PAGE else PAGE


def test_the_targets_are_read_in_the_page_order():
    built = f.build(pages)
    assert built["targets"] == [
        {"service": "Amazon ECS", "operations": ["RunTask"],
         "references": ["https://docs.aws.amazon.com/AmazonECS/latest/APIReference/API_RunTask.html"],
         "parameters": ["EcsParameters"]},
        {"service": "EventBridge Custom event bus (eventsv2)", "operations": ["PutEvents", "PutRawEvents"],
         "references": ["https://docs.aws.amazon.com/eventbridgev2/latest/APIReference/API_PutEvents.html",
                        "https://docs.aws.amazon.com/eventbridgev2/latest/APIReference/API_PutRawEvents.html"],
         "parameters": ["EventBridgePutEventsV2Parameters", "EventBridgePutRawEventsParameters"]},
        {"service": "Lambda", "operations": ["Invoke"],
         "references": ["https://docs.aws.amazon.com/lambda/latest/dg/API_Invoke.html"], "parameters": []},
    ]
    assert built["_source"]["pages"] == [f.PAGE, f.DEAD_LETTER_PAGE]


def test_the_dead_letter_policy_is_read_with_the_sentence_introducing_it():
    assert f.build(pages)["deadLetter"] == {
        "quote": "To let EventBridge Scheduler to deliver dead-letter events to Amazon SQS, your schedule execution role "
                 "needs the following permission policy",
        "service": "Amazon SQS", "actions": ["sqs:SendMessage"]}


@pytest.mark.parametrize("changed, refusal", [
    (lambda page: page.replace("\u2013", "-"), "in a layout it did not use"),
    (lambda page: page.replace("`Invoke`](https://docs.aws.amazon.com/lambda/latest/dg/API_Invoke.html)", "`Invoke`"),
     "in a layout it did not use"),
    (lambda page: page.replace("PutEvents](https://docs.aws.amazon.com/eventbridgev2/latest/APIReference/"
                               "API_PutEvents.html) or", "PutEvents](https://docs.aws.amazon.com/x.html) and"),
     "in a layout it did not use"),
    (lambda page: "\n".join(line for line in page.splitlines() if not line.lstrip().startswith("+ ")),
     "lists no templated"),
])
def test_a_page_laid_out_otherwise_is_refused(changed, refusal):
    with pytest.raises(ValueError, match=refusal):
        f.targets(changed(PAGE))


@pytest.mark.parametrize("changed, refusal", [
    (lambda page: page.replace("  + Parameters: [`EcsParameters`]", "  + Parameters: `EcsParameters` ["),
     "parameters in a layout it did not use"),
    (lambda page: page.replace("  + Parameters: [`EcsParameters`]", "  + Parameters  [`EcsParameters`]"),
     "parameters in a layout it did not use"),
    (lambda page: page.replace("+ **Amazon ECS**", "  + Parameters: [`Orphan`](https://docs.aws.amazon.com/x.html)\n"
                                                    "+ **Amazon ECS**", 1),
     "parameters in a layout it did not use"),
    (lambda page: page.replace("  + Parameters: [`EcsParameters`](https://docs.aws.amazon.com/scheduler/latest/"
                               "APIReference/API_EcsParameters.html)\n",
                               "  + Parameters: [`EcsParameters`](https://docs.aws.amazon.com/x.html)\n"
                               "  + Parameters: [`Again`](https://docs.aws.amazon.com/y.html)\n"),
     "parameters in a layout it did not use"),
    (lambda page: page.replace(" or [`EventBridgePutRawEventsParameters`](https://docs.aws.amazon.com/scheduler/"
                               "latest/APIReference/API_Raw.html)", ""),
     "1 parameters for the 2 operations of EventBridge Custom event bus"),
])
def test_parameters_that_do_not_go_with_a_target_are_refused(changed, refusal):
    with pytest.raises(ValueError, match=refusal):
        f.targets(changed(PAGE))


@pytest.mark.parametrize("changed, refusal", [
    (lambda page: page.replace("deliver dead-letter events", "deliver events"), "no longer introduces"),
    (lambda page: page.replace("```json", "```text"), "gives no JSON policy"),
    (lambda page: page.replace('"Version":"2012-10-17",', '"Version":"2012-10-17"'), "gives a policy that is not JSON"),
    (lambda page: page.replace("sqs:SendMessage", "SendMessage"), "not an action"),
    (lambda page: page.replace('"Effect": "Allow"', '"Effect": "Deny"'), "allowing no action"),
])
def test_a_dead_letter_page_worded_otherwise_is_refused(changed, refusal):
    with pytest.raises(ValueError, match=refusal):
        f.dead_letter(changed(DEAD_LETTER_PAGE))


def test_the_vendored_file_is_stale_once_the_page_says_something_else():
    vendored = json.loads(json.dumps(f.build(pages)))
    assert not vendored_sources.stale(vendored, f.build(pages), f.FIELDS)
    assert vendored_sources.stale(vendored, f.build(lambda url: pages(url).replace("`RunTask`", "`StartTask`")),
                                  f.FIELDS)
    assert vendored_sources.stale(vendored, f.build(lambda url: pages(url).replace("sqs:SendMessage", "sqs:Send")),
                                  f.FIELDS)
