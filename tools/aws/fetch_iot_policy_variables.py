#!/usr/bin/env python3
"""Vendor the policy variables AWS IoT Core gives a connection, with what AWS's pages say each holds, into
tools/aws/sources/iot-policy-variables.json, the source of regen_iot_policy_variables.py.

AWS IoT Core evaluates a device's policies against the connection, and its developer guide lists the variables it
defines for one:

    AWS IoT Core defines the following basic policy variables:
      aws:SourceIp: The IP address of the client connected to the AWS IoT Core message broker.
      iot:ClientId: The client ID used to connect to the AWS IoT Core message broker.
      iot:DomainName: The domain name of the client connected to AWS IoT Core.
    https://docs.aws.amazon.com/iot/latest/developerguide/basic-policy-variables.html

    The following thing policy variables are available:
      iot:Connection.Thing.ThingName ... iot:Connection.Thing.IsAttached ... This variable has values true or false
      indicating that the connecting thing is attached to the certificate or Amazon Cognito identity in the registry
      using AttachThingPrincipal API. Thing name is taken as client Id.
    ... the value of clientId in the MQTT connect message or the TLS connection must exactly match the thing name.
    https://docs.aws.amazon.com/iot/latest/developerguide/thing-policy-variables.html

Other pages say where a connection carries those values. The custom authentication page gives the fields of the
connection an authorizer is invoked with ("The example JSON object contains all of the possible fields"), the
`protocolData` of its event, each with its comment ("serverName": "serverName" // The server name indication (SNI)
host_name string.); the domain configuration page says the server name a client passes is the domain name ("They also
must pass a server name that is identical to the domain name that you specify in the domain configuration"); and the
page on describing things names the call that reads a thing's registry information ("thing registry information
(including attributes, thing types, and group memberships) by calling DescribeThing and ListThingGroupsForThing").

    https://docs.aws.amazon.com/iot/latest/developerguide/custom-auth-lambda.html
    https://docs.aws.amazon.com/iot/latest/developerguide/iot-domain-configuration-what-is.html
    https://docs.aws.amazon.com/iot/latest/developerguide/search-things.html

This script copies each variable with its description as it stands; the operation IsAttached's description names;
the field the thing page names the thing by; each field of the event's `protocolData` with its comment; the
operation the describing-things page names for a thing's attributes and type; and, for the variable whose
description is the domain name the domain configuration page speaks of, that page's sentence with the event field
whose comment is of the server name it speaks of. A page whose list or sentence is gone or reworded is refused, so a
reworded page fails rather than giving a variable. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_iot_policy_variables.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_iot_policy_variables.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import argparse
import html
import json
import re
import sys
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

GUIDE = "https://docs.aws.amazon.com/iot/latest/developerguide/"
BASIC_PAGE = GUIDE + "basic-policy-variables.html"
THING_PAGE = GUIDE + "thing-policy-variables.html"
EVENT_PAGE = GUIDE + "custom-auth-lambda.html"
DOMAIN_PAGE = GUIDE + "iot-domain-configuration-what-is.html"
REGISTRY_PAGE = GUIDE + "search-things.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/iot-policy-variables.json"

BASIC_INTRO = "AWS IoT Core defines the following basic policy variables:"
THING_INTRO = "The following thing policy variables are available:"
EVENT_INTRO = "When AWS IoT Core invokes your authorizer"

PARAGRAPH_RE = re.compile(r"<p>(.*?)</p>", re.S)
LIST_RE = re.compile(r'\s*<div class="itemizedlist">\s*<ul class="itemizedlist">(.*?)</ul>', re.S)
ITEM_RE = re.compile(r'<li class="listitem">(.*?)</li>', re.S)
CODE_RE = re.compile(r'^<code class="code">(?P<name>[a-z]+:[A-Za-z.]+)(?:\[<code class="replaceable">'
                     r'(?P<replaceable>[A-Za-z]+)</code>\])?</code>')
BASIC_ITEM_RE = re.compile(r'^<code class="code">(?P<name>[a-z]+:[A-Za-z]+)</code>:\s*(?P<row>.*)$', re.S)
ATTACHED_RE = re.compile(r"\bindicating that the connecting thing is attached to the certificate or Amazon Cognito "
                         r"identity in the registry using (?P<operation>[A-Z][A-Za-z]+) API\. Thing name is taken as "
                         r"client Id\.")
THING_NAME_RE = re.compile(r'\bthe value of <code class="code">(?P<field>[A-Za-z]+)</code> in the MQTT connect message '
                           r"or the TLS connection must exactly match the thing name\.")
REGISTRY_RE = re.compile(r"\bthing registry information \(including attributes, thing types, and group memberships\) "
                         r"by calling (?P<operation>[A-Z][A-Za-z]+) and [A-Z][A-Za-z]+ APIs\b")
DOMAIN_RE = re.compile(r"\bThey also must pass a (?P<field>server name) that is identical to the (?P<variable>domain "
                       r"name) that you specify in the domain configuration\.")
PRE_RE = re.compile(r'<pre class="programlisting">.*?<code class="json ">(.*?)</code></pre>', re.S)
FIELD_RE = re.compile(r'^\s*"(?P<name>[^"]+)"\s*:\s*(?P<value>.*?)\s*(?://\s*(?P<comment>.*))?$')


def text(fragment: str) -> str:
    """A fragment of a page as text: inline markup dropped, other tags read as a space, spaces collapsed."""
    inline = re.sub(r"</?(?:a|b|code|em|i|span|strong|awsui-icon)\b[^>]*>", "", fragment)
    return re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", " ", inline))).strip()


def squeezed(fragment: str) -> str:
    """A fragment of markup with its runs of white space read as one space, its tags kept."""
    return re.sub(r"\s+", " ", fragment).strip()


def list_after(page: str, url: str, intro: str) -> list[str]:
    """The items of the list right after the paragraph of the given words, as markup."""
    for paragraph in PARAGRAPH_RE.finditer(page):
        if text(paragraph.group(1)) != intro:
            continue
        listed = LIST_RE.match(page, paragraph.end())
        if listed is None or "<ul" in listed.group(1):
            raise ValueError(f"{url} gives no list right after '{intro}': its layout changed")
        found = ITEM_RE.findall(listed.group(1))
        if len(found) != len(re.findall(r"<li\b", listed.group(1))):
            raise ValueError(f"{url} lists an item after '{intro}' in other markup: its layout changed")
        return found
    raise ValueError(f"{url} has no paragraph saying '{intro}': it was reworded")


def basic_variables(page: str) -> list[dict]:
    """Each basic policy variable with its description, as the list gives them."""
    variables = []
    for item in list_after(page, BASIC_PAGE, BASIC_INTRO):
        paragraphs = PARAGRAPH_RE.findall(item)
        named = BASIC_ITEM_RE.match(squeezed(paragraphs[0])) if len(paragraphs) == 1 else None
        if named is None:
            raise ValueError(f"{BASIC_PAGE} lists a basic policy variable in another form: its layout changed")
        variables.append({"variable": named.group("name"), "row": text(named.group("row"))})
    return variables


def thing_variables(page: str) -> list[dict]:
    """Each thing policy variable with its description, the name standing for a part of it, and the operation
    IsAttached's description names."""
    variables = []
    for item in list_after(page, THING_PAGE, THING_INTRO):
        paragraphs = PARAGRAPH_RE.findall(item)
        named = CODE_RE.match(squeezed(paragraphs[0])) if len(paragraphs) == 2 else None
        if named is None:
            raise ValueError(f"{THING_PAGE} lists a thing policy variable in another form: its layout changed")
        entry = {"variable": named.group("name") + (f"[{named.group('replaceable')}]" if named.group("replaceable")
                                                    else ""),
                 "row": text(paragraphs[1])}
        if named.group("replaceable"):
            entry["replaceable"] = named.group("replaceable")
        attached = ATTACHED_RE.search(entry["row"])
        if attached:
            entry["operation"] = attached.group("operation")
        variables.append(entry)
    if sum("operation" in entry for entry in variables) != 1:
        raise ValueError(f"{THING_PAGE} no longer says which call attaches a thing to its principal: it was reworded")
    return variables


