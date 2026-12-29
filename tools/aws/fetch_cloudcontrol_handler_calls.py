#!/usr/bin/env python3
"""Vendor the calls each Cloud Control API resource handler makes, as AWS's emulator publishes them, into
tools/aws/sources/cloudcontrol-handler-calls.json, a source of the Cloud Control handler request table.

A resource type's schema lists the IAM actions a handler may need, and does not say which of them a request takes.
AWS's emulator says which calls each handler it implements makes: "a provider publishes the calls it really makes and
nothing else: a call it does not make is not a permission the work needs".

    fn handler_calls(&self, operation: &str) -> &'static [&'static str] {
        const CREATE: &[&str] = &["sqs:CreateQueue"];
        match operation {
            crate::state::OPERATION_CREATE => CREATE,
            _ => &[],
        }
    }

    https://github.com/aws/aws-emulator/tree/main/services/service-com-amazonaws-cloudcontrol-cloudapiservice (CC0-1.0)

This script reads each provider's source, never building or running it, and records by resource type the calls of each
operation, the SDK client the handler relays a refusal of (`relayed_client`), where it relays one, and the client and
status of the account it gives of a call it was withheld (`withheld_call_account`), where it gives one, a constant taken
from another module (`use super::log_groups::SDK_CLIENT;`) read there. A provider whose type name is not a constant is
recorded as unread. Beside them it records, from the resource schemas AWS publishes, the
properties of the type and those of its primary identifier, which name the resource a call is made on:

    https://schema.cloudformation.us-east-1.amazonaws.com/CloudformationSchema.zip

It also records how the emulator words a handler call that was refused (`refusals`), each sentence read from the
function returning it, a value it formats in from another function of the same file read as that function's text:

    pub fn denied_call(call: &str) -> String {
        format!("Access denied for operation '{call}'.")
    }

- `downstreamFailure`: the sentence of a handler stating its own about the call it was making (`downstream_failure`),
  which names the call's operation without its namespace;
- `deniedCall`: the sentence of a read handler refused a call (`denied_call`);
- `handlerFailure`: the envelope a synchronous refusal carries a handler's verdict in (`handler_failure_message`);
- `relayed`: a refusal a handler relays its client's rendering of (`relayed_refusal_message`, the workspace's one
  rendering in `services/common/src/relayed_refusal.rs`), with the status a create relays a denied call with and the
  attempts of a call made once (`RelayedCall::once`);
- `createCode` and `failedCallCode`: the handler error code a denied call is reported under on the path that creates,
  and on every other path (`of_withheld_call`);
- `readCode`, `readError` and `readStatus`: those of a denied read (`withheld_read_refusal`, answered as the scaffold's
  `AccessDenied` by `ops/get_resource.rs`, its code and status the constants `scaffolded.rs` answers it with);
- `listingCode`, `listingError` and `listingStatus`: those of a denied listing (`withheld_listing_refusal`, the modeled
  error `ops/list_resources.rs` returns it as, at the status that file's documentation gives the error, as the
  scaffold puts that status on the wire, `wire_status`). A listing's detail is the provider's account of the call, or
  else the handler's own sentence about it;
- `mintedSession`: that a role's handler calls are made as a session of it whose name is minted for the request, as a
  request's token is (`session_name` in `native/role_permissions.rs` returning `crate::state::mint_token()`, a fresh
  UUID), the session a refusal of such a call names.

AWS's emulator does not refuse a role CloudFormation cannot assume, which "may belong to another account". AWS's
evaluation suite records what AWS answers it with (`unassumableRole`): every check of a Cloud Control group that takes
a refusal apart into its code and its message, holds the code to one string and the message to its start and its end,
and words, in its failure text, what stands between them as a mask:

    code, message = got
    assert code == "AccessDeniedException", (...)
    assert message.startswith(_DENIED_PREFIX) and message.endswith(_DENIED_SUFFIX), (
        f"the refusal message does not read '{_DENIED_PREFIX}<role ARN>{_DENIED_SUFFIX}'"
    )

    https://github.com/aws/aws-emulator-evaluation-suite/tree/main/behavioral (CC0-1.0)

The message's place is the mask, its spaces as underscores (`{role_ARN}`); the status is the one the emulator's
scaffold answers that code with, as for a denied read. Checks recording it two ways fail the read.

Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_cloudcontrol_handler_calls.py           # rewrite the vendored file
    python3 tools/aws/fetch_cloudcontrol_handler_calls.py --verify  # online: the file still says what AWS does
"""
from __future__ import annotations

