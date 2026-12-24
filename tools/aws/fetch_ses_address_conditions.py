#!/usr/bin/env python3
"""Vendor the request member each Amazon SES sending address condition key is read from, on the sends the developer
guide gives it on that AWS's emulator of SES does not read it on, into tools/aws/sources/ses-address-condition-keys.json,
a source of the request condition key table and of the request resources table.

The guide's page on controlling access gives a table of the condition keys restricting a send, with what each restricts
and the APIs it applies to, and an example policy on SendBounce:

    ses:Recipients       Restricts the recipient addresses, which include the To:, "CC", and    SendEmail, SendRawEmail
                         "BCC" addresses.
    ses:FromAddress      Restricts the "From" address.                                          SendEmail, SendRawEmail,
                                                                                                SendBounce
    ses:FromDisplayName  Restricts the "From" address that is used as the display name.        SendEmail, SendRawEmail
    ses:FeedbackAddress  Restricts the "Return-Path" address, which is the address where        SendEmail, SendRawEmail
                         bounces and complaints can be sent to you by email feedback
                         forwarding.

    The following policy permits a user to call the SendBounce API, but only if the "From" address is
    bounce@example.com.

    https://docs.aws.amazon.com/ses/latest/dg/control-user-access.html

The table names the APIs of both versions of the SES API (its endpoint key's row names v2's SendBulkEmail), and AWS's
emulator of SES reads the keys on v1's sends alone (tools/aws/sources/ses-sending-conditions.json). Each version's API
reference gives what each member of an API's request is:

    FromEmailAddress                The email address to use as the "From" address for the email.
    Destination                     An object that contains the recipients of the email message.
        ToAddresses                 An array that contains the email addresses of the "To" recipients for the email.
    FeedbackForwardingEmailAddress  The address that you want bounce and complaint notifications to be sent to.

    https://docs.aws.amazon.com/ses/latest/APIReference-V2/API_SendEmail.html

    BounceSender                    The address to use in the "From" header of the bounce message.

    https://docs.aws.amazon.com/ses/latest/APIReference/API_SendBounce.html

The guide's page on sending transactional email grants a role a v2 send under the key, beside the code making that send
through the `sesv2` client:

    The From address is at your domain. This is the ses:FromAddress condition.

    response = ses.send_email(FromEmailAddress=FROM_ADDRESS, ...)

    https://docs.aws.amazon.com/ses/latest/dg/getting-started-transactional.html

and AWS's data perimeter examples name the member of v2's SendEmail `ses:Recipients` restricts:

    SendEmail allows you to specify an email address as the value for the `Destination` request parameter. ...
    Consider implementing `ses:Recipients` in an SCP

    https://github.com/aws-samples/data-perimeter-policy-examples/blob/d37e551079736995e05252988f2e143504afc793/service_specific_guidance/sesv2-specific-guidance.md

The guide's page on configuration sets says what the sending identity uses by default applies to every message sent
from it, and the role of Mail Manager's Send to internet action, which sends through SES, has to be granted it beside
the identity on each action it sends by:

    A default configuration set automatically applies its rules to all messages that you send from the email
    identity associated with that configuration set.

    https://docs.aws.amazon.com/ses/latest/dg/managing-configuration-sets.html

    The execution role must trust the SES service principal and allow ses:SendEmail and ses:SendRawEmail for the
    sending identity. Include the configuration-set resource when the sending identity uses a default configuration
    set.

    https://docs.aws.amazon.com/ses/latest/dg/eb-rules-actions.html

A measurement on AWS, published as the file its probe wrote (tools/aws/fetch_ses_api_versions.py reads it too), has a
v2 SendEmail naming no identity ARN refused on the identity of its FromEmailAddress:

    User '...' is not authorized to perform 'ses:SendEmail' on resource
    'arn:aws:ses:us-east-1:<account>:identity/<FromEmailAddress>'

This script copies the table and, for each row whose key AWS's emulator reads, each API the row names, in each version
whose SDK client has it, where the emulator does not read the key: the member of the API's request the reference gives
as that address, a member only sending authorization uses aside. For a row naming a quoted address ("From") that is
the one member whose sentence quotes that name; for the row of the recipient addresses, each member of the one member
holding the recipients whose sentence quotes a recipient the row names ("To", "CC", "BCC"); and for a row whose address
is the one bounces and complaints are sent to, where no member quotes its name, the one member that is the address
bounce and complaint notifications are sent to. Each key is read as the emulator reads it (its form). The member the
transactional page's send gives the address its sentence names in, and the member the data perimeter examples name,
have to be ones read for that key; the identity a v2 send naming no identity ARN is checked on (`identity`) is the one
the measurement refuses it on, named by the member its `ses:FromAddress` is read from. The default the transactional
page's send uses (`defaults`) is the one the configuration sets page says applies to every message sent from the
identity, and Mail Manager's sentence the actions whose policy has to include it (`applied`): each has to give the
words of a default the transactional page names. A row, member or page worded otherwise, or a row naming an address no
request carries, is refused. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_ses_address_conditions.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_ses_address_conditions.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import ast
import html
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_eks_conditions import fetch_url
from fetch_ses_api_versions import MEASURED, MEASURED_PAGE, SESSION_REFUSED_RE
from fetch_ses_endpoint_conditions import body, rows, text
from regen_partitions import resolve_botocore_data
from request_shapes import load_model

GUIDE = "https://docs.aws.amazon.com/ses/latest/dg/"
ACCESS = GUIDE + "control-user-access.html"
TRANSACTIONAL = GUIDE + "getting-started-transactional.html"
MANAGING = GUIDE + "managing-configuration-sets.html"
MAIL_MANAGER = GUIDE + "eb-rules-actions.html"
SAMPLES_COMMIT = "d37e551079736995e05252988f2e143504afc793"
SAMPLES = (f"https://raw.githubusercontent.com/aws-samples/data-perimeter-policy-examples/{SAMPLES_COMMIT}/"
           f"service_specific_guidance/sesv2-specific-guidance.md")
SAMPLES_PAGE = (f"https://github.com/aws-samples/data-perimeter-policy-examples/blob/{SAMPLES_COMMIT}/"
                f"service_specific_guidance/sesv2-specific-guidance.md")
# The API reference of each SDK client's version of the SES API, by client, with the prefix of the ids it gives a
# request's members; v1's gives them none.
REFERENCES = {"ses": ("https://docs.aws.amazon.com/ses/latest/APIReference/", None),
              "sesv2": ("https://docs.aws.amazon.com/ses/latest/APIReference-V2/", "SES")}
MODELS = {"ses": Path("ses/2010-12-01"), "sesv2": Path("sesv2/2019-09-27")}
# The model the request resources table reads the identity a send is checked on in (`identity`).
MODEL = MODELS["sesv2"]
PAGES = (ACCESS, TRANSACTIONAL, SAMPLES, MEASURED, MANAGING, MAIL_MANAGER)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/ses-address-condition-keys.json"
# The keys AWS's emulator of SES reads from a v1 send, with the operations it reads each on and how.
EMULATOR_SOURCE = REPO_ROOT / "tools/aws/sources/ses-sending-conditions.json"
# What --verify compares, the file's date aside.
FIELDS = ("rows", "keys", "stated", "identity", "measured", "defaults", "applied")

QUOTED_RE = re.compile(r'"(?P<name>[A-Za-z-]+)" address\b')
RECIPIENTS_RE = re.compile(r"^Restricts the recipient addresses, which include the (?P<names>.+) addresses\.$")
FEEDBACK_RE = re.compile(r"\bwhich is the address where (?P<what>[a-z]+ and [a-z]+) can be sent to you by email "
                         r"feedback forwarding\.")
AUTHORIZATION_RE = re.compile(r"^This parameter is used only for sending authorization\.")
HOLDS_RECIPIENTS_RE = re.compile(r"^An object that contains the recipients of the email message\.$")
RECIPIENT_RE = re.compile(r'^An array that contains the email addresses of the "(?P<name>[A-Za-z]+)"(?: \([a-z ]+\))? '
                          r'recipients for the email\.$')
NOTIFIED_RE = re.compile(r"^The address that you want (?P<what>[a-z]+ and [a-z]+) notifications to be sent to\.$")
V2_MEMBER = r'<dt id="{prefix}-{operation}-request-(?P<name>[A-Za-z]+)">.*?</dt>\s*<dd>(?P<said>.*?)</dd>'
TYPE_MEMBER = r'<dt id="{prefix}-Type-{type}-(?P<name>[A-Za-z]+)">.*?</dt>\s*<dd>(?P<said>.*?)</dd>'
V1_MEMBER_RE = re.compile(r'<dt><span class="term">\s*<b>\s*(?P<name>[A-Za-z]+)\s*</b>\s*</span></dt>\s*<dd>'
                          r'(?P<said>.*?)</dd>', re.S)
TYPE_LINK_RE = re.compile(r'Type: <a href="\./API_(?P<type>[A-Za-z]+)\.html">(?P=type)</a> object')
STATED_RE = re.compile(r"^The (?P<words>[A-Za-z ]+?) is [^.]+\. This is the (?P<key>ses:[A-Za-z]+) condition\.$")
# The transactional page's sentences on a send leaving a member out: "The function calls the SendEmail operation of the
# SES API v2. This request omits ConfigurationSetName, so SES uses the sending identity's default configuration set.",
# and of its policy, "The policy lists the configuration set because SES checks permission for it on every send from
# your domain, even though your code doesn't name it."
DEFAULTED_RE = re.compile(r"The function calls the (?P<operation>[A-Za-z]+) operation of the SES API v2\. This request "
                          r"omits (?P<member>[A-Za-z]+), so SES uses the sending identity's default "
                          r"(?P<words>[a-z]+(?: [a-z]+)*)\.")
CHECKED_RE = re.compile(r"The policy lists the (?P<words>[a-z]+(?: [a-z]+)*) because SES checks permission for it on "
                        r"every send\b[^.]*\.")
# The configuration sets page's sentence on what a default applies to: "A default configuration set automatically
# applies its rules to all messages that you send from the email identity associated with that configuration set.", and
# that of Mail Manager's Send to internet action on its role's policy: "The execution role must trust the SES service
# principal and allow ses:SendEmail and ses:SendRawEmail for the sending identity. Include the configuration-set
# resource when the sending identity uses a default configuration set."
APPLIED_RE = re.compile(r"A default (?P<words>[a-z]+(?: [a-z]+)*) automatically applies its rules to all messages that "
                        r"you send from the email identity associated with that (?P=words)\.")
INCLUDED_RE = re.compile(r"\ballow (?P<actions>ses:[A-Za-z]+(?:(?:,| and|, and) ses:[A-Za-z]+)*) for the sending "
                         r"identity\. Include the (?P<type>[a-z]+(?:-[a-z]+)*) resource when the sending identity uses "
                         r"a default (?P<words>[a-z]+(?: [a-z]+)*)\.")
SAMPLE_RE = re.compile(r"\[(?P<operation>[A-Za-z]+)\]\((?P<url>https://docs\.aws\.amazon\.com/ses/latest/"
                       r"APIReference-V2/API_(?P=operation)\.html)\) allows you to specify an email address as the "
                       r"value for the `(?P<member>[A-Za-z]+)` request parameter\.")
SAMPLE_KEY_RE = re.compile(r"Consider implementing `(?P<key>ses:[A-Za-z]+)` in an SCP")


def said(fragment: str) -> tuple[str, str | None]:
    """A member's first paragraph, as text, and the type of the object it is, where it links one."""
    paragraphs = re.findall(r"<p>(.*?)</p>", fragment, re.S)
    linked = TYPE_LINK_RE.search(re.sub(r"\s+", " ", fragment))
    return (text(paragraphs[0]) if paragraphs else "", linked.group("type") if linked else None)


