#!/usr/bin/env python3
"""Vendor what IAM answers a request past one of its quotas or limits, as AWS's evaluation suite records it and AWS's
emulator answers it, into src/main/resources/aws/iam-quota-refusals.json, which IamQuotaRefusals reads.

Botocore models the errors, not their messages; of LimitExceededException it says "The error message describes the
limit exceeded". AWS's evaluation suite, whose fidelity tests were each "verified against at least two sandboxed AWS
accounts", records the messages, most naming the quota and its value:

    "Cannot exceed quota for ClientIdsPerOpenIdConnectProvider: 100"
    "Cannot exceed quota limit for MFADevicesPerUser"
    "The number of tags has reached the maximum limit."

    https://github.com/aws/aws-emulator-evaluation-suite (CC0-1.0), its manifest naming the operations each test calls

and AWS's emulator answers each limit its operations take, in the error of the operation's model each handler names:

    UpdateOpenIDConnectProviderThumbprintErrorModeled::InvalidInputException(
        InvalidInputException {
            message: Some(format!(
                "Cannot exceed quota for ThumbprintsPerOpenIdConnectProvider: {}",
                crate::state::MAX_THUMBPRINTS_PER_OPEN_ID_CONNECT_PROVIDER
    pub const MAX_THUMBPRINTS_PER_OPEN_ID_CONNECT_PROVIDER: usize = 5;

    https://github.com/aws/aws-emulator, services/service-com-amazonaws-iam-awsidentitymanagementv20100508 (CC0-1.0)

This script reads every recording and every check of the suite's archive, never running one, with its README and its
manifest, and every handler of the emulator's IAM crate, as GitHub lists them, with the crate's state module and each
submodule it re-exports whole. A message naming a quota is copied by the quota (`quotas`): the message, the value
written `{limit}`; the value, where a source gives it as a number; the operations a recording's step or a handler
answers it on; the operations the suite's manifest says a check asserting it calls (`checked`), one of which answered
it; and the recordings, checks and handlers giving it. Every other message an operation answers in
LimitExceededException is copied by the operation (`limits`): the message, the value of the state module's first
constant it holds written `{limit}`, each value of the request written `{}`; the value; whether a recording's step or a
check of the suite verifies it, a message the suite gives which it reads as (`verified`); and the recordings, checks
and handlers giving it. Each operation answering one is copied (`errors`) with the code and status botocore's IAM
model gives the error, one its model lists.

Of the emulator, a handler's answer is read in each form it is written in: a message formatted from the state module's
constants and the request's values, made by one of the state module's formatting functions from them, one of the state
module's texts, a literal, or the message a function of the state module gives of the quotas it takes. A quota two
sources give two messages or two values is refused, as are two errors for one operation, a LimitExceededException
answer or a quota message in a form not read here, and a suite or emulator giving none, so a source reworded loses
nothing unseen.
"""

from __future__ import annotations

import ast
import io
import json
import re
import sys
import tarfile
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
from pathlib import Path
from typing import Callable

import fetch_access_denied_forms as forms
import vendored_sources
from fetch_eks_conditions import fetch_url
from regen_partitions import resolve_botocore_data
from regen_query_services import latest_model_dir
from request_shapes import errors_from, load_model

SUITE = "https://github.com/aws/aws-emulator-evaluation-suite"
SUITE_ARCHIVE = forms.ARCHIVE
MANIFEST = "manifest.jsonl"
# The README sentence saying each test was checked against AWS, refused when it no longer says so.
README = "README.md"
VERIFIED_RE = re.compile(r"Every fidelity test was verified against at least two sandboxed AWS accounts\.")
EMULATOR = "https://github.com/aws/aws-emulator"
CRATE = "services/service-com-amazonaws-iam-awsidentitymanagementv20100508"
# The branch's head commit as GitHub's API answers it: every file below is read at it, and keyed and linked at the
# branch, so a refresh reading the same texts at a later commit changes nothing but `_source`.
HEAD = "https://api.github.com/repos/aws/aws-emulator/commits/main"
# The crate's handlers, one file each; the module list naming them is generated when the crate is built.
LISTING = f"https://api.github.com/repos/aws/aws-emulator/contents/{CRATE}/src/ops"
RAW = f"https://raw.githubusercontent.com/aws/aws-emulator/main/{CRATE}/src/"
# The state module, whose constants, texts and functions, its own and those of each submodule it re-exports whole, a
# handler answers with.
STATE = RAW + "state.rs"
SUBMODULES = RAW + "state/"
REEXPORT_RE = re.compile(r"^pub use (?P<module>[a-z_][a-z0-9_]*)::\*;", re.M)
# A behavioral fidelity test, `behavioral/<service>/check_<name>.py`, and a wire one, `wire/<service>/<name>.json`, as
# the suite's README lays them out; `<service>` is `a__b` for a test across services.
CHECK_RE = re.compile(r"behavioral/(?P<services>[^/]+)/check_[^/]+\.py")
RECORDING_RE = re.compile(r"wire/(?P<services>[^/]+)/[^/]+\.json")
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "src/main/resources/aws/iam-quota-refusals.json"
FIELDS = ("quotas", "limits", "errors")

