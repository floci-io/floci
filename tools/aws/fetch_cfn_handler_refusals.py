#!/usr/bin/env python3
"""Vendor how CloudFormation reports a stack resource whose handler a call was refused to, as AWS's emulator words it,
into src/main/resources/aws/cfn-handler-refusals.json.

A stack's resource handler makes its calls as the stack's role, or as the caller with none: "CloudFormation uses the
role's credentials to make calls on your behalf". A call IAM refuses fails the resource, and the reason CloudFormation
records quotes what the handler's SDK raised:

    Resource handler returned message: "User: arn:aws:sts::<account>:assumed-role/<role>/<session> is not authorized
    to perform: sqs:createqueue on resource: <arn> because no identity-based policy allows the sqs:createqueue action
    (Service: Sqs, Status Code: 403, Request ID: <id>) (SDK Attempt Count: <n>)" (RequestToken: <id>, HandlerErrorCode:
    AccessDenied)

AWS's emulator of CloudFormation states each part of that report:

    https://github.com/aws/aws-emulator/tree/main/services/service-com-amazonaws-cloudformation-cloudformation (CC0-1.0)

- `src/state/service_role.rs`: the role session name the handler's calls are made under (`SESSION_NAME`);
- `src/state/provisioning/sdk_diagnostics.rs`: by signing name, the name the SDK calls the service by and the shape of
  its diagnostic (`SDK_SERVICE_NAMES`), the services sharing a signing name told apart by operation or URI
  (`SDK_SHARED_NAME_SERVICES`, `SDK_SHARED_NAME_PREFIXES`), the providers wording another name or shape
  (`SDK_SURFACE_PROVIDERS`, `SDK_PROVIDER_SHAPES`, `SDK_PROVIDER_SERVICE_NAMES`), each shape's wording
  (`sdk_diagnostic_as`), the request ids (`sdk_request_ids`), the attempt count, the class a refusal's code falls in
  (`HANDLER_ERROR_CLASSES`) and the envelope the quoted message is reported in;
- `src/state/provisioning/sdk_diagnostics/tagging_denial.rs`: the guidance a refused tagging call is wrapped in, its
  class, and which calls write tags;
- `src/state/service_role_trust.rs` and `src/scaffolded.rs`: the refusal of an operation naming a role CloudFormation
  cannot assume, its sentence (`unassumable_role`) and the code and status of the `validation_error` it is answered as;
- `src/ops/<operation>.rs`, for each operation of the emulator's Smithy model
  (`smithy-model/com-amazonaws-cloudformation-cloudformation.json`, which its handlers are generated from): the member
  of the operation's input whose role it refuses so (`refuse_unassumable_role`);
- `src/state/pass_role.rs` and `src/state/provisioning/reconcile.rs`: the roles a resource's properties hand to its
  service, which the stack's caller needs `iam:PassRole` on: a property whose name, less a suffix (`names_a_role`),
  ends in a stem and whose value is a role ARN, to a depth (`MAX_PROPERTY_DEPTH`); decided only for a stack carried
  out as its caller (`principal_of`), on each handler call the reconcile walk asks it before (`provisioner.create`,
  `provisioner.update`), and refused with a code (`refusal`);
- `services/common/src/arn.rs`: the ARN form a role is read in (`IAM_ROLE`), its vendor and resource type;
- `src/state/provisioning/owner.rs` and `src/state/provisioner/provisioner_for.rs`: the types whose refusal
  CloudFormation reports in its own words, with no provider's envelope (`reported_by_a_resource_provider`), each by
  the arm resolving it to its owner, and the codes such a type's provider still answers through the envelope
  (`reports_a_refusal_through_a_provider`).

Where AWS's evaluation suite records what a handler's refused call was reported with on AWS, that record is the
evidence of what AWS reports, and the emulator's tables are not: every check of the suite quoting a handler's access
denied message is read for the SDK's diagnostic it quotes, its service name, status and shape:

    https://github.com/aws/aws-emulator-evaluation-suite/tree/main/behavioral (CC0-1.0)

This script reads those files, never building or running them, every entry of every table, and resolves each constant
an entry names to its value, following the modules' `use` declarations to where it is defined. A table or a wording
written in a way it does not read fails it, rather than leaving an entry out. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_cfn_handler_refusals.py           # rewrite the vendored file
    python3 tools/aws/fetch_cfn_handler_refusals.py --verify  # online: the file still says what AWS's emulator does
"""
from __future__ import annotations

import ast
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_access_denied_forms import ARCHIVE, checks, fetch_archive, text as check_text
from fetch_cloudcontrol_handler_calls import block, code
from fetch_eks_conditions import fetch_url
from fetch_ses_sending_conditions import snake

EMULATOR = "https://github.com/aws/aws-emulator/tree/main/services/service-com-amazonaws-cloudformation-cloudformation"
RAW = ("https://raw.githubusercontent.com/aws/aws-emulator/main/services/"
       "service-com-amazonaws-cloudformation-cloudformation/src/state/")
