#!/usr/bin/env python3
"""Tests for fetch_dynamodb_permissions.py, on pages in the Amazon DynamoDB developer guide's markup."""
from __future__ import annotations

import json
import re

import pytest

import fetch_dynamodb_permissions as f

PARTIQL = ('<html><body><h1>IAM security policies with PartiQL for DynamoDB</h1><p>The following permissions are '
           'required:</p><div class="itemizedlist"> <ul class="itemizedlist">' + "".join(
               f'<li class="listitem"> <p>To {verb} items using PartiQL for DynamoDB, you must have '
               f'<code class="code">dynamodb:PartiQL{action}</code> permission on the table or index.</p> </li>'
               for verb, action in (("read", "Select"), ("insert", "Insert"), ("update", "Update"),
                                    ("delete", "Delete"))) + '</ul></div><h2>Example</h2>'
           + '<h2 id="access-policy-example1">Example 1: Allow transactions only</h2> <pre class="programlisting">'
           '<code class="json ">{ "Version":"2012-10-17", "Statement": [ { "Effect": "Allow", "Action": '
           '[ "dynamodb:PartiQLInsert", "dynamodb:PartiQLSelect" ], "Resource": "*", "Condition": '
           '{ "StringEquals": { "dynamodb:EnclosingOperation": "ExecuteTransaction" } } } ] }</code></pre>'
           + '<h2 id="access-policy-example2">Example 2: Deny full table scans</h2> <pre class="programlisting">'
           '<code class="json ">{ "Version":"2012-10-17", "Statement": [ { "Effect": "Deny", "Action": '
           '"dynamodb:PartiQLSelect", "Resource": "*", "Condition": { "Bool": { "dynamodb:FullTableScan": '
           '[ "true" ] } } } ] }</code></pre></body></html>')
TRANSACTIONS = ('<html><body><p>You can use AWS Identity and Access Management (IAM) to restrict the actions.</p>'
                '<p>Permissions for <code class="code">Put</code>, <code class="code">Update</code>, and '
                '<code class="code">Get</code> actions are governed by the permissions used for the underlying '
                '<code class="code">PutItem</code>, <code class="code">UpdateItem</code>, and '
                '<code class="code">GetItem</code> operations. For the <code class="code">ConditionCheck</code> '
                'action, you can use the <code class="code">dynamodb:ConditionCheckItem</code> permission in IAM '
                'policies.</p><p>The following are examples.</p>'
                '<h2 id="tx-example1">Example 1: Allow only transactional operations</h2> <pre '
                'class="programlisting"><code class="json ">{ "Version":"2012-10-17", "Statement": [ { "Sid": "One", '
                '"Effect": "Allow", "Action": "dynamodb:ConditionCheckItem", "Resource": "arn:aws:dynamodb:*:*:'
                'table/t", "Condition": { "ForAnyValue:StringEquals": { "dynamodb:EnclosingOperation": '
                '[ "TransactWriteItems" ] } } } ] }</code></pre></body></html>')
COPY = ('<div class="code-btn-container"><div class="btn-copy-code" title="Copy"><awsui-icon name="copy"></awsui-icon>'
        '</div></div>')
BUCKET_POLICY = ('{ "Version": "2012-10-17", "Statement": [ { "Effect": "Allow", "Principal": { "AWS": '
                 '"arn:aws:iam::TABLE_ACCOUNT_ID:role/ROLE_NAME" }, "Action": [ "s3:PutObject" ], "Resource": '
                 '"arn:aws:s3:::OUTPUT_BUCKET/OUTPUT_PREFIX/*" } ] }')
READ_INPUT = ('{ "Version": "2012-10-17", "Statement": [ { "Sid": "AllowS3ReadInput", "Effect": "Allow", "Action": '
              '[ "s3:GetObject", "s3:ListBucket" ], "Resource": [ "arn:aws:s3:::amzn-s3-demo-bucket", '
              '"arn:aws:s3:::amzn-s3-demo-bucket/*" ] } ] }')
KMS_ACCESS = ('{ "Sid": "AllowKMSAccess", "Effect": "Allow", "Action": [ "kms:Decrypt", "kms:GenerateDataKey" ], '
              '"Resource": "arn:aws:kms:us-east-1:111122223333:key/your-kms-key-id" }')


def programlisting(policy: str) -> str:
    return f'<pre class="programlisting">{COPY}<code class="json ">{policy}</code></pre>'


CROSS_ACCOUNT = ('<h2 id="BulkPutItems.Considerations.CrossAccount">Cross-account access</h2> <p>DynamoDB uses the '
                 "caller's credentials to access Amazon S3, so the caller's principal, not a DynamoDB service "
                 'principal, needs bucket access.</p> <p>To read input from another account:</p> <div '
                 "class=\"procedure\"><ol><li> <p>In the caller's identity policy, add the source bucket to <code "
                 'class="code">AllowS3ReadInput</code>.</p> </li><li> <p>In the bucket owner\'s account, add a bucket '
                 'policy that grants the caller <code class="code">s3:ListBucket</code> on the bucket and <code '
                 'class="code">s3:GetObject</code> on the input prefix.</p> </li><li> <p>In <code class="code">'
                 'InputS3Configuration</code>, set <code class="code">S3BucketOwner</code> to the bucket owner\'s '
                 'account ID.</p> </li></ol></div> <p>The following example shows an output bucket policy.</p> '
                 + programlisting(BUCKET_POLICY) + ' <p>If S3BucketOwner is wrong, the operation fails with <code '
                 'class="code">S3AccessDenied</code>.</p> ')
KMS = ('<h2 id="BulkPutItems.Considerations.KMS">AWS KMS encryption</h2> <p>For a table encrypted with a customer '
       'managed key, the caller needs <code class="code">kms:Decrypt</code> on that key.</p> ')
