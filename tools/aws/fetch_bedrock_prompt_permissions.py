#!/usr/bin/env python3
"""Vendor what the Amazon Bedrock user guide says a request invoking a prompt from Prompt management needs beside its
own action, and the member of each Amazon Bedrock Runtime request naming that prompt, into
tools/aws/sources/bedrock-prompt-permissions.json, a source of the IAM tables.

The guide's prerequisites for model inference give the action, in their list of what each action is required for:

    bedrock:RenderPrompt – Required to invoke a prompt from Prompt management.

    https://docs.aws.amazon.com/bedrock/latest/userguide/inference-prereq.html

and its page on CloudTrail logging says which operations render a prompt with it:

    RenderPrompt is a permission-only action that renders prompts, created using Prompt management, for model
    invocation (InvokeModel(WithResponseStream) and Converse(Stream)).

    https://docs.aws.amazon.com/bedrock/latest/userguide/logging-using-cloudtrail.html

The API reference gives the member naming the prompt in each of those requests, in an item of the member's list of what
it takes: "If you use a prompt created through Prompt management, specify the ARN of the prompt version."

This script copies the action and its sentence, and the operations the CloudTrail sentence names, each of its
`Name(Suffix)` both the name and the name with the suffix. It then reads the API reference's list of the client's
operations and walks the request of each, from its page through the page of every object a member of it is, and copies
the path of each member one of whose items is that sentence, a string one of its body or `/label` for a label of the
request's URI, which the reference gives no type. A
sentence in other words, an action the two pages name differently, a member saying it takes a prompt's ARN in other
words or that is no string, or operations naming a prompt other than those the CloudTrail sentence names, are refused,
so a reworded page fails rather than leaving a prompt unchecked or checking another. Nothing in the output is written
by hand, and the generator reads it against the Service Reference's actions and botocore's request shapes.

Run from anywhere in the repo:
    python3 tools/aws/fetch_bedrock_prompt_permissions.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_bedrock_prompt_permissions.py --verify  # online: the file still says what they do
"""
from __future__ import annotations

import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_bedrock_guardrail_conditions import inline
from fetch_bedrock_reranking_permissions import (
    API,
    ITEM_RE,
    PARAGRAPH_RE,
    STRING_RE,
    Pages,
    api_page,
    operations,
    request_members,
    sentences,
)
from fetch_eks_conditions import fetch_url

GUIDE = "https://docs.aws.amazon.com/bedrock/latest/userguide/"
PREREQUISITES = f"{GUIDE}inference-prereq.html"
CLOUDTRAIL = f"{GUIDE}logging-using-cloudtrail.html"
CLIENT = "runtime"
OPERATIONS_PAGE = f"{API}API_Operations_Amazon_Bedrock_Runtime.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
OUTPUT = REPO_ROOT / "tools/aws/sources/bedrock-prompt-permissions.json"
# What --verify compares, the file's date aside.
FIELDS = ("action", "renders", "members")

REQUIRED_RE = re.compile(r"^(?P<action>bedrock:(?P<name>[A-Z][A-Za-z]+)) – Required to invoke a prompt from Prompt "
                         r"management\.$")
RENDERS_RE = re.compile(r"^(?P<name>[A-Z][A-Za-z]+) is a permission-only action that renders prompts, created using "
                        r"Prompt management, for model invocation \((?P<operations>.+)\)\.$")
# One operation the CloudTrail sentence names, or two: `InvokeModel(WithResponseStream)` is InvokeModel and
# InvokeModelWithResponseStream.
NAMED_RE = re.compile(r"^(?P<name>[A-Z][A-Za-z]+)(?:\((?P<suffix>[A-Z][A-Za-z]+)\))?$")
PROMPT_MEMBER = "If you use a prompt created through Prompt management, specify the ARN of the prompt version."
# A member saying it takes a prompt's ARN in other words.
PROMPT_MEMBER_GUARD_RE = re.compile(r"\bARN of (?:the|a) prompt\b|\bprompt(?: version)? ARN\b")


