#!/usr/bin/env python3
"""Vendor what each AWS API answers a request passing it a role, or a Lambda network connector, of another account
into src/main/resources/aws/cross-account-pass-role.json, which CrossAccountPassRoles reads.

The IAM user guide gives the rule: "You can only use the PassRole permission to pass an IAM role to a service that
shares the same AWS account." Botocore and the Service Reference give no answer to a role that breaks it. AWS's
evaluation suite, whose checks were each verified against real AWS, records the answer a service gives, in a check
comparing the answer of a call with it:

    pass_role_calls = {
        "CreateCluster": lambda: c.create_cluster(
            name="sim2real behav bad name!",
            roleArn=foreign,
            resourcesVpcConfig={"subnetIds": subnets},
        ),
    ...
    for op, fn in pass_role_calls.items():
        code, msg = _expect_error(fn)
        assert code == "AccessDeniedException", f"{op} -> {code}: {msg}"
        assert msg == "Cross-account pass role is not allowed.", f"{op} -> unexpected message: {msg!r}"

    https://github.com/aws/aws-emulator-evaluation-suite/tree/main/behavioral (CC0-1.0)

and in a wire recording ("A wire fidelity test, <name>.json, is a recorded exchange with AWS: the requests a scenario
sent, in setup, task and teardown steps, and AWS's answer to each", its README):

    "input": {"method": "POST", "path": "/clusters", ..., "body": {"name": ..., "roleArn": "not-an-arn", ...}},
    "output": {"status": 403, "body": {"message": "Cross-account pass role is not allowed."},
               "headers": {..., "x-amzn-errortype": "AccessDeniedException"}}

    https://github.com/aws/aws-emulator-evaluation-suite/tree/main/wire (CC0-1.0)

This script reads every check and recording of the suite, never running one. A refusal is an answer a check compares
with a message, or a recording records, that says in words the action the table of passed roles
(src/main/resources/aws/iam-passed-roles.json) checks a passed role with: "pass role" for `iam:PassRole`. The words
after the first may be joined by hyphens and led by the action's namespace, as Lambda's "Cross-account pass
lambda-network-connector is not allowed." says `lambda:PassNetworkConnector`. A check's
message is read as `fetch_access_denied_forms` reads one, and also where the check holds it in a dict it compares an
entry of, and its answer through a for loop over a dict of calls and a function of the check passed by name. A refusal
is recorded for the operation the answer is of, as the table of passed roles keys it, where the call gives a value at
a member that table reads a role from, with:

- its code: the one a check compares the same answer with among the errors of the service's botocore model, or, where
  the model has none of them, the one it compares it with written as a code is, a word with a capital first; or the
  one a recording records (its `x-amzn-errortype`, its `__type`, or the error type its match rule holds the header to);
- its HTTP status: the one a recording records, or else the one botocore's model gives the error, or none;
- its message;
- the values it refuses: `anotherAccount`, an ARN whose account the check writes as digits or leaves out, which is not
  the account a check runs in (it reads that at run time), and `notAnArn`, a value that is no ARN. A value the check
  formats in whole, or names by a placeholder bound when it is replayed, is not read.

An operation's refusals must agree on code, status and message. A refusal of a call no role is read from, as a
CloudFormation stack whose template names the role, is recorded under `unread` with its check, API, method and message.

A Lambda network connector is passed as a role is, the caller needing `lambda:PassNetworkConnector` on it, and Lambda
refuses one of another account with an answer of its own. The suite is read the same way for the table of passed
network connectors (src/main/resources/aws/iam-passed-network-connectors.json): a refusal saying that table's action
in words, of an operation it lists, where the call gives a value at a member it reads a connector from, is recorded
under `networkConnectors`.

`MEASURED` gives an operation's refusal the suite does not record as a probe run against AWS and published with its
results in a Floci pull request: the pull request's body must hold each sentence the entry quotes, the answer's
sentence its code, status and message, and the order's what AWS checks before it, which the service then refuses the
value after (`order`). Its entries are by the field they go in, `operations` for a role and `networkConnectors` for a
connector. An entry is refused for an operation its table lists no member of, a message that does not say its table's
action in words, or an answer the suite records otherwise.

Run from anywhere in the repo:
    python3 tools/aws/fetch_cross_account_pass_role.py           # rewrite the vendored file from the suite
    python3 tools/aws/fetch_cross_account_pass_role.py --verify  # online: the file still says what the suite does
"""
from __future__ import annotations

import ast
import io
import json
import re
import tarfile
from datetime import datetime, timezone
from pathlib import Path
from typing import Callable, NamedTuple

from botocore import xform_name

