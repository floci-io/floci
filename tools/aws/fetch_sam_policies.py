#!/usr/bin/env python3
"""Vendor the policies AWS's SAM translator writes into the template it generates into
src/main/resources/aws/sam-policies.json, which SamTransformProcessor reads.

The translator (the library behind `sam deploy` and the AWS::Serverless-2016-10-31 transform) builds them in six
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

    class SamFunction(SamResourceMacro):                                # an argument a class looks up in a table
        dead_letter_queue_policy_actions = {"SQS": "sqs:SendMessage", "SNS": "sns:Publish"}
        ...
        IAMRolePolicies.dead_letter_queue_policy(self.dead_letter_queue_policy_actions[self.DeadLetterQueue["Type"]],
                                                 self.DeadLetterQueue["TargetArn"])

    https://github.com/aws/serverless-application-model (Apache-2.0), as its last release on PyPI has it

It reads the source, never running it, and fails on a policy or an action written some way it does not read. A policy is
copied whole, a value the method is given written as the name of its parameter (${queue_arn}). A permission is named by
the class and method that builds it, an event type's by the type. A source ARN is copied where the translator writes
its text, each value put in it as the name the translator gives it (${method}, ${__ApiId__}), or as the value itself
where that is a constant ("*" for every stage); one that is another resource's attribute is not text, so it is left out.
A source ARN written in several forms, for some values of the event, gives each. A source ARN made by Fn::Sub with
variables that are not constants gives them too, as <member>Variables. Each other value an event gives its permission
(SourceArn, SourceAccount, EventSourceToken, as the permission's method assigns its parameters) is copied as the value
of the template the translator writes: one of the event's own properties as ${name}, its logical id as ${logical_id},
a call of the translator's functions that build a template's value (fnGetAtt, ref) as what they build, and an attribute
of a resource the event makes as the value that resource's class gives it (EventsRule's arn: Fn::GetAtt of its id).
An argument a class gives a role policy from a table of its own is copied as that table, by the policy and the
parameter.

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
FIELDS = ("rolePolicies", "destinationPolicies", "functionPermissions", "eventPermissions", "queuePolicies",
          "policyArguments", "managedPolicies", "eventPolicies")
POLICY_ARN_METHOD, PARTITION_METHOD = "generate_aws_managed_policy_arn", "get_partition_name"
EVENT_POLICY_METHOD = "get_policy_arn"
RESOLVED = "resolve_parameter_refs"
VARIABLES = "Variables"
RUNTIME_ATTRIBUTE = "get_runtime_attr"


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


def imported(trees: dict[str, ast.Module], path: str, name: str) -> tuple[str, ast.stmt] | None:
    """The function or class a module calls `name`, its own or one it imports, with the path of the module holding
    it."""
    for node in trees[path].body:
        if isinstance(node, (ast.FunctionDef, ast.ClassDef)) and node.name == name:
            return path, node
    for node in trees[path].body:
        aliases = [alias for alias in node.names if (alias.asname or alias.name) == name] \
            if isinstance(node, ast.ImportFrom) else []
        if not aliases:
            continue
        package = path.split("/")[:-1]
        base = package[:len(package) - node.level + 1] if node.level else []
        module = "/".join(base + (node.module.split(".") if node.module else []))
        held = next((candidate for candidate in (module + ".py", module + "/__init__.py") if candidate in trees), None)
        return imported(trees, held, aliases[0].name) if held else None
    return None


def made(function: ast.FunctionDef, given: dict[str, Any]) -> Any:
    """What a function that returns a value of its parameters gives for the arguments `given`; a parameter's `if`
    choosing the value is read, anything else is refused."""
    parameters = [argument.arg for argument in function.args.args]
    defaults = dict(zip(parameters[len(parameters) - len(function.args.defaults):], function.args.defaults))
    names = {}
    for parameter in parameters:
        if parameter in given:
            names[parameter] = given[parameter]
        elif isinstance(defaults.get(parameter), ast.Constant):
            names[parameter] = defaults[parameter].value
        else:
            raise ValueError(f"line {function.lineno}: {function.name} is called without its {parameter}")
    for statement in function.body:
        if isinstance(statement, ast.Expr) and isinstance(statement.value, ast.Constant):
            continue
        if isinstance(statement, ast.If) and isinstance(statement.test, ast.Name) and statement.test.id in names \
                and not statement.orelse and len(statement.body) == 1 and isinstance(statement.body[0], ast.Return):
            if names[statement.test.id]:
                return written(statement.body[0].value, names)
            continue
        if isinstance(statement, ast.Return):
            return written(statement.value, names)
        break
    raise ValueError(f"line {function.lineno}: {function.name} does more than return a value of its parameters")


def template_value(trees: dict[str, ast.Module], path: str, method: ast.FunctionDef | None, node: ast.expr,
                   own: Callable[[str], Any]) -> Any:
    """The value of the template an expression of `method` gives: a constant as itself; an attribute of `self` as `own`
    gives it; a name the method assigns once as what it assigns, a parameter or a key of its keyword arguments as
    ${name}; a call of a function of the translator's that returns a value of its parameters as that value; and a
    runtime attribute of a resource the method makes as the value the resource's class gives it."""
    def value(of: ast.expr) -> Any:
        return template_value(trees, path, method, of, own)

    if isinstance(node, ast.Constant) and isinstance(node.value, str):
        return node.value
    if isinstance(node, ast.Attribute) and isinstance(node.value, ast.Name) and node.value.id == "self":
        return own(node.attr)
    if method is not None and isinstance(node, ast.Name):
        values = assigned(method, node.id)
        if len(values) == 1:
            return value(values[0])
        if not values and node.id in [argument.arg for argument in method.args.args]:
            return f"${{{node.id}}}"
    if method is not None and method.args.kwarg is not None and isinstance(node, ast.Subscript) \
            and isinstance(node.value, ast.Name) and node.value.id == method.args.kwarg.arg \
            and isinstance(node.slice, ast.Constant) and isinstance(node.slice.value, str):
        return f"${{{node.slice.value}}}"
    if isinstance(node, ast.Call) and isinstance(node.func, ast.Name):
        found = imported(trees, path, node.func.id)
        if found and isinstance(found[1], ast.FunctionDef):
            parameters = [argument.arg for argument in found[1].args.args]
            return made(found[1], dict(zip(parameters, map(value, node.args)))
                        | {word.arg: value(word.value) for word in node.keywords})
    if method is not None and isinstance(node, ast.Call) and isinstance(node.func, ast.Attribute) \
            and node.func.attr == RUNTIME_ATTRIBUTE and isinstance(node.func.value, ast.Name) \
            and len(node.args) == 1 and isinstance(node.args[0], ast.Constant):
        return runtime_attribute(trees, path, assigned(method, node.func.value.id), node.args[0].value, value)
    raise ValueError(f"{path} line {node.lineno}: {ast.unparse(node)} is no value of a template this script reads")