DIAGNOSTICS = ("provisioning", "sdk_diagnostics")
TAGGING = ("provisioning", "sdk_diagnostics", "tagging_denial")
SERVICE_ROLE = ("service_role",)
ROLE_TRUST = ("service_role_trust",)
PASS_ROLE = ("pass_role",)
RECONCILE = ("provisioning", "reconcile")
OWNER = ("provisioning", "owner")
PROVISIONER_FOR = ("provisioner", "provisioner_for")
SCAFFOLDED = RAW.removesuffix("state/") + "scaffolded.rs"
# One handler per operation of the service's model, each in `src/ops/<operation in snake case>.rs`, generated from it.
OPS = RAW.removesuffix("state/") + "ops/"
MODEL = RAW.removesuffix("src/state/") + "smithy-model/com-amazonaws-cloudformation-cloudformation.json"
SERVICES = RAW.removesuffix("service-com-amazonaws-cloudformation-cloudformation/src/state/")
COMMON_ARN = SERVICES + "common/src/arn.rs"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "src/main/resources/aws/cfn-handler-refusals.json"

SUITE = "https://github.com/aws/aws-emulator-evaluation-suite/tree/main/behavioral"
# What a check quoting a handler's refused call says: the envelope's opener and an access denied message in it.
QUOTED = "Resource handler returned message"
DENIED = "is not authorized to perform"

FIELDS = ("sessionName", "unauthorized", "observed", "services", "sharedNames", "sharedPrefixes", "surfaceProviders",
          "providerShapes", "providerNames", "shapes", "requestIds", "attempts", "handlerErrorClasses", "defaultClass",
          "report", "tagging", "unassumableRole", "passRole", "ownWords")

TEXT = r'"(?:\\.|[^"\\])*"'
VISIBLE = r"pub(?:\([^)]*\))?\s+"
SHAPE = re.compile(r"SdkDiagnostic::(\w+)")
PATH = re.compile(r"(?:(?:crate|super|self)::)?(?:\w+::)*[A-Z][A-Z0-9_]*")
ROLE_REFUSAL = re.compile(r"\brefuse_unassumable_role\s*\(")
REFUSED_MEMBER = re.compile(r"\bcrate::state::refuse_unassumable_role\(\s*&\*self\.engine,\s*"
                            r"input\.(\w+)\.as_deref\(\),?\s*\)\?;")
# What each argument a wording formats stands for, by the expression the emulator formats it from.
ARGUMENTS = {
    "envelope()": "envelope",
    "sdk_attempt_count(code)": "attempts",
    "sdk_request_ids(signing_name)": "ids",
    "handler_returned_message(message)": "quoted",
}
# The values a wording names inline, as the reader fills them.
NAMED = ("service", "status", "operation", "code", "token", "class", "message", "request_id")


class Unresolved(ValueError):
    pass


def text(literal: str) -> str:
    """The value of a Rust string literal."""
    body = re.sub(r"\\\n\s*", "", literal[1:-1])
    return re.sub(r'\\(["\\n])', lambda escape: {"n": "\n"}.get(escape[1], escape[1]), body)


def url(module: tuple[str, ...]) -> str:
    return RAW + "/".join(module) + ".rs"


class Source:
    """The emulator's modules, read through `page` by URL."""

    def __init__(self, page):
        self.page = page
        self.read: dict[tuple[str, ...], str] = {}

    def module(self, module: tuple[str, ...]) -> str:
        if module not in self.read:
            self.read[module] = code(self.page(url(module)))
        return self.read[module]

    def target(self, module: tuple[str, ...], path: str) -> tuple[tuple[str, ...], str]:
        """The module a path written in `module` names its last part in, and that part."""
        parts = path.split("::")
        name, steps = parts[-1], parts[:-1]
        if steps[:2] == ["crate", "state"]:
            return tuple(steps[2:]), name
        where = list(module)
        for step in steps:
            if step == "super":
                where.pop()
            elif step != "self":
                where.append(step)
        return tuple(where), name

    def constant(self, module: tuple[str, ...], name: str, outside: bool = False, seen=None) -> str:
        """The value of the constant `name` as `module` sees it; only what the module makes public when `outside`."""
        seen = set() if seen is None else seen
        if (module, name) in seen:
            raise Unresolved(f"{name} names itself through {'::'.join(module)}")
        seen.add((module, name))
        source = self.module(module)
        visible = VISIBLE if outside else rf"(?:{VISIBLE})?"
        defined = re.search(rf"(?:^|\n)\s*{visible}const {name}\s*:\s*&(?:'static\s+)?str\s*=\s*(.*?);", source, re.S)
        if defined:
            value = defined[1].strip()
            if re.fullmatch(TEXT, value, re.S):
                return text(value)
            if PATH.fullmatch(value):
                return self.constant(*self.target(module, value), outside=True, seen=seen)
            raise Unresolved(f"{'::'.join(module)} gives {name} as {value!r}, which this script does not read")
        for used in re.finditer(rf"(?:^|\n)\s*{visible}use\s+([\w:]+)::(?:{name}|\{{[^}}]*\b{name}\b[^}}]*\}});",
                                source):
            return self.constant(*self.target(module, f"{used[1]}::{name}"), outside=True, seen=seen)
        for glob in re.finditer(rf"(?:^|\n)\s*{visible}use\s+([\w:]+)::\*;", source):
            # Each module a glob imports is asked in turn; one with no such file (a module the build finds elsewhere)
            # holds nothing this script can read, and the constant is then another module's or unresolved.
            try:
                return self.constant(self.target(module, glob[1] + "::_")[0], name, outside=True, seen=seen)
            except (Unresolved, OSError, KeyError):
                continue
        raise Unresolved(f"{name} is not defined in, or imported into, {'::'.join(module)}")

    def value(self, module: tuple[str, ...], item: str):
        """One item of a table: a string, a shape, a number or a constant resolved to its value."""
        item = item.strip()
        if re.fullmatch(TEXT, item, re.S):
            return text(item)
        if SHAPE.fullmatch(item):
            return SHAPE.fullmatch(item)[1]
        if PATH.fullmatch(item):
            return self.constant(*self.target(module, item))
        raise Unresolved(f"{'::'.join(module)} has a table item {item!r} this script does not read")


