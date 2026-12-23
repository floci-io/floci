#!/usr/bin/env python3
"""Vendor the dead-letter error codes the EventBridge user guide lists, and the codes AWS's evaluation suite records a
rule's failed deliveries dead-lettered with, into tools/aws/sources/eventbridge-dead-letter-codes.json, a source of
the IAM tables.

The guide's page on dead-letter queues lists the codes under the ERROR_CODE attribute of each message ("The following
is a sample of the error codes a DLQ can return"), FAILED_TO_ASSUME_ROLE and NO_PERMISSIONS among them, without saying
which failure each answers. AWS's evaluation suite, whose checks were each verified against real AWS, records it for
the deliveries its checks make fail, a target whose role trusts another service among them:

    bad_role = _create_role(ctx, f"sim2real-xsvc-iam3-bad-{suffix}", "lambda.amazonaws.com", [...])
    bad_target = _make_rule(ctx, bus, bad_rule, pattern, {**target, "Arn": bad_sm, "RoleArn": bad_role})
    _differential_rounds(ctx, bus, source, dlq_url, good, bad, expected_bad_code="FAILED_TO_ASSUME_ROLE", ...)

    https://docs.aws.amazon.com/eventbridge/latest/userguide/eb-rule-dlq.html
    https://github.com/aws/aws-emulator-evaluation-suite/tree/main/behavioral (CC0-1.0)

This script reads the guide's codes, and each check of the suite that puts a rule's targets, never running one: the
codes of the guide's it compares the ERROR_CODE a dead-lettered message carries with for equality, and the service
principals the trust policy names of each role it gives a target as its RoleArn. A value is read through the names
the check and its functions bind, dicts and lists, `json.dumps`, and the check's own functions, a parameter as the
value each call passes it or its default. A role whose trust policy is not read so is recorded as null. Nothing in
the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_eventbridge_dead_letter_codes.py           # rewrite the vendored file from the sources
    python3 tools/aws/fetch_eventbridge_dead_letter_codes.py --verify  # online: the file still says what they do
"""
from __future__ import annotations

import ast
import sys
from datetime import datetime, timezone
from pathlib import Path
from typing import Callable

import vendored_sources
from fetch_access_denied_forms import ARCHIVE, SUITE, checks, fetch_archive
from fetch_eventbridge_rule_target_permissions import CODE_RE, GUIDE, fetch_url

DEAD_LETTERS = GUIDE + "eb-rule-dlq.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/eventbridge-dead-letter-codes.json"
FIELDS = ("codes", "observations")
# The attribute of a dead-lettered message the page lists the codes under, and the one a check reads them from.
ATTRIBUTE = "ERROR_CODE"
# The call a check puts a rule's targets with, and the member of a target naming its role.
PUT_TARGETS = "put_targets"
ROLE_MEMBER = "RoleArn"
# How deep a check's own functions are read into one another.
MAX_DEPTH = 8


def codes(page: str) -> list[str]:
    """The error codes the page lists under the ATTRIBUTE of a dead-lettered message."""
    start = page.find(f'<code class="code">{ATTRIBUTE}</code>')
    listing = page.find('<ul class="itemizedlist">', start) if start >= 0 else -1
    end = page.find("</ul>", listing) if listing >= 0 else -1
    found = CODE_RE.findall(page[listing:end]) if end >= 0 else []
    if not found or not all(code.replace("_", "").isupper() for code in found):
        raise ValueError(f"{DEAD_LETTERS} lists no error codes under {ATTRIBUTE}: its layout changed")
    return found


class Unread:
    """A value the reading does not follow."""


UNREAD = Unread()


class Role:
    """A role a check makes, by the service principals its trust policy names, None when the policy is not read."""

    def __init__(self, trusts: frozenset[str] | None):
        self.trusts = trusts


def trusted(document) -> frozenset[str] | None:
    """The service principals a trust policy names, None when any part of it is not read."""
    if not isinstance(document, dict):
        return None
    statements = document.get("Statement")
    statements = statements if isinstance(statements, list) else [statements]
    services: set[str] = set()
    for statement in statements:
        if not isinstance(statement, dict) or not isinstance(statement.get("Principal"), dict):
            return None
        service = statement["Principal"].get("Service", [])
        for each in service if isinstance(service, list) else [service]:
            if not isinstance(each, str):
                return None
            services.add(each)
    return frozenset(services)


