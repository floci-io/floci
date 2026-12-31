#!/usr/bin/env python3
"""Vendor which request member each Amazon SES Mail Manager condition key is read from into
tools/aws/sources/ses-mail-manager-condition-keys.json, a source of the request condition key table.

AWS's Service Reference gives CreateIngressPoint and UpdateIngressPoint the keys `ses:MailManagerTrafficPolicyArn` and
`ses:MailManagerRuleSetArn`, typed as ARNs, and the ingress point resource type `ses:MailManagerIngressPointType`,
without saying where a request carries them, and no member of a request is named as a key is. SES's developer guide,
in its section on receiving and routing email, pairs each key with the words of what it restricts, in the paragraph
on the permission an operation needs:
    The principal that creates the ingress endpoint needs ses:CreateIngressPoint permission for the ingress point
    resource. You can restrict the selected type, traffic policy, and rule set with the
    ses:MailManagerIngressPointType, ses:MailManagerTrafficPolicyArn, and ses:MailManagerRuleSetArn condition keys.
    https://docs.aws.amazon.com/ses/latest/dg/eb-ingress.html
and gives each key a value in the page's example policy for that operation ("ses:MailManagerIngressPointType":
"OPEN"). The Mail Manager API reference gives each operation's request the resource of those words by its ID, or the
member the last of them names:
    TrafficPolicyId  The identifier of an existing traffic policy that you attach to an ingress endpoint resource.
    Type             The type of the ingress endpoint to create.  Valid Values: OPEN | AUTH | MTLS
    https://docs.aws.amazon.com/sesmailmanager/latest/APIReference/API_CreateIngressPoint.html
and the Service Reference gives the resource type whose ARN ends in that ID:
    mailmanager-traffic-policy  arn:${Partition}:ses:${Region}:${Account}:mailmanager-traffic-policy/${TrafficPolicyId}
    https://servicereference.us-east-1.amazonaws.com/v1/ses/ses.json

This script reads every page the guide's table of contents lists in that section and copies, for each key a
paragraph of that form pairs with its words, the paragraph, the key's value in the page's example policy for the
paragraph's operation, and each operation of the Mail Manager SDK client the Service Reference authorizes as an action
taking the key, on the action or on a resource type it acts on, whose request the API reference gives a member of
those words, with that member's sentence. For a key the Service Reference types as an ARN that is the one member
given as "The identifier of an existing <words>", with the resource type whose ARN ends in that member; for any other
key, the one member named as the last of its words, letter case aside, whose valid values hold the example value. A
paragraph whose words and keys do not pair one to one, a key with no example value, a paragraph's own operation whose
request has no member for one of its keys, or a key read from two members is refused as a changed layout. Nothing in
the output is written by hand; regen_request_condition_keys.py reads it to read each key from that member in those
operations, a key typed as an ARN as the ARN of the resource of the ID it holds.

Run from anywhere in the repo:
    python3 tools/aws/fetch_ses_mail_manager_conditions.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_ses_mail_manager_conditions.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import html
import json
import re
import sys
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_eks_conditions import fetch_url

GUIDE = "https://docs.aws.amazon.com/ses/latest/dg/"
CONTENTS = GUIDE + "toc-contents.json"
# The guide's section on receiving and routing email, whose pages give Mail Manager's permissions.
SECTION = "eb.html"
REFERENCE = "https://servicereference.us-east-1.amazonaws.com/v1/ses/ses.json"
API = "https://docs.aws.amazon.com/sesmailmanager/latest/APIReference/API_{}.html"
# The SDK client whose operations the API reference gives, as the Service Reference names it.
CLIENT = "mailmanager"
PAGES = (CONTENTS, REFERENCE)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/ses-mail-manager-condition-keys.json"
# What --verify compares, the file's date aside.
FIELDS = ("keys",)

# A paragraph naming the permission an operation needs, then pairing what it restricts with the keys restricting it.
PARAGRAPH_RE = re.compile(r"\bneeds (?P<action>ses:[A-Za-z]+) permission\b.*?\bYou can restrict the (?P<words>.+?) "
                          r"with the (?P<keys>ses:[A-Za-z]+(?:(?:,| and|, and) ses:[A-Za-z]+)*) condition keys?\.")
LIST_RE = re.compile(r",? and |, ")
KEY_RE = re.compile(r"^ses:[A-Za-z]+$")
# Each request member of an API reference page, by the reference's prefix, the operation and the name it gives, with
# what it says of it.
PARAMETER = r'<dt id="{}-(?P<operation>[A-Za-z]+)-request-(?P<name>[A-Za-z]+)">.*?</dt>\s*<dd>(?P<said>.*?)</dd>'
VALUES_RE = re.compile(r"^Valid Values: (?P<values>.+)$")
ARN_TYPES = {"ARN", "ArrayOfARN"}


def text(fragment: str) -> str:
    """A fragment of a page as text, spaces collapsed."""
    return re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", "", fragment))).strip()


def section_pages(contents: str) -> list[str]:
    """Every page the guide's table of contents lists in its section on receiving and routing email, in order."""
    def find(node):
        if isinstance(node, list):
            return next((found for child in node if (found := find(child)) is not None), None)
        if isinstance(node, dict):
            return node if node.get("href") == SECTION else find(node.get("contents") or [])
        return None

    def pages(node):
        yield from [node["href"]] if node.get("href") else []
        for child in node.get("contents") or []:
            yield from pages(child)

    section = find(json.loads(contents))
    if section is None:
        raise ValueError(f"{CONTENTS} lists no {SECTION}: its layout changed")
    return [GUIDE + page for page in pages(section)]


