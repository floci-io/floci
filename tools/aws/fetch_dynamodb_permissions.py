#!/usr/bin/env python3
"""Vendor what the Amazon DynamoDB developer guide says its PartiQL statements, transaction items, bulk put items,
restores and Contributor Insights need permission for into tools/aws/sources/dynamodb-permissions.json, a source of the
IAM tables.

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

The same page says the operation checks its caller again while it runs, and the page on running one gives each code a
failed operation reports with its cause:

    DynamoDB checks the caller's permissions again while the operation runs. If the caller loses
    dynamodb:BulkPutItems on the table, or AWS KMS access to the table's customer managed key, the operation ends
    FAILED with DynamoDBAccessDeniedException or KmsAccessDeniedException.

    The following table lists the failure codes that a FAILED operation can report.
      KmsAccessDeniedException, ...   DynamoDB could not use an AWS KMS key for the table or the Amazon S3 objects
                                      during the operation
      DynamoDBAccessDeniedException   The caller no longer has permission to write to the table
                                      Restore dynamodb:BulkPutItems on the table, then resubmit the remainder

    https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/BulkPutItems.Requesting.html

    Example 1: Allow the CreateBackup and RestoreTableFromBackup actions
      (a policy allowing those two, dynamodb:PutItem, UpdateItem, DeleteItem, GetItem, Query, Scan and BatchWriteItem)
      DynamoDB RestoreTableFromBackup permissions are necessary on the source backup, and DynamoDB read and write
      permissions on the target table are necessary for restore functionality.

    https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/backuprestore_IAM.html

The Contributor Insights page gives a permission the Service Reference does not list for UpdateContributorInsights at
all, in the sentence leading one of its example policies:

    For tables encryped by KMS key, the user needs to have kms:Decrypt permissions in order to update Contributor
    Insights.
      (a policy allowing iam:CreateServiceLinkedRole on the service-linked role, dynamodb:UpdateContributorInsights on
       arn:aws:dynamodb:*:*:table/* and kms:Decrypt on arn:aws:kms:*:*:key/*)

    https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/Contributor_Insights_IAM.html

That policy, and the Kinesis Data Streams page's policy enabling streaming, also allow the request DynamoDB makes to
create its service-linked role the first time the feature is enabled:

    Example: Enable Amazon Kinesis Data Streams for Amazon DynamoDB
      (an Allow of iam:CreateServiceLinkedRole on the AWSServiceRoleForDynamoDBKinesisDataStreamsReplication role
       under "StringLike": {"iam:AWSServiceName": "kinesisreplication.dynamodb.amazonaws.com"}, and of
       dynamodb:EnableKinesisStreamingDestination on the table)

    https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/kds_iam.html

and each page says when its service creates the role, in its section on creating it:

    When you enable Contributor Insights in the AWS Management Console, the AWS CLI, or the AWS API, CloudWatch
    Contributor Insights for DynamoDB creates the service-linked role for you.

The import and export pages give the example policy of a caller starting one, with the actions it needs of Amazon S3
(and, for an import, of CloudWatch Logs) beside the operation, and the bucket policy of a bucket in another account:

    You can import data from any Amazon S3 bucket you have permission to read from. ... Your AWS Identity and Access
    Management (IAM) must include the relevant actions on the source Amazon S3 bucket, and required CloudWatch
    permissions for providing debugging information. An example policy is shown below.
      (AllowDynamoDBImportAction: dynamodb:ImportTable and DescribeImport; AllowS3Access: s3:GetObject and
       s3:ListBucket on the bucket and its objects; AllowCloudwatchAccess: the log group actions on
       log-group:/aws-dynamodb/*; AllowDescribeLogGroups; AllowDynamoDBListImports)

    https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/S3DataImport.Requesting.html

    Your AWS Identity and Access Management (IAM) policy needs to allow you to be able to perform S3 actions
    (s3:AbortMultipartUpload, s3:PutObject, and s3:PutObjectAcl) and the DynamoDB export action
    (dynamodb:ExportTableToPointInTime).

    https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/S3DataExport_Requesting.html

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
statement's effect, actions, resources and condition, each example policy of the Contributor Insights and Kinesis Data
Streams pages with the heading of its section and the sentence leading it, its statements read alike, each example
policy of the import and export pages' sections on permissions read alike, a bucket policy's principal included, and
each row of the running page's table of failure codes, its codes, its cause and what to do, with the names they set as
code, as they stand.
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
CONTRIBUTOR_INSIGHTS_PAGE = ("https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/"
                             "Contributor_Insights_IAM.html")
REQUESTING_PAGE = "https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/BulkPutItems.Requesting.html"
KINESIS_STREAMING_PAGE = "https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/kds_iam.html"
IMPORT_PAGE = "https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/S3DataImport.Requesting.html"
EXPORT_PAGE = "https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/S3DataExport_Requesting.html"
PAGES = (PARTIQL_PAGE, TRANSACTIONS_PAGE, BULK_PAGE, BACKUP_PAGE, CONTRIBUTOR_INSIGHTS_PAGE, REQUESTING_PAGE,
         KINESIS_STREAMING_PAGE, IMPORT_PAGE, EXPORT_PAGE)
# The import and export pages' sections on the permissions a request needs, by their ids: the only sections of either
# page that give example policies, the others giving commands and SDK calls.
PERMISSION_SECTIONS = {IMPORT_PAGE: "DataImport.Requesting.Permissions",
                       EXPORT_PAGE: "S3DataExport_Requesting_Permissions"}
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
# The running page's sentence opening its table of failure codes, by the words it ends with, and that table's columns.
FAILURE_TABLE_LEAD = "lists the failure codes that a FAILED operation can report."
FAILURE_TABLE_COLUMNS = ["Failure code", "Cause", "What to do"]
NOTE_RE = re.compile(r'<div class="awsdocs-note awsdocs-important">.*?<div class="awsdocs-note-text">(.*?)</div>', re.S)
# The bulk put items page's sections on who reaches Amazon S3 and AWS KMS for an operation and what the caller needs,
# by the end of their headings' ids.
BULK_ACCESS_SECTIONS = ("CrossAccount", "KMS", "IAM")
POLICY_RE = re.compile(r'<pre class="programlisting"[^>]*>(.*?)</pre>', re.S)
# The heading of a page's section on how its service creates its service-linked role: "Creating a service-linked role
# for CloudWatch Contributor Insights for DynamoDB".
ROLE_CREATION_HEADING = "Creating a service-linked role"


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


def read_failure_codes(page: str) -> dict:
    """The running page's table of the codes a failed bulk put items operation reports, each row's codes, its cause
    and what to do, each with the names it sets as code, with the sentence of the paragraph before it that opens it."""
    for paragraph in re.finditer(r"<p>(.*?)</p>", page, re.S):
        lead = next((part for part in re.split(r"(?<=\.)\s+", text(paragraph.group(1)))
                     if part.endswith(FAILURE_TABLE_LEAD)), None)
        if lead is None:
            continue
        table = re.match(r"\s*(?:<div[^>]*>\s*)*<table[^>]*>(.*?)</table>", page[paragraph.end():], re.S)
        if table is None:
            break
        columns = [text(cell) for cell in re.findall(r"<th[^>]*>(.*?)</th>", table.group(1), re.S)]
        rows = [re.findall(r"<td[^>]*>(.*?)</td>", row, re.S)
                for row in re.findall(r"<tr>(.*?)</tr>", table.group(1), re.S) if "<td" in row]
        # A row's first cell is its codes and nothing else: "KmsAccessDeniedException, KmsDisabledException".
        if columns != FAILURE_TABLE_COLUMNS or not rows or any(
                len(row) != 3 or not CODE_RE.search(row[0]) or text(CODE_RE.sub(" ", row[0])).strip(", ")
                for row in rows):
            raise ValueError(f"{REQUESTING_PAGE}'s table of failure codes is not the codes, a cause and what to do a "
                             f"row: its layout changed")
        return {"page": REQUESTING_PAGE, "lead": lead,
                "rows": [{"codes": [text(code) for code in CODE_RE.findall(codes)], "cause": sentence(cause),
                          "remedy": sentence(remedy)} for codes, cause, remedy in rows]}
    raise ValueError(f"{REQUESTING_PAGE} gives no table after a sentence ending '{FAILURE_TABLE_LEAD}': its layout "
                     f"changed")


def sentences_of(fragment: str) -> list[dict]:
    """The sentences of a paragraph, each with the names it sets as code."""
    return [sentence(part) for part in re.split(r"(?<=\.)\s+(?=[A-Z<])", fragment.strip()) if text(part)]


def bulk_statements(policy: str) -> list[dict]:
    """The statements of an example policy of the bulk put items page, a policy or the one statement the page adds to
    it, each with its Sid where it has one, the principal a bucket policy's names, its effect, actions and resources."""
    try:
        document = json.loads(html.unescape(re.sub(r"<[^>]+>", "", policy)))
    except json.JSONDecodeError as error:
        raise ValueError(f"{BULK_PAGE} gives an example policy that is not JSON ({error})") from error
    statements = document.get("Statement") if "Statement" in document else [document]
    found = []
    for statement in statements or []:
        actions, resources = statement.get("Action"), statement.get("Resource")
        if set(statement) - {"Sid", "Effect", "Principal", "Action", "Resource"} or not actions or not resources:
            raise ValueError(f"{BULK_PAGE} gives a statement {statement} that is not an effect of actions on "
                             f"resources")
        found.append({**({"sid": statement["Sid"]} if "Sid" in statement else {}),
                      **({"principal": statement["Principal"]} if "Principal" in statement else {}),
                      "effect": statement.get("Effect"),
                      "actions": [actions] if isinstance(actions, str) else list(actions),
                      "resources": [resources] if isinstance(resources, str) else list(resources)})
    if not found:
        raise ValueError(f"{BULK_PAGE} gives an example policy with no statement: its layout changed")
    return found


