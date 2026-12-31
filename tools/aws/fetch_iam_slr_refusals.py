#!/usr/bin/env python3
"""Vendor what IAM answers when a request reaches for what belongs to service-linked roles, as AWS's own fidelity
checks record it, into src/main/resources/iam/service-linked-role-refusals.json, which IamService reads.

AWS's emulator evaluation suite verified each of these checks against real AWS ("Every fidelity test was verified
against at least two sandboxed AWS accounts, so it asserts real AWS behavior"), asserting the error code and the exact
message of each refusal:

    code_delete, msg_delete = _error(lambda: iam.delete_role(RoleName=role_name))
    assert code_delete == "UnmodifiableEntity", (...)
    want = (f"Cannot perform the operation on the protected role '{role_name}' - "
            "this role is only modifiable by AWS")
    assert msg_delete == want, (...)

and, for CreateRole, a table of what each request is answered, beside the requests themselves, one of them an
ordinary role the same call accepts:

    _EXPECTED = {"ordinary": "OK", "reserved-path": ("InvalidInput", "Paths beginning with ..."), ...}
    requests = {"ordinary": (ctx.unique_name("..."), "/sim2real/"), "reserved-path": (..., "/aws-service-role/"), ...}

    https://github.com/aws/aws-emulator-evaluation-suite/tree/main/behavioral/iam (CC0-1.0)

This script reads each check's source, never running it, and copies each refusal it asserts: the operation, from the
IAM client method the check calls, named as botocore's IAM model names it; the code, with the HTTP status the model
gives it; and the message, each value the check puts in it written as the request member the check passes that value
as ({RoleName}). A CreateRole refusal also says which member it is about and what that member begins with: the
longest word of AWS's message that the refused request's value begins with and the accepted request's does not.

Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_iam_slr_refusals.py           # rewrite the vendored file from the checks
    python3 tools/aws/fetch_iam_slr_refusals.py --verify  # online: the file still says what they do
"""
from __future__ import annotations

import ast
import json
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_eks_conditions import fetch_url
from regen_partitions import resolve_botocore_data
from request_shapes import errors_from, load_model

SUITE = "https://github.com/aws/aws-emulator-evaluation-suite/tree/main/behavioral/iam"
RAW = "https://raw.githubusercontent.com/aws/aws-emulator-evaluation-suite/main/behavioral/iam/"
# The suite's checks of what IAM refuses around a service-linked role: CreateRole on the names reserved for one, and
# the changes only the role's service may make.
CHECKS = (
    "check_create_role_reserved_service_role_path_and_name.py",
    "check_service_linked_role_immutability_rejected.py",
    "check_service_linked_role_unmodifiable_enforced.py",
    "check_service_linked_role_attach_policy_rejected.py",
    "check_service_linked_role_trust_policy_immutable_rejected.py",
    "check_delete_permissions_boundary_service_linked_role_rejected.py",
)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "src/main/resources/iam/service-linked-role-refusals.json"
# What the file is built from, read before anything is built.
SOURCES = tuple(RAW + name for name in CHECKS)
# What --verify compares, the file's date aside.
FIELDS = ("refusals",)
MODEL = Path("iam/2010-05-08")
# The check's table of answers and the requests it makes, by the names a CreateRole check gives them.
EXPECTED = "_EXPECTED"
REQUESTS = "requests"
ACCEPTED = "OK"


def iam_clients(tree: ast.Module) -> set[str]:
    """The names the check binds an IAM client to: `iam = ctx.client("iam")`."""
    names = set()
    for node in ast.walk(tree):
        if (isinstance(node, ast.Assign) and len(node.targets) == 1 and isinstance(node.targets[0], ast.Name)
                and isinstance(node.value, ast.Call) and isinstance(node.value.func, ast.Attribute)
                and node.value.func.attr == "client" and len(node.value.args) == 1
                and isinstance(node.value.args[0], ast.Constant) and node.value.args[0].value == "iam"):
            names.add(node.targets[0].id)
    return names


def client_call(node: ast.AST, clients: set[str]) -> ast.Call | None:
    """The IAM client call `node` is, or the one the lambda it passes its helper makes: `_error(lambda: iam.x(...))`."""
    if isinstance(node, ast.Call) and len(node.args) == 1 and isinstance(node.args[0], ast.Lambda):
        node = node.args[0].body
    if (isinstance(node, ast.Call) and isinstance(node.func, ast.Attribute)
            and isinstance(node.func.value, ast.Name) and node.func.value.id in clients):
        return node
    return None


def members_of(call: ast.Call) -> dict[str, str]:
    """Each variable the call passes, by the request member it passes it as."""
    return {keyword.value.id: keyword.arg for keyword in call.keywords
            if keyword.arg is not None and isinstance(keyword.value, ast.Name)}


