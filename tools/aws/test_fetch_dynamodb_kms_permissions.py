"""Tests for fetch_dynamodb_kms_permissions.py."""
import json

import pytest

import fetch_dynamodb_kms_permissions as f

KEY = "arn:aws:kms:us-west-2:111122223333:key/1234abcd-12ab-34cd-56ef-123456SAMPLE"


def policy(statements: list[dict]) -> str:
    text = json.dumps({"Version": "2012-10-17", "Statement": statements}, indent=2)
    return f'<pre class="programlisting"><code class="json">{text.replace("{", "<span>{</span>", 1)}</code></pre>'


CUSTOMER_STATEMENT = {
    "Sid": "Allow access through Amazon DynamoDB for all principals in the account that are authorized to use "
           "Amazon DynamoDB",
    "Effect": "Allow", "Principal": {"AWS": "arn:aws:iam::111122223333:user/db-lead"},
    "Action": ["kms:Encrypt", "kms:Decrypt", "kms:ReEncrypt*", "kms:GenerateDataKey*", "kms:DescribeKey",
               "kms:CreateGrant"],
    "Resource": "*", "Condition": {"StringLike": {"kms:ViaService": "dynamodb.*.amazonaws.com"}}}
ADMIN_STATEMENT = {"Sid": "Allow administrators", "Effect": "Allow",
                   "Principal": {"AWS": "arn:aws:iam::111122223333:role/admin"}, "Action": ["kms:*"],
                   "Resource": "*"}
AWS_MANAGED_STATEMENT = {
    "Sid": "Allow access through Amazon DynamoDB for all principals in the account that are authorized to use "
           "Amazon DynamoDB",
    "Effect": "Allow", "Principal": {"AWS": "*"},
    "Action": ["kms:Encrypt", "kms:Decrypt", "kms:ReEncrypt*", "kms:GenerateDataKey*", "kms:CreateGrant",
               "kms:DescribeKey"],
    "Resource": "*", "Condition": {"StringEquals": {"kms:CallerAccount": "111122223333",
                                                    "kms:ViaService": "dynamodb.us-west-2.amazonaws.com"}}}
SERVICE_STATEMENT = {"Sid": "Allow DynamoDB to get information about the CMK", "Effect": "Allow",
                     "Principal": {"Service": ["dynamodb.amazonaws.com"]},
                     "Action": ["kms:Describe*", "kms:Get*", "kms:List*"], "Resource": "*"}

AWS_POLICY = ('<h2 id="dynamodb-policies">Key policy for an AWS managed key</h2>'
              '<p>The key policy for the AWS managed key for DynamoDB is as follows.</p>'
              + policy([AWS_MANAGED_STATEMENT, SERVICE_STATEMENT]))
CUSTOMER_POLICY = ('<h2 id="dynamodb-customer-cmk-policy">Key policy for a customer managed key</h2>'
                   '<p>When you select a customer managed key to protect a DynamoDB table, DynamoDB gets permission '
                   'to use the KMS key on behalf of the principal who makes the selection. That principal, a user or '
                   'role, must have the permissions on the KMS key that DynamoDB requires.</p>'
                   '<p>At a minimum, DynamoDB requires the following permissions on a customer managed key:</p>'
                   '<div class="itemizedlist"><ul class="itemizedlist"><li><p>kms:Encrypt</p></li>'
                   '<li><p>kms:Decrypt</p></li>'
                   '<li><p>kms:ReEncrypt* (for kms:ReEncryptFrom and kms:ReEncryptTo)</p></li>'
                   '<li><p>kms:GenerateDataKey* (for kms:GenerateDataKey and '
                   'kms:GenerateDataKeyWithoutPlaintext)</p></li>'
                   '<li><p>kms:DescribeKey</p></li><li><p>kms:CreateGrant</p></li></ul></div>'
                   '<p>The following example key policy provides only the required permissions.</p>'
                   + policy([ADMIN_STATEMENT, CUSTOMER_STATEMENT]))
