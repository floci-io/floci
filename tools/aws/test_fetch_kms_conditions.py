#!/usr/bin/env python3
"""Tests for fetch_kms_conditions.py, on pages in the Service Authorization Reference's and the KMS developer guide's
markup."""
from __future__ import annotations

import re

import pytest

import fetch_kms_conditions as f

CONTEXT = "kms:EncryptionContext:${EncryptionContextKey}"


def row(key: str, description: str, kind: str = "String") -> str:
    return f'<tr><td><a id="kms_{key}">{key}</a></td><td>{description}</td><td>{kind}</td></tr>'


ROWS = (row("kms:CallerAccount", "Filters access to specified AWS KMS operations based on the AWS account ID of the "
                                 "caller. You can use this condition key to allow or deny access")
        + row(CONTEXT, "Filters access to a symmetric AWS KMS key based on the encryption context in a cryptographic "
                       "operation. This condition evaluates the key and value in each key-value encryption context "
                       "pair")
        + row("kms:EncryptionContextKeys", "Filters access to a symmetric AWS KMS key based on the encryption context "
                                           "in a cryptographic operation. This condition key evaluates only the key in "
                                           "each key-value encryption context pair", "ArrayOfString")
        + row("kms:KeySpec", "Filters access to an API operation based on the KeySpec property of the AWS KMS key that "
                             "is created by or used in the operation. Use it to qualify authorization of the CreateKey "
                             "operation or any operation that is authorized for a KMS key resource")
        + row("kms:MultiRegionKeyType", "Filters access to an API operation based on the MultiRegionKeyType property "
                                        "of the AWS KMS key created by or used in the operation. Use it to qualify "
                                        "authorization of the CreateKey operation or any operation that is authorized "
                                        "for a KMS key resource")
        + row("kms:ResourceAliases", "Filters access to specified AWS KMS operations based on aliases associated "
                                     "with the AWS KMS key", "ArrayOfString"))


def page(rows: str = ROWS) -> str:
    # The actions table comes first, its rows naming actions and keys too.
    actions = '<table><tr><td><a id="kms-Decrypt">Decrypt</a></td><td>kms:CallerAccount</td></tr></table>'
    return (f'<h2 id="list_kms-actions-as-permissions">Actions</h2>{actions}'
            f'<h2 id="list_kms-policy-keys">Condition keys</h2>'
            f"<table><tr><th>Condition keys</th><th>Description</th><th>Type</th></tr>{rows}</table>")


def section(key: str, operations: list[str], prose: str, policy: str = "Key policies and IAM policies",
            sample: str | None = None, kind: str = "String") -> str:
    """A key's section of the guide, as the guide marks it up: a table, each operation in its own paragraph, then
    paragraphs and examples."""
    sample = f'{{"Condition": {{"Null": {{"{key}": true}}}}}}' if sample is None else sample
    cells = "".join(f'<p><code class="code">{name}</code></p>' if name[:1].isupper() and " " not in name
                    else f"<p>{name}</p>" for name in operations)
    return (f'<h2 id="conditions-kms-{key.split(":")[1].lower()}">{key}</h2><div><table><thead><tr><th>AWS KMS '
            f"condition keys</th><th>Condition type</th><th>Value type</th><th>API operations</th><th>Policy "
            f'type</th></tr></thead><tr><td><p><code class="code">{key}</code></p></td><td><p>{kind}</p></td>'
            f"<td>Single-valued</td><td>{cells}</td><td><p>{policy}</p></td></tr></table></div>"
            f'{prose}<pre class="programlisting">{sample}</pre>')


# The statement the guide's kms:CallerAccount section gives, as its sample marks it up.
MANAGED_STATEMENT = {"Sid": "Allow access through EBS for all principals in the account that are authorized to use EBS",
                     "Effect": "Allow", "Principal": {"AWS": "*"},
                     "Condition": {"StringEquals": {"kms:CallerAccount": "111122223333",
                                                    "kms:ViaService": "ec2.us-west-2.amazonaws.com"}},
                     "Action": ["kms:Encrypt", "kms:Decrypt"], "Resource": "*"}
MANAGED_SAMPLE = ('<code class="json "><span>{</span>\n  "Sid": "Allow access through EBS for all principals in the '
                  'account that are authorized to use EBS",\n  "Effect": "Allow",\n  "Principal": <span>{</span>'
                  '"AWS": "*"<span>}</span>,\n  "Condition": <span>{</span>"StringEquals": <span>{</span>'
                  '"kms:CallerAccount": "111122223333", "kms:ViaService": "ec2.us-west-2.amazonaws.com"<span>}</span>'
                  '<span>}</span>,\n  "Action": ["kms:Encrypt", "kms:Decrypt"],\n  "Resource": "*"\n<span>}</span>'
                  '</code>')
# The guide's sentence on what every AWS managed key's policy holds, and its table of ViaService names.
VIA = ("<p>All AWS managed keys use a kms:ViaService condition key in their key policy document. This condition "
       "allows the KMS key to be used only for requests that come from the service that created the KMS key.</p>"
       '<h3 id="viaService_table">Services that support the kms:ViaService condition key</h3><div><table><thead><tr>'
       "<th>Service name</th><th>AWS KMS ViaService name</th></tr></thead>"
       "<tr><td>Amazon Elastic Block Store (Amazon EBS)</td><td><code>ec2.<em>AWS_region</em>.amazonaws.com</code> "
       "(EBS only)</td></tr><tr><td>AWS Systems Manager</td><td><code>ssm.<em>AWS_region</em>.amazonaws.com</code>"
       "</td></tr></table></div>")
CONCEPTS = ("<p>You can also identify AWS managed keys by their aliases, which have the format <code>aws/<em>"
            "service-name</em></code>, such as <code>aws/redshift</code>.</p>")


