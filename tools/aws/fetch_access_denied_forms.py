#!/usr/bin/env python3
"""Vendor every access denied message AWS's evaluation suite records an API answering, by the form it words it in, into
tools/aws/sources/access-denied-forms.json, the source of the access denied form table.

Botocore and the Service Reference say nothing of the wording of an access denied message, and the IAM user guide gives
the form most take: "Most access denied error messages appear in the format User: user is not authorized to perform:
action on resource: resource because context". An API may word it otherwise. AWS's evaluation suite, whose checks were
each verified against real AWS, records the message an API answered a refused call with, Amazon SES's among them:

    expected_denied_msg = (
        f"User '{user_arn}' is not authorized to perform 'ses:SendEmail' on resource "
        f"'arn:aws:ses:{ctx.region}:{account}:identity/{denied}'"
    )

    https://github.com/aws/aws-emulator-evaluation-suite/tree/main/behavioral (CC0-1.0)

This script reads every check of the suite, never running one, each whole, as Python joins its strings: a check may
split a message over adjacent literals (`f"... is not " f"authorized to perform ..."`). A message is a string a check
compares an answer with for equality, itself or through the names, the containers and the functions returning it, that
says a user is not authorized to perform a named action, or "this operation". A parameter of the function a message is
written in, formatted into it, is read at each call of the function as the string the call passes it, where it passes
one. Each message is recorded as the form it words the caller, the action, the resource and the reason in, for the API
that answered it: the one client the check makes of the APIs the Service Reference gives the action's service, by the
boto3 client names of its operations. A message saying "this operation" is recorded for the action of the operation
whose answer the check compares it with: the call of a client's method that answer holds, read through the names it is
bound to, the `except` and `with` clauses binding an error, the lambdas and the check's own functions it is passed to,
where the Service Reference gives one action of one client those methods are of. A message naming no action of its
own, or whose check makes no client or several of those APIs, is recorded with no API. Whether the Service Reference
gives the action a resource type is recorded beside it, for a message naming no resource. A message worded in none of
the ways read is recorded as it is written, with no form, for the API of the service whose action it names, by the same
rule. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_access_denied_forms.py           # rewrite the vendored file from the suite
    python3 tools/aws/fetch_access_denied_forms.py --verify  # online: the file still says what the suite does
"""
from __future__ import annotations

import ast
import io
import json
import re
import tarfile
import urllib.request
from concurrent.futures import ProcessPoolExecutor, ThreadPoolExecutor
from datetime import datetime, timezone
from pathlib import Path
from typing import Callable, Iterable, Iterator

import vendored_sources
from fetch_eks_conditions import fetch_url

SUITE = "https://github.com/aws/aws-emulator-evaluation-suite/tree/main/behavioral"
ARCHIVE = "https://codeload.github.com/aws/aws-emulator-evaluation-suite/tar.gz/refs/heads/main"
CHECKS = "behavioral/"
REFERENCE_INDEX = "https://servicereference.us-east-1.amazonaws.com/"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/access-denied-forms.json"
# What the suite says, the field a refresh compares; the commit and the date it was read at are no change.
FIELDS = ("observations",)
FETCH_TIMEOUT_SECONDS = 120
FETCH_WORKERS = 8
# How many checks each batch the suite is read in holds: each batch is parsed across FETCH_WORKERS processes, and only
# one is held at a time.
READ_BATCH = 1024

# What a message is told apart by before it is read: the words every access denied message of the guide's has.
MARKER = "is not authorized to perform"
# A formatted value of a message, where its check puts what it learns at run time.
VALUE = "\x00"
# A word in angle brackets, which a check masks a value of the answer with before comparing it with a message
# (`message.replace(caller, "<caller>")`), and so a value too.
MASK_RE = re.compile(r"<[A-Za-z][A-Za-z0-9 _-]*>")
# An action a message names, spelled as the message spells it (`SNS:Publish`): its service's namespace, then its name
# or a value the check formats in; or a value alone.
ACTION_RE = re.compile(r"^(?:[A-Za-z0-9][A-Za-z0-9-]*:(?:[A-Za-z][A-Za-z0-9]*|\x00)|\x00)$")
# A message: who is refused, a value the check formats in or a principal it names (`events.amazonaws.com`), then the
# action, then where it was refused and why, each set off as the API words it.
MESSAGE_RE = re.compile(r"^User(?P<before_caller>(?:.*?[\s'])?)(?P<caller>[^\s']+)(?P<after_caller>'?)"
                        r" is not authorized to perform(?P<before_action>: '| '|: | )(?P<action>[^\s']+)"
                        r"(?P<after_action>'?)(?P<rest>.*)$", re.S)
