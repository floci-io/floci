#!/usr/bin/env python3
"""Vendor the size the Amazon S3 user guide limits each kind of policy to, what S3 answers a policy past it, as AWS's
evaluation suite records it, the detail S3 locates a refused statement with, as AWS's emulator and evaluation suite
record it, and every policy put the suite records, into src/main/resources/aws/s3-policy-refusals.json, which
S3PolicyRefusals reads.

Botocore and the Service Reference give no policy size: PutBucketPolicy's `Policy` is a string with no length. The
guide gives, on the page of each kind of policy, the size it is limited to:

    Bucket policies are limited to 20 KB in size.
    https://docs.aws.amazon.com/AmazonS3/latest/userguide/add-bucket-policy.html

    Access point policies are limited to 20 KB in size.
    https://docs.aws.amazon.com/AmazonS3/latest/userguide/access-points-restrictions-limitations-naming-rules.html

and AWS's evaluation suite, whose checks were each verified against real AWS, records what PutBucketPolicy answers a
policy past it:

    _MAX_BYTES = 20480
    _POLICY_TOO_LARGE = (
        "MalformedPolicy",
        f"Normalized policy document exceeds the maximum allowed size of {_MAX_BYTES} bytes",
    )
    got = _error(lambda: s3.put_bucket_policy(Bucket=bucket, Policy=oversized))
    assert got == _POLICY_TOO_LARGE, (...)

    https://github.com/aws/aws-emulator-evaluation-suite/tree/main/behavioral/s3 (CC0-1.0)

AWS's emulator records, from the wire traffic of real AWS it replays, the `<Detail>` S3 sends beside the message of a
bucket policy refused for a statement, naming where in the document the refusal is:

    AWS: 400 Code 'MalformedPolicy', Message 'Action does not apply to any resource(s) in statement', with <Detail>
    'Action "<action>" in Statement "<sid>"' where action and sid come from the submitted document.

    https://github.com/aws/aws-emulator/blob/main/issues/things-that-now-work/
    20261102T111455Z-s3-bucket-policy-plane-accepts-malformed-policies-and.md (CC0-1.0)

and AWS's evaluation suite records, as wire traffic ("A wire fidelity test, <name>.json, is a recorded exchange with
AWS: the requests a scenario sent, in setup, task and teardown steps, and AWS's answer to each", its README), what S3
and S3 Control answered each policy put of its recordings, the refusals of a statement carrying the detail that
locates them:

    "input": {"method": "PUT", "path": "/v20180820/accesspoint/{{ap}}/policy", "body": "<PutAccessPointPolicyRequest
      ...><Policy>{... "Action":"s3:NotARealAction" ...}</Policy></PutAccessPointPolicyRequest>"}
    "output": {"status": 400, "body": {"ErrorResponse": {"Error": {"Code": "MalformedPolicy",
      "Message": "Policy has invalid action", "Detail": "s3:NotARealAction"}, ...}}}

    "input": {"method": "PUT", "path": "/{{bucket}}?policy", "body": "{... "Principal": {"Service": "cloudfront"} ...}"}
    "output": {"status": 400, "body": {"Error": {"Code": "MalformedPolicy", "Message": "Invalid principal in policy",
      "Detail": "\"SERVICE\" : \"cloudfront\""}, ...}}

    https://github.com/aws/aws-emulator-evaluation-suite/tree/main/wire (CC0-1.0), each recording listed in
    https://github.com/aws/aws-emulator-evaluation-suite/blob/main/manifest.jsonl with the operations it calls

This script reads every page the guide's table of contents lists and copies each sentence saying what size a kind of
policy is limited to (`limits`): the kind, the size in KB, the sentences and the pages giving it. A kind is what a
sentence opening with it names, its first letter lower-cased ("Access point policies are limited to 20 KB in size."); a
sentence saying so after other words ("especially since bucket policies are limited to 20 KB in size.") is of the
longest such kind its words before "policies" end with. A sentence saying policies are limited in other words, or of no
kind a sentence opens with, is refused, as is a kind two sentences give two sizes, so a page reworded loses nothing
unseen. It reads the suite's checks of the size of a bucket policy, never running one, and copies each refusal a check
asserts whose message formats in a size the check defines (`refusals`): the operation, from the S3 client method the
check calls, named as botocore's S3 model names it; the code; the message, the size written `{limit}`; the size; and the
checks asserting it. A check asserting no such refusal is refused. It copies each detail the emulator's record gives AWS
sending (`details`): the status, the code, the message and the detail, each value it names from the submitted document
written as a placeholder (`{action}`, `{sid}`), and the operation the record is of, of S3. A record giving none, or
naming values its detail does not hold, is refused. It reads the suite's manifest and every recording it lists calling
an operation of botocore's S3 or S3 Control model whose input holds a policy (a string member `Policy`, at any depth),
and copies each step of such an operation (`answers`): the recording's test, the step's phase and index, the service and
the operation, the bucket or access point the request's path names by the model's URI (none for a URI naming neither),
the policy (the body where the model's input is the policy, a JSON value the recording holds written as JSON text, and
otherwise the `Policy` element of the body), the status and, for a refusal, the code, the message and the detail. A
value the recording pins is written in, any other value it binds (the account, the Region, a name it generated, an ARN
an earlier answer gave) stays as the recording writes it, `{{account}}`. Each detail an answer carries is a detail too,
of the service and the operation the answer is of, each value of the refused statement it holds written as a placeholder
named after the element holding it (`{action}`, `{resource}`, `{principal}`, and a principal's type `{principal_type}`),
in capitals where the detail holds the value in capitals (`{PRINCIPAL_TYPE}` for "SERVICE" of a "Service" principal). A
detail holding no value of the statement gives none (the stand-in S3 names a statement without a Sid by, "NO_ID-0",
being no value of it). Of a refusal two answers give a detail, a value capitals would not change ("AWS") is written as
the other answer writes it; where every answer giving it holds such a value, the case the service writes it in is not
recorded, and the detail names that value (`uncased`): it locates a refusal only by a value capitals would not change.
A manifest listing no recording, a recording putting no policy in a step of such an
operation, a detail holding a value twice or naming a value the statement does not hold, a refusal given two details,
or one whose answers tell the case of different values, is refused. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_s3_policy_refusals.py           # rewrite the vendored file from its sources
    python3 tools/aws/fetch_s3_policy_refusals.py --verify  # online: the file still says what they do
"""
from __future__ import annotations

