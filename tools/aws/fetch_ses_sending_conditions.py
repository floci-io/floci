#!/usr/bin/env python3
"""Vendor where AWS's emulator of Amazon SES reads the condition keys of a send, and the identity it judges one on, into
tools/aws/sources/ses-sending-conditions.json, a source of the request condition key table and of the request resources
table.

AWS's Service Authorization Reference gives the sends `ses:FromAddress`, `ses:FromDisplayName`, `ses:Recipients` and
`ses:FeedbackAddress`, and the developer guide's page on controlling user access says what each restricts (the "From"
address, the recipient addresses "which include the To:, "CC", and "BCC" addresses", the "Return-Path" address); neither
says which member of a request gives one, nor does botocore. AWS's emulator of SES says so, in its module authorizing a
send:

    The keys this gate resolves from the request are the ones the IAM Service Authorization Reference lists for this
    service's email-sending actions ([`SENDING_CONDITION_KEYS`]), each taken from the message being sent

    The RESOURCE a send is judged against is the identity the message is sent FROM

    `arn:aws:ses:<region>:<account>:identity/<from address>`

    built from what the request carried rather than from a stored record

    https://github.com/aws/aws-emulator/tree/main/services/service-com-amazonaws-ses-simpleemailservice (CC0-1.0)

with, in `SendingRequest::new`, what each key is taken from (the bare address of the From value, its display name, the
bare address of each recipient and of the Return-Path), and, in each operation's handler, the members of its request,
and for a raw message the header lines of the message, it passes for each. AWS's evaluation suite, whose checks were
each verified against real AWS, records the same of a send:

    A From address outside the caller's `ses:FromAddress` condition gets AccessDenied; a named one reaches the identity
    gate (MessageRejected), ...

with the refusal "User '{user_arn}' is not authorized to perform 'ses:SendEmail' on resource
'arn:aws:ses:{ctx.region}:{account}:identity/{denied}'" for a send_email whose Source is that address.

    https://github.com/aws/aws-emulator-evaluation-suite/tree/main/behavioral/ses (CC0-1.0)

This script reads the emulator's source and the suite's check, never running either: the keys and the value of the
message each is taken from, how that value is read from what a handler passes, the resource a send is judged on, and,
in each operation handler passing a send to the authorization, the members of the request and the header lines of the
message each value comes from, a header line read at its first instance or at every one. It spells each member as
botocore's SES model names it, as the emulator's Rust names it in snake case. A source written otherwise than this
reading reads is refused, so a changed emulator fails rather than giving a reading, as is a suite check recording
another key, operation, member or resource. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_ses_sending_conditions.py           # rewrite the vendored file from the sources
    python3 tools/aws/fetch_ses_sending_conditions.py --verify  # online: the file still says what they do
"""
from __future__ import annotations

import ast
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import fetch_smithy_required_actions
import vendored_sources
from regen_partitions import resolve_botocore_data
from request_shapes import load_model

REPOSITORY = "https://github.com/aws/aws-emulator"
CRATE = "services/service-com-amazonaws-ses-simpleemailservice"
# The crate's handlers, one file each; the module list naming them is generated when the crate is built.
LISTING = f"https://api.github.com/repos/aws/aws-emulator/contents/{CRATE}/src/ops"
RAW = f"https://raw.githubusercontent.com/aws/aws-emulator/main/{CRATE}/src/"
AUTHORIZATION = RAW + "service/authorization.rs"
STATE = RAW + "state.rs"
SUITE = "https://github.com/aws/aws-emulator-evaluation-suite/tree/main/behavioral/ses"
CHECK = ("https://raw.githubusercontent.com/aws/aws-emulator-evaluation-suite/main/behavioral/ses/"
         "check_iam_from_address_condition_gates_a_real_signed_send.py")
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/ses-sending-conditions.json"
MODEL = Path("ses/2010-12-01")
# What the sources say, the fields a refresh compares; the date they were read on is no change.
FIELDS = ("keys", "identity", "measured")