import ast
import json
import re
import sys
import zipfile
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_access_denied_forms import ARCHIVE, MASK_RE, SUITE, checks, fetch_archive, text as check_text
from fetch_eks_conditions import fetch_url
from regen_cfn_handler_permissions import fetch_schemas
from regen_cfn_schema_surface import ARCHIVE_URL

EMULATOR = ("https://github.com/aws/aws-emulator/tree/main/services/"
            "service-com-amazonaws-cloudcontrol-cloudapiservice/src/state/native")
SOURCE = ("https://raw.githubusercontent.com/aws/aws-emulator/main/services/"
          "service-com-amazonaws-cloudcontrol-cloudapiservice/src/")
RAW = SOURCE + "state/"
PROVIDERS = RAW + "native.rs"
STATE = SOURCE + "state.rs"
RELAYED = "https://raw.githubusercontent.com/aws/aws-emulator/main/services/common/src/relayed_refusal.rs"
GET_RESOURCE = SOURCE + "ops/get_resource.rs"
LIST_RESOURCES = SOURCE + "ops/list_resources.rs"
SCAFFOLDED = SOURCE + "scaffolded.rs"
REFUSALS_FROM = (PROVIDERS, STATE, RELAYED, GET_RESOURCE, LIST_RESOURCES, SCAFFOLDED)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/cloudcontrol-handler-calls.json"
# What --verify compares, the file's date aside.
FIELDS = ("types", "unread", "refusals")
PROPERTY = "/properties/"

# What braces are not counted in, and comments, which hold code of their own.
TOKEN = re.compile(r'(?P<comment>//[^\n]*|/\*.*?\*/)|r#".*?"#|"(?:\\.|[^"\\])*"|\'(?:\\.|[^\'\\])\'', re.S)
MODULE = re.compile(r"^(?:pub(?:\([a-z]+\))? )?mod (\w+);", re.M)
TEXT_CONSTANT = re.compile(r'const (\w+): &(?:\'static )?str = "([^"]*)";')
LIST_CONSTANT = re.compile(r"const (\w+): &\[&str\] = &\[(.*?)\];", re.S)
PROVIDER = re.compile(r"impl NativeResourceProvider for (\w+)[^{]*(?=\{)")
OPERATION = r"crate::state::(?:OPERATION|ACTION)_(?:CREATE|READ|UPDATE|DELETE|LIST)"
ARM = re.compile(rf"\|?\s*({OPERATION}(?:\s*\|\s*{OPERATION})*)\s*=>\s*(\w+),")
NO_CALL_ARM = re.compile(r"_\s*=>\s*&\[\],")
CALL = re.compile(r"[a-z0-9-]+:[A-Za-z0-9]+")
STATUS_CONSTANT = re.compile(r"const (\w+): u16 = (\d+);")
STRING = re.compile(r'"((?:\\.|[^"\\])*)"', re.S)
USE_SUPER = re.compile(r"^use super::(\w+)::(\w+);", re.M)
NATIVE_CODE = re.compile(r"native::(\w+)")
ACCOUNT = re.compile(r"Some\(relayed_refusal_message\(\s*sentence,\s*"
                     r"RelayedCall::once\((\w+),\s*crate::state::(\w+)\),?\s*\)\)", re.S)


def code(source: str) -> str:
    """The source without its comments."""
    return TOKEN.sub(lambda token: "" if token["comment"] else token[0], source)


