import json

import pytest

import fetch_s3_post_object_permissions as f

POST = """<p>The <code class="code">POST</code> operation adds an object to a specified bucket using HTML forms.
Parameters that are passed to <code class="code">PUT</code> through HTTP headers are instead passed as form fields to
  <code class="code">POST</code> in the multipart/form-data encoded message body. To add an object to a bucket, you must have
  <code class="code">WRITE</code> access on the bucket. Amazon S3 never stores partial objects.</p>
<h3 id="RESTObjectPOST-requests-form-fields">Form Fields</h3>
<p>This operation can use the following form fields.</p>
<table><tr><td tabindex="-1"><code class="code">Cache-Control</code></td>
<td tabindex="-1"><p>The REST-specific headers. For more information, see
  <a href="https://docs.aws.amazon.com/AmazonS3/latest/API/API_PutObject.html">PutObject</a>.</p></td></tr></table>
<table><tr><td tabindex="-1"><code class="code">tagging</code></td>
<td tabindex="-1"><p>The specified set of tags to add to the object. To add tags, use the following encoding scheme.</p>
<pre>&lt;Tagging&gt;&lt;TagSet&gt;&lt;Tag&gt;&lt;Key&gt;TagName&lt;/Key&gt;&lt;/Tag&gt;&lt;/TagSet&gt;&lt;/Tagging&gt;</pre></td></tr></table>
<h4 id="post-object-sse-specific-request-headers">Server-Side Encryption Specific Request Form Fields</h4>
<table><tr><td tabindex="-1"><code class="code">x-amz-server-side-encryption</code></td></tr></table>
<h2 id="RESTObjectPOST-responses">Responses</h2>
<p>Related Resources: <a href="https://docs.aws.amazon.com/AmazonS3/latest/API/API_CopyObject.html">CopyObject</a></p>"""

ALLOWS = """<table id="d0e1"><thead><tr><th>Permission</th><th>When granted on a bucket</th>
<th>When granted on an object</th></tr></thead>
<tr><td tabindex="-1"><code class="code">READ</code></td>
<td tabindex="-1">Allows grantee to list the objects in the bucket</td>
<td tabindex="-1">Allows grantee to read the object data and its metadata</td></tr>
<tr><td tabindex="-1"><code class="code">WRITE</code></td>
<td tabindex="-1">Allows grantee to create new objects in the bucket. For the bucket and object owners
  of existing objects, also allows deletions and overwrites of those
  objects</td>
<td tabindex="-1">Not applicable</td></tr>
</table>"""

ACL = ALLOWS + """<h3 id="acl-access-policy-permission-mapping">Mapping of ACL permissions and access policy permissions</h3>
<table><thead><tr><th>ACL permission</th><th>On a bucket</th><th>On an object</th></tr></thead>
<tr>
<td tabindex="-1"><code class="code">READ</code></td>
<td tabindex="-1"><code class="code">s3:ListBucket</code>, and
  <code class="code">s3:ListBucketVersions</code></td>
<td tabindex="-1"><code class="code">s3:GetObject</code> and <code class="code">s3:GetObjectVersion</code></td>
</tr>
<tr>
<td tabindex="-1"><code class="code">WRITE</code></td>
<td tabindex="-1"><p>
  <code class="code">s3:PutObject</code></p>
  <p>Bucket owner can create, overwrite, and delete any object in the bucket.</p>
  <p>In addition, when the grantee is the bucket owner, granting <code class="code">WRITE</code> permission in a bucket
  ACL allows the <code class="code">s3:DeleteObjectVersion</code> action to be performed.</p></td>
<td tabindex="-1">Not applicable</td>
</tr>
<tr>
<td tabindex="-1"><code class="code">FULL_CONTROL</code></td>
<td tabindex="-1">Equivalent to granting <code class="code">READ</code>, and <code class="code">WRITE</code> ACL
  permissions. Accordingly, this ACL permission maps to a combination.</td>
<td tabindex="-1">Equivalent to granting <code class="code">READ</code> ACL permissions. Accordingly, this ACL
  permission maps to a combination.</td>
</tr>
</table>"""

