#!/usr/bin/env python3
"""Vendor which request member carries each EventBridge condition key a rule's or a publish's request takes into
tools/aws/sources/eventbridge-condition-keys.json, a source of the request condition key table.

AWS's Service Reference gives PutRule the keys `events:source`, `events:detail-type` and the `events:detail.*` keys,
and PutTargets `events:TargetArn`, without saying where a request carries them, and botocore does not say it either:
it models PutRule's EventPattern as a string ("The event pattern") and PutTargets' Targets as the targets it adds.
EventBridge's user guide says, in its table of condition keys, what each one holds:

    events:source        Use source for the literal string for the source field of the event such as "aws.ec2"
    events:TargetArn     For target-arn, use the ARN of the target for the rule

and that the event's fields are those of the event pattern of the rule PutRule creates, and the target the one a
rule is given:

    Policy B allows PutRule only if the event pattern of the rule being created matches Amazon EC2 events.
    EventPattern is a mandatory argument to PutRule.
    ... you must also add a target to a rule.
    To grant access to a specific resource, use the events:TargetArn condition key.

    https://docs.aws.amazon.com/eventbridge/latest/userguide/eb-use-conditions.html

This script copies each key's row of that table as it stands, with the sentence saying where its value is, and gives
each key whose row names a field of the event that field, read from PutRule's EventPattern, and the key whose row names
the ARN of the target, read from each of PutTargets' Targets. A row naming neither is not read.

The reference gives PutEvents `events:source` and `events:detail-type` too. The guide's table of the keys of the Custom
Event Bus says what each holds on the operations it is supplied on, and its example policy for a custom bus of the
classic API conditions PutEvents on both:

    events:source        The event's source, or the source being forwarded      PutEvents, CreateEventSource, ...
    events:detail-type   The event's detail type                                 PutEvents

    ... permission to publish events to the central-event-bus in account 123456789012, but only for events with a
    source value set to com.exampleCorp.webStore and a detail-type set to newOrderCreated.

    https://docs.aws.amazon.com/eventbridge/latest/userguide/eb-custom-bus-access-actions.html
    https://docs.aws.amazon.com/eventbridge/latest/userguide/
        eb-event-bus-example-policy-cross-account-custom-bus-source.html

So each key the table supplies on PutEvents, whose value is a field of the event in words ("The event's detail type"),
and that the example policy conditions PutEvents on, is read from the member named as those words are, joined
(`DetailType`), with the table's row and the example's sentence copied as they stand.

The same row supplies `events:source` on CreateEventSource and UpdateEventSource, as "the source being forwarded". The
guide's page on event sources says what it holds on the first, and the table's page that the second sets it the same
way:

    ... the bus owner must grant you events:CreateEventSource, ... The events:source condition key carries the AWS
    service name or the partner event source name, so a bus owner can allow or deny specific origins.

    When an UpdateEventSource request includes a Configuration, EventBridge also checks events:UpdateEventSource
    against the bus. It sets events:source from that configuration.

    https://docs.aws.amazon.com/eventbridge/latest/userguide/eb-custom-bus-event-sources.html

So a key the row gives a forwarded source, which those sentences say holds "the <words> name or the <words> name", is
read on the operations they name from the members named as each one's words are, joined (`AwsService`,
`PartnerEventSource`), with the row and both sentences copied as they stand.

The reference gives PutEvents and PutRawEvents the keys of a forwarded event as well. The same table says what each
holds, and the paragraph below it what a forwarded event carries:

    events:eventBusInvocation          true for a forwarded event, false for a direct publish   PutEvents, PutRawEvents
    events:SystemMetadata/ContentType  The content type in the event's system metadata          PutRawEvents,
                                                         PutWebhookEvents, and PutEvents for a forwarded event
    events:SystemMetadata/AwsSource    The source of a forwarded event        PutEvents, PutRawEvents, for a forwarded
                                                                              event only

    A forwarded event is one that a rule or subscriber delivers to the bus, under a role that you supplied. ...
    Either way, events:SystemMetadata/AwsSource and events:SystemMetadata/AwsDetailType hold the event's source and
    detail type.

So the key the table gives whether an event is forwarded takes the direct publish's value on the operations its row
names, and a forwarded event's when a call forwards one; a key of the event's system metadata is read on the operations
its row names directly from the member named as its words are, joined (`ContentType`), and on the one it names for a
forwarded event from the event's form for the operation of those two that reads it; and each key the paragraph says
holds the event's <words> takes, on the operations its row names for a forwarded event only, what the key whose row
gives "The event's <words>" holds of the event's PutEvents form. Each entry copies its row, and the sentence where one
says it, as they stand. The same paragraph says which action a forwarded event is checked as:

    A forwarded AWS service or partner event is checked as PutEvents, unless a subscriber transformed it. A
    subscriber transforms an event when its Transformer.Type is WITH_METADATA or JSONATA. ... Any other forwarded
    event is checked as PutRawEvents.

So `forwardedAs` gives the action of the events it names that no subscriber transformed, with those events in its words
and the values of the subscriber's member that transform one, and the action of any other, with the sentences. Nothing
in the output is written by hand; regen_request_condition_keys.py reads it to give the table those members, the keys a
forwarded call carries and the action it is checked as.

Run from anywhere in the repo:
    python3 tools/aws/fetch_eventbridge_conditions.py           # rewrite the vendored file from the page
    python3 tools/aws/fetch_eventbridge_conditions.py --verify  # online: the file still says what the page does
"""
from __future__ import annotations