def block(source: str, start: int) -> str:
    """What the braces opening at `start` hold."""
    blank = TOKEN.sub(lambda token: " " * len(token[0]), source)
    depth = 0
    for at in range(start, len(blank)):
        depth += {"{": 1, "}": -1}.get(blank[at], 0)
        if depth == 0:
            return source[start + 1:at]
    raise ValueError("a block is never closed")


def function(body: str, name: str) -> str | None:
    """The body of the function `name`, or None when the provider leaves it to the trait."""
    found = re.search(rf"fn {name}\([^{{]*(?=\{{)", body)
    return block(body, found.end()).strip() if found else None


def handler_calls(where: str, body: str, texts: dict[str, str]) -> dict[str, list[str]]:
    """The calls of each operation, by the operation's name."""
    lists = {}
    for name, items in LIST_CONSTANT.findall(body):
        calls = [item.strip() for item in items.split(",") if item.strip()]
        lists[name] = [item[1:-1] if item.startswith('"') else texts.get(item, item) for item in calls]
    matched = re.search(r"match operation (?=\{)", body)
    if matched is None:
        raise ValueError(f"{where} does not give its calls by operation")
    arms = block(body, matched.end())
    # Every arm is read, so a call written another way fails rather than going missing.
    if NO_CALL_ARM.sub("", ARM.sub("", arms)).strip():
        raise ValueError(f"{where} gives its calls in a way this script does not read: {arms.strip()}")
    found = {}
    for operations, name in ARM.findall(arms):
        if not lists.get(name) or not all(CALL.fullmatch(call) for call in lists[name]):
            raise ValueError(f"{where} names the calls {name}, which are not '<service>:<operation>' strings")
        for operation in operations.split("|"):
            found[operation.strip().rsplit("_", 1)[1].lower()] = lists[name]
    return found


def providers(module: str, source: str, constants: dict[str, dict[str, str]],
              statuses: dict[str, str]) -> tuple[dict[str, dict], list[str]]:
    """What each provider of the module publishes, by resource type, and those naming their type by no constant: a
    text constant is the module's own or one it takes from another module (`use super::<module>::<NAME>;`), each
    module's in `constants`; a status is a constant of state.rs, in `statuses`."""
    source = code(source)
    texts = dict(constants[module])
    for other, name in USE_SUPER.findall(source):
        if name in constants.get(other, {}):
            texts[name] = constants[other][name]
    found, unread = {}, []
    for provider in PROVIDER.finditer(source):
        where, body = f"{module}.rs {provider[1]}", block(source, provider.end())
        calls = function(body, "handler_calls")
        if calls is None:
            continue
        resource_type = texts.get(function(body, "type_name") or "")
        if resource_type is None:
            unread.append(where)
            continue
        entry: dict = {"calls": handler_calls(where, calls, texts)}
        client = function(body, "relayed_client")
        if client is not None:
            named = re.fullmatch(r"Some\((\w+)\)", client)
            if named is None or named[1] not in texts:
                raise ValueError(f"{where} relays a client this script does not read: {client}")
            entry["client"] = texts[named[1]]
        account = function(body, "withheld_call_account")
        if account is not None:
            rendered = ACCOUNT.fullmatch(account)
            if rendered is None or rendered[1] not in texts or rendered[2] not in statuses:
                raise ValueError(f"{where} gives an account of a withheld call this script does not read: {account}")
            entry["account"] = {"client": texts[rendered[1]], "status": int(statuses[rendered[2]])}
        found[resource_type] = entry
    return found, unread


def blanked(source: str) -> str:
    """The source with its strings, characters and comments blanked out, the same length."""
    return TOKEN.sub(lambda token: " " * len(token[0]), source)