# The namespace of the action a message names, read where the rest of the message is not: what comes before the
# action's colon (`kms:GenerateDataKey on this resource`).
SERVICE_RE = re.compile(MARKER + r"(?::? '?| )(?P<service>[A-Za-z0-9][A-Za-z0-9-]*):")
# Where it was refused, up to what closes it and the reason after it, as the IAM user guide's examples word each:
# "because no identity-based policy allows the codecommit:ListRepositories action", "with an explicit deny in an
# identity-based policy: <arn>"; or a value the check formats in as the reason.
RESOURCE_RE = re.compile(r"^(?P<before_resource> on resource(?:: | )(?P<quote>[\"']?))(?P<resource>.+?)(?P=quote)"
                         r"(?P<reason>(?: (?:because|with) \S.*| \x00)?)$", re.S)
REASON_RE = re.compile(r"^ (?:(?:because|with) \S.*|\x00)$", re.S)
# A message naming no action, the operation refused standing for it: "User: <caller> is not authorized to perform this
# operation" (Lambda MicroVMs' GetMicrovmImage).
OPERATION = " this operation"
OPERATION_RE = re.compile(r"^User(?P<before_caller>(?:.*?[\s'])?)(?P<caller>[^\s']+)(?P<after_caller>'?)"
                          r" is not authorized to perform" + OPERATION + r"(?P<rest>.*)$", re.S)
# The words a message names the caller's account with, in place of the caller: "User with accountId: <account> is not
# authorized to perform: logs:PutSubscriptionFilter on resource: <destination ARN>" (the suite's check of a
# subscription to a destination with no access policy).
ACCOUNT = " with accountId: "


def caller(before: str) -> str:
    """The part a message names the caller in after the words `before`: its account (`{account}`) where they name
    one, and the caller (`{caller}`) otherwise."""
    return "{account}" if before == ACCOUNT else "{caller}"


def fetch_archive(url: str) -> bytes:
    request = urllib.request.Request(url, headers={"User-Agent": "floci-tools"})
    with urllib.request.urlopen(request, timeout=FETCH_TIMEOUT_SECONDS) as response:
        return response.read()


def says(source: str) -> bool:
    """Whether a string the check `source` writes, joined as Python joins it, says a user is not authorized."""
    if MARKER in source:
        return True
    return any(isinstance(node, (ast.Constant, ast.JoinedStr, ast.BinOp)) and MARKER in (text(node) or "")
               for node in ast.walk(ast.parse(source)))


def checks(archive: bytes, saying: Callable[[list[str]], Iterable[bool]] | None = None) -> tuple[str, dict[str, str]]:
    """The commit the archive holds and the source of each of its checks saying a user is not authorized, by path:
    `saying` tells which of a batch of sources does (`says` on each, by default)."""
    saying = saying or (lambda sources: map(says, sources))
    read: dict[str, str] = {}
    with tarfile.open(fileobj=io.BytesIO(archive), mode="r|gz") as tar:
        for batch in batches(tar):
            read.update((path, source) for (path, source), said in zip(batch, saying([source for _, source in batch]))
                        if said)
        commit = tar.pax_headers.get("comment")
    if not commit or not re.fullmatch(r"[0-9a-f]{40}", commit):
        raise ValueError("the suite's archive names no commit")
    return commit, read


def batches(tar: tarfile.TarFile) -> Iterator[list[tuple[str, str]]]:
    """The path and source of each check of the archive, READ_BATCH at a time, in the archive's order."""
    batch: list[tuple[str, str]] = []
    for member in tar:
        path = member.name.split("/", 1)[1] if "/" in member.name else ""
        if not member.isfile() or not path.startswith(CHECKS) or not path.endswith(".py"):
            continue
        batch.append((path, tar.extractfile(member).read().decode("utf-8", "replace")))
        if len(batch) == READ_BATCH:
            yield batch
            batch = []
    if batch:
        yield batch


