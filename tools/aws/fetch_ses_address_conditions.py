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

The guide's page on controlling access says what a policy allowing the email-sending actions restricts by naming a
resource:

    If the Action element only permits access to email-sending APIs (that is, ses:SendEmail and/or
    ses:SendRawEmail):
    To restrict the identities that a user is allowed to send from, set Resource to the ARNs of the identities that
    you are permitting the user to use.

and a measurement on AWS, published with the calls it made (tools/aws/fetch_ses_api_versions.py reads it too), has
each v2 SendEmail naming no identity ARN that it refuses refused on an identity:

    User '...' is not authorized to perform 'ses:SendEmail' on resource
    'arn:aws:ses:eu-north-1:<account>:identity/<address>'

    https://github.com/ministackorg/ministack/issues/2963

A capture on AWS in AWS's evaluation suite, whose captures were each made against real AWS, has a v2 SendEmail with
raw content take what its request leaves out from its message's header lines:

    SendEmail Raw content takes its sender and recipients from the MIME headers when the request omits them: no From
    header and no FromEmailAddress, no To header and no Destination, and two From headers are refused with
    BadRequestException, while a From header alone reaches the sender gate naming that address and an explicit
    FromEmailAddress overrides the header in that refusal.

    https://github.com/aws/aws-emulator-evaluation-suite/blob/main/wire/sesv2/send-email-raw-message-header-resolution.json

This script copies the table and, for each row whose key AWS's emulator reads, each API the row names, in each version
whose SDK client has it, where the emulator does not read the key: the member of the API's request the reference gives
as that address, a member only sending authorization uses aside. For a row naming a quoted address ("From") that is
the one member whose sentence quotes that name; for the row of the recipient addresses, each member of the one member
holding the recipients whose sentence quotes a recipient the row names ("To", "CC", "BCC"); and for a row whose address
is the one bounces and complaints are sent to, where no member quotes its name, the one member that is the address
bounce and complaint notifications are sent to. Each key is read as the emulator reads it (its form). The member the
transactional page's send gives the address its sentence names in, and the member the data perimeter examples name,
have to be ones read for that key; the identity a v2 send naming no identity ARN is checked on (`identity`) is of the
one type the measurement refuses each such send on, on an action the access page gives as an email-sending one
(`sending`), and is the one it sends from, as that page says, named by the member its `ses:FromAddress` is read
from. The default the transactional
page's send uses (`defaults`) is the one the configuration sets page says applies to every message sent from the
identity, and Mail Manager's sentence the actions whose policy has to include it (`applied`): each has to give the
words of a default the transactional page names. Where the capture refuses a v2 raw send leaving out a member a key is
read from for a header line its message lacks ("Missing required header 'From'."), a line a row names the address of
(the "From" address, the To: recipients), and lets one carrying the line past that refusal, the key is read from the
message's header lines where the request gives none of its members (`headers`): the lines AWS's emulator reads it from
in a raw message, and how, which have to name the capture's line; a line the capture refuses two of is read once, and
a refusal naming the sender names the line's address where the request leaves the member out, the member's where it
gives it. A row, member, page or capture saying otherwise, or a row naming an address no request carries, is refused.
Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_ses_address_conditions.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_ses_address_conditions.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import ast
import base64
import html
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_eks_conditions import fetch_url
from fetch_ses_api_versions import CAPTURE as ISSUE
from fetch_ses_api_versions import CAPTURE_PAGE as ISSUE_PAGE
from fetch_ses_api_versions import SAMPLES_COMMIT, measured_calls, one
from fetch_ses_endpoint_conditions import body, rows, text
from regen_partitions import resolve_botocore_data
from request_shapes import load_model

GUIDE = "https://docs.aws.amazon.com/ses/latest/dg/"
ACCESS = GUIDE + "control-user-access.html"
TRANSACTIONAL = GUIDE + "getting-started-transactional.html"
MANAGING = GUIDE + "managing-configuration-sets.html"
MAIL_MANAGER = GUIDE + "eb-rules-actions.html"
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
# A capture on AWS of v2 SendEmail requests with raw content leaving members out, in AWS's evaluation suite.
CAPTURE = ("https://raw.githubusercontent.com/aws/aws-emulator-evaluation-suite/main/wire/sesv2/"
           "send-email-raw-message-header-resolution.json")
CAPTURE_PAGE = ("https://github.com/aws/aws-emulator-evaluation-suite/blob/main/wire/sesv2/"
                "send-email-raw-message-header-resolution.json")
PAGES = (ACCESS, TRANSACTIONAL, SAMPLES, ISSUE, MANAGING, MAIL_MANAGER, CAPTURE)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/ses-address-condition-keys.json"
# The keys AWS's emulator of SES reads from a v1 send, with the operations it reads each on and how.
EMULATOR_SOURCE = REPO_ROOT / "tools/aws/sources/ses-sending-conditions.json"
# What --verify compares, the file's date aside.
FIELDS = ("rows", "keys", "stated", "sending", "identity", "measured", "defaults", "applied", "raw")