class Check:
    """What a check's source compares the ERROR_CODE of a dead-lettered message with, and the roles it gives targets."""

    def __init__(self, source: str):
        tree = ast.parse(source)
        self.functions = {node.name: node for node in tree.body if isinstance(node, ast.FunctionDef)}
        self.reading = {target.id for node in ast.walk(tree) if isinstance(node, ast.Assign)
                        for target in node.targets if isinstance(target, ast.Name)
                        and any(isinstance(each, ast.Constant) and each.value == ATTRIBUTE
                                for each in ast.walk(node.value))}
        self.compared: set[str] = set()
        self.roles: list[Role] = []
        self.depth = 0
        self.module: dict = {}
        self.run([node for node in tree.body if isinstance(node, ast.Assign)], self.module)
        if "run" in self.functions:
            self.run(self.functions["run"].body, {"ctx": UNREAD})

    def value(self, node: ast.AST, bound: dict):
        if isinstance(node, ast.Constant):
            return node.value
        if isinstance(node, ast.Name):
            return bound[node.id] if node.id in bound else self.module.get(node.id, UNREAD)
        if isinstance(node, ast.Dict):
            built = {}
            for key, value in zip(node.keys, node.values):
                if key is None:
                    spread = self.value(value, bound)
                    if isinstance(spread, dict):
                        built.update(spread)
                elif isinstance(name := self.value(key, bound), str):
                    built[name] = self.value(value, bound)
            return built
        if isinstance(node, (ast.List, ast.Tuple)):
            return [self.value(each, bound) for each in node.elts]
        if isinstance(node, ast.Subscript):
            return self.item(self.value(node.value, bound), self.value(node.slice, bound))
        if isinstance(node, ast.Call):
            return self.call(node, bound)
        return UNREAD

    @staticmethod
    def item(container, key):
        if isinstance(container, Role):
            return container
        if isinstance(container, dict) and isinstance(key, str):
            return container.get(key, UNREAD)
        if isinstance(container, list) and isinstance(key, int) and -len(container) <= key < len(container):
            return container[key]
        return UNREAD

    def call(self, node: ast.Call, bound: dict):
        name = node.func.attr if isinstance(node.func, ast.Attribute) else getattr(node.func, "id", None)
        if name == "dumps" and node.args:
            return self.value(node.args[0], bound)
        if name == "create_role":
            policies = [keyword.value for keyword in node.keywords if keyword.arg == "AssumeRolePolicyDocument"]
            return Role(trusted(self.value(policies[0], bound))) if policies else UNREAD
        if isinstance(node.func, ast.Name) and name in self.functions and self.depth < MAX_DEPTH:
            return self.inline(self.functions[name], node, bound)
        return UNREAD

    def inline(self, function: ast.FunctionDef, node: ast.Call, bound: dict):
        positional = [argument.arg for argument in function.args.args]
        keyword_only = [argument.arg for argument in function.args.kwonlyargs]
        given = dict(zip(positional, (self.value(argument, bound) for argument in node.args)))
        given.update((keyword.arg, self.value(keyword.value, bound)) for keyword in node.keywords
                     if keyword.arg in positional or keyword.arg in keyword_only)
        defaults = function.args.defaults
        for name, default in zip(positional[len(positional) - len(defaults):], defaults):
            given.setdefault(name, self.value(default, bound))
        for name, default in zip(keyword_only, function.args.kw_defaults):
            if default is not None:
                given.setdefault(name, self.value(default, bound))
        self.depth += 1
        try:
            return self.run(function.body, given)
        finally:
            self.depth -= 1

    def run(self, statements: list[ast.stmt], bound: dict):
        """Reads `statements` with the names `bound`, binding the ones they assign; what the last return gives."""
        returned = UNREAD
        for statement in statements:
            self.note(statement, bound)
            if isinstance(statement, ast.Assign):
                value = self.value(statement.value, bound)
                for target in statement.targets:
                    self.bind(target, value, bound)
            elif isinstance(statement, ast.Expr):
                self.value(statement.value, bound)
            elif isinstance(statement, ast.Return) and statement.value is not None:
                returned = self.value(statement.value, bound)
            else:
                inner = [each for field in ("body", "orelse", "finalbody") for each in getattr(statement, field, [])]
                inner += [each for handler in getattr(statement, "handlers", []) for each in handler.body]
                if inner and not isinstance(statement, (ast.FunctionDef, ast.ClassDef)):
                    found = self.run(inner, bound)
                    returned = found if found is not UNREAD else returned
        return returned

    def bind(self, target: ast.expr, value, bound: dict) -> None:
        if isinstance(target, ast.Name):
            bound[target.id] = value
        elif isinstance(target, (ast.Tuple, ast.List)):
            for index, each in enumerate(target.elts):
                self.bind(each, value[index] if isinstance(value, list) and index < len(value) else UNREAD, bound)

    def note(self, statement: ast.stmt, bound: dict) -> None:
        """The comparisons with an ERROR_CODE and the targets' roles `statement` holds, functions it defines too."""
        for node in ast.walk(statement):
            if isinstance(node, ast.Compare) and len(node.ops) == 1 and isinstance(node.ops[0], ast.Eq):
                sides = (node.left, node.comparators[0])
                if any(self.reads_code(side) for side in sides):
                    self.compared.update(value for side in sides
                                         if isinstance(value := self.value(side, bound), str))
            elif isinstance(node, ast.Dict) and any(isinstance(key, ast.Constant) and key.value == ROLE_MEMBER
                                                    for key in node.keys):
                role = self.value(node, bound).get(ROLE_MEMBER)
                if isinstance(role, Role):
                    self.roles.append(role)

    def reads_code(self, node: ast.AST) -> bool:
        return any(isinstance(each, ast.Constant) and each.value == ATTRIBUTE
                   or isinstance(each, ast.Name) and each.id in self.reading for each in ast.walk(node))

    def observation(self) -> dict:
        trusts = {None if role.trusts is None else tuple(sorted(role.trusts)) for role in self.roles}
        return {"compared": sorted(self.compared),
                "targetRoles": [None if each is None else list(each)
                                for each in sorted(trusts, key=lambda each: (each is None, each or ()))]}


