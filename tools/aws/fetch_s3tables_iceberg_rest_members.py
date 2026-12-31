#!/usr/bin/env python3
"""Vendor which Amazon S3 Tables members the requests of S3 Tables' Iceberg REST endpoint carry, as AWS's own fidelity
checks of the endpoint send them, into tools/aws/sources/s3tables-iceberg-rest-members.json, a source of
regen_rest_routes.py.

The S3 user guide's page on the endpoint lists each Iceberg REST operation with its REST path and the S3 Tables IAM
actions it needs, and says the endpoint "works by translating Iceberg REST API operations into corresponding S3 Tables
operations", but not which member of those operations each label of a path or each query parameter carries, and
botocore does not model the endpoint. AWS's emulator evaluation suite does, in the checks of the endpoint it verified
against real AWS ("Every fidelity test was verified against at least two sandboxed AWS accounts, so it asserts real AWS
behavior"): each sends Iceberg REST requests and S3 Tables requests naming the same table bucket, namespace and table
with the same values, and asserts the two agree:

    s3t.create_table(tableBucketARN=arn, namespace=namespace, name=table, ...)
    prefix = urllib.parse.quote(arn, safe="")
    status, payload = _rest(ctx, "GET", f"/v1/{prefix}/namespaces/{namespace}/tables/{table}")
    assert payload["metadata-location"] == s3t.get_table(tableBucketARN=arn, namespace=namespace, name=table)[...]

    https://github.com/aws/aws-emulator-evaluation-suite/tree/main/behavioral/s3tables (CC0-1.0)

This script reads each check's source, never running it, and copies each Iceberg REST request it sends: its method,
its path with each value it puts in a segment named by the variable holding it, each query parameter, and each value
its JSON body gives a variable, by its path in the body; and, for each of those values, the S3 Tables requests the check
passes the same variable in, with the member it passes it as, through the check's own helpers too. One check commits
to a table naming it in its body as well:

    body={"identifier": {"namespace": [namespace], "name": table}, ...}

Nothing in the output is written by hand; regen_rest_routes.py reads it against botocore's S3 Tables model and the
Iceberg REST definition the guide links.

Run from anywhere in the repo:
    python3 tools/aws/fetch_s3tables_iceberg_rest_members.py           # rewrite the vendored file from the checks
    python3 tools/aws/fetch_s3tables_iceberg_rest_members.py --verify  # online: the file still says what they do
"""
from __future__ import annotations

import ast
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_eks_conditions import fetch_url

SUITE = "https://github.com/aws/aws-emulator-evaluation-suite/tree/main/behavioral/s3tables"
RAW = "https://raw.githubusercontent.com/aws/aws-emulator-evaluation-suite/main/behavioral/s3tables/"
# The suite's checks of the endpoint, the ones of its group "s3tables-iceberg-rest".
CHECKS = (
    "check_s3t_iceberg_rest_config_returns_the_warehouse_arn_as_the_prefix.py",
    "check_s3t_iceberg_rest_and_the_control_plane_list_the_same_tables.py",
    "check_s3t_iceberg_rest_load_table_assigns_field_ids_in_declaration_order.py",
    "check_s3t_iceberg_rest_commit_with_a_mismatched_table_uuid_rejected.py",
)
GROUP = "s3tables-iceberg-rest"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/s3tables-iceberg-rest-members.json"
# What the file is built from, read before anything is built.
SOURCES = tuple(RAW + name for name in CHECKS)
# What --verify compares, the file's date aside.
FIELDS = ("root", "requests")

# The helper each check signs an Iceberg REST request with, and the base it sends it to: the endpoint's root under the
# S3 Tables endpoint.
REST_HELPER = "_rest"
REST_BASE_RE = re.compile(r'base = client\.meta\.endpoint_url\.rstrip\("/"\) \+ "(?P<root>/[a-z]+)"')
# A query string of one parameter: its name, then the value the expression after it gives.
QUERY_NAME_RE = re.compile(r"^(?P<name>[a-z][a-z0-9-]*)=$")


def segment(source: str, node: ast.AST) -> str:
    """A node's source as the check gives it, spaces collapsed."""
    return re.sub(r"\s+", " ", ast.get_source_segment(source, node) or "").strip()


def s3tables_clients(tree: ast.Module) -> set[str]:
    """The names the check binds an S3 Tables client to: `s3t = ctx.client("s3tables")`."""
    names = set()
    for node in ast.walk(tree):
        if isinstance(node, ast.Assign) and isinstance(node.value, ast.Call) \
                and isinstance(node.value.func, ast.Attribute) and node.value.func.attr == "client" \
                and [arg.value for arg in node.value.args if isinstance(arg, ast.Constant)] == ["s3tables"]:
            names.update(target.id for target in node.targets if isinstance(target, ast.Name))
    return names