IAM_EXAMPLES = ('<h3 id="BulkPutItems.Considerations.IAM.Example">Example IAM policy</h3> <p>The following IAM policy '
                'grants the minimum permissions.</p> ' + programlisting(READ_INPUT) + ' <p>If you use AWS KMS '
                'encryption on the Amazon S3 objects or the DynamoDB table, add the following permissions to the '
                'policy:</p> ' + programlisting(KMS_ACCESS) + ' <awsdocs-copyright class="copyright-print">'
                '</awsdocs-copyright></div><noscript><div id="js_error_message"><p>Javascript is disabled or is '
                'unavailable in your browser.</p></div></noscript>')
BULK = ('<html><body>' + CROSS_ACCOUNT + KMS + '<h2 id="BulkPutItems.Considerations.IAM">IAM permissions</h2> '
        '<p>Bulk put items requires the '
        'following IAM actions. A minimum policy must include all five. The following table lists these actions.</p> '
        '<div class="table-container"><div class="table-contents"><table id="d0e1"><thead> <tr> <th>Action</th> '
        '<th>Scope</th> <th>Description</th> </tr> </thead> <tr> <td tabindex="-1"><code class="code">'
        'dynamodb:StartBulkOperation</code></td> <td tabindex="-1"><code class="code">bulk-operation/*</code></td> '
        '<td tabindex="-1">Required to start a bulk put items operation.</td> </tr> <tr> <td tabindex="-1">'
        '<code class="code">dynamodb:BulkPutItems</code></td> <td tabindex="-1">The target table</td> '
        '<td tabindex="-1">Required to write items to the target table during a bulk put items operation.</td> </tr> '
        '</table></div></div> <p>In addition to the DynamoDB actions, the caller needs Amazon S3 permissions.</p>'
        + IAM_EXAMPLES + '</body></html>')


REQUESTING = ('<html><body><p>Raising <code class="code">MaxWriteRequestUnits</code> reduces the chance of a '
              'timeout.</p> <p>The following table lists the failure codes that a <code class="code">FAILED</code> '
              'operation can report.</p> <div class="table-container"><div class="table-contents"><table '
              'id="d0e1"><thead> <tr> <th>Failure code</th> <th>Cause</th> <th>What to do</th> </tr> </thead> <tr> '
              '<td tabindex="-1"><p><code class="code">KmsAccessDeniedException</code>, <code '
              'class="code">KmsDisabledException</code></p></td> <td tabindex="-1"><p>DynamoDB could not use an AWS '
              'KMS key for the table or the Amazon S3 objects during the operation</p></td> <td '
              'tabindex="-1"><p>Check the key state and the caller\'s key permissions</p></td> </tr> <tr> <td '
              'tabindex="-1"><p><code class="code">DynamoDBAccessDeniedException</code></p></td> <td '
              'tabindex="-1"><p>The caller no longer has permission to write to the table</p></td> <td '
              'tabindex="-1"><p>Restore <code class="code">dynamodb:BulkPutItems</code> on the table, then resubmit '
              'the remainder</p></td> </tr> </table></div></div></body></html>')


def example(number: int, lead: str, policy: str, note: str = "") -> str:
    return (f'<h2 id="access-policy-example{number}">Example {number}: {lead}</h2> <p>The following IAM policy allows '
            f'the <code class="code">{lead}</code> action:</p> <pre class="programlisting"><code class="json ">'
            f'<code class="userinput"><span>{{</span> "Version":"2012-10-17", "Statement": [ {policy} ] }}</code>'
            f'</code></pre>' + (f' <div class="awsdocs-note awsdocs-important"><div class="awsdocs-note-title">'
                                f'Important</div><div class="awsdocs-note-text">{note}</div></div>' if note else ""))


RESTORE_STATEMENT = ('{ "Effect": "Allow", "Action": [ "dynamodb:RestoreTableFromBackup", "dynamodb:PutItem", '
                     '"dynamodb:GetItem" ], "Resource": "*" }')
RESTORE_NOTE = ('<p> DynamoDB RestoreTableFromBackup permissions are necessary on the source backup, and DynamoDB read '
                'and write permissions on the target table are necessary for restore functionality.</p>')
BACKUP = ('<html><body><h1>Using IAM with backup and restore</h1><p>The following are examples.</p>'
          + example(1, "RestoreTableFromBackup", RESTORE_STATEMENT, RESTORE_NOTE)
          + example(2, "ListBackups", '{ "Effect": "Allow", "Action": "dynamodb:ListBackups", "Resource": "*" }')
          + '</body></html>')

CONTRIBUTOR_INSIGHTS_SLR = ('{ "Effect": "Allow", "Action": "iam:CreateServiceLinkedRole", "Resource": '
                            '"arn:aws:iam::*:role/aws-service-role/contributorinsights.dynamodb.amazonaws.com/R", '
                            '"Condition": { "StringLike": { "iam:AWSServiceName": '
                            '"contributorinsights.dynamodb.amazonaws.com"}} }')
CONTRIBUTOR_INSIGHTS_UPDATE = ('{ "Effect": "Allow", "Action": [ "dynamodb:UpdateContributorInsights" ], "Resource": '
                               '"arn:aws:dynamodb:*:*:table/*" }')


def led_policy(statements: str) -> str:
    return ('<awsdocs-tabs><dl style="display: none"><dt>JSON</dt><dd tab-id="json"><pre class="programlisting">'
            '<code class="json "><code class="userinput">{ "Version":"2012-10-17", "Statement": [ '
            + statements + ' ] }</code></code></pre></dd></dl></awsdocs-tabs>')