CONTEXT = ('<h2 id="dynamodb-encryption-context">DynamoDB encryption context</h2>'
           '<p>DynamoDB uses the same encryption context in all AWS KMS cryptographic operations.</p>'
           '<div class="itemizedlist"><ul class="itemizedlist">'
           '<li><p><b>Table name</b></p><p>The key is <code>aws:dynamodb:tableName</code>.</p>'
           '<p>The value is the name of the table.</p></li>'
           '<li><p><b>Account</b></p><p>The key is <code>aws:dynamodb:subscriberId</code>.</p>'
           '<p>The value is the account ID.</p></li></ul></div>')


def event(name: str, identity: str, parameters: dict) -> str:
    document = {"eventVersion": "1.05", "userIdentity": {"type": identity, "invokedBy": "dynamodb.amazonaws.com"},
                "eventSource": "kms.amazonaws.com", "eventName": name, "awsRegion": "us-west-2",
                "requestParameters": parameters}
    return f'<pre class="programlisting"><code class="json">{json.dumps(document, indent=4)}</code></pre>'


CONTEXT_PAIRS = {"aws:dynamodb:tableName": "Services", "aws:dynamodb:subscriberId": "111122223333"}
GENERATE = ('<dt><span class="term">GenerateDataKey</span></dt><dd><p>When you enable encryption at rest on a table, '
            'DynamoDB creates a unique table key.</p><p>The user is the DynamoDB service account.</p>'
            + event("GenerateDataKey", "AWSService", {"encryptionContext": CONTEXT_PAIRS, "keySpec": "AES_256",
                                                      "keyId": KEY}) + '</dd>')
CREATE_GRANT = ('<dt><span class="term">CreateGrant</span></dt><dd><p>The grants that DynamoDB creates are specific to '
                'a table. The principal in the CreateGrant request is the user who created the table.</p>'
                + event("CreateGrant", "AssumedRole", {
                    "keyId": KEY, "retiringPrincipal": "dynamodb.us-west-2.amazonaws.com",
                    "constraints": {"encryptionContextSubset": CONTEXT_PAIRS},
                    "granteePrincipal": "dynamodb.us-west-2.amazonaws.com",
                    "operations": ["DescribeKey", "GenerateDataKey", "Decrypt"]}) + '</dd>')
TRAIL = ('<h2 id="dynamodb-cmk-trail">Monitoring DynamoDB interaction with AWS KMS</h2>'
         '<p>These events record the requests DynamoDB sends. In addition, DynamoDB uses a DescribeKey operation to '
         'determine whether the KMS key you selected exists in the account and region. It also uses a RetireGrant '
         'operation to remove a grant when you delete a table.</p>'
         '<div class="variablelist"><dl class="variablelist">' + GENERATE + CREATE_GRANT + '</dl></div>')
NEXT = '<h2 id="next">Next</h2><p>More.</p>'
CLI = ('<h2 id="encryption.tutorial-cli">Using the AWS CLI</h2>'
       '<pre class="programlisting"><code class="nohighlight">aws dynamodb create-table \\\n'
       '  --table-name Music \\\n  --sse-specification Enabled=true,SSEType=KMS,KMSMasterKeyId=abcd1234\n'
       '</code></pre><pre class="programlisting"><code class="nohighlight">aws dynamodb describe-table '
       '--table-name Music</code></pre>'
       '<h2 id="encryption.tutorial-update-cli">Updating with the AWS CLI</h2>'
       '<pre class="programlisting"><code class="nohighlight">aws dynamodb update-table \\\n'
       '  --table-name Music \\\n  --sse-specification Enabled=true,SSEType=KMS\n</code></pre>'
       '<pre class="programlisting"><code class="nohighlight">aws dynamodb update-table \\\n'
       '  --table-name Music \\\n  --sse-specification Enabled=true,SSEType=KMS,KMSMasterKeyId=abcd1234\n'
       '</code></pre>' + NEXT)