KEY = r"[a-z0-9-]+:[A-Za-z]+"
# A comment, a string literal or a character literal of Rust, whose text the structure read below never looks into.
LITERAL_RE = re.compile(r"//[^\n]*|/\*.*?\*/|\"(?:\\.|[^\"\\])*\"|'(?:\\.|[^\\'\n])'", re.S)
PAIRS = {"(": ")", "[": "]", "{": "}"}
STRING_CONSTANT_RE = re.compile(r"\bconst (?P<name>[A-Z_]+): &str = \"(?P<value>[^\"\\]*)\";")
ARRAY_CONSTANT_RE = re.compile(r"\bconst (?P<name>[A-Z_]+): \[&str; \d+\] = \[(?P<values>[^\]]*)\];")
NAMES_CONSTANT_RE = re.compile(r"\bconst (?P<name>[A-Z_]+): &\[&str\] = &\[(?P<values>[^\]]*)\];")

# How `SendingRequest::new` takes each of its values from what it is passed: the bare address of a value, of each
# value of a list, of an optional value, and the display name in front of a value.
READINGS = (
    (re.compile(r"^crate::state::addr_spec\((?P<parameter>\w+)\)\.to_string\(\)$"), "addrSpec"),
    (re.compile(r"^(?P<parameter>\w+)\.iter\(\)\.map\(\|(?P<each>\w+)\|crate::state::addr_spec\((?P=each)\)"
                r"\.to_string\(\)\)\.collect\(\)$"), "addrSpec"),
    (re.compile(r"^(?P<parameter>\w+)\.map\(\|(?P<each>\w+)\|crate::state::addr_spec\((?P=each)\)\.to_string\(\)\)$"),
     "addrSpec"),
    (re.compile(r"^display_name\((?P<parameter>\w+)\)$"), "displayName"),
)
# What a handler passes `SendingRequest::new`: a member of its request, read as it is or behind another value it
# stands in for when left out, or a value the handler read before into a variable.
MEMBER_RE = re.compile(r"^&?input\.(?P<member>\w+)(?:\.as_deref\(\)|\.as_str\(\))?$")
MEMBER_OR_RE = re.compile(r"^input\.(?P<member>\w+)\.as_deref\(\)\.unwrap_or\((?P<otherwise>.+)\)$")
VARIABLE_RE = re.compile(r"^&?(?P<variable>\w+)(?:\.as_deref\(\))?(?:\.unwrap_or_default\(\))?$")
# What a handler reads into such a variable: the recipients of a destination of its request, those of each destination
# of a list of them, the bare address of each value of a list (with the message's recipient lines read where it holds
# none), and the first instance of a header line of the message.
RECIPIENTS_RE = re.compile(r"^crate::state::destination_recipients\(&input\.(?P<member>\w+)\)$")
EACH_RECIPIENTS_RE = re.compile(r"^input\.(?P<member>\w+)\.iter\(\)\.flat_map\(\|(?P<each>\w+)\|\{?"
                                r"crate::state::destination_recipients\(&(?P=each)\.(?P<destination>\w+)\)\}?\)"
                                r"\.collect\(\)$")
ADDRESSES_RE = re.compile(r"^input\.(?P<member>\w+)\.as_deref\(\)\.unwrap_or_default\(\)\.iter\(\)"
                          r"\.map\(\|(?P<each>\w+)\|crate::state::addr_spec\((?P=each)\)\.to_string\(\)\)"
                          r"\.collect\(\)$")
FIRST_HEADER_RE = re.compile(r"^::mailparse::MailHeaderMap::get_first_value\(headers,(?P<header>[A-Z_]+)\)$")
# A raw message's header lines are those of the message its request carries.
RAW_RE = re.compile(r"\blet raw = input\.(?P<member>\w+)\.(?P<field>\w+)\.as_slice\(\);")
PARSED_RE = re.compile(r"\blet Ok\(message\) = ::mailparse::parse_mail\(raw\) else\b")
HEADERS_RE = re.compile(r"\blet headers = message\.headers\.as_slice\(\);")

CHECK_SENTENCE_RE = re.compile(rf"A From address outside the caller's `(?P<key>{KEY})` condition gets AccessDenied")
REFUSAL_RE = re.compile(rf"is not authorized to perform '(?P<action>{KEY})' on resource "
                        r"'arn:aws:(?P<service>[a-z0-9-]+):\{[^}]+\}:\{[^}]+\}:(?P<type>[a-z-]+)"
                        r"/\{(?P<variable>\w+)\}'$")