import fetch_access_denied_forms as forms
import vendored_sources
from fetch_eks_conditions import fetch_url
from regen_partitions import latest_version, load_model, resolve_botocore_data, service_model

SUITE = "https://github.com/aws/aws-emulator-evaluation-suite"
ARCHIVE = forms.ARCHIVE
READ = ("behavioral/", "wire/")
REPO_ROOT = Path(__file__).resolve().parents[2]
PASSED_ROLES_PATH = "src/main/resources/aws/iam-passed-roles.json"
PASSED_ROLES = REPO_ROOT / PASSED_ROLES_PATH
PASSED_NETWORK_CONNECTORS_PATH = "src/main/resources/aws/iam-passed-network-connectors.json"
PASSED_NETWORK_CONNECTORS = REPO_ROOT / PASSED_NETWORK_CONNECTORS_PATH
OUTPUT = REPO_ROOT / "src/main/resources/aws/cross-account-pass-role.json"
# What the suite and the measurements say, the fields a refresh compares; the commit and the date are no change.
FIELDS = ("operations", "networkConnectors", "unread")
VALUE = forms.VALUE
ANOTHER_ACCOUNT = "anotherAccount"
NOT_AN_ARN = "notAnArn"
# An error code as a check writes one it compares an answer with, where the service's botocore model has none of them.
ERROR_CODE_RE = re.compile(r"[A-Z][A-Za-z0-9]*")
# A recording's placeholder for a value bound when it is replayed.
PLACEHOLDER_RE = re.compile(r"\{\{[^}]*}}")
# The error type a recording's match rule holds a header to, where it does not record it:
# `^AccessDeniedException(:.*)?$`.
TYPE_RULE_RE = re.compile(r"shape:regex:\^(?P<code>[A-Za-z][A-Za-z0-9]*)\(:\.\*\)\?\$")
# A step of a member path of the table of passed roles: a member, a list's items (`[]`), or a map's value of a key
# (`{Key}`) or of any (`{}`).
STEP_RE = re.compile(r"\.?(?:(?P<member>[^.\[{]+)|(?P<items>\[])|\{(?P<key>[^}]*)})")
# Where a Floci pull request's body is read from, by its number.
PULL = "https://api.github.com/repos/floci-io/floci/issues/{}"
PULL_PAGE = "https://github.com/floci-io/floci/pull/{}"


class Passing(NamedTuple):
    """A table of what requests pass to a service: the field of this file its refusals go in, the table's path in the
    repository and its file, where in it the action passing a value is, and the key of an operation's entry listing
    the members naming the values passed."""
    field: str
    path: str
    file: Path
    action: tuple[str, ...]
    members: str


def passing() -> tuple[Passing, ...]:
    """The tables of what requests pass: roles, and Lambda network connectors."""
    return (Passing("operations", PASSED_ROLES_PATH, PASSED_ROLES, ("passing", "action"), "roles"),
            Passing("networkConnectors", PASSED_NETWORK_CONNECTORS_PATH, PASSED_NETWORK_CONNECTORS, ("action",),
                    "connectors"))


class Measured(NamedTuple):
    """A refusal measured on AWS: the pull request publishing it, its code, status and message, the values refused, and
    the sentences quoted from the pull request's body: where it was measured, the answer, and the order."""
    pull: int
    code: str
    status: int
    message: str
    refuses: tuple[str, ...]
    measured: str
    answer: str
    order: str


_REFUSED = "Cross-account pass role is not allowed."
_LAMBDA_WEB = dict(
    pull=6347, code="AccessDeniedException", status=403, message=_REFUSED, refuses=(ANOTHER_ACCOUNT,),
    measured="Recorded in us-east-1 with `CreateWebFunctionRevision`, `CreateWebFunction` and requests to an endpoint.",
    answer="A role in another account is 403 `AccessDeniedException` with the body "
           "`{\"Message\":\"Cross-account pass role is not allowed.\"}`.",
    order="Order: the shape checks, then the function name, then the cross-account check")
_SCHEDULER = dict(
    pull=12216, code="AccessDeniedException", status=403, message=_REFUSED, refuses=(ANOTHER_ACCOUNT,),
    measured="Measured on AWS in us-east-1.",
    answer="`CreateSchedule` and `UpdateSchedule` now refuse a `Target.RoleArn` of another account. The answer is HTTP "
           "403 `AccessDeniedException` \"Cross-account pass role is not allowed.\"",
    order="The checks of the request against the model come first.")
_CONNECTOR_REFUSED = "Cross-account pass lambda-network-connector is not allowed."
_LAMBDA_WEB_CONNECTOR = dict(
    pull=6647, code="AccessDeniedException", status=403, message=_CONNECTOR_REFUSED, refuses=(ANOTHER_ACCOUNT,),
    measured="Recorded in us-east-1.",
    answer="A connector in another account is 403 `AccessDeniedException` with "
           "`{\"Message\":\"Cross-account pass lambda-network-connector is not allowed.\"}`.",
    order="It comes after the cross-account role and the ARN checks, and before the reserved variables and the role "
          "trust.")