def text(node: ast.AST, bound: dict[str, str] | None = None) -> str | None:
    """The text of a string a check writes, each value it formats in as `VALUE`, or None for no string: a name `bound`
    gives the text of, formatted in as it stands, as that text."""
    bound = bound or {}
    if isinstance(node, ast.Name):
        return bound.get(node.id)
    if isinstance(node, ast.Constant) and isinstance(node.value, str):
        return node.value
    if isinstance(node, ast.JoinedStr):
        return "".join(part.value if isinstance(part, ast.Constant) else formatted(part, bound) for part in node.values)
    if isinstance(node, ast.BinOp) and isinstance(node.op, ast.Add):
        left, right = text(node.left, bound), text(node.right, bound)
        return left + right if left is not None and right is not None else None
    return None


def formatted(part: ast.AST, bound: dict[str, str]) -> str:
    """The text a value formatted into a string takes: the text `bound` gives a name formatted in as it stands, and
    `VALUE` for any other."""
    if (isinstance(part, ast.FormattedValue) and isinstance(part.value, ast.Name) and part.value.id in bound
            and part.conversion == -1 and part.format_spec is None):
        return bound[part.value.id]
    return VALUE


# A call of a client's method: the boto3 client, None where the check makes it out of sight, and the method.
Called = tuple[str | None, str]
# Where a check compares an answer with a message: the comparison, the operand the message is in, and the calls of the
# functions returning the message on its way there, innermost first.
Comparison = tuple[ast.Compare, ast.AST, tuple[ast.Call, ...]]