def masked(source: str) -> str:
    """`source` with every comment and literal blanked out, each place kept, so a place in one is the same in both."""
    return LITERAL_RE.sub(lambda found: re.sub(r"[^\n]", " ", found.group(0)), source)


def closing(code: str, at: int) -> int:
    """The place of the bracket closing the one at `at`."""
    depth = 0
    for index in range(at, len(code)):
        if code[index] in PAIRS:
            depth += 1
        elif code[index] in PAIRS.values():
            depth -= 1
            if depth == 0:
                return index
    raise ValueError(f"the bracket at {at} is never closed")


def parts(code: str) -> list[str]:
    """The comma-separated parts of `code`, a comma between brackets separating none, without their whitespace."""
    found, depth, start = [], 0, 0
    for index, char in enumerate(code):
        if char in PAIRS:
            depth += 1
        elif char in PAIRS.values():
            depth -= 1
        elif char == "," and depth == 0:
            found.append(code[start:index])
            start = index + 1
    found.append(code[start:])
    return [re.sub(r"\s+", "", part) for part in found if part.strip()]


def body(code: str, signature: str, where: str, start: int = 0, end: int | None = None) -> tuple[int, int]:
    """The span, braces outside, of the body of the one function or block `signature` begins in `code[start:end]`."""
    found = [each for each in re.finditer(signature, code[start:end])]
    if len(found) != 1:
        raise ValueError(f"{where}: {len(found)} places match {signature}, not one: its layout changed")
    opening = code.index("{", start + found[0].end() - 1)
    return opening + 1, closing(code, opening)


def constants(source: str, pattern: re.Pattern) -> dict[str, str]:
    """Each constant `pattern` finds outside a comment of `source`, by name: its text between the brackets or quotes."""
    code = masked(source)
    return {found.group("name"): found.group("value") if "value" in found.groupdict() else found.group("values")
            for found in pattern.finditer(source) if code[found.start():found.start() + 5] == "const"}


def strings(values: str) -> list[str]:
    """The string literals of an array constant's values."""
    return re.findall(r'"([^"\\]*)"', values)