CONTRIBUTOR_INSIGHTS = (
    '<html><body><h1>Using IAM with CloudWatch contributor insights for DynamoDB</h1><p>The following permissions are '
    'required.</p><h2 id="access-policy-Contributor_Insights-example1">Example: Enable or disable CloudWatch '
    'contributor insights for DynamoDB</h2> <p>The following IAM policy grants permissions to enable or disable '
    'CloudWatch Contributor Insights for DynamoDB.</p> '
    + led_policy(CONTRIBUTOR_INSIGHTS_SLR + ", " + CONTRIBUTOR_INSIGHTS_UPDATE)
    + ' <p> For tables encryped by KMS key, the user needs to have kms:Decrypt permissions in order to update '
    'Contributor Insights. </p> '
    + led_policy(CONTRIBUTOR_INSIGHTS_SLR + ", " + CONTRIBUTOR_INSIGHTS_UPDATE + ', { "Effect": "Allow", "Resource": '
                 '"arn:aws:kms:*:*:key/*", "Action": [ "kms:Decrypt" ] }')
    + '<h2 id="access-policy-Contributor_Insights-example2">Example: Retrieve CloudWatch contributor insights rule '
    'report</h2> <p>The following IAM policy grants permissions to retrieve CloudWatch Contributor Insights rule '
    'report.</p> '
    + led_policy('{ "Effect": "Allow", "Action": [ "cloudwatch:GetInsightRuleReport" ], "Resource": '
                 '"arn:aws:cloudwatch:*:*:insight-rule/DynamoDBContributorInsights*" }')
    + '<h2 id="contributorinsights-service-linked-roles">Using service-linked roles for CloudWatch Contributor '
    'Insights for DynamoDB</h2> <p>CloudWatch Contributor Insights for DynamoDB uses a service-linked role.</p> '
    '<h3 id="create-slr">Creating a service-linked role for CloudWatch Contributor Insights for DynamoDB</h3> '
    "<p>You don't need to manually create a service-linked role. When you\n      enable Contributor Insights in the "
    'AWS Management Console, the AWS CLI, or the AWS API, CloudWatch Contributor Insights for DynamoDB\n      creates '
    'the service-linked role for you. </p> <p>If you delete this service-linked role, and then need to create it '
    'again, you can use the same process to recreate the role in your account. When you enable Contributor Insights, '
    'CloudWatch Contributor Insights for DynamoDB creates the service-linked role for you again. </p> '
    '<h3 id="edit-slr">Editing a service-linked role for CloudWatch Contributor Insights for DynamoDB</h3> '
    '<p>CloudWatch Contributor Insights for DynamoDB does not allow you to edit the role.</p>'
    '<awsdocs-copyright><p>Copyright notice.</p></awsdocs-copyright></body></html>')

KINESIS_STREAMING_SLR = ('{ "Effect": "Allow", "Action": "iam:CreateServiceLinkedRole", "Resource": '
                         '"arn:aws:iam::*:role/aws-service-role/kinesisreplication.dynamodb.amazonaws.com/R", '
                         '"Condition": { "StringLike": { "iam:AWSServiceName": '
                         '"kinesisreplication.dynamodb.amazonaws.com" } } }')
KINESIS_STREAMING = (
    '<html><body><h1>Using IAM with Kinesis Data Streams</h1><p>The following examples show how to use IAM policies.'
    '</p><h2 id="access-policy-kds-example1">Example: Enable Amazon Kinesis Data Streams for Amazon DynamoDB</h2> '
    '<p>The following IAM policy grants permissions to enable Amazon Kinesis Data Streams for Amazon DynamoDB for the '
    'Music table.</p> '
    + led_policy(KINESIS_STREAMING_SLR + ', { "Effect": "Allow", "Action": [ '
                 '"dynamodb:EnableKinesisStreamingDestination" ], "Resource": '
                 '"arn:aws:dynamodb:us-west-2:111122223333:table/Music" }')
    + '<h2 id="access-policy-kds-example2">Example: Disable Amazon Kinesis Data Streams for Amazon DynamoDB</h2> '
    '<p>The following IAM policy grants permissions to disable Amazon Kinesis Data Streams for Amazon DynamoDB for the '
    'Music table.</p> '
    + led_policy('{ "Effect": "Allow", "Action": [ "dynamodb:DisableKinesisStreamingDestination" ], "Resource": '
                 '"arn:aws:dynamodb:us-west-2:111122223333:table/Music" }')
    + '</body></html>')

IMPORT_S3 = ('{ "Sid": "AllowS3Access", "Effect": "Allow", "Action": [ "s3:GetObject", "s3:ListBucket" ], '
             '"Resource": [ "arn:aws:s3:::your-bucket/*", "arn:aws:s3:::your-bucket" ] }')
IMPORT_BUCKET_POLICY = ('{ "Sid": "ExampleStatement", "Effect": "Allow", "Principal": { "AWS": '
                        '"arn:aws:iam::123456789012:user/Dave" }, "Action": [ "s3:GetObject", "s3:ListBucket" ], '
                        '"Resource": "arn:aws:s3:::amzn-s3-demo-bucket/*" }')
IMPORT = (
    '<html><body><h1>Requesting a table import in DynamoDB</h1><p>DynamoDB import allows you to import data.</p>'
    '<h2 id="DataImport.Requesting.Permissions">Setting up IAM permissions</h2> <p>You can import data from any '
    'Amazon S3 bucket you have permission to read from. An example policy is shown below.</p> '
    + led_policy('{ "Sid": "AllowDynamoDBImportAction", "Effect": "Allow", "Action": [ "dynamodb:ImportTable", '
                 '"dynamodb:DescribeImport" ], "Resource": '
                 '"arn:aws:dynamodb:us-east-1:111122223333:table/my-table*" }, ' + IMPORT_S3)
    + '<h3 id="DataImport.Requesting.Permissions.s3">Amazon S3 permissions</h3> <p>When starting an import on an '
    'Amazon S3 bucket source that is owned by another account, make sure that the role or user has access to the '
    'Amazon S3 objects. The following code is an example Amazon S3 bucket policy in the source account.</p> '
    + led_policy(IMPORT_BUCKET_POLICY)
    + '<h2 id="S3DataImport.Requesting.CLI">Requesting an import using the AWS CLI</h2> <p>The following command '
    'imports a table.</p> <pre class="programlisting"><code class="nohighlight">aws dynamodb import-table '
    '--s3-bucket-source S3Bucket=bucket,S3KeyPrefix=prefix</code></pre></body></html>')
