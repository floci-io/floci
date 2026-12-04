#!/usr/bin/env python3
"""Vendor what the Amazon Bedrock API reference says each Bedrock Runtime operation is authorized as into
tools/aws/sources/bedrock-runtime-required-actions.json, a source of the IAM tables.

The Service Reference lists Converse as authorized by bedrock:ApplyGuardrail, bedrock:CallWithBearerToken,
bedrock:InvokeModel and bedrock:InvokeTool, and publishes no bedrock:Converse action, without saying which of them the
call is checked as. The operation's page in the API reference does, in a sentence of its own:

    This operation requires permission for the bedrock:InvokeModel action on both the inference target and the
    project.

    https://docs.aws.amazon.com/bedrock/latest/APIReference/API_runtime_Converse.html

This script reads the Service Reference for the operations of the bedrock-runtime client that no action of their own
name authorizes and that it lists several actions for, and copies each one's sentence as it stands, with the action
it names. A page giving no such sentence, or a sentence saying the operation requires a permission in any other
wording, is refused, so a reworded page fails rather than leaving the operation checked as an action AWS does not
publish. Nothing in the output is written by hand, and the generators read it against the Service Reference's
authorized actions.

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
SENTENCE_RE = re.compile(r"(?<=\.)\s+(?=[A-Z])")


def text(fragment: str) -> str:
    """A fragment of a page as text, spaces collapsed, and none left before a mark an inline tag ends ahead of."""
    collapsed = re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", " ", fragment))).strip()
    return re.sub(r" (?=[.,;:)])", "", re.sub(r"\( ", "(", collapsed))


def body(page: str) -> str:
    """The page's own content, its navigation left out."""
    match = re.search(r'<div id="main-col-body">(?P<body>.*?)(?:<div class="prev-next"|$)', page, re.S)
    return match.group("body") if match else page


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


def read_required(operation: str, page: str) -> dict:
    """The operation's sentence saying the action it requires permission for, and that action."""
    found = []
    for paragraph in re.findall(r"<p>(.*?)</p>", body(page), re.S):
        for sentence in SENTENCE_RE.split(text(paragraph)):
            if not REQUIRES_RE.match(sentence):
                continue
            matched = REQUIRED_RE.match(sentence)
            if matched is None:
                raise ValueError(f"{API_PAGE.format(operation=operation)} says '{sentence}', which gives what the "
                                 f"operation requires in no wording it used: its wording changed")
            found.append({"operation": operation, "sentence": sentence, "action": matched.group("action")})
    if len(found) != 1:
        raise ValueError(f"{API_PAGE.format(operation=operation)} gives {len(found)} sentences saying the action the "
                         f"operation requires, not one: its layout changed")
    return found[0]


def build(reference: dict, pages: dict[str, str]) -> dict:
    named = operations(reference)
    return {
        "_source": {
            "pages": [REFERENCE, *(API_PAGE.format(operation=operation) for operation in named)],
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The sentence of each Bedrock Runtime operation's API reference page saying the action it "
                    "requires permission for, for the operations the Service Reference lists as authorized by "
                    "several actions, none of their own name, copied as it stands with the action it names.",
        },
        "required": [read_required(operation, pages[operation]) for operation in named],
    }


def fetch_url(url: str) -> str:
    request = urllib.request.Request(url, headers={"User-Agent": "floci-tools"})
    with urllib.request.urlopen(request, timeout=60) as response:
        return response.read().decode("utf-8")


def fetch_all(fetch=fetch_url) -> tuple[dict, dict[str, str]]:
    """The Service Reference and the page of each operation `operations` keeps."""
    reference = json.loads(fetch(REFERENCE))
    return reference, {operation: fetch(API_PAGE.format(operation=operation)) for operation in operations(reference)}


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