def arguments(text: str) -> list[str]:
    """A call's arguments, split at the commas no bracket holds."""
    blank, depth, start, found = blanked(text), 0, 0, []
    for at, character in enumerate(blank):
        depth += {"(": 1, "[": 1, "{": 1, ")": -1, "]": -1, "}": -1}.get(character, 0)
        if character == "," and depth == 0:
            found.append(text[start:at].strip())
            start = at + 1
    return found + ([text[start:].strip()] if text[start:].strip() else [])


def last_expression(body: str) -> str:
    """What a function's body returns: what follows its last statement."""
    blank, depth, end = blanked(body), 0, -1
    for at, character in enumerate(blank):
        depth += {"(": 1, "[": 1, "{": 1, ")": -1, "]": -1, "}": -1}.get(character, 0)
        if character == ";" and depth == 0:
            end = at
    return body[end + 1:].strip()


def literal(text: str, where: str) -> str:
    """A Rust string literal's text: a line ending in a backslash goes on past the next line's leading blanks."""
    found = STRING.fullmatch(text)
    if found is None:
        raise ValueError(f"{where} formats {text!r}, which is no string literal")
    joined = re.sub(r"\\\n\s*", "", found[1])
    if "\\" in joined.replace('\\"', ""):
        raise ValueError(f"{where} formats an escape this script does not read: {joined!r}")
    return joined.replace('\\"', '"')


def returned(source: str, name: str, texts: dict[str, str], where: str) -> str:
    """What the function `name` of `source` returns, as text: each value it formats in by name as `{name}`, a text
    constant as its text, a field as `{field}`, and the value of another function of the source as what that one
    returns."""
    body = function(source, name)
    if body is None:
        raise ValueError(f"{where} has no function {name}")
    tail = last_expression(body)
    formatted = re.fullmatch(r"format!\((.*)\)", tail, re.S)
    if formatted is None:
        called = re.fullmatch(r"(\w+)\((.*)\)", tail, re.S)
        if called is None or function(source, called[1]) is None:
            raise ValueError(f"{where}'s {name} returns {tail!r}, which this script does not read")
        return returned(source, called[1], texts, where)
    template, *values = arguments(formatted[1])
    values = iter(values)

    def filled(part: re.Match) -> str:
        if part[1]:
            return texts.get(part[1], "{" + part[1] + "}")
        value = next(values, None)
        called = re.fullmatch(r"&?(\w+)\((.*)\)", value or "", re.S)
        if called is not None and function(source, called[1]) is not None:
            return returned(source, called[1], texts, where)
        field = re.fullmatch(r"\w+\.(\w+)", value or "")
        if field is None:
            raise ValueError(f"{where}'s {name} formats in {value!r}, which this script does not read")
        return "{" + field[1] + "}"

    text = re.sub(r"\{(\w*)}", filled, literal(template, f"{where}'s {name}"))
    if next(values, None) is not None:
        raise ValueError(f"{where}'s {name} formats in more values than it has places for")
    return text


def native_code(text: str, codes: dict[str, str], where: str) -> str:
    """The handler error code a `native::<CONSTANT>` names."""
    found = NATIVE_CODE.fullmatch(text.strip())
    if found is None or found[1] not in codes:
        raise ValueError(f"{where} names the handler error code {text!r}, which is no constant of native.rs")
    return codes[found[1]]


def path_codes(state: str, codes: dict[str, str]) -> tuple[str, str]:
    """The handler error code a denied call is reported under on the path that creates, and on every other path
    (`of_withheld_call`), which reports the handler's own sentence about the call."""
    withheld = function(state, "of_withheld_call") or ""
    create = re.search(r"if operation == OPERATION_CREATE (?=\{)", withheld)
    if create is None:
        raise ValueError("state.rs no longer tells the create path's denied call from the others'")
    created = block(withheld, create.end())
    others = withheld[create.end() + len(created) + 2:]
    create_code = re.findall(r"\bcode: (native::\w+)", created)
    other_code = re.findall(r"\bcode: (native::\w+),\s*detail: native::downstream_failure\(", others)
    if len(create_code) != 1 or len(other_code) != 1:
        raise ValueError("state.rs no longer gives each path's denied call one handler error code")
    return (native_code(create_code[0], codes, "of_withheld_call's create"),
            native_code(other_code[0], codes, "of_withheld_call"))