EXPORT = (
    '<html><body><h1>Requesting a table export in DynamoDB</h1><p>Table exports allow you to retain your table '
    'data.</p>'
    '<h2 id="S3DataExport_Requesting_Permissions">Prerequisites</h2> <p>Set up S3 permissions</p> <p>Your AWS Identity '
    'and Access Management (IAM) policy needs to allow you to be able to perform S3 actions '
    '(<code class="code">s3:AbortMultipartUpload</code>, <code class="code">s3:PutObject</code>, and '
    '<code class="code">s3:PutObjectAcl</code>) and the DynamoDB export action '
    '(<code class="code">dynamodb:ExportTableToPointInTime</code>).</p> '
    + led_policy('{ "Sid": "AllowDynamoDBExportAction", "Effect": "Allow", "Action": '
                 '"dynamodb:ExportTableToPointInTime", "Resource": '
                 '"arn:aws:dynamodb:us-east-1:111122223333:table/my-table" }, { "Sid": "AllowS3BucketWrites", '
                 '"Effect": "Allow", "Action": [ "s3:AbortMultipartUpload", "s3:PutObject", "s3:PutObjectAcl" ], '
                 '"Resource": "arn:aws:s3:::amzn-s3-demo-bucket/*" }')
    + '<h2 id="S3DataExport_Requesting_CLI">Requesting an export using the AWS CLI</h2> <p>The following command '
    'exports a table.</p> <pre class="programlisting"><code class="nohighlight">aws dynamodb '
    'export-table-to-point-in-time --s3-bucket bucket</code></pre></body></html>')


def test_the_partiql_page_gives_each_required_permission_with_its_action():
    read = f.read_partiql(PARTIQL)
    assert read["lead"] == "The following permissions are required:"
    assert read["items"][0] == {"text": "To read items using PartiQL for DynamoDB, you must have "
                                        "dynamodb:PartiQLSelect permission on the table or index.",
                                "code": ["dynamodb:PartiQLSelect"]}
    assert [item["code"] for item in read["items"]] == [["dynamodb:PartiQLSelect"], ["dynamodb:PartiQLInsert"],
                                                        ["dynamodb:PartiQLUpdate"], ["dynamodb:PartiQLDelete"]]


def test_the_transactions_page_gives_each_sentence_with_its_kinds_and_actions():
    assert f.read_transactions(TRANSACTIONS)["sentences"] == [
        {"text": "Permissions for Put, Update, and Get actions are governed by the permissions used for the "
                 "underlying PutItem, UpdateItem, and GetItem operations.",
         "code": ["Put", "Update", "Get", "PutItem", "UpdateItem", "GetItem"]},
        {"text": "For the ConditionCheck action, you can use the dynamodb:ConditionCheckItem permission in IAM "
                 "policies.", "code": ["ConditionCheck", "dynamodb:ConditionCheckItem"]}]


def test_the_bulk_page_gives_each_action_with_its_scope_and_description():
    assert f.read_action_table(BULK) == {
        "page": f.BULK_PAGE, "lead": "Bulk put items requires the following IAM actions.",
        "rows": [{"action": "dynamodb:StartBulkOperation", "scope": "bulk-operation/*",
                  "description": "Required to start a bulk put items operation."},
                 {"action": "dynamodb:BulkPutItems", "scope": "The target table",
                  "description": "Required to write items to the target table during a bulk put items operation."}]}


def test_the_bulk_page_gives_its_sections_on_access_with_their_lists_and_example_policies():
    access = f.read_bulk_access(BULK)
    assert access["page"] == f.BULK_PAGE
    assert [section["heading"] for section in access["sections"]] == [
        "Cross-account access", "AWS KMS encryption", "IAM permissions"]
    cross_account = access["sections"][0]
    assert cross_account["blocks"][0] == {"sentences": [{
        "text": "DynamoDB uses the caller's credentials to access Amazon S3, so the caller's principal, not a DynamoDB "
                "service principal, needs bucket access.", "code": []}]}
    assert cross_account["blocks"][1] == {
        "lead": [{"text": "To read input from another account:", "code": []}],
        "steps": [
            [{"text": "In the caller's identity policy, add the source bucket to AllowS3ReadInput.",
              "code": ["AllowS3ReadInput"]}],
            [{"text": "In the bucket owner's account, add a bucket policy that grants the caller s3:ListBucket on the "
                      "bucket and s3:GetObject on the input prefix.", "code": ["s3:ListBucket", "s3:GetObject"]}],
            [{"text": "In InputS3Configuration, set S3BucketOwner to the bucket owner's account ID.",
              "code": ["InputS3Configuration", "S3BucketOwner"]}]]}
    assert cross_account["blocks"][2]["sentences"][-1]["code"] == ["S3AccessDenied"]
    assert cross_account["examples"] == [{
        "lead": [{"text": "The following example shows an output bucket policy.", "code": []}],
        "statements": [{"principal": {"AWS": "arn:aws:iam::TABLE_ACCOUNT_ID:role/ROLE_NAME"}, "effect": "Allow",
                        "actions": ["s3:PutObject"], "resources": ["arn:aws:s3:::OUTPUT_BUCKET/OUTPUT_PREFIX/*"]}]}]
    iam = access["sections"][2]
    # The page's frame after the article is not its text.
    assert all("Javascript" not in each["text"] for block in iam["blocks"] for each in block["sentences"])
    assert [example["statements"] for example in iam["examples"]] == [
        [{"sid": "AllowS3ReadInput", "effect": "Allow", "actions": ["s3:GetObject", "s3:ListBucket"],
          "resources": ["arn:aws:s3:::amzn-s3-demo-bucket", "arn:aws:s3:::amzn-s3-demo-bucket/*"]}],
        [{"sid": "AllowKMSAccess", "effect": "Allow", "actions": ["kms:Decrypt", "kms:GenerateDataKey"],
          "resources": ["arn:aws:kms:us-east-1:111122223333:key/your-kms-key-id"]}]]


