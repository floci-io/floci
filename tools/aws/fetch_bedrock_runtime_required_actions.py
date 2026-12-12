#!/usr/bin/env python3
"""Vendor what the Amazon Bedrock API reference says each Bedrock Runtime operation is authorized as into
tools/aws/sources/bedrock-runtime-required-actions.json, a source of the IAM tables.

The Service Reference lists Converse as authorized by bedrock:ApplyGuardrail, bedrock:CallWithBearerToken,
bedrock:InvokeModel and bedrock:InvokeTool, and publishes no bedrock:Converse action, without saying which of them the
call is checked as. The operation's page in the API reference does, in a sentence of its own:

    This operation requires permission for the bedrock:InvokeModel action on both the inference target and the
    project.

    https://docs.aws.amazon.com/bedrock/latest/APIReference/API_runtime_Converse.html

The sentence after it, where the request may leave out the member naming a resource the operation acts on, says what
a request leaving it out acts on:

    If you omit projectIdentifier or specify default, this includes permission on the default project for your
    account.

and a note on the page says which member names the inference target those actions are checked on:

    To deny all inference access to resources that you specify in the modelId field, you need to deny access to the
    bedrock:InvokeModel and bedrock:InvokeModelWithResponseStream actions.

InvokeModel's and InvokeModelWithResponseStream's pages say the same of their own action, their project and their
modelId, and InvokeModelWithBidirectionalStream's and StartAsyncInvoke's of their modelId.

This script reads the Service Reference for the operations of the bedrock-runtime client. For those that no action of
their own name authorizes and that it lists several actions for, it copies the sentence saying the action required as
it stands, with the action it names. For every one, it copies the sentence after that one saying what a request
leaving a member out acts on, with the member, the value it stands for and the type it names, and the note's sentence,
with the member and the actions it names. A page of the first kind giving no such sentence, or any page giving a
sentence saying the operation requires a permission, what a request leaving a member out acts on, or which member
names what those actions deny, in any other wording, is refused, so a reworded page fails rather than leaving the
operation checked as an action AWS does not publish, or on resources other than AWS's. Nothing in the output is written
by hand, and the generators read it against the Service Reference's authorized actions and the resources botocore
gives the request.

Run from anywhere in the repo:
    python3 tools/aws/fetch_bedrock_runtime_required_actions.py           # rewrite the vendored file
    python3 tools/aws/fetch_bedrock_runtime_required_actions.py --verify  # online: the file still says it
"""
from __future__ import annotations

import argparse
import html
import json
import re
import sys
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

REFERENCE = "https://servicereference.us-east-1.amazonaws.com/v1/bedrock/bedrock.json"
API_PAGE = "https://docs.aws.amazon.com/bedrock/latest/APIReference/API_runtime_{operation}.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/bedrock-runtime-required-actions.json"
NAMESPACE = "bedrock"
CLIENT = "bedrock-runtime"

ACTION = rf"{NAMESPACE}:[A-Za-z]+"
# A sentence saying what the operation requires, and the wording the reference gives it in.
REQUIRES_RE = re.compile(r"^This operation requires\b")
REQUIRED_RE = re.compile(rf"^This operation requires permission for the (?P<action>{ACTION}) action"
                         rf"(?: on [^.]+)?\.$")
# A sentence after it saying what a request leaving a member out acts on, and the wording the reference gives it in.
OMITS_RE = re.compile(r"^If you omit\b")
OMITTED_RE = re.compile(r"^If you omit (?P<member>[A-Za-z][A-Za-z0-9]*) or specify (?P<value>[A-Za-z0-9_-]+), this "
                        r"includes permission on the default (?P<type>[a-z][a-z-]*) for your account\.$")
# A sentence saying which member names the resources actions deny inference on, and the wording the reference gives it
# in.
SPECIFIES_RE = re.compile(r"^To deny all inference access\b")
SPECIFIED_RE = re.compile(rf"^To deny all inference access to resources that you specify in the "
                          rf"(?P<member>[A-Za-z][A-Za-z0-9]*) field, you need to deny access to the "
                          rf"(?P<actions>{ACTION}(?: and {ACTION})*) actions\.$")