def authorization(source: str) -> dict:
    """What the emulator's authorization of a send reads: each key, with the parameter of `SendingRequest::new` it is
    taken from and how, and the resource a send is judged on, with the key whose value names it."""
    code = masked(source)
    keys = constants(source, STRING_CONSTANT_RE)
    modeled = constants(source, NAMES_CONSTANT_RE).get("SENDING_CONDITION_KEYS")
    if modeled is None:
        raise ValueError(f"{AUTHORIZATION} declares no SENDING_CONDITION_KEYS: its layout changed")
    modeled_keys = [keys[name] for name in parts(modeled)]
    start, end = body(code, r"\bimpl SendingRequest\s*\{", AUTHORIZATION)
    new_start, new_end = body(code, r"\bpub fn new\(", AUTHORIZATION, start, end)
    signature = re.search(r"\bpub fn new\((?P<parameters>[^)]*)\)", code[start:end])
    parameters = [part.split(":", 1)[0] for part in parts(signature.group("parameters"))]
    fields_start, fields_end = body(code, r"\bSelf\s*\{", AUTHORIZATION, new_start, new_end)
    fields = {}
    for field in parts(code[fields_start:fields_end]):
        name, _, value = field.partition(":")
        reading = next(((found.group("parameter"), form) for pattern, form in READINGS
                        if (found := pattern.match(value))), None)
        if reading is None or reading[0] not in parameters:
            raise ValueError(f"{AUTHORIZATION}: SendingRequest::new sets {name} to {value}, which this reading does "
                             f"not read")
        fields[name] = {"parameter": reading[0], "form": reading[1]}
    context_start, context_end = body(code, r"\bfn condition_context\(&self\)", AUTHORIZATION, start, end)
    context = re.sub(r"\s+", " ", code[context_start:context_end])
    # A value a key is given that is no field itself is one bound to a field holding it, or to each value it holds.
    bound = {found.group("value") or found.group("each"): found.group("field") for found in
             re.finditer(r"(?:let Some\((?P<value>\w+)\) =|for (?P<each>\w+) in) &self\.(?P<field>\w+)", context)}
    taken = {}
    for found in re.finditer(r"\( ?(?P<key>[A-Z_]+)\.to_string\(\), ?(?P<value>[\w.]+)\.clone\(\),? ?\)", context):
        value = found.group("value")
        field = value.removeprefix("self.") if value.startswith("self.") else bound.get(value)
        if found.group("key") not in keys or field not in fields:
            raise ValueError(f"{AUTHORIZATION}: condition_context gives {found.group('key')} {value}, which this "
                             f"reading does not read")
        taken[keys[found.group("key")]] = field
    if sorted(taken) != sorted(modeled_keys):
        raise ValueError(f"{AUTHORIZATION}: condition_context gives {sorted(taken)}, SENDING_CONDITION_KEYS "
                         f"{sorted(modeled_keys)}")
    send_start, send_end = body(code, r"\bpub fn authorize_send<", AUTHORIZATION)
    resource = re.search(r"\blet resource = identity_arn\(region, &send\.(?P<field>\w+)\);", code[send_start:send_end])
    arn_start, arn_end = body(code, r"\bpub fn identity_arn\(region: &str, (?P<name>\w+): &str\)", AUTHORIZATION)
    named = re.search(r"\bpub fn identity_arn\(region: &str, (?P<name>\w+): &str\)", code).group("name")
    formatted = re.search(r'format!\("\{(?P<type>[A-Z_]+)\}/\{(?P<name>\w+)\}"\)', source[arn_start:arn_end])
    if resource is None or formatted is None or formatted.group("name") != named \
            or formatted.group("type") not in keys:
        raise ValueError(f"{AUTHORIZATION}: authorize_send judges a send on no identity_arn this reading reads")
    of = [key for key, field in taken.items() if field == resource.group("field")]
    if len(of) != 1 or fields[resource.group("field")]["form"] != "addrSpec":
        raise ValueError(f"{AUTHORIZATION}: a send is judged on {resource.group('field')}, which no one key holds")
    display = body(code, r"\bfn display_name\(value: &str\) -> Option<String>", AUTHORIZATION)
    if not re.search(r"::mailparse::addrparse\(value\)", code[display[0]:display[1]]) \
            or not re.search(r"\.display_name\.clone\(\)", code[display[0]:display[1]]):
        raise ValueError(f"{AUTHORIZATION}: display_name reads no display name of an address: its layout changed")
    return {"parameters": parameters,
            "keys": {key: fields[field] for key, field in taken.items()},
            "identity": {"type": keys[formatted.group("type")], "key": of[0]}}


def destination_fields(source: str) -> list[str]:
    """The members of a Destination `destination_recipients` reads the recipients of, in its order."""
    code = masked(source)
    start, end = body(code, r"\bpub fn destination_recipients\(destination: &crate::ops::types::Destination\)", STATE)
    flat = re.sub(r"\s+", "", code[start:end])
    found = re.fullmatch(r"\[(?P<lists>(?:destination\.\w+\.as_ref\(\),?)+)\]"
                         r"\.into_iter\(\)\.flatten\(\)\.flatten\(\)\.cloned\(\)\.collect\(\)", flat)
    if found is None:
        raise ValueError(f"{STATE}: destination_recipients reads its recipients otherwise: its layout changed")
    return re.findall(r"destination\.(\w+)\.as_ref\(\)", found.group("lists"))


def variable(code: str, name: str, before: int, where: str) -> tuple[str, int]:
    """The value the last `let` of `name` ahead of `before` gives it, without its whitespace, and where it ends."""
    found = list(re.finditer(rf"\blet (?:mut )?{name}(?:\s*:[^=;]+)?\s*=\s*", code[:before]))
    if not found:
        raise ValueError(f"{where}: no let of {name} ahead of the send's authorization")
    depth, index = 0, found[-1].end()
    while index < len(code):
        char = code[index]
        if char in PAIRS:
            depth += 1
        elif char in PAIRS.values():
            depth -= 1
        elif char == ";" and depth == 0:
            return re.sub(r"\s+", "", code[found[-1].end():index]), index
        index += 1
    raise ValueError(f"{where}: the let of {name} never ends")


