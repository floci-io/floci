#!/usr/bin/env python3
"""Tests for fetch_s3_conditions.py, on pages in the markup of the Service Authorization Reference and the S3 user
guide."""
from __future__ import annotations

import pytest

import fetch_s3_conditions as f

KEY = "s3:x-amz-server-side-encryption-aws-kms-key-id"
KEY_ARN = "arn:${Partition}:kms:${Region}:${Account}:key/${KeyId}"
ROW = "Filters access by AWS KMS customer managed CMK for server-side encryption"
FORMAT = ('arn:aws:kms:<code class="replaceable">region</code>:<code class="replaceable">acct-id</code>:key/'
          '<code class="replaceable">key-id</code>')
USED = ("Regardless, the AWS KMS key ID that Amazon S3 uses for object encryption must match the AWS KMS key ID in the "
        "policy, otherwise Amazon S3 denies the request.")


def row(first: str, second: str) -> str:
    return f'<tr><td><a id="key-{first}">{first}</a></td><td><p>{second}</p></td><td>ARN</td></tr>'


def page(prefix: str, keys: str = "", types: str = "") -> str:
    return (f'<p>(service prefix: <code class="code">{prefix}</code>)</p>'
            f"<table><tr><th>Resource types</th><th>ARN</th></tr>{types}</table>"
            f"<table><tr><th>Condition keys</th><th>Description</th><th>Type</th></tr>{keys}</table>")


def guide(policy_format: str = FORMAT, used: str = USED) -> str:
    # The guide's line breaks and indentation, which the script reads as single spaces.
    return (f'<p>To require that a particular AWS KMS key be used to encrypt the objects in a\n            bucket, you '
            f'can use the <code class="code">{KEY}</code>\n            condition key. To specify the KMS key, you must '
            f'use a key Amazon Resource Name (ARN)\n            that is in the\n                    '
            f'<code class="code">{policy_format}</code>\n            format. AWS Identity and Access Management does '
            f'not validate if the string exists. </p><div><p>Note {used}</p></div>')


CREATION = "s3:ObjectCreationOperation"
CREATION_ROW = "Filters access by whether or not the operation creates an object"
FIELDS = "s3:InventoryAccessibleOptionalFields"
FIELDS_ROW = ("Filters access by restricting which optional metadata fields a user can add when configuring S3 "
              "Inventory reports")
KEYS = (row(KEY, ROW) + row("s3:x-amz-server-side-encryption", "Filters access by server-side encryption")
        + row("s3:versionid", "Filters access by a specific object version") + row(CREATION, CREATION_ROW)
        + row(FIELDS, FIELDS_ROW))
TYPES = (row("alias", "arn:${Partition}:kms:${Region}:${Account}:alias/${Alias}") + row("key", KEY_ARN))
INDEX = ('<a href="./list_amazons3.html">Amazon S3 (s3)</a>'
         '<a href="./list_kms.html">AWS Key Management Service (kms)</a>')
SAME = ("Each Amazon S3 condition key maps to the same name request header allowed by the API on which the condition "
        "can be set.")
BEHAVIOUR = "Amazon S3\u2010specific condition keys dictate the behavior of the same name request headers."
EXAMPLE = ("For example, the condition key s3:VersionId used to grant conditional permission for the "
           "s3:GetObjectVersion permission defines behavior of the versionId query parameter that you set in a GET "
           "Object request.")


def named(same: str = SAME, example: str = EXAMPLE) -> str:
    # The page's markup: the keys and actions in code, the sentences broken across lines.
    marked = example.replace("s3:VersionId", '<code class="code">s3:VersionId</code>\n   ').replace(
        "s3:GetObjectVersion", '<code class="code">s3:GetObjectVersion</code>')
    return f"<p>{same}\n            {BEHAVIOUR} {marked}</p>"


EXEMPT = ('For multipart uploads you must specify the <code class="code">s3:ObjectCreationOperation</code> condition\n'
          '    key to exempt the <code class="code">CreateMultipartUpload</code>, <code class="code">UploadPart</code>,'
          ' and <code class="code">UploadPartCopy</code> operations, as these APIs don\'t accept conditional headers.')
ALLOWS = ('This policy also sets the <code class="code">s3:ObjectCreationOperation</code> condition key which allows '
          'for multipart uploads using the <code class="code">CreateMultipartUpload</code>, '
          '<code class="code">UploadPart</code>, and <code class="code">UploadPartCopy</code> APIs.')
REFUSED = ('<code class="code">CopyObject</code> requests without an If-None-Match or If-Match HTTP header fail with a '
           '403 Access Denied error.')
