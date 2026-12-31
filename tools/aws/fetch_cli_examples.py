#!/usr/bin/env python3
"""Vendor the AWS CLI's examples of the namespaces granted them into tools/aws/sources/cli-examples.json, a source of
the request resource table.

botocore documents what each member of a request is, but where a member may name resources of several types, or its
name names none, it does not say which. The AWS CLI's examples show it, as a request and the answer to it:

    aws rds create-blue-green-deployment \\
        --blue-green-deployment-name my-blue-green-deployment \\
        --source arn:aws:rds:us-east-1:123456789012:cluster:my-aurora-mysql-cluster \\

    aws rds create-global-cluster \\
        --global-cluster-identifier myglobalcluster \\
    Output::
        {
            "GlobalCluster": {
                "GlobalClusterIdentifier": "myglobalcluster",
                "GlobalClusterArn": "arn:aws:rds::123456789012:global-cluster:myglobalcluster",

    https://github.com/aws/aws-cli/tree/develop/awscli/examples/rds

This script reads every example file of the CLI's directory of each namespace in CLIENTS, as the repository lists it,
and copies each command of one of the client's operations, with each option it gives a value naming a top-level member
of the operation's request in botocore (the member the CLI spells as the option, botocore's `xform_name`), its value as
it stands, several values as a list; and the JSON the example shows the command answering, as it stands, or None where
it shows none or something else (an error). An option naming no member of the request (`--cli-read-timeout`) and an
option giving no value (a flag, `--skip-final-snapshot`) are not copied. Beside them it copies the examples of the
client's API reference that botocore ships (`examples-1.json`), each request's top-level members holding a string or a
list of strings and its answer, as they stand; and each command of every page of the user guides in GUIDES, as their
tables of contents list them, copied the same way, its answer the JSON of the next code block of the page where that
block holds JSON and no other command comes first:

    aws rds delete-data-group \
        --data-group-identifier dg-a1b2c3d4-5678-90ab-cdef-EXAMPLE11111
    {
        "DataGroupIdentifier": "dg-a1b2c3d4-5678-90ab-cdef-EXAMPLE11111",
        "DataGroupArn": "arn:aws:rds:us-east-1:111122223333:data-group:dg-a1b2c3d4-5678-90ab-cdef-EXAMPLE11111",

    https://docs.aws.amazon.com/AmazonRDS/latest/AuroraUserGuide/aurora-data-groups-deleting.html

A block may show the answer right below its command instead, before the next command. A command whose `--query`
reshapes its answer has no answer copied: the names of what it shows are the example's own. A block continuing a command
onto the next line ends the line in a backslash, or a caret on Windows. A guide's command whose words do not split, as a
quote it leaves open, is left out: it gives no values. Nothing in the output is written by hand: the generator reads
what the values show.

Run from anywhere in the repo:
    python3 tools/aws/fetch_cli_examples.py           # rewrite the vendored file from the examples
    python3 tools/aws/fetch_cli_examples.py --verify  # online: the file still says what the examples do
"""
from __future__ import annotations

import argparse
import html
import json
import re
import shlex
import sys
import textwrap
from collections.abc import Callable, Mapping
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
from pathlib import Path

from fetch_sns_source_keys import guide_pages
from regen_partitions import resolve_botocore_data
from regen_query_services import latest_model_dir, load_model
from vendored_sources import fetch_url

# The namespaces the source is granted for, each with the botocore client whose CLI commands are its examples.
CLIENTS = {
    "rds": "rds",
}
# The user guides of each granted namespace whose every page is read for the client's commands.
GUIDES = {
    "rds": ("https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/",
            "https://docs.aws.amazon.com/AmazonRDS/latest/AuroraUserGuide/"),
}
LISTING = "https://api.github.com/repos/aws/aws-cli/contents/awscli/examples/{client}?ref=develop"
EXAMPLE = "https://raw.githubusercontent.com/aws/aws-cli/develop/awscli/examples/{client}/{name}"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/cli-examples.json"

