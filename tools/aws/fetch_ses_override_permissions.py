#!/usr/bin/env python3
"""Vendor what the Amazon SES developer guide says a send request carrying a configuration override needs beside its own
action into tools/aws/sources/ses-override-permissions.json, a source of the IAM authorized actions table.

The guide's page on configuration overrides says where a request carries one, what each of its members is, and which
settings each category holds:

    You specify them in the ConfigurationOverrides parameter of the SendEmail and SendBulkEmail operations.

    Each member of the ConfigurationOverrides parameter is a category of settings that you can override.

    Category    Settings that you can override
    Tracking    Open and click tracking for the messages in the request, through the OpenTrackingEnabled and
                ClickTrackingEnabled settings.

what a request carrying a category's override needs:

    A request that contains a Tracking override requires both of the following:
    - Permission to send the email, such as ses:SendEmail or ses:SendBulkEmail on the identity and configuration set
      that the request uses.
    - Permission for the ses:ApplyTrackingConfigurationOverrides action. This action has no SES resource of its own,
      so you must grant it on "Resource": "*".

and the keys that action is checked with:

    To allow some tracking overrides but not others, use the following condition keys with the
    ses:ApplyTrackingConfigurationOverrides action. Each key carries the value that the request supplied.
    - ses:OpenTrackingEnabled
    - ses:ClickTrackingEnabled

    https://docs.aws.amazon.com/ses/latest/dg/configuration-overrides.html

This script copies each of those sentences as it stands, with the parameter, operations, category, settings, actions and
keys it names, and each row of the categories table. A page wording any of them otherwise, a list item of a requirement
saying something else, or a table with other columns, is refused, so a reworded page fails rather than giving a
permission. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_ses_override_permissions.py           # rewrite the vendored file from the page
    python3 tools/aws/fetch_ses_override_permissions.py --verify  # online: the file still says what the page does
"""
from __future__ import annotations

import html
import re
import sys
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources

PAGE = "https://docs.aws.amazon.com/ses/latest/dg/configuration-overrides.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/ses-override-permissions.json"
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
# What the page says, the fields a refresh compares; the date it was read on is no change.
FIELDS = ("parameter", "members", "categories", "requirements", "conditionKeys")
COLUMNS = ["Category", "Settings that you can override"]

NAME = r"[A-Z][A-Za-z]+"
ACTION = r"[a-z0-9-]+:[A-Z][A-Za-z]+"
# A list of names as the page writes one: "A", "A and B", "A, B, and C".
NAMES = rf"{NAME}(?:(?:, | and |, and ){NAME})*"
ACTIONS = rf"{ACTION}(?:(?:, | or |, or ){ACTION})*"
PARAMETER_RE = re.compile(rf"^You specify them in the (?P<parameter>{NAME}) parameter of the (?P<operations>{NAMES}) "
                          rf"operations\.$")
MEMBERS_RE = re.compile(rf"^Each member of the (?P<parameter>{NAME}) parameter is a category of settings that you can "
                        rf"override\.$")
SETTINGS_RE = re.compile(rf"^.*, through the (?P<settings>{NAMES}) settings\.$")
REQUIRES_RE = re.compile(rf"^A request that contains an? (?P<category>{NAME}) override requires both of the following:$")
# What a send's own permission is granted on, "the identity and configuration set": each resource type, its words
# joined by a hyphen as the Service Reference spells a type ("configuration set", `configuration-set`).
THINGS = r"[a-z]+(?: [a-z]+)*"
OWN_RE = re.compile(rf"^Permission to send the email, such as (?P<actions>{ACTIONS}) on the (?P<on>{THINGS} and "
                    rf"{THINGS}) that the request uses\.$")
ANYWHERE_RE = re.compile(rf"^Permission for the (?P<action>{ACTION}) action\. This action has no [A-Z]+ resource of its "
                         rf'own, so you must grant it on "Resource": "\*"\.$')
KEYS_RE = re.compile(rf"^(?:.*, )?use the following condition keys with the (?P<action>{ACTION}) action\. Each key "
                     rf"carries the value that the request supplied\.$")
KEY_RE = re.compile(rf"^{ACTION}$")


def text(fragment: str) -> str:
    """A fragment of the page as text: tags dropped, spaces collapsed and none left before a stop."""
    plain = re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", " ", fragment))).strip()
    return re.sub(r" ([.,:])", r"\1", plain)


def sentences(paragraph: str) -> list[str]:
    """A paragraph's sentences, split after a stop or a colon that ends one."""
    return [each for each in re.split(r"(?<=[.:])\s+(?=[A-Z])", paragraph) if each]


def names(written: str) -> list[str]:
    """The names of a list as the page writes one."""
    return [each for each in re.split(r", and |, or |, | and | or ", written) if each]


def body(page: str) -> str:
    """The page's main column, its navigation and footer left out."""
    found = re.search(r'<div id="main-col-body">(.*?)<div id="js_error_message"', page, re.S)
    if found is None:
        raise ValueError(f"{PAGE} has no main column: its layout changed")
    return found.group(1)


def paragraphs(page: str) -> list[tuple[int, str]]:
    """Each paragraph of the page as text, with where it ends."""
    return [(found.end(), text(found.group(1))) for found in re.finditer(r"<p>(.*?)</p>", page, re.S)]