def members(page: str, client: str, operation: str) -> dict[str, dict]:
    """Each member of the operation's request as the client's API reference page gives it, by name: its first
    paragraph and the type of the object it is, where it links one."""
    prefix = REFERENCES[client][1]
    if prefix is None:
        section = re.search(rf'<h2 id="API_{operation}_RequestParameters">(.*?)<h2\b', page, re.S)
        found = V1_MEMBER_RE.finditer(section.group(1)) if section else ()
    else:
        found = re.finditer(V2_MEMBER.format(prefix=prefix, operation=operation), page, re.S)
    given = {}
    for match in found:
        sentence, linked = said(match.group("said"))
        given[match.group("name")] = {"sentence": sentence, "type": linked}
    if not given:
        raise ValueError(f"the {client} API reference gives {operation} no request members: its layout changed")
    return given


def type_members(page: str, client: str, kind: str) -> dict[str, dict]:
    """Each member of a data type as the client's API reference page of it gives it, by name."""
    given = {match.group("name"): {"sentence": said(match.group("said"))[0], "type": None}
             for match in re.finditer(TYPE_MEMBER.format(prefix=REFERENCES[client][1], type=kind), page, re.S)}
    if not given:
        raise ValueError(f"the {client} API reference gives {kind} no members: its layout changed")
    return given


