#!/usr/bin/env python3
"""Vendor what STS answers the managed session policies a request names, as AWS's evaluation suite records it, into
src/main/resources/aws/sts-policy-arn-answers.json.

The operations taking managed session policies each take them in a member botocore documents as naming "up to 10
managed policy ARNs" (`policyArnLimits` of src/main/resources/aws/sts-request-shapes.json, generated from botocore).
AWS's evaluation suite, whose recordings and checks were each verified against real AWS, holds what STS answered such
a member: its wire recordings each request's ARNs and the answer, its behavioral checks the refusals they assert of a
call naming them:

    PolicyArns.member.1.arn=arn:aws:iam::aws:pol    400 ValidationError
        At least one ARN in the request is not an IAM Managed Policy ARN.

    https://github.com/aws/aws-emulator-evaluation-suite (CC0-1.0)

This script reads every recording and check of the suite naming the member, never running one, and places each answer
of an operation by what its request named:

- an ARN breaking the member's constraints, as the model writes them, is answered by those, and left out;
- more ARNs than the member's documented number: `overLimit`;
- an ARN of no resource of the type every ARN STS took is of, by that type's Service Reference ARN format
  (src/main/resources/aws/iam-request-resources.json): `notOfType`. The type is the one each accepted ARN's format
  matches, or the one the row of the operation a recording made it with makes;
- an ARN of the type whose path or name is longer than the members the type's ARN is made of allow (the rows that make
  the type's ARN of a name after its path, src/main/resources/aws/iam-request-shapes.json giving their bounds):
  `unparsed`. The suite gives why, of the same ARN IAM refuses: "a 2048-character ARN passes the length check and is
  refused instead as an ARN that cannot be parsed, since no policy path and name are that long"
  (wire/iam/get-policy-arn-length-edge.json);
- any other refused ARN of the type: `noSuch`, the policy it names not existing.

An operation has one answer for each class it has one for: two answers placing in one class are refused, as is a
check's refusal placing in none. A message naming the refused ARN has it written {arn}. A pattern is compiled as the
model writes it, as the suite's recordings show STS reading it: a name ending in U+0084 "passes the character check"
(wire/sts/assume-role-policy-arns-arn-character-pattern.json) where the model's five-digit escape, read as the code
point it spells, would leave U+0084 out. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_sts_policy_arn_answers.py           # rewrite the vendored file from the suite
    python3 tools/aws/fetch_sts_policy_arn_answers.py --verify  # online: the file still says what the suite does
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

from botocore import xform_name

import fetch_access_denied_forms as forms
import vendored_sources
from regen_iam_request_resources import KNOWN_VARIABLES, VARIABLE_RE, format_pattern

SUITE = "https://github.com/aws/aws-emulator-evaluation-suite"
ARCHIVE = forms.ARCHIVE
READ = ("behavioral/", "wire/")
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "src/main/resources/aws/sts-policy-arn-answers.json"
STS_SHAPES = REPO_ROOT / "src/main/resources/aws/sts-request-shapes.json"
IAM_SHAPES = REPO_ROOT / "src/main/resources/aws/iam-request-shapes.json"
RESOURCES = REPO_ROOT / "src/main/resources/aws/iam-request-resources.json"
FIELDS = ("type", "bounds", "refusals", "answers", "asserted")
# The service the suite's recordings name STS's steps by, and the boto3 client its checks call it with.
SERVICE = "sts"
OVER_LIMIT, NOT_OF_TYPE, UNPARSED, NO_SUCH = "overLimit", "notOfType", "unparsed", "noSuch"
# Read apart from the classes above: an answer to an ARN breaking the member's constraints, and an accepted one.
CONSTRAINT, ACCEPTED = "constraint", "accepted"
# A value a recording binds, written where it is used: {{account}}, {{policy_name}}.
BINDING_RE = re.compile(r"\{\{(?P<name>[a-z0-9_]+)\}\}")
# The shape IAM's model gives an account ID, whose pattern says how many digits one has (`\d{12}`): a recording leaves
# the account it ran in as {{account}}.
ACCOUNT_ID_SHAPE = "accountIdType"
ACCOUNT_ID_RE = re.compile(r"\\d\{(?P<digits>\d+)}")
ERROR_CODE_RE = re.compile(r"[A-Z][A-Za-z0-9]*")
# Where a message names the ARN refused, written in the vendored file.
ARN_PLACEHOLDER = "{arn}"


def fetch_archive(url: str) -> bytes:
    return forms.fetch_archive(url)


def read_suite(archive: bytes, member: str) -> tuple[str, dict[str, str]]:
    """The commit the archive holds, and the text of each of its checks and recordings naming `member`, by path."""
    read: dict[str, str] = {}
    with tarfile.open(fileobj=io.BytesIO(archive), mode="r|gz") as tar:
        for entry in tar:
            path = entry.name.split("/", 1)[1] if "/" in entry.name else ""
            if not entry.isfile() or not path.startswith(READ) or not path.endswith((".py", ".json")):
                continue
            text = tar.extractfile(entry).read().decode("utf-8", "replace")
            if member in text:
                read[path] = text
        commit = tar.pax_headers.get("comment")
    if not commit or not re.fullmatch(r"[0-9a-f]{40}", commit):
        raise ValueError("the suite's archive names no commit")
    return commit, read


def limits(shapes: dict) -> dict[str, dict]:
    """Each operation taking managed session policies, with the member taking them and how many it may name."""
    found = shapes.get("policyArnLimits") or {}
    if not found:
        raise ValueError(f"{STS_SHAPES.name} gives no policyArnLimits: run tools/aws/regen_sts_shapes.py")
    members = {limit["member"] for limit in found.values()}
    if len(members) != 1:
        raise ValueError(f"the operations take managed session policies in several members: {sorted(members)}")
    return found


def entry_field(shapes: dict, operation: str, member: str) -> tuple[str, dict]:
    """The one field each entry of `operation`'s list `member` holds, and its shape: `arn` and `arnType`."""
    listed = shapes["shapes"][shapes["shapes"][shapes["operations"][operation]]["members"][member]]
    entry = shapes["shapes"][listed["member"]]
    fields = entry.get("members", {})
    if listed.get("type") != "list" or len(fields) != 1:
        raise ValueError(f"{operation}'s {member} is no list of entries holding one field")
    name, shape = next(iter(fields.items()))
    return name, shapes["shapes"][shape]