def action(page: str) -> dict:
    """The action the prerequisites give as required to invoke a prompt, with their sentence."""
    found = [match for item in ITEM_RE.findall(page) for sentence in sentences(inline(item))
             if (match := REQUIRED_RE.match(sentence)) is not None]
    if len(found) != 1:
        raise ValueError(f"{PREREQUISITES} gives {len(found)} actions required to invoke a prompt from Prompt "
                         f"management, not one: its wording changed")
    return {"action": found[0].group("action"), "sentence": found[0].group(0)}


def renders(page: str, name: str) -> dict:
    """The operations the CloudTrail page says the action renders prompts for, with its sentence."""
    found = [match for paragraph in PARAGRAPH_RE.findall(page) for sentence in sentences(inline(paragraph))
             if (match := RENDERS_RE.match(sentence)) is not None]
    if len(found) != 1:
        raise ValueError(f"{CLOUDTRAIL} gives {len(found)} sentences saying which operations render a prompt, not "
                         f"one: its wording changed")
    if found[0].group("name") != name:
        raise ValueError(f"{CLOUDTRAIL} says {found[0].group('name')} renders prompts, but {PREREQUISITES} gives "
                         f"bedrock:{name} as required to invoke one")
    operations = []
    for named in re.split(r", | and ", found[0].group("operations")):
        match = NAMED_RE.match(named)
        if match is None:
            raise ValueError(f"{CLOUDTRAIL} names the operation '{named}' in a wording this script does not read")
        operations += [match.group("name")] + ([match.group("name") + match.group("suffix")]
                                               if match.group("suffix") else [])
    return {"sentence": found[0].group(0), "operations": sorted(set(operations))}


def prompt_members(fetch, operation: str) -> list[dict]:
    """The path of each string member of the operation's request one of whose items says it takes a prompt's ARN, with
    the sentence. The reference gives a label of the URI no type, and botocore's model gives the generator one."""
    found = []
    for path, said in request_members(fetch, CLIENT, operation):
        items = [(sentences(inline(item)) or [""])[0] for item in ITEM_RE.findall(said)]
        named = PROMPT_MEMBER in items
        if named or any(PROMPT_MEMBER_GUARD_RE.search(sentence) for sentence in sentences(inline(said))):
            if not named or not path.startswith("/") and STRING_RE.search(said) is None:
                raise ValueError(f"{api_page(operation, CLIENT)} gives {path} as taking a prompt's ARN in a wording "
                                 f"or of a type this script does not read")
            found.append({"operation": operation, "path": path, "sentence": PROMPT_MEMBER})
    return found


def build(fetch) -> dict:
    required = action(fetch(PREREQUISITES))
    rendered = renders(fetch(CLOUDTRAIL), required["action"].split(":", 1)[1])
    members = [member for operation in operations(fetch(OPERATIONS_PAGE), CLIENT, OPERATIONS_PAGE)
               for member in prompt_members(fetch, operation)]
    naming = sorted({member["operation"] for member in members})
    if naming != rendered["operations"]:
        raise ValueError(f"the API reference names a prompt in the requests of {naming}, but {CLOUDTRAIL} says "
                         f"{required['action']} renders prompts for {rendered['operations']}")
    return {
        "_source": {
            "pages": [PREREQUISITES, CLOUDTRAIL, OPERATIONS_PAGE],
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The action the prerequisites for model inference give as required to invoke a prompt from Prompt "
                    "management, with their sentence; the operations the CloudTrail page says it renders prompts "
                    "for, each `Name(Suffix)` of its sentence both the name and the name with the suffix; and the "
                    "path of each string member of each request of the client one of whose items in the API "
                    "reference says it takes the prompt's ARN, `/label` for a label of the request's URI.",
        },
        "action": required,
        "renders": rendered,
        "members": sorted(members, key=lambda entry: (entry["operation"], entry["path"])),
    }


def fetch_all(fetch=fetch_url) -> dict[str, str]:
    """The two guide pages, the client's list of operations and every page its requests lead to, by URL."""
    pages = Pages(fetch)
    build(pages)
    return pages.read


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(pages.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, fetch_all, FIELDS, fetch, build,
                                "the Amazon Bedrock user guide and API reference", "iam-authorized-actions-sync",
                                lambda built: f"{built['action']['action']}, {len(built['members'])} members")


if __name__ == "__main__":
    sys.exit(main())