def runtime_attribute(trees: dict[str, ast.Module], path: str, resources: list[ast.expr], attribute: str,
                      value: Callable[[ast.expr], Any]) -> Any:
    """The value the class of the one resource in `resources`, made by a call of its class with its logical id first,
    gives its runtime attribute `attribute`, from the lambda its class's `runtime_attrs` holds for it."""
    resource = resources[0] if len(resources) == 1 else None
    found = imported(trees, path, resource.func.id) if isinstance(resource, ast.Call) \
        and isinstance(resource.func, ast.Name) and resource.args else None
    if not found or not isinstance(found[1], ast.ClassDef):
        raise ValueError(f"{path}: the {RUNTIME_ATTRIBUTE}({attribute!r}) of a resource this script does not read")
    attributes = [node.value for node in found[1].body
                  if isinstance(node, ast.Assign) and isinstance(node.value, ast.Dict)
                  for target in node.targets if isinstance(target, ast.Name) and target.id == "runtime_attrs"]
    given = [made_by for key, made_by in zip(attributes[0].keys, attributes[0].values)
             if isinstance(key, ast.Constant) and key.value == attribute] if len(attributes) == 1 else []
    if len(given) != 1 or not isinstance(given[0], ast.Lambda) or [argument.arg for argument in given[0].args.args] \
            != ["self"]:
        raise ValueError(f"{found[1].name} gives its {attribute} some way this script does not read")
    logical_id = value(resource.args[0])

    def own(name: str) -> Any:
        if name != "logical_id":
            raise ValueError(f"{found[1].name} gives its {attribute} of its {name}")
        return logical_id

    return template_value(trees, found[0], None, given[0].body, own)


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