import ast
import json
import re
import sys
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
from pathlib import Path
from xml.etree import ElementTree

import vendored_sources
from fetch_bedrock_reranking_permissions import Pages
from fetch_eks_conditions import fetch_url, text
from fetch_iam_slr_refusals import client_call, last_before, module_value, operations
from fetch_sns_source_keys import guide_pages
from regen_partitions import resolve_botocore_data
from request_shapes import load_model

GUIDE = "https://docs.aws.amazon.com/AmazonS3/latest/userguide/"
TOC_PAGE = GUIDE + "toc-contents.json"
SUITE = "https://github.com/aws/aws-emulator-evaluation-suite/tree/main/behavioral/s3"
RAW = "https://raw.githubusercontent.com/aws/aws-emulator-evaluation-suite/main/behavioral/s3/"
# The suite's checks of the size of a bucket policy: one past it, and one measured as the document normalized.
CHECKS = (
    "check_bucket_policy_over_twenty_kb_rejected.py",
    "check_bucket_policy_size_limit_ignores_whitespace_and_rejects_an_oversized_document.py",
)
# The emulator's record of what AWS sent for a bucket policy refused for a statement, read from its wire traffic.
RECORD = ("https://raw.githubusercontent.com/aws/aws-emulator/main/issues/things-that-now-work/"
          "20261102T111455Z-s3-bucket-policy-plane-accepts-malformed-policies-and.md")
