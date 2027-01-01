#!/usr/bin/env python3
"""Vendor what IAM does with an incomplete ARN in a policy's Resource, as the IAM User Guide says it and AWS's
evaluation suite records it, into src/main/resources/aws/iam-incomplete-arns.json, which IamIncompleteArns reads.

Botocore and the Service Reference say nothing of a Resource ARN short of its fields. The IAM User Guide says it in a
note it gives on three pages, its pages on ARNs, on IAM identifiers and on the policy grammar, word for word:

    When you specify an incomplete ARN (one with fewer than the standard six fields) in an identity-based policy, AWS
    automatically completes the ARN by adding wildcard characters (*) to all missing fields. For example, specifying
    arn:aws:sqs is equivalent to arn:aws:sqs:*:*:*, which grants access to all Amazon Amazon SQS resources across all
    regions and accounts. However, session policies passed to AWS STS AssumeRole, AssumeRoleWithWebIdentity, and
    AssumeRoleWithSAML requests, do not support incomplete ARNs. Using an incomplete ARN in a session policy will
    result in a MalformedPolicyDocumentException error.

    https://docs.aws.amazon.com/IAM/latest/UserGuide/reference-arns.html

and its page on policies says which policies are identity-based, a managed policy among them wherever it is used:

    Managed policies – Standalone identity-based policies that you can attach to multiple users, groups, and roles in
    your AWS account.

    https://docs.aws.amazon.com/IAM/latest/UserGuide/access_policies.html

AWS's evaluation suite, whose checks were each verified against real AWS, asserts what STS answers a session policy
holding one, the message naming the resource the policy gave:

    got = _refused(lambda: sts.get_federation_token(
        Name="fed-arn", Policy=_policy(_SHORT_ARN), DurationSeconds=900))
    assert got == ("MalformedPolicyDocument", f"The following resources are invalid : {_SHORT_ARN}"), (...)

    https://github.com/aws/aws-emulator-evaluation-suite (CC0-1.0)

This script reads the note on each of the three pages, which have to agree, each of its sentences read whole: the
kind of policy an ARN is completed in, the character it is completed with, the number of fields a complete ARN has
(the fields of the note's own completed example, which has to be its incomplete one with that character in each field
it lacks), the operations refusing one, and the error, written as the code STS answers it with and its status, from
botocore's STS model. From the page on policies it reads that a managed policy is identity-based. From the suite it
reads every check asserting that error of an STS call, with a message formatting in a resource the check defines that
is an incomplete ARN by the note's rule, the resource written {resource}; every check of one operation has to assert
the same message. A sentence reading otherwise, a note missing from a page or the pages disagreeing stops the run.
Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_iam_incomplete_arns.py           # rewrite the vendored file from the pages and the suite
    python3 tools/aws/fetch_iam_incomplete_arns.py --verify  # online: the file still says what they do
"""
from __future__ import annotations

import ast
import html
import io
import re
import sys
import tarfile
from datetime import datetime, timezone
from pathlib import Path
from typing import Callable

from botocore import xform_name

import fetch_access_denied_forms as forms
import vendored_sources
from fetch_sts_policy_arn_answers import Calls
from regen_partitions import resolve_botocore_data
from regen_query_services import latest_model_dir
from request_shapes import errors_from, load_model

GUIDE = "https://docs.aws.amazon.com/IAM/latest/UserGuide/"
# The pages of the IAM User Guide holding the note, which its PDF holds three times, once on each.
NOTE_PAGES = tuple(GUIDE + page for page in ("reference-arns.html", "reference_identifiers.html",
                                             "reference_policies_grammar.html"))
POLICIES_PAGE = GUIDE + "access_policies.html"
SUITE = "https://github.com/aws/aws-emulator-evaluation-suite"
ARCHIVE = forms.ARCHIVE
CHECKS = "behavioral/"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "src/main/resources/aws/iam-incomplete-arns.json"
FIELDS = ("completed", "managedPolicies", "refused", "messages")
# The service whose operations the note names, as botocore names its model and boto3 its client.
SERVICE = "sts"
PLACEHOLDER = "{resource}"