TAGGING = """<ul><li><p>PUT Object and Initiate Multipart Upload &#8211; You can specify tags when you create objects.
You specify tags using the <code class="code">x-amz-tagging</code> request header.</p></li>
<li><p>POST Object &#8211; You can specify tags in your POST request. If the tags you specify exceed the header size
limit, you can use this POST method in which you include the tags in the body.</p></li></ul>"""

DELETE = """<ul class="itemizedlist"><li class="listitem"><p><b><code class="code">s3:DeleteObject</code></b> - To
  delete an object from a bucket, you must always have the
  <code class="code">s3:DeleteObject</code> permission.</p></li><li class="listitem"><p><b>
  <code class="code">s3:DeleteObjectVersion</code></b> - To delete a specific version of an object from a
  versioning-enabled bucket, you must have the <code class="code">s3:DeleteObjectVersion</code>
  permission.</p></li></ul>"""

GROUPS = """<p>Amazon S3 has a set of predefined groups. Amazon S3 provides the following
  predefined groups:</p>
<div class="itemizedlist">
<ul class="itemizedlist"><li class="listitem">
<p><b><span class="topcom">Authenticated Users
  group</span></b> &#8211; Represented by
  <code class="code">http://acs.amazonaws.com/groups/global/AuthenticatedUsers</code>.</p>
<p>This group represents all AWS accounts. <b>Access permission to this
  group allows any AWS account to access the resource.</b> However, all
  requests must be signed (authenticated).</p>
<div class="awsdocs-note awsdocs-warning"><div class="awsdocs-note-title"></div><div class="awsdocs-note-text"><p>When
  you grant access to the group, any AWS authenticated user in the world can access your resource.</p></div></div>
</li><li class="listitem">
<p><span class="topcom"><b>All Users group</b></span> &#8211;
  Represented by
  <code class="code">http://acs.amazonaws.com/groups/global/AllUsers</code>.</p>
<p><b>Access permission to this group allows anyone in the world access
  to the resource.</b> The requests can be signed
  (authenticated) or unsigned (anonymous).</p>
</li></ul></div>
"""

DEFAULT = """<p>When you create a bucket or an object, Amazon S3 creates a default ACL that grants the resource
  owner full control over the resource. This is shown in the following sample bucket ACL:</p>
<div class="example"><pre class="programlisting"><code class="xml ">&lt;?xml version="1.0" encoding="UTF-8"?&gt;
&lt;AccessControlPolicy xmlns="http://s3.amazonaws.com/doc/2006-03-01/"&gt;
  &lt;Owner&gt;
    &lt;ID&gt;*** Owner-Canonical-User-ID ***&lt;/ID&gt;
  &lt;/Owner&gt;
  &lt;AccessControlList&gt;
    &lt;Grant&gt;
      &lt;Grantee xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance" xsi:type="Canonical User"&gt;
        &lt;ID&gt;*** Owner-Canonical-User-ID ***&lt;/ID&gt;
      &lt;/Grantee&gt;
      &lt;Permission&gt;FULL_CONTROL&lt;/Permission&gt;
    &lt;/Grant&gt;
  &lt;/AccessControlList&gt;
&lt;/AccessControlPolicy&gt; </code></pre></div>
"""

CANNED = """<table id="d0e5"><thead>
<tr><th>Canned ACL</th><th>Applies to</th><th>Permissions added to ACL</th></tr></thead>
<tr>
<td tabindex="-1"><code class="code">public-read</code></td>
<td tabindex="-1">Bucket and object</td>
<td tabindex="-1">Owner gets <code class="code">FULL_CONTROL</code>. The <code class="code">AllUsers</code> group (see
  <a href="#specifying-grantee">Who is a grantee?</a>) gets <code class="code">READ</code> access. </td>
</tr>
<tr>
<td tabindex="-1"><code class="code">bucket-owner-read</code></td>
<td tabindex="-1">Object</td>
<td tabindex="-1">Object owner gets <code class="code">FULL_CONTROL</code>. Bucket owner
  gets <code class="code">READ</code> access. If you specify this canned ACL
  when creating a bucket, Amazon S3 ignores it.</td>
</tr>
</table>
<p>You specify a canned ACL in your request by using the <code class="code">x-amz-acl</code> request
  header. When Amazon S3 receives a request with a canned ACL in the request, it adds the
  predefined grants to the ACL of the resource. </p>
"""