def passed(source: str, code: str, argument: str, at: int, recipients: list[str], where: str) -> dict:
    """The members of the request, and the header lines of the message, a handler passes as `argument`."""
    if found := MEMBER_RE.match(argument):
        return {"members": [found.group("member")]}
    if found := MEMBER_OR_RE.match(argument):
        otherwise = passed(source, code, found.group("otherwise"), at, recipients, where)
        if otherwise.get("members"):
            raise ValueError(f"{where}: {argument} stands another member in for {found.group('member')}")
        return {"members": [found.group("member")], **otherwise}
    found = VARIABLE_RE.match(argument)
    if found is None:
        raise ValueError(f"{where}: the send passes {argument}, which this reading does not read")
    value, end = variable(code, found.group("variable"), at, where)
    if read := RECIPIENTS_RE.match(value):
        return {"members": [f"{read.group('member')}.{field}" for field in recipients]}
    if read := EACH_RECIPIENTS_RE.match(value):
        return {"members": [f"{read.group('member')}[].{read.group('destination')}.{field}" for field in recipients]}
    if read := ADDRESSES_RE.match(value):
        given = {"members": [read.group("member")]}
        lines = re.match(rf"\s*if {found.group('variable')}\.is_empty\(\)\s*\{{\s*for (?P<each>\w+) in "
                         rf"(?P<headers>[A-Z_]+)\s*\{{", code[end + 1:])
        if lines is not None:
            loop = end + 1 + lines.end() - 1
            if not re.search(rf"::mailparse::MailHeaderMap::get_all_values\(headers, {lines.group('each')}\)",
                             code[loop:closing(code, loop)]):
                raise ValueError(f"{where}: {found.group('variable')} is read from no header line of the message")
            names = constants(source, ARRAY_CONSTANT_RE).get(lines.group("headers"))
            if names is None:
                raise ValueError(f"{where}: no array constant {lines.group('headers')}")
            given["headers"] = {"names": strings(names), "instances": "every"}
        return given
    if read := FIRST_HEADER_RE.match(value):
        name = constants(source, STRING_CONSTANT_RE).get(read.group("header"))
        if name is None:
            raise ValueError(f"{where}: no string constant {read.group('header')}")
        return {"headers": {"names": [name], "instances": "first"}}
    raise ValueError(f"{where}: {found.group('variable')} is {value}, which this reading does not read")


def handler(source: str, parameters: list[str], recipients: list[str], where: str) -> dict[str, dict] | None:
    """What one operation handler passes the authorization of a send for each parameter of `SendingRequest::new`;
    None for one passing none. A header line is one of the message its request carries (`message`)."""
    code = masked(source)
    calls = list(re.finditer(r"\bSendingRequest::new\(", code))
    authorized = re.findall(r"\bauthorization::authorize_send\(", code)
    if not calls and not authorized:
        return None
    if len(calls) != 1 or len(authorized) != 1:
        raise ValueError(f"{where}: {len(authorized)} sends authorized with {len(calls)} SendingRequest, not one")
    opening = calls[0].end() - 1
    arguments = parts(code[opening + 1:closing(code, opening)])
    if len(arguments) != len(parameters):
        raise ValueError(f"{where}: SendingRequest::new is passed {len(arguments)} values, not {len(parameters)}")
    given = {parameter: passed(source, code, argument, opening, recipients, where)
             for parameter, argument in zip(parameters, arguments)}
    if any("headers" in each for each in given.values()):
        raw = RAW_RE.search(code)
        if raw is None or not PARSED_RE.search(code) or not HEADERS_RE.search(code):
            raise ValueError(f"{where}: header lines of no message the request carries")
        for each in given.values():
            if "headers" in each:
                each["headers"]["in"] = f"{raw.group('member')}.{raw.group('field')}"
    return given


def snake(name: str) -> str:
    """A member's name as the emulator's Rust, generated from the service's Smithy model, names it."""
    return re.sub(r"(?<=[a-z0-9])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])", "_", name).lower()