MEASURED: dict[str, dict[str, Measured]] = {"operations": {
    "bedrock:PutModelInvocationLoggingConfiguration": Measured(
        pull=11155, code="AccessDeniedException", status=403, message=_REFUSED, refuses=(ANOTHER_ACCOUNT,),
        measured="Every behavior below was measured on Bedrock (ap-northeast-1, December 2026).",
        answer="a `cloudWatchConfig.roleArn` whose account is empty or not the caller's (`arn:aws:iam:::role/x`, "
               "`arn:aws:iam::123456789012:role/x`) answers `403 AccessDeniedException` `Cross-account pass role is "
               "not allowed.`",
        order="Bedrock returns this before the model's constraint violations"),
    "lambda:CreateWebFunction": Measured(**_LAMBDA_WEB),
    "lambda:CreateWebFunctionRevision": Measured(**_LAMBDA_WEB),
    "scheduler:CreateSchedule": Measured(**_SCHEDULER),
    "scheduler:UpdateSchedule": Measured(**_SCHEDULER),
}, "networkConnectors": {
    "lambda:CreateWebFunction": Measured(**_LAMBDA_WEB_CONNECTOR),
    "lambda:CreateWebFunctionRevision": Measured(**_LAMBDA_WEB_CONNECTOR),
}}


def words(action: str) -> re.Pattern[str]:
    """What a refusal says the action `action` in: its name's words, `iam:PassRole` as "pass role", in any case. The
    words after the first may be joined by hyphens and led by the action's namespace: Lambda's "pass
    lambda-network-connector" says `lambda:PassNetworkConnector`."""
    namespace, name = action.split(":", 1)
    first, *rest = re.findall(r"[A-Z][a-z0-9]*", name)
    return re.compile(rf"\b{first}\s+(?:{re.escape(namespace)}-)?" + r"[\s-]+".join(rest) + r"\b", re.I)


def fetch_archive(url: str) -> bytes:
    return forms.fetch_archive(url)


def sources(archive: bytes, saying: re.Pattern[str]) -> tuple[str, dict[str, str]]:
    """The commit the archive holds, and the text of each check and recording of it saying `saying`, by path."""
    read: dict[str, str] = {}
    with tarfile.open(fileobj=io.BytesIO(archive), mode="r|gz") as tar:
        for member in tar:
            path = member.name.split("/", 1)[1] if "/" in member.name else ""
            if not member.isfile() or not path.startswith(READ) or not path.endswith((".py", ".json")):
                continue
            text = tar.extractfile(member).read().decode("utf-8", "replace")
            if saying.search(text):
                read[path] = text
        commit = tar.pax_headers.get("comment")
    if not commit or not re.fullmatch(r"[0-9a-f]{40}", commit):
        raise ValueError("the suite's archive names no commit")
    return commit, read


def models(tables: dict[str, dict], data: Path) -> dict[str, dict]:
    """Botocore's model of each client a table of what requests pass names a namespace's operations by, by client."""
    found = {}
    for clients in (clients for table in tables.values() for clients in table["namespaces"].values()):
        for client in clients:
            version = latest_version(data / client) if (data / client).is_dir() else None
            if version is not None:
                found[client] = load_model(service_model(version))
    return found


def errors(model: dict) -> dict[str, int | None]:
    """The code of each error of a botocore model, with the HTTP status it gives it, or None where it gives none."""
    return {shape.get("error", {}).get("code", name): shape.get("error", {}).get("httpStatusCode")
            for name, shape in model["shapes"].items() if shape.get("exception")}


def steps(member: str) -> list[tuple[str, str | None]]:
    """A member path of the table of passed roles as steps.

    Each step is ("member", name), ("items", None) or ("key", key or None).
    """
    found = []
    position = 0
    while position < len(member):
        step = STEP_RE.match(member, position)
        if step is None or step.end() == position:
            raise ValueError(f"a table of what requests pass gives the member {member!r}, which is no path")
        if step["member"] is not None:
            found.append(("member", step["member"]))
        elif step["items"] is not None:
            found.append(("items", None))
        else:
            found.append(("key", step["key"] or None))
        position = step.end()
    return found


