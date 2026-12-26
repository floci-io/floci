#!/usr/bin/env python3
"""Vendor the size the Amazon S3 user guide limits each kind of policy to, what S3 answers a policy past it, as AWS's
evaluation suite records it, and the detail S3 locates a refused statement with, as AWS's emulator records it, into
src/main/resources/aws/s3-policy-refusals.json, which S3PolicyRefusals reads.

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

and AWS's evaluation suite records, as wire traffic of real AWS, what S3 Control answered each policy put on an access
point, eight malformed and two accepted, the refusals of a statement carrying the detail that locates them:

    "metadata": {"source": "recorded", "service": "s3control", ...}
    "input": {"method": "PUT", "path": "/v20180820/accesspoint/{{ap}}/policy", "body": "<PutAccessPointPolicyRequest
      ...><Policy>{... "Action":"s3:NotARealAction" ...}</Policy></PutAccessPointPolicyRequest>"}
    "output": {"status": 400, "body": {"ErrorResponse": {"Error": {"Code": "MalformedPolicy",
      "Message": "Policy has invalid action", "Detail": "s3:NotARealAction"}, ...}}}

    https://github.com/aws/aws-emulator-evaluation-suite/blob/main/wire/s3control/
    access-point-policy-rejection-collapses-eight-causes-into-one-code.json (CC0-1.0)

This script reads every page the guide's table of contents lists and copies each sentence saying what size a kind of
policy is limited to (`limits`): the kind, the size in KB, the sentences and the pages giving it. A kind is what a
sentence opening with it names, its first letter lower-cased ("Access point policies are limited to 20 KB in size."); a
sentence saying so after other words ("especially since bucket policies are limited to 20 KB in size.") is of the
longest such kind its words before "policies" end with. A sentence saying policies are limited in other words, or of no
kind a sentence opens with, is refused, as is a kind two sentences give two sizes, so a page reworded loses nothing
unseen. It reads the suite's checks of the size of a
bucket policy, never running one, and copies each refusal a check asserts whose message formats in a size the check
defines (`refusals`): the operation, from the S3 client method the check calls, named as botocore's S3 model names it;
the code; the message, the size written `{limit}`; the size; and the checks asserting it. A check asserting no such
refusal is refused. It copies each detail the emulator's record gives AWS sending (`details`): the status, the code,
the message and the detail, each value it names from the submitted document written as a placeholder (`{action}`,
`{sid}`), and the operation the record is of. A record giving none, or naming values its detail does not hold, is
refused. It copies each step of the recording whose request carries a policy (`answers`): the operation, named as
botocore's S3 Control model names it, the access point the request's path names by the model's URI, the policy, the
status and, for a refusal, the code, the message and the detail; a value the recording pins is written in, the
account and the Region stay `{{account}}` and `{{region}}`. Each detail an answer carries is a detail too, each value
of the refused statement it holds written as a placeholder named after the element holding it (`{action}`,
`{resource}`, `{principal}`, and a principal's type `{principal_type}`). A recording not of real AWS, giving no
answer, or a detail holding no value of the statement, or a value twice, is refused. Nothing in the output is written
by hand.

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
# AWS's evaluation suite's recording of what S3 Control answered real AWS's callers for policies put on an access point.
WIRE = ("https://raw.githubusercontent.com/aws/aws-emulator-evaluation-suite/main/wire/s3control/"
        "access-point-policy-rejection-collapses-eight-causes-into-one-code.json")
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "src/main/resources/aws/s3-policy-refusals.json"
# What --verify compares, the file's date aside.
FIELDS = ("limits", "refusals", "details", "answers")
MODEL = Path("s3/2006-03-01")
CONTROL_MODEL = Path("s3control/2018-08-20")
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
# A value the recording binds, written where it is used: {{account}}.
BINDING_RE = re.compile(r"\{\{(?P<name>[a-z]+)\}\}")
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
        found.append({"operation": operation, "status": int(said.group("status")), "code": said.group("code"),
                      "message": said.group("message"), "detail": detail})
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


def labelled(path: str, operation: dict) -> str:
    """The value of the one label of the model's request URI of `operation` that `path` gives."""
    uri = operation["http"]["requestUri"].split("?", 1)[0]
    labels = URI_LABEL_RE.findall(uri)
    pattern = URI_LABEL_RE.sub("(?P<label>[^/]+)", re.escape(uri).replace(r"\{", "{").replace(r"\}", "}"))
    matched = re.fullmatch(pattern, path)
    if len(labels) != 1 or matched is None:
        raise ValueError(f"{WIRE} puts a policy at {path}, which is not the model's {uri}")
    return matched.group("label")


