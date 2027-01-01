#!/usr/bin/env python3
"""Vendor what IAM answers a policy document naming a principal it refuses, as AWS's evaluation suite records it, into
src/main/resources/aws/iam-principal-refusals.json, which IamPrincipalRefusals reads.

Botocore models the error, not its message: CreateRole and UpdateAssumeRolePolicy both declare
MalformedPolicyDocumentException, "The request was rejected because the policy document was malformed." AWS's
evaluation suite, whose checks were each verified against real AWS, records the message, naming the principal refused:

    "Principal":{"AWS":"arn:aws:iam::{{account}}:user/{{ghost_user}}"} ... "status": 400, "Code":
    "MalformedPolicyDocument", "Message": "Invalid principal in policy: \\"AWS\\":\\"arn:aws:iam::{{account}}:user/
    {{ghost_user}}\\""

    https://github.com/aws/aws-emulator-evaluation-suite/tree/main/wire/iam (CC0-1.0)

    assert ghost_message == f'Invalid principal in policy: "AWS":"{ghost_arn}"', (
        f"the refusal must name the unresolvable principal verbatim, got {ghost_message!r}"
    )

    https://github.com/aws/aws-emulator-evaluation-suite/tree/main/behavioral (CC0-1.0)

This script reads every recording and every check of the suite's archive that writes a principal, never running one.
Of a recording it copies each step calling an operation of botocore's IAM model that AWS refused with a message naming,
once, a principal a policy document of the request names, and the principal type it sits under, as the document writes
it or in capitals, and nothing else the recording binds: a value alone can be in a message by coincidence, as the
wildcard is in "Invalid Entity Arn: * does not clearly define entity type and name.", which names the resource a
simulation defaults to. Of a check it copies each refusal it asserts of a call of an IAM client's method: the message
an f-string formats with one name, the document the call is handed naming that name under a principal type the
message names too, and the code the check compares the same answer with. Each is copied as the operation, the
principal type, the code and the message, the principal written `{principal}`: by code, the status botocore's IAM model
gives its error, and by operation and principal type the message, the elements of the policy grammar's principal block
the documents name the principal under, and the recordings and checks giving it. An
operation given two messages for one principal type, an answer whose status is not the model's, or no refusal at all,
is refused, so a suite reworded loses nothing unseen. A document names its principals under the elements of the
policy grammar's principal block, which tools/aws/sources/iam-principal-types.json vendors.
"""

from __future__ import annotations

import ast
import io
import json
import re
import sys
import tarfile
from concurrent.futures import ProcessPoolExecutor
from datetime import datetime, timezone
from functools import partial
from pathlib import Path
from typing import Callable, Iterable

from botocore import xform_name

import fetch_access_denied_forms as forms
import vendored_sources
from fetch_sts_policy_arn_answers import Calls
from regen_partitions import resolve_botocore_data
from regen_query_services import latest_model_dir
from request_shapes import errors_from, load_model

SUITE = "https://github.com/aws/aws-emulator-evaluation-suite"
ARCHIVE = forms.ARCHIVE
CHECKS = "behavioral/"
RECORDINGS = "wire/"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "src/main/resources/aws/iam-principal-refusals.json"
FIELDS = ("refusals",)

SERVICE = "iam"
PLACEHOLDER = "{principal}"
# What a document names its statements and its principals under, the latter written in every file worth reading: the
# elements of the policy grammar's statement and principal blocks, as fetch_iam_principal_types.py vendors them.
PRINCIPAL_TYPES = REPO_ROOT / "tools/aws/sources/iam-principal-types.json"
BLOCKS = json.loads(PRINCIPAL_TYPES.read_text(encoding="utf-8"))["blocks"]
(STATEMENT,) = BLOCKS["statement"]["elements"]
PRINCIPAL_ELEMENTS = tuple(BLOCKS["principal"]["elements"])
BINDING_RE = re.compile(r"\{\{[a-z0-9_]+\}\}")


