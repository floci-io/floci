#!/usr/bin/env python3
"""Vendor what the Amazon SES developer guide says a request creating a replica identity with Deterministic Easy-DKIM
(DEED) needs beside its own action into tools/aws/sources/ses-deed-permissions.json, a source of the IAM authorized
actions table.

The guide's page on DEED gives the command creating a replica identity and what each of its values is:

    To create a replica identity based on a parent identity configured with Easy DKIM, you need to specify the
    parent's domain name, the region where you want to create the replica identity, and the parent's DKIM signing
    region as shown in this example:

    aws sesv2 create-email-identity --email-identity example.com --region us-west-2
        --dkim-signing-attributes '{"DomainSigningAttributesOrigin": "AWS_SES_US_EAST_1"}'

    In the preceding example:
    1. Replace example.com with the parent domain identity being replicated.
    2. Replace us-west-2 with the region where the replica domain identity will be created.
    3. Replace AWS_SES_US_EAST_1 with the parent's DKIM signing region that represents its Easy DKIM signing
       configuration that will be replicated to the replica identity.
       Note: The AWS_SES_ prefix indicates that DKIM was configured for the parent identity by using Easy DKIM, and
       US_EAST_1 is the AWS Region where it was created.

what that request needs:

    To use DEED, you need:
    1. Standard permissions for creating email identities in the replica region.
    2. Permission to replicate the DKIM signing key from the parent region.

and a policy granting the second:

    The following policy allows DKIM signing key replication from a parent identity to specified replica regions:
    {"Effect": "Allow", "Action": "ses:ReplicateEmailIdentityDKIMSigningKey",
     "Resource": "arn:aws:ses:us-east-1:123456789124:identity/example.com",
     "Condition": {"ForAllValues:StringEquals": {"ses:ReplicaRegion": [...]}}}

    https://docs.aws.amazon.com/ses/latest/dg/send-email-authentication-dkim-deed.html

This script copies each of those sentences as it stands, the command with the client, operation and option values it
gives, which of those values each replacement names and what it says the value is, the note's prefix and Region, the
two requirements, and the example policy as its JSON. A page wording any of them otherwise, a replacement naming a value
the command does not give or saying something else of it, or a policy that is not JSON, is refused, so a reworded page
fails rather than giving a permission. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_ses_deed_permissions.py           # rewrite the vendored file from the page
    python3 tools/aws/fetch_ses_deed_permissions.py --verify  # online: the file still says what the page does
"""
from __future__ import annotations

import html
import json
import re
import shlex
import sys
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources

PAGE = "https://docs.aws.amazon.com/ses/latest/dg/send-email-authentication-dkim-deed.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/ses-deed-permissions.json"
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
# What the page says, the fields a refresh compares; the date it was read on is no change.
FIELDS = ("command", "replacements", "note", "requirements", "policy")

COMMAND_RE = re.compile(r"^To create a replica identity based on a parent identity configured with Easy DKIM, you need "
                        r"to specify the parent's domain name, the region where you want to create the replica "
                        r"identity, and the parent's DKIM signing region as shown in this example:$")
PRECEDING_RE = re.compile(r"^In the preceding example:$")
REPLACE_RE = re.compile(r"^Replace (?P<value>\S+) with (?P<means>the .+)\.$")
# What each value of the command is, as the replacements say it.
ROLES = {
    "parentIdentity": re.compile(r"^the parent domain identity being replicated$"),
    "replicaRegion": re.compile(r"^the region where the replica domain identity will be created$"),
    "parentRegion": re.compile(r"^the parent's DKIM signing region that represents its Easy DKIM signing configuration "
                               r"that will be replicated to the replica identity$"),
}
NOTE_RE = re.compile(r"^The (?P<prefix>[A-Z]+(?:_[A-Z]+)*_) prefix indicates that DKIM was configured for the parent "
                     r"identity by using Easy DKIM, and (?P<region>[A-Z0-9]+(?:_[A-Z0-9]+)*) is the AWS Region where it "
                     r"was created\.$")
