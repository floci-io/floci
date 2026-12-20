import json

import pytest

import fetch_s3_post_object_permissions as f

POST = """<p>The <code class="code">POST</code> operation adds an object to a specified bucket using HTML forms.
To add an object to a bucket, you must have
  <code class="code">WRITE</code> access on the bucket. Amazon S3 never stores partial objects.</p>"""

ACL = """<h3 id="acl-access-policy-permission-mapping">Mapping of ACL permissions and access policy permissions</h3>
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

PAGES = {f.POST_PAGE: POST, f.ACL_PAGE: ACL}


def test_reads_the_access_a_post_needs_and_every_acl_permission_it_maps_to():
    document = f.build(PAGES.__getitem__)
    assert document["postObject"] == {"permission": "WRITE", "on": "bucket"}
    assert document["aclPermissions"] == {
        "READ": {"bucket": ["s3:ListBucket", "s3:ListBucketVersions"],
                 "object": ["s3:GetObject", "s3:GetObjectVersion"]},
        "WRITE": {"bucket": ["s3:PutObject"], "object": []},
        "FULL_CONTROL": {"bucket": ["s3:ListBucket", "s3:ListBucketVersions", "s3:PutObject"],
                         "object": ["s3:GetObject", "s3:GetObjectVersion"]}}
    assert not f.stale(document, dict(PAGES))
    assert f.stale(document, {**PAGES, f.ACL_PAGE: ACL.replace("s3:PutObject", "s3:PutObjectAcl")})


def test_refuses_a_reworded_post_page():
    with pytest.raises(ValueError, match="wording changed"):
        f.read_access(POST.replace("you must have", "you need"))


def test_refuses_an_acl_page_without_the_mapping_table():
    with pytest.raises(ValueError, match="layout changed"):
        f.read_acl_permissions(ACL.replace("Mapping of ACL permissions", "ACL permissions"))


def test_refuses_a_cell_in_a_wording_it_does_not_read():
    with pytest.raises(ValueError, match="does not read"):
        f.read_acl_permissions(ACL.replace("Not applicable", "Only the owner"))


def test_refuses_an_access_the_acl_page_maps_to_nothing():
    with pytest.raises(ValueError, match="maps to no access policy permission"):
        f.build({**PAGES, f.POST_PAGE: POST.replace(">WRITE<", ">WRITE_ACP<")}.__getitem__)


def test_the_vendored_file_maps_the_access_a_post_needs_to_the_action_it_is_checked_as():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    assert vendored["postObject"] == {"permission": "WRITE", "on": "bucket"}
    assert vendored["aclPermissions"]["WRITE"]["bucket"] == ["s3:PutObject"]