def principals(document) -> list[tuple[str, str, str]]:
    """Each principal a policy document names, by the element and the principal type it sits under, in document
    order."""
    statements = document.get(STATEMENT) if isinstance(document, dict) else None
    found = []
    for statement in statements if isinstance(statements, list) else [statements]:
        for element in PRINCIPAL_ELEMENTS:
            named = statement.get(element) if isinstance(statement, dict) else None
            if not isinstance(named, dict):
                continue
            for kind, values in named.items():
                found.extend((element, kind, value) for value in (values if isinstance(values, list) else [values])
                             if isinstance(value, str) and value)
    return found


def documents(body) -> list[dict]:
    """Each policy document a Query request body carries, as JSON text in one of its members."""
    found = []
    for value in (body.values() if isinstance(body, dict) else []):
        try:
            parsed = json.loads(value) if isinstance(value, str) else None
        except ValueError:
            continue
        if isinstance(parsed, dict) and STATEMENT in parsed:
            found.append(parsed)
    return found


def names(message: str, kind: str, value: str) -> bool:
    """Whether the message names the principal once and the principal type it sits under, as the document writes the
    type or in capitals, beside it: a value alone, the wildcard among them, can be in a message by coincidence."""
    return message.count(value) == 1 and typed(message.replace(value, PLACEHOLDER), kind)


def typed(template: str, kind: str) -> bool:
    """Whether a message, its principal written `{principal}`, names the principal type, as written or in capitals."""
    return kind in template or kind.upper() in template


def named(message: str, body) -> tuple[str, str, str] | None:
    """The element, the principal type and the message, the principal it names written `{principal}`, of a refusal
    naming a principal the request's documents name, and its type, and nothing else the recording binds; none for any
    other message."""
    candidates = [(element, kind, value) for document in documents(body)
                  for element, kind, value in principals(document) if names(message, kind, value)]
    if not candidates:
        return None
    element, kind, value = max(candidates, key=lambda candidate: len(candidate[2]))
    template = message.replace(value, PLACEHOLDER)
    return None if BINDING_RE.search(template) else (element, kind, template)


def recording(path: str, text: str, model: dict) -> list[dict]:
    """Each refusal of an IAM operation the recording holds naming a principal of the request's documents."""
    found = []
    for step in json.loads(text).get("steps", []):
        operation = step.get("operation")
        if step.get("service") != SERVICE or operation not in model["operations"]:
            continue
        output = step.get("output", {})
        body = output.get("body")
        error = body.get("ErrorResponse", {}).get("Error") if isinstance(body, dict) else None
        if not isinstance(error, dict) or not isinstance(error.get("Message"), str):
            continue
        message = named(error["Message"], step.get("input", {}).get("body"))
        if message is not None:
            found.append({"operation": operation, "element": message[0], "kind": message[1], "code": error.get("Code"),
                          "status": int(output.get("status")), "message": message[2], "source": path})
    return found


def principal_kinds(reading: Calls, call: ast.Call, name: str) -> set[tuple[str, str]]:
    """The elements and principal types the documents the call is handed name `name` under."""
    kinds = set()
    for keyword in call.keywords:
        handed = reading.values(keyword.value) if isinstance(keyword.value, ast.Name) else [keyword.value]
        for node in (inner for value in handed for inner in ast.walk(value)):
            if not isinstance(node, ast.Dict):
                continue
            for key, value in zip(node.keys, node.values):
                if not (isinstance(key, ast.Constant) and key.value in PRINCIPAL_ELEMENTS
                        and isinstance(value, ast.Dict)):
                    continue
                for kind, values in zip(value.keys, value.values):
                    if isinstance(kind, ast.Constant) and isinstance(kind.value, str) and any(
                            isinstance(held, ast.Name) and held.id == name for held in ast.walk(values)):
                        kinds.add((key.value, kind.value))
    return kinds


