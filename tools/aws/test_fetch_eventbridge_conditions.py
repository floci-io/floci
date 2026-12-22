#!/usr/bin/env python3
"""Tests for fetch_eventbridge_conditions.py, on a page in the EventBridge user guide's markup."""
from __future__ import annotations

import pytest

import fetch_eventbridge_conditions as f


def row(key: str, value: str) -> str:
    return f"<tr><td><p><code>{key}</code></p></td><td><p>{value}</p></td><td><p>ArrayOfString, Null</p></td></tr>"


ROWS = (row("events:creatorAccount", "For creatorAccount, use the account ID for the account that created the rule.")
        + row("events:source", 'Use source for the literal string for the <b>source</b> field of the event such as '
                               '"aws.ec2".')
        + row("events: detail.service", "For service, use the literal string for the <b>detail.service</b> field of "
                                        "the event, such as \"ABUSE\".")
        + row("events:TargetArn", 'For target-arn, use the ARN of the target for the rule, for example "arn:aws:lambda:'
                                  '*:*:function:*".'))
SAYS = ("<p>the user must also have permissions for the <code>events:PutTargets</code> action because, if you want the "
        "rule to do more than publish a CloudWatch metric, you must also add a target to a rule.</p>"
        "<p>To grant access to a specific resource, use the <code>events:TargetArn</code> condition key.</p>"
        "<p>Policy B allows <code>PutRule</code> only if the event pattern of the rule being created matches Amazon "
        "EC2 events.</p><p><code>EventPattern</code> is a mandatory argument to <code>PutRule</code>.</p>")


def page(rows: str = ROWS, says: str = SAYS) -> str:
    return (f'<div id="main-col-body">{says}<table><tr><th>Condition key</th><th>Key value pair</th></tr>{rows}'
            f'</table></div><div class="prev-next"></div>')


def supplied(key: str, value: str, operations: str) -> str:
    return (f'<tr><td tabindex="-1"><code class="code">{key}</code></td><td tabindex="-1">{value}</td>'
            f'<td tabindex="-1">{operations}</td></tr>')


SUPPLIED = (supplied("events:source", "The event's source, or the source being forwarded",
                     '<code class="code">PutEvents</code>, <code class="code">CreateEventSource</code>')
            + supplied("events:EventSourceType", "The event's source type", "<code>CreateEventSource</code>")
            + supplied("events:detail-type", "The event's detail type", '<code class="code">PutEvents</code>')
            + supplied("events:eventBusInvocation", "<code>true</code> for a forwarded event",
                       "<code>PutEvents</code>, <code>PutRawEvents</code>")
            + supplied("events:resources", "The event's resources", "<code>PutEvents</code>"))
# The table of actions beside it, whose first cells read as keys, is not the table of keys.
ACTIONS = ('<table><tr><th>IAM action</th><th>Operations</th></tr><tr><td><code>events:PutEvents</code></td>'
           '<td>The event\'s bus</td><td><code>PutEvents</code></td></tr></table>')


def access(rows: str = SUPPLIED) -> str:
    return (f'<div id="main-col-body">{ACTIONS}<table><tr><th>Condition key</th><th>Value</th><th>Supplied on</th>'
            f'</tr>{rows}</table></div><div class="prev-next"></div>')


PUBLISHES = ("<p>The following example policy grants the account 111122223333 permission to publish events to the "
             '<code class="code">central-event-bus</code> in account 123456789012, but only for events with a source '
             'value set to <code class="code">com.exampleCorp.webStore</code> and a <code class="code">detail-type'
             '</code> set to <code class="code">newOrderCreated</code>.</p>'
             "<p>You attach this resource-based policy.</p>")
POLICY = ('{"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":["events:PutEvents"],"Principal":{"AWS":'
          '"arn:aws:iam::<code class="replaceable">111122223333</code>:root"},"Condition":{"ForAllValues:StringEquals":'
          '{"events:source":"com.exampleCorp.webStore","events:detail-type":"newOrderCreated"}}}]}')