SECTIONS = (
    section("kms:DataKeyPairSpec", ["GenerateDataKeyPair", "GenerateDataKeyPairWithoutPlaintext"],
            "<p>You can use this condition key to control access to the <code>GenerateDataKeyPair</code> and "
            "<code>GenerateDataKeyPairWithoutPlaintext</code> operations based on the value of the "
            "<code>KeyPairSpec</code> parameter in the request.</p>")
    + section("kms:EncryptionAlgorithm", ["Decrypt", "Encrypt", "GenerateDataKey", "GenerateDataKeyPair", "ReEncrypt"],
              "<p>For the <code>Encrypt</code> , <code>Decrypt</code> , and <code>ReEncrypt</code> operations, it "
              "controls access based on the value of the <code>EncryptionAlgorithm</code> parameter in the "
              "request.</p><p>This allows you to require or forbid the <code>SYMMETRIC_DEFAULT</code> algorithm, which "
              "might not be specified in a request because it's the default value.</p><p>These operations use only "
              "symmetric encryption KMS keys and the <code>SYMMETRIC_DEFAULT</code> algorithm.</p>")
    + section("kms:GrantConstraintType", ["CreateGrant", "RetireGrant"],
              "<p>You can use this condition key to control access to the <code>CreateGrant</code> operation based on "
              "the type of grant constraint in the request.</p><p>The grant constraint can be one of two types: "
              "<code>EncryptionContextEquals</code> or <code>EncryptionContextSubset</code>. You can use this "
              "condition key to check that the request contains one type or the other.</p>")
    + section("kms:GrantConstraintSourceArn", ["CreateGrant"],
              "<p>You can use this condition key to control access to the <code>CreateGrant</code> operation based on "
              "the <code>SourceArn</code> value in the <code>Constraints</code> parameter of the request.</p>")
    + section("kms:GrantOperations", ["CreateGrant"],
              "<p>You can use this condition key to control access to the <code>CreateGrant</code> operation based on "
              "the grant operations in the request.</p><p>If the <code>Operations</code> parameter is missing or has "
              "a null value, the <code>CreateGrant</code> request fails.</p>")
    + section("kms:KeyOrigin", ["CreateKey", "KMS key resource operations"],
              "<p>You can use this condition key to control access to the <code>CreateKey</code> operation based on "
              "the value of the <code>Origin</code> parameter in the request.</p>")
    + section("kms:PolicyName", ["GetKeyPolicy", "PutKeyPolicy"],
              "<p>The <code>kms:PolicyName</code> condition key controls access to the <code>GetKeyPolicy</code> and "
              "<code>PutKeyPolicy</code> operations based on the value of the <code>PolicyName</code> parameter in the "
              "request.</p><p>If the request doesn't include the <code>PolicyName</code> parameter, the value of the "
              "condition key is <code>default</code> .</p>")
    + section("kms:RequestAlias", ["Cryptographic operations", "DescribeKey", "GetPublicKey"],
              "<p>To satisfy this condition, the value of the <code>KeyId</code> parameter in the request must be a "
              "matching alias name or alias ARN.</p><p>However this is permitted only when the value of the "
              "<code>KeyId</code> parameter in the request is <code>alias/finance-key</code> or an alias ARN with "
              "that alias name, such as <code>arn:aws:kms:us-west-2:111122223333:alias/finance-key</code> .</p>")
    + section("kms:ReEncryptOnSameKey", ["ReEncrypt"],
              "<p>You can use this condition key to control access to the <code>ReEncrypt</code> operation based on "
              "whether the request specifies a destination KMS key that is the same one used for the original "
              "encryption.</p><p>For example, the following key policy statement uses the "
              "<code>kms:ReEncryptOnSameKey</code> condition key to to reencrypt only when the destination KMS key "
              "is the same one used for the original encryption.</p>")
    + section("kms:ScheduleKeyDeletionPendingWindowInDays", ["ScheduleKeyDeletion"],
              "<p>You can use this condition key to limit the values that principals can specify in the "
              "<code>PendingWindowInDays</code> parameter of a <code>ScheduleKeyDeletion</code> request.</p>")
    + section("kms:TrailingDaysWithoutKeyUsage", ["DisableKey", "ScheduleKeyDeletion"],
              "<p>The <code>kms:TrailingDaysWithoutKeyUsage</code> condition key represents the number of trailing "
              "days without cryptographic operations on a KMS key, calculated from the last successful cryptographic "
              "operation, or from the KMS key's creation date or <code>TrackingStartDate</code> if the key has never "
              "been used.</p><p>You can use this condition key in key policies and IAM policies to control access to "
              "the <code>ScheduleKeyDeletion</code> and <code>DisableKey</code> operations.</p><p>The trailing days "
              "value is always rounded down. For example, if a key was last used 89.9 days ago, the value is 89.</p>"
              "<p>The <code>kms:TrailingDaysWithoutKeyUsage</code> is calculated as follows:</p><ul><li><p>For keys "
              "created on or after the <code>TrackingStartDate</code> that have not been used since tracking "
              "started:</p><p>Formula: Present Date - <code>KeyCreationDate</code></p></li><li><p>For keys created "
              "before the <code>TrackingStartDate</code> that have not been used since tracking started:</p><p>"
              "Formula: Present Date - <code>TrackingStartDate</code></p></li><li><p>For keys that have been used "
              "since tracking started, irrespective of when the key was created:</p><p>Formula: Present Date - "
              "<code>Timestamp</code> of <code>KeyLastUsage</code></p></li></ul>")
    # A key whose section says what of each alias a policy names, which its row reads.
    + section("kms:ResourceAliases", ["KMS key resource operations"],
              "<p>Use this condition key to control access to a KMS key based on the aliases that are associated with "
              "the KMS key.</p><p>To specify the alias in this policy condition, use an <a>alias name</a> , such as "
              "<code>alias/project-alpha</code> , or an alias name pattern, such as <code>alias/*test*</code> . You "
              "cannot specify an alias ARN in the value of this condition key.</p>", "IAM policies only")
    + section("kms:KeySpec", ["CreateKey", "KMS key resource operations"],
              "<p>The <code>kms:KeySpec</code> condition key controls access based on the <code>KeySpec</code> "
              "property of the KMS key.</p>")
    # A key whose section names no parameter is not read from the guide.
    + section("kms:MultiRegionKeyType", ["CreateKey", "KMS key resource operations"],
              "<p>The <code>kms:MultiRegionKeyType</code> condition key controls access based on the "
              "<code>MultiRegionKeyType</code> property of the KMS key.</p>")
    # Keys that apply only to a call a service makes for a principal: a Boolean one, with the value its example allows
    # the services with, and one the guide gives no value.
    + section("kms:GrantIsForAWSResource", ["CreateGrant", "ListGrants", "RevokeGrant"],
              "<p>Allows or denies permission for the <a>CreateGrant</a>, <a>ListGrants</a>, or <a>RevokeGrant</a> "
              "operations only when an <a>AWS service integrated with AWS KMS</a> calls the operation on the user's "
              "behalf. This condition key only applies for <a>Forward access sessions</a>.</p><p>The following "
              "example key policy statement uses the <code>kms:GrantIsForAWSResource</code> condition key. It allows "
              "AWS services that are integrated with AWS KMS, such as Amazon EBS, to create grants on this KMS key on "
              "behalf of the specified principal. It doesn't allow the specified principal to create grants "
              "directly.</p>",
              sample='<code>{"Effect": "Allow", "Action": "kms:CreateGrant", "Condition": <span>{</span>"Bool": '
                     '{<b>"kms:GrantIsForAWSResource": true</b>}}}</code>', kind="Boolean")
    + section("kms:ViaService", ["KMS key resource operations"],
              "<p>The <code>kms:ViaService</code> condition key limits use of an KMS key to requests from specified "
              "AWS services. This condition key only applies for <a>Forward access sessions</a>.</p>")
    # The guide's section of a key the reference's rows already read is left to them.
    + section("kms:CallerAccount", ["Decrypt"],
              "<p>Filters access based on the value of the <code>Account</code> parameter in the request.</p>"
              "<p>This policy statement is in the key policy for the AWS managed key for Amazon EBS. It combines "
              "the condition keys.</p>",
              sample=MANAGED_SAMPLE))