def source_arns(trees: dict[str, ast.Module], path: str, owner: ast.ClassDef, method: ast.FunctionDef,
                source: ast.expr, arn: str) -> tuple[list[str], dict[str, Any]] | None:
    """Each source ARN a method gives a permission as `source`, a call of fnSub or a method of its own returning one:
    the text it is made by, its variables filled where they are constants, with the variables that are not, as the
    values of the template they are given. None when it is no fnSub."""
    if isinstance(source, ast.Name):
        values = assigned(method, source.id)
        if len(values) != 1:
            return None
        source = values[0]
    if isinstance(source, ast.Call) and not source.args and isinstance(source.func, ast.Attribute) \
            and isinstance(source.func.value, ast.Name) and source.func.value.id == "self":
        called = [member for member in owner.body
                  if isinstance(member, ast.FunctionDef) and member.name == source.func.attr]
        returned = [node.value for node in ast.walk(called[0]) if isinstance(node, ast.Return)] if called else []
        if len(returned) != 1:
            return None
        method, source = called[0], returned[0]
    if not (isinstance(source, ast.Call) and isinstance(source.func, ast.Name) and source.func.id == "fnSub"):
        return None
    made_by = source.args[0]
    if isinstance(made_by, ast.Call):
        words = {word.arg: word.value for word in made_by.keywords}
        if ast.unparse(made_by.func) != f"{ARN_CLASS}.{ARN_METHOD}" \
                or set(words) != {"partition", "service", "resource"}:
            raise ValueError(f"{owner.name}.{method.name} makes a source ARN by {ast.unparse(made_by)}")
        resource = words["resource"]
        resources = texts(resource.id, method.body, []) if isinstance(resource, ast.Name) else [text(resource)]
        found = [arn.replace("{service}", text(words["service"])).replace("{resource}", held) for held in resources]
    else:
        found = [text(made_by)]
    if not found:
        raise ValueError(f"{owner.name}.{method.name} makes a source ARN of a resource this script does not read")
    constants = constant_arguments(owner, method)
    variables = {}
    if len(source.args) > 1 and isinstance(source.args[1], ast.Dict):
        for key, value in zip(source.args[1].keys, source.args[1].values):
            if isinstance(value, ast.Name) and value.id in constants:
                found = [held.replace(f"${{{key.value}}}", constants[value.id]) for held in found]
            else:
                variables[key.value] = template_value(trees, path, method, value, own_property)
    return found, variables


def own_property(name: str) -> str:
    """An attribute of an event, one of its properties or its logical id, as the name the translator gives it."""
    return f"${{{name}}}"


def permission_members(tree: ast.Module) -> dict[str, str]:
    """The member of the permission each parameter of the event's permission method is assigned to:
    `lambda_permission.SourceArn = source_arn`."""
    found: dict[str, str] = {}
    for owner, method in methods(tree):
        if owner != EVENT_CLASS or method.name != "_construct_permission":
            continue
        parameters = {argument.arg for argument in method.args.args[1:]}
        found = {node.value.id: target.attr for node in ast.walk(method)
                 if isinstance(node, ast.Assign) and isinstance(node.value, ast.Name) and node.value.id in parameters
                 for target in node.targets if isinstance(target, ast.Attribute)}
    return found