BOUND = ('All <code class="code">PutObject</code> and <code class="code">CompleteMultipartUpload</code>\n    requests '
         'to the specified bucket must include the <code class="code">if-match</code> header to\n    succeed.')


def policy(*statements: str) -> str:
    # The page's markup: each brace in a span, a replaceable part in code.
    body = ", ".join(statements).replace("{", "<span>{</span>")
    return (f'<pre class="programlisting"><div class="code-btn-container"></div><code class="json ">'
            f'<span>{{</span>"Version": "2012-10-17", "Statement": [{body}]}}</code></pre>')


def statement(effect: str, condition: str = "") -> str:
    return ('{"Effect": "%s", "Action": "s3:PutObject", "Resource": "arn:aws:s3:::<code class="replaceable">'
            'amzn-s3-demo-bucket1</code>/*"%s}' % (effect, f', "Condition": {condition}' if condition else ""))


EXEMPTING = statement("Allow", '{"Bool": {"s3:ObjectCreationOperation": "false"}}')
DENYING = statement("Deny", '{"Null": {"s3:if-match": "true"}, "Bool": {"s3:ObjectCreationOperation": "true"}}')
CONDITIONAL = statement("Allow", '{"Null": {"s3:if-none-match": "false"}}')


def enforce(exempt: str = EXEMPT, refused: str = REFUSED, bound: str = BOUND, denying: str = DENYING) -> str:
    return (f"<p>{exempt}</p><p>{refused}</p><p>{bound}</p><p>{ALLOWS}</p>"
            f"{policy(statement('Allow'), denying)}<p>{ALLOWS}</p>"
            f"{policy(CONDITIONAL, EXEMPTING)}")


# The example bucket policies page's passage on the optional fields, in its markup.
PERMISSION = ("Some object metadata fields in S3 Inventory report configurations are optional, meaning that they're "
              "available by default but they can be restricted when you grant a user the "
              '<code class="code">s3:PutInventoryConfiguration</code> permission.')
CONTROL = ('You can control whether users can include these optional metadata fields in their reports by using the '
           '<code class="code">s3:InventoryAccessibleOptionalFields</code> condition key.')
LISTED = ("For a list of the optional metadata fields available in S3 Inventory, see <a href=\"https://docs.aws.amazon"
          ".com/AmazonS3/latest/API/API_PutBucketInventoryConfiguration.html#API_PutBucketInventoryConfiguration_"
          "RequestBody\">OptionalFields</a> in the <em>Amazon Simple Storage Service API Reference</em>.")


def policies(permission: str = PERMISSION, control: str = CONTROL, listed: str = LISTED) -> str:
    return f"<p>To restrict a user, remove the permission.</p>\n<p>{permission} {control}\n    {listed}</p>"


def pages(s3: str | None = None, user_guide: str | None = None, index: str = INDEX, kms: str | None = None,
          same_name: str | None = None, enforced: str | None = None, examples: str | None = None):
    return {f.PAGE: page("s3", KEYS) if s3 is None else s3, f.GUIDE: guide() if user_guide is None else user_guide,
            f.INDEX: index, f.SERVICE_PAGES[0]: page("kms", types=TYPES) if kms is None else kms,
            f.NAMED_PAGE: named() if same_name is None else same_name,
            f.ENFORCE_PAGE: enforce() if enforced is None else enforced,
            f.POLICIES_PAGE: policies() if examples is None else examples}.__getitem__


def test_a_key_the_guide_gives_the_format_of_another_services_arn_is_read_as_that_services_type():
    # The format is the ARN of KMS's key, not its alias, with the guide's placeholders for the key's variables.
    assert f.build(pages())["keys"][2:] == [
        {"key": KEY, "service": "AWS Key Management Service", "namespace": "kms", "type": "key", "arn": KEY_ARN,
         "row": ROW, "policyFormat": "arn:aws:kms:region:acct-id:key/key-id",
         "formatSentence": "To specify the KMS key, you must use a key Amazon Resource Name (ARN) that is in the "
                           "arn:aws:kms:region:acct-id:key/key-id format.",
         "usedSentence": USED}]