def split(items: str) -> list[str]:
    """The items of a list or tuple, split at its top-level commas."""
    found, depth, start = [], 0, 0
    blank = re.sub(TEXT, lambda literal: " " * len(literal[0]), items, flags=re.S)
    for at, char in enumerate(blank):
        depth += {"(": 1, "[": 1, ")": -1, "]": -1}.get(char, 0)
        if char == "," and depth == 0:
            found.append(items[start:at])
            start = at + 1
    found.append(items[start:])
    return [item.strip() for item in found if item.strip()]


def table(source: str, name: str) -> list[str]:
    """The items of the constant list `name`."""
    found = re.search(rf"const {name}\s*:[^=]*=\s*&?\[", source)
    if found is None:
        raise Unresolved(f"the emulator no longer defines {name}")
    opened = found.end() - 1
    blank = re.sub(TEXT, lambda literal: " " * len(literal[0]), source, flags=re.S)
    depth = 0
    for at in range(opened, len(blank)):
        depth += {"[": 1, "]": -1}.get(blank[at], 0)
        if depth == 0:
            return split(source[opened + 1:at])
    raise Unresolved(f"{name} is never closed")


def rows(src: Source, module: tuple[str, ...], name: str, keys: tuple[str, ...]) -> list[dict]:
    """The tuples of the table `name`, each as `keys` name its items."""
    found = []
    for row in table(src.module(module), name):
        if not (row.startswith("(") and row.endswith(")")):
            raise Unresolved(f"{name} has an entry {row!r} that is no tuple")
        items = split(row[1:-1])
        if len(items) != len(keys):
            raise Unresolved(f"{name} has an entry of {len(items)} items, not {len(keys)}: {row!r}")
        found.append({key: src.value(module, item) for key, item in zip(keys, items)})
    return found


def number(source: str, name: str) -> int:
    found = re.search(rf"const {name}\s*:\s*(?:u16|u32|usize)\s*=\s*(\d+);", source)
    if found is None:
        raise Unresolved(f"the emulator no longer defines the number {name}")
    return int(found[1])


def function(source: str, name: str) -> str:
    found = re.search(rf"fn {name}\s*(?:<[^>]*>)?\([^{{]*(?=\{{)", source)
    if found is None:
        raise Unresolved(f"the emulator no longer defines {name}")
    return block(source, found.end())


def wording(src: Source, module: tuple[str, ...], formatted: str) -> str:
    """The template a `format!` call words, each value it formats named in braces."""
    found = re.fullmatch(rf"\s*format!\(\s*({TEXT})\s*,?\s*(.*?)\s*,?\s*\)\s*", formatted, re.S)
    if found is None:
        raise Unresolved(f"a wording is no format! call: {formatted.strip()!r}")
    template, arguments = text(found[1]), split(found[2]) if found[2].strip() else []
    names = []
    for argument in arguments:
        argument = " ".join(argument.split())
        if argument not in ARGUMENTS:
            raise Unresolved(f"a wording formats {argument!r}, which this script does not read")
        names.append(ARGUMENTS[argument])

    def placeholder(part: re.Match) -> str:
        inner = part[1]
        if inner == "":
            if not names:
                raise Unresolved(f"the wording {template!r} formats more values than it is given")
            return "{" + names.pop(0) + "}"
        if inner in NAMED:
            return "{" + inner + "}"
        return src.constant(module, inner)

    worded = re.sub(r"\{(\w*)\}", placeholder, template)
    if names:
        raise Unresolved(f"the wording {template!r} formats fewer values than it is given")
    return worded