def kind(text: str | None) -> str | None:
    """What a passed value is, by its text, each value formatted into it as VALUE: `anotherAccount`, `notAnArn`, or None
    where the text is not read: formatted in whole, or an ARN formatting its account in."""
    if text is None or text.startswith(VALUE) or PLACEHOLDER_RE.match(text):
        return None
    parts = text.split(":", 5)
    if parts[0] != "arn" or len(parts) < 6:
        return NOT_AN_ARN
    account = PLACEHOLDER_RE.sub(VALUE, parts[4])
    return None if VALUE in account else ANOTHER_ACCOUNT


class Reading(forms.Check):
    """A check as `forms.Check` reads it, which also reads a message held in a dict the check compares an entry of, an
    answer through a for loop over a container of calls and through a function of the check passed by name, and the
    values a call gives a member."""

    def __init__(self, source: str, methods: dict[str, set[str]] | None = None):
        super().__init__(source, methods)
        self.reached: list[tuple[ast.Call, forms.Called]] | None = None

    def _client_calls(self, call: ast.Call) -> set[forms.Called]:
        called = super()._client_calls(call)
        if self.reached is not None:
            self.reached.extend((call, each) for each in called)
        return called

    def comparisons(self, node: ast.AST, seen: set[int] | None = None,
                    through: tuple[ast.Call, ...] = ()) -> list[forms.Comparison]:
        seen = set() if seen is None else seen
        found = super().comparisons(node, seen, through)
        parent = self.parents.get(id(node))
        if found or not isinstance(parent, ast.Dict) or node not in parent.values:
            return found
        holder = self.parents.get(id(parent))
        if not isinstance(holder, (ast.Assign, ast.AnnAssign)) or holder.value is not parent:
            return found
        targets = holder.targets if isinstance(holder, ast.Assign) else [holder.target]
        names = {target.id for target in targets if isinstance(target, ast.Name)}
        entries = [use for use in ast.walk(self.tree) if isinstance(use, ast.Subscript)
                   and isinstance(use.value, ast.Name) and use.value.id in names]
        return self._compared_at(entries, seen, lambda use: through)

    def _reached(self, node: ast.AST, seen: set[int]) -> set[forms.Called]:
        found = super()._reached(node, seen)
        if not found and isinstance(node, ast.Name) and node.id in self.functions:
            found = {called for call in ast.walk(self.functions[node.id]) if isinstance(call, ast.Call)
                     for called in self._client_calls(call)}
        return found

    def _bindings(self, name: ast.Name) -> list[ast.AST]:
        return super()._bindings(name) or self._looped(name) or self._parameter(name) or self._outer(name)

    def _parameter(self, name: ast.Name) -> list[ast.AST]:
        """What `name` is bound to where it is a parameter of the function of the check it is used in: the argument each
        call of the function gives it, or the parameter's default."""
        function = self._enclosing_function(name)
        if function is None:
            return []
        positional = [argument.arg for argument in (*function.args.posonlyargs, *function.args.args)]
        if name.id not in positional and name.id not in {argument.arg for argument in function.args.kwonlyargs}:
            return []
        given = []
        for call in self._calls_of(function):
            keywords = {keyword.arg: keyword.value for keyword in call.keywords if keyword.arg is not None}
            if name.id in keywords:
                given.append(keywords[name.id])
            elif name.id in positional and positional.index(name.id) < len(call.args):
                given.append(call.args[positional.index(name.id)])
        defaults = dict(zip(positional[len(positional) - len(function.args.defaults):], function.args.defaults))
        return given or ([defaults[name.id]] if name.id in defaults else [])

    def _outer(self, name: ast.Name) -> list[ast.AST]:
        """What `name` is bound to where the scope it is used in does not bind it: the value the nearest scope around
        it, a function's or the module's, assigns it."""
        scope = self._enclosing_function(name)
        while scope is not None:
            outer = self._enclosing_function(scope)
            values = [node.value for node in ast.walk(outer or self.tree)
                      if isinstance(node, (ast.Assign, ast.AnnAssign)) and node.value is not None
                      and self._enclosing_function(node) is outer
                      and any(isinstance(each, ast.Name) and each.id == name.id
                              for target in (node.targets if isinstance(node, ast.Assign) else [node.target])
                              for each in ast.walk(target))]
            if values:
                return values
            scope = outer
        return []

    def _looped(self, name: ast.Name) -> list[ast.AST]:
        """What `name` is bound to where a lambda's body uses its parameter, the default the lambda gives it, or where a
        for loop around the use binds it: each entry of the list or dict it loops over, or the value of a dict's
        `items()` where it is the pair's second name."""
        for node in ast.walk(self._scope(name)):
            if isinstance(node, ast.Lambda) and self._within(name, node.body):
                parameters = node.args.args
                defaults = dict(zip([each.arg for each in parameters[len(parameters) - len(node.args.defaults):]],
                                    node.args.defaults))
                if name.id in defaults:
                    return [defaults[name.id]]
        for loop in ast.walk(self._scope(name)):
            if not isinstance(loop, ast.For) or not any(self._within(name, each) for each in loop.body):
                continue
            target, iterated = loop.target, loop.iter
            pair = isinstance(target, ast.Tuple) and len(target.elts) == 2
            second = pair and isinstance(target.elts[1], ast.Name) and target.elts[1].id == name.id
            whole = isinstance(target, ast.Name) and target.id == name.id
            if not (second or whole):
                continue
            method = iterated.func.attr if (isinstance(iterated, ast.Call)
                                            and isinstance(iterated.func, ast.Attribute)) else None
            container = iterated.func.value if method in ("items", "values") else iterated
            for value in self._containers(container):
                if isinstance(value, ast.Dict) and (method == "values" or (method == "items" and second)):
                    return list(value.values)
                if isinstance(value, (ast.List, ast.Tuple)) and method is None and whole:
                    return list(value.elts)
        return []

    def _within(self, node: ast.AST, outer: ast.AST) -> bool:
        if node is outer:
            return True
        while id(node) in self.parents:
            node = self.parents[id(node)]
            if node is outer:
                return True
        return False

    def _containers(self, node: ast.AST) -> list[ast.AST]:
        return list(self._assigned(node)) if isinstance(node, ast.Name) else [node]

    def given(self, call: ast.Call, member: str, when: dict[str, list[str]]) -> list[ast.AST] | None:
        """The values `call` gives at `member`, a path of the table of passed roles, or None where it names nothing
        there, or names, at a member `when` holds to its listed values, another value."""
        keywords = {keyword.arg: keyword.value for keyword in call.keywords if keyword.arg is not None}
        for condition, values in when.items():
            if condition in keywords:
                written = self.texts(keywords[condition])
                if VALUE not in "".join(written) and not written & set(values):
                    return None
        path = steps(member)
        if not path or path[0][0] != "member" or path[0][1] not in keywords:
            return None
        nodes = self.values(keywords[path[0][1]])
        for step, name in path[1:]:
            reached = []
            for node in nodes:
                if step == "items" and isinstance(node, (ast.List, ast.Tuple)):
                    reached.extend(value for element in node.elts for value in self.values(element))
                elif step != "items" and isinstance(node, ast.Dict):
                    for key, value in zip(node.keys, node.values):
                        if key is not None and (name is None or name in self.texts(key)):
                            reached.extend(self.values(value))
            nodes = reached
        return nodes or None

    def values(self, node: ast.AST, seen: set[int] | None = None) -> list[ast.AST]:
        """What `node` stands for: itself, either branch of a conditional, or through the names it is bound to and the
        functions of the check it calls, the values they hold or return."""
        seen = set() if seen is None else seen
        if id(node) in seen:
            return []
        seen.add(id(node))
        if isinstance(node, ast.IfExp):
            return self.values(node.body, seen) + self.values(node.orelse, seen)
        if isinstance(node, ast.Name):
            return [value for bound in self._bindings(node) for value in self.values(bound, seen)]
        if isinstance(node, ast.Call) and isinstance(node.func, ast.Name) and node.func.id in self.functions:
            returned = [each.value for each in ast.walk(self.functions[node.func.id])
                        if isinstance(each, ast.Return) and each.value is not None]
            return [value for each in returned for value in self.values(each, seen)]
        return [node]

    def text(self, node: ast.AST) -> str | None:
        """The text of a string the check writes, each value it formats in as VALUE."""
        return forms.text(node, self.strings(node))

    def texts(self, node: ast.AST, seen: frozenset[int] = frozenset()) -> set[str]:
        """Each text `node` may stand for as a string the check writes, joined or formatted, in each way the values it
        is made of may take (`values`), any value it cannot read as VALUE."""
        if id(node) in seen:
            return {VALUE}
        seen = seen | {id(node)}
        if isinstance(node, ast.Constant):
            return {node.value} if isinstance(node.value, str) else {VALUE}
        if isinstance(node, ast.JoinedStr):
            joined = {""}
            for part in node.values:
                if isinstance(part, ast.Constant):
                    options = {part.value}
                elif part.conversion == -1 and part.format_spec is None:
                    options = self.texts(part.value, seen)
                else:
                    options = {VALUE}
                joined = {head + tail for head in joined for tail in options}
            return joined
        if isinstance(node, ast.BinOp) and isinstance(node.op, ast.Add):
            return {left + right for left in self.texts(node.left, seen) for right in self.texts(node.right, seen)}
        bound = self.values(node)
        if bound == [node]:
            return {VALUE}
        return {text for each in bound for text in self.texts(each, seen)} or {VALUE}

    def refusals(self, saying: re.Pattern[str]) -> list[tuple[str, list[tuple[ast.Call, forms.Called]], list[str]]]:
        """Each message saying `saying` the check compares an answer with, with the calls of a client's method whose
        answer it is compared with, and every string compared with the answer of one of those calls."""
        found = []
        for node in ast.walk(self.tree):
            if id(node) in self.docstrings or not isinstance(node, (ast.Constant, ast.JoinedStr, ast.BinOp)):
                continue
            if isinstance(self.parents.get(id(node)), ast.BinOp):
                continue
            written = self.text(node)
            if not written or not saying.search(written):
                continue
            for comparison in self.comparisons(node):
                calls = self.answered_calls(comparison)
                if calls:
                    found.append((written, calls, self.compared_with({id(call) for call, _ in calls})))
        return found

    def answered_calls(self, comparison: forms.Comparison) -> list[tuple[ast.Call, forms.Called]]:
        """The calls of a client's method a comparison compares the answer of, each with its client and method."""
        self.reached = []
        try:
            answered = self.answered(comparison)
            reached = self.reached
        finally:
            self.reached = None
        unique = {(id(call), called): (call, called) for call, called in reached if called in answered}
        return list(unique.values())

    def compared_with(self, calls: set[int]) -> list[str]:
        """Every string the check compares the answer of one of `calls`, by their ids, with."""
        found = []
        for node in ast.walk(self.tree):
            if id(node) in self.docstrings or not isinstance(node, ast.Constant) or not isinstance(node.value, str):
                continue
            for comparison in self.comparisons(node):
                if any(id(call) in calls for call, _ in self.answered_calls(comparison)):
                    found.append(node.value)
        return found


