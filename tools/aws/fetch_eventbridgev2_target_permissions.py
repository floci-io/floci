#!/usr/bin/env python3
"""Vendor what the EventBridge user guide says a Custom Event Bus subscriber's delivery role needs, and which call each
target gets, and what an identity publishing Avro or Protobuf events needs on the schema registry it names, into
tools/aws/sources/eventbridgev2-target-permissions.json, a source of the IAM tables.

A subscriber delivers to its target, and writes a failed delivery's record to its dead-letter queue, as the role in its
RoleArn, which neither the Service Reference nor botocore says how. The guide's page on targets links a page for each
kind of target, which says what the role needs on it and the call that carries a batch to it:

    The role needs sqs:SendMessage on the queue.
    EventBridge calls SendMessageBatch, so one target call carries up to 10 events, and one queue message carries one
    event.

    https://docs.aws.amazon.com/eventbridge/latest/userguide/eb-custom-bus-target-sqs.html

and its page on subscribers what the role needs on the dead-letter queue:

    sqs:SendMessage on the dead-letter queue in OnFailureConfiguration.Arn.

    https://docs.aws.amazon.com/eventbridge/latest/userguide/eb-custom-bus-subscribers.html

Its page on open formats gives, under a heading for each kind of schema registry ("Deserializing with a Confluent Schema
Registry"), the policy the publishing identity needs for EventBridge to read a schema there:

    https://docs.aws.amazon.com/eventbridge/latest/userguide/eb-custom-bus-open-formats.html

This script reads every page the targets page links, and copies from each its title, every sentence saying what is
needed that names an IAM action, with the actions it names, and every sentence naming the call a delivery makes, with
the operation. From the subscribers page it copies every sentence naming an action on the dead-letter queue, and from the page on
open formats each registry's name with the statements of the policy under its heading. A page on open formats giving no
registry, or one with no policy, a subscribers page giving no such sentence, or a targets page linking no target, is refused, so a reworded page fails
rather than dropping a check. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_eventbridgev2_target_permissions.py           # rewrite the vendored file
    python3 tools/aws/fetch_eventbridgev2_target_permissions.py --verify  # online: the file still says what the
                                                                          # pages do
"""
from __future__ import annotations

import html
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path
from typing import Callable

import vendored_sources
from vendored_sources import fetch_url

GUIDE = "https://docs.aws.amazon.com/eventbridge/latest/userguide/"
TARGETS = GUIDE + "eb-custom-bus-targets.html"
SUBSCRIBERS = GUIDE + "eb-custom-bus-subscribers.html"
OPEN_FORMATS = GUIDE + "eb-custom-bus-open-formats.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/eventbridgev2-target-permissions.json"
FIELDS = ("targets", "deadLetter", "schemaRegistries")

LINK_RE = re.compile(r'href="\./(?P<page>eb-custom-bus-[a-z0-9-]+\.html)"')
TITLE_RE = re.compile(r'<h1 class="topictitle"[^>]*>(?P<title>[^<]*)</h1>')
PRE_RE = re.compile(r"<pre[^>]*>.*?</pre>", re.S)
LISTING_RE = re.compile(r"<pre[^>]*>(?P<listing>.*?)</pre>", re.S)
REGISTRY_RE = re.compile(r"<h2[^>]*>\s*Deserializing with (?:the AWS|an?) (?P<registry>\w+) Schema Registry\s*</h2>"
                         r"(?P<section>.*?)(?=<h2[ >]|\Z)", re.S)
PARAGRAPH_RE = re.compile(r"<p>(?P<paragraph>(?:(?!<p>).)*?)</p>", re.S)
CODE_RE = re.compile(r'<code class="code">(?P<code>[^<]*)</code>')
ACTION_RE = re.compile(r"[a-z0-9-]+:[A-Za-z0-9]+")
# The code of a sentence is marked, so an action or an operation is told from the words around it.
OPEN, CLOSE = "\x00", "\x01"
# A sentence ends at a full stop followed by white space and a capital, which may open code, so
# "OnFailureConfiguration.Arn" stays whole.
SENTENCE_END_RE = re.compile(f"(?<=\\.)\\s+(?={OPEN}?[A-Z])")
MARKED_RE = re.compile(f"{OPEN}(?P<code>[^{CLOSE}]*){CLOSE}")
NEEDS_RE = re.compile(r"\bneeds\b")
CALL_RE = re.compile(f"^(?:EventBridge calls {OPEN}(?P<calls>[A-Z][A-Za-z0-9]*){CLOSE}[ ,]"
                     f"|One {OPEN}(?P<carries>[A-Z][A-Za-z0-9]*){CLOSE} carries )")
DEAD_LETTER_RE = re.compile(r"\bthe dead-letter queue\b")
# A sentence saying which action the role needs on a destination bus by how each event was sent ("The role needs
# events:PutEvents on the destination bus for events that carry a PutEvents envelope, and events:PutRawEvents for events
# published with PutRawEvents.").
BY_EVENT_RE = re.compile(r"^The role needs (?P<carrying>[a-z0-9-]+:[A-Za-z0-9]+) on the destination bus for events "
                         r"that carry an? (?P<carries>[A-Z][A-Za-z0-9]*) envelope, and "
                         r"(?P<publishing>[a-z0-9-]+:[A-Za-z0-9]+) "
                         r"for events published with (?P<published>[A-Z][A-Za-z0-9]*)\s*\.")


def body(page: str) -> str:
    """The page's own content, its navigation and its code listings left out."""
    match = re.search(r'<div id="main-col-body">(?P<body>.*?)(?:<div class="prev-next"|$)', page, re.S)
    return PRE_RE.sub("", match.group("body") if match else page)