def shapes(src: Source) -> dict[str, dict]:
    """Each shape's wording, read from the arms of `sdk_diagnostic_as`."""
    source = src.module(DIAGNOSTICS)
    body = function(source, "sdk_diagnostic_as")
    envelope = re.search(r"let envelope = \|\|\s*\{(.*?)\};", body, re.S)
    if envelope is None:
        raise Unresolved("sdk_diagnostic_as no longer words the envelope it did")
    matched = re.search(r"match shape (?=\{)", body)
    if matched is None:
        raise Unresolved("sdk_diagnostic_as no longer words each shape by a match")
    arms = block(body, matched.end())
    found: dict[str, dict] = {"envelope": {"template": wording(src, DIAGNOSTICS, envelope[1])}}
    for arm in re.finditer(r"SdkDiagnostic::(\w+)\s*=>\s*", arms):
        rest = arms[arm.end():]
        following = re.search(r"\n\s*SdkDiagnostic::\w+\s*=>", rest)
        expression = (rest[:following.start()] if following else rest).strip().rstrip(",").strip()
        if expression.startswith("{") and expression.endswith("}"):
            expression = expression[1:-1].strip()
        found[arm[1]] = shape(src, arm[1], expression)
    names = re.findall(r"^\s*(\w+),", block(source, re.search(r"enum SdkDiagnostic\s*(?=\{)", source).end()), re.M)
    if sorted(names) != sorted(name for name in found if name != "envelope"):
        raise Unresolved(f"sdk_diagnostic_as words the shapes {sorted(found)}, the enum has {sorted(names)}")
    return found


def shape(src: Source, name: str, expression: str) -> dict:
    """One arm: the wording it gives, and when it gives one."""
    if expression == "Some(envelope())":
        return {"template": "{envelope}"}
    some = re.fullmatch(r"Some\((format!\(.*\))\)", expression, re.S)
    if some:
        return {"template": wording(src, DIAGNOSTICS, some[1])}
    operation = re.fullmatch(r"operation\.map\(\|operation\|\s*\{\s*(format!\(.*\))\s*\}\)", expression, re.S)
    if operation:
        return {"template": wording(src, DIAGNOSTICS, operation[1]), "needsOperation": True}
    classed = re.fullmatch(r"\(handler_error_code\(code\)\s*==\s*(\w+)\)\.then\(envelope\)", expression)
    if classed:
        return {"template": "{envelope}", "onlyClass": src.constant(DIAGNOSTICS, classed[1])}
    raise Unresolved(f"the shape {name} is worded as {expression!r}, which this script does not read")


def request_ids(src: Source) -> dict:
    source = src.module(DIAGNOSTICS)
    body = function(source, "sdk_request_ids")
    formats = re.findall(rf"format!\(\s*({TEXT})", body, re.S)
    if len(formats) != 2:
        raise Unresolved("sdk_request_ids no longer words one id and the extended pair")
    one, pair = (text(literal) for literal in formats)
    one = re.sub(r"\{\}", "{request_id}", one)
    pair = re.sub(r"\{\}", "{extended}", pair)
    return {
        "one": one, "extended": pair,
        "extendedServices": [src.value(DIAGNOSTICS, item)
                             for item in table(source, "SDK_EXTENDED_REQUEST_ID_SERVICES")],
        "shortServices": [src.value(DIAGNOSTICS, item) for item in table(source, "SDK_SHORT_REQUEST_ID_SERVICES")],
        "shortCharacters": number(source, "SDK_SHORT_REQUEST_ID_CHARACTERS"),
        "extendedCharacters": number(source, "SDK_EXTENDED_REQUEST_ID_CHARACTERS"),
    }


def error_classes(src: Source) -> list[dict]:
    found = []
    for row in table(src.module(DIAGNOSTICS), "HANDLER_ERROR_CLASSES"):
        items = split(row[1:-1])
        if len(items) != 2 or not items[1].startswith("&["):
            raise Unresolved(f"HANDLER_ERROR_CLASSES has an entry {row!r} this script does not read")
        found.append({"class": src.value(DIAGNOSTICS, items[0]),
                      "fragments": [src.value(DIAGNOSTICS, item) for item in split(items[1][2:-1])]})
    return found


def default_class(src: Source) -> str:
    body = function(src.module(DIAGNOSTICS), "handler_error_code")
    fallback = re.search(r"HANDLER_ERROR_CLASSES.*?\.map_or\((\w+),", body, re.S)
    if fallback is None:
        raise Unresolved("handler_error_code no longer falls back to one class")
    return src.constant(DIAGNOSTICS, fallback[1])


def report(src: Source) -> dict:
    source = src.module(DIAGNOSTICS)
    return {"envelope": wording(src, DIAGNOSTICS, function(source, "quoted_provider_message")),
            "quoted": wording(src, DIAGNOSTICS, function(source, "handler_returned_message"))}


def tagging(src: Source) -> dict:
    source = src.module(TAGGING)
    worded = wording(src, TAGGING, function(source, "tagging_permission_message").replace(
        "{nested}", "{message}"))
    applies = function(source, "applies_tags")
    prefixes = re.findall(rf"strip_prefix\(({TEXT})\)", applies.split("TAG_WRITING_VERBS")[0])
    # A prefix counts where an upper case letter follows it, as Floci reads it too.
    if not prefixes or "starts_with(\"Tags\")" not in applies or "is_ascii_uppercase" not in applies:
        raise Unresolved("applies_tags no longer reads a tagging call as it did")
    return {
        "class": src.constant(TAGGING, "UNAUTHORIZED_TAGGING_OPERATION"),
        "message": worded,
        "operationPrefixes": [text(prefix) for prefix in prefixes],
        "writingVerbs": [src.value(TAGGING, item) for item in table(source, "TAG_WRITING_VERBS")],
        "verbObject": "Tags",
    }