def test_the_conditional_writes_page_gives_each_operation_the_value_its_policies_condition_on():
    # The exempted operations take the value of the Allow statements that, as the notes say, let them run; the
    # creations that must carry a conditional header, or fail without one, the value of the Deny refusing them.
    assert f.build(pages())["keys"][1] == {
        "key": CREATION, "row": CREATION_ROW,
        "operationValues": {"CompleteMultipartUpload": "true", "CopyObject": "true", "CreateMultipartUpload": "false",
                            "PutObject": "true", "UploadPart": "false", "UploadPartCopy": "false"},
        "exemptSentence": "For multipart uploads you must specify the s3:ObjectCreationOperation condition key to "
                          "exempt the CreateMultipartUpload, UploadPart, and UploadPartCopy operations, as these APIs "
                          "don't accept conditional headers.",
        "allowsSentence": "This policy also sets the s3:ObjectCreationOperation condition key which allows for "
                          "multipart uploads using the CreateMultipartUpload, UploadPart, and UploadPartCopy APIs.",
        "boundSentences": ["All PutObject and CompleteMultipartUpload requests to the specified bucket must include "
                           "the if-match header to succeed.",
                           "CopyObject requests without an If-None-Match or If-Match HTTP header fail with a 403 "
                           "Access Denied error."]}


def test_a_conditional_writes_page_saying_something_else_is_refused():
    with pytest.raises(ValueError, match="does not say which operations a key exempts"):
        f.build(pages(enforced=enforce(exempt=EXEMPT.replace("to exempt", "to allow"))))
    with pytest.raises(ValueError, match="gives no row"):
        f.build(pages(s3=page("s3", KEYS.replace(CREATION, "s3:ObjectCreation"))))
    with pytest.raises(ValueError, match="allow other operations"):
        f.build(pages(enforced=enforce().replace("APIs.", "APIs.", 1).replace(
            '<code class="code">UploadPartCopy</code> APIs', '<code class="code">CopyObject</code> APIs', 1)))
    with pytest.raises(ValueError, match="not one of each"):
        f.build(pages(enforced=enforce(denying=DENYING.replace('"true"}}', '"false"}}'))))
    with pytest.raises(ValueError, match="other than for a request carrying no header it names"):
        f.build(pages(enforced=enforce(denying=DENYING.replace("s3:if-match", "s3:x-amz-acl"))))
    # A Deny on the header's presence, not its absence, refuses the requests that carry one.
    with pytest.raises(ValueError, match="other than for a request carrying no header it names"):
        f.build(pages(enforced=enforce(denying=DENYING.replace('"s3:if-match": "true"', '"s3:if-match": "false"'))))
    with pytest.raises(ValueError, match="other than for a request carrying no header it names"):
        f.build(pages(enforced=enforce(denying=DENYING.replace('"Deny"', '"Allowed"'))))
    with pytest.raises(ValueError, match="which a Bool condition does not take"):
        f.build(pages(enforced=enforce(denying=DENYING.replace('"s3:ObjectCreationOperation": "true"',
                                                               '"s3:ObjectCreationOperation": "yes"'))))
    with pytest.raises(ValueError, match="gives UploadPart two values"):
        f.build(pages(enforced=enforce(refused=REFUSED.replace("CopyObject", "UploadPart"))))


def test_the_page_on_s3_and_iam_gives_every_key_the_request_member_of_its_name():
    # The service the sentence names is the one of the reference's page, and the example's key is spelled as the
    # reference's table spells it.
    assert f.build(pages())["sameName"] == {
        "service": "Amazon S3", "namespace": "s3", "location": "header", "sentence": SAME,
        "behaviourSentence": BEHAVIOUR,
        "example": {"key": "s3:versionid", "action": "s3:GetObjectVersion", "parameter": "versionId",
                    "request": "GET Object", "sentence": EXAMPLE}}


def test_a_page_on_s3_and_iam_saying_something_else_is_refused():
    with pytest.raises(ValueError, match="does not say what in a request gives each key"):
        f.build(pages(same_name=named(same=SAME.replace("same name", "matching"))))
    with pytest.raises(ValueError, match="does not say what in a request gives each key"):
        f.build(pages(same_name=named(example=EXAMPLE.replace("query parameter", "parameter"))))
    # Another service's keys, or an example key or action the reference does not give.
    with pytest.raises(ValueError, match="not of Amazon S3"):
        f.build(pages(same_name=named(same=SAME.replace("Amazon S3", "Amazon S3 Glacier"))))
    with pytest.raises(ValueError, match="not a key"):
        f.build(pages(same_name=named(example=EXAMPLE.replace("s3:VersionId", "s3:Version"))))
    with pytest.raises(ValueError, match="not a key"):
        f.build(pages(same_name=named(example=EXAMPLE.replace("s3:GetObjectVersion", "s3x:GetObjectVersion"))))