NEED_RE = re.compile(r"^To use DEED, you need:$")
OWN_RE = re.compile(r"^Standard permissions for creating email identities in the replica region\.$")
REPLICATE_RE = re.compile(r"^Permission to replicate the DKIM signing key from the parent region\.$")
POLICY_RE = re.compile(r"^The following policy allows DKIM signing key replication from a parent identity to specified "
                       r"replica regions:$")


def text(fragment: str) -> str:
    """A fragment of the page as text: tags dropped, spaces collapsed and none left before a stop."""
    plain = re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", " ", fragment))).strip()
    return re.sub(r" ([.,:])", r"\1", plain)


def code(fragment: str) -> str:
    """A code block of the page as the text it shows: its copy button, comments and tags dropped without a space, as a
    replaceable value sits inside a quoted string."""
    shown = re.sub(r'<div class="code-btn-container">.*?</div></div>', "", fragment, flags=re.S)
    shown = re.sub(r"<!--.*?-->", "", shown, flags=re.S)
    return html.unescape(re.sub(r"<[^>]+>", "", shown))


def body(page: str) -> str:
    """The page's main column, its navigation and footer left out."""
    found = re.search(r'<div id="main-col-body">(.*?)<div id="js_error_message"', page, re.S)
    if found is None:
        raise ValueError(f"{PAGE} has no main column: its layout changed")
    return found.group(1)


def paragraphs(page: str) -> list[tuple[int, str]]:
    """Each paragraph of the page as text, with where it ends."""
    return [(found.end(), text(found.group(1))) for found in re.finditer(r"<p>(.*?)</p>", page, re.S)]


def after(page: str, pattern: re.Pattern, what: str) -> tuple[str, int]:
    """The one paragraph of the page matching `pattern`, and where it ends."""
    found = [(paragraph, end) for end, paragraph in paragraphs(page) if pattern.match(paragraph)]
    if len(found) != 1:
        raise ValueError(f"{PAGE} has {len(found)} paragraphs saying {what}, not one: its wording changed")
    return found[0]


def items_after(page: str, at: int, what: str) -> list[str]:
    """The first paragraph of each item of the ordered list right after `at`, as text."""
    found = re.match(r'\s*<div class="orderedlist">\s*<ol>(.*?)</ol>', page[at:], re.S)
    if found is None:
        raise ValueError(f"{PAGE} gives no list after '{what}': its layout changed")
    items = []
    for item in re.findall(r"<li>(.*?)</li>", found.group(1), re.S):
        first = re.search(r"<p>(.*?)</p>", item, re.S)
        if first is None:
            raise ValueError(f"{PAGE} gives an item with no paragraph after '{what}': its layout changed")
        items.append(text(first.group(1)))
    return items


def block_after(page: str, at: int, what: str) -> str:
    """The code block next after `at`, as the text it shows."""
    found = re.search(r'<pre class="programlisting"[^>]*>(.*?)</pre>', page[at:], re.S)
    if found is None:
        raise ValueError(f"{PAGE} gives no code block after '{what}': its layout changed")
    return code(found.group(1))


def command(page: str) -> dict:
    """The command creating a replica identity, with the sentence giving it, its client, its operation and the value
    of each option, an option's JSON as its fields."""
    sentence, end = after(page, COMMAND_RE, "how to create a replica identity")
    words = shlex.split(re.sub(r"\s+", " ", block_after(page, end, sentence)).strip())
    if len(words) < 5 or words[0] != "aws" or len(words[3:]) % 2 or not all(
            option.startswith("--") for option in words[3::2]):
        raise ValueError(f"{PAGE} gives the command {words}, not an AWS CLI call with options and their values: its "
                         f"layout changed")
    options = {}
    for option, value in zip(words[3::2], words[4::2]):
        if option in options:
            raise ValueError(f"{PAGE} gives the option {option} twice in its command")
        options[option] = json.loads(value) if value.startswith("{") else value
    return {"sentence": sentence, "command": " ".join(shlex.quote(word) for word in words), "client": words[1],
            "operation": words[2], "options": options}


