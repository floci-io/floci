#!/usr/bin/env python3
"""Vendor what IAM and STS answer a request member breaking its constraints, as AWS's evaluation suite records it, into
src/main/resources/aws/iam-validation-answers.json, which regen_iam_shapes.py and regen_sts_shapes.py read.

Botocore models each member's constraints, not the words a refusal of one is answered in. AWS's evaluation suite, whose
fidelity tests were each "verified against at least two sandboxed AWS accounts", records them, in two forms:

    1 validation error detected: Value at 'tagKeys' failed to satisfy constraint: Member must satisfy constraint:
        [Member must have length less than or equal to 128, Member must have length greater than or equal to 1, ...]
    The specified value for roleName is invalid. It must contain only alphanumeric characters and/or the following:
        +=,.@_-

    https://github.com/aws/aws-emulator-evaluation-suite (CC0-1.0), its manifest naming the operations each test calls

This script reads every recording and every check of the suite's archive naming IAM or STS, never running one, with its
README and its manifest. Each answer in ValidationError, the code the Query protocol's validation layer answers in, is
copied by the service and the operation it was answered on:

- one in the first form (`violations`) as each member it names: the path, whether the value is written beside it
  (`quoted`), the value the request sent, where the recording pins it, and each constraint, read into its fields
  (`maxLength`, `minLength`, `length`, `pattern`, `enum`, `notNull`, `minValue`, `maxValue`, `lengthBound` and
  `valueBound` where a check formats which bound it is, and the constraints a list's members or a map's keys are held
  to, `members` and `keys`);
- one in the second (`sentences`) as the member it names, the sentence with that name written {member}, and the value;
- any other (`answers`) as the message, each value the request sent written {Member} by the member that sent it.

Each answer a recording holds in another code (`refusals`) is copied the same way, as the code, the message with each
value the request sent written {Member}, and the status, by the operation the step answered it on.

A list the request sends empty, `TagKeys=` as botocore writes an empty list on the Query protocol, is no member left
out: the suite records IAM answering one in the operation's own error, past the validation layer. Each such answer in
another code (`emptyLists`) is kept as the member, the code, the message and the status, on the operation the
recording answered it on and on each operation a handler of AWS's emulator's IAM crate answers the same message on for
the same member through the same function of its state module, which reads it as one rule for each of them:

    https://github.com/aws/aws-emulator (CC0-1.0), services/service-com-amazonaws-iam-awsidentitymanagementv20100508

A check may write a message's clauses as strings of their own, AWS listing several in either order; each is read as
one. A recording's step names the operation it answers; a check names none, so each answer it asserts is kept
(`checks`) with the operations of IAM or STS the manifest says it calls whose request has the member it names, one of
which, as far as the manifest lists them, answered it. One no such operation has is another service's, a check naming
several services asserting their answers too. A constraint in a wording not read here is refused, as are a README no
longer saying each test was verified against AWS and an archive naming no commit, so a source reworded loses nothing
unseen.
"""

from __future__ import annotations

import ast
import io
import json
import re
import sys
import tarfile
from datetime import datetime, timezone
from pathlib import Path
from typing import Callable

import fetch_access_denied_forms as forms
import fetch_iam_quota_refusals as emulator
import vendored_sources
from fetch_eks_conditions import fetch_url
from regen_partitions import resolve_botocore_data
from regen_query_services import latest_model_dir
from request_shapes import load_model

SUITE = "https://github.com/aws/aws-emulator-evaluation-suite"
SUITE_ARCHIVE = forms.ARCHIVE
MANIFEST = "manifest.jsonl"
README = "README.md"
VERIFIED_RE = re.compile(r"Every fidelity test was verified against at least two sandboxed AWS accounts\.")
CHECK_RE = re.compile(r"behavioral/(?P<services>[^/]+)/check_[^/]+\.py")
RECORDING_RE = re.compile(r"wire/(?P<services>[^/]+)/[^/]+\.json")
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "src/main/resources/aws/iam-validation-answers.json"
FIELDS = ("services", "checks")
SERVICES = ("iam", "sts")