# AWS's evaluation suite: its manifest, one row per test naming the operations it calls, and its recordings beside it.
SUITE_RAW = "https://raw.githubusercontent.com/aws/aws-emulator-evaluation-suite/main/"
MANIFEST = SUITE_RAW + "manifest.jsonl"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "src/main/resources/aws/s3-policy-refusals.json"
# What --verify compares, the file's date aside.
FIELDS = ("limits", "refusals", "details", "answers")
MODEL = Path("s3/2006-03-01")
CONTROL_MODEL = Path("s3control/2018-08-20")
# The member of an operation's input holding the policy it puts.
POLICY_MEMBER = "Policy"
CLIENT = "s3"

# A paragraph of a page, in its markup, and the sentences of its text.
PARAGRAPH_RE = re.compile(r"<p(?:\s[^>]*)?>(?P<body>.*?)</p>", re.S)
SENTENCE_SPLIT_RE = re.compile(r"(?<=\.)\s+(?=[A-Z])")
# A sentence saying what size a kind of policy is limited to, the words before "policies" naming the kind, alone where
# the sentence opens with it: "Bucket policies are limited to 20 KB in size.", "...; whereas, bucket policies are
# limited to 20 KB in size."
LIMIT_RE = re.compile(r"^(?P<before>\S.*?) policies are limited to (?P<size>\d+) KB in size\.$")
OPENING_KIND_RE = re.compile(r"^[A-Z][A-Za-z ]*$")
MENTION_RE = re.compile(r"\bpolicies are limited\b")
FETCH_WORKERS = 4
# What AWS sent, as the record words it, each value of the detail named in angle brackets.
DETAIL_RE = re.compile(r"AWS: (?P<status>\d{3}) Code '(?P<code>[A-Za-z]+)', Message '(?P<message>[^']+)', with "
                       r"<Detail> '(?P<detail>[^']+)' where (?P<named>[a-z]+(?: and [a-z]+)*) come from the "
                       r"submitted document\.")
DETAIL_MENTION_RE = re.compile(r"<Detail> '")
PLACEHOLDER_RE = re.compile(r"<(?P<name>[a-z]+)>")
# The operation a record is of, under its heading.
RECORD_OPERATION_RE = re.compile(r"^## Operation\n(?P<operation>[A-Za-z]+)$", re.M)
# A value the recording binds, written where it is used: {{account}}, {{resource_name}}.
BINDING_RE = re.compile(r"\{\{(?P<name>[a-z0-9_]+)\}\}")
# A placeholder of a detail, the name of the element whose value it is: {action}, {principal_type}.
PLACEHOLDER_NAME_RE = re.compile(r"\{(?P<name>[a-z_]+)\}")
# A label of a model's request URI: {name}, {Bucket+}.
URI_LABEL_RE = re.compile(r"\{(?P<name>[A-Za-z]+)\+?\}")


def sentences(page: str) -> list[str]:
    """The sentences of each paragraph of a page, as text."""
    return [sentence for paragraph in PARAGRAPH_RE.finditer(page)
            for sentence in SENTENCE_SPLIT_RE.split(text(paragraph.group("body"))) if sentence]


def page_limits(url: str, page: str) -> list[tuple[str, int, str]]:
    """The words before "policies", the size in KB and the sentence of each sentence of a page saying what size a kind
    of policy is limited to; a sentence saying policies are limited in other words is refused."""
    found = []
    for sentence in sentences(page):
        if not MENTION_RE.search(sentence):
            continue
        limit = LIMIT_RE.match(sentence)
        if limit is None:
            raise ValueError(f"{url} says policies are limited in words this does not read: {sentence}")
        found.append((limit.group("before"), int(limit.group("size")), sentence))
    return found


def lower_first(words: str) -> str:
    return words[0].lower() + words[1:]


def kind_of(before: str, opening: set[str]) -> str | None:
    """The kind the words before "policies" name: themselves where a sentence opens with them, and otherwise the longest
    kind a sentence opens with that they end with."""
    if OPENING_KIND_RE.match(before):
        return lower_first(before)
    ending = [kind for kind in opening if before.lower().endswith(" " + kind.lower())]
    return max(ending, key=len) if ending else None