def behavioral(path: str, source: str, table: Passing, read: dict) -> tuple[list[dict], list[dict]]:
    """The refusals a check records of what `table` passes: of each call answering a compared message that gives one,
    and where none of them does, of each such call, unread."""
    check = Reading(source, read["methods"])
    refusals, unread = [], []
    for message, calls, compared in check.refusals(read["sayings"][table.field]):
        giving = []
        for call, (client, method) in calls:
            operation = read["operations_by_method"].get((client, method))
            entry = read["tables"][table.field]["operations"].get(operation) if operation else None
            given = [] if entry is None else [value for member in entry.get(table.members, [])
                                              for value in check.given(call, member["member"], member.get("when", {}))
                                              or []]
            if given:
                giving.append((client, method, operation, given))
        if not giving:
            unread.extend({"check": path, "api": client, "method": method, "message": message}
                          for _, (client, method) in calls)
            continue
        for client, method, operation, given in giving:
            codes = read["errors"][client]
            code = sorted({each for each in compared if each in codes}) or sorted(
                {each for each in compared if ERROR_CODE_RE.fullmatch(each)})
            if len(code) != 1:
                raise ValueError(f"{path} compares the answer of {client}.{method} with {code or 'no'} error code, "
                                 "not one")
            refusals.append({"operation": operation, "check": path, "code": code[0], "status": codes.get(code[0]),
                             "message": message, "refuses": sorted({each for value in given
                                                                    for text in check.texts(value)
                                                                    if (each := kind(text))})})
    return refusals, unread


