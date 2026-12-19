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
  + Parameters: [`EventBridgePutEventsV2Parameters`](https://docs.aws.amazon.com/scheduler/latest/APIReference/API_X.html)
+ **Lambda** \u2013 [`Invoke`](https://docs.aws.amazon.com/lambda/latest/dg/API_Invoke.html)

 Use the following examples to learn how to configure different templated targets.
'''


def test_the_targets_are_read_in_the_page_order():
    built = f.build(lambda url: PAGE)
    assert built["targets"] == [
        {"service": "Amazon ECS", "operations": ["RunTask"],
         "references": ["https://docs.aws.amazon.com/AmazonECS/latest/APIReference/API_RunTask.html"]},
        {"service": "EventBridge Custom event bus (eventsv2)", "operations": ["PutEvents", "PutRawEvents"],
         "references": ["https://docs.aws.amazon.com/eventbridgev2/latest/APIReference/API_PutEvents.html",
                        "https://docs.aws.amazon.com/eventbridgev2/latest/APIReference/API_PutRawEvents.html"]},
        {"service": "Lambda", "operations": ["Invoke"],
         "references": ["https://docs.aws.amazon.com/lambda/latest/dg/API_Invoke.html"]},
    ]
    assert built["_source"]["pages"] == [f.PAGE]


@pytest.mark.parametrize("changed, refusal", [
    (lambda page: page.replace("\u2013", "-"), "in a layout it did not use"),
    (lambda page: page.replace("`Invoke`](https://docs.aws.amazon.com/lambda/latest/dg/API_Invoke.html)", "`Invoke`"),
     "in a layout it did not use"),
    (lambda page: page.replace("PutEvents](https://docs.aws.amazon.com/eventbridgev2/latest/APIReference/"
                               "API_PutEvents.html) or", "PutEvents](https://docs.aws.amazon.com/x.html) and"),
     "in a layout it did not use"),
    (lambda page: "\n".join(line for line in page.splitlines() if not line.startswith("+ **")), "lists no templated"),
])
def test_a_page_laid_out_otherwise_is_refused(changed, refusal):
    with pytest.raises(ValueError, match=refusal):
        f.targets(changed(PAGE))


def test_the_vendored_file_is_stale_once_the_page_says_something_else():
    vendored = json.loads(json.dumps(f.build(lambda url: PAGE)))
    assert not vendored_sources.stale(vendored, f.build(lambda url: PAGE), f.FIELDS)
    assert vendored_sources.stale(vendored, f.build(lambda url: PAGE.replace("`RunTask`", "`StartTask`")), f.FIELDS)