def breaks(shape: dict, value: str) -> bool:
    """Whether `value` breaks the shape's length or its pattern, the pattern compiled as the model writes it."""
    if not shape.get("min", 0) <= len(value) <= shape.get("max", len(value)):
        return True
    return "pattern" in shape and re.fullmatch(shape["pattern"], value) is None


def own_variable(arn_format: str) -> str:
    """The format's one variable of its own, past its partition, Region and account."""
    own = [name for name in VARIABLE_RE.findall(arn_format) if name not in KNOWN_VARIABLES]
    if len(own) != 1:
        raise ValueError(f"{arn_format} has {len(own)} variables of its own, not one")
    return own[0]


def variable_value(arn_format: str, arn: str) -> str | None:
    """What `arn` gives the format's one variable of its own, none where it is no ARN of the format."""
    matched = format_pattern(arn_format, own_variable(arn_format)).fullmatch(arn)
    return matched.group("value") if matched else None


def account_digits(iam_shapes: dict) -> int:
    """How many digits an account ID has, as IAM's model writes the pattern of its shape."""
    matched = ACCOUNT_ID_RE.fullmatch(iam_shapes["shapes"].get(ACCOUNT_ID_SHAPE, {}).get("pattern", ""))
    if matched is None:
        raise ValueError(f"{IAM_SHAPES.name} gives {ACCOUNT_ID_SHAPE} no pattern of a number of digits")
    return int(matched.group("digits"))