def recording(path: str, source: str, table: Passing, read: dict) -> tuple[list[dict], list[dict]]:
    """The refusals a wire recording records of what `table` passes, of an operation and unread."""
    refusals, unread = [], []
    for step in json.loads(source).get("steps", []):
        output = step.get("output", {})
        body = output.get("body")
        message = body.get("message", body.get("Message")) if isinstance(body, dict) else None
        if not isinstance(message, str) or not read["sayings"][table.field].search(message):
            continue
        client, name = step.get("service"), step.get("operation")
        operation = read["operations_by_name"].get((client, name))
        entry = read["tables"][table.field]["operations"].get(operation) if operation else None
        pinned = {binding["name"]: binding["pinned"] for binding in json.loads(source).get("bindings", [])
                  if isinstance(binding.get("pinned"), str)}
        given = [] if entry is None else [pin(value, pinned) for member in entry.get(table.members, [])
                                          for value in member_values(step.get("input", {}).get("body"), member)]
        if not given:
            unread.append({"check": path, "api": client, "method": name, "message": message})
            continue
        code = recorded_code(step)
        if code is None:
            raise ValueError(f"{path} records {client} {name} refusing with no error type")
        refusals.append({"operation": operation, "check": path, "code": code, "status": output.get("status"),
                         "message": message, "refuses": sorted({each for value in given if (each := kind(value))})})
    return refusals, unread


