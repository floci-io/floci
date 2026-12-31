#!/usr/bin/env python3
"""Vendor the policy Amazon SNS gives a new topic, as AWS's guides print it, into
tools/aws/sources/sns-default-topic-policy.json, the source of the SNS default topic policy table.

A new topic's policy holds one statement, its Sid `__default_statement_ID`. The Amazon SNS developer guide prints it
among a topic's attributes on its GetTopicAttributes page:

    aws sns get-topic-attributes \\
        --topic-arn "arn:aws:sns:us-west-2:123456789012:my-topic"

    Output:

    {
        "Attributes": {
            ...
            "Owner": "123456789012",
            "Policy": "{\\"Version\\":\\"2008-10-17\\",\\"Id\\":\\"__default_policy_ID\\",\\"Statement\\":[{\\"Sid\\":
            \\"__default_statement_ID\\", ... \\"Condition\\":{\\"StringEquals\\":{\\"AWS:SourceOwner\\":
            \\"0123456789012\\"}}}]}",
            "TopicArn": "arn:aws:sns:us-west-2:123456789012:my-topic",
            ...
        }
    }

    https://docs.aws.amazon.com/sns/latest/dg/example_sns_GetTopicAttributes_section.html

That example's `AWS:SourceOwner` value has 13 digits and is no account. The Amazon EventBridge user guide's
troubleshooting page and the Developer Tools console user guide's notification target page print the same statement
for a topic of their own, with the account that owns the topic under that key. These three guides are the ones whose
PDFs print the statement for a topic, of every AWS guide's PDF searched for its Sid.

This script reads every page the three guides' tables of contents list and copies, as they stand:
- `outputs`: each `aws sns get-topic-attributes` command whose next code block prints the topic's attributes, with
  them, the policy among them (a string) as the JSON it is;
- `statements`: each statement whose Sid is `__default_statement_ID` in any other code block, at any depth, in a
  policy printed as a string too, as the JSON it is.
A guide set printing no such output, or no such statement, is refused, so a reworked guide fails rather than leaving
the table without a source. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_sns_default_topic_policy.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_sns_default_topic_policy.py --verify  # online: the file still says what they do
"""
from __future__ import annotations

import json
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_bedrock_reranking_permissions import Pages
from fetch_eks_conditions import fetch_url
from fetch_sns_source_keys import CODE_BLOCK_RE, code_text, guide_pages

# The guides whose tables of contents are read: the SNS developer guide prints the topic's attributes, the other two
# the statement for a topic of their own.
GUIDES = ("https://docs.aws.amazon.com/sns/latest/dg/",
          "https://docs.aws.amazon.com/eventbridge/latest/userguide/",
          "https://docs.aws.amazon.com/dtconsole/latest/userguide/")
TOC_PAGES = [guide + "toc-contents.json" for guide in GUIDES]
REPO_ROOT = Path(__file__).resolve().parents[2]
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
OUTPUT = REPO_ROOT / "tools/aws/sources/sns-default-topic-policy.json"
# What --verify compares, the file's date aside.
FIELDS = ("outputs", "statements")

COMMAND = "aws sns get-topic-attributes"
DEFAULT_SID = "__default_statement_ID"


def printed_json(text: str) -> object | None:
    """A code block's text as the JSON it is, or None for one that is no JSON. A string may be wrapped across lines
    inside it, as the guides print a policy among a topic's attributes."""
    try:
        return json.loads(text, strict=False)
    except json.JSONDecodeError:
        return None


def printed_attributes(text: str) -> dict | None:
    """The attributes a get-topic-attributes output prints, its policy as the JSON it is, or None for a block that is
    no such output."""
    output = printed_json(text)
    attributes = output.get("Attributes") if isinstance(output, dict) else None
    policy = printed_json(attributes["Policy"]) if isinstance(attributes, dict) and isinstance(
        attributes.get("Policy"), str) else None
    return {**attributes, "Policy": policy} if isinstance(policy, dict) else None


def default_statements(document: object) -> list[dict]:
    """Each statement whose Sid is the default one in a document, at any depth, in a policy printed as a string too."""
    found = []
    pending = [document]
    while pending:
        node = pending.pop(0)
        if isinstance(node, dict):
            if node.get("Sid") == DEFAULT_SID:
                found.append(node)
            else:
                pending.extend(node.values())
        elif isinstance(node, list):
            pending.extend(node)
        elif isinstance(node, str) and node.lstrip().startswith("{"):
            pending.append(printed_json(node))
    return found


def page_examples(url: str, page: str) -> tuple[list[dict], list[dict]]:
    """A page's get-topic-attributes outputs, each with its command, and the default statements of its other code
    blocks."""
    blocks = [code_text(block) for block in CODE_BLOCK_RE.findall(page)]
    outputs = []
    taken = set()
    for at, (command, following) in enumerate(zip(blocks, blocks[1:])):
        attributes = printed_attributes(following) if command.startswith(COMMAND) else None
        if attributes is not None:
            outputs.append({"page": url, "command": command, "attributes": attributes})
            taken.add(at + 1)
    statements = [{"page": url, "statement": statement} for at, block in enumerate(blocks) if at not in taken
                  for statement in default_statements(printed_json(block))]
    return outputs, statements


def examples(fetch) -> tuple[list[dict], list[dict]]:
    """Every output and default statement on the pages the guides' tables of contents list."""
    outputs, statements = [], []
    for guide, toc in zip(GUIDES, TOC_PAGES):
        for url in guide_pages(fetch(toc), guide):
            found_outputs, found_statements = page_examples(url, fetch(url))
            outputs.extend(found_outputs)
            statements.extend(found_statements)
    if not outputs:
        raise ValueError(f"no page the tables of contents {', '.join(TOC_PAGES)} list prints the attributes a "
                         f"{COMMAND} command read: the guides' examples changed")
    if not statements:
        raise ValueError(f"no page the tables of contents {', '.join(TOC_PAGES)} list prints a statement whose Sid "
                         f"is {DEFAULT_SID} outside such an output: the guides' examples changed")
    return outputs, statements


def build(fetch) -> dict:
    outputs, statements = examples(fetch)
    return {
        "_source": {
            "pages": TOC_PAGES,
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": f"Of every page the tables of contents of the Amazon SNS developer guide, the Amazon EventBridge "
                    f"user guide and the Developer Tools console user guide list: `outputs`, each {COMMAND} command "
                    f"whose next code block prints the topic's attributes, with them, the policy among them as the "
                    f"JSON it is; `statements`, each statement whose Sid is {DEFAULT_SID} in any other code block, as "
                    f"the JSON it is.",
        },
        "outputs": outputs,
        "statements": statements,
    }


def fetch_all(fetch=fetch_url) -> dict[str, str]:
    """The guides' tables of contents and every page they list, by URL."""
    pages = Pages(fetch)
    build(pages)
    return pages.read


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, fetch_all, FIELDS, fetch, build,
                                "the Amazon SNS, EventBridge and Developer Tools console guides",
                                "sns-default-topic-policy-sync",
                                lambda built: f"{len(built['outputs'])} outputs, {len(built['statements'])} statements")


if __name__ == "__main__":
    sys.exit(main())
