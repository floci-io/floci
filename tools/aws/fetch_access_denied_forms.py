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

This script reads every check of the suite, never running one. A message is a string a check compares an answer with
for equality, itself or through the names, the containers and the functions returning it, that says a user is not
authorized to perform a named action. Each is recorded as the form it words the caller, the action, the resource and
the reason in, for the API that answered it: the one client the check makes of the APIs the Service Reference gives the
action's service, by the boto3 client names of its operations. A message naming no action of its own, or whose check
makes no client or several of those APIs, is recorded with no API. Whether the Service Reference gives the action a
resource type is recorded beside it, for a message naming no resource. A message worded in none of the ways read is
recorded as it is written, with no form, for the API of the service whose action it names, by the same rule. Nothing in
the output is written by hand.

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
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
from pathlib import Path
from typing import Callable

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
# identity-based policy: <arn>".
RESOURCE_RE = re.compile(r"^(?P<before_resource> on resource(?:: | )(?P<quote>[\"']?))(?P<resource>.+?)(?P=quote)"
                         r"(?P<reason>(?: (?:because|with) \S.*)?)$", re.S)
REASON_RE = re.compile(r"^ (?:because|with) \S.*$", re.S)


def fetch_archive(url: str) -> bytes:
    request = urllib.request.Request(url, headers={"User-Agent": "floci-tools"})
    with urllib.request.urlopen(request, timeout=FETCH_TIMEOUT_SECONDS) as response:
        return response.read()


def checks(archive: bytes) -> tuple[str, dict[str, str]]:
    """The commit the archive holds and the source of each of its checks saying a user is not authorized, by path."""
    read: dict[str, str] = {}
    with tarfile.open(fileobj=io.BytesIO(archive), mode="r|gz") as tar:
        for member in tar:
            path = member.name.split("/", 1)[1] if "/" in member.name else ""
            if not member.isfile() or not path.startswith(CHECKS) or not path.endswith(".py"):
                continue
            source = tar.extractfile(member).read().decode("utf-8", "replace")
            if MARKER in source:
                read[path] = source
        commit = tar.pax_headers.get("comment")
    if not commit or not re.fullmatch(r"[0-9a-f]{40}", commit):
        raise ValueError("the suite's archive names no commit")
    return commit, read


def text(node: ast.AST) -> str | None:
    """The text of a string a check writes, each value it formats in as `VALUE`, or None for no string."""
    if isinstance(node, ast.Constant) and isinstance(node.value, str):
        return node.value
    if isinstance(node, ast.JoinedStr):
        return "".join(part.value if isinstance(part, ast.Constant) else VALUE for part in node.values)
    if isinstance(node, ast.BinOp) and isinstance(node.op, ast.Add):
        left, right = text(node.left), text(node.right)
        return left + right if left is not None and right is not None else None
    return None


class Check:
    """A check's source as the reading below needs it: each node's parent, and each name's and function's uses."""

    def __init__(self, source: str):
        self.tree = ast.parse(source)
        self.parents: dict[int, ast.AST] = {}
        for node in ast.walk(self.tree):
            for child in ast.iter_child_nodes(node):
                self.parents[id(child)] = node
        self.docstrings = {id(node.body[0].value) for node in ast.walk(self.tree)
                           if isinstance(node, (ast.Module, ast.FunctionDef, ast.AsyncFunctionDef, ast.ClassDef))
                           and node.body and isinstance(node.body[0], ast.Expr)
                           and isinstance(node.body[0].value, ast.Constant)}

    def clients(self) -> set[str]:
        """The boto3 client names the check makes a client of: each `client("<name>", ...)` call, the name a literal
        or a module constant."""
        constants = {target.id: node.value.value for node in self.tree.body if isinstance(node, ast.Assign)
                     and isinstance(node.value, ast.Constant) and isinstance(node.value.value, str)
                     for target in node.targets if isinstance(target, ast.Name)}
        names = set()
        for node in ast.walk(self.tree):
            if (isinstance(node, ast.Call) and isinstance(node.func, ast.Attribute) and node.func.attr == "client"
                    and node.args):
                first = node.args[0]
                if isinstance(first, ast.Constant) and isinstance(first.value, str):
                    names.add(first.value)
                elif isinstance(first, ast.Name) and first.id in constants:
                    names.add(constants[first.id])
        return names

    def compared(self, node: ast.AST, seen: set[int] | None = None) -> bool:
        """Whether the check compares an answer with `node` for equality: an `==` or `!=` it is an operand of, or a
        container it is in that `in` looks in, itself or through the names it is assigned to, the containers it is in
        and the functions returning it."""
        seen = set() if seen is None else seen
        current = node
        while id(current) in self.parents:
            parent = self.parents[id(current)]
            if isinstance(parent, ast.Compare):
                if any(isinstance(op, (ast.Eq, ast.NotEq)) for op in parent.ops):
                    return True
                return (any(isinstance(op, (ast.In, ast.NotIn)) for op in parent.ops) and current is not parent.left
                        and isinstance(current, (ast.Tuple, ast.List, ast.Set)))
            if isinstance(parent, (ast.Tuple, ast.List, ast.Set, ast.BinOp, ast.Starred)):
                current = parent
                continue
            if isinstance(parent, (ast.Assign, ast.AnnAssign)) and current is parent.value:
                targets = parent.targets if isinstance(parent, ast.Assign) else [parent.target]
                return self._uses_compared({name.id for target in targets for name in ast.walk(target)
                                            if isinstance(name, ast.Name)}, seen)
            if isinstance(parent, ast.Return):
                function = self._enclosing_function(parent)
                return function is not None and self._uses_compared({function.name}, seen, calls=True)
            return False
        return False

    def _uses_compared(self, names: set[str], seen: set[int], calls: bool = False) -> bool:
        for use in ast.walk(self.tree):
            if id(use) in seen:
                continue
            if calls:
                if not (isinstance(use, ast.Call) and isinstance(use.func, ast.Name) and use.func.id in names):
                    continue
            elif not (isinstance(use, ast.Name) and use.id in names and isinstance(use.ctx, ast.Load)):
                continue
            seen.add(id(use))
            if self.compared(use, seen):
                return True
        return False

    def _enclosing_function(self, node: ast.AST) -> ast.FunctionDef | ast.AsyncFunctionDef | None:
        while id(node) in self.parents:
            node = self.parents[id(node)]
            if isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef)):
                return node
        return None

    def messages(self) -> list[str]:
        """The text of each message the check compares an answer with, as it writes it, in source order."""
        found = []
        for node in ast.walk(self.tree):
            if id(node) in self.docstrings or not isinstance(node, (ast.Constant, ast.JoinedStr, ast.BinOp)):
                continue
            if isinstance(self.parents.get(id(node)), ast.BinOp):
                continue
            written = text(node)
            if written and written.startswith("User") and MARKER in written and self.compared(node):
                found.append(written)
        return found


