#!/usr/bin/env python3
"""Vendor what the Amazon DynamoDB developer guide says its PartiQL statements, transaction items, bulk put items and
restores need permission for into tools/aws/sources/dynamodb-permissions.json, a source of the IAM tables.

The Service Reference authorizes ExecuteStatement, BatchExecuteStatement and ExecuteTransaction by the four PartiQL
actions and TransactWriteItems by ConditionCheckItem, DeleteItem, PutItem and UpdateItem, but not which statement or
item takes which; botocore does not say it either. The developer guide does:

    The following permissions are required:
      To read items using PartiQL for DynamoDB, you must have dynamodb:PartiQLSelect permission on the table or index.
      To insert items using PartiQL for DynamoDB, you must have dynamodb:PartiQLInsert permission on the table or index.
      (update and delete alike)

    https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/ql-iam.html

    Permissions for Put, Update, Delete, and Get actions are governed by the permissions used for the underlying
    PutItem, UpdateItem, DeleteItem, and GetItem operations. For the ConditionCheck action, you can use the
    dynamodb:ConditionCheckItem permission in IAM policies.

    https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/transaction-apis-iam.html

The Service Reference authorizes StartBulkPutItems by dynamodb:BulkPutItems and dynamodb:StartBulkOperation, and the
restores by the item actions too, but not on what. The bulk put items page gives each action its scope, and the backup
page's example policies the actions a restore needs on its target table:

    Bulk put items requires the following IAM actions.
      dynamodb:StartBulkOperation   bulk-operation/*   Required to start a bulk put items operation.
      dynamodb:BulkPutItems         The target table   Required to write items to the target table during a bulk put
                                                       items operation.

    https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/BulkPutItems.Considerations.html

    Example 1: Allow the CreateBackup and RestoreTableFromBackup actions
      (a policy allowing those two, dynamodb:PutItem, UpdateItem, DeleteItem, GetItem, Query, Scan and BatchWriteItem)
      DynamoDB RestoreTableFromBackup permissions are necessary on the source backup, and DynamoDB read and write
      permissions on the target table are necessary for restore functionality.

    https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/backuprestore_IAM.html

The PartiQL and transactions pages also give example policies, some of them conditioned on the keys a statement or
an item carries:

    Example 2: Allow only transactional operations
      (an Allow of dynamodb:ConditionCheckItem, PutItem, UpdateItem, DeleteItem and GetItem under
       "ForAnyValue:StringEquals": {"dynamodb:EnclosingOperation": ["TransactWriteItems", "TransactGetItems"]})

    https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/transaction-apis-iam.html

This script copies the PartiQL page's list of required permissions, the transactions page's paragraph on the
permissions of each kind of item, sentence by sentence, each with the names the page sets as code, the bulk put items
page's table of IAM actions, each example policy of the backup page with an important note under it, its lead and
the note sentence by sentence, and each example policy of the PartiQL and transactions pages, its heading and each
statement's effect, actions, resources and condition, as they stand.
Nothing in the output is written by hand, and the generator reads it against botocore's requests.

Run from anywhere in the repo:
    python3 tools/aws/fetch_dynamodb_permissions.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_dynamodb_permissions.py --verify  # online: the file still says what the pages do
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

PARTIQL_PAGE = "https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/ql-iam.html"
TRANSACTIONS_PAGE = "https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/transaction-apis-iam.html"
BULK_PAGE = "https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/BulkPutItems.Considerations.html"
BACKUP_PAGE = "https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/backuprestore_IAM.html"
PAGES = (PARTIQL_PAGE, TRANSACTIONS_PAGE, BULK_PAGE, BACKUP_PAGE)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/dynamodb-permissions.json"

PARTIQL_LEAD = "The following permissions are required:"
# The transactions page's paragraph on what each kind of item needs, by the words it starts with.
TRANSACTIONS_LEAD = "Permissions for"
CODE_RE = re.compile(r'<code class="code">(.*?)</code>', re.S)
# The bulk put items page's sentence opening its table of IAM actions, by the words it ends with, and that table's
# columns.
ACTION_TABLE_LEAD = "requires the following IAM actions."
ACTION_TABLE_COLUMNS = ["Action", "Scope", "Description"]
ACTION_RE = re.compile(r"^[a-z0-9-]+:[A-Za-z0-9]+$")
NOTE_RE = re.compile(r'<div class="awsdocs-note awsdocs-important">.*?<div class="awsdocs-note-text">(.*?)</div>', re.S)
POLICY_RE = re.compile(r'<pre class="programlisting"[^>]*>(.*?)</pre>', re.S)


def text(fragment: str) -> str:
    """A fragment of the page as text, spaces collapsed."""
    return re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", " ", fragment))).strip()


def sentence(fragment: str) -> dict:
    """A sentence of the page as text, with the names it sets as code, in order."""
    return {"text": re.sub(r"\s+([.,])", r"\1", text(fragment)),
            "code": [text(code) for code in CODE_RE.findall(fragment)]}


def read_partiql(page: str) -> dict:
    """The PartiQL page's list of the permissions its statements require, each item with its code."""
    found = re.search(r"<p>\s*" + re.escape(PARTIQL_LEAD) + r"\s*</p>\s*<div[^>]*>\s*<ul[^>]*>(.*?)</ul>", page, re.S)
    if found is None:
        raise ValueError(f"{PARTIQL_PAGE} gives no list after '{PARTIQL_LEAD}': its layout changed")
    items = [sentence(item) for item in re.findall(r"<li[^>]*>(.*?)</li>", found.group(1), re.S)]
    if len(items) < 4 or not all(item["code"] for item in items):
        raise ValueError(f"{PARTIQL_PAGE}'s list names {len(items)} permissions, not one in each of its four items: "
                         f"its layout changed")
    return {"page": PARTIQL_PAGE, "lead": PARTIQL_LEAD, "items": items}