def unauthorized(src: Source) -> dict:
    """The status and code the emulator reports every refused call with (`denied_by_the_service_role`)."""
    source = src.module(DIAGNOSTICS)
    body = function(source, "denied_by_the_service_role")
    called = re.search(r"sdk_message\(\s*signing_name\s*,\s*(\w+)\s*,\s*(\w+)\s*,", body)
    if called is None:
        raise Unresolved("denied_by_the_service_role no longer reports a refusal as it did")
    return {"status": number(source, called[1]), "code": src.constant(DIAGNOSTICS, called[2])}


def scaffold_arm(scaffolded: str, name: str, variant: str) -> str:
    """What the arm naming `variant`, alone or with others, returns in the scaffold's function `name`."""
    found = re.search(rf"Self::{variant}\(_\)(?:\s*\|\s*Self::\w+\(_\))*\s*=>\s*(.+?),?\n", function(scaffolded, name))
    if found is None:
        raise Unresolved(f"scaffolded.rs's {name} no longer answers {variant} in a way this script reads")
    return found[1].strip()


def unassumable(src: Source, scaffolded: str) -> dict:
    """How CloudFormation refuses an operation naming a role it cannot assume (`refuse_unassumable_role`): the sentence
    `unassumable_role` words, each place a parameter of it, under the query code and the status the scaffold answers
    its `validation_error` with. Every refusal of the role must be that sentence."""
    source = src.module(ROLE_TRUST)
    refused = re.findall(r"Scaffolded::validation_error\(\s*(.*?)\s*,?\s*\)\)",
                         function(source, "refuse_unassumable_role"), re.S)
    trust = function(source, "role_trust_refusal")
    trusted = re.findall(r"(?:return|=>)\s*Some\((\w+\([^()]*\))\)", trust)
    sentence = "unassumable_role(role_arn)"
    if (not refused or set(refused) - {sentence, "message"} or set(trusted) != {sentence}
            or len(trusted) != len(re.findall(r"(?:return|=>)\s*Some\(", trust))):
        raise Unresolved("service_role_trust.rs no longer refuses a role it cannot assume with one sentence")
    declared = re.search(r"fn unassumable_role\(([^)]*)\)", source)
    formatted = re.fullmatch(rf"\s*format!\(\s*({TEXT})\s*\)\s*", function(source, "unassumable_role"), re.S)
    if declared is None or formatted is None:
        raise Unresolved("unassumable_role no longer words its sentence with one format! call")
    parameters = {parameter.split(":")[0].strip() for parameter in declared[1].split(",")}
    message = text(formatted[1])
    if not set(re.findall(r"\{(\w*)\}", message)) <= parameters:
        raise Unresolved(f"unassumable_role words {message!r}, a place of which is no parameter")
    scaffolded = code(scaffolded)
    query = re.fullmatch(rf"Some\(({TEXT})\)", scaffold_arm(scaffolded, "query_error_code", "ValidationError"))
    status = scaffold_arm(scaffolded, "http_status", "ValidationError")
    if ("Self::ValidationError(" not in function(scaffolded, "validation_error") or query is None
            or not status.isdigit()):
        raise Unresolved("scaffolded.rs no longer answers a validation_error with a code and status this script reads")
    return {"message": message, "code": text(query[1]), "status": int(status)}


def operations(model: str) -> dict[str, list[str]]:
    """Each operation of the emulator's Smithy model of its one service, with the members of its input."""
    shapes = json.loads(model)["shapes"]
    services = [shape for shape in shapes.values() if shape.get("type") == "service"]
    if len(services) != 1:
        raise Unresolved(f"{MODEL} models {len(services)} services, not one")
    found = {}
    for target in services[0]["operations"]:
        operation = shapes[target["target"]]
        found[target["target"].split("#")[1]] = (list(shapes[operation["input"]["target"]]["members"])
                                                 if "input" in operation else [])
    return found


def role_members(page, modelled: dict[str, list[str]]) -> dict[str, str]:
    """By operation, the member of its input naming the role it refuses when CloudFormation cannot assume it: each
    operation whose handler, read for every operation of the model, calls `refuse_unassumable_role` on a member, as
    the handler names the member (`snake`)."""
    members = {}
    for operation, inputs in sorted(modelled.items()):
        source = code(page(OPS + snake(operation) + ".rs"))
        fields = set(REFUSED_MEMBER.findall(source))
        named = {member for member in inputs if snake(member) in fields}
        if (len(REFUSED_MEMBER.findall(source)) != len(ROLE_REFUSAL.findall(source))
                or len({snake(member) for member in named}) != len(fields) or len(named) > 1):
            raise Unresolved(f"{operation}'s handler refuses a role it cannot assume other than as one member of its "
                             f"input")
        if named:
            members[operation] = named.pop()
    if not members:
        raise Unresolved("no operation's handler refuses a role CloudFormation cannot assume")
    return members


