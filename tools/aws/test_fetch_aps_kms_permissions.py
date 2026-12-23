"""Tests for fetch_aps_kms_permissions.py."""
import json

import pytest

import fetch_aps_kms_permissions as f

GRANTS = ('<h2 id="encryption-grant">How Amazon Managed Service for Prometheus uses grants in AWS KMS</h2>'
          '<p>Amazon Managed Service for Prometheus requires three grants to use your customer managed key.</p>'
          '<p>Send <code>DescribeKey</code> requests to AWS KMS to verify the key.</p>')
KEY_POLICY = ('<h2 id="create-key">Step 1: Create a customer managed key</h2>'
              '<pre class="programlisting"><code class="json">  "Statement" : [ \n    <span>{</span>\n'
              '      "Sid" : "Allow access to Amazon Managed Service for Prometheus principal within your account",\n'
              '      "Effect" : "Allow",\n      "Principal" : <span>{</span>\n        "AWS" : "*"\n      },\n'
              '      "Action" : [ \n        "kms:DescribeKey", \n        "kms:CreateGrant",\n'
              '        "kms:GenerateDataKey",\n        "kms:Decrypt"\n      ],\n      "Resource" : "*",\n'
              '      "Condition" : <span>{</span>\n        "StringEquals" : <span>{</span>\n'
              '          "kms:ViaService" : "aps.region.amazonaws.com",\n'
              '          "kms:CallerAccount" : "111122223333"\n        }\n    },\n'
              '    &lt;other statements needed for other scenarios&gt;\n  ]</code></pre>')
KEY_MEMBER = ('<h2 id="enable-custom-encryption">Step 2: Specifying a customer managed key</h2>'
              '<p>When you create a workspace, you can specify the customer managed key by entering a KMS Key ARN, '
              'which Amazon Managed Service for Prometheus uses to encrypt the data stored by the workspace.</p>')
CONTEXT = ('<h2 id="location-encryption-context">Amazon Managed Service for Prometheus encryption context</h2>'
           '<p>Amazon Managed Service for Prometheus uses the same encryption context in all AWS KMS cryptographic '
           'operations, where the key is <code>aws:amp:arn</code> and the value is the Amazon Resource Name (ARN) of '
           'the workspace.</p>')
WORKSPACE = "arn:aws:aps:us-west-2:111122223333:workspace/ws-sample-1234-abcd-56ef-7890abcd12ef"
KEY = "arn:aws:kms:us-west-2:111122223333:key/1234abcd-12ab-34cd-56ef-123456SAMPLE"


def event(name: str, identity: str, parameters: dict) -> str:
    document = {"eventVersion": "1.08", "userIdentity": {"type": identity, "invokedBy": "aps.amazonaws.com"},
                "eventSource": "kms.amazonaws.com", "eventName": name, "requestParameters": parameters}
    return f'<pre><code class="json">{json.dumps(document, indent=4).replace("{", "<span>{</span>", 1)}</code></pre>'


CREATE_GRANT = event("CreateGrant", "AssumedRole", {
    "retiringPrincipal": "aps.region.amazonaws.com", "operations": ["GenerateDataKey", "Decrypt", "DescribeKey"],
    "keyId": KEY, "granteePrincipal": "aps.region.amazonaws.com"})
GENERATE = event("GenerateDataKey", "AWSService", {"encryptionContext": {"aws:aps:arn": WORKSPACE},
                                                   "keySpec": "AES_256", "keyId": KEY})
DESCRIBE = event("DescribeKey", "AssumedRole", {"keyId": "00dd0db0-0000-0000-ac00-b0c000SAMPLE"})
EVENTS = ('<h2 id="example-custom-encryption">Monitoring your encryption keys</h2><p>CreateGrant</p>'
          + CREATE_GRANT + GENERATE + DESCRIBE)
LEARN_MORE = '<h2 id="Learn-more-data-at-rest-encryption">Learn more</h2><p>More.</p>'


def page(*parts: str) -> str:
    return f'<html><div id="main-col-body">{"".join(parts)}<div class="prev-next"></div></html>'


PAGE = page(GRANTS, KEY_POLICY, KEY_MEMBER, CONTEXT, EVENTS, LEARN_MORE)