class Check:
    """A check's source as the reading below needs it: each node's parent, each name's and function's uses, and the
    methods of each boto3 client (`methods`, the Service Reference's SDK methods by client name)."""

    def __init__(self, source: str, methods: dict[str, set[str]] | None = None):
        self.tree = ast.parse(source)
        self.methods = methods or {}
        self.parents: dict[int, ast.AST] = {}
        for node in ast.walk(self.tree):
            for child in ast.iter_child_nodes(node):
                self.parents[id(child)] = node
        self.docstrings = {id(node.body[0].value) for node in ast.walk(self.tree)
                           if isinstance(node, (ast.Module, ast.FunctionDef, ast.AsyncFunctionDef, ast.ClassDef))
                           and node.body and isinstance(node.body[0], ast.Expr)
                           and isinstance(node.body[0].value, ast.Constant)}
        self.constants = {target.id: node.value.value for node in self.tree.body if isinstance(node, ast.Assign)
                          and isinstance(node.value, ast.Constant) and isinstance(node.value.value, str)
                          for target in node.targets if isinstance(target, ast.Name)}
        self.functions = {node.name: node for node in ast.walk(self.tree)
                          if isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef))}
        self.made = {name for node in ast.walk(self.tree) if (name := self._made(node)) is not None}

    def clients(self) -> set[str]:
        """The boto3 client names the check makes a client of: each `client("<name>", ...)` call, the name a literal
        or a module constant."""
        return set(self.made)

    def _made(self, node: ast.AST) -> str | None:
        """The boto3 client name `node` makes a client of, where it is a `client("<name>", ...)` call."""
        if (isinstance(node, ast.Call) and isinstance(node.func, ast.Attribute) and node.func.attr == "client"
                and node.args):
            first = node.args[0]
            if isinstance(first, ast.Constant) and isinstance(first.value, str):
                return first.value
            if isinstance(first, ast.Name) and first.id in self.constants:
                return self.constants[first.id]
        return None

    def comparisons(self, node: ast.AST, seen: set[int] | None = None,
                    through: tuple[ast.Call, ...] = ()) -> list[Comparison]:
        """Each comparison of an answer with `node` for equality: an `==` or `!=` it is an operand of, or a container it
        is in that `in` looks in, itself or through the names it is assigned to, the containers it is in and the
        functions returning it."""
        seen = set() if seen is None else seen
        current = node
        while id(current) in self.parents:
            parent = self.parents[id(current)]
            if isinstance(parent, ast.Compare):
                if (any(isinstance(op, (ast.Eq, ast.NotEq)) for op in parent.ops)
                        or any(isinstance(op, (ast.In, ast.NotIn)) for op in parent.ops) and current is not parent.left
                        and isinstance(current, (ast.Tuple, ast.List, ast.Set))):
                    return [(parent, current, through)]
                return []
            if isinstance(parent, ast.BinOp) and isinstance(parent.op, ast.Add) and isinstance(current, ast.Name):
                # A string joined into a longer one: the longer one is compared, and read as a message of its own.
                return []
            if isinstance(parent, (ast.Tuple, ast.List, ast.Set, ast.BinOp, ast.Starred)):
                current = parent
                continue
            if isinstance(parent, (ast.Assign, ast.AnnAssign)) and current is parent.value:
                targets = parent.targets if isinstance(parent, ast.Assign) else [parent.target]
                names = {name.id for target in targets for name in ast.walk(target) if isinstance(name, ast.Name)}
                uses = [use for use in ast.walk(self.tree) if isinstance(use, ast.Name) and use.id in names
                        and isinstance(use.ctx, ast.Load)]
                return self._compared_at(uses, seen, lambda use: through)
            if isinstance(parent, ast.Return):
                function = self._enclosing_function(parent)
                if function is None:
                    return []
                return self._compared_at(self._calls_of(function), seen, lambda call: through + (call,))
            return []
        return []

    def _compared_at(self, uses: list[ast.AST], seen: set[int],
                     through: Callable[[ast.AST], tuple[ast.Call, ...]]) -> list[Comparison]:
        found: list[Comparison] = []
        for use in uses:
            if id(use) not in seen:
                seen.add(id(use))
                found.extend(self.comparisons(use, seen, through(use)))
        return found

    def _calls_of(self, function: ast.FunctionDef | ast.AsyncFunctionDef) -> list[ast.Call]:
        return [use for use in ast.walk(self.tree) if isinstance(use, ast.Call) and isinstance(use.func, ast.Name)
                and use.func.id == function.name]

    def _enclosing_function(self, node: ast.AST) -> ast.FunctionDef | ast.AsyncFunctionDef | None:
        while id(node) in self.parents:
            node = self.parents[id(node)]
            if isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef)):
                return node
        return None

    def _scope(self, node: ast.AST) -> ast.AST:
        return self._enclosing_function(node) or self.tree

    def bound(self, function: ast.FunctionDef | ast.AsyncFunctionDef, call: ast.Call) -> dict[str, str]:
        """The text each parameter of `function` takes at `call`, where the argument it is given, or its default, is a
        string the check writes or a module constant's; and each name the function's body assigns a string to, or one
        of two strings by whether a parameter is given (`tail = f" on {resource}" if resource else ""`), the text it
        takes so."""
        positional = [argument.arg for argument in (*function.args.posonlyargs, *function.args.args)]
        given: dict[str, ast.AST] = {}
        for name, argument in zip(positional, call.args):
            if isinstance(argument, ast.Starred):
                break
            given[name] = argument
        given.update((keyword.arg, keyword.value) for keyword in call.keywords if keyword.arg is not None)
        defaults = function.args.defaults
        for name, default in zip(positional[len(positional) - len(defaults):], defaults):
            given.setdefault(name, default)
        for argument, default in zip(function.args.kwonlyargs, function.args.kw_defaults):
            if default is not None:
                given.setdefault(argument.arg, default)
        bound = {name: written for name, value in given.items()
                 if (written := self.constants.get(value.id) if isinstance(value, ast.Name) else text(value))
                 is not None}
        for statement in function.body:
            if not (isinstance(statement, ast.Assign) and len(statement.targets) == 1
                    and isinstance(statement.targets[0], ast.Name)):
                continue
            value = statement.value
            if isinstance(value, ast.IfExp):
                test = value.test
                named = positional + [keyword.arg for keyword in function.args.kwonlyargs]
                if not (isinstance(test, ast.Name) and test.id in named):
                    continue
                argument = given.get(test.id)
                falsy = argument is None or isinstance(argument, ast.Constant) and not argument.value
                value = value.orelse if falsy else value.body
            written = text(value, bound)
            if written is not None:
                bound[statement.targets[0].id] = written
        return bound

    def strings(self, node: ast.AST) -> dict[str, str]:
        """The text of each name `node` formats in or joins, where the last assignment to it before `node` in its scope
        gives it a string the check writes (`denied_resource = f'"arn:aws:s3:::{bucket}"'`)."""
        found: dict[str, str] = {}
        for name in ast.walk(node):
            if isinstance(name, ast.Name) and isinstance(name.ctx, ast.Load) and name.id not in found:
                values = self._assigned(name)
                written = text(values[0]) if len(values) == 1 else None
                if written is not None:
                    found[name.id] = written
        return found

    def _formats_a_parameter(self, node: ast.AST, function: ast.FunctionDef | ast.AsyncFunctionDef | None) -> bool:
        if function is None:
            return False
        parameters = {argument.arg for argument in
                      (*function.args.posonlyargs, *function.args.args, *function.args.kwonlyargs)}
        joined = [value for name in ast.walk(node) if isinstance(name, ast.Name) and name.id not in parameters
                  for value in self._assigned(name)[:1]]
        return any(isinstance(part, ast.FormattedValue) and isinstance(part.value, ast.Name)
                   and part.value.id in parameters for each in (node, *joined) for part in ast.walk(each))

    def answered(self, comparison: Comparison) -> set[Called]:
        """The calls of a client's method whose answer a comparison compares with the message: those each other operand
        holds."""
        compare, operand, _ = comparison
        seen: set[int] = set()
        return {called for side in (compare.left, *compare.comparators) if side is not operand
                for called in self._reached(side, seen)}

    def _reached(self, node: ast.AST, seen: set[int]) -> set[Called]:
        """The calls of a client's method whose answer `node` holds: itself, or through the names it is bound to, the
        `except` and `with` clauses binding an error, the lambdas and the check's own functions it is passed to."""
        if id(node) in seen:
            return set()
        seen.add(id(node))
        if isinstance(node, ast.Call):
            called = self._client_calls(node)
            if called:
                return called
            found: set[Called] = set()
            if isinstance(node.func, ast.Attribute):
                found |= self._reached(node.func.value, seen)
            elif isinstance(node.func, ast.Name) and node.func.id in self.functions:
                found |= {inner for call in ast.walk(self.functions[node.func.id]) if isinstance(call, ast.Call)
                          for inner in self._client_calls(call)}
            for argument in (*node.args, *(keyword.value for keyword in node.keywords)):
                found |= self._reached(argument, seen)
            return found
        if isinstance(node, (ast.Attribute, ast.Subscript, ast.Starred)):
            return self._reached(node.value, seen)
        if isinstance(node, ast.Lambda):
            return self._reached(node.body, seen)
        if isinstance(node, (ast.Tuple, ast.List, ast.Set)):
            return {called for element in node.elts for called in self._reached(element, seen)}
        if isinstance(node, ast.Name):
            return {called for bound in self._bindings(node) for called in self._reached(bound, seen)}
        return set()

    def _bindings(self, name: ast.Name) -> list[ast.AST]:
        """What `name` is bound to where it is used: the value the last assignment to it before the use gives it, or
        for an error the last `except` or `with` clause before the use binds it to, each call of a client's method its
        body makes."""
        sites = self._assignments(name)
        for node in ast.walk(self._scope(name)):
            if isinstance(node, ast.ExceptHandler) and node.name == name.id:
                body = self.parents[id(node)].body
            elif isinstance(node, (ast.With, ast.AsyncWith)) and any(
                    isinstance(item.optional_vars, ast.Name) and item.optional_vars.id == name.id
                    for item in node.items):
                body = node.body
            else:
                continue
            sites.append(((node.lineno, node.col_offset),
                          [call for statement in body for call in ast.walk(statement)
                           if isinstance(call, ast.Call) and self._client_calls(call)]))
        return self._last_before(name, sites)

    def _assigned(self, name: ast.Name) -> list[ast.AST]:
        """The value the last assignment to `name` before its use gives it."""
        return self._last_before(name, self._assignments(name))

    def _assignments(self, name: ast.Name) -> list[tuple[tuple[int, int], list[ast.AST]]]:
        """Where each assignment to `name` in its scope is, and the value it gives."""
        sites: list[tuple[tuple[int, int], list[ast.AST]]] = []
        for node in ast.walk(self._scope(name)):
            if isinstance(node, (ast.Assign, ast.AnnAssign)) and node.value is not None:
                targets = node.targets if isinstance(node, ast.Assign) else [node.target]
                if any(isinstance(each, ast.Name) and each.id == name.id
                       for target in targets for each in ast.walk(target)):
                    sites.append(((node.lineno, node.col_offset), [node.value]))
        return sites

    @staticmethod
    def _last_before(name: ast.Name, sites: list[tuple[tuple[int, int], list[ast.AST]]]) -> list[ast.AST]:
        """What the last of `sites` before the use `name` binds it to, or what each binds it to where none is before
        it (a use in a loop of a name the loop binds later)."""
        before = [site for site in sites if site[0] < (name.lineno, name.col_offset)]
        if before:
            return max(before, key=lambda site: site[0])[1]
        return [bound for _, found in sites for bound in found]

    def _client_calls(self, call: ast.Call) -> set[Called]:
        """The client and method `call` calls, where it calls a method of a client: the client its receiver is made
        as, or where the check makes it out of sight, each client the check makes having that method."""
        if not isinstance(call.func, ast.Attribute):
            return set()
        method = call.func.attr
        client = self._client(call.func.value)
        if client is not None:
            return {(client, method)} if method in self.methods.get(client, ()) else set()
        return {(made, method) for made in self.made if method in self.methods.get(made, ())}

    def _client(self, node: ast.AST) -> str | None:
        """The boto3 client name `node` is a client of, where the check makes it in sight: a `client("<name>")` call,
        or a name every assignment to which is one of a single name."""
        made = self._made(node)
        if made is not None or not isinstance(node, ast.Name):
            return made
        names = {self._made(bound) for bound in self._assigned(node)}
        return names.pop() if len(names) == 1 and None not in names else None

    def messages(self) -> list[tuple[str, list[Called]]]:
        """The text of each message the check compares an answer with, as it writes it, in source order, once for each
        comparison, with the calls of a client's method whose answer it is compared with. A message formatting in a
        parameter of the function it is written in is read at each call of the function: the one returning it to
        the comparison, or each, where the function compares it."""
        found = []
        for node in ast.walk(self.tree):
            if id(node) in self.docstrings or not isinstance(node, (ast.Constant, ast.JoinedStr, ast.BinOp)):
                continue
            if isinstance(self.parents.get(id(node)), ast.BinOp):
                continue
            local = self.strings(node)
            written = text(node, local)
            if not (written and written.startswith("User") and MARKER in written):
                continue
            function = self._enclosing_function(node)
            parameterized = self._formats_a_parameter(node, function)
            for comparison in self.comparisons(node):
                through = comparison[2]
                if not parameterized:
                    readings = [written]
                elif through:
                    readings = [text(node, {**local, **self.bound(function, through[0])})]
                else:
                    readings = [text(node, {**local, **self.bound(function, call)})
                                for call in self._calls_of(function)] or [written]
                answered = sorted(self.answered(comparison), key=lambda called: (called[0] or "", called[1]))
                found.extend((reading, answered) for reading in readings)
        return found