def template(node: ast.AST, members: dict[str, str]) -> str | None:
    """A message the check builds, each value in it written as the member the request passes it as, or None when it
    holds a value the request does not pass."""
    if isinstance(node, ast.Constant) and isinstance(node.value, str):
        parts = [node]
    elif isinstance(node, ast.JoinedStr):
        parts = node.values
    else:
        return None
    text = []
    for part in parts:
        if isinstance(part, ast.Constant) and isinstance(part.value, str):
            if "{" in part.value or "}" in part.value:
                raise ValueError(f"a recorded message holds a brace, which the file's placeholders cannot carry: "
                                 f"{part.value!r}")
            text.append(part.value)
        elif (isinstance(part, ast.FormattedValue) and isinstance(part.value, ast.Name)
              and part.value.id in members and part.format_spec is None and part.conversion == -1):
            text.append("{" + members[part.value.id] + "}")
        else:
            return None
    return "".join(text)


def last_before(assignments: dict[str, list[tuple[int, ast.AST]]], name: str, line: int) -> ast.AST | None:
    """What `name` was last given before `line`."""
    earlier = [value for at, value in assignments.get(name, []) if at < line]
    return earlier[-1] if earlier else None


def asserted_refusals(check: str, tree: ast.Module) -> list[dict]:
    """Each refusal the check asserts the code and the message of, of the call that answered them:

        code, message = _error(lambda: iam.<call>(RoleName=role_name, ...))
        assert code == "<code>"
        assert message == <a message the check built>
    """
    clients = iam_clients(tree)
    values: dict[str, list[tuple[int, ast.AST]]] = {}
    calls: dict[str, list[tuple[int, ast.AST]]] = {}
    for node in ast.walk(tree):
        if not isinstance(node, ast.Assign) or len(node.targets) != 1:
            continue
        target = node.targets[0]
        if isinstance(target, ast.Name):
            values.setdefault(target.id, []).append((node.lineno, node.value))
        elif (isinstance(target, ast.Tuple) and len(target.elts) == 2
              and all(isinstance(element, ast.Name) for element in target.elts)):
            call = client_call(node.value, clients)
            if call is not None:
                code, message = (element.id for element in target.elts)
                calls.setdefault(message, []).append((node.lineno, (code, call)))
    compared: dict[str, list[tuple[int, ast.AST]]] = {}
    for node in ast.walk(tree):
        if (isinstance(node, ast.Assert) and isinstance(node.test, ast.Compare)
                and isinstance(node.test.left, ast.Name) and len(node.test.ops) == 1
                and isinstance(node.test.ops[0], ast.Eq)):
            compared.setdefault(node.test.left.id, []).append((node.lineno, node.test.comparators[0]))
    refusals = []
    for message_name, answers in compared.items():
        for line, expected in answers:
            answered = last_before(calls, message_name, line)
            if answered is None:
                continue
            code_name, call = answered
            # The code asserted first after the call.
            code = next((value.value for at, value in sorted(compared.get(code_name, []), key=lambda item: item[0])
                         if call.lineno < at < line and isinstance(value, ast.Constant)
                         and isinstance(value.value, str)), None)
            built = last_before(values, expected.id, line) if isinstance(expected, ast.Name) else expected
            message = template(built, members_of(call)) if built is not None else None
            if code is None or message is None:
                continue
            refusals.append({"call": call.func.attr, "code": code, "message": message, "checks": [check]})
    return refusals


def module_value(tree: ast.Module, name: str) -> ast.AST | None:
    """What the check assigns `name`, anywhere in it."""
    for node in ast.walk(tree):
        if (isinstance(node, ast.Assign) and len(node.targets) == 1 and isinstance(node.targets[0], ast.Name)
                and node.targets[0].id == name):
            return node.value
    return None


def request_value(node: ast.AST) -> str | None:
    """A value a request is made with: a literal, or the start `ctx.unique_name("<start>")` gives a unique name."""
    if isinstance(node, ast.Constant) and isinstance(node.value, str):
        return node.value
    if (isinstance(node, ast.Call) and isinstance(node.func, ast.Attribute) and node.func.attr == "unique_name"
            and len(node.args) == 1 and isinstance(node.args[0], ast.Constant)):
        return node.args[0].value
    return None