def spelled(model: dict, operation: str, path: str) -> str:
    """A path of the emulator's Rust (`destinations[].destination.to_addresses`) as botocore's model names it
    (`Destinations.*.Destination.ToAddresses`)."""
    shape = model["operations"][operation]["input"]["shape"]
    steps = []
    for step in path.split("."):
        each = step.endswith("[]")
        named = [member for member in model["shapes"][shape].get("members", {})
                 if snake(member) == step.removesuffix("[]")]
        if len(named) != 1:
            raise ValueError(f"{operation}'s request has {len(named)} members named {step} in Rust, not one")
        steps.append(named[0])
        shape = model["shapes"][shape]["members"][named[0]]["shape"]
        if each:
            if model["shapes"][shape].get("type") != "list":
                raise ValueError(f"{operation}'s {'.'.join(steps)} is no list")
            steps.append("*")
            shape = model["shapes"][shape]["member"]["shape"]
    return ".".join(steps)


def operation_named(model: dict, file: str) -> str:
    """The operation of botocore's model a handler's file is named for (`send_raw_email.rs`, SendRawEmail)."""
    named = [operation for operation in model["operations"] if snake(operation) == file.removesuffix(".rs")]
    if len(named) != 1:
        raise ValueError(f"botocore's SES model has {len(named)} operations named {file}, not one")
    return named[0]


def measured(check: str) -> dict:
    """What the suite's check records of a send: the key its policy's condition holds, the operation and member its
    send gives the From address in, and the action and resource type of the refusal of an address outside it."""
    tree = ast.parse(check)
    run = next((node for node in tree.body if isinstance(node, ast.FunctionDef) and node.name == "run"), None)
    said = re.sub(r"\s+", " ", ast.get_docstring(run) or "") if run is not None else ""
    sentence = CHECK_SENTENCE_RE.search(said)
    if sentence is None:
        raise ValueError(f"{CHECK} says nothing of a From address outside a condition: its layout changed")
    refusal = next((node.value for node in ast.walk(tree) if isinstance(node, ast.Assign)
                    and any(isinstance(target, ast.Name) and target.id == "expected_denied_msg"
                            for target in node.targets) and isinstance(node.value, ast.JoinedStr)), None)
    if refusal is None:
        raise ValueError(f"{CHECK} records no refusal of the denied address: its layout changed")
    written = "".join(part.value if isinstance(part, ast.Constant) else "{" + ast.unparse(part.value) + "}"
                      for part in refusal.values)
    refused = REFUSAL_RE.search(written)
    if refused is None:
        raise ValueError(f"{CHECK} records the refusal {written!r}, which names no resource of the address")
    # The send: the function the check sends with, passing its own parameter as one member of the request, and the
    # address of the refusal passed to it.
    sends = []
    for node in ast.walk(tree):
        if not isinstance(node, ast.FunctionDef) or len(node.args.args) != 1:
            continue
        parameter = node.args.args[0].arg
        for call in ast.walk(node):
            if isinstance(call, ast.Call) and isinstance(call.func, ast.Attribute):
                given = [keyword.arg for keyword in call.keywords
                         if isinstance(keyword.value, ast.Name) and keyword.value.id == parameter]
                if len(given) == 1:
                    sends.append((node.name, call.func.attr, given[0]))
    passes = {(call.func.id, call.args[0].id) for call in ast.walk(tree) if isinstance(call, ast.Call)
              and isinstance(call.func, ast.Name) and len(call.args) == 1 and isinstance(call.args[0], ast.Name)}
    found = [(method, member) for function, method, member in sends
             if (function, refused.group("variable")) in passes]
    if len(found) != 1:
        raise ValueError(f"{CHECK}: {len(found)} sends of the refused address, not one")
    return {"check": CHECK, "sentence": sentence.group(0), "key": sentence.group("key"), "method": found[0][0],
            "member": found[0][1], "action": refused.group("action"), "type": refused.group("type"),
            "refusal": written}


def fetch_url(url: str) -> str:
    """The text of `url`. The crate's list of handlers comes from api.github.com, so it is read as the Smithy models'
    commit is: with the environment's GITHUB_TOKEN, which goes to no other host."""
    return fetch_smithy_required_actions.fetch_url(url).decode("utf-8")