def form(message: str) -> dict | None:
    """The form `message` words a refusal in, the action it names and the resource it names it on, or None for a
    message read otherwise: the caller as `{caller}`, the action as `{action}`, the resource as `{resource}` and the
    reason as `{reason}`, each set off as the message sets it off; the caller's account as `{account}` where the
    message names it in the caller's place. A message saying "this operation" names no action and no resource."""
    operation = OPERATION_RE.match(MASK_RE.sub(VALUE, message))
    if operation is not None:
        if (operation["before_caller"].endswith("'") != (operation["after_caller"] == "'")
                or operation["rest"] and not REASON_RE.match(operation["rest"])):
            return None
        return {"action": None, "resource": None,
                "form": "User" + operation["before_caller"] + caller(operation["before_caller"])
                        + operation["after_caller"]
                        + " is not authorized to perform" + OPERATION + (" {reason}" if operation["rest"] else "")}
    read = MESSAGE_RE.match(MASK_RE.sub(VALUE, message))
    if (read is None or not ACTION_RE.match(read["action"])
            or read["before_caller"].endswith("'") != (read["after_caller"] == "'")
            or read["before_action"].endswith("'") != (read["after_action"] == "'")):
        return None
    rest, resource, written = read["rest"], None, ""
    on = RESOURCE_RE.match(rest)
    if on is not None:
        named, rest = on["resource"], on["reason"]
        if rest == " " + VALUE and re.search(r"\s", named):
            # A value after a resource named in words ends its name ("access key <id>"), not the reason.
            named, rest = named + rest, ""
        resource = "*" if named == "*" else "named" if re.search(r"\s", named) else "arn"
        written = (on["before_resource"] + ("{resource}" if resource != "named" else named.replace(VALUE, "{}"))
                   + on["quote"])
    elif rest and not REASON_RE.match(rest):
        return None
    return {"action": None if read["action"] == VALUE else read["action"], "resource": resource,
            "form": "User" + read["before_caller"] + caller(read["before_caller"]) + read["after_caller"]
                    + " is not authorized to perform" + read["before_action"] + "{action}" + read["after_action"]
                    + written + (" {reason}" if rest else "")}