DETECTED_RE = re.compile(r"\d+ validation errors? detected: ")
VIOLATION_RE = re.compile(r"Value(?: (?P<null>null)| '(?P<value>.*?)')? at '(?P<path>[^']+)' failed to satisfy "
                          r"constraint: (?P<constraint>.*?)(?=; Value(?: null| '.*?')? at '|$)", re.S)
SENTENCE_RE = re.compile(r"The specified value for (?P<member>[A-Za-z][A-Za-z0-9]*) is invalid\. .+", re.S)
BINDING_RE = re.compile(r"\{\{(?P<name>[a-z_][a-z0-9_]*)\}\}")
NEXT_RULE_RE = re.compile(r", (?=Member must |Map keys must )")
RULES = (
    (re.compile(r"Member must have length less than or equal to (?P<n>\d+|\{\})"), "maxLength"),
    (re.compile(r"Member must have length greater than or equal to (?P<n>\d+|\{\})"), "minLength"),
    (re.compile(r"Member must have length equal to (?P<n>\d+|\{\})"), "length"),
    (re.compile(r"Member must have value less than or equal to (?P<n>-?\d+|\{\})"), "maxValue"),
    (re.compile(r"Member must have value greater than or equal to (?P<n>-?\d+|\{\})"), "minValue"),
    # A check may format which bound it is, one message standing for either.
    (re.compile(r"Member must have length \{\}(?: than or equal to (?P<n>\d+|\{\}))?"), "lengthBound"),
    (re.compile(r"Member must have value \{\}(?: than or equal to (?P<n>-?\d+|\{\}))?"), "valueBound"),
)
PATTERN_RE = re.compile(r"Member must satisfy regular expression pattern: (?P<pattern>.*)", re.S)
ENUM_RE = re.compile(r"Member must satisfy enum value set: \[(?P<values>.*)\]", re.S)
NOT_NULL = "Member must not be null"
VALUE = "{}"
NESTED_RE = re.compile(r"(?P<of>Member|Map keys) must satisfy constraint: \[(?P<rules>.*)\]", re.S)
EMPTY = ""
# A function of the emulator's state module giving one of several fixed refusals, or none.
REFUSER_RE = re.compile(r"\bpub\s+fn\s+(?P<name>[a-z_]\w*)\b[^{;]*?->\s*Option<&'static\s+str>\s*\{")
REFUSAL_RE = re.compile(rf"\bSome\(\s*(?:crate::state::|super::)?(?P<name>{emulator.NAME})\s*\)")
# A handler answering what such a function gives for one member of its request, in an error of its operation.
REFUSED_RE = re.compile(r"\bif\s+let\s+Some\((?P<variable>[a-z_]\w*)\)\s*=\s*crate::state::(?P<refuser>[a-z_]\w*)\("
                        r"(?P<arguments>[^{;]*?)\)\s*\{\s*return\s+Err\(\s*(?P<operation>[A-Z]\w*)ErrorModeled::"
                        r"(?P<shape>[A-Z]\w*)\(\s*(?P=shape)\s*\{\s*message:\s*Some\((?P=variable)\.to_string\(\)\)")
INPUT_RE = re.compile(r"\binput\.(?P<field>[a-z_]\w*)\b")


def rules(text: str) -> list[dict]:
    """Each constraint of a comma-separated list of them, read into its fields."""
    return [constraint(rule) for rule in NEXT_RULE_RE.split(text)]


def constraint(text: str) -> dict:
    """One constraint a member breaks, read into its fields; a wording not read here is refused. One a check formats
    whole states none."""
    if text == VALUE:
        return {}
    nested = NESTED_RE.fullmatch(text)
    if nested:
        return {"members" if nested.group("of") == "Member" else "keys": rules(nested.group("rules"))}
    for rule, field in RULES:
        matched = rule.fullmatch(text)
        if matched:
            # A check may write the bound from a value of its own, which is no number it states.
            return {field: None if matched.group("n") in (None, VALUE) else int(matched.group("n"))}
    matched = PATTERN_RE.fullmatch(text)
    if matched:
        return {"pattern": matched.group("pattern")}
    matched = ENUM_RE.fullmatch(text)
    if matched:
        return {"enum": matched.group("values").split(", ")}
    if text == NOT_NULL:
        return {"notNull": True}
    raise ValueError(f"a constraint in a wording not read here: {text!r}")