def verdict(state: str, name: str, detail: str, codes: dict[str, str]) -> str:
    """The handler error code the synchronous verdict `name` returns is reported under, its detail `detail`."""
    called = re.fullmatch(r"handler_failure_message\((.*)\)", last_expression(function(state, name) or ""), re.S)
    parts = arguments(called[1]) if called else []
    if len(parts) != 4 or parts[0] != "type_name" or not re.fullmatch(detail, parts[1]):
        raise ValueError(f"state.rs's {name} no longer returns a handler verdict this script reads")
    return native_code(parts[2], codes, f"state.rs's {name}")


def arm(scaffolded: str, name: str, variant: str) -> str:
    """What the arm of `variant` returns in the function `name` of scaffolded.rs."""
    found = re.search(rf"Self::{variant}\((?:_|e)\) => ([\w()., ]+?),?\n", function(scaffolded, name) or "")
    if found is None:
        raise ValueError(f"scaffolded.rs's {name} no longer answers {variant} in a way this script reads")
    return found[1]


def errors(get_resource: str, list_resources: str, scaffolded: str) -> dict:
    """The error a refused read and a refused listing answer with, and its status: a read's is the scaffolded
    `AccessDenied` (`Scaffolded::access_denied`), its code and status the constants its arms answer with; a listing's
    is the modeled error it returns, at the status the operation's documentation gives it, as the scaffold puts that
    status on the wire (`wire_status`)."""
    raw_listing, get_resource, list_resources = list_resources, code(get_resource), code(list_resources)
    scaffolded = code(scaffolded)
    texts, statuses = dict(TEXT_CONSTANT.findall(scaffolded)), dict(STATUS_CONSTANT.findall(scaffolded))
    if (not re.search(r"Scaffolded::access_denied\(\s*crate::state::withheld_read_refusal\(", get_resource)
            or "Self::AccessDenied(" not in (function(scaffolded, "access_denied") or "")):
        raise ValueError("get_resource.rs no longer refuses a denied read as the scaffold's AccessDenied")
    read_error, read_status = arm(scaffolded, "shape_name", "AccessDenied"), arm(scaffolded, "http_status",
                                                                                  "AccessDenied")
    listing = re.search(r"ListResourcesErrorModeled::(\w+)\(\s*(\w+) \{\s*message: Some\("
                        r"crate::state::withheld_listing_refusal\(", list_resources)
    if listing is None or listing[1] != listing[2]:
        raise ValueError("list_resources.rs no longer refuses a denied listing as one modeled error")
    documented = re.search(rf"^//! \* `{listing[1]}` \(HTTP (\d+)\)", raw_listing, re.M)
    wire = re.fullmatch(r"if modelled == (\w+) \|\| modelled == (\w+) \{\s*(\w+)\s*\} else \{\s*modelled\s*\}",
                        function(scaffolded, "wire_status") or "")
    if (read_error not in texts or read_status not in statuses or documented is None or wire is None
            or arm(scaffolded, "http_status", "Modeled") != "wire_status(e.http_status())"
            or not {wire[1], wire[2], wire[3]} <= set(statuses)):
        raise ValueError("scaffolded.rs no longer answers a refusal with a code and status this script reads")
    modelled = int(documented[1])
    listing_status = int(statuses[wire[3]]) if modelled in {int(statuses[wire[1]]), int(statuses[wire[2]])} \
        else modelled
    return {"readError": texts[read_error], "readStatus": int(statuses[read_status]),
            "listingError": listing[1], "listingStatus": listing_status}