class Pinned:
    """A recording's bindings: what each input binding pins, written in where used, and a sample of each other one's
    length to measure a value with: an account ID's `digits`, a generated name's prefix and suffix."""

    def __init__(self, fixture: dict, digits: int):
        self.bindings = {binding["name"]: binding for binding in fixture.get("bindings", [])}
        self.digits = digits

    def written(self, text: str) -> str:
        for _ in range(len(self.bindings) + 1):
            done = BINDING_RE.sub(lambda used: self._pinned(used.group("name"), used.group(0)), text)
            if done == text:
                return text
            text = done
        raise ValueError(f"a recording pins a value by itself: {text[:80]}")

    def _pinned(self, name: str, written: str) -> str:
        binding = self.bindings.get(name, {})
        return binding["pinned"] if "pinned" in binding else written

    def sample(self, text: str) -> str:
        """`text` with each binding it still names in its length: the account in its digits, a generated name as its
        prefix and suffix; one of no known length as written."""
        def one(used: re.Match) -> str:
            name = used.group("name")
            binding = self.bindings.get(name, {})
            if binding.get("kind") == "env" and name == "account":
                return "0" * self.digits
            if binding.get("kind") == "generated" and "prefix" in binding:
                return binding["prefix"] + "0" * int(binding.get("suffix_length", 0))
            return used.group(0)
        return BINDING_RE.sub(one, text)

    def minted_by(self, text: str) -> int | None:
        """The step a value that is one minted binding was minted by, none for any other value."""
        bound = BINDING_RE.fullmatch(text)
        binding = self.bindings.get(bound.group("name"), {}) if bound else {}
        return binding.get("origin", {}).get("step") if binding.get("kind") == "minted" else None


def entries(body: dict, member: str, field: str) -> list[str]:
    """The values a Query request body gives each entry's field of the list `member`, in entry order."""
    numbered = re.compile(rf"{re.escape(member)}\.member\.(?P<index>\d+)\.{re.escape(field)}")
    found = [(int(matched.group("index")), value) for key, value in body.items()
             if (matched := numbered.fullmatch(key)) is not None]
    return [value for _, value in sorted(found)]


def recording(path: str, text: str, operations: dict[str, dict], field: str, digits: int) -> list[dict]:
    """Each step of the recording calling one of `operations` with managed session policies: the test, phase and step,
    the operation, the ARNs as the recording writes them with what it pins written in, the operation a minted one was
    made by, the status and, for a refusal, the code and the message."""
    fixture = json.loads(text)
    pinned = Pinned(fixture, digits)
    steps = {step.get("index"): step for step in fixture.get("steps", [])}
    found = []
    for step in fixture.get("steps", []):
        operation = step.get("operation")
        body = step.get("input", {}).get("body")
        if step.get("service") != SERVICE or operation not in operations or not isinstance(body, dict):
            continue
        written = entries(body, operations[operation]["member"], field)
        if not written:
            continue
        answer = {"recording": path, "test": fixture.get("id"), "phase": step.get("phase"), "step": step.get("index"),
                  "operation": operation, "arns": [pinned.written(arn) for arn in written],
                  "status": int(step.get("output", {}).get("status"))}
        made = [steps.get(pinned.minted_by(arn)) for arn in written if pinned.minted_by(arn) is not None]
        if made:
            answer["madeBy"] = sorted({f"{each['service']}:{each['operation']}" for each in made if each})
        error = refusal_of(step.get("output", {}).get("body"))
        if error is not None:
            answer.update({"code": error["Code"], "message": pinned.written(error["Message"])})
        answer["samples"] = [pinned.sample(arn) for arn in answer["arns"]]
        found.append(answer)
    return found


def refusal_of(body) -> dict | None:
    """The error a Query answer's body holds."""
    if isinstance(body, str):
        try:
            body = json.loads(body)
        except ValueError:
            return None
    return body.get("ErrorResponse", {}).get("Error") if isinstance(body, dict) else None