def violations(message: str, clause: bool = False) -> list[dict] | None:
    """Each member a message in the validation layer's form names, with the constraint it broke; none for a message in
    another form. A check may write one of its clauses alone (`clause`), where AWS lists several in either order."""
    detected = DETECTED_RE.match(message)
    if detected is None and not (clause and VIOLATION_RE.match(message)):
        return None
    found, at = [], detected.end() if detected else 0
    # A clause in another form ("Invalid value at 'x'") is no member's constraint: the message is kept whole.
    if not VIOLATION_RE.match(message, at):
        return None
    for matched in VIOLATION_RE.finditer(message, at):
        if matched.start() != at:
            raise ValueError(f"a validation message not read whole: {message!r}")
        found.append({"path": matched.group("path"),
                      "quoted": matched.group("null") is not None or matched.group("value") is not None,
                      "value": matched.group("value"),
                      "constraints": [constraint(matched.group("constraint"))]})
        at = matched.end() + (2 if message.startswith("; ", matched.end()) else 0)
    if not found or at != len(message):
        raise ValueError(f"a validation message not read whole: {message!r}")
    return found


def pinned(bindings: list) -> dict[str, str | None]:
    """The value each binding of a recording stands for, where it is pinned; none where it is generated or read from
    the environment."""
    raw = {binding["name"]: binding.get("pinned") for binding in bindings or [] if isinstance(binding, dict)
           and isinstance(binding.get("name"), str)}
    resolved: dict[str, str | None] = {}

    def value(name: str, seen: frozenset) -> str | None:
        if name in resolved:
            return resolved[name]
        text = raw.get(name)
        if not isinstance(text, str) or name in seen:
            return None
        parts, at = [], 0
        for matched in BINDING_RE.finditer(text):
            inner = value(matched.group("name"), seen | {name})
            if inner is None:
                return None
            parts += [text[at:matched.start()], inner]
            at = matched.end()
        resolved[name] = "".join(parts) + text[at:]
        return resolved[name]

    for name in raw:
        resolved[name] = value(name, frozenset())
    return resolved


def sent(text: str, bindings: dict[str, str | None]) -> str | None:
    """A value a recording sent, its bindings put in; none where one is not pinned."""
    parts, at = [], 0
    for matched in BINDING_RE.finditer(text):
        value = bindings.get(matched.group("name"))
        if value is None:
            return None
        parts += [text[at:matched.start()], value]
        at = matched.end()
    return "".join(parts) + text[at:]


def member_of(path: str) -> str:
    """The request member the first name of a path is, as the validation layer lowers its first letter."""
    name = path.split(".", 1)[0]
    return name[:1].upper() + name[1:]


def parameter(request: dict[str, str], member: str) -> str | None:
    """The value a Query request sent for a top-level member, where it sent one as a scalar."""
    value = request.get(member)
    return value if isinstance(value, str) else None


def templated(message: str, request: dict[str, str], bindings: dict[str, str | None] | None = None) -> str:
    """A message with each value the request sent written {Member}, the longest first: as the request writes it, and
    with each binding the recording pins put in, a recording writing the message either way."""
    written = message.replace("{", "{{").replace("}", "}}")
    values = [(member, spelled) for member, value in request.items()
              if isinstance(value, str) and member not in ("Action", "Version")
              for spelled in {value, BINDING_RE.sub(lambda matched: (bindings or {}).get(matched.group("name"))
                                                    or matched.group(), value)} if len(spelled) >= 2]
    for member, value in sorted(values, key=lambda item: -len(item[1])):
        written = written.replace(value.replace("{", "{{").replace("}", "}}"), "{" + member + "}")
    return written