def test_the_member_the_key_policy_and_the_grants_are_copied_with_what_each_names():
    built = f.build(PAGE)
    assert {key: value for key, value in built["keyMember"].items() if key != "sentence"} == {
        "resource": "workspace", "member": "KMS Key ARN"}
    assert built["keyPolicy"] == {
        "sid": "Allow access to Amazon Managed Service for Prometheus principal within your account",
        "actions": ["kms:DescribeKey", "kms:CreateGrant", "kms:GenerateDataKey", "kms:Decrypt"],
        "viaService": "aps.region.amazonaws.com"}
    assert built["grants"]["count"] == "three"
    assert {key: value for key, value in built["context"].items() if key != "sentence"} == {
        "key": "aws:amp:arn", "resource": "workspace"}


def test_each_event_is_copied_with_whom_it_is_made_as_and_its_request_without_the_examples_key():
    built = f.build(PAGE)
    assert built["events"] == [
        {"eventName": "CreateGrant", "userIdentity": "AssumedRole", "invokedBy": "aps.amazonaws.com",
         "request": {"retiringPrincipal": "aps.region.amazonaws.com",
                     "operations": ["GenerateDataKey", "Decrypt", "DescribeKey"],
                     "granteePrincipal": "aps.region.amazonaws.com"}},
        {"eventName": "GenerateDataKey", "userIdentity": "AWSService", "invokedBy": "aps.amazonaws.com",
         "request": {"encryptionContext": {"aws:aps:arn": "workspace"}, "keySpec": "AES_256"}},
        {"eventName": "DescribeKey", "userIdentity": "AssumedRole", "invokedBy": "aps.amazonaws.com",
         "request": {}}]


@pytest.mark.parametrize("changed", [
    # A section gone, so the page's layout changed.
    page(GRANTS, KEY_MEMBER, CONTEXT, EVENTS, LEARN_MORE),
    page(GRANTS, KEY_POLICY, KEY_MEMBER, CONTEXT, LEARN_MORE),
    # The grants, the member or the context reworded or said twice.
    PAGE.replace("requires three grants", "needs three grants"),
    PAGE.replace("by entering a KMS Key ARN", "with its ARN"),
    PAGE.replace(KEY_MEMBER, KEY_MEMBER + KEY_MEMBER.replace(' id="enable-custom-encryption"', "")),
    PAGE.replace("the value is the Amazon Resource Name (ARN) of", "the value names"),
    # The key policy without its condition, with another service's action, or with an action twice.
    PAGE.replace('"kms:ViaService" : "aps.region.amazonaws.com",\n', ""),
    PAGE.replace('"kms:GenerateDataKey"', '"s3:GetObject"'),
    PAGE.replace('"kms:Decrypt"', '"kms:DescribeKey"'),
    # An event that is not JSON, not AWS KMS's, without what invokes it, given twice, or a context without an ARN.
    PAGE.replace(DESCRIBE, DESCRIBE.replace('"eventName"', "eventName")),
    PAGE.replace(DESCRIBE, DESCRIBE.replace("kms.amazonaws.com", "s3.amazonaws.com")),
    PAGE.replace(DESCRIBE, DESCRIBE.replace('"invokedBy"', '"invokedAs"')),
    PAGE.replace(DESCRIBE, DESCRIBE + DESCRIBE),
    PAGE.replace(WORKSPACE, "the workspace"),
])
def test_a_page_in_another_form_fails_rather_than_dropping_a_check(changed):
    assert changed != PAGE
    with pytest.raises(ValueError):
        f.build(changed)


def test_the_file_is_stale_when_the_page_says_something_else_its_date_aside():
    vendored = json.loads(json.dumps(f.build(PAGE)))
    vendored["_source"]["retrieved"] = "2000-01-01"
    assert not f.stale(vendored, PAGE)
    assert f.stale(vendored, PAGE.replace('"AssumedRole"', '"AWSService"', 1))


def test_a_page_that_cannot_be_read_is_not_the_files_fault(capsys):
    def unreachable(url):
        raise OSError("timed out")

    assert f.main(["--verify"], fetch=unreachable) == 2
    assert "could not read" in capsys.readouterr().err