def singular(words: str) -> str:
    """Words with each plural `s` dropped: "bounces and complaints", "bounce and complaint"."""
    return re.sub(r"s\b", "", words)


def paired(row: dict, given: dict[str, dict], typed, where: str) -> tuple[list[str], dict[str, str]]:
    """The members of a request carrying the address `row` restricts, as paths from the top, with what the reference
    says of each, for a request whose members are `given` and the members of whose types `typed` reads."""
    addresses = {name: each for name, each in given.items() if not AUTHORIZATION_RE.match(each["sentence"])}
    recipients = RECIPIENTS_RE.match(row["description"])
    if recipients is not None:
        holding = [name for name, each in addresses.items() if HOLDS_RECIPIENTS_RE.match(each["sentence"])]
        if len(holding) != 1 or addresses[holding[0]]["type"] is None:
            raise ValueError(f"{where} has {len(holding)} members holding the recipients, not one of a type: its "
                             f"layout changed")
        inner = typed(addresses[holding[0]]["type"])
        paths, sentences = [], {holding[0]: addresses[holding[0]]["sentence"]}
        for name in re.split(r", and |, | and ", recipients.group("names")):
            recipient = name.strip().strip('"').rstrip(":")
            found = [member for member, each in inner.items()
                     if (match := RECIPIENT_RE.match(each["sentence"])) and match.group("name") == recipient]
            if len(found) != 1:
                raise ValueError(f"{where} has {len(found)} members of the \"{recipient}\" recipients, not one: its "
                                 f"layout changed")
            paths.append(f"{holding[0]}.{found[0]}")
            sentences[f"{holding[0]}.{found[0]}"] = inner[found[0]]["sentence"]
        return paths, sentences
    quoted = QUOTED_RE.search(row["description"])
    if quoted is None:
        raise ValueError(f"{ACCESS} gives {row['key']} as '{row['description']}', no quoted address: its wording "
                         f"changed")
    found = [name for name, each in addresses.items()
             if re.search(rf'"{re.escape(quoted.group("name"))}" (?:address|header)\b', each["sentence"])]
    feedback = FEEDBACK_RE.search(row["description"])
    if not found and feedback is not None:
        found = [name for name, each in addresses.items()
                 if (match := NOTIFIED_RE.match(each["sentence"]))
                 and singular(match.group("what")) == singular(feedback.group("what"))]
    if len(found) != 1:
        raise ValueError(f"{where} has {len(found)} members of the \"{quoted.group('name')}\" address, not one: its "
                         f"layout changed")
    return [found[0]], {found[0]: addresses[found[0]]["sentence"]}