def service(message: str) -> str | None:
    """The namespace of the service whose action `message` names, as it spells it, or None where it names none: the
    action `form` reads, or for a message it does not read, the namespace before the action's colon."""
    read = form(message)
    if read is not None:
        return read["action"].split(":", 1)[0] if read["action"] is not None else None
    named = SERVICE_RE.search(MASK_RE.sub(VALUE, message))
    return named["service"] if named is not None else None


def reference_index(fetch: Callable[[str], str]) -> dict[str, str]:
    """Each service's Service Reference document URL, by its namespace."""
    index = json.loads(fetch(REFERENCE_INDEX))
    return {entry["service"]: entry["url"] for entry in index}


def namespace_apis(document: dict) -> tuple[set[str], set[str]]:
    """The boto3 clients the Service Reference names an operation of the service by, and its actions with a resource
    type."""
    clients = {sdk["Name"] for operation in document.get("Operations", []) for sdk in operation.get("SDK", [])
               if sdk.get("Package") == "Boto3"}
    typed = {action["Name"] for action in document.get("Actions", []) if action.get("Resources")}
    return clients, typed


def sdk_actions(documents: Iterable[dict]) -> dict[tuple[str, str], set[str]]:
    """The actions the Service Reference gives each operation as authorized by, by each boto3 client and method it
    names the operation by."""
    actions: dict[tuple[str, str], set[str]] = {}
    for document in documents:
        for operation in document.get("Operations", []):
            authorized = {f"{action['Service']}:{action['Name']}" for action in operation.get("AuthorizedActions", [])}
            for sdk in operation.get("SDK", []):
                if sdk.get("Package") == "Boto3":
                    actions.setdefault((sdk["Name"], sdk["Method"]), set()).update(authorized)
    return actions