SERVICE = "iam"
# The error botocore says describes the limit exceeded, refused when its documentation no longer says so.
DESCRIBES_RE = re.compile(r"The error message describes the limit exceeded\.")
LIMIT = "{limit}"
VALUE = "{}"
MARKER = "Cannot exceed quota"
MESSAGE_RE = re.compile(r"Cannot exceed quota(?: limit)? for (?P<quota>[A-Za-z]+)(?:: (?P<limit>\d+))?")
NAME = r"[A-Z][A-Z0-9_]+"
# An item `pub` (or `pub(crate)`) is re-exported by the state module's `pub use <module>::*;`; another is its module's.
PUBLIC = r"(?:(?P<public>\bpub(?:\([^)]*\))?)\s+)?"
CONSTANT_RE = re.compile(PUBLIC + rf"\bconst\s+(?P<name>{NAME})\s*:\s*usize\s*=\s*(?P<value>\d[\d_]*)\s*;")
TEXT_RE = re.compile(PUBLIC + rf'\bconst\s+(?P<name>{NAME})\s*:\s*&(?:\'static\s+)?str\s*=\s*'
                     r'(?P<value>"(?:[^"\\]|\\.)*")\s*;', re.S)
# A function of the state module whose body is one formatted message.
FORMATTER_RE = re.compile(PUBLIC + r"\bfn\s+(?P<name>[a-z_]\w*)\s*\((?P<parameters>[^)]*)\)\s*->\s*String\s*\{\s*"
                          r"format!\(")
# A function of the state module giving the message of whichever of several limits a request exceeds, or none.
GIVER_RE = re.compile(r"\bpub\s+fn\s+(?P<name>[a-z_]\w*)\s*\([^)]*\)\s*->\s*Option<String>\s*\{(?P<body>.*?)\n\}",
                      re.S)
# A handler's answer: the error of its operation's model holding the message.
ANSWER_RE = re.compile(r"\b(?P<operation>[A-Z]\w*)ErrorModeled::(?P<shape>[A-Z]\w*)\(\s*(?P=shape)\s*\{\s*"
                       r"message:\s*Some\(")
# The binding of the message a giver gives, called or passed in the expression the block it opens binds.
GIVEN_RE = re.compile(r"\bif\s+let\s+Some\((?P<variable>[a-z_]\w*)\)\s*=[^{;]*?\bcrate::state::(?P<giver>[a-z_]\w*)\b"
                      r"[^{;]*\{\s*return\s+Err\(\s*(?=\w+ErrorModeled::)")
PLACEHOLDER_RE = re.compile(r"\{\{|\}\}|\{(?P<name>[a-z_]\w*)?(?::[^}]*)?\}")
CHARACTER_RE = re.compile(r"'(?:\\.|[^\\'])'")


def answer(message: str) -> tuple[str, str, int | None] | None:
    """The quota a message names, the message with its value written `{limit}`, and the value; none for a message not
    naming a quota as IAM names one."""
    matched = MESSAGE_RE.fullmatch(message)
    if matched is None:
        return None
    if matched.group("limit") is None:
        return matched.group("quota"), message, None
    return matched.group("quota"), message[:matched.start("limit")] + LIMIT, int(matched.group("limit"))


def recording(path: str, text: str, model: dict, limit_code: str) -> list[dict]:
    """Each refusal of an IAM operation the recording holds naming a quota or answered `limit_code`, with the operation
    and the code."""
    found = []
    for step in json.loads(text).get("steps", []):
        if step.get("service") != SERVICE or step.get("operation") not in model["operations"]:
            continue
        body = step.get("output", {}).get("body")
        error = body.get("ErrorResponse", {}).get("Error") if isinstance(body, dict) else None
        if not isinstance(error, dict) or not isinstance(error.get("Code"), str) \
                or not isinstance(error.get("Message"), str):
            continue
        read = answer(error["Message"])
        refusal = {"source": path, "operations": [step["operation"]], "code": error["Code"]}
        if read is not None:
            found.append({**refusal, "quota": read[0], "message": read[1], "limit": read[2]})
        elif error["Code"] == limit_code:
            found.append({**refusal, "message": error["Message"], "limit": None, "values": 0})
    return found