def _policies(main: str) -> list[dict]:
    """Each policy the page shows as JSON, its placeholders as the page fills them."""
    granted = []
    for block in re.findall(r'<pre class="programlisting"[^>]*>(.*?)</pre>', main, re.S):
        shown = html.unescape(re.sub(r"<[^>]+>", "", block))
        try:
            granted.append(json.loads(shown))
        except json.JSONDecodeError:
            continue
    return granted


def _codes(main: str) -> list[ast.AST]:
    """Each Python sample the page shows, parsed."""
    codes = []
    for block in re.findall(r'<pre class="programlisting"[^>]*>(?:(?!</pre>).)*?<!--DEBUG: cli \(python\)-->(.*?)</pre>',
                            main, re.S):
        try:
            codes.append(ast.parse(html.unescape(re.sub(r"<[^>]+>", "", block))))
        except SyntaxError:
            continue
    return codes


def stated(page: str) -> list[dict]:
    """Each key the transactional page says a condition of its policy is, with the words of what it restricts, the
    action its policy grants under it, and the client and member its code sends the value those words name by."""
    main = body(page, TRANSACTIONAL)
    granted, codes = _policies(main), _codes(main)
    found = []
    for fragment in re.findall(r"<li\b[^>]*>(.*?)</li>", main, re.S):
        sentence = STATED_RE.match(text(fragment))
        if sentence is None:
            continue
        key = sentence.group("key")
        actions = {statement["Action"] for policy in granted for statement in policy.get("Statement", [])
                   if isinstance(statement.get("Action"), str)
                   and any(key in condition for condition in statement.get("Condition", {}).values())}
        variable = "_".join(sentence.group("words").upper().split())
        sent = sorted({(client, call.func.attr, keyword.arg) for tree in codes
                       for client in [_client(tree)] if client is not None
                       for call in ast.walk(tree) if isinstance(call, ast.Call)
                       and isinstance(call.func, ast.Attribute) and isinstance(call.func.value, ast.Name)
                       for keyword in call.keywords
                       if isinstance(keyword.value, ast.Name) and keyword.value.id == variable})
        if len(actions) != 1 or len(sent) != 1:
            raise ValueError(f"{TRANSACTIONAL} grants {sorted(actions)} under {key} and sends {variable} by {sent}, "
                             f"not one action and one member: its layout changed")
        client, method, member = sent[0]
        found.append({"key": key, "sentence": sentence.group(0), "action": actions.pop(), "client": client,
                      "method": method, "member": member})
    if not found:
        raise ValueError(f"{TRANSACTIONAL} says no key is a condition of its policy: its wording changed")
    return found