def formatted(node: ast.AST) -> tuple[str, str] | None:
    """The name an f-string formats in, alone, and the f-string with it written `{principal}`."""
    if not isinstance(node, ast.JoinedStr):
        return None
    names = [part.value.id for part in node.values
             if isinstance(part, ast.FormattedValue) and isinstance(part.value, ast.Name) and part.conversion == -1
             and part.format_spec is None]
    texts = [part for part in node.values if isinstance(part, ast.Constant)]
    if len(names) != 1 or len(names) + len(texts) != len(node.values):
        return None
    return names[0], "".join(part.value if isinstance(part, ast.Constant) else PLACEHOLDER for part in node.values)


def may_refuse(tree: ast.Module, codes: set[str]) -> bool:
    """Whether a check's tree holds what a refusal `check` copies needs: a code of `codes`, and an f-string formatting
    one name in whose text holds, as written or in capitals, a principal type the check writes under an element of the
    policy grammar's principal block. Reading a check whole takes long, and few of the suite's hold both."""
    templates, kinds, coded = [], set(), False
    for node in ast.walk(tree):
        if isinstance(node, ast.Dict):
            kinds.update(kind.value for key, value in zip(node.keys, node.values)
                         if isinstance(key, ast.Constant) and key.value in PRINCIPAL_ELEMENTS
                         and isinstance(value, ast.Dict)
                         for kind in value.keys if isinstance(kind, ast.Constant) and isinstance(kind.value, str))
        elif isinstance(node, ast.Constant):
            coded = coded or node.value in codes
        elif (message := formatted(node)) is not None:
            templates.append(message[1])
    return coded and any(typed(template, kind) for template in templates for kind in kinds)


def check(path: str, source: str, methods: dict[str, str], codes: set[str]) -> list[dict]:
    """Each refusal the check asserts of an IAM call whose message names a principal of the document it is handed."""
    if not may_refuse(ast.parse(source), codes):
        return []
    reading = Calls(source, {SERVICE: set(methods)})
    compared: dict[int, tuple[ast.Call, set[str], set[tuple[str, str]]]] = {}
    for node in ast.walk(reading.tree):
        if id(node) in reading.docstrings or isinstance(reading.parents.get(id(node)), ast.JoinedStr):
            continue
        message = formatted(node)
        code = node.value if isinstance(node, ast.Constant) and node.value in codes else None
        if message is None and code is None:
            continue
        for comparison in reading.comparisons(node):
            for call in reading.answering(comparison):
                _, answered, messages = compared.setdefault(id(call), (call, set(), set()))
                if message is not None:
                    messages.add(message)
                else:
                    answered.add(code)
    found = []
    for call, answered, messages in compared.values():
        if len(answered) != 1 or len(messages) != 1:
            continue
        name, template = next(iter(messages))
        kinds = principal_kinds(reading, call, name)
        if len(kinds) == 1 and typed(template, next(iter(kinds))[1]):
            element, kind = next(iter(kinds))
            found.append({"operation": methods[call.func.attr], "element": element, "kind": kind,
                          "code": next(iter(answered)), "message": template, "source": path})
    return found


def read_suite(archive: bytes) -> tuple[str, dict[str, str]]:
    """The commit the archive holds, and the text of each of its checks and recordings writing a principal, by path."""
    read: dict[str, str] = {}
    with tarfile.open(fileobj=io.BytesIO(archive), mode="r|gz") as tar:
        for entry in tar:
            path = entry.name.split("/", 1)[1] if "/" in entry.name else ""
            wanted = (path.startswith(CHECKS) and path.endswith(".py")
                      or path.startswith(RECORDINGS) and path.endswith(".json"))
            if not entry.isfile() or not wanted:
                continue
            text = tar.extractfile(entry).read().decode("utf-8", "replace")
            if any(element in text for element in PRINCIPAL_ELEMENTS):
                read[path] = text
        commit = tar.pax_headers.get("comment")
    if not commit or not re.fullmatch(r"[0-9a-f]{40}", commit):
        raise ValueError("the suite's archive names no commit")
    return commit, read


def iam_model() -> tuple[dict, str]:
    data, provenance = resolve_botocore_data(None)
    return load_model(data, latest_model_dir(data, SERVICE)), provenance