def answered(message: str, request: dict[str, str], bindings: dict[str, str | None]) -> tuple[str, dict | list]:
    """Which field an answer in the validation layer's code goes to, and what it holds."""
    found = violations(message)
    if found is not None:
        for violation in found:
            raw = violation["value"] if violation["value"] is not None \
                else parameter(request, member_of(violation["path"]))
            violation["value"] = sent(raw, bindings) if raw is not None else None
        return "violations", found
    matched = SENTENCE_RE.fullmatch(message)
    if matched:
        member = member_of(matched.group("member"))
        raw = parameter(request, member)
        return "sentences", {"member": member,
                             "template": message.replace(matched.group("member"), "{member}", 1),
                             "value": sent(raw, bindings) if raw is not None else None}
    return "answers", {"message": templated(message, request, bindings)}


def refused(test: dict) -> list[tuple[dict, dict]]:
    """Each step of a recording refusing an IAM or STS operation, with the error it answers."""
    found = []
    for step in test.get("steps", []):
        if step.get("service") not in SERVICES or not isinstance(step.get("operation"), str):
            continue
        body = step.get("output", {}).get("body")
        error = body.get("ErrorResponse", {}).get("Error") if isinstance(body, dict) else None
        if isinstance(error, dict) and isinstance(error.get("Code"), str) and isinstance(error.get("Message"), str):
            found.append((step, error))
    return found


def validation_code(suite: dict[str, str]) -> str:
    """The code the suite's recordings answer every message of the validation layer's form in."""
    codes = {error["Code"] for path, text in suite.items() if RECORDING_RE.fullmatch(path)
             for _, error in refused(json.loads(text)) if DETECTED_RE.match(error["Message"])}
    if len(codes) != 1:
        raise ValueError(f"the suite's recordings answer the validation layer's messages in {sorted(codes)}, not in "
                         f"one code")
    return codes.pop()


def recording(path: str, text: str, models: dict, code: str) -> list[tuple[str, str, str, dict]]:
    """Each answer in `code`, the validation layer's, the recording holds of IAM or STS, and each in another code to a
    request sending a list empty: the service, the operation, the field, and what it holds."""
    test = json.loads(text)
    bindings = pinned(test.get("bindings"))
    found = []
    for step, error in refused(test):
        request = step.get("input", {}).get("body")
        request = request if isinstance(request, dict) else {}
        if error["Code"] != code:
            found.append((step["service"], step["operation"], "refusals", {
                "code": error["Code"], "message": templated(error["Message"], request, bindings),
                "status": step["output"].get("status")}))
            for member in sent_empty(models[step["service"]], step["operation"], request):
                found.append((step["service"], step["operation"], "emptyLists", {
                    "member": member, "code": error["Code"], "message": templated(error["Message"], request, bindings),
                    "status": step["output"].get("status")}))
            continue
        field, held = answered(error["Message"], request, bindings)
        for entry in held if isinstance(held, list) else [held]:
            found.append((step["service"], step["operation"], field, {**entry, "status": step["output"].get("status")}))
    return found


def sent_empty(model: dict, operation: str, request: dict[str, str]) -> list[str]:
    """Each top-level list member of `operation`'s request the Query request sends empty, as botocore writes an empty
    list: the member's name with no value and no member numbered under it."""
    shape = model["shapes"].get(model["operations"].get(operation, {}).get("input", {}).get("shape"), {})
    return [member for member, target in shape.get("members", {}).items()
            if model["shapes"][target["shape"]]["type"] == "list" and request.get(member) == EMPTY
            and not any(key.startswith(member + ".") for key in request)]


def snake(member: str) -> str:
    """A member's name as the emulator's generated Rust names the field holding it."""
    return re.sub(r"(?<=[a-z0-9])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])", "_", member).lower()