NOTE_RE = re.compile(r'<div class="awsdocs-note-text">(?P<body>.*?)</div>', re.S)
SENTENCE_SPLIT_RE = re.compile(r"(?<=\.)\s+(?=[A-Z])")
COMPLETES_RE = re.compile(r"^When you specify an incomplete ARN \(one with fewer than the standard \w+ fields\) in an "
                          r"(?P<policy>identity-based policy), AWS automatically completes the ARN by adding wildcard "
                          r"characters \((?P<fill>[^()\s]+)\) to all missing fields\.$")
EXAMPLE_RE = re.compile(r"^For example, specifying (?P<incomplete>arn:\S+) is equivalent to (?P<complete>arn:\S+), "
                        r"which grants access to .+\.$")
REFUSED_RE = re.compile(r"^However, session policies passed to AWS STS (?P<operations>[A-Z]\w+(?:, [A-Z]\w+)*,? and "
                        r"[A-Z]\w+) requests, do not support incomplete ARNs\.$")
ERROR_RE = re.compile(r"^Using an incomplete ARN in a session policy will result in a (?P<error>[A-Z]\w+) error\.$")
MANAGED_ANCHOR = 'id="managedpolicy"'
MANAGED_RE = re.compile(r"^Managed policies – Standalone (?P<kind>identity-based) policies that you can attach to "
                        r"multiple users, groups, and roles in your AWS account\.")
ERROR_CODE_RE = re.compile(r"[A-Z][A-Za-z0-9]*")


def plain(fragment: str) -> str:
    """The text of an HTML fragment, its tags dropped, its entities read and its white space collapsed, none left
    before a comma or a full stop a tag ended in front of."""
    text = re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", " ", fragment))).strip()
    return re.sub(r" (?=[,.])", "", text)


def note(page: str, url: str) -> list[str]:
    """The sentences of the page's note on an incomplete ARN: the one note whose first sentence says one is
    completed."""
    found = [sentences for body in NOTE_RE.findall(page)
             if COMPLETES_RE.match((sentences := SENTENCE_SPLIT_RE.split(plain(body)))[0])]
    if len(found) != 1:
        raise ValueError(f"{url} holds {len(found)} notes saying an incomplete ARN is completed, not one")
    return found[0]


def match(pattern: re.Pattern[str], sentence: str, url: str) -> re.Match[str]:
    found = pattern.match(sentence)
    if found is None:
        raise ValueError(f"{url}: the note now says {sentence!r}, which {pattern.pattern!r} does not read")
    return found


def completed(sentences: list[str], url: str) -> dict:
    """What the note says: the policy an ARN is completed in, with what, how many fields a complete one has, and the
    operations refusing one with the error they answer."""
    if len(sentences) != 4:
        raise ValueError(f"{url}: the note now holds {len(sentences)} sentences, not 4: {sentences!r}")
    completes = match(COMPLETES_RE, sentences[0], url)
    example = match(EXAMPLE_RE, sentences[1], url)
    refused = match(REFUSED_RE, sentences[2], url)
    error = match(ERROR_RE, sentences[3], url)
    fill = completes["fill"]
    incomplete, complete = example["incomplete"], example["complete"]
    fields = len(complete.split(":"))
    missing = fields - len(incomplete.split(":"))
    if missing < 1 or complete != incomplete + (":" + fill) * missing:
        raise ValueError(f"{url}: the example completes {incomplete} as {complete}, which is not {fill} in each of "
                         f"the fields it lacks")
    operations = [name.strip() for name in re.split(r",? and |, ", refused["operations"])]
    return {"policy": completes["policy"], "fill": fill, "fields": fields,
            "example": {"incomplete": incomplete, "complete": complete},
            "operations": operations, "error": error["error"], "sentences": sentences}


