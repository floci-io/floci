#!/usr/bin/env python3
"""Regenerate src/main/resources/aws/sns-default-topic-policy.json, the policy Amazon SNS gives a new topic, from
tools/aws/sources/sns-default-topic-policy.json.

The vendored source (fetch_sns_default_topic_policy.py) copies each get-topic-attributes output AWS's guides print,
and each other statement they print as a topic's default one. The policy written is the one the Amazon SNS developer
guide's output prints, the guide of the service whose topic it is, as it prints it (the EventBridge user guide's
output prints another, under `AWS:SourceAccount`; it is copied, not read). Where the policy holds the example topic's
own values, the table says so, for a topic's own to be written there:
- `topicArn`: each place holding the topic's ARN, the output's `TopicArn` attribute;
- `owner`: each place holding the account that owns the topic, the output's `Owner` attribute; and each condition
  value holding neither, when the other printings of the same statement (its Sid, Effect, Principal and actions)
  give that operator and key too, each of them the account of the topic it names as its `Resource`. The SNS
  developer guide's output gives `AWS:SourceOwner` 13 digits, no account; the EventBridge and Developer Tools console
  guides give the owner's.
A condition value holding neither with no such printing is refused, as are a guide printing no output and two
outputs printing different policies. The policy's other strings (its version, ids, principal and actions) are AWS's
own: nothing here is written by hand. `--check` is offline: the file is what the vendored source gives.

Run from anywhere in the repo:
    python3 tools/aws/regen_sns_default_topic_policy.py          # rewrite the generated file
    python3 tools/aws/regen_sns_default_topic_policy.py --check  # offline: the file is what its source gives
"""
from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

from request_shapes import REPO_ROOT, generator_name, render

OUTPUT = REPO_ROOT / "src/main/resources/aws/sns-default-topic-policy.json"
SOURCE = REPO_ROOT / "tools/aws/sources/sns-default-topic-policy.json"
# The guide whose output's policy is written: the one of the service whose topic it is.
GUIDE = "https://docs.aws.amazon.com/sns/latest/dg/"
TOPIC_ARN = "topicArn"
OWNER = "owner"


def leaves(node: object, path: tuple = ()):
    """Each string of a document with the path to it, its object members by name and list items by index."""
    if isinstance(node, dict):
        for name, value in node.items():
            yield from leaves(value, path + (name,))
    elif isinstance(node, list):
        for index, value in enumerate(node):
            yield from leaves(value, path + (index,))
    elif isinstance(node, str):
        yield path, node


def at(document: object, path: tuple) -> object:
    for step in path:
        document = document[step]
    return document


def account(arn: object) -> str | None:
    """The account an ARN names, or None for a value that is no ARN."""
    parts = arn.split(":", 5) if isinstance(arn, str) else []
    return parts[4] if len(parts) == 6 and parts[0] == "arn" else None


def actions(statement: dict) -> frozenset:
    action = statement.get("Action")
    return frozenset([action] if isinstance(action, str) else action or [])


def same_statement(one: dict, other: dict) -> bool:
    """Whether two printings are of the same statement: its Sid, Effect, Principal and actions, in any order."""
    return (all(one.get(field) == other.get(field) for field in ("Sid", "Effect", "Principal"))
            and actions(one) == actions(other))


def owners_under(statement: dict, operator: str, key: str, statements: list[dict]) -> list[str]:
    """The pages of the other printings of `statement` giving `operator` `key` the account of the topic each names as
    its Resource; refused when there are none or one gives another value."""
    pages = []
    for printed in statements:
        given = (printed["statement"].get("Condition") or {}).get(operator) or {}
        if not same_statement(statement, printed["statement"]) or key not in given:
            continue
        if given[key] != account(printed["statement"].get("Resource")):
            raise ValueError(f"{printed['page']} gives {operator} {key} {given[key]!r}, not the account of its "
                             f"topic")
        pages.append(printed["page"])
    if not pages:
        raise ValueError(f"no other printing of the default statement gives {operator} {key}, whose value names "
                         f"neither the topic nor its owner")
    return pages