def written(node: ast.JoinedStr) -> str | None:
    """An f-string as the message it writes, each value it formats written `{}`; none for one formatting anything but
    plain values."""
    parts = []
    for part in node.values:
        if isinstance(part, ast.Constant):
            parts.append(part.value.replace("{", "{{").replace("}", "}}"))
        elif isinstance(part, ast.FormattedValue) and part.format_spec is None and part.conversion == -1:
            parts.append(VALUE)
        else:
            return None
    return "".join(parts)


def check(path: str, source: str, operations: list[str]) -> tuple[list[dict], set[str]]:
    """Each quota refusal the check writes, as a string or as an f-string formatting the value in alone, with the
    operations the manifest says the check calls; and every string it writes, an f-string's values written `{}`."""
    found, strings = [], set()
    tree = ast.parse(source)
    inner = {id(part) for node in ast.walk(tree) if isinstance(node, ast.JoinedStr) for part in node.values}
    for node in ast.walk(tree):
        if isinstance(node, ast.Constant) and isinstance(node.value, str) and id(node) not in inner:
            strings.add(node.value.replace("{", "{{").replace("}", "}}"))
            read = answer(node.value)
        elif isinstance(node, ast.JoinedStr):
            message = written(node)
            if message is None:
                continue
            strings.add(message)
            read = None
            if message.endswith(VALUE) and VALUE not in message[:-len(VALUE)]:
                read = answer(message[:-len(VALUE)].replace("{{", "{").replace("}}", "}") + "0")
                read = (read[0], read[1], None) if read is not None and read[1].endswith(LIMIT) else None
        else:
            continue
        if read is not None:
            found.append({"quota": read[0], "message": read[1], "limit": read[2], "source": path,
                          "checked": operations})
    return found, strings


def manifest_operations(manifest: str, model: dict) -> dict[str, list[str]]:
    """The IAM operations of botocore's model the manifest says each check calls, by the check's path."""
    found = {}
    for line in manifest.splitlines():
        if line.strip():
            row = json.loads(line)
            if row.get("kind") == "behavioral" and isinstance(row.get("path"), str):
                found[row["path"]] = sorted(operation.split(":", 1)[1] for operation in row.get("operations", [])
                                            if operation.startswith(SERVICE + ":")
                                            and operation.split(":", 1)[1] in model["operations"])
    return found


def code(text: str) -> str:
    """Rust source with its comments blanked, its strings and everything else kept where they were."""
    out, index, length = [], 0, len(text)
    while index < length:
        if text.startswith("//", index):
            end = text.find("\n", index)
            end = length if end < 0 else end
            out.append(" " * (end - index))
            index = end
        elif text.startswith("/*", index):
            end = text.find("*/", index + 2)
            end = length if end < 0 else end + 2
            out.append(re.sub(r"[^\n]", " ", text[index:end]))
            index = end
        elif text[index] == '"':
            end = index + 1
            while end < length and text[end] != '"':
                end += 2 if text[end] == "\\" else 1
            out.append(text[index:end + 1])
            index = end + 1
        elif text[index] == "'" and CHARACTER_RE.match(text, index):
            literal = CHARACTER_RE.match(text, index).group()
            out.append(literal)
            index += len(literal)
        else:
            out.append(text[index])
            index += 1
    return "".join(out)


def closing(text: str, start: int) -> int:
    """The index just past the bracket closing the one opened before `start`, strings skipped."""
    depth, index = 1, start
    while index < len(text):
        character = text[index]
        if character == '"':
            index += 1
            while text[index] != '"':
                index += 2 if text[index] == "\\" else 1
        elif character in "([{":
            depth += 1
        elif character in ")]}":
            depth -= 1
            if depth == 0:
                return index + 1
        index += 1
    raise ValueError(f"an unclosed bracket: {text[start - 40:start + 40]!r}")