def emulator_refusals(state: dict[str, str], handlers: dict[str, str], model: dict, wanted: set[str]) -> list[dict]:
    """Each fixed refusal among `wanted` a handler of the emulator's IAM crate answers for one member of its request
    through a function of the state module giving it: the operation, the member, the message, the code and status
    botocore's model gives the error's shape, and the handler. `state` holds the state module and each submodule it
    re-exports whole, by URL. The shape is read from botocore's model whether or not it lists the error on the
    operation: an operation's list of errors is no list of every error it answers, and the emulator's answer is one."""
    crate = emulator.Crate(state)
    refusers: dict[str, list[str]] = {}
    for url, text in crate.sources.items():
        for refuser in REFUSER_RE.finditer(text):
            body = text[refuser.end():emulator.closing(text, refuser.end())]
            given = [crate.item("texts", refusal.group("name"), url) for refusal in REFUSAL_RE.finditer(body)]
            if given and None not in given and wanted & set(given):
                refusers.setdefault(refuser.group("name"), given)
    found = []
    for path, text in sorted(handlers.items()):
        for refused in REFUSED_RE.finditer(emulator.code(text)):
            operation = refused.group("operation")
            if refused.group("refuser") not in refusers or operation not in model["operations"]:
                continue
            fields = {field.group("field") for field in INPUT_RE.finditer(refused.group("arguments"))}
            members = [member for member in request_members(model, operation) if snake(member) in fields]
            if len(members) != 1:
                raise ValueError(f"{path} answers {refused.group('refuser')} for {sorted(fields)}, not one member of "
                                 f"{operation}'s request")
            error = model["shapes"].get(refused.group("shape"), {}).get("error")
            if error is None:
                raise ValueError(f"{path} answers {operation} in {refused.group('shape')}, no error of botocore's "
                                 f"model")
            error = {"code": error.get("code", refused.group("shape")), "status": error["httpStatusCode"]}
            for message in wanted & set(refusers[refused.group("refuser")]):
                found.append({"operation": operation, "member": members[0], "message": message, **error,
                              "source": path})
    return found


def strings(source: str) -> set[str]:
    """Every string a check writes whole, Python joining adjacent literals; an f-string's values written {}."""
    tree = ast.parse(source)
    inner = {id(part) for node in ast.walk(tree) if isinstance(node, ast.JoinedStr) for part in node.values}
    found = set()
    for node in ast.walk(tree):
        if isinstance(node, ast.Constant) and isinstance(node.value, str) and id(node) not in inner:
            found.add(node.value)
        elif isinstance(node, ast.JoinedStr):
            parts = []
            for part in node.values:
                if isinstance(part, ast.Constant):
                    parts.append(part.value)
                elif isinstance(part, ast.FormattedValue):
                    parts.append("{}")
            found.add("".join(parts))
    return found


def check(path: str, source: str, operations: list[tuple[str, str]], models: dict) -> list[tuple]:
    """Each answer in either form the check asserts, on each operation of IAM or STS the manifest says it calls whose
    request has the member it names."""
    found = []
    for string in sorted(strings(source)):
        sentence = SENTENCE_RE.fullmatch(string)
        if DETECTED_RE.match(string) or VIOLATION_RE.match(string):
            named = [matched.group("path") for matched in VIOLATION_RE.finditer(string)]
        elif sentence:
            named = [sentence.group("member")]
        else:
            continue
        # A check comparing AWS's clauses as a set writes the count before them as a string of its own, naming none.
        if not named:
            continue
        placed = [(service, operation) for service, operation in operations
                  if all(member_of(name) in request_members(models[service], operation) for name in named)]
        if not placed:
            continue
        if sentence:
            held = [("sentences", {"member": member_of(sentence.group("member")),
                                   "template": string.replace(sentence.group("member"), "{member}", 1),
                                   "value": None})]
        else:
            held = [("violations", {**violation, "value": None if violation["value"] in (None, "{}")
                                    else violation["value"]}) for violation in violations(string, clause=True)]
        for field, entry in held:
            found.append((None, None, field, {**entry, "status": None,
                                              "operations": [":".join(call) for call in placed]}))
    return found


def request_members(model: dict, operation: str) -> set[str]:
    shape = model["operations"].get(operation, {}).get("input", {}).get("shape")
    return set(model["shapes"].get(shape, {}).get("members", {})) if shape else set()