def page(*parts: str) -> str:
    return f'<html><div id="main-col-body">{"".join(parts)}<div class="prev-next"></div></html>'


USAGE = page(AWS_POLICY, CUSTOMER_POLICY, CONTEXT, TRAIL, NEXT)
TUTORIAL = page(CLI)


def test_the_selection_and_the_minimum_permissions_are_copied_with_the_actions_each_wildcard_stands_for():
    built = f.build(USAGE, TUTORIAL)
    assert built["selection"]["key"] == "customer managed key"
    assert built["minimum"]["key"] == "customer managed key"
    assert built["minimum"]["permissions"] == [
        {"action": "kms:Encrypt", "covers": []}, {"action": "kms:Decrypt", "covers": []},
        {"action": "kms:ReEncrypt*", "covers": ["kms:ReEncryptFrom", "kms:ReEncryptTo"]},
        {"action": "kms:GenerateDataKey*", "covers": ["kms:GenerateDataKey", "kms:GenerateDataKeyWithoutPlaintext"]},
        {"action": "kms:DescribeKey", "covers": []}, {"action": "kms:CreateGrant", "covers": []}]


def test_each_key_policy_gives_its_via_service_statement_and_what_it_lets_a_service_principal_do():
    policies = f.build(USAGE, TUTORIAL)["keyPolicies"]
    assert policies["customerManaged"] == {
        "sid": CUSTOMER_STATEMENT["Sid"], "effect": "Allow", "principal": CUSTOMER_STATEMENT["Principal"],
        "actions": CUSTOMER_STATEMENT["Action"], "condition": CUSTOMER_STATEMENT["Condition"],
        "servicePrincipals": []}
    assert policies["awsManaged"]["servicePrincipals"] == [
        {"service": "dynamodb.amazonaws.com", "effect": "Allow", "actions": ["kms:Describe*", "kms:Get*", "kms:List*"]}]
    assert policies["awsManaged"]["condition"] == AWS_MANAGED_STATEMENT["Condition"]


def test_the_context_and_the_requests_named_beside_the_events_are_copied():
    built = f.build(USAGE, TUTORIAL)
    assert built["context"] == [{"key": "aws:dynamodb:tableName", "value": "name of the table"},
                                {"key": "aws:dynamodb:subscriberId", "value": "account ID"}]
    assert [(each["operation"], each["purpose"]) for each in built["requests"]] == [
        ("DescribeKey", "determine whether the KMS key you selected exists in the account and region"),
        ("RetireGrant", "remove a grant when you delete a table")]


def test_each_event_is_copied_without_the_key_and_with_each_context_value_as_the_context_section_says():
    built = f.build(USAGE, TUTORIAL)
    described = {"aws:dynamodb:tableName": "name of the table", "aws:dynamodb:subscriberId": "account ID"}
    assert [{key: value for key, value in each.items() if key != "lead"} for each in built["events"]] == [
        {"eventName": "GenerateDataKey", "userIdentity": "AWSService", "invokedBy": "dynamodb.amazonaws.com",
         "awsRegion": "us-west-2", "request": {"encryptionContext": described, "keySpec": "AES_256"}},
        {"eventName": "CreateGrant", "userIdentity": "AssumedRole", "invokedBy": "dynamodb.amazonaws.com",
         "awsRegion": "us-west-2",
         "request": {"retiringPrincipal": "dynamodb.us-west-2.amazonaws.com",
                     "constraints": {"encryptionContextSubset": described},
                     "granteePrincipal": "dynamodb.us-west-2.amazonaws.com",
                     "operations": ["DescribeKey", "GenerateDataKey", "Decrypt"]}}]
    assert built["events"][1]["lead"] == ["The grants that DynamoDB creates are specific to a table.",
                                          "The principal in the CreateGrant request is the user who created the "
                                          "table."]


