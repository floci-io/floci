#!/usr/bin/env python3
"""Vendor the policies AWS's SAM translator writes into the template it generates into
src/main/resources/aws/sam-policies.json, which SamTransformProcessor reads.

The translator (the library behind `sam deploy` and the AWS::Serverless-2016-10-31 transform) builds them in five
places, which this script finds wherever in the package they are:

    class IAMRolePolicies:                                              # each role policy and trust policy
        def sqs_send_message_role_policy(cls, queue_arn, logical_id):
            return {"PolicyName": logical_id + "SQSPolicy", "PolicyDocument": {...}}

    if _type == "SQS":                                                  # the policy of each destination type
        return IAMRolePolicies.sqs_send_message_role_policy(dest_arn, logical_id)

    lambda_permission = LambdaPermission(...)                           # each function permission
    lambda_permission.Action = "lambda:InvokeFunction"

    class Api(PushEventSource):                                         # who each event type lets in, and for what
        resource_type = "Api"
        principal = "apigateway.amazonaws.com"
        ...
        resource = f"${{__ApiId__}}/${{__Stage__}}/{method}{path}"
        source_arn = fnSub(ArnGenerator.generate_arn(partition=partition, service="execute-api", resource=resource),
                           {"__ApiId__": api_id, "__Stage__": stage})
        return self._construct_permission(function, source_arn=source_arn)

    class SQSQueuePolicies:                                             # the policy of an event's queue
        def eventbridge_dlq_send_message_resource_based_policy(rule_arn, queue_arn): ...

    https://github.com/aws/serverless-application-model (Apache-2.0), as its last release on PyPI has it

It reads the source, never running it, and fails on a policy or an action written some way it does not read. A policy is
copied whole, a value the method is given written as the name of its parameter (${queue_arn}). A permission is named by
the class and method that builds it, an event type's by the type. A source ARN is copied where the translator writes
its text, each value put in it as the name the translator gives it (${method}, ${__ApiId__}), or as the value itself
where that is a constant ("*" for every stage); one that is another resource's attribute is not text, so it is left out.
A source ARN written in several forms, for some values of the event, gives each.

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
QUEUE_POLICIES_CLASS = "SQSQueuePolicies"
ARN_CLASS, ARN_METHOD = "ArnGenerator", "generate_arn"
EVENT_CLASS = "PushEventSource"
PARTITION = "${AWS::Partition}"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "src/main/resources/aws/sam-policies.json"
FIELDS = ("rolePolicies", "destinationPolicies", "functionPermissions", "eventPermissions", "queuePolicies")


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
    static = any(isinstance(decorator, ast.Name) and decorator.id == "staticmethod"
                 for decorator in method.decorator_list)
    names = {argument.arg: f"${{{argument.arg}}}" for argument in method.args.args[0 if static else 1:]}
    for statement in method.body:
        if isinstance(statement, ast.Assign) and len(statement.targets) == 1 \
                and isinstance(statement.targets[0], ast.Name):
            names[statement.targets[0].id] = written(statement.value, names)
        elif isinstance(statement, ast.Return):
            return written(statement.value, names)
        elif not (isinstance(statement, ast.Expr) and isinstance(statement.value, ast.Constant)):
            break
    raise ValueError(f"{method.name} does more than return a policy")


def classes(tree: ast.Module) -> Iterator[ast.ClassDef]:
    """Each class of the module."""
    return (owner for owner in tree.body if isinstance(owner, ast.ClassDef))


def methods(tree: ast.Module) -> Iterator[tuple[str, ast.FunctionDef]]:
    """Each method of the module's classes, with its class's name."""
    for owner in classes(tree):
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


def assigned(method: ast.FunctionDef, name: str) -> list[ast.expr]:
    """Each value a method gives a name."""
    return [node.value for node in ast.walk(method) if isinstance(node, ast.Assign)
            for target in node.targets if isinstance(target, ast.Name) and target.id == name]


def text(node: ast.expr) -> str:
    """The text an expression gives, a name or an attribute in it written ${name}."""
    if isinstance(node, ast.Constant) and isinstance(node.value, str):
        return node.value
    if isinstance(node, ast.Name):
        return f"${{{node.id}}}"
    if isinstance(node, ast.Attribute):
        return f"${{{node.attr}}}"
    if isinstance(node, ast.BinOp) and isinstance(node.op, ast.Add):
        return text(node.left) + text(node.right)
    if isinstance(node, ast.JoinedStr):
        return "".join(text(value.value if isinstance(value, ast.FormattedValue) else value) for value in node.values)
    raise ValueError(f"line {node.lineno}: {ast.unparse(node)} is no text this script reads")


def texts(name: str, statements: list[ast.stmt], given: list[str]) -> list[str]:
    """Each text a name can hold after the statements, `given` before them: one for each branch that writes it."""
    for statement in statements:
        if isinstance(statement, ast.Assign) and any(isinstance(target, ast.Name) and target.id == name
                                                     for target in statement.targets):
            given = [text(statement.value)]
        elif isinstance(statement, ast.AugAssign) and isinstance(statement.target, ast.Name) \
                and statement.target.id == name:
            given = [held + text(statement.value) for held in given]
        elif isinstance(statement, ast.If):
            given = list(dict.fromkeys(texts(name, statement.body, given) + texts(name, statement.orelse, given)))
    return given


def arn_format(trees: list[ast.Module]) -> str:
    """The ARN the translator's generator makes of a {service} and a {resource}, in the Region and account of the
    stack."""
    generators = [method for tree in trees for owner, method in methods(tree)
                  if owner == ARN_CLASS and method.name == ARN_METHOD]
    if len(generators) != 1:
        raise ValueError(f"the translator's source changed: {len(generators)} {ARN_CLASS}.{ARN_METHOD}, not one")
    regions, written_arn = assigned(generators[0], "region"), texts("arn", generators[0].body, [])
    returned = [ast.unparse(node.value) for node in ast.walk(generators[0]) if isinstance(node, ast.Return)]
    if len(regions) != 1 or returned != ["arn.format(partition, service, resource, region=region)"]:
        raise ValueError(f"{ARN_CLASS}.{ARN_METHOD} makes an ARN some way this script does not read: {returned}")
    # The account is left out only where a caller says so, and none this script reads does (`source_arns`).
    whole = max(written_arn, key=len, default="")
    return whole.format(PARTITION, "{service}", "{resource}", region=text(regions[0]))


def constant_arguments(owner: ast.ClassDef, method: ast.FunctionDef) -> dict[str, str]:
    """The parameters of a method that its class gives a constant text each time it calls it, with that text."""
    given: dict[str, set[str | None]] = {}
    parameters = [argument.arg for argument in method.args.args[1:]]
    for caller in (member for member in owner.body if isinstance(member, ast.FunctionDef)):
        for call in ast.walk(caller):
            if isinstance(call, ast.Call) and ast.unparse(call.func) == f"self.{method.name}":
                passed = dict(zip(parameters, call.args)) | {word.arg: word.value for word in call.keywords}
                for parameter, value in passed.items():
                    if isinstance(value, ast.Name):
                        values = assigned(caller, value.id)
                        value = values[0] if len(values) == 1 else value
                    constant = isinstance(value, ast.Constant) and isinstance(value.value, str)
                    given.setdefault(parameter, set()).add(value.value if constant else None)
    return {parameter: values.pop() for parameter, values in given.items() if len(values) == 1 and None not in values}


def source_arns(owner: ast.ClassDef, method: ast.FunctionDef, source: ast.expr, arn: str) -> list[str]:
    """Each source ARN a method gives a permission as `source`: the text of the fnSub it is made by, its variables
    filled where they are constants. Empty when it is no text but a value of the template."""
    if isinstance(source, ast.Name):
        values = assigned(method, source.id)
        if len(values) != 1:
            return []
        source = values[0]
    if not (isinstance(source, ast.Call) and isinstance(source.func, ast.Name) and source.func.id == "fnSub"):
        return []
    made = source.args[0]
    if isinstance(made, ast.Call):
        words = {word.arg: word.value for word in made.keywords}
        if ast.unparse(made.func) != f"{ARN_CLASS}.{ARN_METHOD}" or set(words) != {"partition", "service", "resource"}:
            raise ValueError(f"{owner.name}.{method.name} makes a source ARN by {ast.unparse(made)}")
        resource = words["resource"]
        resources = texts(resource.id, method.body, []) if isinstance(resource, ast.Name) else [text(resource)]
        found = [arn.replace("{service}", text(words["service"])).replace("{resource}", held) for held in resources]
    else:
        found = [text(made)]
    if not found:
        raise ValueError(f"{owner.name}.{method.name} makes a source ARN of a resource this script does not read")
    constants = constant_arguments(owner, method)
    if len(source.args) > 1 and isinstance(source.args[1], ast.Dict):
        for key, value in zip(source.args[1].keys, source.args[1].values):
            if isinstance(value, ast.Name) and value.id in constants:
                found = [held.replace(f"${{{key.value}}}", constants[value.id]) for held in found]
    return found


def event_permissions(tree: ast.Module, arn: str) -> Iterator[tuple[str, dict]]:
    """The type of each event a class of the module makes a function permission of, with the principal and the source
    ARN it gives it. Those are the classes extending EVENT_CLASS, or another of them, whose permission it gives where it
    makes none of its own: a state machine's events have classes of the same names, which make none."""
    found: dict[str, dict] = {EVENT_CLASS: {}}
    for owner in classes(tree):
        parents = [found[ast.unparse(base)] for base in owner.bases if ast.unparse(base) in found]
        if not parents:
            continue
        members = {target.id: node.value.value for node in owner.body
                   if isinstance(node, ast.Assign) and isinstance(node.value, ast.Constant)
                   and isinstance(node.value.value, str)
                   for target in node.targets if isinstance(target, ast.Name)}
        permission: dict[str, Any] = dict(parents[0])
        if "principal" in members:
            permission["Principal"] = members["principal"]
        sources = [held for method in owner.body if isinstance(method, ast.FunctionDef)
                   for call in ast.walk(method)
                   if isinstance(call, ast.Call) and ast.unparse(call.func) == "self._construct_permission"
                   for word in call.keywords if word.arg == "source_arn"
                   for held in source_arns(owner, method, word.value, arn)]
        if sources:
            permission["SourceArn"] = sources
        if "Principal" not in permission or "resource_type" not in members:
            raise ValueError(f"the event {owner.name} gives no principal or type")
        found[owner.name] = permission
        yield members["resource_type"], permission


