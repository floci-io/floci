#!/usr/bin/env python3
"""Vendor the policies AWS's SAM translator writes into the template it generates into
src/main/resources/aws/sam-policies.json, which SamTransformProcessor reads.

The translator (the library behind `sam deploy` and the AWS::Serverless-2016-10-31 transform) builds them in three
places, which this script finds wherever in the package they are:

    class IAMRolePolicies:                                              # each role policy and trust policy
        def sqs_send_message_role_policy(cls, queue_arn, logical_id):
            return {"PolicyName": logical_id + "SQSPolicy", "PolicyDocument": {...}}

    if _type == "SQS":                                                  # the policy of each destination type
        return IAMRolePolicies.sqs_send_message_role_policy(dest_arn, logical_id)

    lambda_permission = LambdaPermission(...)                           # each function permission
    lambda_permission.Action = "lambda:InvokeFunction"

    https://github.com/aws/serverless-application-model (Apache-2.0), as its last release on PyPI has it

It reads the source, never running it, and fails on a policy or an action written some way it does not read. A policy is
copied whole, a value the method is given written as the name of its parameter (${queue_arn}). A permission is named by
the class and method that builds it.

Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_sam_policies.py           # rewrite the vendored file from the translator
    python3 tools/aws/fetch_sam_policies.py --verify  # online: the file still says what it does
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
from typing import Any, Callable, Iterator

import vendored_sources

REPOSITORY = "https://github.com/aws/serverless-application-model"
RELEASES = "https://pypi.org/pypi/aws-sam-translator/json"
MODULE_RE = re.compile(r"^[^/]+/(samtranslator/.+\.py)$")
POLICIES_CLASS = "IAMRolePolicies"
PERMISSION_CLASS = "LambdaPermission"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "src/main/resources/aws/sam-policies.json"
FIELDS = ("rolePolicies", "destinationPolicies", "functionPermissions")


def release_archive(releases: bytes) -> str:
    """The URL of the source of the translator's last release, from what PyPI says of the package."""
    sources = [entry["url"] for entry in json.loads(releases)["urls"] if entry["packagetype"] == "sdist"]
    if len(sources) != 1:
        raise ValueError(f"{RELEASES} gives the last release {len(sources)} source archives, not one")
    return sources[0]


def sources(fetch: Callable[[str], bytes]) -> dict[str, bytes]:
    """What PyPI says of the translator, and the source of its last release, by URL."""
    releases = fetch(RELEASES)
    archive = release_archive(releases)
    return {RELEASES: releases, archive: fetch(archive)}


def modules(archive: bytes) -> dict[str, str]:
    """The source of each module of the translator's package, by its path."""
    found = {}
    with tarfile.open(fileobj=io.BytesIO(archive), mode="r:gz") as tar:
        for member in tar:
            named = MODULE_RE.match(member.name)
            if named and member.isfile():
                found[named.group(1)] = tar.extractfile(member).read().decode("utf-8")
    if not found:
        raise ValueError("the last release holds no module of the translator: its layout changed")
    return found


def written(node: ast.expr, names: dict[str, Any]) -> Any:
    """The value an expression gives, with `names` for what it reads."""
    if isinstance(node, ast.Constant):
        return node.value
    if isinstance(node, ast.Dict):
        return {written(key, names): written(value, names) for key, value in zip(node.keys, node.values)}
    if isinstance(node, ast.List):
        return [written(value, names) for value in node.elts]
    if isinstance(node, ast.Name) and node.id in names:
        return names[node.id]
    if isinstance(node, ast.BinOp) and isinstance(node.op, ast.Add):
        left, right = written(node.left, names), written(node.right, names)
        if isinstance(left, str) and isinstance(right, str):
            return left + right
    raise ValueError(f"line {node.lineno}: {ast.unparse(node)} is no policy this script reads")


def role_policy(method: ast.FunctionDef) -> Any:
    """What a method of the policies' class returns, each parameter written ${name}."""
    names = {argument.arg: f"${{{argument.arg}}}" for argument in method.args.args[1:]}
    for statement in method.body:
        if isinstance(statement, ast.Assign) and len(statement.targets) == 1 \
                and isinstance(statement.targets[0], ast.Name):
            names[statement.targets[0].id] = written(statement.value, names)
        elif isinstance(statement, ast.Return):
            return written(statement.value, names)
        elif not (isinstance(statement, ast.Expr) and isinstance(statement.value, ast.Constant)):
            break
    raise ValueError(f"{POLICIES_CLASS}.{method.name} does more than return a policy")