SENTENCE_RE = re.compile(r"(?<=\.)\s+(?=[A-Z])")


def text(fragment: str) -> str:
    """A fragment of a page as text, spaces collapsed, and none left before a mark an inline tag ends ahead of."""
    collapsed = re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", " ", fragment))).strip()
    return re.sub(r" (?=[.,;:)])", "", re.sub(r"\( ", "(", collapsed))


def body(page: str) -> str:
    """The page's own content, its navigation left out."""
    match = re.search(r'<div id="main-col-body">(?P<body>.*?)(?:<div class="prev-next"|$)', page, re.S)
    return match.group("body") if match else page


def runtime_operations(reference: dict) -> list[str]:
    """Every operation of the bedrock-runtime client, whose page may say what a request leaving a member out acts on
    and which member names what inference actions deny."""
    return sorted(operation["Name"] for operation in reference.get("Operations", [])
                  if {sdk.get("Name") for sdk in operation.get("SDK") or []} == {CLIENT})


def operations(reference: dict) -> list[str]:
    """The operations of the bedrock-runtime client the Service Reference lists as authorized by several actions, no
    action of their own name among its actions."""
    own = {action["Name"].lower() for action in reference.get("Actions", [])}
    found = []
    for operation in reference.get("Operations", []):
        clients = {sdk.get("Name") for sdk in operation.get("SDK") or []}
        if (clients == {CLIENT} and operation["Name"].lower() not in own
                and len(operation.get("AuthorizedActions") or []) > 1):
            found.append(operation["Name"])
    return sorted(found)


def requirement(operation: str, page: str) -> list[str]:
    """The operation's sentence saying the action it requires permission for, and the sentences after it in its
    paragraph."""
    found = []
    for paragraph in re.findall(r"<p>(.*?)</p>", body(page), re.S):
        sentences = SENTENCE_RE.split(text(paragraph))
        for at, sentence in enumerate(sentences):
            if not REQUIRES_RE.match(sentence):
                continue
            if REQUIRED_RE.match(sentence) is None:
                raise ValueError(f"{API_PAGE.format(operation=operation)} says '{sentence}', which gives what the "
                                 f"operation requires in no wording it used: its wording changed")
            found.append(sentences[at:])
    if len(found) != 1:
        raise ValueError(f"{API_PAGE.format(operation=operation)} gives {len(found)} sentences saying the action the "
                         f"operation requires, not one: its layout changed")
    return found[0]


def read_required(operation: str, page: str) -> dict:
    """The operation's sentence saying the action it requires permission for, and that action."""
    sentence = requirement(operation, page)[0]
    return {"operation": operation, "sentence": sentence, "action": REQUIRED_RE.match(sentence).group("action")}


def read_omitted(operation: str, page: str) -> list[dict]:
    """The page's sentences saying what a request leaving a member out acts on, in any paragraph, each with the member,
    the value the sentence says leaving it out stands for, and the type it names: "If you omit projectIdentifier or
    specify default, this includes permission on the default project for your account.". A sentence opening as one
    does in another wording is refused, so a page moving or rewording it never drops the default it gives."""
    found = []
    for paragraph in re.findall(r"<p>(.*?)</p>", body(page), re.S):
        for sentence in SENTENCE_RE.split(text(paragraph)):
            if not OMITS_RE.match(sentence):
                continue
            said = omitted(sentence)
            if said is None:
                raise ValueError(f"{API_PAGE.format(operation=operation)} says '{sentence}', which gives what a "
                                 f"request leaving a member out acts on in no wording it used: its wording changed")
            found.append({"operation": operation, "sentence": sentence, **said})
    return found