import argparse
import html
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

from vendored_sources import fetch_url

PAGE = "https://docs.aws.amazon.com/eventbridge/latest/userguide/eb-use-conditions.html"
ACCESS_PAGE = "https://docs.aws.amazon.com/eventbridge/latest/userguide/eb-custom-bus-access-actions.html"
EXAMPLE_PAGE = ("https://docs.aws.amazon.com/eventbridge/latest/userguide/"
                "eb-event-bus-example-policy-cross-account-custom-bus-source.html")
SOURCES_PAGE = "https://docs.aws.amazon.com/eventbridge/latest/userguide/eb-custom-bus-event-sources.html"
# The pages `stale` takes, in its order.
PAGES = (PAGE, ACCESS_PAGE, EXAMPLE_PAGE, SOURCES_PAGE)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/eventbridge-condition-keys.json"

# The members the page says carry the keys, each with what a key's row says of its value and the sentences of the page
# that say where the request carries it: a field of the event, read from the event pattern of the rule PutRule
# creates, and the ARN of a target, read from each target PutTargets adds to a rule.
MEMBERS = (
    {"operation": "PutRule", "member": "EventPattern",
     "row": re.compile(r"\bthe literal string for the (?P<field>[A-Za-z][\w.-]*) field of the event\b"),
     "says": (re.compile(r"\bPutRule only if the event pattern of the rule being created\b[^.]*\."),
              re.compile(r"\bEventPattern is a mandatory argument to PutRule\s*\.")),
     "document": True},
    {"operation": "PutTargets", "member": "Targets.*.Arn",
     "row": re.compile(r"\buse the ARN of the target for the rule\b"),
     "says": (re.compile(r"\bpermissions for the events:PutTargets action because[^.]*add a target to a rule\."),
              re.compile(r"\bTo grant access to a specific resource, use the events:TargetArn condition key\.")),
     "document": False},
)
KEY_RE = re.compile(r"^events:[\w./-]+$")
# A publish's key: the operation the Custom Event Bus's table supplies it on, the value it gives it, a field of the
# event in words, and the example's sentence saying the classic API's publish is conditioned on it.
PUBLISH = "PutEvents"
PUBLISHED_RE = re.compile(r"^The event's (?P<words>[a-z]+(?: [a-z]+)*)(?:,|$)")
PUBLISHES_RE = re.compile(r"\bThe following example policy grants\b.*?\bpublish events\b.*?"
                          r"\bonly for events with\b.*?\.(?=\s|$)")