def test_the_bulk_page_reads_the_same_with_attributes_on_its_lists_steps_and_paragraphs():
    attributed = (BULK.replace("<ol>", '<ol class="orderedlist">').replace("<li>", '<li class="listitem">')
                  .replace("<p>", '<p class="para">'))
    assert f.read_bulk_access(attributed) == f.read_bulk_access(BULK)


def without_list(page: str) -> str:
    """`page` without the cross-account section's list, the paragraph leading it kept."""
    start = page.index('<div class="procedure">')
    return page[:start] + page[page.index("</ol></div>", start) + len("</ol></div>"):]


@pytest.mark.parametrize("page, refusal", [
    (BULK.replace('id="BulkPutItems.Considerations.KMS"', 'id="BulkPutItems.Considerations.Keys"'), "no section KMS"),
    (without_list(BULK), "paragraph in CrossAccount introducing a list or a policy it does not give"),
    (BULK.replace("<li> <p>In the caller's identity policy", "<li> <span>In the caller's identity policy")
     .replace("AllowS3ReadInput</code>.</p> </li>", "AllowS3ReadInput</code>.</span> </li>"),
     "list in CrossAccount with a step it reads nothing of"),
    (BULK.replace("<p>To read input from another account:</p> ", ""), "list in CrossAccount with no paragraph"),
    (BULK.replace("<p>The following example shows an output bucket policy.</p> ", ""),
     "example policy in CrossAccount with no paragraph"),
    (BULK.replace('"Effect": "Allow", "Principal"', '"Effect": "Allow" "Principal"'), "not JSON"),
    (BULK.replace('"Sid": "AllowKMSAccess",', '"Sid": "AllowKMSAccess", "Condition": {},'),
     "not an effect of actions on resources"),
    (BULK.replace('"Action": [ "s3:PutObject" ], ', ""), "not an effect of actions on resources"),
    (BULK.replace(BUCKET_POLICY, '{ "Version": "2012-10-17", "Statement": [] }'), "no statement"),
])
def test_a_bulk_page_whose_sections_on_access_changed_is_refused(page, refusal):
    with pytest.raises(ValueError, match=refusal):
        f.read_bulk_access(page)


def test_the_backup_page_gives_each_example_policy_with_an_important_note_under_it():
    assert f.read_policy_notes(BACKUP) == {"page": f.BACKUP_PAGE, "examples": [{
        "heading": "Example 1: RestoreTableFromBackup",
        "lead": {"text": "The following IAM policy allows the RestoreTableFromBackup action:",
                 "code": ["RestoreTableFromBackup"]},
        "statements": [{"effect": "Allow", "actions": ["dynamodb:RestoreTableFromBackup", "dynamodb:PutItem",
                                                       "dynamodb:GetItem"], "resources": ["*"]}],
        "notes": [{"text": "DynamoDB RestoreTableFromBackup permissions are necessary on the source backup, and "
                           "DynamoDB read and write permissions on the target table are necessary for restore "
                           "functionality.", "code": []}]}]}


@pytest.mark.parametrize("page, refusal", [
    (BULK.replace("<th>Scope</th>", "<th>Resource</th>"), "one action, scope and description"),
    (BULK.replace('<code class="code">dynamodb:BulkPutItems</code>', "BulkPutItems"),
     "one action, scope and description"),
    (BULK.replace("<table", "<p>A table follows.</p><table"), "no table after"),
    (BULK.replace("requires the following IAM actions", "requires these actions"), "no table after"),
])
def test_a_bulk_page_whose_table_changed_is_refused(page, refusal):
    with pytest.raises(ValueError, match=refusal):
        f.read_action_table(page)


@pytest.mark.parametrize("page, refusal", [
    (BACKUP.replace('"Version":"2012-10-17",', '"Version":"2012-10-17"'), "not JSON"),
    (BACKUP.replace('"Resource": "*" }', '"Resource": "*", "Condition": {} }', 1), "not an effect of actions"),
    (BACKUP.replace("</code></pre> <div", '</code></pre><pre class="programlisting">{}</pre> <div'), "2 policies"),
    (BACKUP.replace("awsdocs-important", "awsdocs-tip"), "no example policy"),
])
def test_a_backup_page_whose_examples_changed_is_refused(page, refusal):
    with pytest.raises(ValueError, match=refusal):
        f.read_policy_notes(page)


def test_each_example_of_the_partiql_and_transactions_pages_gives_its_statements_as_they_stand():
    assert f.read_examples(PARTIQL, f.PARTIQL_PAGE) == {"page": f.PARTIQL_PAGE, "examples": [
        {"heading": "Example 1: Allow transactions only", "statements": [{
            "effect": "Allow", "actions": ["dynamodb:PartiQLInsert", "dynamodb:PartiQLSelect"], "resources": ["*"],
            "condition": {"StringEquals": {"dynamodb:EnclosingOperation": ["ExecuteTransaction"]}}}]},
        {"heading": "Example 2: Deny full table scans", "statements": [{
            "effect": "Deny", "actions": ["dynamodb:PartiQLSelect"], "resources": ["*"],
            "condition": {"Bool": {"dynamodb:FullTableScan": ["true"]}}}]}]}
    assert f.read_examples(TRANSACTIONS, f.TRANSACTIONS_PAGE)["examples"] == [
        {"heading": "Example 1: Allow only transactional operations", "statements": [{
            "effect": "Allow", "actions": ["dynamodb:ConditionCheckItem"],
            "resources": ["arn:aws:dynamodb:*:*:table/t"],
            "condition": {"ForAnyValue:StringEquals": {"dynamodb:EnclosingOperation": ["TransactWriteItems"]}}}]}]