def limits(fetch) -> list[dict]:
    """Each kind of policy a page of the guide gives the size of, with the size, the sentences and the pages."""
    said = [(url, limit) for url in guide_pages(fetch(TOC_PAGE), GUIDE) for limit in page_limits(url, fetch(url))]
    opening = {lower_first(before) for _, (before, _, _) in said if OPENING_KIND_RE.match(before)}
    kinds: dict[str, dict] = {}
    for url, (before, size, sentence) in said:
        kind = kind_of(before, opening)
        if kind is None:
            raise ValueError(f"{url} limits a kind of policy no sentence opens with: {sentence}")
        entry = kinds.setdefault(kind, {"kind": kind, "kilobytes": size, "sentences": [], "pages": []})
        if entry["kilobytes"] != size:
            raise ValueError(f"{' and '.join(entry['pages'])} and {url} limit {kind} policies to "
                             f"{entry['kilobytes']} and {size} KB")
        if sentence not in entry["sentences"]:
            entry["sentences"].append(sentence)
        if url not in entry["pages"]:
            entry["pages"].append(url)
    if not kinds:
        raise ValueError(f"no page {TOC_PAGE} lists says what size a policy is limited to: the guide changed")
    return [kinds[kind] for kind in sorted(kinds)]


def s3_clients(tree: ast.Module) -> set[str]:
    """The names the check binds an S3 client to: `s3 = ctx.client("s3")`."""
    names = set()
    for node in ast.walk(tree):
        if (isinstance(node, ast.Assign) and len(node.targets) == 1 and isinstance(node.targets[0], ast.Name)
                and isinstance(node.value, ast.Call) and isinstance(node.value.func, ast.Attribute)
                and node.value.func.attr == "client" and len(node.value.args) == 1
                and isinstance(node.value.args[0], ast.Constant) and node.value.args[0].value == CLIENT):
            names.add(node.targets[0].id)
    return names


def sizes_of(tree: ast.Module) -> dict[str, int]:
    """Each whole number the check defines at its top, by name: `_MAX_BYTES = 20480`."""
    return {node.targets[0].id: node.value.value for node in tree.body
            if isinstance(node, ast.Assign) and len(node.targets) == 1 and isinstance(node.targets[0], ast.Name)
            and isinstance(node.value, ast.Constant) and type(node.value.value) is int}


def sized_template(node: ast.AST, sizes: dict[str, int]) -> tuple[str, int] | None:
    """A message the check writes formatting in one size it defines, that size written `{limit}`, and the size; None
    for a message formatting in no such size or anything else."""
    if not isinstance(node, ast.JoinedStr):
        return None
    written, size = [], None
    for part in node.values:
        if isinstance(part, ast.Constant) and isinstance(part.value, str):
            if "{" in part.value or "}" in part.value:
                raise ValueError(f"a recorded message holds a brace, which the file's placeholder cannot carry: "
                                 f"{part.value!r}")
            written.append(part.value)
        elif (isinstance(part, ast.FormattedValue) and isinstance(part.value, ast.Name) and part.value.id in sizes
              and size is None and part.format_spec is None and part.conversion == -1):
            size = sizes[part.value.id]
            written.append("{limit}")
        else:
            return None
    return ("".join(written), size) if size is not None else None


def asserted_refusals(tree: ast.Module) -> list[dict]:
    """Each refusal the check asserts, of the call that answered it, whose message formats in a size it defines:

        got = _error(lambda: s3.<call>(Bucket=bucket, Policy=oversized))
        assert got == <a (code, message) the check defines>
    """
    clients, sizes = s3_clients(tree), sizes_of(tree)
    answers: dict[str, list[tuple[int, ast.Call]]] = {}
    for node in ast.walk(tree):
        if isinstance(node, ast.Assign) and len(node.targets) == 1 and isinstance(node.targets[0], ast.Name):
            call = client_call(node.value, clients)
            if call is not None:
                answers.setdefault(node.targets[0].id, []).append((node.lineno, call))
    refusals = []
    for node in ast.walk(tree):
        if not (isinstance(node, ast.Assert) and isinstance(node.test, ast.Compare)
                and isinstance(node.test.left, ast.Name) and len(node.test.ops) == 1
                and isinstance(node.test.ops[0], ast.Eq)):
            continue
        call = last_before(answers, node.test.left.id, node.lineno)
        expected = node.test.comparators[0]
        if isinstance(expected, ast.Name):
            expected = module_value(tree, expected.id)
        if (call is None or not isinstance(expected, ast.Tuple) or len(expected.elts) != 2
                or not isinstance(expected.elts[0], ast.Constant) or not isinstance(expected.elts[0].value, str)):
            continue
        sized = sized_template(expected.elts[1], sizes)
        if sized is not None:
            refusals.append({"call": call.func.attr, "code": expected.elts[0].value, "message": sized[0],
                             "limit": sized[1]})
    return refusals