def read_transactions(page: str) -> dict:
    """The transactions page's paragraph on the permissions of each kind of item, sentence by sentence."""
    for paragraph in re.findall(r"<p>(.*?)</p>", page, re.S):
        if text(paragraph).startswith(TRANSACTIONS_LEAD):
            sentences = [sentence(part) for part in re.split(r"(?<=\.)\s*(?=[A-Z<])", paragraph.strip()) if text(part)]
            return {"page": TRANSACTIONS_PAGE, "sentences": sentences}
    raise ValueError(f"{TRANSACTIONS_PAGE} gives no paragraph starting '{TRANSACTIONS_LEAD}': its layout changed")


def read_action_table(page: str) -> dict:
    """The bulk put items page's table of IAM actions, each row's action, scope and description as text, with the
    sentence of the paragraph before it that opens it."""
    for paragraph in re.finditer(r"<p>(.*?)</p>", page, re.S):
        lead = next((part for part in re.split(r"(?<=\.)\s+", text(paragraph.group(1)))
                     if part.endswith(ACTION_TABLE_LEAD)), None)
        if lead is None:
            continue
        table = re.match(r"\s*(?:<div[^>]*>\s*)*<table[^>]*>(.*?)</table>", page[paragraph.end():], re.S)
        if table is None:
            break
        columns = [text(cell) for cell in re.findall(r"<th[^>]*>(.*?)</th>", table.group(1), re.S)]
        rows = [[text(cell) for cell in re.findall(r"<td[^>]*>(.*?)</td>", row, re.S)]
                for row in re.findall(r"<tr>(.*?)</tr>", table.group(1), re.S) if "<td" in row]
        if columns != ACTION_TABLE_COLUMNS or not rows or any(len(row) != 3 or not ACTION_RE.match(row[0])
                                                              for row in rows):
            raise ValueError(f"{BULK_PAGE}'s table of IAM actions is not one action, scope and description a row: its "
                             f"layout changed")
        return {"page": BULK_PAGE, "lead": lead,
                "rows": [{"action": action, "scope": scope, "description": description}
                         for action, scope, description in rows]}
    raise ValueError(f"{BULK_PAGE} gives no table after a sentence ending '{ACTION_TABLE_LEAD}': its layout changed")


def read_policy_notes(page: str) -> dict:
    """Each example policy of the backup page with an important note under it: its heading, the sentence leading it with
    the names it sets as code, the effect, actions and resources of each statement of its policy, and the note's
    sentences with theirs."""
    examples = []
    for section in re.split(r'(?=<h2 id=")', page):
        heading = re.match(r'<h2 id="[^"]*">(.*?)</h2>\s*<p>(.*?)</p>', section, re.S)
        note = NOTE_RE.search(section)
        if heading is None or note is None:
            continue
        policies = POLICY_RE.findall(section)
        if len(policies) != 1:
            raise ValueError(f"{BACKUP_PAGE} gives {len(policies)} policies under '{text(heading.group(1))}', not one: "
                             f"its layout changed")
        try:
            policy = json.loads(html.unescape(re.sub(r"<[^>]+>", "", policies[0])))
        except json.JSONDecodeError as error:
            raise ValueError(f"{BACKUP_PAGE} gives a policy under '{text(heading.group(1))}' that is not JSON "
                             f"({error})") from error
        statements = []
        for statement in policy.get("Statement") or []:
            actions, resources = statement.get("Action"), statement.get("Resource")
            if set(statement) - {"Sid", "Effect", "Action", "Resource"} or not actions or not resources:
                raise ValueError(f"{BACKUP_PAGE} gives a statement {statement} under '{text(heading.group(1))}' that "
                                 f"is not an effect of actions on resources")
            statements.append({"effect": statement.get("Effect"),
                               "actions": [actions] if isinstance(actions, str) else list(actions),
                               "resources": [resources] if isinstance(resources, str) else list(resources)})
        examples.append({"heading": text(heading.group(1)), "lead": sentence(heading.group(2)),
                         "statements": statements,
                         "notes": [sentence(part) for part in re.findall(r"<p>(.*?)</p>", note.group(1), re.S)]})
    if not examples:
        raise ValueError(f"{BACKUP_PAGE} gives no example policy with an important note under it: its layout changed")
    return {"page": BACKUP_PAGE, "examples": examples}