def guide(sections: str = SECTIONS, via: str = VIA) -> str:
    return f"<h1>AWS KMS condition keys</h1><p>Intro.</p>{via}{sections}<h2>Related</h2>"


def listed(operations: list[str]) -> str:
    items = "".join(f'<li class="listitem">\n<p><code class="code">{name}</code></p>\n</li>' for name in operations)
    return f'<div class="itemizedlist"><ul class="itemizedlist">{items}</ul></div>'


# The page on a key's last usage, as the guide marks it up.
USAGE = ('<h2 id="last-usage">Last usage</h2><p>Intro.</p><h3 id="tracked-crypto-operations">Tracked cryptographic '
         "operations</h3><p>Only the following successful cryptographic operations are tracked and recorded for "
         "reporting the last usage information. Non-cryptographic operations are excluded.</p>"
         + listed(["Decrypt", "Encrypt", "ReEncrypt", "Sign"])
         + '<h3 id="last-usage-considerations">Other considerations</h3><ul class="itemizedlist"><li class="listitem">'
           "<p><b>Multi-Region KMS keys</b> \u2014 Each key in a multi-Region key set maintains its own last usage "
           'information.</p></li><li class="listitem"><p><b>ReEncrypt operations</b> \u2014 The <code class="code">'
           "ReEncrypt</code> operation uses two keys: a source key for decryption and a destination key for "
           "encryption. Last usage information is recorded for both keys independently.</p></li></ul>")


# The page on creating multi-Region primary keys, as the guide marks it up.
ANSWER = ('<code class="computeroutput" copy="false"><span>{</span>\n    "KeyMetadata": <span>{</span>\n'
          '        "KeyId": "mrk-1234abcd12ab34cd56ef1234567890ab",\n        "MultiRegion": true,\n'
          '        "MultiRegionConfiguration": <span>{</span> \n            "MultiRegionKeyType": "PRIMARY",\n'
          '            "ReplicaKeys": [ ]\n      }\n    }\n}</code>')
SAMPLE = ('<pre class="programlisting"><div class="code-btn-container"></div><code class="bash ">'
          '<code class="userinput"><code class="prompt" copy="false">$ </code></code>'
          'aws kms create-key --multi-region\n' + ANSWER + "</code></pre>")
CREATE_PRIMARY = ('<html><script>var x = "To create a multi-Region primary key, use the Fake operation.";</script>'
                  '<h1 class="topictitle" id="create-primary-keys">Create multi-Region primary keys</h1><p>To create a '
                  'multi-Region primary key, the principal needs the <a>same permissions</a> that they need to create '
                  'any KMS key. You can use the <a href="./conditions-kms.html">kms:MultiRegionKeyType</a> condition '
                  'key to allow or deny permission to create\n        multi-Region primary keys.</p>'
                  '<awsui-expandable-section header="Using the AWS KMS API"><p>To create a multi-Region primary key, '
                  'use the <a>CreateKey</a> operation. Use the\n <code class="code">MultiRegion</code> parameter '
                  'with a value of <code class="code">True</code>.</p><p>For example, the following command creates a '
                  'multi-Region primary key.</p>' + SAMPLE + '</awsui-expandable-section>'
                  '<div class="prev-next"><div>Create multi-Region replica keys</div></div></html>')


def abac_row(key: str, description: str, policy: str, operations: str) -> str:
    return (f'<tr>\n<td tabindex="-1"><a href="x">{key}</a></td>\n<td tabindex="-1">{description}</td>\n'
            f'<td tabindex="-1">{policy}</td>\n<td tabindex="-1">{operations}</td>\n</tr>')