# A command of the client's, at the start of an indented line, its options on the lines a backslash continues it onto.
COMMAND_RE = re.compile(r"^(?P<indent>[ \t]+)aws (?P<client>[a-z0-9-]+) (?P<command>[a-z0-9-]+)\b(?P<rest>.*)$")
OUTPUT_HEADING = "Output::"
# A command of a guide's code block, at the start of a line past any prompt, the lines it continues onto joined, global
# options before its client or its command (`aws rds --region us-east-1 failover-global-cluster`, or
# `--region=us-east-1`); and the code blocks of a guide's page.
GUIDE_START_RE = re.compile(r"^\s*(?:\$\s+)?aws\s")
GUIDE_COMMAND_RE = re.compile(r"^\s*(?:\$\s+)?aws\s+(?:--[a-z0-9-]+(?:=\S+|\s+[^-\s]\S*)\s+)*(?P<client>[a-z0-9-]+)"
                              r"\s+(?:--[a-z0-9-]+(?:=\S+|\s+[^-\s]\S*)\s+)*(?P<command>[a-z0-9-]+)\b(?P<rest>.*)$")
CODE_BLOCK_RE = re.compile(r"<pre\b[^>]*>(.*?)</pre>", re.S)
TAG_RE = re.compile(r"<[^>]+>")
CONTINUED = ("\\", "^")
RESHAPED = "--query"


def commands(model: Mapping) -> dict[str, str]:
    """The client's operations by the command the CLI spells each as."""
    from botocore import xform_name
    return {xform_name(name, "-"): name for name in model["operations"]}


def options(model: Mapping, operation: str) -> dict[str, str]:
    """The top-level members of the operation's request by the option the CLI spells each as."""
    from botocore import xform_name
    spec = model["operations"][operation]
    if "input" not in spec:
        return {}
    return {f"--{xform_name(name, '-')}": name for name in model["shapes"][spec["input"]["shape"]].get("members", {})}


def words(tokens: list[str]) -> list[str]:
    """The command's words, an option given as `--option=value` split into the option and its value, as the AWS CLI
    reads both spellings."""
    split = []
    for token in tokens:
        option, equals, value = token.partition("=")
        split += [option, value] if token.startswith("--") and equals else [token]
    return split


def request_values(tokens: list[str], named: Mapping[str, str]) -> dict[str, str | list[str]]:
    """Each option of the command naming a member that gives a value, by the member, its value as it stands and
    several of them as a list."""
    values: dict[str, str | list[str]] = {}
    at = 0
    while at < len(tokens):
        option = tokens[at]
        at += 1
        given = []
        while at < len(tokens) and not tokens[at].startswith("--"):
            given.append(tokens[at])
            at += 1
        if option in named and given:
            values[named[option]] = given[0] if len(given) == 1 else given
    return values


def answer(lines: list[str]) -> object | None:
    """The JSON of the indented block the lines start with, past blank lines, or None where it holds none."""
    block = []
    for line in lines:
        if line.strip() and not line[:1].isspace():
            break
        block.append(line)
    try:
        return json.loads(textwrap.dedent("\n".join(block)))
    except ValueError:
        return None


def examples(page: str, client: str, model: Mapping, url: str) -> list[dict]:
    """Each command of the page naming one of the client's operations, with its request's values and its answer."""
    by_command = commands(model)
    lines = page.splitlines()
    found = []
    at = 0
    while at < len(lines):
        started = COMMAND_RE.match(lines[at])
        at += 1
        if started is None or started.group("client") != client or started.group("command") not in by_command:
            continue
        text = started.group("rest")
        while text.rstrip().endswith("\\") and at < len(lines):
            text = text.rstrip()[:-1] + " " + lines[at].strip()
            at += 1
        operation = by_command[started.group("command")]
        try:
            tokens = words(shlex.split(text))
        except ValueError:
            raise ValueError(f"{url}: a command of {operation} does not split into words: its layout changed")
        shown = None
        for later in range(at, len(lines)):
            if COMMAND_RE.match(lines[later]):
                break
            if lines[later].strip() == OUTPUT_HEADING:
                shown = answer(lines[later + 1:])
                break
        found.append({"operation": operation, "page": url, "request": request_values(tokens, options(model, operation)),
                      "response": None if RESHAPED in tokens else shown})
    return found