def read_check(name: str, source: str) -> tuple[str, list[dict]]:
    """The check's name and each refusal it asserts of a policy past a size; a check asserting none is refused."""
    tree = ast.parse(source)
    check = ast.literal_eval(module_value(tree, "CHECK"))
    found = asserted_refusals(tree)
    if not found:
        raise ValueError(f"{name}: no refusal of a policy past a size found, so the check no longer reads as it did")
    return check, found


def refusals(fetch, model: dict) -> list[dict]:
    """Each refusal the checks assert of a policy past a size, once, with the checks asserting it."""
    named = operations(model)
    merged: dict[str, dict] = {}
    for name in CHECKS:
        check, found = read_check(name, fetch(RAW + name))
        for refusal in found:
            operation = named.get(refusal.pop("call").replace("_", ""))
            if operation is None:
                raise ValueError(f"{name}: botocore's S3 model has no operation the check calls")
            entry = {"operation": operation, **refusal}
            merged.setdefault(json.dumps(entry, sort_keys=True), {**entry, "checks": []})["checks"].append(check)
    found = sorted(merged.values(),
                   key=lambda entry: (entry["operation"], entry["code"], entry["message"], entry["limit"]))
    for entry in found:
        entry["checks"] = sorted(set(entry["checks"]))
    return found


def details(record: str, model: dict) -> list[dict]:
    """Each detail the record gives AWS sending, with the operation, status, code and message it sent it beside, each
    value it names from the submitted document written `{name}`; a record giving one in other words, or none, is
    refused."""
    operation = record_operation(record, model)
    found = []
    for line in record.splitlines():
        if not DETAIL_MENTION_RE.search(line):
            continue
        said = DETAIL_RE.search(line)
        if said is None:
            raise ValueError(f"{RECORD} gives a detail in words this does not read: {line}")
        named = said.group("named").split(" and ")
        held = PLACEHOLDER_RE.findall(said.group("detail"))
        if sorted(named) != sorted(held) or "{" in said.group("detail") or "}" in said.group("detail"):
            raise ValueError(f"{RECORD} names {named} from the document, and its detail holds {held}: {line}")
        detail = PLACEHOLDER_RE.sub(lambda value: "{" + value.group("name") + "}", said.group("detail"))
        found.append({"service": MODEL.parts[0], "operation": operation, "status": int(said.group("status")),
                      "code": said.group("code"), "message": said.group("message"), "detail": detail})
    if not found:
        raise ValueError(f"{RECORD} gives no detail AWS sent: the record changed")
    return found


def record_operation(record: str, model: dict) -> str:
    """The operation the record is of, as botocore's S3 model names it; a record naming none, or another, is refused."""
    said = RECORD_OPERATION_RE.search(record)
    if said is None or said.group("operation") not in model["operations"]:
        raise ValueError(f"{RECORD} is of no operation botocore's S3 model has")
    return said.group("operation")


def policy_of(body: str) -> str | None:
    """The text of the `Policy` element of a request body, empty for an empty element; none for a body without one."""
    try:
        root = ElementTree.fromstring(body)
    except ElementTree.ParseError:
        return None
    for element in root.iter():
        if element.tag.rsplit("}", 1)[-1] == "Policy":
            return element.text or ""
    return None