def answers(recording: str, model: dict) -> list[dict]:
    """Each step of the recording whose request carries a policy: the operation, the access point, the policy, the
    status and, for a refusal, the code, the message and the detail, the values the recording pins written in."""
    fixture = json.loads(recording)
    if fixture.get("metadata", {}).get("source") != "recorded":
        raise ValueError(f"{WIRE} is not a recording of real AWS")
    pinned = {binding["name"]: binding["pinned"] for binding in fixture.get("bindings", []) if "pinned" in binding}

    def bound(text: str) -> str:
        return BINDING_RE.sub(lambda used: pinned.get(used.group("name"), used.group(0)), text)

    found = []
    for step in fixture.get("steps", []):
        request = step.get("input", {})
        policy = policy_of(request.get("body") or "")
        if policy is None:
            continue
        name = step.get("operation")
        if name not in model["operations"]:
            raise ValueError(f"{WIRE} puts a policy with {name}, which botocore's S3 Control model does not have")
        output = step.get("output", {})
        answer = {"operation": name, "name": bound(labelled(request.get("path", ""), model["operations"][name])),
                  "policy": bound(policy), "status": output.get("status")}
        error = (output.get("body") or {}).get("ErrorResponse", {}).get("Error")
        if error is not None:
            answer.update({"code": error["Code"], "message": error["Message"]})
            if "Detail" in error:
                answer["detail"] = bound(error["Detail"])
        found.append(answer)
    if not found:
        raise ValueError(f"{WIRE} records no policy put: the recording changed")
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


def located(answer: dict) -> dict:
    """The detail `answer` carries, each value of the refused statement it holds written `{name}`."""
    detail = answer["detail"]
    template = detail
    filled = {}
    for name, value in sorted(statement_values(answer["policy"]), key=lambda named: -len(named[1])):
        if value not in template or filled.get(name) == value:
            continue
        if template.count(value) != 1 or name in filled:
            raise ValueError(f"{WIRE} gives the detail {detail!r}, holding a value of the statement twice")
        template = template.replace(value, "{" + name + "}")
        filled[name] = value
    rebuilt = template
    for name, value in filled.items():
        rebuilt = rebuilt.replace("{" + name + "}", value)
    if not filled or BINDING_RE.search(template) or rebuilt != detail:
        raise ValueError(f"{WIRE} gives the detail {detail!r}, holding no value of the refused statement")
    return {"operation": answer["operation"], "status": answer["status"], "code": answer["code"],
            "message": answer["message"], "detail": template}


def all_details(record: list[dict], answered: list[dict]) -> list[dict]:
    """The record's details and those the answers carry, one per operation, code and message; one given two different
    details is refused."""
    found = {}
    for entry in record + [located(answer) for answer in answered if "detail" in answer]:
        key = (entry["operation"], entry["code"], entry["message"])
        if found.setdefault(key, entry) != entry:
            raise ValueError(f"{entry['message']} of {entry['operation']} is given two details")
    return list(found.values())


def build(fetch, model: dict | None = None, provenance: str | None = None,
          control_model: dict | None = None) -> dict:
    if model is None or control_model is None:
        data, provenance = resolve_botocore_data(None)
        model = load_model(data, MODEL)
        control_model = load_model(data, CONTROL_MODEL)
    answered = answers(fetch(WIRE), control_model)
    return {
        "_source": {
            "pages": [TOC_PAGE],
            "suite": SUITE,
            "checks": [RAW + name for name in CHECKS],
            "record": RECORD,
            "wire": WIRE,
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "botocore": provenance,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each kind of policy a page the S3 user guide's table of contents lists says is limited to a "
                    "size (`limits`): the kind as the sentence names it, its first letter lower-cased, the size in "
                    "KB, the sentences and the pages. Each refusal AWS's evaluation suite asserts of a bucket policy "
                    "past a size the check defines, verified against real AWS (`refusals`): the operation as "
                    "botocore's S3 model names it, the code, the message with that size written {limit}, the size "
                    "and the checks. Each detail AWS's emulator records S3 sending beside a refusal of a statement, "
                    "from the wire traffic of real AWS, and each detail S3 Control sent beside a refusal of an access "
                    "point policy AWS's evaluation suite recorded (`details`): the operation, the status, the code, "
                    "the message and the detail, each value it names from the submitted document written {name}. "
                    "Each policy put on an access point that recording holds (`answers`): the operation, the access "
                    "point's name, the policy, the account and the Region written {{account}} and {{region}}, the "
                    "status and, for a refusal, the code, the message and the detail.",
        },
        "limits": limits(fetch),
        "refusals": refusals(fetch, model),
        "details": all_details(details(fetch(RECORD), model), answered),
        "answers": answered,
    }


def fetch_all(fetch=fetch_url) -> dict[str, str]:
    """The guide's table of contents, every page it lists, read a few at a time, and the suite's checks, by URL."""
    pages = Pages(fetch)
    listed = guide_pages(pages(TOC_PAGE), GUIDE)
    with ThreadPoolExecutor(max_workers=FETCH_WORKERS) as workers:
        pages.read.update(zip(listed, workers.map(fetch, listed)))
    for name in CHECKS:
        pages(RAW + name)
    pages(RECORD)
    pages(WIRE)
    return pages.read


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, fetch_all, FIELDS, fetch, build,
                                "the S3 user guide, AWS's evaluation suite and AWS's emulator", None,
                                lambda built: f"{len(built['limits'])} limits, {len(built['refusals'])} refusals, "
                                              f"{len(built['details'])} details, "
                                              f"{len(built['answers'])} answers")


if __name__ == "__main__":
    sys.exit(main())