ACL = GROUPS + DEFAULT + ACL + CANNED

OWNERSHIP = """<p>Object Ownership has three settings that you can use to control ownership of objects
\t\tuploaded to your bucket and to disable or enable ACLs:</p><div class="itemizedlist">
\t\t<h6 class="awsdocs-block-title">ACLs disabled</h6>
\t<ul class="itemizedlist"><li class="listitem">
\t\t\t<p><b>Bucket owner enforced (default)</b> \u2013 ACLs
\t\t\t\tare disabled, and the bucket owner automatically owns and has full control over
\t\t\t\tevery object in the bucket. ACLs no longer affect permissions to data in the S3
\t\t\t\tbucket.</p>
\t\t</li></ul></div><div class="itemizedlist">
\t\t<h6 class="awsdocs-block-title">ACLs enabled</h6>
\t<ul class="itemizedlist"><li class="listitem">
\t\t\t<p><b>Bucket owner preferred</b> \u2013 The bucket owner
\t\t\t\towns and has full control over new objects that other accounts write to the bucket
\t\t\t\twith the <code class="code">bucket-owner-full-control</code> canned ACL. </p>
\t\t</li><li class="listitem">
\t\t\t<p><b>Object writer</b> \u2013 The
\t\t\t\tAWS account that uploads an object owns the object.</p>
\t\t</li></ul></div>
<h6 class="awsdocs-block-title">Related</h6><ul><li><p>Not a setting.</p></li></ul>
<p>Before you disable ACLs, we recommend that you review your bucket policy.
\t\tAfter you disable ACLs, your bucket accepts only <code class="code">PUT</code> requests that do not
\t\tspecify an ACL or <code class="code">PUT</code> requests with bucket owner full control ACLs, for
\t\texample, the <code class="code">bucket-owner-full-control</code> canned ACL or equivalent forms of this
\t\tACL expressed in XML. Existing applications that support bucket owner full control ACLs see
\t\tno impact.</p>"""

PAGES = {f.POST_PAGE: POST, f.ACL_PAGE: ACL, f.TAGGING_PAGE: TAGGING, f.DELETE_PAGE: DELETE,
         f.OWNERSHIP_PAGE: OWNERSHIP}


def test_reads_the_access_a_post_needs_and_every_acl_permission_it_maps_to():
    document = f.build(PAGES.__getitem__)
    assert document["postObject"] == {"permission": "WRITE", "on": "bucket", "fields": "PutObject",
                                      "formFields": ["Cache-Control", "tagging", "x-amz-server-side-encryption"],
                                      "tagging": {"field": "tagging", "document": "Tagging",
                                                  "header": "x-amz-tagging"}}
    assert document["aclPermissions"] == {
        "READ": {"bucket": ["s3:ListBucket", "s3:ListBucketVersions"],
                 "object": ["s3:GetObject", "s3:GetObjectVersion"]},
        "WRITE": {"bucket": ["s3:PutObject"], "object": []},
        "FULL_CONTROL": {"bucket": ["s3:ListBucket", "s3:ListBucketVersions", "s3:PutObject"],
                         "object": ["s3:GetObject", "s3:GetObjectVersion"]}}
    assert document["newObjectsOnly"] == {
        "permission": "WRITE", "on": "bucket",
        "sentence": "Allows grantee to create new objects in the bucket. For the bucket and object owners of existing "
                    "objects, also allows deletions and overwrites of those objects",
        "deletions": {"sentence": "To delete an object from a bucket, you must always have the s3:DeleteObject "
                                  "permission.",
                      "actions": ["s3:DeleteObject"]}}
    assert not f.stale(document, dict(PAGES))
    named = 'have the\n  <code class="code">s3:DeleteObject'
    renamed = DELETE.replace(named, named.replace("DeleteObject", "Delete"))
    assert f.stale(document, {**PAGES, f.DELETE_PAGE: renamed})
    assert f.stale(document, {**PAGES, f.ACL_PAGE: ACL.replace("s3:PutObject", "s3:PutObjectAcl")})