def places(output: dict, statements: list[dict]) -> tuple[dict[str, list[list]], list[str]]:
    """The places of the output's policy holding the topic's ARN and its owner's account, with the pages of the other
    printings read to tell a condition's value is the owner's."""
    attributes = output["attributes"]
    policy = attributes["Policy"]
    found: dict[str, list[list]] = {TOPIC_ARN: [], OWNER: []}
    pages: list[str] = []
    for path, value in leaves(policy):
        if value == attributes["TopicArn"]:
            found[TOPIC_ARN].append(list(path))
        elif value == attributes["Owner"]:
            found[OWNER].append(list(path))
        elif "Condition" in path:
            condition = path.index("Condition")
            if len(path) < condition + 3:
                raise ValueError(f"{output['page']}: the condition at {list(path)} is no operator's key")
            operator, key = path[condition + 1], path[condition + 2]
            pages += owners_under(at(policy, path[:condition]), operator, key, statements)
            found[OWNER].append(list(path))
    if not found[TOPIC_ARN]:
        raise ValueError(f"{output['page']}: the policy names not the topic {attributes['TopicArn']}")
    return found, pages


def template(policy: object, found: dict[str, list[list]]) -> object:
    """The policy with each place holding the topic's own value named for what it holds, to compare two outputs."""
    copy = json.loads(json.dumps(policy))
    for name, paths in found.items():
        for path in paths:
            at(copy, tuple(path[:-1]))[path[-1]] = "{" + name + "}"
    return copy


def build(source: dict, generator: str) -> dict:
    outputs = [output for output in source["outputs"] if output["page"].startswith(GUIDE)]
    if not outputs:
        raise ValueError(f"no page of {GUIDE} prints the attributes a get-topic-attributes command read")
    read = [places(output, source["statements"]) for output in outputs]
    templates = [template(output["attributes"]["Policy"], found) for output, (found, _) in zip(outputs, read)]
    if any(other != templates[0] for other in templates[1:]):
        raise ValueError(f"the outputs of {GUIDE} print different policies")
    found, _ = read[0]
    return {
        "_source": {
            "source": str(SOURCE.relative_to(REPO_ROOT)),
            "pages": sorted({output["page"] for output in outputs} | {page for _, pages in read for page in pages}),
            "generator": generator,
            "note": "The policy Amazon SNS gives a new topic, as the Amazon SNS developer guide's get-topic-attributes "
                    "output prints it. `topicArn` and `owner` list the places holding the example topic's ARN and "
                    "the account that owns it, each a path of member names and item indexes, for a topic's own to be "
                    "written there; a condition value holding neither is the owner's where the other printings of "
                    "the statement give the account of their topic under its key.",
        },
        "policy": outputs[0]["attributes"]["Policy"],
        TOPIC_ARN: found[TOPIC_ARN],
        OWNER: found[OWNER],
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--check", action="store_true", help="offline: the file is what its source gives")
    parser.add_argument("--output", type=Path, default=OUTPUT, help=argparse.SUPPRESS)
    args = parser.parse_args(argv)
    try:
        source = json.loads(SOURCE.read_text(encoding="utf-8"))
        fresh = render(build(source, generator_name(__file__)))
        current = args.output.read_text(encoding="utf-8") if args.check else None
    except OSError as e:
        print(f"error: could not read a source ({e})", file=sys.stderr)
        return 2
    except (ValueError, KeyError) as e:
        print(f"error: {e}", file=sys.stderr)
        return 1
    if args.check:
        if current != fresh:
            print(f"error: {args.output} is not what its source gives; run make sns-default-topic-policy-sync",
                  file=sys.stderr)
            return 1
        print(f"{args.output.name}: matches the vendored guides")
        return 0
    args.output.write_text(fresh, encoding="utf-8")
    shown = args.output.relative_to(REPO_ROOT) if args.output.is_relative_to(REPO_ROOT) else args.output
    print(f"wrote {shown}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