def example(says: str = PUBLISHES, policy: str = POLICY) -> str:
    return (f'<div id="main-col-body">{says}<pre class="programlisting"><div class="code-btn-container"></div>'
            f'<code class="json">{policy}</code></pre></div><div class="prev-next"></div>')


def fetched(conditions: str | None = None, table: str | None = None, policy_page: str | None = None):
    return {f.PAGE: conditions or page(), f.ACCESS_PAGE: table or access(),
            f.EXAMPLE_PAGE: policy_page or example()}.__getitem__


def test_each_key_is_read_from_the_member_its_row_names():
    keys = {entry["key"]: entry for entry in f.build(fetched())["keys"] if entry["operation"] != "PutEvents"}
    # A field of the event is read from the rule's event pattern, a target's ARN from each target; a key naming
    # neither is not read.
    assert (keys["events:source"]["operation"], keys["events:source"]["member"], keys["events:source"]["field"]) \
        == ("PutRule", "EventPattern", "source")
    assert keys["events:detail.service"]["field"] == "detail.service"
    assert (keys["events:TargetArn"]["operation"], keys["events:TargetArn"]["member"]) == ("PutTargets",
                                                                                           "Targets.*.Arn")
    assert "field" not in keys["events:TargetArn"]
    assert "events:creatorAccount" not in keys
    assert keys["events:source"]["says"][1] == "EventPattern is a mandatory argument to PutRule."


def test_a_key_supplied_on_putevents_is_read_from_the_member_its_value_names_in_words():
    keys = {entry["key"]: entry for entry in f.build(fetched())["keys"] if entry["operation"] == "PutEvents"}
    # The event's field in words, joined, names the member of each entry; a key the table supplies elsewhere, one
    # whose value is no field of the event, and one the example policy does not condition PutEvents on, are not read.
    assert {key: entry["member"] for key, entry in keys.items()} == {"events:source": "Source",
                                                                    "events:detail-type": "DetailType"}
    assert keys["events:source"]["row"] == "The event's source, or the source being forwarded"
    assert keys["events:source"]["suppliedOn"] == "PutEvents, CreateEventSource"
    assert keys["events:detail-type"]["says"] == [
        "The following example policy grants the account 111122223333 permission to publish events to the "
        "central-event-bus in account 123456789012, but only for events with a source value set to "
        "com.exampleCorp.webStore and a detail-type set to newOrderCreated."]


def test_a_page_whose_layout_changed_is_refused():
    for changed, message in ((fetched(conditions=page(rows="")), "no table"),
                             (fetched(conditions=page(says=SAYS.replace("mandatory", "required"))),
                              "no longer says where PutRule"),
                             (fetched(table=access().replace("Supplied on", "Operations")), "no table"),
                             (fetched(policy_page=example(says=PUBLISHES.replace("publish", "send"))),
                              "no longer says which events"),
                             (fetched(policy_page=example(policy=POLICY.replace("events:PutEvents", "events:PutRule"))),
                              "supplies no key on PutEvents"),
                             # One row the example policy conditions PutEvents on no longer read: refused, naming it.
                             (fetched(table=access(SUPPLIED.replace("The event's detail type",
                                                                    "Detail type of the event"))),
                              "for events:detail-type, which")):
        with pytest.raises(ValueError, match=message):
            f.build(changed)


def test_the_file_is_stale_when_a_page_says_something_else():
    vendored = f.build(fetched())
    assert not f.stale(vendored, page(), access(), example())
    assert f.stale(vendored, page(rows=ROWS.replace("<b>source</b> field", "<b>origin</b> field")), access(), example())
    assert f.stale(vendored, page(), access(SUPPLIED.replace("detail type", "detail kind")), example())
    assert f.stale(vendored, page(), access(), example(policy=POLICY.replace('"events:detail-type":"newOrderCreated"',
                                                                            '"events:resources":"x"')))