def test_refuses_a_reworded_post_page():
    with pytest.raises(ValueError, match="wording changed"):
        f.read_access(POST.replace("you must have", "you need"))


def test_reads_the_operation_whose_headers_the_form_fields_are_from_their_section_alone():
    assert f.read_fields(POST) == "PutObject"
    with pytest.raises(ValueError, match="not one operation"):
        f.read_fields(POST.replace("API_PutObject", "API_GetObject").replace("Server-Side", '<a href="'
                      'https://docs.aws.amazon.com/AmazonS3/latest/API/API_PutObject.html">PutObject</a> Server-Side'))
    with pytest.raises(ValueError, match="not one operation"):
        f.read_fields(POST.replace("API_PutObject.html", "RESTObjectPUT.html"))
    with pytest.raises(ValueError, match="wording changed"):
        f.read_fields(POST.replace("instead passed as form fields", "sent as form fields"))
    with pytest.raises(ValueError, match="layout changed"):
        f.read_fields(POST.replace(">Form Fields<", ">Fields<"))


def test_reads_every_form_field_the_section_names_its_subsections_included():
    assert f.read_form_fields(POST) == ["Cache-Control", "tagging", "x-amz-server-side-encryption"]
    several = POST.replace('<code class="code">Cache-Control</code>',
                           '<code class="code">Cache-Control</code>, <code class="code">Expires</code>')
    assert f.read_form_fields(several) == ["Cache-Control", "Expires", "tagging", "x-amz-server-side-encryption"]
    described = POST.replace("<p>The REST-specific headers.", '<p>The <code class="code">If-None-Match</code> header.')
    assert "If-None-Match" not in f.read_form_fields(described)
    with pytest.raises(ValueError, match="wording changed"):
        f.read_form_fields(POST.replace("can use the following form fields", "takes these fields"))
    with pytest.raises(ValueError, match="layout changed"):
        f.read_form_fields(POST.replace("<td", "<th").replace("</td>", "</th>"))


def test_reads_the_form_field_an_objects_tags_are_given_in():
    assert f.read_tagging(POST) == {"field": "tagging", "document": "Tagging"}
    with pytest.raises(ValueError, match="wording changed"):
        f.read_tagging(POST.replace("The specified set of tags", "The tags"))


def test_reads_the_header_a_put_sends_the_tags_in_where_the_page_says_a_post_sends_them_in_the_body():
    assert f.read_tagging_header(TAGGING) == "x-amz-tagging"
    with pytest.raises(ValueError, match="wording changed"):
        f.read_tagging_header(TAGGING.replace("You can specify tags in your POST request.", "POST takes no tags."))
    with pytest.raises(ValueError, match="wording changed"):
        f.read_tagging_header(TAGGING.replace("You specify tags using", "You send tags in"))


def test_reads_the_default_acl_each_canned_acl_and_each_predefined_group_as_the_page_gives_them():
    document = f.build(PAGES.__getitem__)
    assert document["defaultAcl"] == {
        "sentence": "When you create a bucket or an object, Amazon S3 creates a default ACL that grants the resource "
                    "owner full control over the resource.",
        "owner": ["FULL_CONTROL"]}
    assert document["cannedAcls"] == {
        "sentence": "When Amazon S3 receives a request with a canned ACL in the request, it adds the predefined grants "
                    "to the ACL of the resource.",
        "rows": [{"acl": "public-read", "appliesTo": "Bucket and object",
                  "permissions": ["Owner gets FULL_CONTROL.",
                                  "The AllUsers group (see Who is a grantee?) gets READ access."]},
                 {"acl": "bucket-owner-read", "appliesTo": "Object",
                  "permissions": ["Object owner gets FULL_CONTROL.", "Bucket owner gets READ access.",
                                  "If you specify this canned ACL when creating a bucket, Amazon S3 ignores it."]}]}
    assert document["predefinedGroups"] == {
        "sentence": "Amazon S3 provides the following predefined groups:",
        "groups": [{"group": "Authenticated Users group",
                    "uri": "http://acs.amazonaws.com/groups/global/AuthenticatedUsers",
                    "sentences": ["This group represents all AWS accounts.",
                                  "Access permission to this group allows any AWS account to access the resource.",
                                  "However, all requests must be signed (authenticated)."]},
                   {"group": "All Users group", "uri": "http://acs.amazonaws.com/groups/global/AllUsers",
                    "sentences": ["Access permission to this group allows anyone in the world access to the "
                                  "resource.",
                                  "The requests can be signed (authenticated) or unsigned (anonymous)."]}]}
    assert f.stale(document, {**PAGES, f.ACL_PAGE: ACL.replace("gets <code class=\"code\">READ</code> access. </td>",
                                                               "gets <code class=\"code\">WRITE</code> access. </td>")})