def puts_targets(source: str) -> bool:
    return PUT_TARGETS in source and ATTRIBUTE in source


def read_suite(fetch_archive: Callable[[str], bytes]) -> dict:
    """The suite's commit, and what each of its checks putting a rule's targets compares and gives targets, by path."""
    commit, sources = checks(fetch_archive(ARCHIVE), lambda batch: map(puts_targets, batch))
    return {"commit": commit, "checks": {path: Check(source).observation() for path, source in sorted(sources.items())}}


def observations(listed: list[str], suite: dict) -> list[dict]:
    """Each check comparing a code of `listed` or giving a target a role, with the codes it compares."""
    found = []
    for path, read in suite["checks"].items():
        compared = [code for code in read["compared"] if code in listed]
        if compared or read["targetRoles"]:
            found.append({"check": path, "codes": compared, "targetRoles": read["targetRoles"]})
    if not any(each["codes"] for each in found):
        raise ValueError(f"no check of {SUITE} compares a dead-lettered message's {ATTRIBUTE} with a code "
                         f"{DEAD_LETTERS} lists: the suite or its checks changed")
    return found


def build(pages: Callable[[str], object]) -> dict:
    listed = codes(pages(DEAD_LETTERS))
    suite = pages(ARCHIVE)
    return {
        "_source": {
            "page": DEAD_LETTERS,
            "suite": SUITE,
            "commit": suite["commit"],
            "license": "CC0-1.0 (the suite)",
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": f"`codes`: the error codes the page lists under a dead-lettered message's {ATTRIBUTE}. "
                    f"`observations`: each check of the suite putting a rule's targets that compares a dead-lettered "
                    f"message's {ATTRIBUTE} with one of them, or gives a target a role, with those codes and the "
                    f"service principals each such role's trust policy names (null where it is not read).",
        },
        "codes": listed,
        "observations": observations(listed, suite),
    }


def sources(fetch: Callable[[str], str], fetch_archive: Callable[[str], bytes] = fetch_archive) -> dict:
    return {DEAD_LETTERS: fetch(DEAD_LETTERS), ARCHIVE: read_suite(fetch_archive)}


def stale(vendored: dict, fetch: Callable[[str], str] = fetch_url,
          fetch_archive: Callable[[str], bytes] = fetch_archive) -> bool:
    """Whether the page and the suite now give something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(sources(fetch, fetch_archive).__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url, fetch_archive=fetch_archive) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, lambda read: sources(read, fetch_archive), FIELDS,
                                fetch, build, "the EventBridge user guide and AWS's evaluation suite",
                                "iam-authorized-actions-sync",
                                lambda built: f"{len(built['codes'])} codes, {len(built['observations'])} checks")


if __name__ == "__main__":
    sys.exit(main())