def build(read: Callable[[str], object], model: dict | None = None, provenance: str | None = None,
          checking: Callable[..., Iterable[list[dict]]] = map) -> dict:
    """The refusals the suite records: `checking` maps a function over the paths and texts of its checks, in order
    (`map`, by default)."""
    if model is None:
        model, provenance = iam_model()
    commit, sources = read(ARCHIVE)
    shapes = errors_from(model)
    methods = {xform_name(operation): operation for operation in model["operations"]}
    paths = [path for path in sorted(sources) if not path.startswith(RECORDINGS)]
    checked = dict(zip(paths, checking(partial(check, methods=methods, codes=set(shapes)), paths,
                                       [sources[path] for path in paths])))
    found = []
    for path, text in sorted(sources.items()):
        found.extend(recording(path, text, model) if path.startswith(RECORDINGS) else checked[path])
    refusals: dict[str, dict] = {}
    for answer in found:
        shape = shapes.get(answer["code"])
        if shape is None:
            raise ValueError(f"{answer['source']} records the code {answer['code']}, no error of botocore's IAM model")
        status = model["shapes"][shape]["error"]["httpStatusCode"]
        if answer.get("status", status) != status:
            raise ValueError(f"{answer['source']} records {answer['code']} with the status {answer['status']}, where "
                             f"botocore's IAM model gives {status}")
        refusal = refusals.setdefault(answer["code"], {"shape": shape, "status": status, "messages": {}})
        entry = refusal["messages"].setdefault(answer["operation"], {}).setdefault(
            answer["kind"], {"message": answer["message"], "elements": [], "sources": []})
        if entry["message"] != answer["message"]:
            raise ValueError(f"the suite records two messages of {answer['operation']} refusing a principal of type "
                             f"{answer['kind']}: {entry['message']!r} and {answer['message']!r}")
        link = SUITE + "/blob/" + commit + "/" + answer["source"]
        if link not in entry["sources"]:
            entry["sources"].append(link)
        if answer["element"] not in entry["elements"]:
            entry["elements"] = sorted([*entry["elements"], answer["element"]])
    if not refusals:
        raise ValueError("the suite records no refusal of a principal: the suite changed")
    for refusal in refusals.values():
        refusal["messages"] = {operation: dict(sorted(kinds.items()))
                               for operation, kinds in sorted(refusal["messages"].items())}
    return {
        "_source": {
            "suite": SUITE,
            "commit": commit,
            "license": "CC0-1.0 (the suite)",
            "botocore": provenance,
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "`refusals`: by code, each refusal AWS's evaluation suite records of an IAM operation whose "
                    "message names a principal of the policy document the request carries, and its type: the error "
                    "shape and status "
                    "botocore's IAM model gives the code, and by operation and principal type the message, the "
                    "principal written {principal}, with the elements of the policy grammar's principal block the "
                    "documents name it under and the recordings and checks giving it.",
        },
        "refusals": dict(sorted(refusals.items())),
    }


def sources(fetch_archive: Callable[[str], bytes]) -> dict:
    return {ARCHIVE: read_suite(fetch_archive(ARCHIVE))}


def main(argv: list[str] | None = None, fetch=vendored_sources.fetch_url, fetch_archive=forms.fetch_archive) -> int:
    model, provenance = iam_model()
    # Parsing every check is the long part of a read: the suite holds tens of thousands.
    with ProcessPoolExecutor(max_workers=forms.FETCH_WORKERS) as pool:
        def checking(function: Callable[..., list[dict]], *lists: list[str]) -> Iterable[list[dict]]:
            return pool.map(function, *lists, chunksize=32)

        return vendored_sources.run(argv, __doc__, __file__, OUTPUT, lambda _: sources(fetch_archive), FIELDS, fetch,
                                    lambda read: build(read, model, provenance, checking), "AWS's evaluation suite",
                                    None,
                                    lambda built: f"{sum(len(each['messages']) for each in built['refusals'].values())}"
                                                  f" operations refusing a principal")


if __name__ == "__main__":
    sys.exit(main())
