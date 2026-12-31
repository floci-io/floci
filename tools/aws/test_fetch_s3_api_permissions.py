#!/usr/bin/env python3
"""Tests for fetch_s3_api_permissions.py, on the Service Reference and pages in the Amazon S3 API reference's markup."""
from __future__ import annotations

import pytest

import fetch_s3_api_permissions as f


def operation(name: str, *actions: str) -> dict:
    return {"Name": name, "AuthorizedActions": [{"Service": action.split(":")[0], "Name": action.split(":")[1]}
                                                for action in (f"s3:{name}", *actions)]}


REFERENCE = {
    "Actions": [{"Name": name} for name in (
        "CopyObject", "CreateBucket", "GetObjectAnnotation", "HeadObject", "PutBucketAcl",
        "PutBucketOwnershipControls", "PutObject", "PutObjectAnnotation", "GetObject", "GetObjectRetention",
        "GetObjectVersion", "DeleteObject", "BypassGovernanceRetention", "ListBucket")],
    "Operations": [
        operation("CopyObject", "s3:PutObject", "s3:GetObjectAnnotation", "s3:PutObjectAnnotation"),
        operation("CreateBucket", "s3:PutBucketAcl", "s3:PutBucketOwnershipControls"),
        operation("HeadObject", "s3:GetObject", "s3:GetObjectRetention"),
        # An operation authorized by its own action alone has no page read, nor one the API reference does not list.
        operation("ListBuckets"),
        operation("PutBucketThing", "s3:PutBucketAcl"),
    ]}
INDEX = ('<div id="main-col-body"><ul><li><a href="./API_CopyObject.html">CopyObject</a></li>'
         '<li><a href="./API_CreateBucket.html">CreateBucket</a></li>'
         '<li><a href="./API_HeadObject.html">HeadObject</a></li>'
         '<li><a href="./API_ListBuckets.html">ListBuckets</a></li></ul></div><div class="prev-next"></div>')


def element(operation: str, where: str, member: str, *paragraphs: str) -> str:
    return (f'<dt id="AmazonS3-{operation}-{where}-{member}"><span class="term"><b><a href="#x">{member}</a></b>'
            f'</span></dt>\n<dd>{"".join(f"<p>{paragraph}</p>" for paragraph in paragraphs)}</dd>')


ANNOTATION = element(
    "CopyObject", "request-header", "AnnotationDirective",
    "Specifies whether the annotations are copied from the source object or replaced. If this header isn't\n"
    'specified, <code class="code">COPY</code> is the default behavior. When set to\n'
    '<code class="code">COPY</code>, you must have <code class="code">s3:GetObjectAnnotation</code> permission on the '
    'source object and <code class="code">s3:PutObjectAnnotation</code> permission on the destination.')
RETAIN = element(
    "HeadObject", "response-header", "ObjectLockMode",
    "The Object Lock mode, if any, that's in effect for this object. This header is only returned if the\n"
    'requester has the <code class="code">s3:GetObjectRetention</code> permission.')
VERSION = element(
    "HeadObject", "request-uri-querystring", "VersionId",
    'If you include a <code class="code">versionId</code> in your request header, you must have the '
    '<code class="code">s3:GetObjectVersion</code> permission to access a specific version of an object. The '
    '<code class="code">s3:GetObject</code> permission is not required in this scenario.')
TAG_KEYS = element(
    "CopyObject", "request-header", "Tagging",
    "Tag-based conditions using aws:ResourceTag and s3:BucketTag condition keys apply after ABAC is enabled.")
BYPASS = element(
    "HeadObject", "request-header", "BypassGovernanceRetention",
    'To use this header, you must have the <code class="code">s3:BypassGovernanceRetention</code> permission.')


def header_list(operation: str, *items: str) -> str:
    return (f'<p><b>General purpose bucket permissions</b> - In addition to the <code class="code">s3:{operation}</code>'
            f' permission, the following permissions are required in a policy\nwhen your <code class="code">'
            f'{operation}</code> request includes specific headers: </p><div class="itemizedlist"><ul '
            f'class="itemizedlist">{"".join(f"<li class={chr(34)}listitem{chr(34)}><p>{item}</p></li>" for item in items)}'
            f'</ul></div>')