def passed_as(value: ast.AST) -> str | None:
    """The variable a request member is given: `arn`, or the one item of a list, `[namespace]`."""
    if isinstance(value, ast.Name):
        return value.id
    if isinstance(value, ast.List) and len(value.elts) == 1 and isinstance(value.elts[0], ast.Name):
        return value.elts[0].id
    return None


def member_calls(function: ast.AST, clients: set[str], helpers: dict[str, ast.FunctionDef], source: str,
                 parameters: dict[str, str] | None = None,
                 seen: frozenset[str] = frozenset()) -> dict[str, list[dict]]:
    """Each variable of `function` with the S3 Tables requests it is passed in, as the member it is passed as: in
    `function` and the functions it defines, and in the check's helpers it calls. In a helper only its parameters are
    read (`parameters`), each as the variable its call passes."""
    found: dict[str, list[dict]] = {}

    def variable_of(name: str) -> str | None:
        return name if parameters is None else parameters.get(name)

    for node in ast.walk(function):
        if not isinstance(node, ast.Call):
            continue
        callee = node.func
        if isinstance(callee, ast.Attribute) and isinstance(callee.value, ast.Name) and callee.value.id in clients:
            for keyword in node.keywords:
                passed = passed_as(keyword.value) if keyword.arg else None
                variable = variable_of(passed) if passed is not None else None
                if variable is not None:
                    found.setdefault(variable, []).append(
                        {"call": callee.attr, "member": keyword.arg, "sent": segment(source, node)})
        elif isinstance(callee, ast.Name) and callee.id in helpers and callee.id not in seen:
            helper = helpers[callee.id]
            names = [argument.arg for argument in helper.args.args]
            passed = {name: variable_of(argument.id) for name, argument in zip(names, node.args)
                      if isinstance(argument, ast.Name) and variable_of(argument.id) is not None}
            for variable, calls in member_calls(helper, clients, helpers, source, passed,
                                                seen | {callee.id}).items():
                found.setdefault(variable, []).extend(calls)
    return found


def bindings(function: ast.AST) -> dict[str, ast.AST]:
    """The expression each variable of `function` is last bound to by an assignment."""
    bound = {}
    for node in ast.walk(function):
        if isinstance(node, ast.Assign) and len(node.targets) == 1 and isinstance(node.targets[0], ast.Name):
            bound[node.targets[0].id] = node.value
    return bound


def encoded(expression: ast.AST | None) -> str | None:
    """The variable an expression url-encodes, `urllib.parse.quote(arn, safe="")`; None for any other."""
    if isinstance(expression, ast.Call) and isinstance(expression.func, ast.Attribute) \
            and expression.func.attr == "quote" and len(expression.args) == 1 \
            and isinstance(expression.args[0], ast.Name):
        return expression.args[0].id
    return None


def carried(expression: ast.AST, bound: dict[str, ast.AST]) -> str | None:
    """The variable a value of a request carries: itself, or the one it url-encodes, through a variable bound to the
    encoding too."""
    if isinstance(expression, ast.Name):
        return encoded(bound.get(expression.id)) or expression.id
    return encoded(expression)


def request_path(expression: ast.AST, bound: dict[str, ast.AST], source: str) -> tuple[str, dict[str, ast.AST]]:
    """The path a request is sent to, each value it puts in a segment written as `{<variable>}`, with the expression
    giving each, through a variable bound to the path."""
    if isinstance(expression, ast.Name) and expression.id in bound:
        expression = bound[expression.id]
    if isinstance(expression, ast.Constant) and isinstance(expression.value, str):
        return expression.value, {}
    if not isinstance(expression, ast.JoinedStr):
        raise ValueError(f"{segment(source, expression)!r} is no path: the check's layout changed")
    path, values = "", {}
    for part in expression.values:
        if isinstance(part, ast.Constant):
            path += part.value
        elif isinstance(part, ast.FormattedValue) and isinstance(part.value, ast.Name):
            path += "{" + part.value.id + "}"
            values[part.value.id] = part.value
        else:
            raise ValueError(f"{segment(source, expression)!r} puts something other than a variable in its path")
    return path, values


def request_query(expression: ast.AST | None, source: str) -> dict[str, ast.AST]:
    """Each query parameter a request sends, with the expression giving its value: `"warehouse=" + <value>`."""
    if expression is None:
        return {}
    if isinstance(expression, ast.BinOp) and isinstance(expression.op, ast.Add) \
            and isinstance(expression.left, ast.Constant) and isinstance(expression.left.value, str):
        name = QUERY_NAME_RE.match(expression.left.value)
        if name is not None:
            return {name.group("name"): expression.right}
    raise ValueError(f"{segment(source, expression)!r} is no query of one parameter: the check's layout changed")