def test_only_the_cli_examples_naming_a_key_are_copied():
    assert f.build(USAGE, TUTORIAL)["keyMembers"] == [
        {"command": "create-table", "option": "--sse-specification", "member": "KMSMasterKeyId"},
        {"command": "update-table", "option": "--sse-specification", "member": "KMSMasterKeyId"}]


@pytest.mark.parametrize("usage, message", [
    (USAGE.replace("on behalf of the principal who makes the selection", "for you"), "selecting a key"),
    (USAGE.replace("<li><p>kms:Encrypt</p></li>", "<li><p>Encrypt data</p></li>"), "not an AWS KMS action"),
    (USAGE.replace("kms:ReEncrypt* (for kms:ReEncryptFrom and kms:ReEncryptTo)", "kms:ReEncrypt*"),
     "not an AWS KMS action"),
    (USAGE.replace("<li><p>kms:CreateGrant</p></li>", "<li><p>kms:Decrypt</p></li>"), "not each AWS KMS action once"),
    (USAGE.replace('"kms:ViaService": "dynamodb.*.amazonaws.com"', '"kms:CallerAccount": "111122223333"'),
     "0 statements under dynamodb-customer-cmk-policy"),
    (USAGE.replace("The value is the account ID.", "It is the account."), "an encryption context pair's value"),
    (USAGE.replace("uses a DescribeKey operation to determine", "sends DescribeKey to determine")
     .replace("uses a RetireGrant operation to remove", "sends RetireGrant to remove"), "names no request"),
    (USAGE.replace('"eventName": "CreateGrant"', '"eventName": "RetireGrant"'), "not an AWS KMS event of that name"),
    (USAGE.replace('"keySpec": "AES_256"', '"constraints": {"grantTokens": []}, "keySpec": "AES_256"'),
     "other than an encryption context subset"),
    (USAGE.replace('"aws:dynamodb:tableName": "Services"', '"aws:dynamodb:table": "Services"'),
     "not pairs of the keys the context section gives"),
    (USAGE.replace('id="dynamodb-cmk-trail"', 'id="trail"'), "has no section dynamodb-cmk-trail"),
])
def test_a_reworded_usage_page_is_refused(usage, message):
    with pytest.raises(ValueError, match=message):
        f.build(usage, TUTORIAL)


def test_a_managing_page_naming_no_key_in_an_example_is_refused():
    with pytest.raises(ValueError, match="no AWS CLI example naming a key"):
        f.build(USAGE, TUTORIAL.replace(",KMSMasterKeyId=abcd1234", ""))


def test_stale_reads_every_part_but_the_date():
    built = f.build(USAGE, TUTORIAL)
    assert not f.stale({**built, "_source": {"retrieved": "2000-01-01"}}, (USAGE, TUTORIAL))
    assert f.stale({**built, "requests": built["requests"][:1]}, (USAGE, TUTORIAL))


def test_verify_compares_the_vendored_file_with_the_pages(tmp_path, monkeypatch, capsys):
    output = f.REPO_ROOT / "tools/aws/sources" / tmp_path.name / "dynamodb-kms-permissions.json"
    vendored = f.build(USAGE, TUTORIAL)
    monkeypatch.setattr(f, "OUTPUT", output)
    monkeypatch.setattr(type(output), "read_text", lambda path, encoding=None: json.dumps(
        vendored if path == output else {}))
    pages = {f.USAGE_PAGE: USAGE, f.TUTORIAL_PAGE: TUTORIAL}
    assert f.main(["--verify"], fetch=pages.__getitem__) == 0
    vendored = {**vendored, "keyMembers": []}
    assert f.main(["--verify"], fetch=pages.__getitem__) == 1
    assert "no longer says what the DynamoDB developer guide does" in capsys.readouterr().err


def test_an_unreachable_page_is_reported():
    def unreachable(url):
        raise OSError(f"could not read {url}")
    assert f.main(["--verify"], fetch=unreachable) == 2