def labelled(path: str, operation: dict, recording: str) -> str | None:
    """The value of the label of the model's request URI of `operation` that `path` gives, none for a URI without one;
    a path the URI does not give is refused."""
    uri = operation["http"]["requestUri"].split("?", 1)[0]
    labels = URI_LABEL_RE.findall(uri)
    pattern = URI_LABEL_RE.sub("(?P<label>[^/]+)", re.escape(uri).replace(r"\{", "{").replace(r"\}", "}"))
    matched = re.fullmatch(pattern, path.split("?", 1)[0])
    if len(labels) > 1 or matched is None:
        raise ValueError(f"{recording} puts a policy at {path}, which is not the model's {uri}")
    return matched.group("label") if labels else None


def holds_policy(model: dict, shape: str, seen: frozenset = frozenset()) -> bool:
    """Whether the structure `shape` of `model` holds a string member named for the policy, at any depth."""
    members = model["shapes"][shape].get("members", {})
    for name, member in members.items():
        kind = model["shapes"][member["shape"]]["type"]
        if name == POLICY_MEMBER and kind == "string":
            return True
        if kind == "structure" and member["shape"] not in seen and holds_policy(model, member["shape"],
                                                                                   seen | {shape}):
            return True
    return False


def policy_operations(models: dict[str, dict]) -> set[tuple[str, str]]:
    """Each operation of each model, by the service the suite names it under, whose input holds a policy."""
    return {(service, name) for service, model in models.items() for name, operation in model["operations"].items()
            if "input" in operation and holds_policy(model, operation["input"]["shape"])}


def recordings(manifest: str, operations: set[tuple[str, str]]) -> list[str]:
    """The path of each of the suite's recordings the manifest says calls one of `operations`."""
    called = {f"{service}:{name}" for service, name in operations}
    found = sorted({row["path"] for row in map(json.loads, manifest.splitlines())
                    if row.get("kind") == "wire" and called & set(row.get("operations", []))})
    if not found:
        raise ValueError(f"{MANIFEST} lists no recording putting a policy: the manifest changed")
    return found


def put_policy(body, model: dict, operation: dict) -> str | None:
    """The policy a request body puts: the body itself where the model's input is the policy, a JSON value the recording
    holds written as JSON text, and otherwise the text of its `Policy` element."""
    if model["shapes"][operation["input"]["shape"]].get("payload") == POLICY_MEMBER:
        return body if isinstance(body, str) else json.dumps(body)
    return policy_of(body) if isinstance(body, str) else None


def refusal_of(body) -> dict | None:
    """The error an answer's body holds, as S3 (`Error`) or S3 Control (`ErrorResponse`) writes it."""
    if isinstance(body, str):
        try:
            body = json.loads(body)
        except ValueError:
            return None
    if not isinstance(body, dict):
        return None
    return body.get("Error") or body.get("ErrorResponse", {}).get("Error")


def answers(fetch, paths: list[str], models: dict[str, dict], operations: set[tuple[str, str]]) -> list[dict]:
    """Each policy put of each recording: the recording's test and step, the operation, the bucket or access point the
    path names, the policy, the status and, for a refusal, the code, the message and the detail, the values the
    recording pins written in."""
    found = []
    for path in paths:
        fixture = json.loads(fetch(SUITE_RAW + path))
        pinned = {binding["name"]: binding["pinned"] for binding in fixture.get("bindings", [])
                  if "pinned" in binding}

        def bound(text: str) -> str:
            for _ in range(len(pinned) + 1):
                written = BINDING_RE.sub(lambda used: pinned.get(used.group("name"), used.group(0)), text)
                if written == text:
                    return text
                text = written
            raise ValueError(f"{path} pins a value by itself")

        for step in fixture.get("steps", []):
            service, name = step.get("service"), step.get("operation")
            if (service, name) not in operations:
                continue
            operation = models[service]["operations"][name]
            request, output = step.get("input", {}), step.get("output", {})
            policy = put_policy(request.get("body"), models[service], operation)
            if policy is None:
                raise ValueError(f"{path} puts no policy in step {step.get('index')} of {name}")
            label = labelled(request.get("path", ""), operation, path)
            answer = {"id": f"{fixture['id']}#{step.get('phase')}#{step.get('index')}", "service": service,
                      "operation": name,
                      "name": bound(label) if label is not None else None, "policy": bound(policy),
                      "status": int(output.get("status"))}
            error = refusal_of(output.get("body"))
            if error is not None:
                answer.update({"code": error["Code"], "message": bound(error["Message"])})
                if "Detail" in error:
                    answer["detail"] = bound(error["Detail"])
            found.append(answer)
    if not found:
        raise ValueError(f"{MANIFEST} lists recordings putting no policy: the recordings changed")
    return found