def defaulted(page: str) -> list[dict]:
    """Each member the transactional page says its send leaves out, so SES uses what the sending identity uses by
    default, which its policy lists as SES checks permission for it on every send: the operation, the member, the type
    of the ARN the policy granting the operation's action lists it by, and the client and method its code sends by,
    passing no such member."""
    main = body(page, TRANSACTIONAL)
    said = [text(fragment) for fragment in re.findall(r"<(?:p|li)\b[^>]*>(.*?)</(?:p|li)>", main, re.S)]
    checked = {match.group("words"): match.group(0) for sentence in said for match in CHECKED_RE.finditer(sentence)}
    granted, codes = _policies(main), _codes(main)
    found = []
    for match in (match for sentence in said for match in DEFAULTED_RE.finditer(sentence)):
        words, operation, member = match.group("words"), match.group("operation"), match.group("member")
        kind = "-".join(words.split())
        action = f"ses:{operation}"
        listed = {resource.split(":", 5)[5].split("/", 1)[0]
                  for policy in granted for statement in policy.get("Statement", [])
                  if statement.get("Action") == action
                  for resource in ([statement["Resource"]] if isinstance(statement.get("Resource"), str)
                                   else statement.get("Resource", []))
                  if resource.count(":") >= 5}
        method = "".join("_" + letter.lower() if letter.isupper() else letter for letter in operation).lstrip("_")
        sent = [call for tree in codes for client in [_client(tree)] if client == "sesv2"
                for call in ast.walk(tree) if isinstance(call, ast.Call) and isinstance(call.func, ast.Attribute)
                and call.func.attr == method and isinstance(call.func.value, ast.Name)]
        if words not in checked or kind not in listed or not sent \
                or any(keyword.arg == member for call in sent for keyword in call.keywords):
            raise ValueError(f"{TRANSACTIONAL} says {operation} uses the identity's default {words}, but its policy "
                             f"does not list one, it says not that SES checks it, or its code names {member}: its "
                             f"layout changed")
        found.append({"operation": operation, "member": member, "type": kind, "action": action, "client": "sesv2",
                      "method": method, "sentences": [match.group(0), checked[words]]})
    if not found:
        raise ValueError(f"{TRANSACTIONAL} says no send uses what its identity uses by default: its wording changed")
    return found