QUOTED_RE = re.compile(r'"(?P<name>[A-Za-z-]+)" address\b')
# The access page's actions a policy restricts the identities sent from of by naming them as its resource.
SENDING_RE = re.compile(r"^If the Action element only permits access to email-sending APIs \(that is, "
                        r"(?P<actions>[a-z0-9-]+:[A-Za-z]+(?: and/or [a-z0-9-]+:[A-Za-z]+)*) ?\):$")
SENDS_FROM_RE = re.compile(r"^To restrict the identities that a user is allowed to send from, set Resource to the ARNs "
                           r"of the identities that you are permitting the user to use\.$")
# A resource an access denied message names, by its type.
REFUSED_ARN_RE = re.compile(r"arn:[a-z-]+:[a-z0-9-]+:[a-z0-9-]*:\d{12}:(?P<type>[a-z-]+)/(?P<value>.+)")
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
# The capture's answers to a raw send: a header line the message lacks where the request leaves its member out, a line
# given twice, and the sender gate naming the address it checks.
MISSING_RE = re.compile(r"^Missing required header '(?P<line>[A-Za-z-]+)'\.$")
ONE_RE = re.compile(r"^There can be only one (?P<line>[A-Za-z-]+) address\.$")
UNVERIFIED_RE = re.compile(r"^Email address is not verified\. The following identities failed the check in region "
                           r"[A-Z0-9-]+: (?P<address>\S+)$")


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


def sending(access: str) -> dict:
    """The access page's email-sending actions, and its sentence saying a policy on them restricts the identities a
    user sends from by naming them as its resource."""
    actions = one(access, ACCESS, SENDING_RE, "which actions are the email-sending APIs")
    sends_from = one(access, ACCESS, SENDS_FROM_RE, "what restricts the identities a user sends from")
    return {"actions": actions.group("actions").split(" and/or "),
            "sentences": [actions.group(0), sends_from.group(0)]}


def refusal(issue: str, read: dict, client: str, sent: dict) -> dict:
    """The resource the published measurement refuses each send through `client` naming no identity ARN on: each one
    it refuses has to be refused on one of the access page's email-sending actions (`sent`), on a resource of one
    type, by one API."""
    member = read["paths"][0]
    refused = []
    for call in measured_calls(issue):
        if call["client"] != client or call["passes"] or member not in call["members"] \
                or f"{member}IdentityArn" in call["members"]:
            continue
        arn = REFUSED_ARN_RE.fullmatch(call["refusedResource"])
        if arn is None or call["refusedAction"] not in sent["actions"]:
            raise ValueError(f"{ISSUE_PAGE} refuses '{call['policy']}' {call['label']} {call['refusedAction']} on "
                             f"{call['refusedResource']}, not an email-sending action on a resource: its capture "
                             f"changed")
        refused.append({"policy": call["policy"], "label": call["label"], "method": call["method"],
                        "action": call["refusedAction"], "type": arn.group("type"), "refusal": call["message"]})
    if not refused or len({(each["method"], each["action"], each["type"]) for each in refused}) != 1:
        raise ValueError(f"{ISSUE_PAGE} refuses no {client} send naming no identity ARN by one API, on one action and "
                         f"one type: its capture changed")
    first = refused[0]
    return {"page": ISSUE_PAGE, "operation": "".join(part.title() for part in first["method"].split("_")),
            "client": client, "member": member, "action": first["action"], "type": first["type"],
            "calls": [{"policy": each["policy"], "label": each["label"], "type": each["type"],
                       "refusal": each["refusal"]} for each in refused]}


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


def _blob_path(model: dict, shape: str, given: dict, prefix: str = "") -> str | None:
    """The path, from the top of the request, of the one blob member `given` carries in the model's `shape`: the raw
    message of a v2 SendEmail (`Content.Raw.Data`); None where it carries none."""
    found = []
    for name, value in given.items():
        member = model["shapes"].get(shape, {}).get("members", {}).get(name)
        kind = model["shapes"].get(member["shape"], {}) if member else {}
        if kind.get("type") == "blob" and isinstance(value, str):
            found.append(prefix + name)
        elif kind.get("type") == "structure" and isinstance(value, dict):
            inner = _blob_path(model, member["shape"], value, prefix + name + ".")
            if inner is not None:
                found.append(inner)
    return found[0] if len(found) == 1 else None