def read_bulk_access(page: str) -> dict:
    """The bulk put items page's sections on access (`BULK_ACCESS_SECTIONS`): each paragraph outside a list, sentence by
    sentence, each ordered list with the paragraph leading it and each step's sentences, and each example policy with
    the paragraph leading it and its statements, each with the names the page sets as code."""
    # The article ends where the page's copyright notice starts, before the notices of its frame.
    article = page.split("<awsdocs-copyright", 1)[0]
    sections = []
    for name in BULK_ACCESS_SECTIONS:
        found = re.search(r'<h2 id="BulkPutItems\.Considerations\.' + re.escape(name)
                          + r'">(.*?)</h2>(.*?)(?=<h2 id=|$)', article, re.S)
        if found is None:
            raise ValueError(f"{BULK_PAGE} gives no section {name}: its layout changed")
        body = re.sub(r'<div class="code-btn-container">.*?</div></div>', "", found.group(2), flags=re.S)
        blocks = []
        examples = []
        for block in re.finditer(r'<ol\b[^>]*>(.*?)</ol>|<pre class="programlisting"[^>]*>(.*?)</pre>'
                                 r'|<p\b[^>]*>(.*?)</p>', body, re.S):
            if block.group(1) is not None:
                # A paragraph leading a list ends introducing it: "To read input from another account:".
                if not blocks or "steps" in blocks[-1] or not blocks[-1]["sentences"][-1]["text"].endswith(":"):
                    raise ValueError(f"{BULK_PAGE} gives a list in {name} with no paragraph leading it")
                lead = blocks.pop()["sentences"]
                steps = [[each for paragraph in re.findall(r"<p\b[^>]*>(.*?)</p>", step, re.S)
                          for each in sentences_of(paragraph)]
                         for step in re.findall(r"<li\b[^>]*>(.*?)</li>", block.group(1), re.S)]
                if not steps or not all(steps):
                    raise ValueError(f"{BULK_PAGE} gives a list in {name} with a step it reads nothing of")
                blocks.append({"lead": lead, "steps": steps})
            elif block.group(2) is not None:
                if not blocks or "steps" in blocks[-1]:
                    raise ValueError(f"{BULK_PAGE} gives an example policy in {name} with no paragraph leading it")
                examples.append({"lead": blocks.pop()["sentences"], "statements": bulk_statements(block.group(2))})
            else:
                blocks.append({"sentences": sentences_of(block.group(3))})
        # A paragraph introducing what follows it ("To read input from another account:") leads a list or a policy.
        if any("sentences" in each and each["sentences"] and each["sentences"][-1]["text"].endswith(":")
               for each in blocks):
            raise ValueError(f"{BULK_PAGE} gives a paragraph in {name} introducing a list or a policy it does not give")
        sections.append({"heading": text(found.group(1)), "blocks": blocks, "examples": examples})
    return {"page": BULK_PAGE, "sections": sections}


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


