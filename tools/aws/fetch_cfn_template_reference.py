#!/usr/bin/env python3
"""Vendor the AWS CloudFormation Template Reference into tools/aws/sources/cfn-template-reference.json, a source of the
IAM authorized actions table, with what it says the role a Fn::GetStackOutput names must be allowed.

The guide is read whole, every page its table of contents lists (`guide_corpus`), and this is derived from it:

- `getStackOutput`: the action the role of a Fn::GetStackOutput must be allowed on the stack it reads, from the
  function's page ("The ARN of an IAM role with cloudformation:DescribeStacks permissions on the referenced stack. This
  role must be assumable by the execution role of the stack being created or updated."), with the page and the
  sentence saying so.

It is read from a sentence the guide words exactly so, and a guide that words it otherwise is refused, so a reworded
guide fails rather than giving an action. Nothing in the output is written by hand.

Source:
    https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/toc-contents.json

Run from anywhere in the repo:
    python3 tools/aws/fetch_cfn_template_reference.py           # rewrite the vendored file
    python3 tools/aws/fetch_cfn_template_reference.py --verify  # online: the file still says what the guide does
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from collections.abc import Callable, Mapping
from datetime import datetime, timezone
from pathlib import Path

import guide_corpus
from vendored_sources import fetch_url

GUIDE = "https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/cfn-template-reference.json"
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
# What a refresh compares: the guide and what is read of it, not the date.
FIELDS = ("getStackOutput", "corpus")

ROLE_RE = re.compile(r"^The ARN of an IAM role with (?P<action>[a-z0-9-]+:[A-Za-z]+) permissions on the referenced "
                     r"stack\. This role must be assumable by the execution role of the stack being created or "
                     r"updated\.")


def get_stack_output(corpus: dict) -> dict:
    """The action the role a Fn::GetStackOutput names must be allowed on the stack it reads, with the page and the
    sentence saying so."""
    said = [(statement, match) for statement in corpus["statements"]
            for match in [ROLE_RE.match(statement["text"])] if match]
    if len(said) != 1 or said[0][0]["actions"] != [said[0][1].group("action")]:
        raise ValueError(f"the guide says what the role of a Fn::GetStackOutput must be allowed in {len(said)} places, "
                         f"not one naming it in code: it was reworded")
    statement, match = said[0]
    return {"page": statement["page"], "sentence": match.group(0), "action": match.group("action")}


def build(pages: Mapping[str, str]) -> dict:
    corpus = guide_corpus.corpus(pages)
    return {
        "_source": {
            "pages": [GUIDE + "toc-contents.json"],
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Every page of the AWS CloudFormation Template Reference its table of contents lists, its "
                    "statements, led lists, code blocks and tables copied as they stand (corpus), and the action the "
                    "role a Fn::GetStackOutput names must be allowed on the stack it reads.",
        },
        "getStackOutput": get_stack_output(corpus),
        "corpus": corpus,
    }


def fetch_all(fetch: Callable[[str], str] = fetch_url) -> dict[str, str]:
    """Every page of the guide, by URL, in its table of contents' order."""
    return guide_corpus.fetch_guide(GUIDE, fetch)


def stale(vendored: Mapping, pages: Mapping[str, str]) -> bool:
    """Whether the guide now gives something other than the vendored file, its date aside."""
    built = build(pages)
    return any(vendored.get(field) != built[field] for field in FIELDS)


def main(argv: list[str] | None = None, fetch: Callable[[str], str] = fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the guide")
    args = parser.parse_args(argv)
    try:
        pages = fetch_all(fetch)
    except OSError as e:
        print(f"error: could not read the AWS CloudFormation Template Reference ({e})", file=sys.stderr)
        return 2
    if args.verify:
        if stale(json.loads(OUTPUT.read_text(encoding="utf-8")), pages):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the guide does: run "
                  f"tools/aws/fetch_cfn_template_reference.py and then make iam-authorized-actions-sync",
                  file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the AWS CloudFormation Template Reference")
        return 0
    built = build(pages)
    OUTPUT.write_text(guide_corpus.dumps(built), encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(pages)} pages)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
