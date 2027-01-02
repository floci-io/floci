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
                     '<code class="code">PutEvents</code>, <code class="code">CreateEventSource</code>, '
                     '<code class="code">UpdateEventSource</code>')
            + supplied("events:EventSourceType", "The event's source type", "<code>CreateEventSource</code>")
            + supplied("events:detail-type", "The event's detail type", '<code class="code">PutEvents</code>')
            + supplied("events:eventBusInvocation", "<code>true</code> for a forwarded event, <code>false</code> for "
                       "a direct publish", "<code>PutEvents</code>, <code>PutRawEvents</code>")
            + supplied("events:SystemMetadata/ContentType", "The content type in the event's system metadata",
                       "<code>PutRawEvents</code>, <code>PutWebhookEvents</code>, and <code>PutEvents</code> for a "
                       "forwarded event")
            + supplied("events:SystemMetadata/AwsSource", "The source of a forwarded event",
                       "<code>PutEvents</code>, <code>PutRawEvents</code>, for a forwarded event only")
            + supplied("events:SystemMetadata/AwsDetailType", "The detail type of a forwarded event",
                       "<code>PutEvents</code>, <code>PutRawEvents</code>, for a forwarded event only")
            + supplied("events:resources", "The event's resources", "<code>PutEvents</code>"))
# The table of actions beside it, whose first cells read as keys, is not the table of keys.
ACTIONS = ('<table><tr><th>IAM action</th><th>Operations</th></tr><tr><td><code>events:PutEvents</code></td>'
           '<td>The event\'s bus</td><td><code>PutEvents</code></td></tr></table>')


SETS = ('<p>When an <code class="code">UpdateEventSource</code> request includes a <code class="code">Configuration'
        '</code>, EventBridge also checks\n    <code class="code">events:UpdateEventSource</code> against the bus. '
        'It sets <code class="code">events:source</code> from that\n    configuration. '
        'So put the conditions that you set on '
        '<code class="code">events:CreateEventSource</code> on <code class="code">events:UpdateEventSource</code> as '
        'well.</p>')


HOLDS = ('<p>A forwarded event is one that a rule or subscriber delivers to the bus, under a role that you supplied. '
         'EventBridge checks it with <code class="code">events:eventBusInvocation</code> set to <code class="code">true'
         '</code>; see <a href="#eb-custom-bus-access-invocation">Events that arrive without a publish call</a>. A '
         'forwarded AWS service or partner event is checked as <code class="code">PutEvents</code>, unless a '
         'subscriber transformed it. A subscriber transforms an event when its <code class="code">Transformer.Type'
         '</code> is <code class="code">WITH_METADATA</code> or <code class="code">JSONATA</code>. '
         'A forwarded event checked as <code class="code">PutEvents</code> carries <code class="code">'
         'events:source</code> and <code class="code">events:detail-type</code> with the event\'s source and detail '
         'type. Any other forwarded event is checked as <code class="code">PutRawEvents</code>. Either way,\n    '
         '<code class="code">events:SystemMetadata/AwsSource</code> and <code class="code">'
         'events:SystemMetadata/AwsDetailType</code> hold the event\'s source and detail type. Both keys are absent '
         'when the event has no source or detail type.</p>')


def access(rows: str = SUPPLIED, sets: str = SETS, holds: str = HOLDS) -> str:
    return (f'<div id="main-col-body">{ACTIONS}<table><tr><th>Condition key</th><th>Value</th><th>Supplied on</th>'
            f'</tr>{rows}</table>{holds}{sets}</div><div class="prev-next"></div>')


CARRIES = ('<h2 id="eb-custom-bus-event-sources-access">Permissions</h2>\n<p>To create an event source on a bus in '
           'another account, the bus owner must grant you\n    <code class="code">events:CreateEventSource</code>, '
           'through an AWS RAM share\n    (<code class="code">AWSRAMEventBridgeEventBusV2EventSourceAccess</code> or '
           '<code class="code">FullAccess</code>) or with a\n    <code class="code">PutResourcePolicy</code> statement '
           'on the bus. The <code class="code">events:source</code> condition key carries the\n    AWS service name '
           'or the partner event source name, so a bus owner can allow or deny specific origins. See\n    <a href='
           '"./eb-custom-bus-sharing.html">Sharing a Custom Event Bus with other accounts</a>.</p>')


def sources(carries: str = CARRIES) -> str:
    return f'<div id="main-col-body"><p>An event source ingests events.</p>{carries}</div><div class="prev-next"></div>'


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