def statements_of(policy: str, url: str, where: str) -> list[dict]:
    """The statements of an example policy as the page prints it: each one's effect, actions, resources and condition,
    each condition's values as a list, and the principal a resource policy's statement names."""
    try:
        document = json.loads(html.unescape(re.sub(r"<[^>]+>", "", policy)))
    except json.JSONDecodeError as error:
        raise ValueError(f"{url} gives a policy {where} that is not JSON ({error})") from error
    statements = []
    for statement in document.get("Statement") or []:
        actions, resources = statement.get("Action"), statement.get("Resource")
        condition = statement.get("Condition") or {}
        if set(statement) - {"Sid", "Effect", "Principal", "Action", "Resource", "Condition"} \
                or not actions or not resources \
                or not isinstance(condition, dict) or not all(isinstance(keys, dict) for keys in condition.values()):
            raise ValueError(f"{url} gives a statement {statement} {where} that is not an effect of actions on "
                             f"resources under a condition")
        statements.append({**({"principal": statement["Principal"]} if "Principal" in statement else {}),
                           "effect": statement.get("Effect"),
                           "actions": [actions] if isinstance(actions, str) else list(actions),
                           "resources": [resources] if isinstance(resources, str) else list(resources),
                           "condition": {operator: {key: [values] if isinstance(values, str) else list(values)
                                                    for key, values in keys.items()}
                                         for operator, keys in condition.items()}})
    if not statements:
        raise ValueError(f"{url} gives a policy {where} with no statement: its layout changed")
    return statements