def items_after(page: str, at: int, what: str) -> list[str]:
    """The items of the list right after `at`, as text, each its whole item."""
    found = re.match(r'\s*<div class="itemizedlist">\s*<ul class="itemizedlist">(.*?)</ul>', page[at:], re.S)
    if found is None:
        raise ValueError(f"{PAGE} gives no list after '{what}': its layout changed")
    return [text(item) for item in re.findall(r'<li class="listitem">(.*?)</li>', found.group(1), re.S)]


def one(page: str, pattern: re.Pattern, what: str) -> dict:
    """The one sentence of the page matching `pattern`, with what it names."""
    found = [(sentence, match) for _, paragraph in paragraphs(page) for sentence in sentences(paragraph)
             for match in [pattern.match(sentence)] if match]
    if len(found) != 1:
        raise ValueError(f"{PAGE} has {len(found)} sentences saying {what}, not one: its wording changed")
    return {"sentence": found[0][0], **found[0][1].groupdict()}


def categories(page: str) -> list[dict]:
    """Each row of the categories table: the category, the settings it holds, and its words."""
    rows = []
    for table in re.findall(r"<table\b[^>]*>(.*?)</table>", page, re.S):
        heads = [text(cell) for cell in re.findall(r"<th\b[^>]*>(.*?)</th>", table, re.S)]
        if heads != COLUMNS:
            continue
        for row in re.findall(r"<tr>(.*?)</tr>", table, re.S):
            cells = [text(cell) for cell in re.findall(r"<td\b[^>]*>(.*?)</td>", row, re.S)]
            if not cells:
                continue
            settings = SETTINGS_RE.match(cells[1]) if len(cells) == 2 else None
            if settings is None or not re.fullmatch(NAME, cells[0]):
                raise ValueError(f"{PAGE} gives the category row {cells}, which names no settings as the page did: "
                                 f"its wording changed")
            rows.append({"category": cells[0], "words": cells[1], "settings": names(settings.group("settings"))})
    if not rows:
        raise ValueError(f"{PAGE} has no table of {COLUMNS}: its layout changed")
    return rows


def requirements(page: str) -> list[dict]:
    """Each sentence saying what a request containing a category's override requires, with the category, the actions
    its first item names as the send's own, the resource types it says each is granted on, what the request uses
    (`on`), and the action its second names, granted on any resource."""
    found = []
    for end, paragraph in paragraphs(page):
        last = sentences(paragraph)[-1] if paragraph else ""
        match = REQUIRES_RE.match(last)
        if match is None:
            continue
        items = items_after(page, end, last)
        own = [OWN_RE.match(item) for item in items]
        anywhere = [ANYWHERE_RE.match(item) for item in items]
        if len(items) != 2 or own[0] is None or anywhere[1] is None:
            raise ValueError(f"{PAGE} says '{last}' and then {items}, not the send's own permission and one action "
                             f"granted on any resource: its wording changed")
        found.append({"sentence": last, "category": match.group("category"), "items": items,
                      "own": names(own[0].group("actions")),
                      "on": ["-".join(thing.split()) for thing in own[0].group("on").split(" and ")],
                      "action": anywhere[1].group("action")})
    if not found:
        raise ValueError(f"{PAGE} says no request containing an override requires an action: its wording changed")
    return found


def condition_keys(page: str) -> list[dict]:
    """Each sentence naming the condition keys an action is checked with, with the action and the keys its list
    names."""
    found = []
    for end, paragraph in paragraphs(page):
        last = sentences(paragraph)[-1] if paragraph else ""
        match = KEYS_RE.match(paragraph)
        if match is None:
            continue
        keys = items_after(page, end, last)
        if not keys or not all(KEY_RE.match(key) for key in keys):
            raise ValueError(f"{PAGE} says '{paragraph}' and then {keys}, not condition keys: its wording changed")
        found.append({"sentence": paragraph, "action": match.group("action"), "keys": keys})
    if not found:
        raise ValueError(f"{PAGE} names no condition keys of an override's action: its wording changed")
    return found


def build(fetch) -> dict:
    page = body(fetch(PAGE))
    parameter = one(page, PARAMETER_RE, "where a request carries overrides")
    return {
        "_source": {
            "page": PAGE,
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The sentences of the Amazon SES developer guide's page on configuration overrides saying where a "
                    "send request carries them, what each of their members is, what a request containing one requires "
                    "beside its own action and the condition keys that action is checked with, each copied as it "
                    "stands with the names it gives; and each row of its categories table, with the settings it "
                    "names.",
        },
        "parameter": {**parameter, "operations": names(parameter["operations"])},
        "members": one(page, MEMBERS_RE, "what each member of the overrides parameter is"),
        "categories": categories(page),
        "requirements": requirements(page),
        "conditionKeys": condition_keys(page),
    }


def fetch_url(url: str) -> str:
    request = urllib.request.Request(url, headers={"User-Agent": "floci-tools"})
    with urllib.request.urlopen(request, timeout=60) as response:
        return response.read().decode("utf-8")


def stale(vendored: dict, fetch=fetch_url) -> bool:
    """Whether the page now gives something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(fetch), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, (PAGE,), FIELDS, fetch, build,
                                "the Amazon SES developer guide", "iam-authorized-actions-sync",
                                lambda built: f"{len(built['requirements'])} requirements, "
                                              f"{len(built['conditionKeys'])} condition key lists")


if __name__ == "__main__":
    sys.exit(main())