def statement_values(policy: str) -> list[tuple[str, str]]:
    """Each text value of each statement of `policy`, named after its element lower-cased, the type of a principal
    `principal_type`."""
    statement = json.loads(policy)["Statement"]
    values = []
    for entry in statement if isinstance(statement, list) else [statement]:
        for element, value in entry.items():
            name = element.lower()
            if isinstance(value, dict):
                for key, held in value.items():
                    values.append((name + "_type", key))
                    values.extend((name, text) for text in (held if isinstance(held, list) else [held]))
            else:
                values.extend((name, text) for text in (value if isinstance(value, list) else [value]))
    return [(name, text) for name, text in values if isinstance(text, str) and text]


def located(answer: dict) -> tuple[dict, frozenset[str]] | None:
    """The detail `answer` carries, each value of the refused statement it holds written `{name}`, or `{NAME}` where it
    holds the value in capitals, beside the names of the values it holds that capitals would not change; none for a
    detail holding no value of the statement."""
    detail = answer["detail"]
    template = detail
    written: dict[str, str] = {}
    placeholders: dict[str, str] = {}
    loose = set()
    for name, value in sorted(statement_values(answer["policy"]), key=lambda named: -len(named[1])):
        form = value if value in template else value.upper() if value.upper() in template else None
        if form is None or written.get(name) == form:
            continue
        if template.count(form) != 1 or name in written:
            raise ValueError(f"{answer['id']} gives the detail {detail!r}, holding a value of the statement twice")
        placeholder = name if form == value else name.upper()
        template = template.replace(form, "{" + placeholder + "}")
        written[name] = form
        placeholders[placeholder] = form
        if form == value == value.upper():
            loose.add(name)
    if BINDING_RE.search(template):
        raise ValueError(f"{answer['id']} gives the detail {detail!r}, naming a value the statement does not hold")
    if not written:
        return None
    rebuilt = template
    for placeholder, form in placeholders.items():
        rebuilt = rebuilt.replace("{" + placeholder + "}", form)
    if rebuilt != detail:
        raise ValueError(f"{answer['id']} gives the detail {detail!r}, which its values do not write back")
    return ({"service": answer["service"], "operation": answer["operation"], "status": answer["status"],
             "code": answer["code"], "message": answer["message"], "detail": template}, frozenset(loose))


def capitalised(detail: str, loose: frozenset[str]) -> str:
    """`detail`, each placeholder of `loose` written in capitals."""
    return PLACEHOLDER_NAME_RE.sub(
        lambda found: "{" + found.group("name").upper() + "}" if found.group("name") in loose else found.group(0),
        detail)


def all_details(record: list[dict], answered: list[dict]) -> list[dict]:
    """The record's details and those the answers carry, one per service, operation, code and message: of a refusal
    given in two, the one writing a value capitals would not change as the other writes it, and of one every answer
    gives holding such a value, the detail naming those values `uncased`; one given two different details, or answers
    telling the case of different values, is refused."""
    given: dict[tuple, list[tuple[dict, frozenset[str]]]] = {}
    found = [(entry, frozenset()) for entry in record]
    found += [entry for entry in map(located, (answer for answer in answered if "detail" in answer)) if entry]
    for entry, loose in found:
        given.setdefault((entry["service"], entry["operation"], entry["code"], entry["message"]), []).append(
            (entry, loose))
    details = []
    for (_, operation, _, message), entries in given.items():
        firm = {entry["detail"] for entry, loose in entries if not loose}
        if len({(entry["status"], capitalised(entry["detail"], loose)) for entry, loose in entries}) != 1 \
                or len(firm) > 1:
            raise ValueError(f"{message} of {operation} is given two details")
        chosen = next((entry for entry, loose in entries if not loose), None)
        if chosen is None:
            if len({loose for _, loose in entries}) != 1:
                raise ValueError(f"{message} of {operation} is given details telling the case of different values")
            chosen = dict(entries[0][0], uncased=sorted(entries[0][1]))
        details.append(chosen)
    return details