def refusals(native: str, state: str, relayed: str, get_resource: str, list_resources: str,
             scaffolded: str) -> dict:
    """How the emulator words a refused handler call, by the place each sentence goes."""
    native, state, relayed = code(native), code(state), code(relayed)
    codes = dict(TEXT_CONSTANT.findall(native))
    create_code, failed_call_code = path_codes(state, codes)
    listing = function(state, "withheld_listing_refusal") or ""
    if (".withheld_call_account(withheld.refusal())" not in listing
            or ".unwrap_or_else(|| native::downstream_failure(withheld.call()))" not in listing):
        raise ValueError("state.rs no longer words a denied listing by the provider's account or its own sentence")
    downstream = function(native, "downstream_failure") or ""
    if not re.match(r"let operation = call\.rsplit_once\(':'\)", downstream):
        raise ValueError("native.rs no longer names a downstream failure by the operation of its call")
    once = re.search(r"RelayedCall::once\(client, (\w+)\)", function(state, "of_withheld_call") or "")
    statuses = dict(STATUS_CONSTANT.findall(state))
    attempts = re.search(r"\battempts: (\d+)", function(relayed, "once") or "")
    if once is None or once[1] not in statuses or attempts is None:
        raise ValueError("state.rs no longer relays a denied create's call once with a status this script reads")
    return {
        "downstreamFailure": returned(native, "downstream_failure", {}, "native.rs"),
        "deniedCall": returned(native, "denied_call", {}, "native.rs"),
        "handlerFailure": returned(state, "handler_failure_message", dict(TEXT_CONSTANT.findall(state)), "state.rs"),
        "relayed": returned(relayed, "relayed_refusal_message", {}, "relayed_refusal.rs"),
        "deniedCallStatus": int(statuses[once[1]]),
        "relayedAttempts": int(attempts[1]),
        "createCode": create_code,
        "failedCallCode": failed_call_code,
        "readCode": verdict(state, "withheld_read_refusal", r"&native::denied_call\(withheld\.call\(\)\)", codes),
        "listingCode": verdict(state, "withheld_listing_refusal", r"&detail", codes),
        **errors(get_resource, list_resources, scaffolded),
    }


def taken_apart(function: ast.AST) -> dict[str, str]:
    """By the name a function binds a refusal's message to, the name it binds its code to, where the two are taken
    from one value (`code, message = got`)."""
    pairs = {}
    for node in ast.walk(function):
        if (isinstance(node, ast.Assign) and len(node.targets) == 1 and isinstance(node.targets[0], ast.Tuple)
                and len(node.targets[0].elts) == 2 and all(isinstance(e, ast.Name) for e in node.targets[0].elts)):
            pairs[node.targets[0].elts[1].id] = node.targets[0].elts[0].id
    return pairs


def bounds(test: ast.AST) -> tuple[str, ast.AST, ast.AST] | None:
    """The name a test holds to a start and an end, and the two (`m.startswith(a) and m.endswith(b)`)."""
    if not (isinstance(test, ast.BoolOp) and isinstance(test.op, ast.And) and len(test.values) == 2):
        return None
    held = []
    for call, method in zip(test.values, ("startswith", "endswith")):
        if not (isinstance(call, ast.Call) and isinstance(call.func, ast.Attribute) and call.func.attr == method
                and isinstance(call.func.value, ast.Name) and len(call.args) == 1 and not call.keywords):
            return None
        held.append((call.func.value.id, call.args[0]))
    return (held[0][0], held[0][1], held[1][1]) if held[0][0] == held[1][0] else None


def held_to(function: ast.AST, name: str) -> list[str]:
    """Each string a function's assertions hold `name` equal to (`assert code == "AccessDeniedException"`)."""
    return [node.test.comparators[0].value for node in ast.walk(function)
            if isinstance(node, ast.Assert) and isinstance(node.test, ast.Compare)
            and isinstance(node.test.left, ast.Name) and node.test.left.id == name
            and len(node.test.ops) == 1 and isinstance(node.test.ops[0], ast.Eq)
            and isinstance(node.test.comparators[0], ast.Constant) and isinstance(node.test.comparators[0].value, str)]