def function_permission(owner: ast.ClassDef, method: ast.FunctionDef, arn: str) -> dict[str, Any] | None:
    """The constant Action and Principal a method gives the function permission it makes, with each source ARN it
    writes; None when it makes none or takes the action from elsewhere. An action it gives more than once has to be the
    same constant each time."""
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
    permission: dict[str, Any] = {member: given[member] for member in ("Action", "Principal") if member in given}
    sources = [held for node in ast.walk(method) if isinstance(node, ast.Assign)
               for target in node.targets
               if isinstance(target, ast.Attribute) and target.attr == "SourceArn"
               and isinstance(target.value, ast.Name) and target.value.id in made
               for held in source_arns(owner, method, node.value, arn)]
    if sources:
        permission["SourceArn"] = sources
    return permission


def read_translator(sources: dict[str, str]) -> dict[str, dict]:
    policies, destinations, permissions, events, queues = {}, {}, {}, {}, {}
    trees = [ast.parse(source, path) for path, source in sorted(sources.items())]
    arn = arn_format(trees)
    for event in (event for tree in trees for event in event_permissions(tree, arn)):
        if event[0] in events:
            raise ValueError(f"two classes give the permission of an event of type {event[0]}")
        events[event[0]] = event[1]
    for owner in (owner for tree in trees for owner in classes(tree)):
        for method in (member for member in owner.body if isinstance(member, ast.FunctionDef)):
            if owner.name in (POLICIES_CLASS, QUEUE_POLICIES_CLASS):
                (policies if owner.name == POLICIES_CLASS else queues)[method.name] = role_policy(method)
                continue
            destinations.update(destination_policies(method))
            permission = function_permission(owner, method, arn)
            if permission is not None:
                permissions[f"{owner.name}.{method.name}"] = permission
    unknown = sorted(set(destinations.values()) - set(policies))
    if not policies or not destinations or not permissions or not events or not queues or unknown:
        raise ValueError(f"the translator's source changed: {len(policies)} role policies, {len(destinations)} "
                         f"destination policies, {len(permissions)} function permissions, {len(events)} event "
                         f"permissions, {len(queues)} queue policies, no policy for {unknown}")
    return {field: dict(sorted(found.items()))
            for field, found in zip(FIELDS, (policies, destinations, permissions, events, queues))}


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
                    "type; the action, principal and source ARN of each function permission, by the method that "
                    "makes it; the principal and source ARN of the one each event type gets; and each method of "
                    "SQSQueuePolicies.",
        },
        **read_translator(modules(read(archive))),
    }


def main(argv: list[str] | None = None, fetch: Callable[[str], bytes] = vendored_sources.fetch_bytes) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, sources, FIELDS, fetch, build,
                                "the SAM translator's source", None,
                                lambda built: ", ".join(f"{len(built[field])} {field}" for field in FIELDS))


if __name__ == "__main__":
    sys.exit(main())