def block_commands(block: str, client: str, by_command: Mapping[str, str]) -> list[tuple[str, list[str], object]]:
    """Each command of the client's operations a guide's code block holds, with its words, lines it continues joined,
    and the JSON of the lines below it before the next command, or None where they hold none. A command whose words do
    not split is left out."""
    lines = block.splitlines()
    found = []
    at = 0
    while at < len(lines):
        if GUIDE_START_RE.match(lines[at]) is None:
            at += 1
            continue
        text = lines[at]
        at += 1
        while text.rstrip().endswith(CONTINUED) and at < len(lines):
            text = text.rstrip()[:-1] + " " + lines[at].strip()
            at += 1
        below = at
        while at < len(lines) and GUIDE_START_RE.match(lines[at]) is None:
            at += 1
        started = GUIDE_COMMAND_RE.match(text)
        if started is None or started.group("client") != client or started.group("command") not in by_command:
            continue
        try:
            tokens = words(shlex.split(started.group("rest")))
        except ValueError:
            continue
        try:
            shown = json.loads("\n".join(lines[below:at])) if "".join(lines[below:at]).strip() else None
        except ValueError:
            shown = None
        found.append((by_command[started.group("command")], tokens, shown))
    return found


def guide_examples(page: str, client: str, model: Mapping, url: str) -> list[dict]:
    """Each command of a guide's page naming one of the client's operations, with its request's values and the JSON
    below it in its code block, or else, for a block's last command, of the next code block of the page, where it holds
    JSON and no other command comes first."""
    by_command = commands(model)
    found = []
    pending: dict | None = None
    for raw in CODE_BLOCK_RE.findall(page):
        block = html.unescape(TAG_RE.sub("", raw))
        held = block_commands(block, client, by_command)
        if held:
            pending = None
            for operation, tokens, shown in held:
                reshaped = RESHAPED in tokens
                example = {"operation": operation, "page": url,
                           "request": request_values(tokens, options(model, operation)),
                           "response": None if reshaped else shown}
                found.append(example)
                pending = example if not reshaped and shown is None else None
            continue
        if pending is not None:
            try:
                pending["response"] = json.loads(block)
            except ValueError:
                pass
            pending = None
    return found


def reference_examples(shipped: Mapping, label: str) -> list[dict]:
    """Each example of the client's API reference botocore ships, its request's top-level members holding a string or
    a list of strings, and its answer, as they stand."""
    found = []
    for operation, listed in sorted(shipped.get("examples", {}).items()):
        for example in listed:
            request = {member: value for member, value in example.get("input", {}).items()
                       if isinstance(value, str)
                       or isinstance(value, list) and value and all(isinstance(each, str) for each in value)}
            found.append({"operation": operation, "page": label, "request": request,
                          "response": example.get("output")})
    return found


def build(pages: Mapping[str, Mapping[str, str]], models: Mapping[str, Mapping],
          shipped: Mapping[str, tuple[str, Mapping]], guides: Mapping[str, Mapping[str, str]]) -> dict:
    return {
        "_source": {
            "pages": [LISTING.format(client=CLIENTS[namespace]) for namespace in sorted(pages)]
            + [guide + "toc-contents.json" for namespace in sorted(guides) for guide in GUIDES[namespace]],
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each command of each example file of the AWS CLI's directory of the client, with the value each "
                    "option gives a top-level member of the operation's request, by the member, and the JSON the "
                    "example shows it answering; each example of the client's API reference botocore ships; and "
                    "each command of every page of the namespace's user guides with the JSON of the code block "
                    "following it; copied as they stand. A command whose --query reshapes its answer has none copied.",
        },
        "namespaces": {namespace: {"client": CLIENTS[namespace],
                                   "examples": [found for url, page in sorted(by_url.items())
                                                for found in examples(page, CLIENTS[namespace], models[namespace],
                                                                      url)]
                                   + reference_examples(shipped[namespace][1], shipped[namespace][0])
                                   + [found for url, page in sorted(guides.get(namespace, {}).items())
                                      for found in guide_examples(page, CLIENTS[namespace], models[namespace], url)]}
                       for namespace, by_url in sorted(pages.items())},
    }