def manifest_operations(manifest: str, models: dict) -> dict[str, list[tuple[str, str]]]:
    """The IAM and STS operations the manifest says each check calls, by the check's path."""
    found = {}
    for line in manifest.splitlines():
        if line.strip():
            row = json.loads(line)
            if row.get("kind") == "behavioral" and isinstance(row.get("path"), str):
                found[row["path"]] = sorted(
                    tuple(called.split(":", 1)) for called in row.get("operations", [])
                    if called.split(":", 1)[0] in models and called.split(":", 1)[1]
                    in models[called.split(":", 1)[0]]["operations"])
    return found


def read_suite(archive: bytes) -> tuple[str, dict[str, str]]:
    """The commit the suite's archive holds, and by path its README, its manifest, and each recording and check naming
    IAM or STS."""
    read: dict[str, str] = {}
    with tarfile.open(fileobj=io.BytesIO(archive), mode="r|gz") as tar:
        for entry in tar:
            path = entry.name.split("/", 1)[1] if "/" in entry.name else ""
            test = CHECK_RE.fullmatch(path) or RECORDING_RE.fullmatch(path)
            if not entry.isfile() or not (test and set(test.group("services").split("__")) & set(SERVICES)
                                          or path in (MANIFEST, README)):
                continue
            read[path] = tar.extractfile(entry).read().decode("utf-8", "replace")
        commit = tar.pax_headers.get("comment")
    if not commit or not re.fullmatch(r"[0-9a-f]{40}", commit):
        raise ValueError("the suite's archive names no commit")
    return commit, read


def service_models() -> tuple[dict, str]:
    data, provenance = resolve_botocore_data(None)
    return {service: load_model(data, latest_model_dir(data, service)) for service in SERVICES}, provenance