def applied(managing: str, mail_manager: str, defaults: list[dict]) -> list[dict]:
    """Each sentence of the guide saying what the sending identity uses by default applies to every message sent from
    it, for the words of a default the transactional page names (`defaulted`): the configuration sets page's, and Mail
    Manager's, naming the actions whose policy has to include a resource of that default's type, with the actions."""
    kinds = {default["type"] for default in defaults}
    found = []
    for page, url, pattern in ((managing, MANAGING, APPLIED_RE), (mail_manager, MAIL_MANAGER, INCLUDED_RE)):
        main = body(page, url)
        said = [text(fragment) for fragment in re.findall(r"<(?:p|li)\b[^>]*>(.*?)</(?:p|li)>", main, re.S)]
        matches = [(sentence, match) for sentence in said for match in pattern.finditer(sentence)]
        for sentence, match in matches:
            kind = "-".join(match.group("words").split())
            if kind not in kinds or "type" in pattern.groupindex and match.group("type") != kind:
                raise ValueError(f"{url} says a default {match.group('words')} applies to what is sent from the "
                                 f"identity, which {TRANSACTIONAL} says no send uses: its wording changed")
            # The sentences as they stand, from the start of the one the match begins in.
            begun = sentence.rfind(". ", 0, match.start())
            entry = {"page": url, "type": kind, "sentence": sentence[begun + 2 if begun >= 0 else 0:match.end()]}
            if "actions" in pattern.groupindex:
                entry["actions"] = re.findall(r"ses:[A-Za-z]+", match.group("actions"))
            found.append(entry)
        if not matches:
            raise ValueError(f"{url} says not what the sending identity uses by default applies to what is sent from "
                             f"it: its wording changed")
    return found


def _client(tree: ast.AST) -> str | None:
    """The one SDK client the code makes, by `boto3.client("<name>", ...)`; None where it makes none or several."""
    made = {node.args[0].value for node in ast.walk(tree) if isinstance(node, ast.Call)
            and isinstance(node.func, ast.Attribute) and node.func.attr == "client"
            and isinstance(node.func.value, ast.Name) and node.func.value.id == "boto3"
            and node.args and isinstance(node.args[0], ast.Constant)}
    return made.pop() if len(made) == 1 else None


def sampled(page: str) -> list[dict]:
    """Each operation of the data perimeter examples' SES API v2 guidance naming the member a key restricts, with the
    key and the sentences saying so."""
    found = []
    for section in re.split(r"^## ", page, flags=re.M)[1:]:
        given = SAMPLE_RE.search(section)
        keys = SAMPLE_KEY_RE.findall(section)
        if given is None or len(keys) != 1:
            continue
        found.append({"operation": given.group("operation"), "member": given.group("member"), "key": keys[0],
                      "client": "sesv2", "sentence": re.sub(r"\[([A-Za-z]+)\]\([^)]*\)", r"\1", given.group(0))})
    if not found:
        raise ValueError(f"{SAMPLES_PAGE} names no member a key restricts: its layout changed")
    return found


def refusal(capture: str, read: dict) -> dict:
    """The identity a v2 SendEmail naming no identity ARN is refused on in the published measurement: each one refused
    has to be refused on the identity of the address the member `ses:FromAddress` is read from carries."""
    member = read["paths"][0]
    refused = []
    for call in json.loads(capture).get("calls", []):
        error = (call.get("error") or {}).get("Message", "")
        if call.get("service") != "sesv2" or call.get("operation") != "send-email" \
                or SESSION_REFUSED_RE.match(error) is None:
            continue
        parameters = call.get("parameters", {})
        if f"{member}IdentityArn" in parameters or member not in parameters:
            continue
        resource = error.rsplit(" on resource '", 1)[1].rstrip("'")
        arn = re.fullmatch(r"arn:aws:ses:[a-z0-9-]+:\d{12}:(?P<type>[a-z-]+)/(?P<value>.+)", resource)
        if arn is None or arn.group("value") != parameters[member]:
            raise ValueError(f"{MEASURED_PAGE} refuses {call['label']} on {resource}, not on what its {member} names: "
                             f"its capture changed")
        refused.append({"label": call["label"], "type": arn.group("type"),
                        "refusal": error.replace(parameters[member], "{" + member + "}")})
    if not refused or len({each["type"] for each in refused}) != 1:
        raise ValueError(f"{MEASURED_PAGE} refuses no v2 SendEmail naming no identity ARN on one type: its capture "
                         f"changed")
    return {"page": MEASURED_PAGE, "operation": "SendEmail", "client": "sesv2", "member": member,
            "action": "ses:SendEmail", "type": refused[0]["type"], "calls": refused}