def pin(value: str, pinned: dict[str, str]) -> str:
    """A recorded value with each placeholder the recording pins to one value replaced by it."""
    return PLACEHOLDER_RE.sub(lambda placeholder: pinned.get(placeholder.group()[2:-2].strip(), placeholder.group()),
                              value)


def recorded_code(step: dict) -> str | None:
    """The error type a recording records: its `x-amzn-errortype` header, its body's `__type`, or the one its match
    rule holds the header to."""
    output = step["output"]
    headers = {name.lower(): value for name, value in (output.get("headers") or {}).items()}
    header = headers.get("x-amzn-errortype")
    if isinstance(header, str) and re.fullmatch(r"[A-Za-z][A-Za-z0-9]*(:.*)?", header):
        return header.split(":", 1)[0]
    body = output.get("body")
    if isinstance(body, dict) and isinstance(body.get("__type"), str):
        return body["__type"].rsplit("#", 1)[-1].split(":", 1)[0]
    for override in (step.get("match") or {}).get("overrides", []):
        rule = TYPE_RULE_RE.fullmatch(override.get("policy", ""))
        if override.get("path", "").lower() == "$headers.x-amzn-errortype" and rule:
            return rule["code"]
    return None


def member_values(body: object, member: dict) -> list[str]:
    """The strings a recorded JSON request body gives at a member naming what a request passes, where it gives the
    members `when` holds to their listed values."""
    if not isinstance(body, dict):
        return []
    for condition, values in member.get("when", {}).items():
        if condition in body and body[condition] not in values:
            return []
    nodes = [body]
    for step, name in steps(member["member"]):
        reached = []
        for node in nodes:
            if step == "items" and isinstance(node, list):
                reached.extend(node)
            elif step == "member" and isinstance(node, dict) and name in node:
                reached.append(node[name])
            elif step == "key" and isinstance(node, dict):
                reached.extend(value for key, value in node.items() if name is None or key == name)
        nodes = reached
    return [node for node in nodes if isinstance(node, str)]


def measured(fetch: Callable[[str], str], operations: dict, read: dict, table: Passing) -> dict[str, dict]:
    """Each measured refusal of what `table` passes, its sentences found in the body of the pull request publishing
    it."""
    found = {}
    for operation, entry in sorted(MEASURED.get(table.field, {}).items()):
        page = PULL_PAGE.format(entry.pull)
        if not read["tables"][table.field]["operations"].get(operation, {}).get(table.members):
            raise ValueError(f"MEASURED gives {operation}, which {table.path} does not list a member of")
        if not read["sayings"][table.field].search(entry.message):
            raise ValueError(f"MEASURED's {operation}: its message does not say {read['actions'][table.field]} in "
                             "words")
        body = " ".join(json.loads(fetch(PULL.format(entry.pull))).get("body", "").split())
        for sentence in (entry.measured, entry.answer, entry.order):
            if " ".join(sentence.split()) not in body:
                raise ValueError(f"{page} does not say {sentence!r}")
        if not all(part in entry.answer for part in (entry.code, str(entry.status), entry.message.rstrip("."))):
            raise ValueError(f"MEASURED's {operation}: its answer does not give {entry.code} {entry.status} "
                             f"{entry.message!r}")
        recorded = operations.get(operation)
        answer = {"code": entry.code, "status": entry.status, "message": entry.message}
        if recorded is not None and any(recorded[field] != answer[field] for field in answer):
            raise ValueError(f"MEASURED's {operation} answers {answer}, the suite {recorded}")
        found[operation] = {**answer, "refuses": sorted(entry.refuses), "order": entry.order,
                            "evidence": [f"{entry.measured} {entry.answer} {entry.order} {page}"]}
    return found


def read_all(fetch: Callable[[str], str], fetch_archive: Callable[[str], bytes],
             botocore_data: Path | None = None) -> dict:
    """The suite's commit, its checks and recordings saying a passing action in words, the tables of what requests
    pass with their actions and the words saying each, and what the reading needs of botocore's models; and the body
    of each pull request a measurement is published in."""
    tables = {table.field: json.loads(table.file.read_text(encoding="utf-8")) for table in passing()}
    actions = {}
    for table in passing():
        action = tables[table.field]
        for key in table.action:
            action = action[key]
        actions[table.field] = action
    sayings = {field: words(action) for field, action in actions.items()}
    commit, read = sources(fetch_archive(ARCHIVE),
                           re.compile("|".join(f"(?:{saying.pattern})" for saying in sayings.values()), re.I))
    data, provenance = resolve_botocore_data(botocore_data)
    found = models(tables, data)
    namespaces = {}
    for table in tables.values():
        for namespace, clients in table["namespaces"].items():
            for client in clients:
                if namespaces.setdefault(client, namespace) != namespace:
                    raise ValueError(f"the tables of what requests pass give {client} two namespaces")
    by_method, by_name = {}, {}
    for client, model in found.items():
        for name in model["operations"]:
            operation = f"{namespaces[client]}:{name}"
            by_method[(client, xform_name(name))] = operation
            by_name[(client, name)] = operation
    pulls = {PULL.format(entry.pull): fetch(PULL.format(entry.pull))
             for entries in MEASURED.values() for entry in entries.values()}
    return {"commit": commit, "sources": read, "tables": tables, "actions": actions, "sayings": sayings,
            "botocore": provenance,
            "methods": {client: {xform_name(name) for name in model["operations"]} for client, model in found.items()},
            "operations_by_method": by_method, "operations_by_name": by_name,
            "errors": {client: errors(model) for client, model in found.items()}, "pulls": pulls}