def build(read: Callable[[str], object], models: dict | None = None, provenance: str | None = None) -> dict:
    if models is None:
        models, provenance = service_models()
    suite_commit, suite = read(SUITE_ARCHIVE)
    if MANIFEST not in suite or README not in suite or not VERIFIED_RE.search(suite[README]):
        raise ValueError(f"the suite's {README} no longer says each test was verified against AWS, or it has no "
                         f"{MANIFEST}")
    calls = manifest_operations(suite[MANIFEST], models)
    # Linked at the branch, the commit read being `_source`'s, so a refresh changing nothing the suite says is none.
    suite_base = SUITE + "/blob/main/"
    code = validation_code(suite)
    held: dict[tuple, dict] = {}
    for path, text in sorted(suite.items()):
        if RECORDING_RE.fullmatch(path):
            found = recording(path, text, models, code)
        elif CHECK_RE.fullmatch(path):
            if path not in calls:
                raise ValueError(f"the suite's {MANIFEST} lists no check {path}")
            found = check(path, text, calls[path], models)
        else:
            continue
        for service, operation, field, entry in found:
            key = (service, operation, field, json.dumps(entry, sort_keys=True))
            held.setdefault(key, {**entry, "sources": []})["sources"].append(suite_base + path)
    # The emulator answers a list sent empty as the suite records it on the operations it answers the same message
    # on for the same member, through the same function of its state module.
    state = read(emulator.STATE)
    refusals = emulator_refusals({emulator.STATE: state, **{url: read(url) for url in emulator.reexported(state)}},
                                 {emulator.RAW + "ops/" + name: read(emulator.RAW + "ops/" + name)
                                  for name in emulator.handler_files(read(emulator.LISTING))}, models["iam"],
                                 {entry["message"] for (service, _, field, _), entry in held.items()
                                  if field == "emptyLists" and service == "iam"})
    for (service, operation, field, _), entry in list(held.items()):
        if field != "emptyLists" or service != "iam":
            continue
        answering = [refusal for refusal in refusals if refusal["message"] == entry["message"]
                     and refusal["member"] == entry["member"]]
        for refusal in answering:
            if (refusal["code"], refusal["status"]) != (entry["code"], entry["status"]):
                raise ValueError(f"{refusal['source']} answers {entry['message']!r} in {refusal['code']} "
                                 f"{refusal['status']}, which the suite records in {entry['code']} {entry['status']}")
            answer = {key: entry[key] for key in ("member", "code", "message", "status")}
            key = (service, refusal["operation"], field, json.dumps(answer, sort_keys=True))
            linked = held.setdefault(key, {**answer, "sources": []})["sources"]
            if refusal["source"] not in linked:
                linked.append(refusal["source"])
    services: dict[str, dict] = {}
    checks = []
    for (service, operation, field, _), entry in sorted(held.items(), key=lambda item: tuple(map(str, item[0]))):
        if service is None:
            checks.append({"field": field, **{key: value for key, value in entry.items() if value is not None}})
            continue
        by_field = services.setdefault(service, {"violations": {}, "sentences": {}, "answers": {}, "refusals": {},
                                                 "emptyLists": {}})
        by_field[field].setdefault(operation, []).append(
            {key: value for key, value in entry.items() if value is not None})
    for service in SERVICES:
        if not services.get(service, {}).get("violations"):
            raise ValueError(f"the suite records no {service} answer in the validation layer's form: it changed")
    return {
        "_source": {
            "suite": SUITE,
            "commit": suite_commit,
            "verified": VERIFIED_RE.pattern.replace("\\", ""),
            "emulator": emulator.EMULATOR + "/tree/main/" + emulator.CRATE,
            "emulatorCommit": read(emulator.HEAD),
            "license": "CC0-1.0 (the suite and the emulator)",
            "botocore": provenance,
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "By service and operation, each answer in ValidationError a recording or a check of AWS's "
                    "evaluation suite gives. `violations`: each member a message in the validation layer's form "
                    "names, its path, whether the value is written beside it (`quoted`), the value the request "
                    "sent where the recording pins it, and the constraint it broke, read into its fields. "
                    "`sentences`: each answer \"The specified value for <member> is invalid. ...\", the member, "
                    "the sentence with its name written {member}, and the value. `answers`: any other message, each "
                    "value the request sent written {Member}, each by the operation a recording's step answered it "
                    "on. `refusals`: each answer a recording's step gives in another code, the code, the message "
                    "written the same way, and the status. `emptyLists`: each answer in another code to a request "
                    "sending a list empty, the member, the code, the message and the status, on the operation a "
                    "recording answered it on and on each operation an emulator handler answers the same message on "
                    "for the same member through the same function. `checks`: each answer a check asserts, the "
                    "field it would go to, and the operations the manifest says it calls whose request has the "
                    "member it names. `status` is the recording's, and `sources` the recordings, checks and "
                    "handlers giving it.",
        },
        "services": {service: {field: dict(sorted(by_operation.items()))
                               for field, by_operation in by_field.items()}
                     for service, by_field in sorted(services.items())},
        "checks": checks,
    }


def sources(fetch: Callable[[str], str], fetch_archive: Callable[[str], bytes]) -> dict:
    return {SUITE_ARCHIVE: read_suite(fetch_archive(SUITE_ARCHIVE)), **emulator.emulator_files(fetch)}


def main(argv: list[str] | None = None, fetch=fetch_url, fetch_archive=forms.fetch_archive) -> int:
    models, provenance = service_models()
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, lambda read: sources(read, fetch_archive), FIELDS,
                                fetch, lambda read: build(read, models, provenance),
                                "AWS's evaluation suite and AWS's emulator",
                                "aws-data-sync-botocore", lambda built: ", ".join(
                                    f"{service}: {sum(len(entries) for entries in by_field['violations'].values())}"
                                    f" violations, {sum(len(entries) for entries in by_field['sentences'].values())}"
                                    f" sentences, {sum(len(entries) for entries in by_field['answers'].values())}"
                                    f" other answers, {sum(len(entries) for entries in by_field['refusals'].values())}"
                                    f" refusals, {len(by_field['emptyLists'])} operations answering a list sent"
                                    f" empty" for service, by_field in built["services"].items()))


if __name__ == "__main__":
    sys.exit(main())