def _header_lines(message: str) -> list[tuple[str, str]]:
    """The header lines of a raw message, each its name and value, a folded line unfolded."""
    lines: list[tuple[str, str]] = []
    for line in re.split(r"\r?\n", message):
        if not line:
            break
        if line[0] in " \t" and lines:
            lines[-1] = (lines[-1][0], lines[-1][1] + line)
        elif ":" in line:
            name, value = line.split(":", 1)
            lines.append((name, value.strip()))
    return lines


def _bare(address: str) -> str:
    """An address as its bare address: what its last angle brackets hold, else itself."""
    angled = re.search(r"<([^<>]*)>\s*$", address)
    return angled.group(1) if angled else address.strip()


def _named_lines(row: dict) -> list[str]:
    """The header lines a row of the table names the address of: its quoted address ("From"), or each recipient it
    names (To:, "CC", "BCC")."""
    recipients = RECIPIENTS_RE.match(row["description"])
    if recipients is not None:
        return [name.strip().strip('"').rstrip(":") for name in re.split(r", and |, | and ", recipients.group("names"))]
    quoted = QUOTED_RE.search(row["description"])
    return [quoted.group("name")] if quoted is not None else []


def raw_lines(capture: str, table: list[dict], keys: dict[tuple[str, str], dict], models: dict[str, dict],
              identity: str) -> dict:
    """What the capture says the one operation it sends (v2's SendEmail) takes from its raw message's header lines
    where it leaves out a member a key is read from, with the reading of each such key from those lines (`headers` of
    its request): the line a refusal of a send leaving the member out says the message lacks ("Missing required header
    'From'."), which a row of the table names the address of, where a send leaving the member out whose message
    carries the line gets past that refusal, read as AWS's emulator reads the key in a raw message, the lines it reads
    naming the capture's. A line the capture refuses two of has to be one the emulator reads once; a refusal naming the
    sender has to name the line's address where the send leaves its member out and the member's where it gives it, for
    the line of the key naming the sending identity (`identity`)."""
    document = json.loads(capture)
    emulated = {entry["key"]: entry for entry in json.loads(EMULATOR_SOURCE.read_text(encoding="utf-8"))["keys"]}
    sent = {(step.get("service"), step.get("operation")) for step in document.get("steps", [])}
    client, operation = next(iter(sent)) if len(sent) == 1 else (None, None)
    model = models.get(client, {})
    if operation not in model.get("operations", {}):
        raise ValueError(f"{CAPTURE_PAGE} sends {len(sent)} operations, not one botocore models: its capture changed")
    shape = model["operations"][operation]["input"]["shape"]
    read = {key: {path.split(".", 1)[0] for path in entry["request"][operation]["paths"]}
            for (key, each), entry in keys.items() if each == client and operation in entry["request"]}
    steps, blobs = [], set()
    for step in document.get("steps", []):
        given = step.get("input", {}).get("body", {})
        if not isinstance(given, dict):
            continue
        blob = _blob_path(model, shape, given)
        if blob is None:
            continue
        blobs.add(blob)
        value = given
        for part in blob.split("."):
            value = value[part]
        lines = _header_lines(base64.b64decode(value).decode("utf-8", "replace"))
        steps.append({"index": step.get("index"),
                      "leaves": sorted({member for members in read.values() for member in members} - set(given)),
                      "lines": [name for name, _ in lines],
                      "answer": (step.get("output", {}).get("body") or {}).get("message", ""),
                      "values": [(name, each) for name, each in lines], "given": given})
    if len(blobs) != 1:
        raise ValueError(f"{CAPTURE_PAGE} sends {len(blobs)} kinds of raw message, not one: its capture changed")
    blob = blobs.pop()
    stood: list[dict] = []
    for step in steps:
        missing = MISSING_RE.match(step["answer"])
        if missing is None:
            continue
        line = missing.group("line")
        named = sorted(row["key"] for row in table if row["key"] in read
                       and line.lower() in (name.lower() for name in _named_lines(row)))
        members = sorted({member for key in named for member in read[key]})
        passed = [other["index"] for other in steps if set(members) <= set(other["leaves"])
                  and line in other["lines"] and MISSING_RE.match(other["answer"]) is None]
        if not named or not set(members) <= set(step["leaves"]) or line in step["lines"] or not passed:
            raise ValueError(f"{CAPTURE_PAGE} refuses step {step['index']} for no '{line}' line, which no row names, "
                             f"whose member the send gives, or which no send leaving the member out gets past: its "
                             f"capture changed")
        read_as = {}
        for key in named:
            readings = {(tuple(given["headers"]["names"]), given["headers"]["instances"])
                        for given in emulated.get(key, {}).get("request", {}).values() if "headers" in given}
            names, instances = readings.pop() if len(readings) == 1 else ((), None)
            if line.lower() not in (name.lower() for name in names):
                raise ValueError(f"AWS's emulator reads {key} in a raw message from no '{line}' line, or in two ways, "
                                 f"which {CAPTURE_PAGE} says stands in for its member: the sources disagree")
            read_as[key] = {"in": blob, "names": list(names), "instances": instances}
        stood.append({"line": line, "members": members, "keys": named, "refused": step["index"], "passed": passed,
                      "read": read_as})
    if not stood:
        raise ValueError(f"{CAPTURE_PAGE} refuses no raw send for a header line its message lacks: its capture changed")
    for step in steps:
        once = ONE_RE.match(step["answer"])
        if once is not None and not all(reading["instances"] == "first" for entry in stood
                                        if entry["line"].lower() == once.group("line").lower()
                                        for reading in entry["read"].values()):
            raise ValueError(f"{CAPTURE_PAGE} refuses two '{once.group('line')}' lines, which AWS's emulator reads "
                             f"every one of: the sources disagree")
        sender = UNVERIFIED_RE.match(step["answer"])
        if sender is None:
            continue
        for entry in stood:
            if identity not in entry["keys"]:
                continue
            member = entry["members"][0]
            carried = [_bare(each) for name, each in step["values"] if name.lower() == entry["line"].lower()]
            expected = step["given"].get(member) if member not in step["leaves"] else (carried or [None])[0]
            if sender.group("address") != expected:
                raise ValueError(f"{CAPTURE_PAGE} refuses step {step['index']} naming {sender.group('address')}, "
                                 f"not the address its {member if member not in step['leaves'] else entry['line']} "
                                 f"gives: its capture changed")
    return {"page": CAPTURE_PAGE, "operation": operation, "client": client, "in": blob, "task": document.get("task"),
            "lines": [{key: entry[key] for key in ("line", "members", "keys", "refused", "passed")}
                      for entry in stood],
            "steps": [{"index": step["index"], "leaves": step["leaves"], "lines": step["lines"],
                       "answer": step["answer"]} for step in steps],
            "read": {key: reading for entry in stood for key, reading in entry["read"].items()}}