def example_sections(page: str, url: str, section: str | None = None) -> list[tuple[str, list[tuple[str, str]]]]:
    """Each section of a page that gives example policies under a heading, or only the one whose id is `section`: its
    heading, and each of its policies with the section's markup before it."""
    sections = []
    for part in re.split(r'(?=<h2 id=")', page):
        heading = re.match(r'<h2 id="([^"]*)">(.*?)</h2>', part, re.S)
        if heading is None or section is not None and heading.group(1) != section:
            continue
        policies = [(part[:policy.start()], policy.group(1)) for policy in POLICY_RE.finditer(part)]
        if policies:
            sections.append((text(heading.group(2)), policies))
    if not sections:
        where = f" in its section {section}" if section is not None else ""
        raise ValueError(f"{url} gives no example policy under a heading{where}: its layout changed")
    return sections


def read_led_examples(page: str, url: str, section: str | None = None) -> dict:
    """Each example policy of a page, or of its section whose id is `section`, however many a section gives: the
    heading of its section, the sentences of the paragraph nearest before it, its lead, with the names they set as
    code, and its statements."""
    examples = []
    for heading, policies in example_sections(page, url, section):
        for before, policy in policies:
            leads = re.findall(r"<p>(.*?)</p>", before, re.S)
            if not leads:
                raise ValueError(f"{url} gives a policy under '{heading}' with no paragraph before it: its layout "
                                 f"changed")
            examples.append({"heading": heading,
                             "lead": [sentence(part) for part in re.split(r"(?<=\.)\s+(?=[A-Z<])", leads[-1].strip())
                                      if text(part)],
                             "statements": statements_of(policy, url, f"under '{heading}'")})
    return {"page": url, "examples": examples}


def read_role_creation(page: str, url: str) -> dict:
    """A page's section on how its service creates its service-linked role (`ROLE_CREATION_HEADING`): its heading and
    each paragraph's sentences, with the names they set as code, as `roleCreation`; nothing where the page gives no
    such section."""
    # The article ends where the page's copyright notice starts, before the notices of its frame.
    article = page.split("<awsdocs-copyright", 1)[0]
    found = [section for section in re.finditer(r'<h3 id="[^"]*">(.*?)</h3>(.*?)(?=<h[23] id=|$)', article, re.S)
             if text(section.group(1)).startswith(ROLE_CREATION_HEADING)]
    if not found:
        return {}
    if len(found) != 1:
        raise ValueError(f"{url} gives {len(found)} sections on creating a service-linked role, not one: its layout "
                         f"changed")
    heading = text(found[0].group(1))
    sentences = [each for paragraph in re.findall(r"<p\b[^>]*>(.*?)</p>", found[0].group(2), re.S)
                 for each in sentences_of(paragraph)]
    if not sentences:
        raise ValueError(f"{url} gives a section '{heading}' with no sentence: its layout changed")
    return {"roleCreation": {"heading": heading, "sentences": sentences}}