class Calls(forms.Check):
    """A check as `forms.Check` reads it, which also keeps the calls of a client's method an answer comes from."""

    def __init__(self, source: str, methods: dict[str, set[str]]):
        super().__init__(source, methods)
        self.reached: list[ast.Call] | None = None

    def _client_calls(self, call: ast.Call) -> set[forms.Called]:
        called = super()._client_calls(call)
        if self.reached is not None and called:
            self.reached.append(call)
        return called

    def answering(self, comparison: forms.Comparison) -> list[ast.Call]:
        """The calls of a client's method whose answer the comparison compares a string with."""
        self.reached = []
        try:
            self.answered(comparison)
            return list(self.reached)
        finally:
            self.reached = None

    def numbers(self) -> dict[str, str]:
        """Each whole number the check defines at its top, as text: `_MAX_ARNS = 10`."""
        return {target.id: str(node.value.value) for node in self.tree.body if isinstance(node, ast.Assign)
                and isinstance(node.value, ast.Constant) and type(node.value.value) is int
                for target in node.targets if isinstance(target, ast.Name)}

    def values(self, name: ast.Name) -> list[ast.AST]:
        """What the last assignment to `name` before its use gives it in its function, or where the function assigns
        it nothing, what the module's top assigns it last."""
        found = self._assigned(name)
        if found or self._scope(name) is self.tree:
            return found
        top = [node.value for node in self.tree.body if isinstance(node, (ast.Assign, ast.AnnAssign))
               and node.value is not None and any(isinstance(target, ast.Name) and target.id == name.id for target in
                                                  (node.targets if isinstance(node, ast.Assign) else [node.target]))]
        return top[-1:]

    def number(self, node: ast.AST | None) -> int | None:
        """The whole number `node` is: a literal, a name the check binds one to, a sum or difference of them."""
        if isinstance(node, ast.Constant) and type(node.value) is int:
            return node.value
        if isinstance(node, ast.Name):
            values = self.values(node)
            return self.number(values[0]) if len(values) == 1 else None
        if isinstance(node, ast.BinOp) and isinstance(node.op, (ast.Add, ast.Sub)):
            left, right = self.number(node.left), self.number(node.right)
            if left is None or right is None:
                return None
            return left + right if isinstance(node.op, ast.Add) else left - right
        return None

    def size(self, node: ast.AST) -> int | None:
        """How many entries the list `node` holds, where the check writes that: a literal, a comprehension over one, a
        slice of one, a `range`, a name bound to one, or a list the check appends to a known number of times."""
        if isinstance(node, (ast.List, ast.Tuple)) and not any(isinstance(e, ast.Starred) for e in node.elts):
            return len(node.elts) if node.elts or not isinstance(node, ast.List) else 0
        if isinstance(node, ast.ListComp) and len(node.generators) == 1 and not node.generators[0].ifs:
            return self.size(node.generators[0].iter)
        if isinstance(node, ast.Subscript) and isinstance(node.slice, ast.Slice) and node.slice.step is None:
            whole = self.size(node.value)
            lower = 0 if node.slice.lower is None else self.number(node.slice.lower)
            upper = whole if node.slice.upper is None else self.number(node.slice.upper)
            if whole is None or lower is None or upper is None:
                return None
            return max(0, min(upper, whole) - lower)
        if (isinstance(node, ast.Call) and isinstance(node.func, ast.Name) and node.func.id == "range"
                and not node.keywords and 1 <= len(node.args) <= 2):
            bounds = [self.number(argument) for argument in node.args]
            if None in bounds:
                return None
            return max(0, bounds[0] if len(bounds) == 1 else bounds[1] - bounds[0])
        if isinstance(node, ast.Name):
            values = self.values(node)
            if len(values) != 1:
                return None
            if isinstance(values[0], ast.List) and not values[0].elts:
                return self.appended(node)
            return self.size(values[0])
        return None

    def appended(self, name: ast.Name) -> int | None:
        """How many entries the check appends to the list `name` before its use: one for each `append` call, once for
        each turn of each `for` loop it is in, none where one is under a condition or a loop of unknown length."""
        total = 0
        for node in ast.walk(self._scope(name)):
            if not (isinstance(node, ast.Call) and isinstance(node.func, ast.Attribute) and node.func.attr == "append"
                    and isinstance(node.func.value, ast.Name) and node.func.value.id == name.id
                    and (node.lineno, node.col_offset) < (name.lineno, name.col_offset)):
                continue
            times, current = 1, node
            while id(current) in self.parents and current is not self._scope(name):
                parent = self.parents[id(current)]
                if isinstance(parent, ast.For) and current in parent.body:
                    turns = self.size(parent.iter)
                    if turns is None:
                        return None
                    times *= turns
                elif isinstance(parent, (ast.If, ast.While, ast.Try, ast.IfExp, ast.comprehension)):
                    return None
                current = parent
            total += times
        return total