ABAC_ROWS = (abac_row("aws:ResourceTag", "Tag (key and value) on the KMS key matches the tag (key and value)\n or tag "
                      "pattern in the policy", "IAM policy only", "KMS key resource operations <sup>2</sup>")
             + abac_row("aws:RequestTag/<em>tag-key</em>", "Tag (key and value) in the request matches the tag (key "
                        "and value) or tag pattern in the policy", "Key policy and IAM policies<sup>1</sup>",
                        '<a href="t">TagResource</a>, <a href="u">UntagResource</a>')
             + abac_row("kms:RequestAlias", "Alias that represents the KMS key in the request matches the alias or "
                        "alias patterns in the policy.", "Key policy and IAM policies<sup>1</sup>",
                        "Cryptographic operations, DescribeKey, GetPublicKey"))


def abac(rows: str = ABAC_ROWS) -> str:
    return ('<html><h1 class="topictitle" id="abac">ABAC for AWS KMS</h1><h2 id="about-abac-kms">ABAC condition keys '
            'for AWS KMS</h2><p>To authorize access to KMS keys based on their tags and aliases, use the following '
            'condition keys in a key policy or IAM policy.</p><div class="table-container"><table id="d0e1"><thead>'
            '\n<tr>\n<th>ABAC condition key</th>\n<th>Description</th>\n<th>Policy type</th>\n<th>AWS KMS '
            'operations</th>\n</tr>\n</thead>' + rows + '</table></div><h2 id="abac-tag-or-alias">Tags or aliases?'
            '</h2><table><tr><td>x</td></tr></table></html>')


def pages(rows: str = ROWS, sections: str = SECTIONS, usage: str = USAGE, create_primary: str = CREATE_PRIMARY,
          abac_page: str | None = None, via: str = VIA, concepts: str = CONCEPTS):
    return {f.PAGE: page(rows), f.GUIDE: guide(sections, via), f.USAGE: usage, f.CREATE_PRIMARY: create_primary,
            f.ABAC: abac() if abac_page is None else abac_page, f.CONCEPTS: concepts}.__getitem__


def test_each_key_the_rows_give_the_caller_s_account_or_the_key_of_each_pair_is_read():
    built = f.build(pages())
    keys = {entry["key"]: entry for entry in built["keys"]}
    assert keys["kms:CallerAccount"] == {"key": "kms:CallerAccount", "callerAccount": True,
                                         "row": keys["kms:CallerAccount"]["row"]}
    assert keys["kms:EncryptionContextKeys"]["keysOf"] == CONTEXT
    assert keys["kms:EncryptionContextKeys"]["pairedRow"].endswith("the key and value in each key-value encryption "
                                                                   "context pair")
    # Every row of the table of condition keys is copied, and none of the actions table.
    assert [entry["key"] for entry in built["rows"]] == sorted(
        ["kms:CallerAccount", CONTEXT, "kms:EncryptionContextKeys", "kms:KeySpec", "kms:MultiRegionKeyType",
         "kms:ResourceAliases"])


def test_each_key_whose_section_of_the_guide_names_its_parameter_is_read_from_it():
    keys = {entry["key"]: entry for entry in f.build(pages())["keys"]}
    # Its section names no parameter: the key is read from the page on creating multi-Region primary keys alone.
    assert keys["kms:MultiRegionKeyType"]["command"] == "aws kms create-key --multi-region"
    read = {key: (entry.get("member"), entry.get("operations")) for key, entry in keys.items()
            if "member" in entry and "prefix" not in entry and "given" not in entry}
    assert read == {
        "kms:DataKeyPairSpec": ("KeyPairSpec", ["GenerateDataKeyPair", "GenerateDataKeyPairWithoutPlaintext"]),
        "kms:EncryptionAlgorithm": ("EncryptionAlgorithm", ["Decrypt", "Encrypt", "ReEncrypt"]),
        "kms:GrantConstraintSourceArn": ("Constraints.SourceArn", ["CreateGrant"]),
        # The section's one parameter, named where it says what a request lacking it does.
        "kms:GrantOperations": ("Operations", ["CreateGrant"]),
        # The operation its sentence names, not the resource operations its table gives too.
        "kms:KeyOrigin": ("Origin", ["CreateKey"]),
        "kms:PolicyName": ("PolicyName", ["GetKeyPolicy", "PutKeyPolicy"]),
        "kms:ScheduleKeyDeletionPendingWindowInDays": ("PendingWindowInDays", ["ScheduleKeyDeletion"]),
    }
    assert keys["kms:DataKeyPairSpec"]["sentence"].endswith("based on the value of the KeyPairSpec parameter in the "
                                                            "request.")


def test_a_name_or_arn_the_types_a_request_has_and_the_value_a_request_without_one_gives_are_read():
    keys = {entry["key"]: entry for entry in f.build(pages())["keys"]}
    alias = keys["kms:RequestAlias"]
    assert (alias["member"], alias["prefix"], "operations" in alias) == ("KeyId", "alias/", False)
    assert alias["example"].endswith("such as arn:aws:kms:us-west-2:111122223333:alias/finance-key.")
    constraint = keys["kms:GrantConstraintType"]
    # RetireGrant, which the table gives too, has no constraint its sentence reads.
    assert (constraint["names"], constraint["operations"]) == (
        ["EncryptionContextEquals", "EncryptionContextSubset"], ["CreateGrant"])
    algorithm = keys["kms:EncryptionAlgorithm"]
    assert (algorithm["default"], algorithm["always"], algorithm["alwaysValue"]) == (
        "SYMMETRIC_DEFAULT", ["GenerateDataKey", "GenerateDataKeyPair"], "SYMMETRIC_DEFAULT")
    assert algorithm["alwaysSentence"].startswith("These operations use only symmetric encryption KMS keys")
    assert (keys["kms:PolicyName"]["default"], "always" in keys["kms:PolicyName"]) == ("default", False)
    assert "default" not in keys["kms:DataKeyPairSpec"]