def read_examples(page: str, url: str) -> dict:
    """Each example policy of a page, by the heading of its section: the effect, actions, resources and condition of
    each of its statements, each condition's values as a list."""
    examples = []
    for section in re.split(r'(?=<h2 id=")', page):
        heading = re.match(r'<h2 id="[^"]*">(.*?)</h2>', section, re.S)
        policies = POLICY_RE.findall(section)
        if heading is None or not policies:
            continue
        if len(policies) != 1:
            raise ValueError(f"{url} gives {len(policies)} policies under '{text(heading.group(1))}', not one: its "
                             f"layout changed")
        try:
            policy = json.loads(html.unescape(re.sub(r"<[^>]+>", "", policies[0])))
        except json.JSONDecodeError as error:
            raise ValueError(f"{url} gives a policy under '{text(heading.group(1))}' that is not JSON ({error})") \
                from error
        statements = []
        for statement in policy.get("Statement") or []:
            actions, resources = statement.get("Action"), statement.get("Resource")
            condition = statement.get("Condition") or {}
            if set(statement) - {"Sid", "Effect", "Action", "Resource", "Condition"} or not actions or not resources \
                    or not isinstance(condition, dict) \
                    or not all(isinstance(keys, dict) for keys in condition.values()):
                raise ValueError(f"{url} gives a statement {statement} under '{text(heading.group(1))}' that is not an "
                                 f"effect of actions on resources under a condition")
            statements.append({"effect": statement.get("Effect"),
                               "actions": [actions] if isinstance(actions, str) else list(actions),
                               "resources": [resources] if isinstance(resources, str) else list(resources),
                               "condition": {operator: {key: [values] if isinstance(values, str) else list(values)
                                                        for key, values in keys.items()}
                                             for operator, keys in condition.items()}})
        examples.append({"heading": text(heading.group(1)), "statements": statements})
    if not examples:
        raise ValueError(f"{url} gives no example policy under a heading: its layout changed")
    return {"page": url, "examples": examples}


def build(partiql_page: str, transactions_page: str, bulk_page: str, backup_page: str) -> dict:
    return {
        "_source": {
            "pages": [PARTIQL_PAGE, TRANSACTIONS_PAGE, BULK_PAGE, BACKUP_PAGE],
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The PartiQL page's list of required permissions, the transactions page's paragraph on the "
                    "permissions of each kind of item, sentence by sentence, each with the names the page sets as "
                    "code, the bulk put items page's table of IAM actions, the backup page's example policies with an "
                    "important note under them, and the PartiQL and transactions pages' example policies with each "
                    "statement's condition, copied as they stand.",
        },
        "partiql": read_partiql(partiql_page),
        "transactions": read_transactions(transactions_page),
        "actionTable": read_action_table(bulk_page),
        "policyNotes": read_policy_notes(backup_page),
        "examplePolicies": [read_examples(partiql_page, PARTIQL_PAGE),
                            read_examples(transactions_page, TRANSACTIONS_PAGE)],
    }


def fetch_url(url: str) -> str:
    request = urllib.request.Request(url, headers={"User-Agent": "floci-tools"})
    with urllib.request.urlopen(request, timeout=60) as response:
        return response.read().decode("utf-8")


def fetch_all(fetch=fetch_url) -> tuple[str, str, str, str]:
    """The PartiQL page, the transactions page, the bulk put items page and the backup page."""
    return fetch(PARTIQL_PAGE), fetch(TRANSACTIONS_PAGE), fetch(BULK_PAGE), fetch(BACKUP_PAGE)


def stale(vendored: dict, partiql_page: str, transactions_page: str, bulk_page: str, backup_page: str) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    built = build(partiql_page, transactions_page, bulk_page, backup_page)
    return any(vendored.get(key) != built[key] for key in built if key != "_source")


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the pages")
    args = parser.parse_args(argv)
    try:
        pages = fetch_all(fetch)
    except OSError as e:
        print(f"error: could not read the Amazon DynamoDB developer guide ({e})", file=sys.stderr)
        return 2
    if args.verify:
        vendored = json.loads(OUTPUT.read_text(encoding="utf-8"))
        if stale(vendored, *pages):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what {', '.join(PAGES)} do: run "
                  f"tools/aws/fetch_dynamodb_permissions.py and then make iam-request-resources-sync", file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches {', '.join(PAGES)}")
        return 0
    built = build(*pages)
    OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(built['partiql']['items'])} PartiQL permissions, "
          f"{len(built['transactions']['sentences'])} transaction sentences, {len(built['actionTable']['rows'])} bulk "
          f"put items actions, {len(built['policyNotes']['examples'])} noted example policies, "
          f"{sum(len(page['examples']) for page in built['examplePolicies'])} PartiQL and transaction example "
          f"policies)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