def given_members(trees: dict[str, ast.Module], path: str, owner: ast.ClassDef, members: dict[str, str],
                  arn: str) -> dict[str, Any]:
    """Each form of each value the methods of an event give its permission, by the permission's member, with the
    variables of a source ARN made by fnSub."""
    found: dict[str, Any] = {}
    for method in (member for member in owner.body if isinstance(member, ast.FunctionDef)):
        for call in ast.walk(method):
            if not (isinstance(call, ast.Call) and ast.unparse(call.func) == "self._construct_permission"):
                continue
            if len(call.args) > 1:
                raise ValueError(f"{owner.name}.{method.name} gives its permission a value by position")
            for parameter, value in [(word.arg, word.value) for word in call.keywords]:
                if parameter not in members:
                    continue
                read = source_arns(trees, path, owner, method, value, arn)
                forms, variables = read if read else ([template_value(trees, path, method, value, own_property)], {})
                held = found.setdefault(members[parameter], [])
                held.extend(form for form in forms if form not in held)
                if variables and found.setdefault(members[parameter] + VARIABLES, variables) != variables:
                    raise ValueError(f"{owner.name} gives its {members[parameter]} different variables")
    return found


def event_permissions(trees: dict[str, ast.Module], path: str, members: dict[str, str],
                      arn: str) -> Iterator[tuple[str, dict]]:
    """The type of each event a class of the module makes a function permission of, with the principal and each value
    it gives it. Those are the classes extending EVENT_CLASS, or another of them, whose permission it gives where it
    makes none of its own: a state machine's events have classes of the same names, which make none."""
    found: dict[str, dict] = {EVENT_CLASS: {}}
    for owner in classes(trees[path]):
        parents = [found[ast.unparse(base)] for base in owner.bases if ast.unparse(base) in found]
        if not parents:
            continue
        constants = {target.id: node.value.value for node in owner.body
                     if isinstance(node, ast.Assign) and isinstance(node.value, ast.Constant)
                     and isinstance(node.value.value, str)
                     for target in node.targets if isinstance(target, ast.Name)}
        permission: dict[str, Any] = dict(parents[0])
        if "principal" in constants:
            permission["Principal"] = constants["principal"]
        permission.update(given_members(trees, path, owner, members, arn))
        if "Principal" not in permission or "resource_type" not in constants:
            raise ValueError(f"the event {owner.name} gives no principal or type")
        found[owner.name] = permission
        yield constants["resource_type"], permission


def function_permission(trees: dict[str, ast.Module], path: str, owner: ast.ClassDef, method: ast.FunctionDef,
                        arn: str) -> dict[str, Any] | None:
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
    for node in ast.walk(method):
        sourced = [target for target in node.targets if isinstance(target, ast.Attribute) and target.attr == "SourceArn"
                   and isinstance(target.value, ast.Name) and target.value.id in made] \
            if isinstance(node, ast.Assign) else []
        forms, variables = (source_arns(trees, path, owner, method, node.value, arn) or ([], {})) if sourced \
            else ([], {})
        permission.setdefault("SourceArn", []).extend(form for form in forms if form not in permission["SourceArn"])
        if variables and permission.setdefault("SourceArn" + VARIABLES, variables) != variables:
            raise ValueError(f"{owner.name}.{method.name} gives its SourceArn different variables")
    if not permission["SourceArn"]:
        del permission["SourceArn"]
    return permission


def policy_arguments(trees: dict[str, ast.Module], policies: dict[str, ast.FunctionDef]) -> dict[str, dict]:
    """Each argument a class gives a role policy as a value of a table of its own, `self.<table>[...]`, as that table,
    by the policy and its parameter. A table given in two places has to be the same."""
    found: dict[str, dict] = {}
    for owner in (owner for tree in trees.values() for owner in classes(tree)):
        tables = {target.id: node.value for node in owner.body if isinstance(node, ast.Assign)
                  and isinstance(node.value, ast.Dict) for target in node.targets if isinstance(target, ast.Name)}
        for call in ast.walk(owner):
            receiver = call.func.value if isinstance(call, ast.Call) and isinstance(call.func, ast.Attribute) else None
            if not (isinstance(receiver, ast.Name) and receiver.id == POLICIES_CLASS
                    or isinstance(receiver, ast.Call) and ast.unparse(receiver.func) == POLICIES_CLASS) \
                    or call.func.attr not in policies:
                continue
            policy = policies[call.func.attr]
            static = any(isinstance(decorator, ast.Name) and decorator.id == "staticmethod"
                         for decorator in policy.decorator_list)
            parameters = [argument.arg for argument in policy.args.args[0 if static else 1:]]
            given = list(zip(parameters, call.args)) + [(word.arg, word.value) for word in call.keywords]
            for parameter, argument in given:
                looked_up = argument.value if isinstance(argument, ast.Subscript) else None
                if isinstance(looked_up, ast.Attribute) and isinstance(looked_up.value, ast.Name) \
                        and looked_up.value.id == "self" and looked_up.attr in tables:
                    table = written(tables[looked_up.attr], {})
                    if found.setdefault(call.func.attr, {}).setdefault(parameter, table) != table:
                        raise ValueError(f"two tables give {call.func.attr} its {parameter}")
    return found