def arguments(text: str) -> list[str]:
    """The arguments of a call, split at its own commas, each stripped; a trailing comma adds none."""
    found, depth, start, index = [], 0, 0, 0
    while index < len(text):
        character = text[index]
        if character == '"':
            index += 1
            while text[index] != '"':
                index += 2 if text[index] == "\\" else 1
        elif character in "([{":
            depth += 1
        elif character in ")]}":
            depth -= 1
        elif character == "," and depth == 0:
            found.append(text[start:index].strip())
            start = index + 1
        index += 1
    if text[start:].strip():
        found.append(text[start:].strip())
    return found


def rust_string(literal: str) -> str:
    """A Rust string literal's text: a backslash ending a line drops the line break and the next line's indent."""
    if not (literal.startswith('"') and literal.endswith('"')):
        raise ValueError(f"not a string literal: {literal[:80]!r}")
    body = re.sub(r"\\\n\s*", "", literal[1:-1])
    return re.sub(r'\\(["\\nt])', lambda escape: {"n": "\n", "t": "\t"}.get(escape.group(1), escape.group(1)), body)


class Crate:
    """The state module's constants, texts, formatting functions and givers: an item `pub` by its name across the
    crate, another by its module and its name."""

    KINDS = ("constants", "texts", "formatters")

    def __init__(self, state: dict[str, str]):
        self.sources = {url: code(text) for url, text in state.items()}
        self.public: dict[str, dict] = {kind: {} for kind in self.KINDS}
        self.private: dict[str, dict[str, dict]] = {url: {kind: {} for kind in self.KINDS} for url in self.sources}
        self.spans: dict[str, list[tuple[int, int]]] = {url: [] for url in self.sources}
        for url, text in self.sources.items():
            for constant in CONSTANT_RE.finditer(text):
                self.define(url, constant, "constants", int(constant.group("value").replace("_", "")))
            for constant in TEXT_RE.finditer(text):
                self.define(url, constant, "texts", rust_string(constant.group("value")))
                self.spans[url].append(constant.span())
            for formatter in FORMATTER_RE.finditer(text):
                end = closing(text, formatter.end())
                if not re.match(r"\s*\}", text[end:]):
                    continue
                parameters = [parameter.split(":")[0].strip()
                              for parameter in arguments(formatter.group("parameters"))]
                if any(re.fullmatch(r"&?\s*(?:mut\s+)?self", parameter) for parameter in parameters):
                    continue
                self.define(url, formatter, "formatters", (parameters, arguments(text[formatter.end():end - 1]), url))
                self.spans[url].append((formatter.start(), end))
        self.givers: dict[str, list[list[tuple]]] = {}
        for url, text in self.sources.items():
            for giver in GIVER_RE.finditer(text):
                body = giver.group("body")
                given = []
                for name in sorted({*self.public["formatters"], *self.private[url]["formatters"]}):
                    for call in re.finditer(rf"(?<![\w.:]){name}\(", body):
                        given.append(self.formatted(name, arguments(body[call.end():closing(body, call.end()) - 1]),
                                                    url))
                if given:
                    if self.givers.setdefault(giver.group("name"), given) != given:
                        raise ValueError(f"{STATE} defines {giver.group('name')} twice")
        # Every quota message in the state module's code is one of the forms read here.
        for url, text in self.sources.items():
            for marker in re.finditer(MARKER, text):
                if not any(start <= marker.start() < end for start, end in self.spans[url]):
                    raise ValueError(f"{url} writes a quota message no way read here: "
                                     f"{text[marker.start():marker.start() + 80]!r}")

    def define(self, url: str, item: re.Match, kind: str, value) -> None:
        held = self.public[kind] if item.group("public") else self.private[url][kind]
        if held.setdefault(item.group("name"), value) != value:
            raise ValueError(f"{url} defines {item.group('name')} twice")

    def item(self, kind: str, name: str, url: str | None = None):
        """The item `name` of a kind as code in the module `url` sees it, or as a handler does, or none."""
        if url is not None and name in self.private[url][kind]:
            return self.private[url][kind][name]
        return self.public[kind].get(name)

    def texts(self) -> dict[str, str]:
        """Every text of the state module, by its name, its module's beside its name where it is not `pub`."""
        found = dict(self.public["texts"])
        for url, kinds in self.private.items():
            found.update({url + "#" + name: value for name, value in kinds["texts"].items()})
        return found

    def resolved(self, expression: str, bound: dict[str, tuple] | None = None, url: str | None = None) -> tuple:
        """What an argument is: one of the state module's constants or texts, a literal, or a value of the request."""
        bare = re.sub(r"^&\s*", "", expression.strip())
        bare = re.sub(r"\.(?:as_str|as_ref|clone|to_string)\(\)$", "", bare)
        if bound is not None and bare in bound:
            return bound[bare]
        named = re.fullmatch(rf"(?:crate::state::)?({NAME})", bare)
        if named and self.item("constants", named.group(1), url) is not None:
            return ("constant", self.item("constants", named.group(1), url))
        if named and self.item("texts", named.group(1), url) is not None:
            return ("text", self.item("texts", named.group(1), url))
        if bare.startswith('"'):
            return ("text", rust_string(bare))
        return ("value",)

    def formatted(self, name: str, given: list[str], url: str | None = None) -> list[tuple]:
        """The parts of the message the formatting function `name` makes of the arguments `given`, called from the
        module `url` or from a handler."""
        parameters, body, defined = self.item("formatters", name, url)
        if len(parameters) != len(given):
            raise ValueError(f"{STATE}: {name} is called with {len(given)} arguments for {len(parameters)}")
        bound = {parameter: self.resolved(argument, None, url) for parameter, argument in zip(parameters, given)}
        return self.format(body, bound, defined)

    def format(self, call: list[str], bound: dict[str, tuple] | None = None, url: str | None = None) -> list[tuple]:
        """The parts of the message a `format!` call writes: its text, and what fills each placeholder."""
        template, positional = rust_string(call[0]), [argument for argument in call[1:] if "=" not in argument]
        named = {argument.split("=", 1)[0].strip(): argument.split("=", 1)[1] for argument in call[1:]
                 if re.match(r"[a-z_]\w*\s*=[^=]", argument)}
        parts, index, position = [], 0, 0
        for placeholder in PLACEHOLDER_RE.finditer(template):
            parts.append(("text", template[index:placeholder.start()]))
            index = placeholder.end()
            if placeholder.group() in ("{{", "}}"):
                parts.append(("text", placeholder.group()[0]))
            elif placeholder.group("name") is None:
                parts.append(self.resolved(positional[position], bound, url))
                position += 1
            elif placeholder.group("name") in named:
                parts.append(self.resolved(named[placeholder.group("name")], bound, url))
            else:
                parts.append(self.resolved(placeholder.group("name"), bound, url))
        parts.append(("text", template[index:]))
        return parts