def botocore_models() -> tuple[dict, dict, str]:
    """Botocore's S3 and S3 Control models, and where they were read from."""
    data, provenance = resolve_botocore_data(None)
    return load_model(data, MODEL), load_model(data, CONTROL_MODEL), provenance


def suite_models(model: dict, control_model: dict) -> dict[str, dict]:
    """The models by the name the suite gives each service, botocore's own."""
    return {MODEL.parts[0]: model, CONTROL_MODEL.parts[0]: control_model}


def build(fetch, model: dict | None = None, provenance: str | None = None,
          control_model: dict | None = None) -> dict:
    if model is None or control_model is None:
        model, control_model, provenance = botocore_models()
    models = suite_models(model, control_model)
    operations = policy_operations(models)
    paths = recordings(fetch(MANIFEST), operations)
    answered = answers(fetch, paths, models, operations)
    return {
        "_source": {
            "pages": [TOC_PAGE],
            "suite": SUITE,
            "checks": [RAW + name for name in CHECKS],
            "record": RECORD,
            "manifest": MANIFEST,
            "recordings": [SUITE_RAW + path for path in paths],
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "botocore": provenance,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each kind of policy a page the S3 user guide's table of contents lists says is limited to a "
                    "size (`limits`): the kind as the sentence names it, its first letter lower-cased, the size in "
                    "KB, the sentences and the pages. Each refusal AWS's evaluation suite asserts of a bucket policy "
                    "past a size the check defines, verified against real AWS (`refusals`): the operation as "
                    "botocore's S3 model names it, the code, the message with that size written {limit}, the size "
                    "and the checks. Each detail AWS's emulator records S3 sending beside a refusal of a statement, "
                    "from the wire traffic of real AWS, and each detail S3 and S3 Control sent beside a refusal of a "
                    "policy AWS's evaluation suite recorded (`details`): the service and the operation, the status, "
                    "the code, the message and the detail, each value it names from the submitted document written "
                    "{name}, or {NAME} where the detail holds it in capitals, and the values whose case no answer "
                    "tells (`uncased`, a value capitals would not change in each). Each policy put the suite's "
                    "recordings hold (`answers`): the recording's test, phase and step, the service and the operation, the "
                    "bucket or access point, the policy, the values the recording leaves unbound written {{name}}, "
                    "the status and, for a refusal, the code, the message and the detail.",
        },
        "limits": limits(fetch),
        "refusals": refusals(fetch, model),
        "details": all_details(details(fetch(RECORD), model), answered),
        "answers": answered,
    }


def fetch_all(fetch=fetch_url, models: dict[str, dict] | None = None) -> dict[str, str]:
    """The guide's table of contents, every page it lists, the suite's checks, its manifest and every recording it
    lists putting a policy, the pages and the recordings read a few at a time, by URL."""
    if models is None:
        model, control_model, _ = botocore_models()
        models = suite_models(model, control_model)
    pages = Pages(fetch)
    listed = guide_pages(pages(TOC_PAGE), GUIDE)
    with ThreadPoolExecutor(max_workers=FETCH_WORKERS) as workers:
        pages.read.update(zip(listed, workers.map(fetch, listed)))
    for name in CHECKS:
        pages(RAW + name)
    pages(RECORD)
    recorded = [SUITE_RAW + path for path in recordings(pages(MANIFEST), policy_operations(models))]
    with ThreadPoolExecutor(max_workers=FETCH_WORKERS) as workers:
        pages.read.update(zip(recorded, workers.map(fetch, recorded)))
    return pages.read


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, fetch_all, FIELDS, fetch, build,
                                "the S3 user guide, AWS's evaluation suite and AWS's emulator", None,
                                lambda built: f"{len(built['limits'])} limits, {len(built['refusals'])} refusals, "
                                              f"{len(built['details'])} details, "
                                              f"{len(built['answers'])} answers")


if __name__ == "__main__":
    sys.exit(main())