def managed_policies(page: str) -> dict:
    """The page on policies' sentence saying a managed policy is identity-based."""
    paragraphs = [plain(body) for body in re.findall(r"<p>(.*?)</p>", page, re.S) if MANAGED_ANCHOR in body]
    if len(paragraphs) != 1:
        raise ValueError(f"{POLICIES_PAGE} holds {len(paragraphs)} paragraphs defining a managed policy, not one")
    found = match(MANAGED_RE, paragraphs[0], POLICIES_PAGE)
    return {"sentence": found.group(0), "identityBased": found["kind"] == "identity-based"}


def incomplete(value: str, fields: int) -> bool:
    """Whether `value` is an ARN with fewer fields than a complete one."""
    return value.startswith("arn:") and len(value.split(":")) < fields


def template(node: ast.AST, constants: dict[str, str], fields: int) -> str | None:
    """The message a check writes, each incomplete ARN it formats in from a constant written {resource}, or None for a
    message formatting in no such ARN or anything else."""
    if not isinstance(node, ast.JoinedStr):
        return None
    text, named = [], False
    for part in node.values:
        if isinstance(part, ast.Constant) and isinstance(part.value, str):
            text.append(part.value)
        elif (isinstance(part, ast.FormattedValue) and isinstance(part.value, ast.Name)
              and incomplete(constants.get(part.value.id, ""), fields)
              and part.conversion == -1 and part.format_spec is None):
            text.append(PLACEHOLDER)
            named = True
        else:
            return None
    if not named:
        return None
    if any("{" in each or "}" in each for each in text if each != PLACEHOLDER):
        raise ValueError(f"a recorded message holds a brace, which {PLACEHOLDER} cannot sit beside: {text!r}")
    return "".join(text)


def refusals(path: str, source: str, operations: dict[str, str], fields: int) -> list[dict]:
    """Each refusal the check asserts of an STS call: the operation, the code and the message, which formats in an
    incomplete ARN the check defines."""
    reading = Calls(source, {SERVICE: set(operations)})
    compared: dict[int, tuple[ast.Call, set[str], set[str]]] = {}
    for node in ast.walk(reading.tree):
        if not isinstance(node, (ast.Constant, ast.JoinedStr)) or id(node) in reading.docstrings:
            continue
        if isinstance(node, ast.Constant) and not isinstance(node.value, str):
            continue
        if isinstance(reading.parents.get(id(node)), ast.JoinedStr):
            continue
        message = template(node, reading.constants, fields)
        code = node.value if isinstance(node, ast.Constant) and ERROR_CODE_RE.fullmatch(node.value) else None
        if message is None and code is None:
            continue
        for comparison in reading.comparisons(node):
            for call in reading.answering(comparison):
                _, codes, messages = compared.setdefault(id(call), (call, set(), set()))
                (messages if message is not None else codes).add(message if message is not None else code)
    found = []
    for call, codes, messages in compared.values():
        if len(messages) == 1 and len(codes) == 1:
            found.append({"operation": operations[call.func.attr], "code": next(iter(codes)),
                          "message": next(iter(messages)), "check": path})
    return found


def read_suite(archive: bytes, saying: str) -> tuple[str, dict[str, str]]:
    """The commit the archive holds, and the source of each of its checks writing `saying`, by path."""
    read: dict[str, str] = {}
    with tarfile.open(fileobj=io.BytesIO(archive), mode="r|gz") as tar:
        for entry in tar:
            path = entry.name.split("/", 1)[1] if "/" in entry.name else ""
            if not entry.isfile() or not path.startswith(CHECKS) or not path.endswith(".py"):
                continue
            text = tar.extractfile(entry).read().decode("utf-8", "replace")
            if saying in text:
                read[path] = text
        commit = tar.pax_headers.get("comment")
    if not commit or not re.fullmatch(r"[0-9a-f]{40}", commit):
        raise ValueError("the suite's archive names no commit")
    return commit, read


def sts_model() -> tuple[dict, str]:
    data, provenance = resolve_botocore_data(None)
    return load_model(data, latest_model_dir(data, SERVICE)), provenance