ACL_ITEM = ('<b>Access control lists (ACLs)</b> - In your <code class="code">CreateBucket</code> request, if you '
            'specify an access control list (ACL) and set\nit to <code class="code">public-read</code>, <code '
            'class="code">public-read-write</code>, <code class="code">authenticated-read</code>, or if you explicitly '
            'specify any other custom ACLs, both <code class="code">s3:CreateBucket</code> and <code class="code">'
            's3:PutBucketAcl</code> permissions are required. In your <code class="code">CreateBucket</code> request, '
            'if you set the ACL to <code class="code">private</code>, or if you don\'t specify any ACLs, only the <code '
            'class="code">s3:CreateBucket</code> permission is required.')
OWNERSHIP_ITEM = ('<b>S3 Object Ownership</b> - If your <code class="code">CreateBucket</code> request includes the '
                  '<code class="code">x-amz-object-ownership</code>\nheader, then the <code class="code">'
                  's3:PutBucketOwnershipControls</code> permission is required.')
ELSEWHERE_ITEM = ('<b>S3 Block Public Access</b> - You can call <code class="code">DeletePublicAccessBlock</code>. To use '
                  'this operation, you must have the <code class="code">s3:PutBucketPublicAccessBlock</code> '
                  'permission.')


def page(operation: str, *parts: str) -> str:
    return (f'<div id="main-col-body"><h1>{operation}</h1>{"".join(parts)}<h2 id="API_{operation}_Errors">Errors</h2>'
            f'</div><div class="prev-next"></div>')


PAGES = {
    "CopyObject": page("CopyObject", "<dl>", ANNOTATION, TAG_KEYS, "</dl>"),
    "CreateBucket": page("CreateBucket", header_list("CreateBucket", ACL_ITEM, OWNERSHIP_ITEM, ELSEWHERE_ITEM)),
    "HeadObject": page("HeadObject", "<dl>", VERSION, BYPASS, RETAIN, "</dl>"),
}


def test_the_operations_read_are_those_authorized_by_another_action_the_reference_documents():
    assert f.operations(REFERENCE, INDEX) == ["CopyObject", "CreateBucket", "HeadObject"]


def test_a_request_element_keeps_its_member_values_default_and_the_source_its_first_action_is_needed_on():
    built = f.build(REFERENCE, INDEX, PAGES)
    assert built["required"][0] == {
        "operation": "CopyObject",
        "sentence": "When set to COPY, you must have s3:GetObjectAnnotation permission on the source object and "
                    "s3:PutObjectAnnotation permission on the destination.",
        "defaultSentence": "If this header isn't specified, COPY is the default behavior.",
        "permissions": [
            {"action": "s3:GetObjectAnnotation", "member": "AnnotationDirective", "values": ["COPY"],
             "default": "COPY", "source": True},
            {"action": "s3:PutObjectAnnotation", "member": "AnnotationDirective", "values": ["COPY"],
             "default": "COPY"}]}


def test_a_header_list_keeps_the_words_or_header_and_the_values_of_each_item():
    required = [entry for entry in f.build(REFERENCE, INDEX, PAGES)["required"] if entry["operation"] == "CreateBucket"]
    assert [entry["permissions"] for entry in required] == [
        [{"action": "s3:PutBucketAcl", "when": "ACL",
          "values": ["public-read", "public-read-write", "authenticated-read"]}],
        [{"action": "s3:PutBucketOwnershipControls", "header": "x-amz-object-ownership"}]]


def test_a_response_element_returned_only_with_a_permission_is_read_with_its_action():
    assert f.build(REFERENCE, INDEX, PAGES)["returnedOnlyIf"] == [{
        "operation": "HeadObject", "element": "ObjectLockMode",
        "sentence": "This header is only returned if the requester has the s3:GetObjectRetention permission.",
        "action": "s3:GetObjectRetention"}]


def test_sentences_needing_nothing_beside_the_operations_own_action_and_condition_keys_give_nothing():
    # The version choice, the bypass header's own permission (kept apart), another operation's permission and the
    # s3:BucketTag condition key are read and left out.
    required = f.build(REFERENCE, INDEX, PAGES)["required"]
    assert {entry["operation"] for entry in required} == {"CopyObject", "CreateBucket"}
    assert len(required) == 3