def rendered(parts: list[tuple]) -> tuple[str, str, int | None, int]:
    """A message's parts as the message with its constants' values in, each value of the request `{}`; as the message
    with its first constant written `{limit}`; that constant's value; and how many values of the request it holds."""
    filled, template, limit, values = [], [], None, 0
    for part in parts:
        if part[0] == "text":
            filled.append(part[1].replace("{", "{{").replace("}", "}}"))
            template.append(filled[-1])
        elif part[0] == "constant":
            filled.append(str(part[1]))
            template.append(LIMIT if limit is None else str(part[1]))
            limit = part[1] if limit is None else limit
        else:
            filled.append(VALUE)
            template.append(VALUE)
            values += 1
    return "".join(filled), "".join(template), limit, values


def handler_files(listing: str) -> list[str]:
    """The handlers' files of the crate's directory of them, as GitHub lists it."""
    entries = json.loads(listing)
    if not isinstance(entries, list):
        raise ValueError(f"{LISTING} lists no files: {str(entries)[:200]}")
    return sorted(entry["name"] for entry in entries
                  if entry.get("type") == "file" and entry["name"].endswith(".rs") and entry["name"] != "mod.rs")


def reexported(state: str) -> list[str]:
    """The source of each submodule the state module re-exports whole, by URL."""
    return [SUBMODULES + module.group("module") + ".rs" for module in REEXPORT_RE.finditer(code(state))]


def quota_bearing(crate: Crate) -> set[str]:
    """The state module's texts, formatting functions and givers writing a quota message."""
    return ({name for name, value in crate.public["texts"].items() if MARKER in value}
            | {name for name, (_, body, _) in crate.public["formatters"].items() if MARKER in body[0]}
            | set(crate.givers))