def test_refuses_an_acl_page_whose_default_acl_canned_acls_or_groups_moved():
    with pytest.raises(ValueError, match="creates with a bucket or an object 0 times"):
        f.read_default_acl(ACL.replace("creates a default ACL", "makes a default ACL"))
    with pytest.raises(ValueError, match="no sample ACL granting its owner"):
        f.read_default_acl(ACL.replace("&lt;ID&gt;*** Owner-Canonical-User-ID ***&lt;/ID&gt;\n      &lt;/Grantee",
                                       "&lt;ID&gt;*** Other ***&lt;/ID&gt;\n      &lt;/Grantee"))
    with pytest.raises(ValueError, match="0 canned ACL tables"):
        f.read_canned_acls(ACL.replace("<th>Applies to</th>", "<th>For</th>"))
    with pytest.raises(ValueError, match="says 0 times that S3 adds their grants"):
        f.read_canned_acls(ACL.replace("it adds the\n  predefined grants", "it sets the\n  predefined grants"))
    with pytest.raises(ValueError, match="not by the URI it is represented by"):
        f.read_predefined_groups(ACL.replace("&#8211;\n  Represented by", "is"))
    with pytest.raises(ValueError, match="lists no predefined groups"):
        f.read_predefined_groups(ACL.replace("provides the following\n  predefined groups:", "has groups."))


def test_refuses_a_default_acl_granting_its_owner_a_permission_the_mapping_does_not_map():
    with pytest.raises(ValueError, match="does not map"):
        f.build({**PAGES, f.ACL_PAGE: ACL.replace("&lt;Permission&gt;FULL_CONTROL", "&lt;Permission&gt;OWN")}.__getitem__)


def test_refuses_a_default_acl_granting_its_owner_less_than_full_control():
    with pytest.raises(ValueError, match="not every access policy permission its mapping table maps"):
        weaker = ACL.replace("&lt;Permission&gt;FULL_CONTROL", "&lt;Permission&gt;READ")
        f.build({**PAGES, f.ACL_PAGE: weaker}.__getitem__)


def test_refuses_an_acl_page_without_the_mapping_table():
    with pytest.raises(ValueError, match="layout changed"):
        f.read_acl_permissions(ACL.replace("Mapping of ACL permissions", "ACL permissions"))


def test_refuses_a_cell_in_a_wording_it_does_not_read():
    with pytest.raises(ValueError, match="does not read"):
        f.read_acl_permissions(ACL.replace("Not applicable", "Only the owner"))


def test_refuses_an_acl_page_whose_create_only_grant_is_reworded_or_gone():
    with pytest.raises(ValueError, match="0 times which grant creates new objects only"):
        f.read_new_objects_only(ACL.replace("create new objects", "add objects"))
    with pytest.raises(ValueError, match="0 tables of what each ACL permission allows"):
        f.read_new_objects_only(ACL.replace("When granted on a bucket", "On a bucket"))


def test_refuses_a_delete_page_naming_the_permission_a_deletion_needs_other_than_once():
    with pytest.raises(ValueError, match="0 times, not once"):
        f.read_deletions(DELETE.replace("you must always have", "you need"))
    with pytest.raises(ValueError, match="2 times, not once"):
        f.read_deletions(DELETE + DELETE)


def test_refuses_a_create_only_grant_the_mapping_does_not_map():
    with pytest.raises(ValueError, match="does not map to access policy permissions"):
        f.build({**PAGES, f.ACL_PAGE: ACL.replace("""<td tabindex="-1"><code class="code">WRITE</code></td>
<td tabindex="-1">Allows""", """<td tabindex="-1"><code class="code">APPEND</code></td>
<td tabindex="-1">Allows""")}.__getitem__)