def check(path: str, source: str, operations: dict[str, dict]) -> list[dict]:
    """Each refusal the check asserts of a call naming managed session policies: the operation, how many ARNs the call
    names where the check says, the code and the message, each value the check formats in written as it defines it."""
    by_method = {xform_name(operation): operation for operation in operations}
    reading = Calls(source, {SERVICE: set(by_method)})
    numbers = reading.numbers()
    compared: dict[int, tuple[ast.Call, set[str]]] = {}
    for node in ast.walk(reading.tree):
        if isinstance(node, ast.Constant) and not isinstance(node.value, str):
            continue
        if (not isinstance(node, (ast.Constant, ast.JoinedStr)) or id(node) in reading.docstrings
                or isinstance(reading.parents.get(id(node)), ast.JoinedStr)):
            continue
        written = forms.text(node, numbers)
        if written is None or forms.VALUE in written:
            continue
        for comparison in reading.comparisons(node):
            for call in reading.answering(comparison):
                member = operations[by_method[call.func.attr]]["member"]
                if any(keyword.arg == member for keyword in call.keywords):
                    compared.setdefault(id(call), (call, set()))[1].add(written)
    found = []
    for call, strings in compared.values():
        operation = by_method[call.func.attr]
        codes = sorted(each for each in strings if ERROR_CODE_RE.fullmatch(each))
        messages = sorted(each for each in strings if not ERROR_CODE_RE.fullmatch(each))
        if len(codes) != 1 or len(messages) != 1:
            continue
        named = next(keyword.value for keyword in call.keywords if keyword.arg == operations[operation]["member"])
        found.append({"check": path, "operation": operation, "count": reading.size(named), "code": codes[0],
                      "message": messages[0]})
    return found


def policy_type(answers: list[dict], formats: dict[str, dict[str, str]], rows: dict[str, dict]) -> dict:
    """The type every ARN STS accepted is of: the one each such ARN's format matches, or the one the row of the
    operation a recording made it with makes; refused where the ARNs it accepted give no one type."""
    candidates: set[tuple[str, str]] | None = None
    for answer in answers:
        if answer["status"] != 200:
            continue
        for sample, written in zip(answer["samples"], answer["arns"]):
            if BINDING_RE.fullmatch(written):
                made = {(action.split(":", 1)[0], row["type"]) for action in answer.get("madeBy", [])
                        for row in rows.get(action, {}).get("resources", [])}
            elif BINDING_RE.search(sample) is None:
                made = {(namespace, kind) for namespace, types in formats.items() for kind, arn_format in types.items()
                        if format_pattern(arn_format).fullmatch(sample)}
            else:
                continue
            candidates = made if candidates is None else candidates & made
    if not candidates or len(candidates) != 1:
        raise ValueError(f"the ARNs STS accepted are of {sorted(candidates or [])}, not one type")
    namespace, kind = candidates.pop()
    return {"namespace": namespace, "type": kind, "format": formats[namespace][kind],
            "variable": own_variable(formats[namespace][kind])}