def read_all(fetch=fetch_url) -> dict[str, str]:
    """The crate's list of handlers, each handler, the authorization module, the state module and the suite's check."""
    listing = fetch(LISTING)
    handlers = [RAW + "ops/" + name for name in handler_files(listing)]
    return {LISTING: listing, **{url: fetch(url) for url in (AUTHORIZATION, STATE, CHECK, *handlers)}}


def handler_files(listing: str) -> list[str]:
    """The handlers' files of the crate's directory of them, as GitHub lists it."""
    entries = json.loads(listing)
    if not isinstance(entries, list):
        raise ValueError(f"{LISTING} lists no files: {str(entries)[:200]}")
    return sorted(entry["name"] for entry in entries
                  if entry.get("type") == "file" and entry["name"].endswith(".rs") and entry["name"] != "mod.rs")


def build(fetch, model: dict | None = None, provenance: str | None = None) -> dict:
    if model is None:
        data, provenance = resolve_botocore_data(None)
        model = load_model(data, MODEL)
    read = authorization(fetch(AUTHORIZATION))
    recipients = destination_fields(fetch(STATE))
    keys: dict[str, dict] = {key: {"key": key, "form": taken["form"], "request": {}}
                             for key, taken in sorted(read["keys"].items())}
    for file in handler_files(fetch(LISTING)):
        given = handler(fetch(RAW + "ops/" + file), read["parameters"], recipients, RAW + "ops/" + file)
        if given is None:
            continue
        operation = operation_named(model, file)
        for key, taken in read["keys"].items():
            each = given[taken["parameter"]]
            entry = {}
            if each.get("members"):
                entry["paths"] = [spelled(model, operation, member) for member in each["members"]]
            if "headers" in each:
                entry["headers"] = {"in": spelled(model, operation, each["headers"]["in"]),
                                    "names": each["headers"]["names"], "instances": each["headers"]["instances"]}
            keys[key]["request"][operation] = entry
    check = measured(fetch(CHECK))
    operation = operation_named(model, snake(check["method"]) + ".rs")
    from_key = keys.get(check["key"], {}).get("request", {}).get(operation, {})
    if check["key"] != read["identity"]["key"] or check["member"] not in from_key.get("paths", []) \
            or check["type"] != read["identity"]["type"] or check["action"] != f"ses:{operation}":
        raise ValueError(f"{CHECK} records {check['key']} from {operation}'s {check['member']}, judged on "
                         f"{check['action']} on a {check['type']}, which the emulator does not read")
    return {
        "_source": {
            "repository": f"{REPOSITORY}/tree/main/{CRATE}",
            "files": [AUTHORIZATION, STATE, LISTING],
            "suite": SUITE,
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "botocore": provenance,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "license": "CC0-1.0",
            "note": "AWS's emulator of SES: each condition key its authorization of a send reads, how it reads the key "
                    "(addrSpec: the bare address of each value; displayName: the display name in front of it), and, "
                    "for each operation passing a send to it, the members of the request (botocore's paths) and the "
                    "header lines of the raw message in 'in' (at the first instance, or at every one, an address "
                    "list) it reads the key from, a header line where the members hold no value; the resource a send "
                    "is judged on, the identity named by a key's value; and the evaluation suite's check recording "
                    "the same on real AWS.",
        },
        "keys": list(keys.values()),
        "identity": read["identity"],
        "measured": {**check, "operation": operation},
    }


# What the request condition key generator's online check reads first; `stale` reads the handlers they list.
PAGES = (LISTING, AUTHORIZATION, STATE, CHECK)


def stale(vendored: dict, listing: str, authorization_rs: str, state: str, check: str, fetch=fetch_url) -> bool:
    """Whether the sources now give something other than the vendored file, its date aside."""
    pages = {LISTING: listing, AUTHORIZATION: authorization_rs, STATE: state, CHECK: check}
    pages.update({RAW + "ops/" + name: fetch(RAW + "ops/" + name) for name in handler_files(listing)})
    return vendored_sources.stale(vendored, build(pages.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, read_all, FIELDS, fetch, build,
                                "AWS's emulator of SES and evaluation suite",
                                "request-condition-keys-sync iam-request-resources-sync",
                                lambda built: f"{len(built['keys'])} keys, "
                                              f"{len(built['keys'][0]['request'])} operations")


if __name__ == "__main__":
    sys.exit(main())
