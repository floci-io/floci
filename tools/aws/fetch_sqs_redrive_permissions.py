#!/usr/bin/env python3
"""Vendor what the Amazon SQS developer guide and API reference say a dead-letter queue redrive is checked as into
tools/aws/sources/sqs-redrive-permissions.json, a source of the IAM tables.

The Service Reference lists the actions each message move task operation is authorized by, StartMessageMoveTask by
sqs:StartMessageMoveTask, sqs:ReceiveMessage, sqs:DeleteMessage, sqs:GetQueueAttributes and sqs:SendMessage, without
saying which queue of the request each is checked on, and botocore does not say it either. The developer guide's
table of the minimum permissions for a redrive does, a row for each task:

    To start a message redrive: Add the sqs:StartMessageMoveTask, sqs:ReceiveMessage, sqs:DeleteMessage, and
    sqs:GetQueueAttributes of the dead-letter queue. ... Add the sqs:SendMessage of the destination queue.

    https://docs.aws.amazon.com/AWSSimpleQueueService/latest/SQSDeveloperGuide/sqs-configure-dead-letter-queue-redrive.html

and the API reference's pages on the operations say which parameter names each queue:

    SourceArn: The ARN of the queue that contains the messages to be moved to another queue. Currently, only ARNs of
    dead-letter queues (DLQs) whose sources are other Amazon SQS queues are accepted.

    DestinationArn: The ARN of the queue that receives the moved messages. You can use this field to specify the
    destination queue where you would like to redrive messages.

    https://docs.aws.amazon.com/AWSSimpleQueueService/latest/APIReference/API_StartMessageMoveTask.html

This script copies each row of the table as it stands, with each action it names and the queue it names it of, and
each parameter sentence of the pages naming a queue the table names, with its operation and parameter. A sentence of
a row naming no sqs: action, as its KMS ones, is copied with the row but not read. Nothing in the output is written by
hand, and the generator reads it against botocore's requests.

Run from anywhere in the repo:
    python3 tools/aws/fetch_sqs_redrive_permissions.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_sqs_redrive_permissions.py --verify  # online: the file still says what the pages do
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

GUIDE_PAGE = ("https://docs.aws.amazon.com/AWSSimpleQueueService/latest/SQSDeveloperGuide/"
              "sqs-configure-dead-letter-queue-redrive.html")
API_PAGES = {operation: f"https://docs.aws.amazon.com/AWSSimpleQueueService/latest/APIReference/API_{operation}.html"
             for operation in ("CancelMessageMoveTask", "ListMessageMoveTasks", "StartMessageMoveTask")}
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/sqs-redrive-permissions.json"

# The table's header, which says what its rows give.
HEADER = ("Minimum Permissions", "Required API methods")
# A sentence of a row giving the sqs: actions of a queue the request names.
ADD_RE = re.compile(r"\bAdd the (?P<actions>sqs:[A-Za-z]+(?:, sqs:[A-Za-z]+)*(?:,? and sqs:[A-Za-z]+)?) of the "
                    r"(?P<queue>[a-z-]+(?: [a-z-]+)* queue)\.")
# The sentences of a parameter's description naming the queue it holds, as the table names that queue.
QUEUE_SENTENCES = (
    re.compile(r"\bCurrently, only ARNs of (?P<queue>dead-letter queue)s \(DLQs\) whose sources are other Amazon SQS "
               r"queues are accepted\."),
    re.compile(r"\bYou can use this field to specify the (?P<queue>destination queue) where you would like to "
               r"redrive messages\."),
)
OPERATION_RE = re.compile(r'<h1 class="topictitle" id="API_(?P<operation>[A-Za-z]+)">(?P=operation)</h1>')
REQUEST_PARAMETERS_RE = re.compile(r'<h2 id="API_[A-Za-z]+_RequestParameters">(?P<section>.*?)(?:<h2|$)', re.S)
# A parameter of the section: its name in bold in its term, then its description.
PARAMETER_RE = re.compile(r'<dt[^>]*><span class="term">\s*<b>\s*(?:<a[^>]*>)?(?P<member>[A-Za-z0-9]+)(?:</a>)?\s*</b>'
                          r'\s*</span></dt>(?:\s*<dt>(?:(?!<dd>).)*?</dt>)*\s*<dd>(?P<description>.*?)</dd>', re.S)


def text(fragment: str) -> str:
    """A fragment of a page as text, spaces collapsed, and none left before a mark an inline tag ends ahead of."""
    collapsed = re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", " ", fragment))).strip()
    return re.sub(r" (?=[.,;)])", "", re.sub(r"\( ", "(", collapsed))


def body(page: str) -> str:
    """The page's own content, its navigation left out."""
    match = re.search(r'<div id="main-col-body">(?P<body>.*?)(?:<div class="prev-next"|$)', page, re.S)
    return match.group("body") if match else page