@pytest.mark.parametrize("page, refusal", [
    (TRANSACTIONS.replace('"Version":"2012-10-17",', '"Version":"2012-10-17"'), "that is not JSON"),
    (TRANSACTIONS.replace('"Sid": "One",', '"NotAction": "x",'), "not an effect of actions"),
    (TRANSACTIONS.replace("</code></pre>", '</code></pre><pre class="programlisting">{}</pre>'), "2 policies"),
    (TRANSACTIONS.replace('<h2 id="tx-example1">', "<h3>"), "no example policy under a heading"),
])
def test_an_example_page_whose_examples_changed_is_refused(page, refusal):
    with pytest.raises(ValueError, match=refusal):
        f.read_examples(page, f.TRANSACTIONS_PAGE)


def test_each_example_of_the_contributor_insights_page_gives_the_sentence_leading_it():
    slr = {"effect": "Allow", "actions": ["iam:CreateServiceLinkedRole"],
           "resources": ["arn:aws:iam::*:role/aws-service-role/contributorinsights.dynamodb.amazonaws.com/R"],
           "condition": {"StringLike": {"iam:AWSServiceName": ["contributorinsights.dynamodb.amazonaws.com"]}}}
    update = {"effect": "Allow", "actions": ["dynamodb:UpdateContributorInsights"],
              "resources": ["arn:aws:dynamodb:*:*:table/*"], "condition": {}}
    enable = "Example: Enable or disable CloudWatch contributor insights for DynamoDB"
    assert f.read_led_examples(CONTRIBUTOR_INSIGHTS, f.CONTRIBUTOR_INSIGHTS_PAGE) == {
        "page": f.CONTRIBUTOR_INSIGHTS_PAGE, "examples": [
            {"heading": enable, "lead": [{"text": "The following IAM policy grants permissions to enable or disable "
                                                  "CloudWatch Contributor Insights for DynamoDB.", "code": []}],
             "statements": [slr, update]},
            {"heading": enable, "lead": [{"text": "For tables encryped by KMS key, the user needs to have kms:Decrypt "
                                                  "permissions in order to update Contributor Insights.", "code": []}],
             "statements": [slr, update, {"effect": "Allow", "actions": ["kms:Decrypt"],
                                          "resources": ["arn:aws:kms:*:*:key/*"], "condition": {}}]},
            {"heading": "Example: Retrieve CloudWatch contributor insights rule report",
             "lead": [{"text": "The following IAM policy grants permissions to retrieve CloudWatch Contributor "
                               "Insights rule report.", "code": []}],
             "statements": [{"effect": "Allow", "actions": ["cloudwatch:GetInsightRuleReport"],
                             "resources": ["arn:aws:cloudwatch:*:*:insight-rule/DynamoDBContributorInsights*"],
                             "condition": {}}]}]}


@pytest.mark.parametrize("page, refusal", [
    (CONTRIBUTOR_INSIGHTS.replace('"Version":"2012-10-17",', '"Version":"2012-10-17"', 1), "that is not JSON"),
    (CONTRIBUTOR_INSIGHTS.replace('"Effect": "Allow", "Action": [ "cloudwatch', '"NotAction": "x", "Action": [ "cl'),
     "not an effect of actions"),
    (CONTRIBUTOR_INSIGHTS.replace('"Statement": [ { "Effect": "Allow", "Action": [ "cloudwatch:GetInsightRuleReport" '
                                  '], "Resource": "arn:aws:cloudwatch:*:*:insight-rule/DynamoDBContributorInsights*" '
                                  '} ]', '"Statement": [ ]'), "with no statement"),
    (CONTRIBUTOR_INSIGHTS.replace('</h2> <p>The following IAM policy grants permissions to retrieve CloudWatch '
                                  'Contributor Insights rule report.</p>', '</h2>'), "no paragraph before it"),
    (CONTRIBUTOR_INSIGHTS.replace('<h2 id="', '<h3 id="'), "no example policy under a heading"),
])
def test_a_contributor_insights_page_whose_examples_changed_is_refused(page, refusal):
    with pytest.raises(ValueError, match=refusal):
        f.read_led_examples(page, f.CONTRIBUTOR_INSIGHTS_PAGE)


def test_the_vendored_file_gives_the_decrypt_an_update_of_contributor_insights_needs():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    assert [page["page"] for page in vendored["ledPolicies"]] == [f.CONTRIBUTOR_INSIGHTS_PAGE,
                                                                  f.KINESIS_STREAMING_PAGE]
    led = [example for example in vendored["ledPolicies"][0]["examples"]
           if any("kms:Decrypt" in lead["text"] for lead in example["lead"])]
    assert len(led) == 1
    assert {action for statement in led[0]["statements"] for action in statement["actions"]} >= {
        "dynamodb:UpdateContributorInsights", "kms:Decrypt"}


def test_each_example_of_the_kinesis_streaming_page_gives_its_statements_and_the_sentence_leading_it():
    read = f.read_led_examples(KINESIS_STREAMING, f.KINESIS_STREAMING_PAGE)
    assert read["page"] == f.KINESIS_STREAMING_PAGE
    assert [example["heading"] for example in read["examples"]] == [
        "Example: Enable Amazon Kinesis Data Streams for Amazon DynamoDB",
        "Example: Disable Amazon Kinesis Data Streams for Amazon DynamoDB"]
    assert read["examples"][0]["statements"] == [
        {"effect": "Allow", "actions": ["iam:CreateServiceLinkedRole"],
         "resources": ["arn:aws:iam::*:role/aws-service-role/kinesisreplication.dynamodb.amazonaws.com/R"],
         "condition": {"StringLike": {"iam:AWSServiceName": ["kinesisreplication.dynamodb.amazonaws.com"]}}},
        {"effect": "Allow", "actions": ["dynamodb:EnableKinesisStreamingDestination"],
         "resources": ["arn:aws:dynamodb:us-west-2:111122223333:table/Music"], "condition": {}}]