def test_a_key_of_whether_two_resources_are_the_same_one_is_read_as_such():
    keys = {entry["key"]: entry for entry in f.build(pages())["keys"]}
    # The key is read from no parameter: the resources it compares are left to the request resource table.
    assert keys["kms:ReEncryptOnSameKey"] == {
        "key": "kms:ReEncryptOnSameKey", "same": True, "operations": ["ReEncrypt"],
        "sentence": "You can use this condition key to control access to the ReEncrypt operation based on whether the "
                    "request specifies a destination KMS key that is the same one used for the original encryption."}


def test_a_key_of_the_time_since_a_recorded_date_is_read_from_each_formula():
    entry = {entry["key"]: entry for entry in f.build(pages())["keys"]}["kms:TrailingDaysWithoutKeyUsage"]
    # The member each formula takes its date from, a field of a record as the record's member, and its case.
    assert [{name: value for name, value in case.items() if name != "sentence"} for case in entry["since"]] == [
        {"member": "KeyCreationDate", "used": False, "created": "on or after", "than": "TrackingStartDate"},
        {"member": "TrackingStartDate", "used": False, "created": "before", "than": "TrackingStartDate"},
        {"member": "KeyLastUsage.Timestamp", "used": True}]
    assert (entry["unit"], entry["rounding"], entry["operations"]) == (
        "day", "down", ["DisableKey", "ScheduleKeyDeletion"])
    assert entry["since"][2]["sentence"].endswith("Formula: Present Date - Timestamp of KeyLastUsage")
    assert entry["roundingSentence"] == "The trailing days value is always rounded down."
    assert "member" not in entry
    # The operations the record holds the use of, as the usage page lists them, and the one it says records its use for
    # both of the two keys it uses.
    assert entry["tracked"]["operations"] == ["Decrypt", "Encrypt", "ReEncrypt", "Sign"]
    assert entry["tracked"]["sentence"].startswith("Only the following successful cryptographic operations are tracked")
    assert list(entry["tracked"]["twoKeys"]) == ["ReEncrypt"]
    assert entry["tracked"]["twoKeys"]["ReEncrypt"].endswith("Last usage information is recorded for both keys "
                                                             "independently.")


def test_a_key_of_a_property_of_the_kms_key_an_operation_uses_is_read_from_its_row():
    built = f.build(pages())
    assert [{name: value for name, value in entry.items() if name != "row"} for entry in built["properties"]] == [
        {"key": "kms:KeySpec", "property": "KeySpec", "policyType": "Key policies and IAM policies"},
        {"key": "kms:MultiRegionKeyType", "property": "MultiRegionKeyType",
         "policyType": "Key policies and IAM policies"}]
    assert built["properties"][0]["row"].endswith("any operation that is authorized for a KMS key resource")


def test_a_row_of_a_property_whose_wording_changed_is_refused():
    with pytest.raises(ValueError, match="without the operations it holds it on"):
        f.build(pages(ROWS.replace(" Use it to qualify authorization of the CreateKey operation or any operation that "
                                   "is authorized for a KMS key resource", "", 1)))
    with pytest.raises(ValueError, match="gives no key a property of the KMS key"):
        f.build(pages(ROWS.replace("property of the AWS KMS key", "value of the AWS KMS key")))
    # One row reworded while still naming a property of the key is refused, not dropped beside the others.
    with pytest.raises(ValueError, match="kms:MultiRegionKeyType a property of the AWS KMS key in words it does not"):
        f.build(pages(ROWS.replace("MultiRegionKeyType property of the AWS KMS key created by or used in",
                                   "MultiRegionKeyType property of the AWS KMS key that an operation uses in")))


def test_a_usage_page_whose_layout_or_wording_changed_is_refused():
    for changed in (USAGE.replace("Only the following", "The following"),
                    USAGE.replace('<code class="code">Sign</code>', "Sign"),
                    USAGE.replace('id="tracked-crypto-operations"', 'id="tracked"')):
        with pytest.raises(ValueError, match="lists no operations whose use it tracks"):
            f.build(pages(usage=changed))
    for changed in (USAGE.replace("recorded for both keys", "recorded for the source key"),
                    USAGE.replace("operation uses two keys", "operation uses keys"),
                    USAGE.replace(listed(["Decrypt", "Encrypt", "ReEncrypt", "Sign"]), listed(["Decrypt"]))):
        with pytest.raises(ValueError, match="records its use for both"):
            f.build(pages(usage=changed))


def test_a_key_allowing_the_creation_of_a_kind_of_kms_key_holds_what_the_sample_creating_it_answers():
    keys = {entry["key"]: entry for entry in f.build(pages())["keys"]}
    entry = keys["kms:MultiRegionKeyType"]
    assert {name: value for name, value in entry.items() if "entence" not in name} == {
        "key": "kms:MultiRegionKeyType", "member": "MultiRegion", "operations": ["CreateKey"], "given": "True",
        "value": "PRIMARY", "command": "aws kms create-key --multi-region"}
    assert entry["sentence"].endswith("allow or deny permission to create multi-Region primary keys.")
    assert entry["createSentence"] == ("To create a multi-Region primary key, use the CreateKey operation. Use the "
                                       "MultiRegion parameter with a value of True.")
    assert f.kebab("CreateKey") == "create-key" and f.kebab("MultiRegion") == "multi-region"