def botocore_models() -> tuple[dict[str, dict], str]:
    """The botocore model of each SDK client, and the botocore they are of."""
    data, provenance = resolve_botocore_data(None)
    return {client: load_model(data, path) for client, path in MODELS.items()}, provenance


def read_all(fetch) -> dict[str, str]:
    """Every page the build reads, by URL: the guide's pages, the examples, the measurement, the capture, and the API
    reference page of each API read here (`unread`) and of each type its request links."""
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
    access = body(fetch(ACCESS), ACCESS)
    table = rows(access)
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
    sent = sending(access)
    measured = refusal(fetch(ISSUE), from_address, MODEL.parts[0], sent)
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
    identity = {"type": measured["type"], "key": "ses:FromAddress"}
    raw = raw_lines(fetch(CAPTURE), table, keys, models, identity["key"])
    for key, reading in raw.pop("read").items():
        keys[(key, raw["client"])]["request"][raw["operation"]]["headers"] = reading
    return {
        "_source": {
            "pages": [ACCESS, TRANSACTIONAL, SAMPLES_PAGE, ISSUE_PAGE, MANAGING, MAIL_MANAGER, CAPTURE_PAGE,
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
                    "each copied as it stands; the access page's sentences saying a policy on the email-sending "
                    "actions restricts the identities a user sends from, and the type of resource a published "
                    "measurement on AWS refuses each v2 SendEmail naming no identity ARN on; and each member the "
                    "transactional page's send leaves out, so SES uses the sending identity's default, which it "
                    "checks permission for, with the type its policy lists that by; and the configuration sets page's "
                    "and Mail Manager's sentences saying that default "
                    "applies to every message sent from the identity, the latter with the actions whose policy has to "
                    "include it; and, from a capture on AWS in AWS's evaluation suite, each header line of a v2 "
                    "SendEmail's raw message standing in for a member a key is read from that the request leaves out, "
                    "with the steps saying so, each key read from the lines AWS's emulator reads it from in a raw "
                    "message.",
        },
        "rows": table,
        "keys": sorted(keys.values(), key=lambda entry: (entry["key"], entry["client"])),
        "stated": statements,
        "sending": sent,
        "identity": identity,
        "measured": measured,
        "defaults": defaults,
        "applied": applies,
        "raw": raw,
    }


def stale(vendored: dict, access: str, transactional: str, samples: str, issue: str, managing: str,
          mail_manager: str, capture: str, fetch=fetch_url) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside: what
    regen_request_condition_keys.py --verify asks of every condition source, which reads `PAGES`; the API reference's
    pages are read here."""
    given = {ACCESS: access, TRANSACTIONAL: transactional, SAMPLES: samples, ISSUE: issue, MANAGING: managing,
             MAIL_MANAGER: mail_manager, CAPTURE: capture}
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