def test_a_page_gives_its_section_on_creating_its_service_linked_role_sentence_by_sentence():
    assert f.read_role_creation(CONTRIBUTOR_INSIGHTS, f.CONTRIBUTOR_INSIGHTS_PAGE) == {"roleCreation": {
        "heading": "Creating a service-linked role for CloudWatch Contributor Insights for DynamoDB",
        "sentences": [
            {"text": "You don't need to manually create a service-linked role.", "code": []},
            {"text": "When you enable Contributor Insights in the AWS Management Console, the AWS CLI, or the AWS API, "
                     "CloudWatch Contributor Insights for DynamoDB creates the service-linked role for you.",
             "code": []},
            {"text": "If you delete this service-linked role, and then need to create it again, you can use the same "
                     "process to recreate the role in your account.", "code": []},
            {"text": "When you enable Contributor Insights, CloudWatch Contributor Insights for DynamoDB creates the "
                     "service-linked role for you again.", "code": []}]}}
    assert f.read_role_creation(KINESIS_STREAMING, f.KINESIS_STREAMING_PAGE) == {}


@pytest.mark.parametrize("page, refusal", [
    (CONTRIBUTOR_INSIGHTS.replace("<h3 id=\"edit-slr\">Editing", "<h3 id=\"again\">Creating"),
     "2 sections on creating a service-linked role"),
    (re.sub(r'(<h3 id="create-slr">.*?</h3>).*?(?=<h3 id="edit-slr">)', r"\1 ", CONTRIBUTOR_INSIGHTS, flags=re.S),
     "with no sentence"),
])
def test_a_page_whose_section_on_creating_its_role_changed_is_refused(page, refusal):
    with pytest.raises(ValueError, match=refusal):
        f.read_role_creation(page, f.CONTRIBUTOR_INSIGHTS_PAGE)


def test_the_vendored_file_says_when_each_page_s_service_creates_its_role():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    for page in vendored["ledPolicies"]:
        assert any(each["text"].startswith("When you enable ") and each["text"].endswith(
            " creates the service-linked role for you.") for each in page["roleCreation"]["sentences"]), page["page"]


def test_the_vendored_file_gives_the_role_enabling_kinesis_streaming_creates():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    enabling = [example for example in vendored["ledPolicies"][1]["examples"]
                if any("dynamodb:EnableKinesisStreamingDestination" in statement["actions"]
                       for statement in example["statements"])]
    assert any("iam:CreateServiceLinkedRole" in statement["actions"]
               for example in enabling for statement in example["statements"])


def test_the_running_page_gives_each_failure_code_with_its_cause_and_what_to_do():
    assert f.read_failure_codes(REQUESTING) == {
        "page": f.REQUESTING_PAGE, "lead": "The following table lists the failure codes that a FAILED operation can "
                                           "report.",
        "rows": [{"codes": ["KmsAccessDeniedException", "KmsDisabledException"],
                  "cause": {"text": "DynamoDB could not use an AWS KMS key for the table or the Amazon S3 objects "
                                    "during the operation", "code": []},
                  "remedy": {"text": "Check the key state and the caller's key permissions", "code": []}},
                 {"codes": ["DynamoDBAccessDeniedException"],
                  "cause": {"text": "The caller no longer has permission to write to the table", "code": []},
                  "remedy": {"text": "Restore dynamodb:BulkPutItems on the table, then resubmit the remainder",
                             "code": ["dynamodb:BulkPutItems"]}}]}


@pytest.mark.parametrize("page, refusal", [
    (REQUESTING.replace("<th>Cause</th>", "<th>Reason</th>"), "the codes, a cause and what to do"),
    (REQUESTING.replace('<code class="code">DynamoDBAccessDeniedException</code>', "DynamoDBAccessDeniedException"),
     "the codes, a cause and what to do"),
    (REQUESTING.replace('<code class="code">KmsDisabledException</code>',
                        '<code class="code">KmsDisabledException</code> (rare)'), "the codes, a cause and what to do"),
    (REQUESTING.replace("<table", "<p>A table follows.</p><table"), "no table after"),
    (REQUESTING.replace("lists the failure codes", "lists the codes"), "no table after"),
])
def test_a_running_page_whose_table_changed_is_refused(page, refusal):
    with pytest.raises(ValueError, match=refusal):
        f.read_failure_codes(page)


def test_the_import_and_export_pages_give_each_example_of_their_sections_on_permissions_and_its_principal():
    read = f.read_led_examples(IMPORT, f.IMPORT_PAGE, f.PERMISSION_SECTIONS[f.IMPORT_PAGE])
    assert read["page"] == f.IMPORT_PAGE
    assert [example["heading"] for example in read["examples"]] == ["Setting up IAM permissions"] * 2
    assert [each["text"] for each in read["examples"][0]["lead"]] == [
        "You can import data from any Amazon S3 bucket you have permission to read from.",
        "An example policy is shown below."]
    assert read["examples"][0]["statements"] == [
        {"effect": "Allow", "actions": ["dynamodb:ImportTable", "dynamodb:DescribeImport"],
         "resources": ["arn:aws:dynamodb:us-east-1:111122223333:table/my-table*"], "condition": {}},
        {"effect": "Allow", "actions": ["s3:GetObject", "s3:ListBucket"],
         "resources": ["arn:aws:s3:::your-bucket/*", "arn:aws:s3:::your-bucket"], "condition": {}}]
    assert read["examples"][1]["statements"] == [
        {"principal": {"AWS": "arn:aws:iam::123456789012:user/Dave"}, "effect": "Allow",
         "actions": ["s3:GetObject", "s3:ListBucket"], "resources": ["arn:aws:s3:::amzn-s3-demo-bucket/*"],
         "condition": {}}]
    exported = f.read_led_examples(EXPORT, f.EXPORT_PAGE, f.PERMISSION_SECTIONS[f.EXPORT_PAGE])
    assert [example["heading"] for example in exported["examples"]] == ["Prerequisites"]
    assert exported["examples"][0]["lead"][0]["code"] == [
        "s3:AbortMultipartUpload", "s3:PutObject", "s3:PutObjectAcl", "dynamodb:ExportTableToPointInTime"]
    assert [statement["actions"] for statement in exported["examples"][0]["statements"]] == [
        ["dynamodb:ExportTableToPointInTime"], ["s3:AbortMultipartUpload", "s3:PutObject", "s3:PutObjectAcl"]]