def read_examples(page: str, url: str) -> dict:
    """Each example policy of a page, by the heading of its section: the effect, actions, resources and condition of
    each of its statements, each condition's values as a list."""
    examples = []
    for heading, policies in example_sections(page, url):
        if len(policies) != 1:
            raise ValueError(f"{url} gives {len(policies)} policies under '{heading}', not one: its layout changed")
        examples.append({"heading": heading, "statements": statements_of(policies[0][1], url, f"under '{heading}'")})
    return {"page": url, "examples": examples}


def build(partiql_page: str, transactions_page: str, bulk_page: str, backup_page: str,
          contributor_insights_page: str, requesting_page: str, kinesis_streaming_page: str, import_page: str,
          export_page: str) -> dict:
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The PartiQL page's list of required permissions, the transactions page's paragraph on the "
                    "permissions of each kind of item, sentence by sentence, each with the names the page sets as "
                    "code, the bulk put items page's table of IAM actions and its sections on access with their "
                    "lists and example policies, the backup page's example policies with an "
                    "important note under them, the PartiQL and transactions pages' example policies with each "
                    "statement's condition, the Contributor Insights and Kinesis Data Streams pages' example "
                    "policies with the sentence leading each and their sections on creating a service-linked role, "
                    "the import and export pages' example policies in their sections on permissions, read alike "
                    "with a bucket policy's principal, and the bulk put items running page's table of failure codes, "
                    "copied as they stand.",
        },
        "partiql": read_partiql(partiql_page),
        "transactions": read_transactions(transactions_page),
        "actionTable": read_action_table(bulk_page),
        "bulkAccess": read_bulk_access(bulk_page),
        "policyNotes": read_policy_notes(backup_page),
        "examplePolicies": [read_examples(partiql_page, PARTIQL_PAGE),
                            read_examples(transactions_page, TRANSACTIONS_PAGE)],
        "ledPolicies": [{**read_led_examples(page, url), **read_role_creation(page, url)}
                        for page, url in ((contributor_insights_page, CONTRIBUTOR_INSIGHTS_PAGE),
                                          (kinesis_streaming_page, KINESIS_STREAMING_PAGE))],
        "callerPolicies": [read_led_examples(page, url, PERMISSION_SECTIONS[url])
                           for page, url in ((import_page, IMPORT_PAGE), (export_page, EXPORT_PAGE))],
        "bulkFailureCodes": read_failure_codes(requesting_page),
    }


def fetch_url(url: str) -> str:
    request = urllib.request.Request(url, headers={"User-Agent": "floci-tools"})
    with urllib.request.urlopen(request, timeout=60) as response:
        return response.read().decode("utf-8")


def fetch_all(fetch=fetch_url) -> tuple[str, ...]:
    """The PartiQL page, the transactions page, the bulk put items page, the backup page, the Contributor Insights page,
    the bulk put items running page, the Kinesis Data Streams page, the import page and the export page."""
    return tuple(fetch(page) for page in PAGES)


def stale(vendored: dict, *pages: str) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    built = build(*pages)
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
          f"put items actions, {len(built['bulkAccess']['sections'])} bulk put items sections on access, "
          f"{len(built['policyNotes']['examples'])} noted example policies, "
          f"{sum(len(page['examples']) for page in built['examplePolicies'])} PartiQL and transaction example "
          f"policies, {sum(len(page['examples']) for page in built['ledPolicies'])} Contributor Insights and Kinesis "
          f"Data Streams example policies, "
          f"{sum(len(page['examples']) for page in built['callerPolicies'])} import and export example policies, "
          f"{len(built['bulkFailureCodes']['rows'])} bulk put items failure codes)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