def glob_super(src: Source, module: tuple[str, ...]) -> str:
    """`module`'s source, which must see its parent's items (`use super::*;`), as a bare path in it names them."""
    source = src.module(module)
    if not re.search(r"(?:^|\n)use super::\*;", source):
        raise Unresolved(f"{'::'.join(module)} no longer sees its parent's items")
    return source


def own_words(src: Source) -> dict:
    """Each type whose refusal CloudFormation reports as it reads, with the codes its provider still quotes."""
    owner = glob_super(src, OWNER)
    listed = re.fullmatch(r"\s*!matches!\(\s*self,\s*(Self::[^|]+(?:\|\s*Self::[^|]+)*?)\s*\)\s*",
                          function(owner, "reported_by_a_resource_provider"))
    if listed is None:
        raise Unresolved("owner.rs no longer lists the types reported with no provider as it did")
    through = function(owner, "reports_a_refusal_through_a_provider")
    quoted = {variant.strip(): src.constant(*src.target(OWNER, code)) for variant, code in re.findall(
        r"if matches!\(self, (Self::.+?)\) \{\s*return code == ([\w:]+);\s*\}", through)}
    if not re.search(r"self\.reported_by_a_resource_provider\(\)\s*$", through):
        raise Unresolved("owner.rs no longer answers the other refusals by the type's report")
    owner_for = function(owner, "owner_for")
    types = {}
    for variant in (item.strip() for item in listed[1].split("|")):
        names = []
        if own := re.fullmatch(r"Self::(\w+)", variant):
            names = re.findall(rf"if resource_type == ([\w:]+) \{{\s*return Some\(Owner::{own[1]}\);", owner_for)
            module = OWNER
        elif built := re.fullmatch(r"Self::Builtin\(Provisioner::(\w+)\(_\)\)", variant):
            arm = re.search(rf"((?:[\w:]+\s*\|\s*)*[\w:]+)\s*=>\s*\{{\s*\w+\(resource_type\)\s*"
                            rf"\.map\(Provisioner::{built[1]}\)", glob_super(src, PROVISIONER_FOR))
            names = [] if arm is None else [name.strip() for name in arm[1].split("|")]
            module = PROVISIONER_FOR
        if not names:
            raise Unresolved(f"no arm resolves a type to {variant}")
        for name in names:
            types[src.constant(*src.target(module, "super::" + name))] = [quoted[variant]] if variant in quoted else []
    if set(quoted) - {item.strip() for item in listed[1].split("|")}:
        raise Unresolved("owner.rs quotes a refusal of a type it reports through a provider")
    return dict(sorted(types.items()))


def requirement(common: str, name: str) -> dict:
    """The vendor and resource type the ARN requirement `name` admits, as `common/src/arn.rs` defines it."""
    found = re.search(rf"pub const {name}: Requirement = Requirement \{{\s*vendor: ({TEXT}),\s*"
                      rf"resource_type: Some\(({TEXT})\),", common)
    if found is None:
        raise Unresolved(f"common/src/arn.rs no longer defines {name} with a vendor and a resource type")
    return {"vendor": text(found[1]), "type": text(found[2])}


def pass_role(src: Source, common: str) -> dict:
    """Which roles a resource's properties hand to its service, and when the stack's caller is asked to pass them."""
    source = src.module(PASS_ROLE)
    named = function(source, "names_a_role")
    suffixes = re.findall(rf"strip_suffix\(({TEXT})\)", named)
    stem = re.fullmatch(rf"\s*let stem = name((?:\s*\.(?:strip_suffix\({TEXT}\)|or_else\(\|\|\s*name\.strip_suffix\("
                        rf"{TEXT}\)\)))+)\s*\.unwrap_or\(name\);\s*stem\.ends_with\(({TEXT})\)\s*", named)
    walk = function(source, "collect_roles")
    start = re.fullmatch(r"\s*let mut found = Vec::new\(\);\s*collect_roles\(properties, (\d+), &mut found\);"
                         r"\s*found\s*", function(source, "passed_roles"))
    role_form = re.search(r"names_a_role\(name\)\s*&&\s*::service_common::arn::(\w+)\.admits\(role\)", walk)
    principal = function(source, "principal_of")
    refused = re.search(r"code:\s*super::service_role::(\w+)\.to_string\(\)", function(source, "refusal"))
    if (not suffixes or stem is None or "if depth > MAX_PROPERTY_DEPTH {" not in walk
            or role_form is None or start is None
            or not re.search(r"collect_roles\(member, depth \+ 1, found\);", walk)
            or not re.search(r"collect_roles\(item, depth \+ 1, found\);", walk)
            or "Value::Array(items)" not in walk or refused is None
            or not re.search(r"Some\(_\)\s*=>\s*Arc::new\(Caller::default\(\)\)", principal)
            or not re.search(r"None\s*=>\s*Arc::new\(Caller::of\(engine,\s*ctx\)\)", principal)):
        raise Unresolved("pass_role.rs no longer reads the roles a resource passes as it did")
    reconcile = src.module(RECONCILE)
    handlers = re.findall(r"pass_role::refusal\([^)]*\)\s*\{\s*Some\(refused\)\s*=>\s*Err\(refused\),.*?"
                          r"provisioner\.(\w+)\(", reconcile, re.S)
    if not handlers:
        raise Unresolved("reconcile.rs no longer asks for a passed role before a handler call")
    return {
        "action": src.constant(PASS_ROLE, "PASS_ROLE"),
        "suffixes": [text(suffix) for suffix in suffixes],
        "stem": text(stem[2]),
        "fromDepth": int(start[1]),
        "maxDepth": number(source, "MAX_PROPERTY_DEPTH"),
        "roleArn": requirement(common, role_form[1]),
        "asCaller": True,
        "handlers": sorted(set(handlers)),
        "code": src.constant(("service_role",), refused[1]),
    }