def read_specified(operation: str, page: str) -> list[dict]:
    """The page's sentences saying which member names the resources actions deny inference on, each with the member
    and the actions: "To deny all inference access to resources that you specify in the modelId field, you need to
    deny access to the bedrock:InvokeModel and bedrock:InvokeModelWithResponseStream actions."."""
    found = []
    for paragraph in re.findall(r"<p>(.*?)</p>", body(page), re.S):
        for sentence in SENTENCE_RE.split(text(paragraph)):
            if not SPECIFIES_RE.match(sentence):
                continue
            said = specified(sentence)
            if said is None:
                raise ValueError(f"{API_PAGE.format(operation=operation)} says '{sentence}', which gives the member "
                                 f"naming what inference actions deny in no wording it used: its wording changed")
            found.append({"operation": operation, "sentence": sentence, **said})
    return found


def omitted(sentence: str) -> dict | None:
    """What a sentence on a member left out says, as `read_omitted` reads it; None in another wording."""
    matched = OMITTED_RE.match(sentence)
    return None if matched is None else matched.groupdict()


def specified(sentence: str) -> dict | None:
    """What a sentence on the member naming what inference actions deny says, as `read_specified` reads it; None in
    another wording."""
    matched = SPECIFIED_RE.match(sentence)
    return None if matched is None else {"member": matched.group("member"),
                                         "actions": matched.group("actions").split(" and ")}


# How the generators read each kind of the file's sentences again.
SENTENCES = {"omitted": omitted, "specified": specified}


def build(reference: dict, pages: dict[str, str]) -> dict:
    named = operations(reference)
    stated = runtime_operations(reference)
    return {
        "_source": {
            "pages": [REFERENCE, *(API_PAGE.format(operation=operation) for operation in stated)],
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The sentence of each Bedrock Runtime operation's API reference page saying the action it "
                    "requires permission for, for the operations the Service Reference lists as authorized by "
                    "several actions, none of their own name, copied as it stands with the action it names, and, "
                    "for every Bedrock Runtime operation, the sentence saying what a request leaving a member out "
                    "acts on, with the member, the value it stands for and the type it names, and the "
                    "note saying which member names the resources inference actions deny, with the member and the "
                    "actions.",
        },
        "required": [read_required(operation, pages[operation]) for operation in named],
        "omitted": [found for operation in stated for found in read_omitted(operation, pages[operation])],
        "specified": [found for operation in stated for found in read_specified(operation, pages[operation])],
    }


def fetch_url(url: str) -> str:
    request = urllib.request.Request(url, headers={"User-Agent": "floci-tools"})
    with urllib.request.urlopen(request, timeout=60) as response:
        return response.read().decode("utf-8")


def fetch_all(fetch=fetch_url) -> tuple[dict, dict[str, str]]:
    """The Service Reference and the page of each operation of the bedrock-runtime client."""
    reference = json.loads(fetch(REFERENCE))
    return reference, {operation: fetch(API_PAGE.format(operation=operation))
                       for operation in runtime_operations(reference)}


def stale(vendored: dict, reference: dict, pages: dict[str, str]) -> bool:
    """Whether the reference and the pages now give something other than the vendored file, its date aside."""
    built = build(reference, pages)
    return any(vendored.get(key) != built[key] for key in built if key != "_source")


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the pages")
    args = parser.parse_args(argv)
    try:
        reference, pages = fetch_all(fetch)
    except OSError as e:
        print(f"error: could not read the Amazon Bedrock API reference ({e})", file=sys.stderr)
        return 2
    if args.verify:
        vendored = json.loads(OUTPUT.read_text(encoding="utf-8"))
        if stale(vendored, reference, pages):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the Amazon Bedrock API reference does: "
                  f"run tools/aws/fetch_bedrock_runtime_required_actions.py and then make iam-authorized-actions-sync "
                  f"and iam-request-resources-sync", file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the Amazon Bedrock API reference")
        return 0
    built = build(reference, pages)
    OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(built['required'])} operations)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
