#!/usr/bin/env python3
"""Vendor every AddPermission example of the AWS Lambda developer guide that prints the statement Lambda added, into
tools/aws/sources/lambda-permission-outputs.json, a source of the Lambda permission conditions table.

The guide's pages grant a service or an account access to a function with the AWS CLI's add-permission, and some of
them print what Lambda answers, the statement it added to the function's resource-based policy:

    aws lambda add-permission --function-name my-function \\
    --statement-id iot-events --action "lambda:InvokeFunction" --principal iot.amazonaws.com \\
    --source-arn arn:aws:iot:us-east-1:123456789012:rule/my-rule \\
    --source-account 123456789012

    You should see the following output:

    {
        "Statement": "{\\"Sid\\":\\"iot-events\\", ... \\"Condition\\":{\\"ArnLike\\":{\\"AWS:SourceArn\\":
        \\"arn:aws:iot:us-east-1:123456789012:rule/my-rule\\"},\\"StringEquals\\":{\\"AWS:SourceAccount\\":
        \\"123456789012\\"}}}"
    }

    https://docs.aws.amazon.com/lambda/latest/dg/services-iot.html

This script reads every page the guide's table of contents lists and copies each add-permission command whose next
code block is such an output, with the statement it prints, as they stand: the command as its text reads, and the
statement as the JSON it is. A guide whose table of contents lists no page, or no page printing such an output, is
refused, so a reworked guide fails rather than leaving the table without a source. Nothing in the output is written by
hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_lambda_permission_outputs.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_lambda_permission_outputs.py --verify  # online: the file still says what they do
"""
from __future__ import annotations

import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_bedrock_reranking_permissions import Pages
from fetch_eks_conditions import fetch_url
from fetch_sns_source_keys import code_text, guide_pages

GUIDE = "https://docs.aws.amazon.com/lambda/latest/dg/"
TOC_PAGE = GUIDE + "toc-contents.json"
REPO_ROOT = Path(__file__).resolve().parents[2]
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
OUTPUT = REPO_ROOT / "tools/aws/sources/lambda-permission-outputs.json"
# What --verify compares, the file's date aside.
FIELDS = ("examples",)

COMMAND = "aws lambda add-permission"
CODE_BLOCK_RE = re.compile(r'<pre class="programlisting">(.*?)</pre>', re.S)


def printed_statement(text: str) -> dict | None:
    """The statement an add-permission output prints, as the JSON it is, or None for a block that is no such output. A
    statement printed as a string may be wrapped across lines inside it, as the SNS tutorial prints one."""
    try:
        output = json.loads(text, strict=False)
    except json.JSONDecodeError:
        return None
    statement = output.get("Statement") if isinstance(output, dict) else None
    if isinstance(statement, str):
        try:
            statement = json.loads(statement, strict=False)
        except json.JSONDecodeError:
            return None
    return statement if isinstance(statement, dict) else None


def page_examples(url: str, page: str) -> list[dict]:
    """Each add-permission command of a page whose next code block prints the statement Lambda added, with it."""
    blocks = [code_text(block) for block in CODE_BLOCK_RE.findall(page)]
    found = []
    for command, following in zip(blocks, blocks[1:]):
        statement = printed_statement(following) if command.startswith(COMMAND) else None
        if statement is not None:
            found.append({"page": url, "command": command, "statement": statement})
    return found


def examples(fetch) -> list[dict]:
    """Each add-permission example printing its statement, on every page the guide's table of contents lists."""
    found = [example for url in guide_pages(fetch(TOC_PAGE), GUIDE) for example in page_examples(url, fetch(url))]
    if not found:
        raise ValueError(f"no page {TOC_PAGE} lists prints the statement an add-permission command added: the "
                         f"guide's examples changed")
    return found


def build(fetch) -> dict:
    return {
        "_source": {
            "pages": [TOC_PAGE],
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each add-permission command of a page the AWS Lambda developer guide's table of contents lists "
                    "whose next code block prints the statement Lambda added to the function's resource-based "
                    "policy, as it stands: the command as its text reads, and the statement as the JSON it is.",
        },
        "examples": examples(fetch),
    }


def fetch_all(fetch=fetch_url) -> dict[str, str]:
    """The guide's table of contents and every page it lists, by URL."""
    pages = Pages(fetch)
    build(pages)
    return pages.read


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, fetch_all, FIELDS, fetch, build,
                                "the AWS Lambda developer guide", "lambda-permission-conditions-sync",
                                lambda built: f"{len(built['examples'])} examples")


if __name__ == "__main__":
    sys.exit(main())