def suite_checks(archive: bytes) -> dict:
    """The suite's commit, and each string of each check quoting a handler's access denied message that quotes an
    SDK's diagnostic after an access denied reason, by the check's path."""
    commit, sources = checks(archive, lambda batch: [QUOTED in source and DENIED in source for source in batch])
    quoted = {}
    for path, source in sorted(sources.items()):
        found = sorted({worded for node in ast.walk(ast.parse(source))
                        if isinstance(node, (ast.Constant, ast.JoinedStr))
                        for worded in [check_text(node)] if worded and "Service: " in worded})
        if found:
            quoted[path] = found
    return {"commit": commit, "quoted": quoted}


def pattern(template: str, shapes: dict[str, dict]) -> re.Pattern:
    """What a diagnostic worded by `template` reads as in a check, its service name and status as groups."""
    template = template.replace("{envelope}", shapes["envelope"]["template"])
    parts = re.split(r"(\{\w+\})", template)
    wild = {"{service}": r"(?P<name>[A-Za-z0-9 ]+?)", "{status}": r"(?P<status>\d+)", "{attempts}": r"[^)]*",
            "{ids}": r"Request ID: [^)]*?", "{code}": r"[A-Za-z.]+", "{operation}": r"[A-Za-z]+"}
    return re.compile("".join(wild.get(part, re.escape(part)) for part in parts))


def spelling(action: str) -> str:
    """How a refusal writes an action: its namespace in upper case (`upper`), all of it in lower case (`lower`), an
    operation's name starting in upper case as AWS names every operation, or as the action is named (`named`)."""
    namespace, _, operation = action.partition(":")
    if namespace.isupper():
        return "upper"
    return "lower" if operation.islower() else "named"


def observed_refusals(read: dict, shapes: dict[str, dict]) -> dict[str, dict]:
    """By the SDK's name of a service, the status and the shape of the diagnostic each check of the suite quotes its
    refused call with, where it follows an access denied reason (a policy that allows nothing, or denies), how the
    reason writes the action where it names one, and the checks recording it. Two checks recording one service two
    ways fail the read."""
    patterns = {name: pattern(shape["template"], shapes) for name, shape in shapes.items() if name != "envelope"}
    found: dict[str, dict] = {}
    for path, strings in read["quoted"].items():
        for worded in strings:
            # A pattern a check matches with writes its parentheses escaped.
            plain = re.sub(r"\\([()])", r"\1", worded)
            for opened in re.finditer(r"\(Service: ", plain):
                if "polic" not in plain[:opened.start()]:
                    continue
                matches = [(name, match) for name, regex in patterns.items()
                           for match in [regex.match(plain, opened.start())] if match]
                if not matches:
                    raise Unresolved(f"{path} quotes a diagnostic worded in no shape: {plain[opened.start():]!r}")
                name, match = max(matches, key=lambda named: len(named[1][0]))
                entry = {"status": int(match["status"]), "shape": name}
                allowed = re.search(r"allows the (\S+:\S+) action $", plain[:opened.start()])
                if allowed:
                    entry["spelling"] = spelling(allowed[1])
                held = found.setdefault(match["name"], {**entry, "checks": []})
                held.setdefault("spelling", entry.get("spelling"))
                if any(held[key] not in (value, None) for key, value in entry.items()):
                    raise Unresolved(f"{path} records {match['name']} as {entry}, another check as {held}")
                if path not in held["checks"]:
                    held["checks"].append(path)
    return {name: {key: value for key, value in entry.items() if value is not None}
            for name, entry in sorted(found.items())}


def read_all(fetch, fetch_suite=fetch_archive) -> dict:
    """Every page `build` reads, by URL: it is built once with `fetch`, which records each page it asks for; and
    under the suite's archive, the strings of its checks that quote a handler's refused call."""
    read: dict = {ARCHIVE: suite_checks(fetch_suite(ARCHIVE))}

    def page(at: str):
        if at not in read:
            read[at] = fetch(at)
        return read[at]

    try:
        build(page)
    except KeyError as e:
        raise OSError(f"could not read {e}") from e
    return read