def example_values(page: str, action: str) -> dict[str, str]:
    """Each key's value in the page's example policies' statements allowing `action`."""
    values = {}
    for block in re.findall(r"<pre[^>]*>(.*?)</pre>", page, re.S):
        try:
            policy = json.loads(html.unescape(re.sub(r"<[^>]+>", "", block)))
        except ValueError:
            continue
        statements = policy.get("Statement") if isinstance(policy, dict) else None
        for statement in statements if isinstance(statements, list) else []:
            if not isinstance(statement, dict) or statement.get("Action") != action:
                continue
            for operator in (statement.get("Condition") or {}).values():
                values.update({key: value for key, value in operator.items() if isinstance(value, str)})
    return values


def paragraphs(page: str) -> list[dict]:
    """Each paragraph of a guide page pairing what an operation's permission restricts with keys, with each key's
    words and its value in the page's example policy for the operation."""
    found = []
    for paragraph in re.findall(r"<p>(.*?)</p>", page, re.S):
        said = text(paragraph)
        match = PARAGRAPH_RE.search(said)
        if match is None:
            continue
        words, keys = LIST_RE.split(match.group("words")), LIST_RE.split(match.group("keys"))
        if len(words) != len(keys) or not all(KEY_RE.match(key) for key in keys):
            raise ValueError(f"the guide pairs '{match.group('words')}' with '{match.group('keys')}', not one key "
                             f"to each: its layout changed")
        examples = example_values(page, match.group("action"))
        for key, word in zip(keys, words):
            if key not in examples:
                raise ValueError(f"the guide's example policy for {match.group('action')} gives {key} no value: its "
                                 f"layout changed")
        found.append({"action": match.group("action").split(":", 1)[1], "paragraph": said,
                      "keys": [{"key": key, "words": word, "example": examples[key]} for key, word in zip(keys, words)]})
    return found


def parameters(page: str, prefix: str = "sesmailmanager") -> dict[str, dict]:
    """Each request member of an API reference page whose ids start with `prefix`, by name: its first sentence and its
    valid values."""
    found = {}
    for match in re.finditer(PARAMETER.format(re.escape(prefix)), page, re.S):
        said = [text(part) for part in re.findall(r"<p>(.*?)</p>", match.group("said"), re.S)]
        values = next((VALUES_RE.match(part).group("values") for part in said if VALUES_RE.match(part)), None)
        found[match.group("name")] = {"sentence": said[0] if said else "",
                                      "values": [value.strip() for value in values.split("|")] if values else []}
    return found


def taking(reference: dict) -> dict[str, list[str]]:
    """Each key of the reference with the Mail Manager operations authorized as an action taking it, on the action or
    on a resource type it acts on; an operation is the action of its own name."""
    resource_keys = {resource["Name"]: set(resource.get("ConditionKeys") or ())
                     for resource in reference.get("Resources") or []}
    operations = {operation["Name"] for operation in reference.get("Operations") or []
                  if any(sdk.get("Name") == CLIENT for sdk in operation.get("SDK") or ())}
    found: dict[str, list[str]] = {}
    for action in reference.get("Actions") or []:
        if action["Name"] not in operations:
            continue
        keys = set(action.get("ActionConditionKeys") or ())
        for resource in action.get("Resources") or ():
            keys |= resource_keys.get(resource["Name"], set())
        for key in keys:
            found.setdefault(key, []).append(action["Name"])
    return {key: sorted(names) for key, names in found.items()}


def read_all(fetch) -> dict[str, str]:
    """Every page the build reads, by URL: the guide's section, the Service Reference and the API reference's page of
    each Mail Manager operation taking a key a paragraph of the section pairs with words."""
    read = {url: fetch(url) for url in PAGES}
    with ThreadPoolExecutor(max_workers=8) as pool:
        sections = section_pages(read[CONTENTS])
        read.update(zip(sections, pool.map(fetch, sections)))
        paired = {entry["key"] for url in sections for found in paragraphs(read[url]) for entry in found["keys"]}
        operations = sorted({operation for key, names in taking(json.loads(read[REFERENCE])).items() if key in paired
                             for operation in names})
        urls = [API.format(operation) for operation in operations]
        read.update(zip(urls, pool.map(fetch, urls)))
    return read