def unread(table: list[dict], models: dict[str, dict]):
    """Each (row, operation, client) of the table to read here: each API a row of an address AWS's emulator reads names,
    in each SDK client whose botocore model has it, where the emulator does not read the row's key."""
    emulated = {entry["key"]: entry for entry in json.loads(EMULATOR_SOURCE.read_text(encoding="utf-8"))["keys"]}
    for row in table:
        if row["key"] not in emulated:
            continue
        for operation in row["apis"]:
            for client in REFERENCES:
                if operation in models[client]["operations"] \
                        and not (client == "ses" and operation in emulated[row["key"]]["request"]):
                    yield row, operation, client, emulated[row["key"]]["form"]


def botocore_models() -> tuple[dict[str, dict], str]:
    """The botocore model of each SDK client, and the botocore they are of."""
    data, provenance = resolve_botocore_data(None)
    return {client: load_model(data, path) for client, path in MODELS.items()}, provenance


def read_all(fetch) -> dict[str, str]:
    """Every page the build reads, by URL: the guide's pages, the examples, the measurement, and the API reference page
    of each API read here (`unread`) and of each type its request links."""
    read = {url: fetch(url) for url in PAGES}
    models, _ = botocore_models()
    for _, operation, client, _ in unread(rows(body(read[ACCESS], ACCESS)), models):
        reference, prefix = REFERENCES[client]
        url = f"{reference}API_{operation}.html"
        if url in read:
            continue
        read[url] = fetch(url)
        if prefix is not None:
            for linked in TYPE_LINK_RE.finditer(re.sub(r"\s+", " ", read[url])):
                page = f"{reference}API_{linked.group('type')}.html"
                if page not in read:
                    read[page] = fetch(page)
    return read