def managed_arn_format(trees: list[ast.Module]) -> str:
    """The ARN the translator's generator makes of the name of an AWS managed policy, {policy}, in the stack's
    partition."""
    generators = [method for tree in trees for owner, method in methods(tree)
                  if owner == ARN_CLASS and method.name == POLICY_ARN_METHOD]
    returned = [node.value for node in ast.walk(generators[0]) if isinstance(node, ast.Return)] \
        if len(generators) == 1 else []
    if len(returned) != 1 or not isinstance(returned[0], ast.JoinedStr):
        raise ValueError(f"{ARN_CLASS}.{POLICY_ARN_METHOD} makes an ARN some way this script does not read")
    parameter = generators[0].args.args[-1].arg
    parts = []
    for value in returned[0].values:
        if isinstance(value, ast.Constant):
            parts.append(value.value)
        elif isinstance(value, ast.FormattedValue) and ast.unparse(value.value) == f"{ARN_CLASS}.{PARTITION_METHOD}()":
            parts.append(PARTITION)
        elif isinstance(value, ast.FormattedValue) and isinstance(value.value, ast.Name) \
                and value.value.id == parameter:
            parts.append("{policy}")
        else:
            raise ValueError(f"{ARN_CLASS}.{POLICY_ARN_METHOD} writes {ast.unparse(value)} in an ARN")
    return "".join(parts)


def module_constant(trees: dict[str, ast.Module], path: str, node: ast.expr) -> Any:
    """The constant an expression is: itself, a list of constants, or a name a module assigns one to, its own or one it
    imports."""
    if isinstance(node, ast.Constant):
        return node.value
    if isinstance(node, (ast.List, ast.Tuple)):
        return [module_constant(trees, path, element) for element in node.elts]
    if isinstance(node, ast.Name):
        for statement in trees[path].body:
            if isinstance(statement, ast.Assign) and any(isinstance(target, ast.Name) and target.id == node.id
                                                         for target in statement.targets):
                return module_constant(trees, path, statement.value)
        for statement in trees[path].body:
            aliases = [alias for alias in statement.names if (alias.asname or alias.name) == node.id] \
                if isinstance(statement, ast.ImportFrom) and statement.module else []
            module = statement.module.replace(".", "/") + ".py" if aliases else None
            if module in trees:
                return module_constant(trees, module, ast.Name(id=aliases[0].name))
    raise ValueError(f"{path}: {ast.unparse(node)} is no constant this script reads")


def is_partition(method: ast.FunctionDef, node: ast.expr) -> bool:
    """Whether an expression is the stack's partition: the translator's call for it, or a name assigned it once."""
    if isinstance(node, ast.Name):
        values = assigned(method, node.id)
        node = values[0] if len(values) == 1 else node
    return ast.unparse(node) == f"{ARN_CLASS}.{PARTITION_METHOD}()"