def emulator(state: dict[str, str], handlers: dict[str, str], limit_shape: str) -> list[dict]:
    """Each refusal a handler of the emulator's IAM crate answers naming a quota, in any error of its operation, or in
    `limit_shape`, `state` holding the state module and each submodule it re-exports whole, by URL."""
    crate = Crate(state)
    bearing = quota_bearing(crate)
    found, used = [], set()
    for path, text in sorted(handlers.items()):
        text = code(text)
        # Each binding by where the answer its block returns starts.
        bindings = {given.end(): (given.group("variable"), given.group("giver")) for given in GIVEN_RE.finditer(text)}
        spans = []
        for refusal in ANSWER_RE.finditer(text):
            end = closing(text, refusal.end())
            spans.append((refusal.start(), end))
            expression = text[refusal.end():end - 1].strip().rstrip(",").strip()
            limited = refusal.group("shape") == limit_shape
            messages = read_expression(crate, expression, bindings.get(refusal.start()), used)
            if messages is None:
                if limited or MARKER in expression or any(re.search(rf"\b{name}\b", expression) for name in bearing):
                    raise ValueError(f"{path} answers {refusal.group('operation')} in a form not read here: "
                                     f"{expression[:120]!r}")
                continue
            for parts in messages:
                filled, template, limit, values = rendered(parts)
                read = answer(filled)
                base = {"source": path, "operations": [refusal.group("operation")], "shape": refusal.group("shape")}
                if read is not None:
                    found.append({**base, "quota": read[0], "message": read[1], "limit": read[2]})
                elif MARKER in filled:
                    raise ValueError(f"{path} answers a quota message not as IAM words one: {filled!r}")
                elif limited:
                    found.append({**base, "message": template, "limit": limit, "values": values, "filled": filled})
        for marker in re.finditer(MARKER, text):
            if not any(start <= marker.start() < end for start, end in spans):
                raise ValueError(f"{path} writes a quota message outside an error of its operation")
        spans += [given.span() for given in GIVEN_RE.finditer(text)]
        for name in bearing:
            for reference in re.finditer(rf"\bcrate::state::{name}\b", text):
                if not any(start <= reference.start() < end for start, end in spans):
                    raise ValueError(f"{path} uses {name} outside an error of its operation")
    unused = sorted(bearing - used)
    if unused:
        raise ValueError(f"{STATE} words quota messages no handler answers: {unused}")
    return found


def read_expression(crate: Crate, expression: str, binding: tuple[str, str] | None,
                    used: set[str]) -> list[list] | None:
    """The messages an answer's expression gives, each as its parts, `binding` the variable and the giver of the block
    the answer returns from, if one; none for a form not read here."""
    call = re.fullmatch(r"format!\((?P<arguments>.*)\)", expression, re.S)
    if call:
        return [crate.format(arguments(call.group("arguments")))]
    call = re.fullmatch(r"crate::state::(?P<name>[a-z_]\w*)\((?P<arguments>.*)\)", expression, re.S)
    if call:
        if crate.item("formatters", call.group("name")) is None:
            return None
        used.add(call.group("name"))
        return [crate.formatted(call.group("name"), arguments(call.group("arguments")))]
    text = re.fullmatch(rf"crate::state::(?P<name>{NAME})\.to_string\(\)", expression)
    if text:
        if crate.item("texts", text.group("name")) is None:
            return None
        used.add(text.group("name"))
        return [[("text", crate.item("texts", text.group("name")))]]
    literal = re.fullmatch(r'(?P<literal>"(?:[^"\\]|\\.)*")\.to_string\(\)', expression, re.S)
    if literal:
        return [[("text", rust_string(literal.group("literal")))]]
    if binding is not None and expression == binding[0] and binding[1] in crate.givers:
        used.add(binding[1])
        return crate.givers[binding[1]]
    return None


def read_suite(archive: bytes) -> tuple[str, dict[str, str]]:
    """The commit the suite's archive holds, and by path its README, its manifest, and the text of each of its checks
    and recordings of IAM or writing a quota refusal."""
    read: dict[str, str] = {}
    with tarfile.open(fileobj=io.BytesIO(archive), mode="r|gz") as tar:
        for entry in tar:
            path = entry.name.split("/", 1)[1] if "/" in entry.name else ""
            test = CHECK_RE.fullmatch(path) or RECORDING_RE.fullmatch(path)
            if not entry.isfile() or not (test or path in (MANIFEST, README)):
                continue
            text = tar.extractfile(entry).read().decode("utf-8", "replace")
            if MARKER in text or test and SERVICE in test.group("services").split("__") or path in (MANIFEST, README):
                read[path] = text
        commit = tar.pax_headers.get("comment")
    if not commit or not re.fullmatch(r"[0-9a-f]{40}", commit):
        raise ValueError("the suite's archive names no commit")
    return commit, read


def iam_model() -> tuple[dict, str]:
    data, provenance = resolve_botocore_data(None)
    return load_model(data, latest_model_dir(data, SERVICE)), provenance