def test_refuses_an_access_the_acl_page_maps_to_nothing():
    with pytest.raises(ValueError, match="maps to no access policy permission"):
        f.build({**PAGES, f.POST_PAGE: POST.replace(">WRITE<", ">WRITE_ACP<")}.__getitem__)


def test_reads_each_object_ownership_setting_and_what_a_bucket_without_acls_accepts():
    document = f.build(PAGES.__getitem__)
    assert document["objectOwnership"] == {
        "settings": [
            {"setting": "Bucket owner enforced (default)", "acls": "ACLs disabled",
             "sentences": ["ACLs are disabled, and the bucket owner automatically owns and has full control over every "
                           "object in the bucket.", "ACLs no longer affect permissions to data in the S3 bucket."]},
            {"setting": "Bucket owner preferred", "acls": "ACLs enabled",
             "sentences": ["The bucket owner owns and has full control over new objects that other accounts write to "
                           "the bucket with the bucket-owner-full-control canned ACL."]},
            {"setting": "Object writer", "acls": "ACLs enabled",
             "sentences": ["The AWS account that uploads an object owns the object."]}],
        "aclsDisabled": "After you disable ACLs, your bucket accepts only PUT requests that do not specify an ACL or "
                        "PUT requests with bucket owner full control ACLs, for example, the bucket-owner-full-control "
                        "canned ACL or equivalent forms of this ACL expressed in XML."}
    assert not f.stale(document, dict(PAGES))
    assert f.stale(document, {**PAGES, f.OWNERSHIP_PAGE: OWNERSHIP.replace(
        "the <code class=\"code\">bucket-owner-full-control</code> canned ACL or", "the private canned ACL or")})


@pytest.mark.parametrize("changes", [
    [("accepts only <code class=\"code\">PUT</code>", "accepts <code class=\"code\">PUT</code>")],
    [("<p><b>Object writer</b> \u2013 The", "<p>Object writer: The")],
    [(">ACLs disabled<", ">Disabled ACLs<"), (">ACLs enabled<", ">Enabled ACLs<")],
])
def test_refuses_an_ownership_page_whose_settings_or_acls_disabled_sentence_moved(changes):
    rewritten = OWNERSHIP
    for old, new in changes:
        rewritten = rewritten.replace(old, new)
    with pytest.raises(ValueError, match="layout changed"):
        f.build({**PAGES, f.OWNERSHIP_PAGE: rewritten}.__getitem__)


def test_the_vendored_file_maps_the_access_a_post_needs_to_the_action_it_is_checked_as():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    fields = vendored["postObject"].pop("formFields")
    assert vendored["postObject"] == {"permission": "WRITE", "on": "bucket", "fields": "PutObject",
                                      "tagging": {"field": "tagging", "document": "Tagging",
                                                  "header": "x-amz-tagging"}}
    assert {"x-amz-server-side-encryption", "x-amz-server-side-encryption-aws-kms-key-id",
            "x-amz-website-redirect-location", "tagging"} <= set(fields)
    assert not {"If-None-Match", "If-Match", "x-amz-acl"} & set(fields)
    assert vendored["aclPermissions"]["WRITE"]["bucket"] == ["s3:PutObject"]
    assert {key: vendored["newObjectsOnly"][key] for key in ("permission", "on")} == {"permission": "WRITE",
                                                                                     "on": "bucket"}
    assert vendored["newObjectsOnly"]["deletions"]["actions"] == ["s3:DeleteObject"]
    assert vendored["defaultAcl"]["owner"] == ["FULL_CONTROL"]
    assert {row["acl"] for row in vendored["cannedAcls"]["rows"]} >= {"private", "public-read", "log-delivery-write"}
    assert {group["uri"].rsplit("/", 1)[-1] for group in vendored["predefinedGroups"]["groups"]} == {
        "AuthenticatedUsers", "AllUsers", "LogDelivery"}
    assert [setting["acls"] for setting in vendored["objectOwnership"]["settings"]] == [
        "ACLs disabled", "ACLs enabled", "ACLs enabled"]
    assert "bucket-owner-full-control canned ACL" in vendored["objectOwnership"]["aclsDisabled"]