def sentence_in(page: str, url: str, pattern: re.Pattern, what: str) -> tuple[str, re.Match]:
    """The paragraph matching the pattern, as text, with the match, read from the paragraph's markup for a pattern
    naming markup and from its text otherwise."""
    for paragraph in PARAGRAPH_RE.finditer(page):
        markup = squeezed(paragraph.group(1))
        found = pattern.search(markup) if "<code" in pattern.pattern else pattern.search(text(markup))
        if found:
            return text(markup), found
    raise ValueError(f"{url} no longer says {what}: it was reworded")


def event_fields(page: str) -> list[dict]:
    """Each field of the authorizer event's `protocolData`, by its dotted path, with its comment where it has one."""
    if EVENT_INTRO not in text(page):
        raise ValueError(f"{EVENT_PAGE} no longer introduces the authorizer's event: it was reworded")
    for block in PRE_RE.findall(page):
        lines = html.unescape(re.sub(r"<[^>]+>", "", block)).splitlines()
        if not any('"protocolData"' in line for line in lines):
            continue
        path, fields = [], []
        for line in lines:
            if line.strip().startswith("}"):
                path = path[:-1]
                continue
            field = FIELD_RE.match(line)
            if field is None:
                continue
            if field.group("value").startswith("{"):
                path.append(field.group("name"))
            elif path[:1] == ["protocolData"] and re.fullmatch(r"[A-Za-z]+", field.group("name")):
                entry = {"field": ".".join(path[1:] + [field.group("name")])}
                if field.group("comment"):
                    entry["comment"] = field.group("comment").strip()
                fields.append(entry)
        if fields:
            return fields
    raise ValueError(f"{EVENT_PAGE} gives no protocolData fields in its event: its layout changed")