def read_all(fetch: Callable[[str], str], fetch_archive: Callable[[str], bytes],
             saying: Callable[[list[str]], Iterable[bool]] | None = None) -> dict:
    """The suite's commit; the messages each check compares an answer with, each with the calls of a client's method
    whose answer it compares them with, and the clients each check makes; and of every service's Service Reference,
    its clients and its actions with a resource type, by namespace, and the actions each client's method is
    authorized by. `saying` reads which checks say a user is not authorized (`checks`)."""
    commit, sources = checks(fetch_archive(ARCHIVE), saying)
    index = reference_index(fetch)
    with ThreadPoolExecutor(max_workers=FETCH_WORKERS) as pool:
        documents = dict(zip(index, pool.map(lambda namespace: json.loads(fetch(index[namespace])), index)))
    sdk = sdk_actions(documents.values())
    methods: dict[str, set[str]] = {}
    for client, method in sdk:
        methods.setdefault(client, set()).add(method)
    read = {path: Check(source, methods) for path, source in sources.items()}
    return {"commit": commit, "messages": {path: check.messages() for path, check in read.items()},
            "clients": {path: sorted(check.clients()) for path, check in read.items()},
            "references": {namespace: namespace_apis(document) for namespace, document in documents.items()},
            "sdk": sdk}