def error_of(model: dict, by_code: dict[str, str], refusal: dict) -> dict:
    """The code and status botocore's IAM model gives the error a refusal is answered in, the suite's by its code and
    the emulator's by its shape, refused unless the operation's model lists it."""
    name = refusal["operations"][0]
    operation = model["operations"].get(name)
    shape = refusal["shape"] if "shape" in refusal else by_code.get(refusal["code"])
    if operation is None or shape not in {error["shape"] for error in operation.get("errors", [])}:
        raise ValueError(f"{refusal['source']}: {name} lists no error {refusal.get('shape') or refusal.get('code')}")
    error = model["shapes"][shape]["error"]
    return {"code": error.get("code", shape), "status": error["httpStatusCode"]}


def says(filled: str, message: str) -> bool:
    """Whether a message the suite gives, its values written `{}` or as they were sent, is the one `filled` words."""
    if message == filled:
        return True
    pattern = "".join(".+" if piece == VALUE else re.escape(piece.replace("{{", "{").replace("}}", "}"))
                      for piece in re.split(r"(\{\})", filled))
    return re.fullmatch(pattern, message.replace("{{", "{").replace("}}", "}"), re.S) is not None


def build(read: Callable[[str], object], model: dict | None = None, provenance: str | None = None) -> dict:
    if model is None:
        model, provenance = iam_model()
    suite_commit, suite = read(SUITE_ARCHIVE)
    if MANIFEST not in suite or README not in suite or not VERIFIED_RE.search(suite[README]):
        raise ValueError(f"the suite's {README} no longer says each test was verified against AWS, or it has no "
                         f"{MANIFEST}")
    by_code = errors_from(model)
    limit_shapes = [name for name, shape in model["shapes"].items()
                    if "error" in shape and DESCRIBES_RE.search(shape.get("documentation", ""))]
    if len(limit_shapes) != 1:
        raise ValueError(f"botocore's IAM model says of {len(limit_shapes)} errors that the message describes the "
                         f"limit exceeded, not one")
    limit_shape = limit_shapes[0]
    limit_code = model["shapes"][limit_shape]["error"].get("code", limit_shape)
    handlers = {RAW + "ops/" + name: read(RAW + "ops/" + name) for name in handler_files(read(LISTING))}
    calls = manifest_operations(suite[MANIFEST], model)
    recorded, asserted = [], {}
    for path, text in sorted(suite.items()):
        if RECORDING_RE.fullmatch(path):
            recorded.extend(recording(path, text, model, limit_code))
        elif CHECK_RE.fullmatch(path):
            if path not in calls:
                raise ValueError(f"the suite's {MANIFEST} lists no check {path}")
            found, strings = check(path, text, calls[path])
            recorded.extend(found)
            for string in strings:
                asserted.setdefault(string, []).append(path)
    state = read(STATE)
    answered = emulator({STATE: state, **{url: read(url) for url in reexported(state)}}, handlers, limit_shape)
    if not recorded or not answered:
        raise ValueError("the suite or the emulator records no quota refusal: it changed")
    # Linked at the branch, the commit read being `_source`'s, so a refresh changing nothing the suite says is none.
    suite_base = SUITE + "/blob/main/"
    quotas: dict[str, dict] = {}
    limits: dict[str, dict[str, dict]] = {}
    errors: dict[str, dict] = {}
    for refusal in [*answered, *recorded]:
        link = (suite_base if refusal["source"] in suite else "") + refusal["source"]
        if "code" in refusal or "shape" in refusal:
            error = error_of(model, by_code, refusal)
            held = errors.setdefault(refusal["operations"][0], error)
            if held != error:
                raise ValueError(f"two errors for {refusal['operations'][0]} past a limit: {held} and {error}")
        if "quota" not in refusal:
            add_limit(limits.setdefault(refusal["operations"][0], {}), refusal, link)
            continue
        entry = quotas.setdefault(refusal["quota"], {"message": refusal["message"], "limit": None,
                                                     "operations": [], "checked": [], "sources": []})
        if entry["message"] != refusal["message"]:
            raise ValueError(f"two messages for the quota {refusal['quota']}: {entry['message']!r} and "
                             f"{refusal['message']!r}")
        if refusal["limit"] is not None:
            if entry["limit"] not in (None, refusal["limit"]):
                raise ValueError(f"two values for the quota {refusal['quota']}: {entry['limit']} and "
                                 f"{refusal['limit']}")
            entry["limit"] = refusal["limit"]
        for field in ("operations", "checked"):
            entry[field] = sorted({*entry[field], *refusal.get(field, [])})
        if link not in entry["sources"]:
            entry["sources"].append(link)
    for by_message in limits.values():
        for entry in by_message.values():
            for string, paths in sorted(asserted.items()):
                if says(entry["_filled"], string):
                    entry["verified"] = True
                    entry["sources"].extend(suite_base + path for path in paths
                                            if suite_base + path not in entry["sources"])
    return {
        "_source": {
            "suite": SUITE,
            "commit": suite_commit,
            "verified": VERIFIED_RE.pattern.replace("\\", ""),
            "emulator": EMULATOR + "/tree/main/" + CRATE,
            "emulatorCommit": read(HEAD),
            "license": "CC0-1.0 (the suite and the emulator)",
            "botocore": provenance,
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "`quotas`: by the quota its message names, what IAM answers a request past it as AWS's "
                    "evaluation suite records it and AWS's emulator answers it: the message, the value written "
                    "{limit}, the value where a source gives it, the operations a recording's step or an emulator "
                    "handler answers it on, the operations the suite's manifest says a check asserting it calls "
                    "(`checked`), and the recordings, checks and handlers giving it. `limits`: by operation, every "
                    "other message it answers in LimitExceededException, the value of the emulator's first "
                    "constant in it written {limit}, each value of the request written {}, whether a recording or "
                    "a check of the suite gives it (`verified`), and the sources. `errors`: by operation, the code "
                    "and status botocore's IAM model gives the error the operation answers these in, one its model "
                    "lists.",
        },
        "quotas": dict(sorted(quotas.items())),
        "limits": {operation: [{key: value for key, value in entry.items() if key != "_filled"}
                               for _, entry in sorted(by_message.items())]
                   for operation, by_message in sorted(limits.items())},
        "errors": dict(sorted(errors.items())),
    }