def test_a_page_whose_layout_changed_is_refused():
    with pytest.raises(ValueError, match="lists no services"):
        f.build(pages(index=""))
    with pytest.raises(ValueError, match="does not say the key S3 uses"):
        f.build(pages(user_guide=guide(used=USED.replace("must match", "should match"))))
    with pytest.raises(ValueError, match="gives no key the format of an ARN"):
        f.build(pages(user_guide=guide().replace("you must use a key", "you use a key")))
    with pytest.raises(ValueError, match="which .* gives no row"):
        f.build(pages(s3=page("s3", row("s3:x-amz-server-side-encryption", "Filters access by encryption"))))
    with pytest.raises(ValueError, match="not kms"):
        f.build(pages(kms=page("awskms", types=TYPES)))
    # A format of a service the reference does not list, or whose page the script does not read.
    with pytest.raises(ValueError, match="of no service"):
        f.build(pages(user_guide=guide(FORMAT.replace(":kms:", ":kmx:"))))
    with pytest.raises(ValueError, match="add it to SERVICE_PAGES"):
        f.build(pages(index=INDEX.replace("list_kms.html", "list_awskms.html")))


def test_a_format_that_is_the_arn_of_no_one_type_of_one_variable_is_refused():
    with pytest.raises(ValueError, match="gives 0 resource types"):
        f.build(pages(kms=page("kms", types=TYPES.replace("key/", "keys/"))))
    with pytest.raises(ValueError, match="gives 2 resource types"):
        f.build(pages(kms=page("kms", types=TYPES + row("any", "arn:${Partition}:kms:${Region}:${Account}:"
                                                              "${Kind}/${Id}"))))
    with pytest.raises(ValueError, match="not one ending in one variable"):
        f.build(pages(kms=page("kms", types=row("key", "arn:${Partition}:kms:${Region}:${Account}:"
                                                       "${Kind}/${KeyId}"))))


def test_the_example_policies_page_gives_its_key_the_member_its_link_opens_on_that_operations_request():
    assert f.build(pages())["keys"][0] == {
        "key": FIELDS, "row": FIELDS_ROW, "member": "OptionalFields", "operations": ["PutBucketInventoryConfiguration"],
        "action": "s3:PutInventoryConfiguration",
        "sentences": ["Some object metadata fields in S3 Inventory report configurations are optional, meaning that "
                      "they're available by default but they can be restricted when you grant a user the "
                      "s3:PutInventoryConfiguration permission.",
                      "You can control whether users can include these optional metadata fields in their reports by "
                      "using the s3:InventoryAccessibleOptionalFields condition key.",
                      "For a list of the optional metadata fields available in S3 Inventory, see OptionalFields in the "
                      "Amazon Simple Storage Service API Reference."]}


def test_an_example_policies_page_saying_something_else_is_refused():
    with pytest.raises(ValueError, match="0 passages naming a key"):
        f.build(pages(examples=policies(control=CONTROL.replace("You can control", "You control"))))
    # A link to another part of the page than the operation's request body.
    with pytest.raises(ValueError, match="0 passages naming a key"):
        f.build(pages(examples=policies(listed=LISTED.replace("_RequestBody", "_ResponseElements"))))
    with pytest.raises(ValueError, match="0 passages naming a key"):
        f.build(pages(examples=policies(listed=LISTED.replace("#API_PutBucketInventoryConfiguration_",
                                                              "#API_GetBucketInventoryConfiguration_"))))
    with pytest.raises(ValueError, match="2 passages naming a key"):
        f.build(pages(examples=policies() + policies()))
    with pytest.raises(ValueError, match="gives no row"):
        f.build(pages(s3=page("s3", KEYS.replace(FIELDS, "s3:InventoryFields"))))


def test_the_file_is_stale_when_the_pages_say_something_else():
    vendored = f.build(pages())
    kms = page("kms", types=TYPES)
    assert not f.stale(vendored, page("s3", KEYS), guide(), INDEX, kms, named(), enforce(), policies())
    assert f.stale(vendored, page("s3", KEYS.replace("customer managed", "managed")), guide(), INDEX, kms, named(),
                   enforce(), policies())
    assert f.stale(vendored, page("s3", KEYS), guide(), INDEX, page("kms", types=TYPES.replace("KeyId", "Id")),
                   named(), enforce(), policies())
    assert f.stale(vendored, page("s3", KEYS), guide(), INDEX, kms, named(example=EXAMPLE.replace("GET", "HEAD")),
                   enforce(), policies())
    assert f.stale(vendored, page("s3", KEYS), guide(), INDEX, kms, named(),
                   enforce(refused=REFUSED.replace("CopyObject", "RenameObject")), policies())
    assert f.stale(vendored, page("s3", KEYS), guide(), INDEX, kms, named(), enforce(),
                   policies(listed=LISTED.replace(">OptionalFields<", ">Fields<")))