def observations(read: dict) -> list[dict]:
    """Each message the suite's checks compare an answer with, as the form it is worded in, for the API answering it,
    and each worded in none of the ways read as it is written, with no form."""
    observed = []
    for path, found in sorted(read["messages"].items()):
        made = set(read["clients"][path])
        for message, answered in found:
            worded = form(message)
            namespace = service(message)
            apis, typed = read["references"].get(namespace.lower(), (set(), set())) if namespace else (set(), set())
            answering = sorted(apis & made)
            api = answering[0] if len(answering) == 1 else None
            if worded is not None and "{action}" not in worded["form"]:
                observed.append(operation_refused(path, worded, answered, read))
                continue
            if worded is None:
                observed.append({"check": path, "api": api, "action": None, "resource": None,
                                 "actionHasResourceType": None, "form": None,
                                 "message": MASK_RE.sub(VALUE, message).replace(VALUE, "{}")})
                continue
            action = worded["action"]
            name = action.split(":", 1)[1] if action is not None else VALUE
            observed.append({"check": path, "api": api,
                             "action": action.replace(VALUE, "{}") if action is not None else None,
                             "resource": worded["resource"],
                             "actionHasResourceType": None if name == VALUE else name in typed,
                             "form": worded["form"]})
    unique = {json.dumps(entry, sort_keys=True): entry for entry in observed}
    return sorted(unique.values(), key=lambda entry: json.dumps(entry, sort_keys=True))


def operation_refused(path: str, worded: dict, answered: list[Called], read: dict) -> dict:
    """A message naming no action, for the action of the one client's operation whose answer its check compares it
    with, where the Service Reference gives one action of one client those calls are of, and for no API otherwise."""
    named = {(client, action) for client, method in answered for action in read["sdk"].get((client, method), ())}
    client, action = named.pop() if len(named) == 1 else (None, None)
    typed = read["references"].get(action.split(":", 1)[0], (set(), set()))[1] if action else set()
    return {"check": path, "api": client, "action": action, "resource": None,
            "actionHasResourceType": action.split(":", 1)[1] in typed if action else None, "form": worded["form"]}


def build(read: dict) -> dict:
    observed = observations(read)
    return {
        "_source": {
            "suite": SUITE,
            "commit": read["commit"],
            "license": "CC0-1.0",
            "fetcher": "tools/aws/fetch_access_denied_forms.py",
            "retrieved": datetime.now(timezone.utc).date().isoformat(),
            "note": "Each access denied message a check of AWS's evaluation suite compares an answer with, as the form "
                    "it words the caller, the action, the resource and the reason in: `resource` says whether it "
                    "names the resource as `*` or another, null for none, and `api` is the boto3 client of the "
                    "action's service the check makes, null for none or several. A message naming no action, saying "
                    "\"this operation\", has the action of the operation whose answer its check compares it with "
                    "and `api` the client making it, both null where the Service Reference gives none or several. A "
                    "message worded in none of the ways read has `form` null and `message`, each value in it as `{}`.",
        },
        "observations": observed,
    }


def main(argv: list[str] | None = None, fetch=fetch_url, fetch_archive=fetch_archive) -> int:
    # Parsing every check is the long part of a read: the suite holds tens of thousands.
    with ProcessPoolExecutor(max_workers=FETCH_WORKERS) as pool:
        def saying(batch: list[str]) -> Iterable[bool]:
            return pool.map(says, batch, chunksize=32)

        return vendored_sources.run(argv, __doc__, __file__, OUTPUT,
                                    lambda fetch_text: {ARCHIVE: read_all(fetch_text, fetch_archive, saying)}, FIELDS,
                                    fetch, lambda pages: build(pages(ARCHIVE)), "AWS's evaluation suite",
                                    "iam-access-denied-forms-sync",
                                    lambda built: f"{len(built['observations'])} messages")


if __name__ == "__main__":
    raise SystemExit(main())