def fetched(conditions: str | None = None, table: str | None = None, policy_page: str | None = None,
            sources_page: str | None = None):
    return {f.PAGE: conditions or page(), f.ACCESS_PAGE: table or access(),
            f.EXAMPLE_PAGE: policy_page or example(), f.SOURCES_PAGE: sources_page or sources()}.__getitem__


def test_each_key_is_read_from_the_member_its_row_names():
    keys = {entry["key"]: entry for entry in f.build(fetched())["keys"]
            if entry.get("operation") not in ("PutEvents", None)}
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
    keys = {entry["key"]: entry for entry in f.build(fetched())["keys"] if entry.get("operation") == "PutEvents"}
    # The event's field in words, joined, names the member of each entry; a key the table supplies elsewhere, one
    # whose value is no field of the event, and one the example policy does not condition PutEvents on, are not read.
    assert {key: entry["member"] for key, entry in keys.items()} == {"events:source": "Source",
                                                                    "events:detail-type": "DetailType"}
    assert keys["events:source"]["row"] == "The event's source, or the source being forwarded"
    assert keys["events:source"]["suppliedOn"] == "PutEvents, CreateEventSource, UpdateEventSource"
    assert keys["events:detail-type"]["says"] == [
        "The following example policy grants the account 111122223333 permission to publish events to the "
        "central-event-bus in account 123456789012, but only for events with a source value set to "
        "com.exampleCorp.webStore and a detail-type set to newOrderCreated."]


def test_a_forwarded_source_is_read_from_the_members_named_as_the_names_it_carries():
    # The event sources page says what the key holds on the operation it is granted on, the table's page that another
    # sets it from its configuration: each name the key carries, in words without "name", joined, names a member.
    forwarded = [entry for entry in f.build(fetched())["keys"] if "members" in entry]
    assert forwarded == [{
        "key": "events:source", "operations": ["CreateEventSource", "UpdateEventSource"],
        "members": ["AwsService", "PartnerEventSource"],
        "row": "The event's source, or the source being forwarded",
        "suppliedOn": "PutEvents, CreateEventSource, UpdateEventSource",
        "says": ["To create an event source on a bus in another account, the bus owner must grant you "
                 "events:CreateEventSource, through an AWS RAM share ( AWSRAMEventBridgeEventBusV2EventSourceAccess or "
                 "FullAccess ) or with a PutResourcePolicy statement on the bus. The events:source condition key "
                 "carries the AWS service name or the partner event source name, so a bus owner can allow or deny "
                 "specific origins.",
                 "When an UpdateEventSource request includes a Configuration, EventBridge also checks "
                 "events:UpdateEventSource against the bus. It sets events:source from that configuration."]}]


def test_a_forwarded_events_keys_are_what_the_table_and_its_paragraph_give_it():
    # The row of whether an event is forwarded gives the direct publish's value and the forwarded event's; a key of the
    # event's system metadata is read directly from the member its words name, and on the operation its row names for a
    # forwarded event from the event's form for the forwarding operation that reads it; and each key the paragraph
    # says holds the event's source or detail type takes what the key of that field holds of the event's PutEvents form.
    keys = {entry["key"]: entry for entry in f.build(fetched())["keys"] if "forwardedOn" in entry}
    assert keys["events:eventBusInvocation"] == {
        "key": "events:eventBusInvocation", "operations": ["PutEvents", "PutRawEvents"],
        "always": ["PutEvents", "PutRawEvents"], "alwaysValue": "false",
        "forwardedOn": {"PutEvents": {"value": "true"}, "PutRawEvents": {"value": "true"}},
        "row": "true for a forwarded event, false for a direct publish", "suppliedOn": "PutEvents, PutRawEvents"}
    assert keys["events:SystemMetadata/ContentType"] == {
        "key": "events:SystemMetadata/ContentType", "operations": ["PutRawEvents", "PutWebhookEvents"],
        "member": "ContentType",
        "forwardedOn": {"PutEvents": {"operation": "PutRawEvents", "key": "events:SystemMetadata/ContentType"}},
        "row": "The content type in the event's system metadata",
        "suppliedOn": "PutRawEvents, PutWebhookEvents, and PutEvents for a forwarded event"}
    held = "Either way, events:SystemMetadata/AwsSource and events:SystemMetadata/AwsDetailType hold the event's " \
           "source and detail type."
    for key, field in (("events:SystemMetadata/AwsSource", "events:source"),
                       ("events:SystemMetadata/AwsDetailType", "events:detail-type")):
        assert keys[key]["operations"] == ["PutEvents", "PutRawEvents"]
        assert keys[key]["forwardedOn"] == {"PutEvents": {"operation": "PutEvents", "key": field},
                                            "PutRawEvents": {"operation": "PutEvents", "key": field}}
        assert keys[key]["says"] == [held]
        assert "member" not in keys[key]