def condition(trees: dict[str, ast.Module], path: str, method: ast.FunctionDef, test: ast.expr,
              negated: bool) -> list[dict]:
    """What a test deciding a managed policy asks, each part a condition: a property of the resource
    ({"Property": name}, false with "Not"), its value with the template's parameters resolved not being a constant
    ({"Property": name, "IsNot": value}), or the stack's partition being one of some ({"Partition": [...]})."""
    held = {"Not": True} if negated else {}
    if isinstance(test, ast.Attribute) and isinstance(test.value, ast.Name) and test.value.id == "self":
        return [{"Property": test.attr} | held]
    if isinstance(test, ast.BoolOp) and isinstance(test.op, ast.And) and not negated:
        return [part for value in test.values for part in condition(trees, path, method, value, False)]
    if isinstance(test, ast.Compare) and len(test.ops) == 1:
        operator, compared = test.ops[0], test.comparators[0]
        equal = isinstance(operator, (ast.Eq, ast.In))
        if not equal and not isinstance(operator, (ast.NotEq, ast.NotIn)):
            raise ValueError(f"{path} line {test.lineno}: {ast.unparse(test)} is no test this script reads")
        if is_partition(method, test.left):
            value = module_constant(trees, path, compared)
            return [{"Partition": value if isinstance(value, list) else [value]}
                    | ({"Not": True} if negated == equal else {})]
        resolved = assigned(method, test.left.id) if isinstance(test.left, ast.Name) else []
        read = resolved[0] if len(resolved) == 1 else None
        if isinstance(read, ast.Call) and isinstance(read.func, ast.Attribute) and read.func.attr == RESOLVED \
                and len(read.args) == 1 and isinstance(read.args[0], ast.Attribute) and negated == equal:
            return [{"Property": read.args[0].attr, "IsNot": module_constant(trees, path, compared)}]
    raise ValueError(f"{path} line {test.lineno}: {ast.unparse(test)} is no test of a managed policy this script "
                     "reads")


def policy_names(trees: dict[str, ast.Module], path: str, method: ast.FunctionDef,
                 argument: ast.expr) -> list[tuple[str, list[dict]]]:
    """Each name of an AWS managed policy an argument of the generator can be, with what decides it: a constant, or
    the value of a function of the translator's choosing one by its `if`s."""
    if isinstance(argument, ast.Constant) and isinstance(argument.value, str):
        return [(argument.value, [])]
    if isinstance(argument, ast.Name) and len(assigned(method, argument.id)) == 1:
        return policy_names(trees, path, method, assigned(method, argument.id)[0])
    found = imported(trees, path, argument.func.id) \
        if isinstance(argument, ast.Call) and isinstance(argument.func, ast.Name) else None
    if not found or not isinstance(found[1], ast.FunctionDef):
        raise ValueError(f"{path} line {argument.lineno}: {ast.unparse(argument)} is no policy name this script reads")
    names, before = [], []
    for statement in found[1].body:
        if isinstance(statement, ast.Return) and isinstance(statement.value, ast.Constant):
            return names + [(statement.value.value, before)]
        if isinstance(statement, ast.If) and not statement.orelse and len(statement.body) == 1 \
                and isinstance(statement.body[0], ast.Return) and isinstance(statement.body[0].value, ast.Constant):
            names.append((statement.body[0].value.value,
                          before + condition(trees, found[0], found[1], statement.test, False)))
            before = before + condition(trees, found[0], found[1], statement.test, True)
        elif not isinstance(statement, (ast.Assign, ast.Expr)):
            break
    raise ValueError(f"{found[1].name} chooses a policy name some way this script does not read")