def test_a_page_whose_section_on_permissions_changed_is_refused():
    with pytest.raises(ValueError, match="in its section DataImport.Requesting.Permissions"):
        f.read_led_examples(IMPORT.replace('id="DataImport.Requesting.Permissions"', 'id="Permissions"'),
                            f.IMPORT_PAGE, f.PERMISSION_SECTIONS[f.IMPORT_PAGE])
    with pytest.raises(ValueError, match="not JSON"):
        f.read_led_examples(EXPORT.replace('id="S3DataExport_Requesting_CLI"', 'id="CLI"').replace(
            '<h2 id="CLI">', ''), f.EXPORT_PAGE, f.PERMISSION_SECTIONS[f.EXPORT_PAGE])


def test_the_vendored_file_gives_what_starting_an_import_or_an_export_needs_of_amazon_s3():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    assert [page["page"] for page in vendored["callerPolicies"]] == [f.IMPORT_PAGE, f.EXPORT_PAGE]
    needs = [{action for statement in example["statements"] if "principal" not in statement
              for action in statement["actions"]}
             for page in vendored["callerPolicies"] for example in page["examples"]
             if not any("principal" in statement for statement in example["statements"])]
    assert {"dynamodb:ImportTable", "s3:GetObject", "s3:ListBucket"} <= needs[0]
    assert {"dynamodb:ExportTableToPointInTime", "s3:AbortMultipartUpload", "s3:PutObject",
            "s3:PutObjectAcl"} <= needs[1]


def test_a_page_whose_layout_changed_is_refused():
    with pytest.raises(ValueError, match="no list"):
        f.read_partiql("<html><body></body></html>")
    with pytest.raises(ValueError, match="four items"):
        f.read_partiql(PARTIQL.replace('<code class="code">dynamodb:PartiQLDelete</code>', "dynamodb:PartiQLDelete"))
    with pytest.raises(ValueError, match="no paragraph"):
        f.read_transactions("<html><body><p>Nothing here.</p></body></html>")


def test_the_file_is_stale_when_a_page_says_something_else():
    pages = (PARTIQL, TRANSACTIONS, BULK, BACKUP, CONTRIBUTOR_INSIGHTS, REQUESTING, KINESIS_STREAMING, IMPORT, EXPORT)
    vendored = f.build(*pages)
    assert not f.stale(vendored, *pages)
    assert f.stale(vendored, *pages[:-1], EXPORT.replace('"s3:PutObjectAcl" ]', '"s3:GetObjectAcl" ]'))
    assert f.stale(vendored, PARTIQL, TRANSACTIONS.replace("ConditionCheckItem", "ConditionItem"), BULK, BACKUP,
                   CONTRIBUTOR_INSIGHTS, REQUESTING, KINESIS_STREAMING, IMPORT, EXPORT)
    assert f.stale(vendored, PARTIQL, TRANSACTIONS, BULK.replace("The target table", "The table"), BACKUP,
                   CONTRIBUTOR_INSIGHTS, REQUESTING, KINESIS_STREAMING, IMPORT, EXPORT)
    assert f.stale(vendored, PARTIQL, TRANSACTIONS,
                   BULK.replace("s3:GetObject</code> on", "s3:GetObjectVersion</code> on"), BACKUP,
                   CONTRIBUTOR_INSIGHTS, REQUESTING, KINESIS_STREAMING, IMPORT, EXPORT)
    assert f.stale(vendored, PARTIQL, TRANSACTIONS, BULK, BACKUP.replace('"dynamodb:GetItem"', '"dynamodb:Query"'),
                   CONTRIBUTOR_INSIGHTS, REQUESTING, KINESIS_STREAMING, IMPORT, EXPORT)
    assert f.stale(vendored, PARTIQL.replace('"Effect": "Deny"', '"Effect": "Allow"'), TRANSACTIONS, BULK, BACKUP,
                   CONTRIBUTOR_INSIGHTS, REQUESTING, KINESIS_STREAMING, IMPORT, EXPORT)
    assert f.stale(vendored, PARTIQL, TRANSACTIONS, BULK, BACKUP,
                   CONTRIBUTOR_INSIGHTS.replace("kms:Decrypt permissions", "kms:Encrypt permissions"), REQUESTING,
                   KINESIS_STREAMING, IMPORT, EXPORT)
    assert f.stale(vendored, PARTIQL, TRANSACTIONS, BULK, BACKUP, CONTRIBUTOR_INSIGHTS,
                   REQUESTING.replace("dynamodb:BulkPutItems</code> on", "dynamodb:PutItem</code> on"),
                   KINESIS_STREAMING, IMPORT, EXPORT)
    assert f.stale(vendored, PARTIQL, TRANSACTIONS, BULK, BACKUP, CONTRIBUTOR_INSIGHTS, REQUESTING,
                   KINESIS_STREAMING.replace("kinesisreplication.dynamodb.amazonaws.com\" } }",
                                             "dynamodb.amazonaws.com\" } }"), IMPORT, EXPORT)