def strings(assignments, bound: dict[str, str]) -> dict[str, str]:
    """`bound` with the text of each string the assignments, in their order, give one name."""
    bound = dict(bound)
    for node in assignments:
        if isinstance(node, ast.Assign) and len(node.targets) == 1 and isinstance(node.targets[0], ast.Name):
            worded = check_text(node.value, bound)
            if worded is not None:
                bound[node.targets[0].id] = worded
    return bound


def role_refusals(path: str, source: str) -> list[dict]:
    """What a check records a refusal's code and message as: each assertion holding a message to a start and an end,
    whose failure text words a mask between the two, with the string another assertion holds its code to. A part of
    such an assertion that is no string fails the read."""
    tree = ast.parse(source)
    module = strings(tree.body, {})
    found = []
    for function in (node for node in ast.walk(tree) if isinstance(node, ast.FunctionDef)):
        bound = strings(sorted((node for node in ast.walk(function) if isinstance(node, ast.Assign)),
                               key=lambda node: (node.lineno, node.col_offset)), module)
        pairs = taken_apart(function)
        for node in ast.walk(function):
            held = bounds(node.test) if isinstance(node, ast.Assert) else None
            if held is None or held[0] not in pairs or node.msg is None:
                continue
            start, end, failure = check_text(held[1], bound), check_text(held[2], bound), check_text(node.msg, bound)
            if start is None or end is None or failure is None:
                raise ValueError(f"{path} holds a refusal to a start and an end in a way this script does not read")
            # A failure text wording no mask between the two states no sentence with a place: no record of one.
            mask = re.search(rf"{re.escape(start)}({MASK_RE.pattern}){re.escape(end)}", failure)
            if mask is None:
                continue
            codes = held_to(function, pairs[held[0]])
            if len(set(codes)) != 1:
                raise ValueError(f"{path} holds the code of the refusal it words to {len(set(codes))} strings")
            place = re.sub(r"\W+", "_", mask[1][1:-1])
            found.append({"check": path, "error": codes[0], "message": f"{start}{{{place}}}{end}"})
    return found


def suite_refusals(archive: bytes) -> dict:
    """The suite's commit, and what each check of a Cloud Control group records a refusal it takes apart as."""
    commit, sources = checks(archive, lambda batch: [".startswith(" in source and ".endswith(" in source
                                                     for source in batch])
    found = [refusal for path, source in sorted(sources.items())
             if "cloudcontrol" in path.split("/")[1].split("__") for refusal in role_refusals(path, source)]
    return {"commit": commit, "refusals": found}


def unassumable_role(suite: dict, refusals: dict) -> dict:
    """The one refusal the suite's checks record, at the status the scaffold answers its error with."""
    recorded = {(refusal["error"], refusal["message"]) for refusal in suite["refusals"]}
    if len(recorded) != 1:
        raise ValueError(f"the suite records a refusal of a role {len(recorded)} ways: {sorted(recorded)}")
    ((error, message),) = recorded
    if error != refusals["readError"]:
        raise ValueError(f"the suite records {error}, which the scaffold answers with no status this script reads")
    return {"error": error, "status": refusals["readStatus"], "message": message,
            "checks": sorted(refusal["check"] for refusal in suite["refusals"])}


def minted_session(role_permissions: str, state: str) -> bool:
    """Whether a role's handler calls are made as a session named by a token minted for the request
    (`session_name` returning `crate::state::mint_token()`, a fresh hyphenated UUID); any other name fails the read."""
    session = last_expression(function(code(role_permissions), "session_name") or "")
    token = last_expression(function(code(state), "mint_token") or "")
    if session != "crate::state::mint_token()" or token != "::uuid::Uuid::new_v4().hyphenated().to_string()":
        raise ValueError("role_permissions.rs no longer names a role's session by a token minted for the request")
    return True


