#!/usr/bin/env python3
"""Tests for fetch_sqs_redrive_permissions.py, on pages in the Amazon SQS developer guide's and API reference's
markup."""
from __future__ import annotations

import pytest

import fetch_sqs_redrive_permissions as f

START = ("Add the <code>sqs:StartMessageMoveTask</code>, <code>sqs:ReceiveMessage</code>, "
         "<code>sqs:DeleteMessage</code>, and <code>sqs:GetQueueAttributes</code> of the dead-letter queue. If either the "
         "dead-letter queue or the original source queue are encrypted, <code>kms:Decrypt</code> is also required. "
         "Add the <code>sqs:SendMessage</code> of the destination queue.")
LIST = "Add the <code>sqs:ListMessageMoveTasks</code> and <code>sqs:GetQueueAttributes</code> of the dead-letter queue."


def guide(*rows: tuple[str, str], header: tuple[str, str] = f.HEADER) -> str:
    listed = rows or (("To start a message redrive", START), ("To show a message move status", LIST))
    cells = "".join(f"<tr><td><p>{task}</p></td><td><p>{sentence}</p></td></tr>" for task, sentence in listed)
    return (f'<div id="main-col-body"><h1>Redrive</h1><table><tr><th>{header[0]}</th><th>{header[1]}</th></tr>'
            f'{cells}</table></div><div class="prev-next"></div>')


def parameter(member: str, description: str) -> str:
    return (f'<dt id="SQS-x-request-{member}"><span class="term">\n <b>\n <a href="#syntax">{member}</a>\n </b>\n'
            f' </span></dt>\n<dd><p>{description}</p><p>Type: String</p></dd>')


SOURCE = parameter("SourceArn", "The ARN of the queue that contains the messages to be moved to another queue. "
                                "Currently, only ARNs of dead-letter queues (DLQs) whose sources are other Amazon SQS "
                                "queues are accepted.")
DESTINATION = parameter("DestinationArn", "The ARN of the queue that receives the moved messages. You can use this "
                                          "field to specify the destination queue where you would like to redrive "
                                          "messages.")
RATE = parameter("MaxNumberOfMessagesPerSecond", "The number of messages to be moved per second.")


def api(operation: str, *parameters: str) -> str:
    return (f'<div id="main-col-body"><h1 class="topictitle" id="API_{operation}">{operation}</h1>'
            f'<h2 id="API_{operation}_RequestParameters">Request Parameters</h2><dl>{"".join(parameters)}</dl>'
            f'<h2 id="API_{operation}_Errors">Errors</h2></div><div class="prev-next"></div>')


def pages(guide_page: str | None = None, start: str | None = None) -> tuple[str, ...]:
    return (guide_page or guide(), api("CancelMessageMoveTask", parameter("TaskHandle", "An identifier.")),
            api("ListMessageMoveTasks", parameter("SourceArn", "The ARN of the queue whose tasks are listed.")),
            start or api("StartMessageMoveTask", SOURCE, DESTINATION, RATE))


def test_each_task_names_its_actions_of_each_queue_and_each_parameter_naming_a_queue_is_read():
    built = f.build(*pages())
    assert built["operations"] == ["CancelMessageMoveTask", "ListMessageMoveTasks", "StartMessageMoveTask"]
    start, listing = built["tasks"]
    assert start["task"] == "To start a message redrive"
    # The row's KMS sentence names no sqs: action and is copied with the row, not read.
    assert [(found["action"], found["queue"]) for found in start["permissions"]] == [
        ("sqs:StartMessageMoveTask", "dead-letter queue"), ("sqs:ReceiveMessage", "dead-letter queue"),
        ("sqs:DeleteMessage", "dead-letter queue"), ("sqs:GetQueueAttributes", "dead-letter queue"),
        ("sqs:SendMessage", "destination queue")]
    assert [(found["action"], found["queue"]) for found in listing["permissions"]] == [
        ("sqs:ListMessageMoveTasks", "dead-letter queue"), ("sqs:GetQueueAttributes", "dead-letter queue")]
    # A parameter naming no queue, as the rate or the other pages' SourceArn, is not read.
    assert [(found["operation"], found["member"], found["queue"]) for found in built["queues"]] == [
        ("StartMessageMoveTask", "SourceArn", "dead-letter queue"),
        ("StartMessageMoveTask", "DestinationArn", "destination queue")]


def test_a_page_whose_layout_or_wording_changed_is_refused():
    with pytest.raises(ValueError, match="no table of a redrive's minimum permissions"):
        f.build(*pages(guide(header=("Permissions", "Methods"))))
    with pytest.raises(ValueError, match="names no sqs: action of a queue"):
        f.build(*pages(guide(("To start a message redrive", START.replace("Add the", "Grant the")))))
    with pytest.raises(ValueError, match="name no queue of the guide's table"):
        f.build(*pages(start=api("StartMessageMoveTask", RATE)))
    with pytest.raises(ValueError, match="is not the page of StartMessageMoveTask"):
        f.build(*pages(start=api("CancelMessageMoveTask", SOURCE)))


def test_the_file_is_stale_when_a_page_says_something_else():
    vendored = f.build(*pages())
    assert not f.stale(vendored, *pages())
    assert f.stale(vendored, *pages(guide(("To start a message redrive", START.replace(
        "<code>sqs:SendMessage</code> of the destination", "<code>sqs:SendMessageBatch</code> of the destination")))))