def add_limit(by_message: dict[str, dict], refusal: dict, link: str) -> None:
    """Adds a LimitExceeded message not naming a quota to its operation's: a recording's to the emulator's it is, if
    one, a recording verifying what it gives."""
    filled = refusal.get("filled", refusal["message"])
    entry = next((held for held in by_message.values() if says(held["_filled"], refusal["message"])), None) \
        if "shape" not in refusal else None
    if entry is None:
        entry = by_message.setdefault(refusal["message"], {"message": refusal["message"], "limit": refusal["limit"],
                                                           "values": refusal["values"], "verified": False,
                                                           "sources": [], "_filled": filled})
    if "code" in refusal:
        entry["verified"] = True
    if link not in entry["sources"]:
        entry["sources"].append(link)


def emulator_files(fetch: Callable[[str], str]) -> dict:
    """The branch's head commit under HEAD, and each emulator file read, at that commit, under its branch URL: the
    handler listing, the state module and each submodule it re-exports whole, and every handler."""
    commit = json.loads(fetch(HEAD)).get("sha")
    if not isinstance(commit, str) or not re.fullmatch(r"[0-9a-f]{40}", commit):
        raise ValueError("GitHub names no commit at the head of the emulator's branch")

    def at(url: str) -> str:
        return url.replace(RAW, RAW.replace("/main/", f"/{commit}/"), 1) if url.startswith(RAW) \
            else f"{url}?ref={commit}"

    listing = fetch(at(LISTING))
    state = fetch(at(STATE))
    # The crate holds hundreds of handlers, each its own file.
    urls = [*reexported(state), *(RAW + "ops/" + name for name in handler_files(listing))]
    with ThreadPoolExecutor(max_workers=forms.FETCH_WORKERS) as pool:
        read = dict(zip(urls, pool.map(lambda url: fetch(at(url)), urls)))
    return {HEAD: commit, LISTING: listing, STATE: state, **read}


def sources(fetch: Callable[[str], str], fetch_archive: Callable[[str], bytes]) -> dict:
    return {SUITE_ARCHIVE: read_suite(fetch_archive(SUITE_ARCHIVE)), **emulator_files(fetch)}


def main(argv: list[str] | None = None, fetch=fetch_url, fetch_archive=forms.fetch_archive) -> int:
    model, provenance = iam_model()
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, lambda read: sources(read, fetch_archive), FIELDS,
                                fetch, lambda read: build(read, model, provenance),
                                "AWS's evaluation suite and AWS's emulator", None,
                                lambda built: f"{len(built['quotas'])} quotas, {len(built['limits'])} operations' "
                                              f"other limits, {len(built['errors'])} operations")


if __name__ == "__main__":
    sys.exit(main())