def methods(tree: ast.Module) -> Iterator[tuple[str, ast.FunctionDef]]:
    """Each method of the module's classes, with its class's name."""
    for owner in tree.body:
        if isinstance(owner, ast.ClassDef):
            for method in owner.body:
                if isinstance(method, ast.FunctionDef):
                    yield owner.name, method


def destination_policies(method: ast.FunctionDef) -> dict[str, str]:
    """The policy method a method returns for each value it compares a name with: `if _type == "SQS": return ...`. One
    that does so for some values has to for every policy it takes."""
    found = {}
    taken = sum(isinstance(node, ast.Attribute) and isinstance(node.value, ast.Name) and node.value.id == POLICIES_CLASS
                for node in ast.walk(method))
    read = 0
    for branch in ast.walk(method):
        if not (isinstance(branch, ast.If) and isinstance(branch.test, ast.Compare)
                and isinstance(branch.test.left, ast.Name) and isinstance(branch.test.ops[0], ast.Eq)
                and isinstance(branch.test.comparators[0], ast.Constant)
                and len(branch.body) == 1 and isinstance(branch.body[0], ast.Return)):
            continue
        call = branch.body[0].value
        if isinstance(call, ast.Call) and isinstance(call.func, ast.Attribute) \
                and isinstance(call.func.value, ast.Name) and call.func.value.id == POLICIES_CLASS:
            found[branch.test.comparators[0].value] = call.func.attr
            read += 1
    if found and read != taken:
        raise ValueError(f"{method.name} takes {taken} policies, {read} of them for a destination type this script "
                         "reads")
    return found


def function_permission(method: ast.FunctionDef) -> dict[str, str] | None:
    """The constant Action and Principal a method gives the function permission it makes; None when it makes none or
    takes the action from elsewhere. An action it gives more than once has to be the same constant each time."""
    made = {target.id for node in ast.walk(method)
            if isinstance(node, ast.Assign) and isinstance(node.value, ast.Call)
            and isinstance(node.value.func, ast.Name) and node.value.func.id == PERMISSION_CLASS
            for target in node.targets if isinstance(target, ast.Name)}
    actions = [ast.unparse(node.value) for node in ast.walk(method) if isinstance(node, (ast.Assign, ast.AugAssign))
               for target in (node.targets if isinstance(node, ast.Assign) else [node.target])
               if isinstance(target, ast.Attribute) and target.attr == "Action" and isinstance(target.value, ast.Name)
               and target.value.id in made]
    if len(set(actions)) > 1:
        raise ValueError(f"{method.name} gives a function permission the actions {actions}, not one")
    given = {target.attr: node.value.value for node in ast.walk(method)
             if isinstance(node, ast.Assign) and isinstance(node.value, ast.Constant)
             and isinstance(node.value.value, str)
             for target in node.targets
             if isinstance(target, ast.Attribute) and isinstance(target.value, ast.Name) and target.value.id in made}
    if "Action" not in given:
        return None
    return {member: given[member] for member in ("Action", "Principal") if member in given}


def read_translator(sources: dict[str, str]) -> dict[str, dict]:
    policies, destinations, permissions = {}, {}, {}
    for path, source in sorted(sources.items()):
        for owner, method in methods(ast.parse(source, path)):
            if owner == POLICIES_CLASS:
                policies[method.name] = role_policy(method)
                continue
            destinations.update(destination_policies(method))
            permission = function_permission(method)
            if permission is not None:
                permissions[f"{owner}.{method.name}"] = permission
    unknown = sorted(set(destinations.values()) - set(policies))
    if not policies or not destinations or not permissions or unknown:
        raise ValueError(f"the translator's source changed: {len(policies)} role policies, {len(destinations)} "
                         f"destination policies, {len(permissions)} function permissions, no policy for {unknown}")
    return {"rolePolicies": dict(sorted(policies.items())), "destinationPolicies": dict(sorted(destinations.items())),
            "functionPermissions": dict(sorted(permissions.items()))}


def build(read: Callable[[str], bytes]) -> dict:
    archive = release_archive(read(RELEASES))
    return {
        "_source": {
            "repository": REPOSITORY,
            "archive": archive,
            "license": "Apache-2.0",
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The policies the SAM translator writes, copied from its source: each method of IAMRolePolicies, "
                    "a value it is given written as its parameter's name; the method it takes for each destination "
                    "type; and the action and principal of each function permission, by the method that makes it.",
        },
        **read_translator(modules(read(archive))),
    }


def main(argv: list[str] | None = None, fetch: Callable[[str], bytes] = vendored_sources.fetch_bytes) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, sources, FIELDS, fetch, build,
                                "the SAM translator's source", None,
                                lambda built: ", ".join(f"{len(built[field])} {field}" for field in FIELDS))


if __name__ == "__main__":
    sys.exit(main())