def test_a_page_on_creating_a_kind_of_kms_key_saying_it_otherwise_is_refused():
    for original, reworded, refusal in (
            ("to allow or deny permission to create", "to allow creating", "does not say once which key"),
            ("use the <a>CreateKey</a> operation.", "call <a>CreateKey</a>.", "does not say once which key"),
            ("create\n        multi-Region primary keys.", "create\n        multi-Region keys.",
             "does not say once which key"),
            ("parameter with a value of", "parameter set to", "does not give the parameter")):
        with pytest.raises(ValueError, match=refusal):
            f.build(pages(create_primary=CREATE_PRIMARY.replace(original, reworded, 1)))
    # A sample of another command, or answering the property other than once, gives no value.
    for changed in (CREATE_PRIMARY.replace("create-key --multi-region", "create-key"),
                    CREATE_PRIMARY.replace("aws kms create-key", "aws kms replicate-key"),
                    CREATE_PRIMARY.replace('"MultiRegionKeyType": "PRIMARY",', ""),
                    CREATE_PRIMARY.replace(SAMPLE, SAMPLE + SAMPLE.replace("PRIMARY", "REPLICA"))):
        with pytest.raises(ValueError, match="no one sample of aws kms create-key --multi-region answering"):
            f.build(pages(create_primary=changed))
    # A sample naming the property twice in one object, which a decoder keeps only the last of, is refused.
    with pytest.raises(ValueError, match="naming a member twice in one object"):
        f.build(pages(create_primary=CREATE_PRIMARY.replace(
            '"MultiRegionKeyType": "PRIMARY",', '"MultiRegionKeyType": "REPLICA", "MultiRegionKeyType": "PRIMARY",')))
    # The key has to be one a row gives a property of the KMS key an operation creates.
    with pytest.raises(ValueError, match="gives kms:MultiRegionKey no property"):
        f.build(pages(create_primary=CREATE_PRIMARY.replace(">kms:MultiRegionKeyType<", ">kms:MultiRegionKey<")))
    with pytest.raises(ValueError, match="has no body"):
        f.build(pages(create_primary=CREATE_PRIMARY.replace('class="topictitle"', "")))


def test_a_page_whose_layout_or_wording_changed_is_refused():
    with pytest.raises(ValueError, match="no section of condition keys"):
        f.build({f.PAGE: ROWS, f.GUIDE: guide()}.__getitem__)
    with pytest.raises(ValueError, match="no key the caller's account"):
        f.build(pages(ROWS.replace("account ID of the caller", "account of the caller")))
    with pytest.raises(ValueError, match="0 keys the key and value"):
        f.build(pages(ROWS.replace("evaluates the key and value", "evaluates the pair")))
    with pytest.raises(ValueError, match="no key the key of each pair"):
        f.build(pages(ROWS.replace("evaluates only the key in", "evaluates only")))
    with pytest.raises(ValueError, match="no section of a condition key"):
        f.build(pages(sections="<p>Nothing</p>"))
    with pytest.raises(ValueError, match="a table of 4 columns"):
        f.build(pages(sections=SECTIONS.replace("<td>Single-valued</td>", "", 1)))
    with pytest.raises(ValueError, match="without one example of both"):
        f.build(pages(sections=SECTIONS.replace("alias/finance-key</code> or", "finance-key</code> or")))
    with pytest.raises(ValueError, match="not one"):
        f.build(pages(sections=SECTIONS.replace("<code>ScheduleKeyDeletion</code> request.</p>",
                                                "<code>ScheduleKeyDeletion</code> request.</p><p>It is also based "
                                                "on the value of the <code>Days</code> parameter.</p>")))
    with pytest.raises(ValueError, match="a default for Name"):
        f.build(pages(sections=SECTIONS.replace("doesn't include the <code>PolicyName</code>",
                                                "doesn't include the <code>Name</code>")))
    for wording in ("always rounded down", "to control access to the", "created before the", "that have been used"):
        with pytest.raises(ValueError, match="no one rounding"):
            f.build(pages(sections=SECTIONS.replace(wording, "reworded")))
    # A formula given a term after its member is refused, not read as the formula it was.
    for member, changed in (("<code>KeyCreationDate</code></p>", "<code>KeyCreationDate</code> + 1</p>"),
                            ("<code>KeyLastUsage</code></p>", "<code>KeyLastUsage</code> of <code>Grant</code></p>"),
                            ("<code>TrackingStartDate</code></p>", "<code>TrackingStartDate</code> minus one</p>")):
        with pytest.raises(ValueError, match="no one rounding"):
            f.build(pages(sections=SECTIONS.replace(member, changed)))
    for kind, wording in (("prefix", "must be a matching"), ("names", "can be one of two types"),
                          ("default", "the value of the condition key is"), ("always", "These operations use only"),
                          ("same", "that is the same one used for"), ("since", "represents the number of trailing")):
        with pytest.raises(ValueError, match=f"gives no key a {kind}"):
            changed = SECTIONS.replace(wording, "reworded")
            if kind == "default":
                changed = changed.replace("because it's the default value", "reworded")
            f.build(pages(sections=changed))


def test_a_key_that_applies_only_for_forward_access_sessions_is_read_with_the_value_its_example_allows():
    built = f.build(pages())
    forwarded = {entry["key"]: entry for entry in built["forwarded"]}
    assert forwarded["kms:GrantIsForAWSResource"] == {
        "key": "kms:GrantIsForAWSResource", "conditionType": "Boolean",
        "operations": ["CreateGrant", "ListGrants", "RevokeGrant"],
        "operationsSentence": "Allows or denies permission for the CreateGrant, ListGrants, or RevokeGrant operations "
                              "only when an AWS service integrated with AWS KMS calls the operation on the user's "
                              "behalf.",
        "sentence": "This condition key only applies for Forward access sessions.",
        "value": "true",
        "valueSentence": "It allows AWS services that are integrated with AWS KMS, such as Amazon EBS, to create "
                         "grants on this KMS key on behalf of the specified principal."}
    # One of another condition type is read with no value, and with no operation where its table names none.
    assert forwarded["kms:ViaService"] == {
        "key": "kms:ViaService", "conditionType": "String", "operations": [],
        "operationsSentence": "The kms:ViaService condition key limits use of an KMS key to requests from specified "
                              "AWS services.",
        "sentence": "This condition key only applies for Forward access sessions."}
    # Neither is read from a request member.
    assert not set(forwarded) & {entry["key"] for entry in built["keys"]}


