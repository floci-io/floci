#!/usr/bin/env python3
"""Vendor what the AWS Resource Explorer API reference says each operation needs into
tools/aws/sources/resource-explorer-permissions.json, a source of the IAM tables.

The Service Reference lists the actions each operation is authorized by, BatchGetView by
resource-explorer-2:BatchGetView and resource-explorer-2:GetView, without saying when or on which resource each is
checked, and botocore does not say it either. Each operation's page of the API reference does, under "Minimum
permissions":

    To call this operation, you must have the following permissions:
    Action: resource-explorer-2:BatchGetView  Resource: No specific resource (*).
    Action: resource-explorer-2:GetView  Resource: the ARN of each view you want to retrieve.

    https://docs.aws.amazon.com/resource-explorer/latest/apireference/API_BatchGetView.html

This script reads the reference's list of operations and copies each operation's list as it stands, each action with
the words its page gives its resource. Nothing in the output is written by hand, and the generator reads it against the
Service Reference's authorized actions and botocore's requests.

Run from anywhere in the repo:
    python3 tools/aws/fetch_resource_explorer_permissions.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_resource_explorer_permissions.py --verify  # online: the file still says what they do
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

REFERENCE = "https://docs.aws.amazon.com/resource-explorer/latest/apireference/"
OPERATIONS_PAGE = REFERENCE + "API_Operations.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/resource-explorer-permissions.json"

# An operation the reference's list of operations links to.
OPERATION_RE = re.compile(r'href="\./API_(?P<operation>[A-Z][A-Za-z0-9]+)\.html"')
# The list under an operation's "Minimum permissions" heading, from its start to the page's end.
MINIMUM_RE = re.compile(r"<b>Minimum permissions</b>.*?(?P<list><ul class=\"itemizedlist\">.*)", re.S)
# A tag opening or closing a list or one of its items.
LIST_TAG_RE = re.compile(r"<(?P<closing>/?)(?P<tag>ul|li)\b[^>]*>")
# An item read: its action, then the paragraph giving its resource, and the list of words for it that may follow; other
# words may follow those.
ITEM_RE = re.compile(r'<li class="listitem">\s*<p>\s*<b>Action</b>:\s*<code class="code">(?P<action>[a-z0-9-]+:'
                     r'[A-Za-z0-9]+)</code>\s*</p>\s*<p>\s*<b>Resource</b>:(?P<resource>(?:(?!</p>).)*)</p>'
                     r'(?:\s*<div class="itemizedlist">\s*(?P<listed><ul class="itemizedlist">.*?</ul>)\s*</div>)?',
                     re.S)


def text(fragment: str) -> str:
    """A fragment of a page as text, spaces collapsed."""
    return re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", " ", fragment))).strip()


def body(page: str) -> str:
    """The page's own content, its navigation left out."""
    match = re.search(r'<div id="main-col-body">(?P<body>.*?)(?:<div class="prev-next"|$)', page, re.S)
    return match.group("body") if match else page


def read_operations(index: str) -> list[str]:
    """Each operation the reference lists, in its order."""
    found = list(dict.fromkeys(match.group("operation") for match in OPERATION_RE.finditer(body(index))))
    if not found:
        raise ValueError(f"{OPERATIONS_PAGE} lists no operation: its layout changed")
    return found


def items(listed: str) -> list[str]:
    """Each item of the list `listed` starts with, as it stands, the lists inside it kept whole, up to the list's
    end."""
    found, depth, start = [], 0, None
    for tag in LIST_TAG_RE.finditer(listed):
        closing = tag.group("closing") == "/"
        if tag.group("tag") == "ul":
            depth += -1 if closing else 1
            if depth == 0:
                break
        elif depth == 1 and not closing:
            start = tag.start()
        elif depth == 1 and start is not None:
            found.append(listed[start:tag.end()])
            start = None
    return found


def read_permissions(operation: str, page: str) -> list[dict]:
    """Each action the operation's page lists under "Minimum permissions", with the words it gives its resource; none
    for a page with no such list. Words a list under the resource gives (CreateView's) are its resource's. An item
    that does not start with its action and resource, as the others do, is refused, so a page whose layout changed for
    one item does not lose that permission."""
    listed = MINIMUM_RE.search(body(page))
    if listed is None:
        return []
    permissions = []
    for each in items(listed.group("list")):
        item = ITEM_RE.match(each)
        if item is None:
            raise ValueError(f"{REFERENCE}API_{operation}.html lists a minimum permission as {text(each)!r}, which "
                             f"gives no action and resource: its layout changed")
        permissions.append({"action": item.group("action"),
                            "resource": text(item.group("resource") + " " + (item.group("listed") or ""))})
    if not permissions:
        raise ValueError(f"{REFERENCE}API_{operation}.html lists minimum permissions with no action: its layout "
                         f"changed")
    return permissions


def build(index: str, pages: dict[str, str]) -> dict:
    operations = [{"operation": operation, "permissions": permissions} for operation in read_operations(index)
                  if (permissions := read_permissions(operation, pages[operation]))]
    if not any(len(entry["permissions"]) > 1 for entry in operations):
        raise ValueError(f"{REFERENCE} gives no operation more than one permission: its layout or its wording "
                         f"changed")
    return {
        "_source": {
            "pages": [OPERATIONS_PAGE] + [f"{REFERENCE}API_{entry['operation']}.html" for entry in operations],
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each operation's minimum permissions, as its page of the API reference lists them: each "
                    "action, with the words the page gives its resource, copied as they stand.",
        },
        "minimumPermissions": operations,
    }


def fetch_url(url: str) -> str:
    request = urllib.request.Request(url, headers={"User-Agent": "floci-tools"})
    with urllib.request.urlopen(request, timeout=60) as response:
        return response.read().decode("utf-8")


def fetch_all(fetch=fetch_url) -> tuple[str, dict[str, str]]:
    """The list of operations, and each operation's page."""
    index = fetch(OPERATIONS_PAGE)
    return index, {operation: fetch(f"{REFERENCE}API_{operation}.html") for operation in read_operations(index)}


def stale(vendored: dict, index: str, pages: dict[str, str]) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    built = build(index, pages)
    return any(vendored.get(key) != built[key] for key in built if key != "_source")


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the pages")
    args = parser.parse_args(argv)
    try:
        index, pages = fetch_all(fetch)
    except OSError as e:
        print(f"error: could not read the AWS Resource Explorer API reference ({e})", file=sys.stderr)
        return 2
    if args.verify:
        vendored = json.loads(OUTPUT.read_text(encoding="utf-8"))
        if stale(vendored, index, pages):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the AWS Resource Explorer API "
                  f"reference does: run tools/aws/fetch_resource_explorer_permissions.py and then make "
                  f"iam-request-resources-sync", file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the AWS Resource Explorer API reference")
        return 0
    built = build(index, pages)
    OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(built['minimumPermissions'])} operations)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