def client_models() -> dict[str, Mapping]:
    data, _ = resolve_botocore_data(None)
    return {namespace: load_model(latest_model_dir(data, client)) for namespace, client in CLIENTS.items()}


def shipped_examples() -> dict[str, tuple[str, Mapping]]:
    """Each granted namespace's client's `examples-1.json`, by the path botocore ships it at, or none where it ships
    none."""
    data, provenance = resolve_botocore_data(None)
    found = {}
    for namespace, client in CLIENTS.items():
        directory = latest_model_dir(data, client)
        path = directory / "examples-1.json"
        label = f"{provenance.split(' (', 1)[0]} {client}/{directory.name}/examples-1.json"
        found[namespace] = (label, json.loads(path.read_text(encoding="utf-8")) if path.is_file() else {})
    return found


def fetch_all(fetch: Callable[[str], str] = fetch_url) -> tuple[dict[str, dict[str, str]], dict[str, dict[str, str]]]:
    """Each granted namespace's example files by URL, every file of the CLI's directory of its client as the repository
    lists it; and its guides' pages by URL, every page their tables of contents list."""
    pages: dict[str, dict[str, str]] = {}
    guides: dict[str, dict[str, str]] = {}
    for namespace, client in CLIENTS.items():
        listing = json.loads(fetch(LISTING.format(client=client)))
        if not isinstance(listing, list) or not listing:
            raise ValueError(f"{LISTING.format(client=client)} lists no example: its layout changed")
        urls = [EXAMPLE.format(client=client, name=entry["name"]) for entry in listing
                if entry.get("type") == "file" and entry["name"].endswith(".rst")]
        with ThreadPoolExecutor(max_workers=8) as pool:
            pages[namespace] = dict(zip(urls, pool.map(fetch, urls), strict=True))
    for namespace, listed in GUIDES.items():
        urls = [url for guide in listed for url in guide_pages(fetch(guide + "toc-contents.json"), guide)]
        with ThreadPoolExecutor(max_workers=8) as pool:
            guides[namespace] = dict(zip(urls, pool.map(fetch, urls), strict=True))
    return pages, guides


def stale(vendored: Mapping, pages: Mapping[str, Mapping[str, str]], guides: Mapping[str, Mapping[str, str]]) -> bool:
    """Whether the examples now give something other than the vendored file, its date aside."""
    built = build(pages, client_models(), shipped_examples(), guides)
    return any(vendored.get(key) != built[key] for key in built if key != "_source")


def main(argv: list[str] | None = None, fetch: Callable[[str], str] = fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the examples")
    args = parser.parse_args(argv)
    try:
        pages, guides = fetch_all(fetch)
    except OSError as e:
        print(f"error: could not read the AWS CLI's examples ({e})", file=sys.stderr)
        return 2
    if args.verify:
        if stale(json.loads(OUTPUT.read_text(encoding="utf-8")), pages, guides):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the AWS CLI's examples do: run "
                  f"tools/aws/fetch_cli_examples.py and then make iam-request-resources-sync", file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the AWS CLI's examples")
        return 0
    built = build(pages, client_models(), shipped_examples(), guides)
    OUTPUT.write_text(json.dumps(built, indent=1) + "\n", encoding="utf-8")
    count = sum(len(entry["examples"]) for entry in built["namespaces"].values())
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({count} examples over {len(built['namespaces'])} namespaces)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