def replacements(page: str, given: dict) -> list[dict]:
    """Each replacement the page lists after its command, with the value it names, what it says the value is, the
    role that says, and the option, and field of the option's JSON, of the command giving the value."""
    sentence, end = after(page, PRECEDING_RE, "what each value of its command is")
    found = []
    for item in items_after(page, end, sentence):
        match = REPLACE_RE.match(item)
        if match is None:
            raise ValueError(f"{PAGE} says '{item}' of its command, not a value to replace: its wording changed")
        roles = [role for role, pattern in ROLES.items() if pattern.match(match.group("means"))]
        places = [(option, None) for option, value in given["options"].items() if value == match.group("value")] + [
            (option, field) for option, value in given["options"].items() if isinstance(value, dict)
            for field, inner in value.items() if inner == match.group("value")]
        if len(roles) != 1 or len(places) != 1:
            raise ValueError(f"{PAGE} says '{item}', which names no value of its command once or says something else "
                             f"of it: its wording changed")
        found.append({"sentence": item, "value": match.group("value"), "means": match.group("means"),
                      "role": roles[0], "option": places[0][0], **({"field": places[0][1]} if places[0][1] else {})})
    if sorted(each["role"] for each in found) != sorted(ROLES):
        raise ValueError(f"{PAGE} says {[each['sentence'] for each in found]} of its command, not what each of "
                         f"{sorted(ROLES)} is: its wording changed")
    return found


def note(page: str) -> dict:
    """The note on the parent region's value, with the prefix and the Region it names."""
    found = [{"sentence": paragraph, **match.groupdict()} for _, paragraph in paragraphs(page)
             for match in [NOTE_RE.match(paragraph)] if match]
    if len(found) != 1:
        raise ValueError(f"{PAGE} has {len(found)} notes saying what the parent region's value is made of, not one: "
                         f"its wording changed")
    return found[0]


def requirements(page: str) -> dict:
    """The sentence saying what DEED needs, with its two items: the operation's own permission, and the permission to
    replicate the signing key from the parent region."""
    sentence, end = after(page, NEED_RE, "what DEED needs")
    items = items_after(page, end, sentence)
    if len(items) != 2 or OWN_RE.match(items[0]) is None or REPLICATE_RE.match(items[1]) is None:
        raise ValueError(f"{PAGE} says '{sentence}' and then {items}, not the permission to create the identity and "
                         f"the one to replicate the key: its wording changed")
    return {"sentence": sentence, "items": items}


def policy(page: str) -> dict:
    """The example policy allowing the replication, with the sentence giving it."""
    sentence, end = after(page, POLICY_RE, "what the example policy allows")
    shown = block_after(page, end, sentence)
    try:
        document = json.loads(shown)
    except json.JSONDecodeError as e:
        raise ValueError(f"{PAGE} gives an example policy that is not JSON ({e}): its layout changed") from e
    return {"sentence": sentence, "document": document}


def build(fetch) -> dict:
    page = body(fetch(PAGE))
    given = command(page)
    return {
        "_source": {
            "page": PAGE,
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The sentences of the Amazon SES developer guide's page on Deterministic Easy-DKIM saying how to "
                    "create a replica identity, what each value of its command is, what DEED needs and which policy "
                    "allows the replication, each copied as it stands, with the command's client, operation and "
                    "option values, the option each replacement names, the note's prefix and Region, and the example "
                    "policy as its JSON.",
        },
        "command": given,
        "replacements": replacements(page, given),
        "note": note(page),
        "requirements": requirements(page),
        "policy": policy(page),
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
                                lambda built: f"{len(built['replacements'])} replacements, "
                                              f"{len(built['requirements']['items'])} requirements")


if __name__ == "__main__":
    sys.exit(main())
