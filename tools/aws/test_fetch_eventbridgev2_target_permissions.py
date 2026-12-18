#!/usr/bin/env python3
"""Tests for fetch_eventbridgev2_target_permissions.py, on pages in the EventBridge user guide's markup."""
from __future__ import annotations

import pytest

import fetch_eventbridgev2_target_permissions as f

SQS = f.GUIDE + "eb-custom-bus-target-sqs.html"
LAMBDA = f.GUIDE + "eb-custom-bus-target-lambda.html"


def page(title: str, *parts: str) -> str:
    return (f'<h1 class="topictitle" id="x">{title}</h1><div id="main-col-body">{"".join(parts)}</div>'
            f'<div class="prev-next"><a href="./eb-custom-bus-next.html">Next</a></div>')


TARGETS = page("Targets for a Custom Event Bus subscriber",
               '<p>Give the delivery role the action the target needs, for example <code class="code">sqs:SendMessage'
               '</code>.</p><ul><li><a href="./eb-custom-bus-target-sqs.html">Amazon SQS queue</a></li>'
               '<li><a href="./eb-custom-bus-target-sqs.html">Amazon SQS queue target</a></li>'
               '<li><a href="./eb-custom-bus-target-lambda.html">Lambda function target</a></li></ul>')
SQS_PAGE = page("Amazon SQS queue target",
                '<h2 id="eb-custom-bus-target-sqs-role">Delivery role</h2><p>The role needs <code class="code">'
                'sqs:SendMessage</code> on the queue. If the queue is encrypted with a customer managed key, the role '
                'also needs <code class="code">kms:GenerateDataKey</code> and <code class="code">kms:Decrypt</code> '
                'on that key.</p><pre class="programlisting"><code>{"Action": "sqs:SendMessage"}</code></pre>'
                '<h2 id="eb-custom-bus-target-sqs-batching">Batching and payload</h2><p>EventBridge calls '
                '<code class="code">SendMessageBatch</code>, so one target call carries up to 10 events. '
                '<code class="code">Transformer</code> decides the body of each message.</p>')
LAMBDA_PAGE = page("Lambda function target",
                   '<p>The role needs <code class="code">lambda:InvokeFunction</code> on the function, including its '
                   'alias or version if you name one.</p><p>One <code class="code">Invoke</code> carries the whole '
                   'batch as a JSON array.</p>')
SUBSCRIBERS = page("Subscribing to events",
                   '<p>Your caller needs <code class="code">iam:PassRole</code> on the role to create the subscriber.'
                   '</p><ul><li><p>The action the target requires, for example <code class="code">sqs:SendMessage'
                   '</code> on a queue.</p></li><li><p><code class="code">sqs:SendMessage</code> on the dead-letter '
                   'queue in <code class="code">OnFailureConfiguration.Arn</code>. Without it, a failed delivery has '
                   'nowhere to record itself.</p></li></ul>')


def pages(**changed: str) -> dict[str, str]:
    return {f.TARGETS: TARGETS, SQS: SQS_PAGE, LAMBDA: LAMBDA_PAGE, f.SUBSCRIBERS: SUBSCRIBERS, **changed}


def build(**changed: str) -> dict:
    return f.build(pages(**changed).__getitem__)


def test_each_linked_target_page_is_kept_with_what_the_role_needs_and_the_call_a_delivery_makes():
    built = build()
    assert built["targets"] == [
        {"page": SQS, "title": "Amazon SQS queue target",
         "grants": [{"sentence": "The role needs sqs:SendMessage on the queue.", "actions": ["sqs:SendMessage"]},
                    {"sentence": "If the queue is encrypted with a customer managed key, the role also needs "
                                 "kms:GenerateDataKey and kms:Decrypt on that key.",
                     "actions": ["kms:GenerateDataKey", "kms:Decrypt"]}],
         "calls": [{"sentence": "EventBridge calls SendMessageBatch, so one target call carries up to 10 events.",
                    "operation": "SendMessageBatch"}]},
        {"page": LAMBDA, "title": "Lambda function target",
         "grants": [{"sentence": "The role needs lambda:InvokeFunction on the function, including its alias or version "
                                 "if you name one.", "actions": ["lambda:InvokeFunction"]}],
         "calls": [{"sentence": "One Invoke carries the whole batch as a JSON array.", "operation": "Invoke"}]}]
    assert built["_source"]["pages"] == [f.TARGETS, SQS, LAMBDA, f.SUBSCRIBERS]


def test_the_sentence_naming_an_action_on_the_dead_letter_queue_is_kept():
    assert build()["deadLetter"] == [
        {"sentence": "sqs:SendMessage on the dead-letter queue in OnFailureConfiguration.Arn.",
         "actions": ["sqs:SendMessage"]}]


def test_a_page_linking_no_target_or_naming_no_dead_letter_action_is_refused():
    with pytest.raises(ValueError, match="links no target's page"):
        build(**{f.TARGETS: page("Targets", "<p>No links.</p>")})
    with pytest.raises(ValueError, match="names no action on the dead-letter queue"):
        build(**{f.SUBSCRIBERS: page("Subscribing", "<p>Nothing on the dead-letter queue.</p>")})
    with pytest.raises(ValueError, match="has no title"):
        build(**{SQS: '<div id="main-col-body"><p>The role needs x.</p></div>'})


def test_every_page_is_read_and_a_page_now_saying_otherwise_is_stale():
    read = []

    def fetch(url: str) -> str:
        read.append(url)
        return pages()[url]

    assert f.read_all(fetch) == pages()
    assert read == [f.TARGETS, SQS, LAMBDA, f.SUBSCRIBERS]
    vendored = build()
    assert not f.stale(vendored, pages().__getitem__)
    reworded = LAMBDA_PAGE.replace("One <code class=\"code\">Invoke</code> carries", "A call carries")
    assert f.stale(vendored, pages(**{LAMBDA: reworded}).__getitem__)


def test_the_vendored_file_names_its_fetcher():
    assert build()["_source"]["fetcher"] == "tools/aws/fetch_eventbridgev2_target_permissions.py"