def managed_policies(trees: dict[str, ast.Module], arn: str) -> tuple[dict[str, list], dict[str, list]]:
    """Each AWS managed policy a method of the translator's attaches, with what decides it, by the class and the
    method; an event's `get_policy_arn` by the event's type instead."""
    by_method: dict[str, list] = {}
    by_event: dict[str, list] = {}
    for path, tree in trees.items():
        for owner in classes(tree):
            event_type = next((node.value.value for node in owner.body if isinstance(node, ast.Assign)
                               and isinstance(node.value, ast.Constant) for target in node.targets
                               if isinstance(target, ast.Name) and target.id == "resource_type"), None)
            for method in (member for member in owner.body if isinstance(member, ast.FunctionDef)):
                parents = {child: node for node in ast.walk(method) for child in ast.iter_child_nodes(node)}
                entries = []
                for call in ast.walk(method):
                    if not (isinstance(call, ast.Call) and ast.unparse(call.func) == f"{ARN_CLASS}.{POLICY_ARN_METHOD}"
                            and len(call.args) == 1):
                        continue
                    guards, child = [], call
                    while child in parents:
                        node = parents[child]
                        unread = (ast.For, ast.While, ast.Try, ast.With, ast.Match, ast.BoolOp, ast.comprehension,
                                  ast.Lambda, ast.FunctionDef)
                        if isinstance(node, unread) and node is not method \
                                or isinstance(node, (ast.If, ast.IfExp)) and child is node.test:
                            raise ValueError(f"{path} line {call.lineno}: {owner.name}.{method.name} attaches a "
                                             f"managed policy under {type(node).__name__}, which this script does not "
                                             "read")
                        if isinstance(node, (ast.If, ast.IfExp)):
                            body = node.body if isinstance(node.body, list) else [node.body]
                            guards = condition(trees, path, method, node.test, child not in body) + guards
                        child = node
                    for name, decided in policy_names(trees, path, method, call.args[0]):
                        when = guards + decided
                        entries.append({"PolicyArn": arn.replace("{policy}", name)} | ({"When": when} if when else {}))
                if not entries:
                    continue
                if method.name == EVENT_POLICY_METHOD and event_type:
                    by_event[event_type] = entries
                else:
                    by_method[f"{owner.name}.{method.name}"] = entries
    return by_method, by_event


def read_translator(sources: dict[str, str]) -> dict[str, dict]:
    policies, destinations, permissions, events, queues, made_by = {}, {}, {}, {}, {}, {}
    trees = {path: ast.parse(source, path) for path, source in sorted(sources.items())}
    arn = arn_format(list(trees.values()))
    members = {parameter: member for tree in trees.values() for parameter, member in permission_members(tree).items()}
    if not members:
        raise ValueError(f"the translator's source changed: {EVENT_CLASS}._construct_permission assigns no parameter")
    for event in (event for path in trees for event in event_permissions(trees, path, members, arn)):
        if event[0] in events:
            raise ValueError(f"two classes give the permission of an event of type {event[0]}")
        events[event[0]] = event[1]
    for path, owner in ((path, owner) for path, tree in trees.items() for owner in classes(tree)):
        for method in (member for member in owner.body if isinstance(member, ast.FunctionDef)):
            if owner.name in (POLICIES_CLASS, QUEUE_POLICIES_CLASS):
                (policies if owner.name == POLICIES_CLASS else queues)[method.name] = role_policy(method)
                if owner.name == POLICIES_CLASS:
                    made_by[method.name] = method
                continue
            destinations.update(destination_policies(method))
            permission = function_permission(trees, path, owner, method, arn)
            if permission is not None:
                permissions[f"{owner.name}.{method.name}"] = permission
    unknown = sorted(set(destinations.values()) - set(policies))
    arguments = policy_arguments(trees, made_by)
    attached, event_attached = managed_policies(trees, managed_arn_format(list(trees.values())))
    read = (policies, destinations, permissions, events, queues, arguments, attached, event_attached)
    if not all(read) or unknown:
        raise ValueError("the translator's source changed: " + ", ".join(
            f"{len(found)} {field}" for field, found in zip(FIELDS, read)) + f", no policy for {unknown}")
    return {field: dict(sorted(found.items())) for field, found in zip(FIELDS, read)}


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
                    "makes it; the principal and each value of the one each event type gets, a value of the template "
                    "written as the translator writes it, ${name} for an event's property or logical id; each method "
                    "of SQSQueuePolicies; each table a class gives a role policy an argument from, by the policy "
                    "and its parameter; and each AWS managed policy a method attaches, by the method, or for a pull "
                    "event by its type, with the conditions deciding it.",
        },
        **read_translator(modules(read(archive))),
    }


def main(argv: list[str] | None = None, fetch: Callable[[str], bytes] = vendored_sources.fetch_bytes) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, sources, FIELDS, fetch, build,
                                "the SAM translator's source", None,
                                lambda built: ", ".join(f"{len(built[field])} {field}" for field in FIELDS))


if __name__ == "__main__":
    sys.exit(main())