def test_a_key_said_to_apply_for_forward_access_sessions_in_other_words_is_refused():
    with pytest.raises(ValueError, match="kms:GrantIsForAWSResource's section in words it does not read"):
        f.build(pages(sections=SECTIONS.replace("only applies for <a>Forward", "applies for <a>Forward", 1)))
    with pytest.raises(ValueError, match="no allowing statement with a Bool condition on it"):
        f.build(pages(sections=SECTIONS.replace('"Bool": ', '"Null": ')))
    with pytest.raises(ValueError, match="no allowing statement with a Bool condition on it"):
        f.build(pages(sections=SECTIONS.replace('"kms:GrantIsForAWSResource": true', '"kms:GrantIsForAWSResource": '
                                                                                    '"true"')))
    with pytest.raises(ValueError, match="1 examples and 0 sentences saying one allows the services"):
        f.build(pages(sections=SECTIONS.replace("It allows AWS services", "It lets AWS services")))
    with pytest.raises(ValueError, match="example as no JSON"):
        f.build(pages(sections=SECTIONS.replace('"Effect": "Allow", "Action": "kms:CreateGrant"',
                                                '"Effect": "Allow" "Action": "kms:CreateGrant"')))
    with pytest.raises(ValueError, match="no key that only applies for forward access sessions"):
        f.build(pages(sections=SECTIONS.replace(" This condition key only applies for <a>Forward access "
                                                "sessions</a>.", "")))


def test_a_key_of_what_is_associated_with_the_kms_key_is_read_from_its_row_and_its_section():
    built = f.build(pages())
    assert [{name: value for name, value in entry.items() if name not in ("row", "sentence", "policyType")}
            for entry in built["associations"]] == [
        {"key": "kms:ResourceAliases", "plural": "aliases", "kind": "alias", "held": "name"}]
    assert built["associations"][0]["sentence"].startswith("To specify the alias in this policy condition, use an "
                                                           "alias name, such as alias/project-alpha")
    # With the policy type its table gives it on KMS key resource operations, as each property has its own.
    assert built["associations"][0]["policyType"] == "IAM policies only"
    assert {entry["key"]: entry["policyType"] for entry in built["properties"]} == {
        "kms:KeySpec": "Key policies and IAM policies", "kms:MultiRegionKeyType": "Key policies and IAM policies"}
    # Nor is the key read as one naming a parameter, a property or anything else.
    assert "kms:ResourceAliases" not in {entry["key"] for entry in built["keys"]}
    assert "kms:ResourceAliases" not in {entry["key"] for entry in built["properties"]}


def test_a_key_of_what_is_associated_whose_wording_changed_is_refused():
    with pytest.raises(ValueError, match="in words it does not read"):
        f.build(pages(rows=ROWS.replace("based on aliases associated", "by the aliases associated")))
    with pytest.raises(ValueError, match="does not say once what of each of the aliases"):
        f.build(pages(sections=SECTIONS.replace("use an <a>alias name</a>", "give an alias name")))
    # The kind the section names must be the one the row names.
    with pytest.raises(ValueError, match="does not say once what of each of the aliases"):
        f.build(pages(sections=SECTIONS.replace("specify the alias in this policy condition, use an <a>alias",
                                                "specify the grant in this policy condition, use a <a>grant")))
    with pytest.raises(ValueError, match="gives no key what is associated"):
        f.build(pages(rows=ROWS.replace(row("kms:ResourceAliases", "Filters access to specified AWS KMS operations "
                                                                   "based on aliases associated with the AWS KMS key",
                                            "ArrayOfString"), "")))


def test_a_policy_type_is_paired_with_the_operations_of_its_table():
    paired = f.policy_types(guide(section("kms:Example", ["CreateKey", "KMS key resource operations"], "<p>x</p>",
                                          "IAM policies</p><p>Key policies and IAM policies")))
    assert paired == {"kms:Example": {"CreateKey": "IAM policies",
                                      "KMS key resource operations": "Key policies and IAM policies"}}
    with pytest.raises(ValueError, match="2 policy types for 3 operations"):
        f.policy_types(guide(section("kms:Example", ["CreateKey", "PutKeyPolicy", "KMS key resource operations"],
                                     "<p>x</p>", "IAM policies</p><p>Key policies and IAM policies")))
    # A key read from the KMS key whose section gives no type on its resource operations is refused.
    with pytest.raises(ValueError, match="gives kms:KeySpec no policy type on KMS key resource operations"):
        f.build(pages(sections=SECTIONS.replace('<p><code class="code">CreateKey</code></p><p>KMS key resource '
                                                'operations</p></td><td><p>Key policies and IAM policies</p></td></tr>'
                                                '</table></div><p>The <code>kms:KeySpec</code>',
                                                '<p><code class="code">CreateKey</code></p></td><td><p>IAM policies'
                                                '</p></td></tr></table></div><p>The <code>kms:KeySpec</code>')))


def test_each_row_of_the_abac_table_is_read_with_its_policy_type_and_operations():
    built = f.build(pages())
    assert built["abac"] == [
        {"key": "aws:RequestTag/tag-key", "description": "Tag (key and value) in the request matches the tag (key and "
                                                         "value) or tag pattern in the policy",
         "policyType": "Key policy and IAM policies", "operations": ["TagResource", "UntagResource"]},
        {"key": "aws:ResourceTag", "description": "Tag (key and value) on the KMS key matches the tag (key and value) "
                                                  "or tag pattern in the policy",
         "policyType": "IAM policy only", "operations": ["KMS key resource operations"]},
        {"key": "kms:RequestAlias", "description": "Alias that represents the KMS key in the request matches the alias "
                                                   "or alias patterns in the policy.",
         "policyType": "Key policy and IAM policies",
         "operations": ["Cryptographic operations", "DescribeKey", "GetPublicKey"]}]