def build(page) -> dict:
    src = Source(page)
    attempts_source = src.module(DIAGNOSTICS)
    built = {
        "_source": {
            "emulator": EMULATOR,
            "files": [url(module).removeprefix(RAW) for module in (SERVICE_ROLE, ROLE_TRUST, DIAGNOSTICS, TAGGING,
                                                                   PASS_ROLE, RECONCILE, OWNER, PROVISIONER_FOR)]
            + [SCAFFOLDED.removeprefix(RAW.removesuffix("state/")),
               COMMON_ARN.removeprefix(SERVICES), MODEL.removeprefix(RAW.removesuffix("src/state/"))],
            "operations": OPS.removeprefix(RAW.removesuffix("state/")) + "<operation>.rs, for each operation of "
                                                                         "the Smithy model",
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "How CloudFormation reports a resource whose handler's call was refused, as AWS's emulator words "
                    "it: the role session the calls are made under, the status and code it reports a refused call "
                    "with, by signing name the name and shape of the SDK's "
                    "diagnostic (with the services sharing a signing name and the providers wording another name or "
                    "shape), each shape's wording, the request ids, the attempt count, the class of a refusal's code, "
                    "the envelope the quoted message is reported in, the wrapping of a refused tagging call, and the "
                    "refusal of an operation naming a role CloudFormation cannot assume (with, by operation, the "
                    "member naming it), and the roles a resource "
                    "passes its service, which a stack carried out as its caller needs `passRole.action` on. "
                    "`ownWords` gives the types whose refusal is reported as it reads, with no envelope, each with "
                    "the codes its provider still answers in the envelope. "
                    "`observed` is what AWS's evaluation suite records AWS reporting a refused call with, by the SDK's "
                    "name of the service: its status, the shape of the diagnostic and how the reason writes the action "
                    "(`upper` its namespace in upper case, `lower` all in lower case, `named` as named), with the "
                    "checks recording it. "
                    "Placeholders are in braces.",
        },
        "sessionName": src.constant(SERVICE_ROLE, "SESSION_NAME"),
        "unassumableRole": {**unassumable(src, page(SCAFFOLDED)),
                            "members": role_members(page, operations(page(MODEL)))},
        "passRole": pass_role(src, page(COMMON_ARN)),
        "ownWords": own_words(src),
        "unauthorized": unauthorized(src),
        "services": {row["signingName"]: {"name": row["name"], "shape": row["shape"]}
                     for row in rows(src, DIAGNOSTICS, "SDK_SERVICE_NAMES", ("signingName", "name", "shape"))},
        "sharedNames": rows(src, DIAGNOSTICS, "SDK_SHARED_NAME_SERVICES",
                            ("signingName", "operation", "name", "shape")),
        "sharedPrefixes": rows(src, DIAGNOSTICS, "SDK_SHARED_NAME_PREFIXES",
                               ("signingName", "uriPrefix", "name", "shape")),
        "surfaceProviders": rows(src, DIAGNOSTICS, "SDK_SURFACE_PROVIDERS",
                                 ("signingName", "uriPrefix", "operation", "name", "shape")),
        "providerShapes": rows(src, DIAGNOSTICS, "SDK_PROVIDER_SHAPES", ("signingName", "operation", "shape")),
        "providerNames": rows(src, DIAGNOSTICS, "SDK_PROVIDER_SERVICE_NAMES", ("signingName", "operation", "name")),
        "shapes": shapes(src),
        "requestIds": request_ids(src),
        "attempts": {
            "retried": number(attempts_source, "SDK_RETRIED_ATTEMPTS"),
            "single": number(attempts_source, "SDK_SINGLE_ATTEMPT"),
            "retriedClasses": [src.value(DIAGNOSTICS, item) for item in table(attempts_source, "SDK_RETRIED_CLASSES")],
        },
        "handlerErrorClasses": error_classes(src),
        "defaultClass": default_class(src),
        "report": report(src),
        "tagging": tagging(src),
    }
    built["observed"] = observed_refusals(page(ARCHIVE), built["shapes"])
    built["_source"]["suite"] = SUITE
    built["_source"]["commit"] = page(ARCHIVE)["commit"]
    shapes_named = {row["shape"] for key in ("sharedNames", "sharedPrefixes", "surfaceProviders", "providerShapes")
                    for row in built[key]} | {entry["shape"] for entry in built["services"].values()}
    if not shapes_named <= set(built["shapes"]):
        unworded = sorted(shapes_named - set(built["shapes"]))
        raise Unresolved(f"a table names the shapes {unworded}, which are not worded")
    return built


def main(argv: list[str] | None = None, fetch=fetch_url, fetch_suite=fetch_archive) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, lambda fetch_text: read_all(fetch_text, fetch_suite),
                                FIELDS, fetch, build, "AWS's emulator of CloudFormation and evaluation suite", None,
                                lambda built: f"{len(built['services'])} services")


if __name__ == "__main__":
    sys.exit(main())