def refusal_of(model: dict, shape: str) -> dict:
    """The code STS answers the error shape `shape` with, and its status."""
    codes = {name: code for code, name in errors_from(model).items()}
    if shape not in codes:
        raise ValueError(f"botocore's {SERVICE} model declares no error {shape}")
    return {"shape": shape, "code": codes[shape], "status": model["shapes"][shape]["error"]["httpStatusCode"]}


def build(read: Callable[[str], object], model: dict | None = None, provenance: str | None = None) -> dict:
    if model is None:
        model, provenance = sts_model()
    notes = {url: completed(note(read(url), url), url) for url in NOTE_PAGES}
    said = {repr(sorted(each.items())) for each in notes.values()}
    if len(said) != 1:
        raise ValueError(f"the pages' notes say different things: {notes}")
    rule = next(iter(notes.values()))
    unknown = [operation for operation in rule["operations"] if operation not in model["operations"]]
    if unknown:
        raise ValueError(f"botocore's {SERVICE} model has no {unknown}, which the note names")
    refusal = refusal_of(model, rule["error"])
    commit, sources = read(ARCHIVE)
    by_method = {xform_name(operation): operation for operation in model["operations"]}
    asserted = [found for path, source in sorted(sources.items())
                for found in refusals(path, source, by_method, rule["fields"]) if found["code"] == refusal["code"]]
    messages: dict[str, dict] = {}
    for found in asserted:
        entry = messages.setdefault(found["operation"], {"message": found["message"], "checks": []})
        if entry["message"] != found["message"]:
            raise ValueError(f"the suite asserts two messages of {found['operation']}: {entry['message']!r} and "
                             f"{found['message']!r}")
        entry["checks"].append(SUITE + "/blob/" + commit + "/" + found["check"])
    return {
        "_source": {
            "pages": [*NOTE_PAGES, POLICIES_PAGE],
            "suite": SUITE,
            "commit": commit,
            "license": "CC0-1.0 (the suite)",
            "botocore": provenance,
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "`completed`: the kind of policy the IAM User Guide's note says an incomplete ARN is completed in, "
                    "the character each missing field is completed with, the number of fields a complete ARN has "
                    "(those of the note's completed example), the example and the note's sentences. "
                    "`managedPolicies`: the guide's sentence saying a managed policy is identity-based. `refused`: the "
                    "operations the note says refuse a session policy holding one, and the error, as the code and "
                    "status botocore's STS model gives it. `messages`: by operation, the message each check of AWS's "
                    "evaluation suite asserting that code of an STS call asserts, the incomplete ARN it names written "
                    "{resource}.",
        },
        "completed": {key: rule[key] for key in ("policy", "fill", "fields", "example", "sentences")},
        "managedPolicies": managed_policies(read(POLICIES_PAGE)),
        "refused": {"operations": rule["operations"], **refusal},
        "messages": dict(sorted(messages.items())),
    }


def sources(fetch: Callable[[str], str], fetch_archive: Callable[[str], bytes], saying: str) -> dict:
    read: dict[str, object] = {url: fetch(url) for url in (*NOTE_PAGES, POLICIES_PAGE)}
    read[ARCHIVE] = read_suite(fetch_archive(ARCHIVE), saying)
    return read


def main(argv: list[str] | None = None, fetch=vendored_sources.fetch_url, fetch_archive=forms.fetch_archive) -> int:
    model, provenance = sts_model()

    def read(fetch_text: Callable[[str], str]) -> dict:
        rule = completed(note(fetch_text(NOTE_PAGES[0]), NOTE_PAGES[0]), NOTE_PAGES[0])
        return sources(fetch_text, fetch_archive, refusal_of(model, rule["error"])["code"])

    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, read, FIELDS, fetch,
                                lambda pages: build(pages, model, provenance), "the IAM User Guide and AWS's "
                                "evaluation suite", None,
                                lambda built: f"{len(built['refused']['operations'])} operations refusing, "
                                              f"{len(built['messages'])} messages")


if __name__ == "__main__":
    sys.exit(main())