def operations(refusals: list[dict]) -> dict[str, dict]:
    """Each operation's refusal, which its refusals must agree on, with the values any refuses and the checks and
    recordings giving it."""
    found: dict[str, dict] = {}
    for refusal in sorted(refusals, key=lambda each: (each["operation"], each["check"])):
        answer = {field: refusal[field] for field in ("code", "status", "message")}
        entry = found.setdefault(refusal["operation"], {**answer, "refuses": [], "evidence": []})
        if answer["status"] is None:
            answer["status"] = entry["status"]
        if entry["status"] is None:
            entry["status"] = answer["status"]
        if any(entry[field] != answer[field] for field in answer):
            raise ValueError(f"{refusal['operation']} answers {answer} in {refusal['check']}, and "
                             f"{ {field: entry[field] for field in answer} } elsewhere")
        entry["refuses"] = sorted(set(entry["refuses"]) | set(refusal["refuses"]))
        if refusal["check"] not in entry["evidence"]:
            entry["evidence"].append(refusal["check"])
    return found


def build(read: dict) -> dict:
    tables, unread = {}, []
    for table in passing():
        refusals = []
        for path, source in sorted(read["sources"].items()):
            reader = behavioral if path.endswith(".py") else recording
            found, missed = reader(path, source, table, read)
            refusals.extend(found)
            unread.extend(missed)
        tables[table.field] = operations(refusals)
    if not tables["operations"]:
        raise ValueError("the suite records no refusal of a role of another account: its layout changed")
    for table in passing():
        recorded = tables[table.field]
        for operation, entry in measured(read["pulls"].__getitem__, recorded, read, table).items():
            if operation not in recorded:
                recorded[operation] = entry
                continue
            recorded[operation]["refuses"] = sorted(set(recorded[operation]["refuses"]) | set(entry["refuses"]))
            recorded[operation]["order"] = entry["order"]
            recorded[operation]["evidence"] += entry["evidence"]
    return {
        "_source": {
            "suite": SUITE,
            "commit": read["commit"],
            "license": "CC0-1.0",
            "passedRoles": PASSED_ROLES_PATH,
            "passedNetworkConnectors": PASSED_NETWORK_CONNECTORS_PATH,
            "botocore": read["botocore"],
            "fetcher": "tools/aws/fetch_cross_account_pass_role.py",
            "retrieved": datetime.now(timezone.utc).date().isoformat(),
            "note": "What each operation answers a role passed to it that is not one of the caller's account, by "
                    "operation as the table of passed roles keys it: `refuses` gives the values refused, "
                    "`anotherAccount` an ARN of another account and `notAnArn` a value that is no ARN; `status` is "
                    "null where neither a recording nor botocore gives one. `order`, where present, is what AWS "
                    "checks before it, as a measurement on AWS published in a Floci pull request says, and the "
                    "service refuses the value after those checks. `networkConnectors` gives the same for a Lambda "
                    "network connector of another account, by operation as the table of passed network connectors "
                    "keys it. `unread` holds the refusals of a call nothing passed is read from.",
        },
        "operations": dict(sorted(tables["operations"].items())),
        "networkConnectors": dict(sorted(tables["networkConnectors"].items())),
        "unread": sorted(unread, key=lambda each: json.dumps(each, sort_keys=True)),
    }


def main(argv: list[str] | None = None, fetch=fetch_url, fetch_archive=fetch_archive) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT,
                                lambda fetch_text: {ARCHIVE: read_all(fetch_text, fetch_archive)}, FIELDS, fetch,
                                lambda pages: build(pages(ARCHIVE)), "AWS's evaluation suite and the measurements",
                                None, lambda built: f"{len(built['operations'])} operations, "
                                                    f"{len(built['networkConnectors'])} passing network connectors, "
                                                    f"{len(built['unread'])} unread")


if __name__ == "__main__":
    raise SystemExit(main())