def bounds(kind: dict, rows: dict[str, dict], iam_shapes: dict) -> dict:
    """How long the path and the name the type's ARN holds may be: the bounds of the members each row making it of a
    name after its path fills it from, which every such row must agree on."""
    found = []
    for action, row in sorted(rows.items()):
        if action.split(":", 1)[0] != kind["namespace"]:
            continue
        for resource in row.get("resources", []):
            if resource.get("type") != kind["type"] or "path" not in resource or len(resource.get("fill", {})) != 1:
                continue
            members = iam_shapes["shapes"][iam_shapes["operations"][action.split(":", 1)[1]]]["members"]
            name = next(iter(resource["fill"].values()))
            found.append({"operation": action, "name": name, "path": resource["path"],
                          "nameMax": iam_shapes["shapes"][members[name]]["max"],
                          "pathMax": iam_shapes["shapes"][members[resource["path"]]]["max"]})
    if not found or len({(each["nameMax"], each["pathMax"]) for each in found}) != 1:
        raise ValueError(f"the rows making a {kind['type']} ARN of a name after its path give bounds {found}")
    return {"name": found[0]["nameMax"], "path": found[0]["pathMax"], "members": found}


def split(value: str) -> tuple[str, str]:
    """The path and the name a variable holding a name after its path gives (`team/name` as `/team/` and `name`), as the
    reader renders one (`RequestResources.underPath`)."""
    at = value.rfind("/")
    return ("/" if at < 0 else "/" + value[:at + 1]), value[at + 1:]


def place(answer: dict, limit: int, shape: dict, kind: dict, limit_of: dict) -> str:
    """The class of a recorded answer, by what its request named."""
    if answer["status"] == 200:
        return ACCEPTED
    if len(answer["samples"]) > limit:
        return OVER_LIMIT
    if any(breaks(shape, sample) for sample in answer["samples"]):
        return CONSTRAINT
    if len(answer["samples"]) != 1:
        raise ValueError(f"{answer['recording']} step {answer['step']} is refused for one of several ARNs, which "
                         f"tells no class")
    sample = answer["samples"][0]
    if not format_pattern(kind["format"]).fullmatch(sample):
        return NOT_OF_TYPE
    path, name = split(variable_value(kind["format"], sample))
    if len(name) > limit_of["name"] or len(path) > limit_of["path"]:
        return UNPARSED
    return NO_SUCH


def templated(answer: dict) -> dict:
    """The answer as a class keeps it: the status, the code, and the message with the one ARN refused written {arn}."""
    message = answer["message"]
    if ARN_PLACEHOLDER in message:
        raise ValueError(f"a recorded message holds {ARN_PLACEHOLDER} itself: {message}")
    if len(answer["arns"]) == 1:
        message = message.replace(answer["arns"][0], ARN_PLACEHOLDER)
    return {"status": answer["status"], "code": answer["code"], "message": message}


def status_of(code: str, operation: str, answers: list[dict]) -> int:
    """The status STS answers `code` with on `operation`: the one each recorded answer of the operation with that code
    gives, or where its recordings give none, the one each recorded answer with that code gives."""
    for scope in ([answer for answer in answers if answer["operation"] == operation], answers):
        statuses = {answer["status"] for answer in scope if answer.get("code") == code}
        if len(statuses) > 1:
            raise ValueError(f"the suite records {code} with the statuses {sorted(statuses)}")
        if statuses:
            return statuses.pop()
    raise ValueError(f"no recording gives the status STS answers {code} with")


def refusals(answers: list[dict], asserted: list[dict], operations: dict[str, dict]) -> dict[str, dict]:
    """By operation and class, the one answer the suite gives it; refused where two differ, or a check asserts one no
    class takes. A refusal only a check asserts has the status the recordings give its code."""
    found: dict[str, dict] = {}
    for answer in answers:
        if answer["class"] in (ACCEPTED, CONSTRAINT):
            continue
        given = templated(answer)
        held = found.setdefault(answer["operation"], {}).setdefault(answer["class"], given)
        if held != given:
            raise ValueError(f"{answer['operation']} answers {answer['class']} both {held} and {given}")
    for refusal in asserted:
        given = {"status": status_of(refusal["code"], refusal["operation"], answers), "code": refusal["code"],
                 "message": refusal["message"]}
        limit = operations[refusal["operation"]]["limit"]
        held = found.get(refusal["operation"], {})
        if refusal["count"] is not None and refusal["count"] > limit:
            over = held.get(OVER_LIMIT)
            if over is not None and over != given:
                raise ValueError(f"{refusal['check']} asserts {given} past the limit, where {over} is recorded")
            found.setdefault(refusal["operation"], {}).setdefault(OVER_LIMIT, given)
        elif given not in held.values():
            raise ValueError(f"{refusal['check']} asserts {given} of {refusal['operation']}, which no class takes")
    return {operation: dict(sorted(classes.items())) for operation, classes in sorted(found.items())}