def sentences(content: str) -> list[str]:
    """Each sentence of the content's paragraphs as text, its code marked."""
    found = []
    for paragraph in PARAGRAPH_RE.finditer(content):
        marked = CODE_RE.sub(lambda code: f"{OPEN}{code.group('code')}{CLOSE}", paragraph.group("paragraph"))
        flat = " ".join(html.unescape(re.sub(r"<[^>]+>", "", marked)).split())
        found += [each for each in SENTENCE_END_RE.split(flat) if each]
    return found


def plain(sentence: str) -> str:
    return sentence.replace(OPEN, "").replace(CLOSE, "")


def actions(sentence: str) -> list[str]:
    """The IAM actions a sentence names as code, in its order."""
    return [code for code in MARKED_RE.findall(sentence) if ACTION_RE.fullmatch(code)]


def target(url: str, page: str) -> dict:
    """What a target's page says: its title, each sentence saying what is needed that names an action, and each
    naming the call a delivery makes."""
    title = TITLE_RE.search(page)
    if title is None:
        raise ValueError(f"{url} has no title: its layout changed")
    grants, calls, by_event = [], [], []
    for sentence in sentences(body(page)):
        if NEEDS_RE.search(sentence) and actions(sentence):
            grants.append({"sentence": plain(sentence), "actions": actions(sentence)})
        event = BY_EVENT_RE.match(plain(sentence))
        if event is not None:
            by_event += [{"carries": event.group("carries"), "action": event.group("carrying")},
                         {"publishedWith": event.group("published"), "action": event.group("publishing")}]
        call = CALL_RE.match(sentence)
        if call is not None:
            calls.append({"sentence": plain(sentence), "operation": call.group("calls") or call.group("carries")})
    return {"page": url, "title": " ".join(html.unescape(title.group("title")).split()), "grants": grants,
            "calls": calls, **({"byEvent": by_event} if by_event else {})}


def dead_letter(page: str) -> list[dict]:
    """Each sentence of the subscribers page naming an action on the dead-letter queue, with the actions."""
    found = [{"sentence": plain(sentence), "actions": actions(sentence)} for sentence in sentences(body(page))
             if DEAD_LETTER_RE.search(sentence) and actions(sentence)]
    if not found:
        raise ValueError(f"{SUBSCRIBERS} names no action on the dead-letter queue: its wording changed")
    return found


def _strings(value: object) -> list[str]:
    return [value] if isinstance(value, str) else list(value or [])


def schema_registries(page: str) -> list[dict]:
    """Each kind of schema registry the page on open formats has a heading for, with the statements of the policies
    under it: the actions, resources and conditions each names."""
    found = []
    for section in REGISTRY_RE.finditer(page):
        listings = [html.unescape(re.sub(r"<[^>]+>", "", listing.group("listing"))).strip()
                    for listing in LISTING_RE.finditer(section.group("section"))]
        statements = [{"actions": _strings(statement.get("Action")), "resources": _strings(statement.get("Resource")),
                       "conditions": statement.get("Condition") or {}}
                      for listing in listings if listing.startswith("{") and '"Statement"' in listing
                      for statement in json.loads(listing)["Statement"]]
        if not statements:
            raise ValueError(f"{OPEN_FORMATS} gives no policy for a {section.group('registry')} registry: its layout "
                             f"changed")
        found.append({"page": OPEN_FORMATS, "registry": section.group("registry"), "statements": statements})
    if not found:
        raise ValueError(f"{OPEN_FORMATS} has no heading for a schema registry: its layout changed")
    return found


def linked(page: str) -> list[str]:
    """The pages the targets page links, in its order, each once."""
    pages = list(dict.fromkeys(GUIDE + link.group("page") for link in LINK_RE.finditer(body(page))))
    pages = [url for url in pages if url != TARGETS]
    if not pages:
        raise ValueError(f"{TARGETS} links no target's page: its layout changed")
    return pages


def read_all(fetch: Callable[[str], str]) -> dict[str, str]:
    """The targets page, every page it links, the subscribers page and the one on open formats, by URL."""
    read = {TARGETS: fetch(TARGETS)}
    for url in linked(read[TARGETS]):
        read[url] = fetch(url)
    read[SUBSCRIBERS] = fetch(SUBSCRIBERS)
    read[OPEN_FORMATS] = fetch(OPEN_FORMATS)
    return read


def build(fetch: Callable[[str], str]) -> dict:
    pages = linked(fetch(TARGETS))
    return {
        "_source": {
            "pages": [TARGETS, *pages, SUBSCRIBERS, OPEN_FORMATS],
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each page the EventBridge user guide's targets page links, with its title, every sentence saying "
                    "what is needed that names an IAM action, with those actions, and every sentence naming the call "
                    "a delivery makes, with the operation, and the action a bus needs by how each event was sent; "
                    "and every sentence of the subscribers page naming an "
                    "action on the dead-letter queue; and each kind of schema registry the page on open formats "
                    "has a heading for, with the statements of the policy the publishing identity needs.",
        },
        "targets": [target(url, fetch(url)) for url in pages],
        "deadLetter": dead_letter(fetch(SUBSCRIBERS)),
        "schemaRegistries": schema_registries(fetch(OPEN_FORMATS)),
    }


def stale(vendored: dict, fetch: Callable[[str], str] = fetch_url) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(read_all(fetch).__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, read_all, FIELDS, fetch, build,
                                "the EventBridge user guide", "iam-authorized-actions-sync",
                                lambda built: f"{len(built['targets'])} target pages, "
                                              f"{sum(len(each['calls']) for each in built['targets'])} calls")


if __name__ == "__main__":
    sys.exit(main())