def form(message: str) -> dict | None:
    """The form `message` words a refusal in, the action it names and the resource it names it on, or None for a
    message read otherwise: the caller as `{caller}`, the action as `{action}`, the resource as `{resource}` and the
    reason as `{reason}`, each set off as the message sets it off."""
    read = MESSAGE_RE.match(MASK_RE.sub(VALUE, message))
    if (read is None or not ACTION_RE.match(read["action"])
            or read["before_caller"].endswith("'") != (read["after_caller"] == "'")
            or read["before_action"].endswith("'") != (read["after_action"] == "'")):
        return None
    rest, resource, written = read["rest"], None, ""
    on = RESOURCE_RE.match(rest)
    if on is not None:
        named = on["resource"]
        resource = "*" if named == "*" else "arn" if named == VALUE or named.startswith("arn:") else "named"
        written = (on["before_resource"] + ("{resource}" if resource != "named" else named.replace(VALUE, "{}"))
                   + on["quote"])
        rest = on["reason"]
    elif rest and not REASON_RE.match(rest):
        return None
    return {"action": None if read["action"] == VALUE else read["action"], "resource": resource,
            "form": "User" + read["before_caller"] + "{caller}" + read["after_caller"] + " is not authorized to perform"
                    + read["before_action"] + "{action}" + read["after_action"] + written
                    + (" {reason}" if rest else "")}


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


def read_all(fetch: Callable[[str], str], fetch_archive: Callable[[str], bytes]) -> dict:
    """The suite's commit, the messages each check compares an answer with, and the Service Reference of each
    service they name an action of."""
    commit, sources = checks(fetch_archive(ARCHIVE))
    messages = {path: Check(source).messages() for path, source in sources.items()}
    clients = {path: sorted(Check(source).clients()) for path, source in sources.items()}
    namespaces = sorted({named.lower() for found in messages.values() for message in found
                         if (named := service(message)) is not None})
    index = reference_index(fetch)
    named = [namespace for namespace in namespaces if namespace in index]
    with ThreadPoolExecutor(max_workers=FETCH_WORKERS) as pool:
        documents = list(pool.map(lambda namespace: json.loads(fetch(index[namespace])), named))
    return {"commit": commit, "messages": messages, "clients": clients,
            "references": {namespace: namespace_apis(document) for namespace, document in zip(named, documents)}}


def observations(read: dict) -> list[dict]:
    """Each message the suite's checks compare an answer with, as the form it is worded in, for the API answering it,
    and each worded in none of the ways read as it is written, with no form."""
    observed = []
    for path, found in sorted(read["messages"].items()):
        made = set(read["clients"][path])
        for message in found:
            worded = form(message)
            namespace = service(message)
            apis, typed = read["references"].get(namespace.lower(), (set(), set())) if namespace else (set(), set())
            answering = sorted(apis & made)
            api = answering[0] if len(answering) == 1 else None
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
                    "action's service the check makes, null for none or several. A message worded in none of the "
                    "ways read has `form` null and `message`, each value in it as `{}`.",
        },
        "observations": observed,
    }


def main(argv: list[str] | None = None, fetch=fetch_url, fetch_archive=fetch_archive) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT,
                                lambda fetch_text: {ARCHIVE: read_all(fetch_text, fetch_archive)}, FIELDS, fetch,
                                lambda pages: build(pages(ARCHIVE)), "AWS's evaluation suite",
                                "iam-access-denied-forms-sync",
                                lambda built: f"{len(built['observations'])} messages")


if __name__ == "__main__":
    raise SystemExit(main())