ACCESS_HEADER = ["Condition key", "Value", "Supplied on"]
# A forwarding key: the row giving it the source being forwarded, the event sources page's sentence naming the operation
# it is granted on and the names the key carries, and the table's page's sentence naming the operation that sets it the
# same way from its member.
FORWARDED_RE = re.compile(r"\bthe source being forwarded$")
CARRIES_RE = re.compile(r"[^.]*\bgrant you events:(?P<operation>[A-Za-z]+)\b[^.]*\. "
                        r"The (?P<key>events:[\w-]+) condition key carries the (?P<names>[^,.]+?)(?:,[^.]*)?\.")
SETS_RE = re.compile(r"\bWhen an? (?P<operation>[A-Za-z]+) request includes an? (?P<member>[A-Za-z]+), "
                     r"EventBridge also checks events:(?P=operation) against the bus\. "
                     r"It sets (?P<key>events:[\w-]+) from that configuration\.")
CARRIED_NAME_RE = re.compile(r"^(?P<words>[A-Za-z]+(?: [A-Za-z]+)*) name$")
# A forwarded event's keys: the row giving the values of whether a call forwards an event, the row of a key of the
# event's system metadata and the operation it names for a forwarded event, the rows of the keys a forwarded event alone
# carries, and the paragraph's sentence saying what those hold.
INVOCATION_RE = re.compile(r"^(?P<forwarded>true|false) for a forwarded event, (?P<direct>true|false) for a direct "
                           r"publish$")
SYSTEM_METADATA_RE = re.compile(r"^The (?P<words>[a-z]+(?: [a-z]+)*) in the event's system metadata$")
FORWARDED_ON_RE = re.compile(r"^(?P<direct>[A-Za-z]+(?:, [A-Za-z]+)*),? and (?P<operation>[A-Za-z]+) for a forwarded "
                             r"event$")
FORWARDED_ONLY_RE = re.compile(r"^(?P<operations>[A-Za-z]+(?:, [A-Za-z]+)*), for a forwarded event only$")
HOLD_RE = re.compile(r"\bEither way, (?P<keys>events:[\w/-]+(?: and events:[\w/-]+)+) hold the event's "
                     r"(?P<words>[a-z]+(?: [a-z]+)*(?: and [a-z]+(?: [a-z]+)*)+)\.")
# The paragraph's sentences naming the action a forwarded event is checked as: the events it names, checked as one
# action unless a subscriber transformed them, the values of the subscriber's member that transform one, and the action
# any other forwarded event is checked as.
CHECKED_AS_RE = re.compile(r"\bA forwarded (?P<events>[A-Za-z]+(?: [A-Za-z]+)*) event is checked as "
                           r"(?P<operation>[A-Za-z]+), unless a subscriber transformed it\.")
TRANSFORMS_RE = re.compile(r"\bA subscriber transforms an event when its (?P<member>[A-Za-z]+(?:\.[A-Za-z]+)*) is "
                           r"(?P<values>[A-Z_]+(?:, [A-Z_]+)*,? or [A-Z_]+)\.")
OTHER_EVENTS_RE = re.compile(r"\bAny other forwarded event is checked as (?P<operation>[A-Za-z]+)\.")