def member_of(key: str, words: str, arn: bool, given: dict[str, dict]) -> str | None:
    """The member of a request the API reference gives of `words`: the one given as "The identifier of an existing
    <words>" for a key typed as an ARN, else the one named as the last of them, letter case aside."""
    if arn:
        named = [name for name, said in given.items()
                 if re.match(rf"The identifier of an existing {re.escape(words)}\b", said["sentence"])]
    else:
        named = [name for name in given if name.lower() == words.split()[-1].lower()]
    if len(named) > 1:
        raise ValueError(f"the API reference gives {len(named)} members of {key}'s '{words}': its layout changed")
    return named[0] if named else None


def build(fetch) -> dict:
    sections = section_pages(fetch(CONTENTS))
    reference = json.loads(fetch(REFERENCE))
    types = {entry["Name"]: set(entry.get("Types") or ()) for entry in reference.get("ConditionKeys") or ()}
    formats = {resource["Name"]: arn for resource in reference.get("Resources") or ()
               for arn in resource.get("ARNFormats") or ()}
    operations = taking(reference)
    keys = []
    for url in sections:
        for found in paragraphs(fetch(url)):
            for entry in found["keys"]:
                key, words = entry["key"], entry["words"]
                arn = bool(types.get(key, set()) & ARN_TYPES)
                members = {}
                for operation in operations.get(key, []):
                    given = parameters(fetch(API.format(operation)))
                    member = member_of(key, words, arn, given)
                    if member is not None:
                        members[operation] = (member, given[member])
                if found["action"] not in members:
                    raise ValueError(f"{API.format(found['action'])} gives no member of {key}'s '{words}': its layout "
                                     f"changed")
                named = {member for member, _ in members.values()}
                if len(named) != 1:
                    raise ValueError(f"the API reference gives {key}'s '{words}' as {sorted(named)}, not one member: "
                                     f"its layout changed")
                member = named.pop()
                read = {"key": key, "words": words, "operations": sorted(members), "member": member,
                        "paragraph": found["paragraph"], "page": url, "example": entry["example"],
                        "memberSentences": {operation: said["sentence"] for operation, (_, said) in
                                            sorted(members.items())}}
                if arn:
                    variable = "/${" + member + "}"
                    typed = [name for name, format_ in formats.items() if format_.endswith(variable)]
                    if len(typed) != 1:
                        raise ValueError(f"{REFERENCE} gives {len(typed)} resource types whose ARN ends in {variable}, "
                                         f"not one: its layout changed")
                    pattern = "".join(re.escape(part) if index % 2 == 0 else "[^:/]+"
                                      for index, part in enumerate(re.split(r"(\$\{[A-Za-z]+})", formats[typed[0]])))
                    if not re.fullmatch(pattern, entry["example"]):
                        raise ValueError(f"the guide gives {key} the value {entry['example']}, no ARN of "
                                         f"{typed[0]}: its layout changed")
                    read.update({"type": typed[0], "arn": formats[typed[0]]})
                elif entry["example"] not in members[found["action"]][1]["values"]:
                    raise ValueError(f"the guide gives {key} the value {entry['example']}, which {member} does not "
                                     f"take: its layout changed")
                keys.append(read)
    if not keys:
        raise ValueError(f"no page of {GUIDE}{SECTION} pairs what an operation's permission restricts with condition "
                         f"keys: their layout changed")
    if len({entry["key"] for entry in keys}) != len(keys):
        raise ValueError("the guide pairs a key with words twice: its layout changed")
    return {
        "_source": {
            "pages": [CONTENTS, REFERENCE, GUIDE + SECTION, API.format("<operation>")],
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each Mail Manager key a paragraph of the SES developer guide's section on receiving and routing "
                    "email pairs with the words of what it restricts, with the paragraph, its page and the key's value "
                    "in that page's example policy; the Mail Manager operations the Service Reference authorizes as an "
                    "action taking the key whose request the API reference gives a member of those words, with the "
                    "member and its sentence; and, for a key typed as an ARN, the resource type whose ARN, as the "
                    "Service Reference gives it, ends in that member, each copied as it stands.",
        },
        "keys": sorted(keys, key=lambda entry: entry["key"]),
    }


def stale(vendored: dict, contents: str, reference: str, fetch=fetch_url) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside: what
    regen_request_condition_keys.py --verify asks of every condition source, which reads `PAGES`; the section's pages
    and the API reference's are read here."""
    read = read_all(lambda url: {CONTENTS: contents, REFERENCE: reference}.get(url) or fetch(url))
    return vendored_sources.stale(vendored, build(read.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, read_all, FIELDS, fetch, build,
                                "the SES developer guide, the Service Reference and the Mail Manager API reference",
                                "request-condition-keys-sync", lambda built: f"{len(built['keys'])} keys")


if __name__ == "__main__":
    sys.exit(main())