def build(fetch) -> dict:
    basic = basic_variables(fetch(BASIC_PAGE))
    thing_page = fetch(THING_PAGE)
    things = thing_variables(thing_page)
    thing_sentence, thing_name = sentence_in(thing_page, THING_PAGE, THING_NAME_RE,
                                             "which value of the connection the thing name is")
    registry_sentence, registry = sentence_in(fetch(REGISTRY_PAGE), REGISTRY_PAGE, REGISTRY_RE,
                                              "which call reads a thing's attributes and type")
    fields = event_fields(fetch(EVENT_PAGE))
    domain_sentence, domain = sentence_in(fetch(DOMAIN_PAGE), DOMAIN_PAGE, DOMAIN_RE,
                                          "that the server name a client passes is the domain name")
    described = [entry for entry in basic if entry["row"].startswith(f"The {domain.group('variable')} ")]
    served = [entry for entry in fields if entry.get("comment", "").startswith(f"The {domain.group('field')} ")]
    if len(described) != 1 or len(served) != 1:
        raise ValueError(f"{DOMAIN_PAGE}'s sentence on the {domain.group('variable')} names no one variable and one "
                         f"field of the event: a page was reworded")
    described[0]["sentence"] = domain_sentence
    described[0]["field"] = served[0]["field"]
    return {
        "_source": {
            "pages": [BASIC_PAGE, THING_PAGE, EVENT_PAGE, DOMAIN_PAGE, REGISTRY_PAGE],
            "fetcher": "tools/aws/fetch_iot_policy_variables.py",
            "retrieved": datetime.now(timezone.utc).date().isoformat(),
            "note": "Each policy variable AWS IoT Core defines for a connection, with its description as it stands; "
                    "the operation IsAttached's description names; the field of the connection the thing page names "
                    "the thing by; each field of the custom authorizer's event protocolData with its comment; the "
                    "operation the describing-things page reads a thing's attributes and type with; and, on the "
                    "variable the domain configuration page's sentence is of, that sentence and the event field it "
                    "names, all copied as the pages give them.",
        },
        "basic": basic,
        "thing": things,
        "thingName": {"sentence": thing_sentence, "field": thing_name.group("field")},
        "registry": {"sentence": registry_sentence, "operation": registry.group("operation")},
        "event": fields,
    }


def fetch_url(url: str) -> str:
    request = urllib.request.Request(url, headers={"User-Agent": "floci-tools"})
    with urllib.request.urlopen(request, timeout=60) as response:
        return response.read().decode("utf-8")


def stale(vendored: dict, built: dict) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    return any(vendored.get(key) != built[key] for key in built if key != "_source")


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the pages")
    args = parser.parse_args(argv)
    try:
        built = build(fetch)
    except OSError as e:
        print(f"error: could not read a page ({e})", file=sys.stderr)
        return 2
    except (ValueError, KeyError, IndexError) as e:
        print(f"error: {e}", file=sys.stderr)
        return 1
    if args.verify:
        vendored = json.loads(OUTPUT.read_text(encoding="utf-8"))
        if stale(vendored, built):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the pages do: run "
                  f"tools/aws/fetch_iot_policy_variables.py and then make iot-policy-variables-sync", file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches its pages")
        return 0
    OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(built['basic'])} basic and {len(built['thing'])} thing "
          f"variables, {len(built['event'])} event fields)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