def test_a_request_headers_own_permission_is_kept_with_its_element():
    assert f.build(REFERENCE, INDEX, PAGES)["headerPermissions"] == [{
        "operation": "HeadObject", "element": "BypassGovernanceRetention",
        "sentence": "To use this header, you must have the s3:BypassGovernanceRetention permission.",
        "action": "s3:BypassGovernanceRetention"}]


ATTRIBUTES = ("<p>Retrieves all of the metadata from an object.</p><p>If you pass a version ID in your request, you need both the <code>s3:GetObjectVersion</code> and "
              "<code>s3:GetObjectVersionAttributes</code> permissions. If you do not pass a version ID in your request, "
              "you need the <code>s3:GetObject</code> and <code>s3:GetObjectAttributes</code> permissions.</p>")


def test_what_each_choice_of_version_needs_is_kept_with_both_its_actions():
    actions = {"s3:GetObject", "s3:GetObjectAttributes", "s3:GetObjectVersion", "s3:GetObjectVersionAttributes"}
    assert f.version_permissions("GetObjectAttributes", page("GetObjectAttributes", ATTRIBUTES), actions) == [
        {"operation": "GetObjectAttributes", "versionId": True,
         "sentence": "If you pass a version ID in your request, you need both the s3:GetObjectVersion and "
                     "s3:GetObjectVersionAttributes permissions.",
         "actions": ["s3:GetObjectVersion", "s3:GetObjectVersionAttributes"]},
        {"operation": "GetObjectAttributes", "versionId": False,
         "sentence": "If you do not pass a version ID in your request, you need the s3:GetObject and "
                     "s3:GetObjectAttributes permissions.",
         "actions": ["s3:GetObject", "s3:GetObjectAttributes"]}]
    with pytest.raises(ValueError, match="which the Service Reference does not list"):
        f.version_permissions("GetObjectAttributes", page("GetObjectAttributes", ATTRIBUTES), actions - {
            "s3:GetObjectAttributes"})


MISSING = ("<p>Retrieves an object from Amazon S3.</p><p>If the object that you request doesn\u2019t exist, the error that Amazon S3 returns depends on whether you "
           "also have the <code>s3:ListBucket</code> permission.</p><ul><li><p>If you have the <code>s3:ListBucket"
           "</code> permission on the bucket, Amazon S3 returns an HTTP status code <code>404 Not Found</code> error."
           "</p></li><li><p>If you don\u2019t have the <code>s3:ListBucket</code> permission, Amazon S3 returns an HTTP "
           "status code <code>403 Access Denied</code> error.</p></li></ul>")


def test_what_tells_a_missing_object_apart_is_kept_with_the_resource_it_is_needed_on():
    assert f.missing_object_permissions("GetObject", page("GetObject", MISSING), {"s3:ListBucket"}) == [
        {"operation": "GetObject",
         "sentence": "If the object that you request doesn\u2019t exist, the error that Amazon S3 returns depends on "
                     "whether you also have the s3:ListBucket permission.",
         "resourceSentence": "If you have the s3:ListBucket permission on the bucket, Amazon S3 returns an HTTP status "
                             "code 404 Not Found error.",
         "action": "s3:ListBucket", "resource": "bucket"}]
    with pytest.raises(ValueError, match="without naming the resource"):
        f.missing_object_permissions("GetObject", page("GetObject", MISSING.replace(" on the bucket", "")),
                                     {"s3:ListBucket"})
    with pytest.raises(ValueError, match="which the Service Reference does not list"):
        f.missing_object_permissions("GetObject", page("GetObject", MISSING), {"s3:GetObject"})

METHODS = ('<p>Sets the ACL of an object.</p><dl><dt>Permissions</dt><dd><p>You can set access permissions using one of '
           'the following methods:</p><div class="itemizedlist"><ul class="itemizedlist"><li class="listitem">\n<p>Specify '
           'a canned ACL with the <code>x-amz-acl</code> request header. Amazon S3 supports a set of predefined ACLs.'
           '</p>\n</li><li class="listitem">\n<p>Specify access permissions explicitly with the <code>x-amz-grant-read'
           '</code>, <code>x-amz-grant-read-acp</code>, and <code>x-amz-grant-full-control</code> headers. You specify '
           'the grantee as a type=value pair:</p><div class="itemizedlist"><ul class="itemizedlist">'
           '<li class="listitem">\n<p>id – if the value specified is the canonical user ID of an AWS account</p>\n</li>'
           '</ul></div>\n</li></ul></div></dd></dl>')