def test_a_forwarded_event_is_checked_as_the_action_its_paragraph_names():
    # The events the paragraph names are checked as one action unless a subscriber transformed them, with the values of
    # the subscriber's member that transform one, and any other forwarded event as another.
    assert f.build(fetched())["forwardedAs"] == {
        "serviceEvents": {"operation": "PutEvents", "events": "AWS service or partner",
                          "transformedBy": {"member": "Transformer.Type", "values": ["WITH_METADATA", "JSONATA"]}},
        "otherEvents": {"operation": "PutRawEvents"},
        "says": ["A forwarded AWS service or partner event is checked as PutEvents, unless a subscriber transformed it.",
                 "A subscriber transforms an event when its Transformer.Type is WITH_METADATA or JSONATA.",
                 "Any other forwarded event is checked as PutRawEvents."]}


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
                              "for events:detail-type, which"),
                             # The event sources page or the table's page no longer saying what the key holds.
                             (fetched(sources_page=sources(CARRIES.replace("carries the", "holds the"))),
                              "no longer say what a forwarded source's key holds"),
                             (fetched(table=access(sets=SETS.replace("It sets", "It reads"))),
                              "no longer say what a forwarded source's key holds"),
                             # The row no longer supplying it on an operation the pages name, or as a forwarded
                             # source, or a name the key carries no longer a name.
                             (fetched(table=access(SUPPLIED.replace(', <code class="code">UpdateEventSource</code>',
                                                                    ""))),
                              "no longer supplies events:source as the source being forwarded"),
                             (fetched(table=access(SUPPLIED.replace("the source being forwarded", "the origin"))),
                              "no longer supplies events:source as the source being forwarded"),
                             (fetched(sources_page=sources(CARRIES.replace("event source name", "event source ARN"))),
                              "no longer supplies events:source as the source being forwarded"),
                             # The rows or the paragraph of a forwarded event's keys no longer saying what they give.
                             (fetched(table=access(SUPPLIED.replace("for a direct publish", "for a publish"))),
                              "no longer gives which key holds whether an event is forwarded"),
                             (fetched(table=access(holds=HOLDS.replace("Any other forwarded", "Another"))),
                              "which action a forwarded event is checked as"),
                             (fetched(table=access(holds=HOLDS.replace("unless a subscriber", "unless a rule"))),
                              "which action a forwarded event is checked as"),
                             (fetched(table=access(holds=HOLDS.replace("Either way", "Then"))),
                              "no longer gives which key holds whether an event is forwarded"),
                             (fetched(table=access(SUPPLIED.replace(
                                 ", and <code>PutEvents</code> for a forwarded event", ""))),
                              "no longer supplies events:SystemMetadata/ContentType directly"),
                             (fetched(table=access(SUPPLIED.replace("<code>PutRawEvents</code>, <code>PutWebhookEvents"
                                                                    "</code>", "<code>PutWebhookEvents</code>"))),
                              "no longer supplies events:SystemMetadata/ContentType directly"),
                             (fetched(table=access(SUPPLIED.replace("<code>PutRawEvents</code>, for a forwarded event "
                                                                    "only", "<code>PutRawEvents</code>"))),
                              "no longer says which key of a forwarded event alone holds"),
                             (fetched(table=access(holds=HOLDS.replace("source and detail type. Both",
                                                                       "origin and detail type. Both"))),
                              "no longer says which key of a forwarded event alone holds")):
        with pytest.raises(ValueError, match=message):
            f.build(changed)


def test_the_file_is_stale_when_a_page_says_something_else():
    vendored = f.build(fetched())
    assert not f.stale(vendored, page(), access(), example(), sources())
    assert f.stale(vendored, page(rows=ROWS.replace("<b>source</b> field", "<b>origin</b> field")), access(), example(),
                   sources())
    assert f.stale(vendored, page(), access(SUPPLIED.replace("The detail type of a forwarded event",
                                                             "The detail type of a forwarded event, if any")),
                   example(), sources())
    assert f.stale(vendored, page(), access(), example(policy=POLICY.replace('"events:detail-type":"newOrderCreated"',
                                                                            '"events:resources":"x"')), sources())
    assert f.stale(vendored, page(), access(), example(), sources(CARRIES.replace("AWS service name",
                                                                                   "AWS service principal name")))
    assert f.stale(vendored, page(), access(SUPPLIED.replace("<code>false</code> for", "<code>true</code> for")),
                   example(), sources())
    assert f.stale(vendored, page(), access(holds=HOLDS.replace("AWS service or partner", "AWS service")), example(),
                   sources())