def top_level(resource_type: str, pointers: list[str]) -> list[str]:
    """The properties the pointers name, each a property of the resource itself."""
    names = [pointer.removeprefix(PROPERTY) for pointer in pointers]
    if not names or any(not pointer.startswith(PROPERTY) or "/" in name for pointer, name in zip(pointers, names)):
        raise ValueError(f"{resource_type}'s primary identifier is not made of its own properties: {pointers}")
    return names


def read_all(fetch, schemas=fetch_schemas, fetch_suite=fetch_archive) -> dict:
    """The emulator's list of providers, each provider's module and the resource schemas, by URL; and under the
    suite's archive, what its Cloud Control checks record a refusal as."""
    read = {url: fetch(url) for url in REFUSALS_FROM}
    read[ARCHIVE] = suite_refusals(fetch_suite(ARCHIVE))
    for module in MODULE.findall(code(read[PROVIDERS])):
        read[f"{RAW}native/{module}.rs"] = fetch(f"{RAW}native/{module}.rs")
    try:
        read[ARCHIVE_URL] = json.dumps(schemas(None)[0])
    except zipfile.BadZipFile as e:
        raise OSError(f"{ARCHIVE_URL} is not an archive") from e
    return read


def build(page) -> dict:
    types: dict[str, dict] = {}
    unread: list[str] = []
    modules = {module: page(f"{RAW}native/{module}.rs") for module in MODULE.findall(code(page(PROVIDERS)))}
    constants = {module: dict(TEXT_CONSTANT.findall(code(source))) for module, source in modules.items()}
    statuses = dict(STATUS_CONSTANT.findall(code(page(STATE))))
    for module, source in modules.items():
        found, dynamic = providers(module, source, constants, statuses)
        types.update(found)
        unread += dynamic
    if not types:
        raise ValueError("no provider publishes a call, so the emulator no longer reads as it did")
    schemas = {schema["typeName"]: schema for schema in json.loads(page(ARCHIVE_URL))}
    for resource_type, entry in types.items():
        schema = schemas[resource_type]
        entry["identifier"] = top_level(resource_type, schema["primaryIdentifier"])
        read_only = set(schema.get("readOnlyProperties", []))
        entry["properties"] = sorted(name for name in schema["properties"] if PROPERTY + name not in read_only)
        entry["required"] = sorted(schema.get("required", []))
    refused = refusals(*(page(url) for url in REFUSALS_FROM))
    if "role_permissions" not in modules:
        raise ValueError("native.rs no longer declares the role_permissions module")
    refused["mintedSession"] = minted_session(modules["role_permissions"], page(STATE))
    refused["unassumableRole"] = unassumable_role(page(ARCHIVE), refused)
    return {
        "_source": {
            "emulator": EMULATOR,
            "refusalsFrom": list(REFUSALS_FROM),
            "schemas": ARCHIVE_URL,
            "suite": SUITE,
            "commit": page(ARCHIVE)["commit"],
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The calls each resource handler of AWS's emulator makes, by operation, in its order, with the SDK "
                    "client it relays a refusal of and the account it gives of a withheld call; and the properties "
                    "a request may set, those it must and the primary identifier of each type's schema. 'unread' "
                    "are the providers whose resource type is no constant. 'refusals' is how the emulator words a "
                    "refused handler call, each sentence's places named as the emulator names them, and the code, "
                    "error and status each path reports one under; 'unassumableRole' is the refusal of a role AWS's "
                    "evaluation suite records, with its checks.",
        },
        "types": dict(sorted(types.items())),
        "unread": sorted(unread),
        "refusals": refused,
    }


def main(argv: list[str] | None = None, fetch=fetch_url, schemas=fetch_schemas, fetch_suite=fetch_archive) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT,
                                lambda fetch_text: read_all(fetch_text, schemas, fetch_suite),
                                FIELDS, fetch, build, "AWS's emulator, evaluation suite and resource schemas",
                                "cloudcontrol-handler-requests-sync",
                                lambda built: f"{len(built['types'])} resource types")


if __name__ == "__main__":
    sys.exit(main())