def read_tasks(page: str) -> list[dict]:
    """Each row of the guide's table of a redrive's minimum permissions, with each sqs: action a sentence of it names
    and the queue it names it of, in the row's order."""
    for table in re.findall(r"<table.*?</table>", body(page), re.S):
        rows = [[text(cell) for cell in re.findall(r"<t[hd][^>]*>(.*?)</t[hd]>", row, re.S)]
                for row in re.findall(r"<tr>(.*?)</tr>", table, re.S)]
        if not rows or tuple(rows[0]) != HEADER:
            continue
        tasks = []
        for row in rows[1:]:
            if len(row) != 2:
                raise ValueError(f"{GUIDE_PAGE}'s table of minimum permissions has a row of {len(row)} cells: its "
                                 f"layout changed")
            permissions = [{"action": action, "queue": added.group("queue")}
                           for added in ADD_RE.finditer(row[1])
                           for action in re.split(r",? and |, ", added.group("actions"))]
            if not permissions:
                raise ValueError(f"{GUIDE_PAGE} says '{row[1]}' for '{row[0]}', which names no sqs: action of a "
                                 f"queue: its wording changed")
            tasks.append({"task": row[0], "sentence": row[1], "permissions": permissions})
        return tasks
    raise ValueError(f"{GUIDE_PAGE} has no table of a redrive's minimum permissions: its layout changed")


def read_queues(operation: str, page: str) -> list[dict]:
    """Each request parameter of the operation's page whose description names a queue the guide's table names."""
    titled = OPERATION_RE.search(body(page))
    if titled is None or titled.group("operation") != operation:
        raise ValueError(f"{API_PAGES[operation]} is not the page of {operation}: its layout changed")
    section = REQUEST_PARAMETERS_RE.search(body(page))
    if section is None:
        raise ValueError(f"{API_PAGES[operation]} has no request parameters: its layout changed")
    found = []
    for parameter in PARAMETER_RE.finditer(section.group("section")):
        description = text(parameter.group("description"))
        for sentence in QUEUE_SENTENCES:
            named = sentence.search(description)
            if named is not None:
                found.append({"operation": operation, "member": parameter.group("member"),
                              "queue": named.group("queue"), "sentence": named.group(0)})
    return found


def build(guide_page: str, *api_pages: str) -> dict:
    tasks = read_tasks(guide_page)
    queues = [found for operation, page in zip(API_PAGES, api_pages) for found in read_queues(operation, page)]
    if not queues:
        raise ValueError(f"{' and '.join(API_PAGES.values())} name no queue of the guide's table: their wording "
                         f"changed")
    return {
        "_source": {
            "pages": [GUIDE_PAGE, *API_PAGES.values()],
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each row of the developer guide's table of a dead-letter queue redrive's minimum permissions, "
                    "copied as it stands, with each sqs: action it names and the queue it names it of; the operation "
                    "of each of the API reference's message move task pages; and each parameter sentence of those "
                    "pages naming one of the queues, with its operation and parameter.",
        },
        "operations": list(API_PAGES),
        "tasks": tasks,
        "queues": queues,
    }


def fetch_url(url: str) -> str:
    request = urllib.request.Request(url, headers={"User-Agent": "floci-tools"})
    with urllib.request.urlopen(request, timeout=60) as response:
        return response.read().decode("utf-8")


def fetch_all(fetch=fetch_url) -> tuple[str, ...]:
    """The guide's page and each operation's API reference page, in `API_PAGES`' order."""
    return (fetch(GUIDE_PAGE), *(fetch(url) for url in API_PAGES.values()))


def stale(vendored: dict, guide_page: str, *api_pages: str) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    built = build(guide_page, *api_pages)
    return any(vendored.get(key) != built[key] for key in built if key != "_source")


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the pages")
    args = parser.parse_args(argv)
    try:
        pages = fetch_all(fetch)
    except OSError as e:
        print(f"error: could not read the Amazon SQS documentation ({e})", file=sys.stderr)
        return 2
    if args.verify:
        vendored = json.loads(OUTPUT.read_text(encoding="utf-8"))
        if stale(vendored, *pages):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the Amazon SQS developer guide and API "
                  f"reference do: run tools/aws/fetch_sqs_redrive_permissions.py and then make "
                  f"iam-request-resources-sync", file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the Amazon SQS developer guide and API reference")
        return 0
    built = build(*pages)
    OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(built['tasks'])} tasks, {len(built['queues'])} parameters)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