def text(fragment: str) -> str:
    """A fragment of a page as text, spaces collapsed and none left before a full stop."""
    return re.sub(r"\s+([.,])", r"\1", re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", " ", fragment)))).strip()


def body(page: str) -> str:
    """The page's own content, its navigation left out."""
    match = re.search(r'<div id="main-col-body">(?P<body>.*?)(?:<div class="prev-next"|$)', page, re.S)
    return match.group("body") if match else page


def table_rows(page: str, url: str, header: list[str] | None = None) -> list[tuple[str, list[str]]]:
    """Each EventBridge key of the page's first table of condition keys, or of the one whose header is `header`, with
    the text of its row's other cells."""
    for table in re.findall(r"<table[^>]*>(.*?)</table>", body(page), re.S):
        rows, cells_of = [], [[text(cell) for cell in re.findall(r"<t[dh][^>]*>(.*?)</t[dh]>", row, re.S)]
                              for row in re.findall(r"<tr>(.*?)</tr>", table, re.S)]
        if header is not None and (not cells_of or cells_of[0] != header):
            continue
        for cells in cells_of:
            key = cells[0].replace(" ", "") if cells else ""
            if len(cells) > 1 and KEY_RE.match(key):
                rows.append((key, cells[1:]))
        if rows:
            return rows
    raise ValueError(f"{url} has no table of EventBridge condition keys: its layout changed")


def key_rows(page: str) -> list[tuple[str, str]]:
    """Each EventBridge key of the page's table of condition keys, with its row's key and value pair as text."""
    return [(key, cells[0]) for key, cells in table_rows(page, PAGE)]


def conditioned(page: str, action: str) -> set[str]:
    """The keys the conditions of each statement of the page's example policies allowing `action` name."""
    keys = set()
    for listing in re.findall(r"<pre[^>]*>(.*?)</pre>", body(page), re.S):
        policy = json.loads(text(listing))
        for statement in policy.get("Statement", []):
            actions = statement.get("Action", [])
            if action in ([actions] if isinstance(actions, str) else actions):
                keys |= {key for operator in statement.get("Condition", {}).values() for key in operator}
    return keys


def published_keys(access: str, example: str) -> list[dict]:
    """Each key the Custom Event Bus's table supplies on PutEvents as a field of the event in words, and the example
    policy conditions the classic API's PutEvents on: read from the member named as the words are, joined."""
    said = PUBLISHES_RE.search(text(body(example)))
    if said is None:
        raise ValueError(f"{EXAMPLE_PAGE} no longer says which events its policy lets a caller publish: its layout "
                         f"changed")
    allowed = conditioned(example, f"events:{PUBLISH}")
    keys = []
    for key, (value, supplied) in ((key, cells[:2]) for key, cells in table_rows(access, ACCESS_PAGE, ACCESS_HEADER)):
        found = PUBLISHED_RE.search(value)
        if found is None or PUBLISH not in re.split(r",\s*|\s+", supplied) or key not in allowed:
            continue
        keys.append({"key": key, "operation": PUBLISH,
                     "member": "".join(word.capitalize() for word in found.group("words").split()),
                     "row": value, "suppliedOn": supplied, "says": [said.group(0)]})
    missing = sorted(allowed - {key["key"] for key in keys})
    if not keys or missing:
        raise ValueError(f"{ACCESS_PAGE} supplies no key on {PUBLISH} as a field of the event for "
                         f"{', '.join(missing) or 'any key'}, which {EXAMPLE_PAGE} conditions it on: its layout "
                         f"changed")
    return keys


def said(page: str, sentence: re.Pattern) -> re.Match | None:
    """The first match of `sentence` in a paragraph of the page's own content, a heading before it left out."""
    for paragraph in re.findall(r"<p>(.*?)</p>", body(page), re.S):
        found = sentence.search(text(paragraph))
        if found is not None:
            return found
    return None


def forwarded_keys(access: str, sources: str) -> list[dict]:
    """Each key the Custom Event Bus's table gives the source being forwarded, which the event sources page says holds
    "the <words> name or the <words> name" on the operation it is granted on, and the table's page says another
    operation sets from its configuration: read on both from the members named as each one's words are, joined."""
    carries, sets = said(sources, CARRIES_RE), said(access, SETS_RE)
    if carries is None or sets is None or carries.group("key") != sets.group("key"):
        raise ValueError(f"{SOURCES_PAGE} and {ACCESS_PAGE} no longer say what a forwarded source's key holds: their "
                         f"layout changed")
    key = carries.group("key")
    rows = {row_key: cells for row_key, cells in table_rows(access, ACCESS_PAGE, ACCESS_HEADER)}
    value, supplied = (rows.get(key) or ["", ""])[:2]
    operations = [carries.group("operation"), sets.group("operation")]
    named = [CARRIED_NAME_RE.match(name) for name in re.split(r" or the ", carries.group("names"))]
    if not FORWARDED_RE.search(value) or any(operation not in re.split(r",\s*|\s+", supplied)
                                             for operation in operations) or not all(named):
        raise ValueError(f"{ACCESS_PAGE} no longer supplies {key} as the source being forwarded on "
                         f"{' and '.join(operations)}: its layout changed")
    return [{"key": key, "operations": operations,
             "members": ["".join(word.capitalize() for word in name.group("words").split()) for name in named],
             "row": value, "suppliedOn": supplied, "says": [carries.group(0).strip(), sets.group(0)]}]


def operations_of(supplied: str) -> list[str]:
    """The operations a row's "Supplied on" names, in its order."""
    return [operation for operation in re.split(r",\s*|\s+", supplied) if operation]


def forwarded_event_keys(access: str) -> list[dict]:
    """Each key the Custom Event Bus's table gives a forwarded event: the one whose row gives whether an event is
    forwarded, which takes the direct publish's value on the operations its row names (`always`) and the forwarded
    event's when a call forwards one; one of the event's system metadata, read directly on the operations its row names
    from the member named as its words are, joined, and on the operation it names for a forwarded event from the
    event's form for the operation of the forwarding ones that reads it; and each the paragraph below the table says
    holds the event's <words>, on the operations its row names for a forwarded event only, from what the key whose row
    gives "The event's <words>" holds of the event's PutEvents form (`forwardedOn`)."""
    rows = {key: cells[:2] for key, cells in table_rows(access, ACCESS_PAGE, ACCESS_HEADER)}
    invoked = [(key, INVOCATION_RE.match(value), operations_of(supplied)) for key, (value, supplied) in rows.items()
               if INVOCATION_RE.match(value)]
    held = said(access, HOLD_RE)
    if len(invoked) != 1 or held is None:
        raise ValueError(f"{ACCESS_PAGE} no longer gives which key holds whether an event is forwarded, or what a "
                         f"forwarded event's keys hold: its layout changed")
    key, values, forwarding = invoked[0]
    keys = [{"key": key, "operations": forwarding, "always": forwarding, "alwaysValue": values.group("direct"),
             "forwardedOn": {operation: {"value": values.group("forwarded")} for operation in forwarding},
             "row": rows[key][0], "suppliedOn": rows[key][1]}]
    for key, (value, supplied) in rows.items():
        named, on = SYSTEM_METADATA_RE.match(value), FORWARDED_ON_RE.match(supplied)
        if named is None:
            continue
        direct = operations_of(on.group("direct")) if on else []
        read = [operation for operation in forwarding if operation in direct]
        if on is None or on.group("operation") not in forwarding or len(read) != 1:
            raise ValueError(f"{ACCESS_PAGE} no longer supplies {key} directly and on a forwarded event's operation: "
                             f"its layout changed")
        keys.append({"key": key, "operations": direct,
                     "member": "".join(word.capitalize() for word in named.group("words").split()),
                     "forwardedOn": {on.group("operation"): {"operation": read[0], "key": key}},
                     "row": value, "suppliedOn": supplied})
    published = {PUBLISHED_RE.search(value).group("words"): key for key, (value, _) in rows.items()
                 if PUBLISHED_RE.search(value)}
    holding, words = held.group("keys").split(" and "), held.group("words").split(" and ")
    if len(holding) != len(words) or any(word not in published for word in words) \
            or any(not FORWARDED_ONLY_RE.match(rows.get(each, ["", ""])[1]) for each in holding):
        raise ValueError(f"{ACCESS_PAGE} no longer says which key of a forwarded event alone holds which of the "
                         f"event's fields: its layout changed")
    for each, word in zip(holding, words):
        on = operations_of(FORWARDED_ONLY_RE.match(rows[each][1]).group("operations"))
        keys.append({"key": each, "operations": on,
                     "forwardedOn": {operation: {"operation": PUBLISH, "key": published[word]} for operation in on},
                     "row": rows[each][0], "suppliedOn": rows[each][1], "says": [held.group(0)]})
    return keys


def forwarded_as(access: str) -> dict:
    """The action the paragraph below the Custom Event Bus's table says a forwarded event is checked as: one for the
    events it names that no subscriber transformed (`serviceEvents`, with those events in its words and the values of
    the subscriber's member that transform one), and another for any other forwarded event (`otherEvents`), with the
    sentences saying so copied as they stand."""
    named, transforms, other = (said(access, sentence) for sentence in (CHECKED_AS_RE, TRANSFORMS_RE, OTHER_EVENTS_RE))
    if named is None or transforms is None or other is None:
        raise ValueError(f"{ACCESS_PAGE} no longer says which action a forwarded event is checked as: its layout "
                         f"changed")
    return {"serviceEvents": {"operation": named.group("operation"), "events": named.group("events"),
                              "transformedBy": {"member": transforms.group("member"),
                                                "values": re.split(r",? or |, ", transforms.group("values"))}},
            "otherEvents": {"operation": other.group("operation")},
            "says": [named.group(0), transforms.group(0), other.group(0)]}


def build(fetch) -> dict:
    page = fetch(PAGE)
    content = text(body(page))
    keys = []
    for member in MEMBERS:
        said = [found.group(0) for found in (pattern.search(content) for pattern in member["says"]) if found]
        if len(said) != len(member["says"]):
            raise ValueError(f"{PAGE} no longer says where {member['operation']}'s {member['member']} carries its "
                             f"keys: its layout changed")
        for key, row in key_rows(page):
            found = member["row"].search(row)
            if found is None:
                continue
            entry = {"key": key, "operation": member["operation"], "member": member["member"]}
            if member["document"]:
                entry["field"] = found.group("field")
            keys.append({**entry, "row": row, "says": said})
    if not keys:
        raise ValueError(f"{PAGE} names no key's member: its layout changed")
    keys += published_keys(fetch(ACCESS_PAGE), fetch(EXAMPLE_PAGE))
    keys += forwarded_keys(fetch(ACCESS_PAGE), fetch(SOURCES_PAGE))
    keys += forwarded_event_keys(fetch(ACCESS_PAGE))
    return {
        "_source": {
            "page": PAGE,
            "pages": list(PAGES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each EventBridge key whose row of the page's table of condition keys names a field of the event, "
                    "read from PutRule's EventPattern (field), or the ARN of the target, read from PutTargets' "
                    "Targets[].Arn, with the row and the page's sentences saying so, copied as they stand; and each "
                    "key the Custom Event Bus's table supplies on PutEvents as a field of the event in words, which "
                    "the example policy for a custom bus conditions PutEvents on, read from the member named as the "
                    "words are, joined, with the row and the example's sentence copied as they stand; and each key "
                    "that table gives the source being forwarded, read on the operations the event sources page and "
                    "the table's page say carry it from the members named as the names it holds are, joined, with "
                    "the row and both sentences copied as they stand; and each key that table gives a forwarded event, "
                    "with the direct publish's value or the member it is read from directly, and what it holds of a "
                    "forwarded event's forms, with its row and the sentence saying so copied as they stand; and the "
                    "action the paragraph below that table says a forwarded event is checked as, for the events it "
                    "names that no subscriber transformed and for any other, with its sentences copied as they stand.",
        },
        "keys": sorted(keys, key=lambda entry: (entry.get("operation") or entry["operations"][0], entry["key"])),
        "forwardedAs": forwarded_as(fetch(ACCESS_PAGE)),
    }


def stale(vendored: dict, page: str, access: str, example: str, sources: str) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    built = build({PAGE: page, ACCESS_PAGE: access, EXAMPLE_PAGE: example, SOURCES_PAGE: sources}.__getitem__)
    return vendored.get("keys") != built["keys"] or vendored.get("forwardedAs") != built["forwardedAs"]


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the page")
    args = parser.parse_args(argv)
    try:
        pages = {url: fetch(url) for url in PAGES}
    except OSError as e:
        print(f"error: could not read the EventBridge user guide ({e})", file=sys.stderr)
        return 2
    if args.verify:
        vendored = json.loads(OUTPUT.read_text(encoding="utf-8"))
        if stale(vendored, *(pages[url] for url in PAGES)):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the EventBridge user guide does: run "
                  f"tools/aws/fetch_eventbridge_conditions.py and then make request-condition-keys-sync",
                  file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the EventBridge user guide")
        return 0
    built = build(pages.__getitem__)
    OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(built['keys'])} keys)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