def tabled_refusals(check: str, tree: ast.Module) -> list[dict]:
    """The refusals a check of one call tables beside the requests it makes, each about the member whose refused
    value begins with a word of AWS's message that the accepted request's value does not begin with."""
    expected = ast.literal_eval(module_value(tree, EXPECTED))
    requests = module_value(tree, REQUESTS)
    if not isinstance(requests, ast.Dict):
        raise ValueError(f"{check}: its requests are not a table")
    # The loop that makes them, `for label, (name, path) in requests.items()`, and the request's variables in the
    # order each request gives them.
    loop = next((node for node in ast.walk(tree) if isinstance(node, ast.For)
                 and isinstance(node.iter, ast.Call) and isinstance(node.iter.func, ast.Attribute)
                 and isinstance(node.iter.func.value, ast.Name) and node.iter.func.value.id == REQUESTS), None)
    if loop is None:
        raise ValueError(f"{check}: nothing makes the requests its table answers")
    order = [element.id for element in loop.target.elts[1].elts]
    clients = iam_clients(tree)
    # The call in it that every variable of a request goes to.
    made = [node for node in ast.walk(loop) if client_call(node, clients) is node
            and set(order) <= set(members_of(node))]
    if len(made) != 1:
        raise ValueError(f"{check}: no single call makes the requests its table answers")
    call = made[0]
    members = members_of(call)
    made_with = {}
    for key, value in zip(requests.keys, requests.values):
        made_with[key.value] = {members[variable]: request_value(element)
                                for variable, element in zip(order, value.elts)}
    accepted = [made_with[label] for label, verdict in expected.items() if verdict == ACCEPTED]
    if len(accepted) != 1:
        raise ValueError(f"{check}: no single request the call accepts to tell a refused one from")
    refusals = []
    for label, verdict in expected.items():
        if verdict == ACCEPTED:
            continue
        code, message = verdict
        message = message.format(**{variable: "{" + members[variable] + "}" for variable in order})
        found = [(member, word) for member, value in made_with[label].items()
                 for word in (piece.strip("'\"") for piece in message.split())
                 if value and word and value.startswith(word) and not accepted[0][member].startswith(word)]
        # The longest such word, as a shorter one ("AWS" in "... for AWS Service Linked Roles") can begin it too.
        longest = [pair for pair in found if len(pair[1]) == max((len(word) for _, word in found), default=0)]
        if len(longest) != 1:
            raise ValueError(f"{check}: {label}'s message names no single start of the value it refuses: {found}")
        member, word = longest[0]
        refusals.append({"call": call.func.attr, "code": code, "message": message,
                         "when": {"member": member, "prefix": word}, "checks": [check]})
    return refusals


def read_check(name: str, source: str) -> list[dict]:
    tree = ast.parse(source)
    check = ast.literal_eval(module_value(tree, "CHECK"))
    found = (tabled_refusals(check, tree) if module_value(tree, EXPECTED) is not None
             else asserted_refusals(check, tree))
    if not found:
        raise ValueError(f"{name}: no refusal found, so the check no longer reads as it did")
    return found


def operations(model: dict) -> dict[str, str]:
    """Each operation of the model, by the client method botocore calls it as, spelled without its underscores."""
    named: dict[str, str] = {}
    for operation in model["operations"]:
        key = operation.lower()
        if key in named:
            raise ValueError(f"two IAM operations read as the same client method: {named[key]}, {operation}")
        named[key] = operation
    return named


def statuses(model: dict) -> dict[str, int]:
    """The HTTP status of each error code the model declares one for."""
    return {code: model["shapes"][shape]["error"]["httpStatusCode"] for code, shape in errors_from(model).items()
            if "httpStatusCode" in model["shapes"][shape].get("error", {})}


def build(fetch, model: dict | None = None, provenance: str | None = None) -> dict:
    if model is None:
        data, provenance = resolve_botocore_data(None)
        model = load_model(data, MODEL)
    named, status = operations(model), statuses(model)
    merged: dict[str, dict] = {}
    for name in CHECKS:
        for refusal in read_check(name, fetch(RAW + name)):
            operation = named.get(refusal.pop("call").replace("_", ""))
            if operation is None or refusal["code"] not in status:
                raise ValueError(f"{name}: botocore's IAM model has no {operation or 'operation'} answering "
                                 f"{refusal['code']}")
            entry = {"operation": operation, "code": refusal["code"], "status": status[refusal["code"]],
                     "message": refusal["message"]}
            if "when" in refusal:
                entry["when"] = refusal["when"]
            key = json.dumps(entry, sort_keys=True)
            merged.setdefault(key, {**entry, "checks": []})["checks"].extend(refusal["checks"])
    refusals = sorted(merged.values(), key=lambda entry: (entry["operation"], entry["code"], entry["message"]))
    for entry in refusals:
        entry["checks"] = sorted(set(entry["checks"]))
    return {
        "_source": {
            "suite": SUITE,
            "checks": [RAW + name for name in CHECKS],
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "botocore": provenance,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each refusal AWS's fidelity checks of IAM around service-linked roles assert, verified against "
                    "real AWS: the operation, its code with the HTTP status botocore's IAM model gives it, and the "
                    "message, each value in it written as the request member it is ({RoleName}). A refusal with "
                    "'when' is about that member beginning with 'prefix'.",
        },
        "refusals": refusals,
    }


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "AWS's evaluation suite", None,
                                lambda built: f"{len(built['refusals'])} refusals")


if __name__ == "__main__":
    sys.exit(main())