def request_body(expression: ast.AST | None, source: str) -> dict[str, ast.AST]:
    """Each value a request's JSON body gives a variable, or a list of one, by the keys leading to it, dotted
    (`identifier.namespace`): a literal object whose keys are strings, its other values left out."""
    if expression is None:
        return {}
    if not isinstance(expression, ast.Dict):
        raise ValueError(f"{segment(source, expression)!r} is no literal body: the check's layout changed")
    found: dict[str, ast.AST] = {}

    def walk(node: ast.Dict, path: str) -> None:
        for key, value in zip(node.keys, node.values):
            if not isinstance(key, ast.Constant) or not isinstance(key.value, str):
                raise ValueError(f"{segment(source, node)!r} has a key other than a string: the check's layout changed")
            at = f"{path}.{key.value}" if path else key.value
            if isinstance(value, ast.Dict):
                walk(value, at)
            elif passed_as(value) is not None:
                found[at] = value

    walk(expression, "")
    return found


def read_check(name: str, source: str) -> list[dict]:
    """Each Iceberg REST request the check's `run` sends, with the S3 Tables members its values are passed as."""
    tree = ast.parse(source)
    group = next((node.value.value for node in tree.body if isinstance(node, ast.Assign)
                  and [target.id for target in node.targets if isinstance(target, ast.Name)] == ["GROUP"]
                  and isinstance(node.value, ast.Constant)), None)
    if group != GROUP:
        raise ValueError(f"{name} is a check of {group!r}, not of {GROUP!r}")
    helpers = {node.name: node for node in tree.body if isinstance(node, ast.FunctionDef)}
    if "run" not in helpers or REST_HELPER not in helpers:
        raise ValueError(f"{name} has no run or no {REST_HELPER}: its layout changed")
    run = helpers["run"]
    clients = s3tables_clients(tree)
    members = member_calls(run, clients, {key: value for key, value in helpers.items() if key != "run"}, source)
    bound = bindings(run)

    def carries(expression: ast.AST) -> dict:
        variable = carried(expression, bound) if not isinstance(expression, ast.List) else passed_as(expression)
        written = bound.get(expression.id, expression) if isinstance(expression, ast.Name) else expression
        return {"value": segment(source, written), "passedAs": members.get(variable, []) if variable else []}

    requests = []
    sent = [node for node in ast.walk(run)
            if isinstance(node, ast.Call) and isinstance(node.func, ast.Name) and node.func.id == REST_HELPER]
    for node in sorted(sent, key=lambda call: (call.lineno, call.col_offset)):
        if len(node.args) < 3 or not isinstance(node.args[1], ast.Constant):
            raise ValueError(f"{name}: {segment(source, node)!r} names no method and path")
        path, values = request_path(node.args[2], bound, source)
        query = request_query(next((keyword.value for keyword in node.keywords if keyword.arg == "query"), None),
                              source)
        body = request_body(next((keyword.value for keyword in node.keywords if keyword.arg == "body"), None),
                            source)
        requests.append({
            "check": RAW + name,
            "sent": segment(source, node),
            "method": node.args[1].value,
            "path": path,
            "labels": {label: carries(expression) for label, expression in values.items()},
            "query": {parameter: carries(expression) for parameter, expression in query.items()},
            "body": {path: carries(expression) for path, expression in body.items()},
        })
    if not requests:
        raise ValueError(f"{name} sends no Iceberg REST request: its layout changed")
    return requests


def root_of(name: str, source: str) -> str:
    """The root the check's helper sends Iceberg REST requests under."""
    helper = next(node for node in ast.parse(source).body
                  if isinstance(node, ast.FunctionDef) and node.name == REST_HELPER)
    found = REST_BASE_RE.search(ast.get_source_segment(source, helper) or "")
    if found is None:
        raise ValueError(f"{name}'s {REST_HELPER} sends to no root under the S3 Tables endpoint: its layout changed")
    return found.group("root")


def build(fetch) -> dict:
    requests, roots = [], set()
    for name in CHECKS:
        source = fetch(RAW + name)
        roots.add(root_of(name, source))
        requests.extend(read_check(name, source))
    if len(roots) != 1:
        raise ValueError(f"the checks send Iceberg REST requests under more than one root {sorted(roots)}")
    return {
        "_source": {
            "suite": SUITE,
            "checks": [RAW + name for name in CHECKS],
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each Iceberg REST request AWS's fidelity checks of S3 Tables' Iceberg REST endpoint send, "
                    "verified against real AWS, with each value of its path, query and body and the S3 Tables "
                    "requests the check passes the same variable in, copied as the checks give them.",
        },
        "root": roots.pop(),
        "requests": requests,
    }


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "AWS's evaluation suite", "documented-routes-sync",
                                lambda built: f"{len(built['requests'])} requests")


if __name__ == "__main__":
    sys.exit(main())