def build(read: Callable[[str], object]) -> dict:
    sts_shapes = json.loads(STS_SHAPES.read_text(encoding="utf-8"))
    iam_shapes = json.loads(IAM_SHAPES.read_text(encoding="utf-8"))
    resources = json.loads(RESOURCES.read_text(encoding="utf-8"))
    operations = limits(sts_shapes)
    member = next(iter(operations.values()))["member"]
    fields = {operation: entry_field(sts_shapes, operation, member) for operation in operations}
    if len({field for field, _ in fields.values()}) != 1:
        raise ValueError(f"the entries of {member} hold different fields: {fields}")
    field = next(iter(fields.values()))[0]
    commit, texts = read(ARCHIVE)
    digits = account_digits(iam_shapes)
    answers = [answer for path, text in sorted(texts.items()) if path.startswith("wire/") and path.endswith(".json")
               for answer in recording(path, text, operations, field, digits)]
    asserted = [refusal for path, text in sorted(texts.items())
                if path.startswith("behavioral/") and path.endswith(".py")
                for refusal in check(path, text, operations)]
    if not answers:
        raise ValueError(f"no recording of the suite names {member}: the suite changed")
    kind = policy_type(answers, resources["arnFormats"], resources["operations"])
    limit_of = bounds(kind, resources["operations"], iam_shapes)
    for answer in answers:
        answer["class"] = place(answer, operations[answer["operation"]]["limit"], fields[answer["operation"]][1], kind,
                                limit_of)
    placed = refusals(answers, asserted, operations)
    return {
        "_source": {
            "suite": SUITE,
            "commit": commit,
            "license": "CC0-1.0 (the suite)",
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "reads": [str(path.relative_to(REPO_ROOT)) for path in (STS_SHAPES, IAM_SHAPES, RESOURCES)],
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": f"`type`: the resource type every ARN STS accepted in {member} is of, and its ARN format. "
                    f"`bounds`: how long a path and a name that type's ARN holds may be, and the rows and members "
                    f"they are read from. `refusals`: by operation, what STS answers each class of refused request: "
                    f"`{OVER_LIMIT}` more ARNs than the operation's documented number, `{NOT_OF_TYPE}` an ARN of "
                    f"another type, `{UNPARSED}` one whose path or name is past its bound, `{NO_SUCH}` one naming "
                    f"no policy; the refused ARN written {ARN_PLACEHOLDER}, a refusal only a check asserts given the "
                    f"status the recordings give its code. `answers`: each step of the suite's recordings naming "
                    f"{member}, with its class and `samples`, its ARNs as they were placed: the account as twelve "
                    f"digits and a name the recording generates as its prefix and its suffix's length. `asserted`: each refusal a check asserts of a call naming {member}.",
        },
        "type": kind,
        "bounds": limit_of,
        "refusals": placed,
        "answers": answers,
        "asserted": asserted,
    }


def sources(fetch_archive: Callable[[str], bytes] = fetch_archive) -> dict:
    member = next(iter(limits(json.loads(STS_SHAPES.read_text(encoding="utf-8"))).values()))["member"]
    return {ARCHIVE: read_suite(fetch_archive(ARCHIVE), member)}


def main(argv: list[str] | None = None, fetch=vendored_sources.fetch_url, fetch_archive=fetch_archive) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, lambda read: sources(fetch_archive), FIELDS, fetch,
                                build, "AWS's evaluation suite", None,
                                lambda built: f"{len(built['refusals'])} operations, {len(built['answers'])} answers")


if __name__ == "__main__":
    sys.exit(main())