def build(fetch, models: dict[str, dict] | None = None, provenance: str | None = None) -> dict:
    if models is None:
        models, provenance = botocore_models()
    table = rows(body(fetch(ACCESS), ACCESS))
    keys: dict[tuple[str, str], dict] = {}
    for row, operation, client, form in unread(table, models):
        reference = REFERENCES[client][0]
        where = f"{reference}API_{operation}.html"
        paths, sentences = paired(row, members(fetch(where), client, operation),
                                  lambda kind: type_members(fetch(f"{reference}API_{kind}.html"), client, kind), where)
        shape = models[client]["shapes"][models[client]["operations"][operation]["input"]["shape"]]
        for path in paths:
            if path.split(".", 1)[0] not in shape["members"]:
                raise ValueError(f"botocore's {client} model gives {operation} no {path}: the reference or the model "
                                 f"changed")
        entry = keys.setdefault((row["key"], client), {"key": row["key"], "form": form, "client": client,
                                                       "request": {}, "sentences": {}})
        entry["request"][operation] = {"paths": paths}
        entry["sentences"][operation] = sentences
    if not keys:
        raise ValueError(f"{ACCESS} gives no address key on an API AWS's emulator does not read it on: its wording "
                         f"changed")
    transactional = fetch(TRANSACTIONAL)
    statements = stated(transactional) + sampled(fetch(SAMPLES))
    for statement in statements:
        operation = statement.get("operation") or "".join(part.title() for part in statement["method"].split("_"))
        read = keys.get((statement["key"], statement["client"]), {}).get("request", {}).get(operation)
        if read is None or statement["member"] not in {path.split(".", 1)[0] for path in read["paths"]}:
            raise ValueError(f"{statement['key']} is said of the {statement['client']} {operation}'s "
                             f"{statement['member']}, which is not read for it here: the pages changed")
        statement["operation"] = operation
    from_address = keys.get(("ses:FromAddress", "sesv2"), {}).get("request", {}).get("SendEmail")
    if from_address is None:
        raise ValueError(f"{ACCESS} gives no ses:FromAddress on the SES API v2's SendEmail: its wording changed")
    measured = refusal(fetch(MEASURED), from_address)
    defaults = defaulted(transactional)
    for default in defaults:
        model = models[default["client"]]
        request = model["shapes"][model["operations"][default["operation"]]["input"]["shape"]]["members"]
        recorded = [name for name, spec in sorted(model["operations"].items()) if "output" in spec
                    and default["member"] in model["shapes"][spec["output"]["shape"]].get("members", {})]
        if default["member"] not in request or not recorded:
            raise ValueError(f"botocore's {default['client']} model gives {default['operation']} no "
                             f"{default['member']}, or answers it on no operation: the page or the model changed")
    applies = applied(fetch(MANAGING), fetch(MAIL_MANAGER), defaults)
    return {
        "_source": {
            "pages": [ACCESS, TRANSACTIONAL, SAMPLES_PAGE, MEASURED_PAGE, MANAGING, MAIL_MANAGER,
                      "https://docs.aws.amazon.com/ses/latest/APIReference/API_<operation>.html",
                      "https://docs.aws.amazon.com/ses/latest/APIReference-V2/API_<operation>.html"],
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "botocore": provenance,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Every row of the SES developer guide's table of the condition keys restricting a send; for each "
                    "row of an address AWS's emulator reads, each API it names, in each SDK client having it, where "
                    "the emulator does not read it: the members of the request the API reference gives as that "
                    "address, with what it says of each, read in the form the emulator reads the key in; the "
                    "transactional email page's sentence naming a key a condition of its policy, with the member its "
                    "send gives the value in, and the data perimeter examples' naming the member a key restricts, "
                    "each copied as it stands; the identity a published measurement on AWS refuses a v2 SendEmail "
                    "naming no identity ARN on; and each member the transactional page's send leaves out, so SES "
                    "uses the sending identity's default, which it checks permission for, with the type its policy "
                    "lists that by; and the configuration sets page's and Mail Manager's sentences saying that default "
                    "applies to every message sent from the identity, the latter with the actions whose policy has to "
                    "include it.",
        },
        "rows": table,
        "keys": sorted(keys.values(), key=lambda entry: (entry["key"], entry["client"])),
        "stated": statements,
        "identity": {"type": measured["type"], "key": "ses:FromAddress"},
        "measured": measured,
        "defaults": defaults,
        "applied": applies,
    }


def stale(vendored: dict, access: str, transactional: str, samples: str, measured: str, managing: str,
          mail_manager: str, fetch=fetch_url) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside: what
    regen_request_condition_keys.py --verify asks of every condition source, which reads `PAGES`; the API reference's
    pages are read here."""
    given = {ACCESS: access, TRANSACTIONAL: transactional, SAMPLES: samples, MEASURED: measured, MANAGING: managing,
             MAIL_MANAGER: mail_manager}
    read = read_all(lambda url: given.get(url) or fetch(url))
    return vendored_sources.stale(vendored, build(read.__getitem__), FIELDS)


def refusals(vendored: dict) -> list[dict]:
    """Each refusal of a v2 SendEmail the published measurement this file vendors records, for the access denied form
    table (tools/aws/regen_iam_access_denied_forms.py): the API, as botocore names it, the page and the message."""
    measured = vendored["measured"]
    return [{"api": measured["client"], "page": measured["page"], "message": call["refusal"]}
            for call in measured["calls"]]


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, read_all, FIELDS, fetch, build,
                                "the SES developer guide, the SES API references, the data perimeter examples and "
                                "the published measurement", "request-condition-keys-sync",
                                lambda built: f"{len(built['rows'])} rows, {len(built['keys'])} keys, "
                                              f"{len(built['stated'])} statements")


if __name__ == "__main__":
    sys.exit(main())
