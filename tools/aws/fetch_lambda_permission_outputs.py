#!/usr/bin/env python3
"""Vendor every AddPermission example of the AWS Lambda developer guide that shows the statement Lambda adds, and the
condition keys of the actions they grant, into tools/aws/sources/lambda-permission-outputs.json, a source of the Lambda
permission conditions table.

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

Others print the policy first and the commands creating its statements after it ("You can create this resource-based
policy through the console, or you can use the following command"), as the page on function URLs does:

    "Condition": {"Bool": {"lambda:InvokedViaFunctionUrl": "true"}}

    aws lambda add-permission --function-name my-function --statement-id UrlPolicyInvokeFunction \\
      --action lambda:InvokeFunction --principal 444455556666 --invoked-via-function-url

    https://docs.aws.amazon.com/lambda/latest/dg/urls-auth.html

This script reads every page the guide's table of contents lists and copies, as they stand:

- `examples`: each add-permission command whose next code block is such an output, with the statement it prints.
- `policies`: each other add-permission command with each statement of a policy its page prints that grants the action
  the command does under a condition the command gives whole: every key of the condition is, after its prefix, an
  option of the command, with the value the statement holds, an option given no value being "true".
- `keys`: each condition key AWS's Service Reference gives an action those statements grant, with the key's types and
  those actions, which no page has to print a statement for.

A guide whose table of contents lists no page, or no page printing an output, is refused, and so is a reference giving
none of the actions a key, so a reworked source fails rather than leaving the table without one. Nothing in the output
is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_lambda_permission_outputs.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_lambda_permission_outputs.py --verify  # online: the file still says what they do
"""
from __future__ import annotations

import json
import shlex
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_bedrock_reranking_permissions import Pages
from fetch_eks_conditions import fetch_url
from fetch_sns_source_keys import CODE_BLOCK_RE, code_text, guide_pages

GUIDE = "https://docs.aws.amazon.com/lambda/latest/dg/"
TOC_PAGE = GUIDE + "toc-contents.json"
REFERENCE = "https://servicereference.us-east-1.amazonaws.com/v1/lambda/lambda.json"
REPO_ROOT = Path(__file__).resolve().parents[2]
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
OUTPUT = REPO_ROOT / "tools/aws/sources/lambda-permission-outputs.json"
# What --verify compares, the file's date aside.
FIELDS = ("examples", "policies", "keys")

COMMAND = "aws lambda add-permission"


def options(command: str) -> dict[str, str]:
    """Each option a command gives, by its name without the leading hyphens, with its value, "true" for one given
    none."""
    words = shlex.split(command.replace("\\\n", " "))
    return {word[2:]: following if following is not None and not following.startswith("--") else "true"
            for word, following in zip(words, [*words[1:], None]) if word.startswith("--")}


def member_name(name: str) -> str:
    """An option or a condition key as the name of a member, letter case, hyphens and prefix aside: `source-arn` and
    `AWS:SourceArn` as `sourcearn`."""
    return name.split(":", 1)[-1].replace("-", "").lower()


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


def policy_statements(text: str) -> list[dict]:
    """The statements of the policy a code block prints, none for a block that is no policy."""
    try:
        policy = json.loads(text)
    except json.JSONDecodeError:
        return []
    statements = policy.get("Statement") if isinstance(policy, dict) else None
    return [statement for statement in statements if isinstance(statement, dict)] \
        if isinstance(statements, list) else []


def granted_actions(statement: dict) -> list[str]:
    """The actions a statement grants, which it gives as one or as a list."""
    actions = statement["Action"]
    return [actions] if isinstance(actions, str) else actions


def created_by(statement: dict, command: str) -> bool:
    """Whether a statement grants the action `command` does under a condition the command gives whole."""
    given = {member_name(option): value for option, value in options(command).items()}
    held = [(member_name(key), value) for entries in (statement.get("Condition") or {}).values()
            for key, value in entries.items()]
    return statement.get("Effect") == "Allow" and statement.get("Action") == given.get("action") and bool(held) \
        and all(given.get(name) == value for name, value in held)


def page_examples(url: str, page: str) -> tuple[list[dict], list[dict]]:
    """Each add-permission command of a page whose next code block prints the statement Lambda added, with it; and each
    other one with each statement of the page's policies it creates."""
    blocks = [code_text(block) for block in CODE_BLOCK_RE.findall(page)]
    statements = [statement for block in blocks for statement in policy_statements(block)]
    printed, policies = [], []
    for command, following in zip(blocks, [*blocks[1:], ""]):
        if not command.startswith(COMMAND):
            continue
        statement = printed_statement(following)
        if statement is not None:
            printed.append({"page": url, "command": command, "statement": statement})
            continue
        policies += [{"page": url, "command": command, "statement": created} for created in statements
                     if created_by(created, command)]
    return printed, policies


def examples(fetch) -> tuple[list[dict], list[dict]]:
    """Each add-permission example showing its statement, on every page the guide's table of contents lists: those
    printing Lambda's answer, and those creating a statement of a policy the page prints."""
    printed, policies = [], []
    for url in guide_pages(fetch(TOC_PAGE), GUIDE):
        answered, created = page_examples(url, fetch(url))
        printed += answered
        policies += created
    if not printed:
        raise ValueError(f"no page {TOC_PAGE} lists prints the statement an add-permission command added: the "
                         f"guide's examples changed")
    return printed, policies


def granted_keys(reference: dict, granted: set[str]) -> list[dict]:
    """Each condition key the Service Reference gives an action of `granted`, with its types and those actions."""
    taken: dict[str, list[str]] = {}
    for action in reference["Actions"]:
        name = f"{reference['Name']}:{action['Name']}"
        for key in (action.get("ActionConditionKeys") or []) if name in granted else []:
            taken.setdefault(key, []).append(name)
    if not taken:
        raise ValueError(f"{REFERENCE} gives none of {', '.join(sorted(granted))} a condition key: its layout changed")
    types = {key["Name"]: key["Types"] for key in reference["ConditionKeys"]}
    return [{"key": key, "types": types[key], "actions": sorted(actions)} for key, actions in sorted(taken.items())]


def build(fetch) -> dict:
    printed, policies = examples(fetch)
    granted = {action for example in [*printed, *policies] for action in granted_actions(example["statement"])}
    return {
        "_source": {
            "pages": [TOC_PAGE, REFERENCE],
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each add-permission command of a page the AWS Lambda developer guide's table of contents lists "
                    "whose next code block prints the statement Lambda added to the function's resource-based "
                    "policy (`examples`), and each other one with each statement of a policy the page prints that it "
                    "creates (`policies`), as they stand: the command as its text reads, and the statement as the "
                    "JSON it is; and each condition key the Service Reference gives an action they grant (`keys`).",
        },
        "examples": printed,
        "policies": policies,
        "keys": granted_keys(json.loads(fetch(REFERENCE)), granted),
    }


def fetch_all(fetch=fetch_url) -> dict[str, str]:
    """The guide's table of contents, every page it lists and the Service Reference, by URL."""
    pages = Pages(fetch)
    build(pages)
    return pages.read


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, fetch_all, FIELDS, fetch, build,
                                "the AWS Lambda developer guide", "lambda-permission-conditions-sync",
                                lambda built: f"{len(built['examples'])} examples, {len(built['policies'])} policy "
                                              f"statements, {len(built['keys'])} keys")


if __name__ == "__main__":
    sys.exit(main())