def test_an_abac_table_whose_layout_changed_is_refused():
    with pytest.raises(ValueError, match="has no table of ABAC condition keys"):
        f.build(pages(abac_page=abac().replace('id="about-abac-kms"', 'id="abac-keys"')))
    with pytest.raises(ValueError, match="the columns"):
        f.build(pages(abac_page=abac().replace("<th>Policy type</th>", "<th>Policies</th>")))
    with pytest.raises(ValueError, match="gives a row of its table"):
        f.build(pages(abac_page=abac(ABAC_ROWS.replace("<td tabindex=\"-1\">IAM policy only</td>\n", ""))))
    with pytest.raises(ValueError, match="gives a row of its table"):
        f.build(pages(abac_page=abac(ABAC_ROWS.replace('<a href="x">aws:ResourceTag</a>', "Resource tags"))))
    with pytest.raises(ValueError, match="gives no ABAC condition key"):
        f.build(pages(abac_page=abac("")))


def test_the_statement_of_an_aws_managed_key_its_via_service_names_and_its_alias_format_are_read():
    assert f.build(pages())["managedKeys"] == {
        "service": "Amazon EBS",
        "statementSentence": "This policy statement is in the key policy for the AWS managed key for Amazon EBS.",
        "statement": MANAGED_STATEMENT,
        "viaServiceSentence": "All AWS managed keys use a kms:ViaService condition key in their key policy document. "
                              "This condition allows the KMS key to be used only for requests that come from the "
                              "service that created the KMS key.",
        "viaServices": [{"service": "Amazon Elastic Block Store (Amazon EBS)",
                         "viaService": "ec2.AWS_region.amazonaws.com (EBS only)"},
                        {"service": "AWS Systems Manager", "viaService": "ssm.AWS_region.amazonaws.com"}],
        "aliasSentence": "You can also identify AWS managed keys by their aliases, which have the format aws/ "
                         "service-name, such as aws/redshift.",
        "aliasFormat": "aws/service-name"}


def test_a_guide_saying_an_aws_managed_key_s_policy_otherwise_is_refused():
    with pytest.raises(ValueError, match="says no statement is in the key policy of an AWS managed key"):
        f.build(pages(sections=SECTIONS.replace("This policy statement is in", "This statement is in")))
    with pytest.raises(ValueError, match="2 samples"):
        f.build(pages(sections=SECTIONS.replace(MANAGED_SAMPLE, MANAGED_SAMPLE + '</pre><pre>{}')))
    with pytest.raises(ValueError, match="as no JSON"):
        f.build(pages(sections=SECTIONS.replace(MANAGED_SAMPLE, MANAGED_SAMPLE[:-20])))
    with pytest.raises(ValueError, match="no allowing statement"):
        f.build(pages(sections=SECTIONS.replace('"Effect": "Allow"', '"Effect": "Deny"')))
    with pytest.raises(ValueError, match="what every AWS managed key's policy holds"):
        f.build(pages(via=VIA.replace("All AWS managed keys use", "AWS managed keys use")))
    with pytest.raises(ValueError, match="no table of ViaService names"):
        f.build(pages(via=VIA.replace('id="viaService_table"', 'id="via"')))
    with pytest.raises(ValueError, match="the columns"):
        f.build(pages(via=VIA.replace("<th>Service name</th>", "<th>Service</th>")))
    with pytest.raises(ValueError, match="gives a row of its table of ViaService names"):
        f.build(pages(via=VIA.replace("<td>AWS Systems Manager</td>", "")))
    with pytest.raises(ValueError, match="gives no ViaService name"):
        f.build(pages(via=re.sub(r"<tr><td>.*?</tr>", "", VIA)))
    with pytest.raises(ValueError, match="format of an AWS managed key's alias"):
        f.build(pages(concepts=CONCEPTS.replace("which have the format", "in the format")))


def test_the_file_is_stale_when_a_page_says_something_else():
    vendored = f.build(pages())
    assert not f.stale(vendored, page(), guide(), USAGE, CREATE_PRIMARY, abac(), CONCEPTS)
    assert f.stale(vendored, page(), guide(), USAGE, CREATE_PRIMARY.replace("PRIMARY", "REPLICA"), abac(), CONCEPTS)
    assert f.stale(vendored, page(ROWS.replace("KeySpec property", "KeySpec value")), guide(), USAGE, CREATE_PRIMARY,
                   abac(), CONCEPTS)
    assert f.stale(vendored, page(), guide(SECTIONS.replace("PendingWindowInDays", "PendingWindow")), USAGE,
                   CREATE_PRIMARY, abac(), CONCEPTS)
    assert f.stale(vendored, page(), guide(), USAGE.replace(">Sign<", ">Verify<"), CREATE_PRIMARY, abac(), CONCEPTS)
    assert f.stale(vendored, page(), guide(SECTIONS.replace("use an <a>alias name</a>", "use an <a>alias id</a>")),
                   USAGE, CREATE_PRIMARY, abac(), CONCEPTS)
    assert f.stale(vendored, page(), guide(SECTIONS.replace("<p>IAM policies only</p>",
                                                            "<p>Key policies and IAM policies</p>")), USAGE,
                   CREATE_PRIMARY, abac(), CONCEPTS)
    assert f.stale(vendored, page(), guide(), USAGE, CREATE_PRIMARY,
                   abac(ABAC_ROWS.replace("IAM policy only", "Key policy and IAM policies")), CONCEPTS)
    assert f.stale(vendored, page(), guide(via=VIA.replace(" (EBS only)", "")), USAGE, CREATE_PRIMARY, abac(),
                   CONCEPTS)
    assert f.stale(vendored, page(), guide(), USAGE, CREATE_PRIMARY, abac(), CONCEPTS.replace("aws/redshift", "aws/s3"))
    assert f.stale(vendored, page(), guide(SECTIONS.replace('"kms:GrantIsForAWSResource": true',
                                                            '"kms:GrantIsForAWSResource": false')), USAGE,
                   CREATE_PRIMARY, abac(), CONCEPTS)