def test_each_way_a_page_sets_access_permissions_is_kept_with_its_headers():
    assert f.setting_methods("PutObjectAcl", page("PutObjectAcl", METHODS)) == [
        {"operation": "PutObjectAcl", "sentence": "You can set access permissions using one of the following methods:",
         "methods": [
             {"sentence": "Specify a canned ACL with the x-amz-acl request header.", "headers": ["x-amz-acl"]},
             {"sentence": "Specify access permissions explicitly with the x-amz-grant-read, x-amz-grant-read-acp, and "
                          "x-amz-grant-full-control headers.",
              "headers": ["x-amz-grant-read", "x-amz-grant-read-acp", "x-amz-grant-full-control"]}]}]
    with pytest.raises(ValueError, match="names its headers in no wording it used"):
        f.setting_methods("PutObjectAcl", page("PutObjectAcl", METHODS.replace("Specify a canned ACL with the",
                                                                               "Send a canned ACL in the")))

def test_the_ways_to_set_access_permissions_are_read_from_the_page_of_each_action_authorizing_an_operation_too():
    index = INDEX.replace("</ul>", '<li><a href="./API_PutBucketAcl.html">PutBucketAcl</a></li></ul>')
    assert f.operations(REFERENCE, index) == ["CopyObject", "CreateBucket", "HeadObject"]
    assert f.setting_operations(REFERENCE, index) == ["CopyObject", "CreateBucket", "HeadObject", "PutBucketAcl"]
    by_using = METHODS.replace("set access permissions using", "set access permissions by using")
    built = f.build(REFERENCE, index, {**PAGES, "PutBucketAcl": page("PutBucketAcl", by_using)})
    assert [(each["operation"], each["sentence"]) for each in built["settingMethods"]] == [
        ("PutBucketAcl", "You can set access permissions by using one of the following methods:")]
    assert f.API_PAGE.format(operation="PutBucketAcl") in built["_source"]["pages"]


def test_a_sentence_naming_an_action_in_a_wording_the_reference_has_not_used_is_refused():
    for operation, reworded in (
            ("CopyObject", PAGES["CopyObject"].replace("permission on the destination", "permission on the target")),
            ("HeadObject", PAGES["HeadObject"].replace("only returned if the\nrequester has", "returned when you have")),
            ("CreateBucket", PAGES["CreateBucket"].replace("header, then the", "header, the"))):
        with pytest.raises(ValueError, match="in no wording it used"):
            f.build(REFERENCE, INDEX, {**PAGES, operation: reworded})


def test_a_page_whose_layout_changed_is_refused():
    with pytest.raises(ValueError, match="links to no operation"):
        f.operations(REFERENCE, '<div id="main-col-body"></div>')
    with pytest.raises(ValueError, match="lists no item"):
        f.build(REFERENCE, INDEX, {**PAGES, "CreateBucket": page("CreateBucket", header_list("CreateBucket"))})
    with pytest.raises(ValueError, match="lists the element"):
        f.build(REFERENCE, INDEX, {**PAGES, "HeadObject": PAGES["HeadObject"].replace("AmazonS3-HeadObject-response",
                                                                                     "AmazonS3-GetObject-response")})
    with pytest.raises(ValueError, match="lists no action"):
        f.reference_actions({"Operations": []})


def test_the_file_is_stale_when_the_reference_or_a_page_says_something_else():
    vendored = f.build(REFERENCE, INDEX, PAGES)
    assert not f.stale(vendored, REFERENCE, INDEX, PAGES)
    assert f.stale(vendored, REFERENCE, INDEX, {**PAGES, "HeadObject": PAGES["HeadObject"].replace(
        "s3:GetObjectRetention", "s3:GetObjectVersion")})


def test_the_source_names_its_fetcher():
    assert f.build(REFERENCE, INDEX, PAGES)["_source"]["fetcher"] == "tools/aws/fetch_s3_api_permissions.py"
