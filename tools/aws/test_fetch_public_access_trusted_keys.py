#!/usr/bin/env python3
"""Tests for fetch_public_access_trusted_keys.py, on pages in the AWS guides' markup."""
from __future__ import annotations

import json

import pytest

import fetch_public_access_trusted_keys as f


def items(*bodies: str) -> str:
    """An itemized list as the guides lay one out."""
    return ('<div class="itemizedlist"><ul class="itemizedlist">'
            + "".join(f'<li class="listitem">{body}</li>' for body in bodies) + "</ul></div>")


def key(name: str) -> str:
    return f'<p><code class="code">{name}</code></p>'


NOTE = ('<div class="awsdocs-note"><div class="awsdocs-note-title"><div class="awsdocs-block-title">Note</div></div>'
        '<div class="awsdocs-note-text"><p>When used in a bucket policy, this value can contain a wildcard for the access '
        'point name\n without rendering the policy public, as long as the account ID is fixed. For\n example, allowing '
        'access to <code class="code">arn:aws:s3:us-west-2:123456789012:accesspoint/*</code> would permit access.</p>'
        '</div></div>')
S3 = ('<html><body><h3 id="public-bucket-policies">Bucket policies</h3><p>When evaluating a bucket policy, Amazon S3 '
      'begins by assuming that the policy is public. To be\n considered non-public, a bucket policy must grant access '
      'only to fixed values\n (values that don\'t contain a wildcard or <a href="x">an AWS Identity and Access '
      'Management\n Policy Variable</a>) for one or more of the following:</p>'
      + items('<p>An AWS principal, user, role, or service principal (e.g.\n<code class="code">aws:PrincipalOrgID'
              '</code>)</p>',
              '<p>A set of CIDR blocks, using <code class="code">aws:SourceIp</code>.</p><div class="awsdocs-note">'
              '<div class="awsdocs-note-text"><p>Values broader than <code class="code">/8</code> are public.</p>'
              '</div></div>',
              '<p><code class="code">aws:userid</code>, outside the pattern\n"<code class="code">AROLEID:*</code>"</p>',
              key("aws:SourceOwner"), key("s3:DataAccessPointArn") + NOTE)
      + "<p>For more information about bucket policies, see Bucket policies.</p>"
      + '<h3 id="access-control-block-public-access-policy-status-access-points">Access points</h3><p>Amazon S3 '
        'evaluates block public access settings slightly differently for access points\n compared to buckets. The '
        'rules that Amazon S3 applies to determine when an access point policy is\n public are generally the same for '
        'access points as for buckets, except in the following\n situations:</p>'
      + items('<p>An access point that has a VPC network origin is always considered non-public,\n regardless of the '
              'contents of its access point policy.</p>',
              '<p>An access point policy that grants access to a set of access points using\n <code class="code">'
              's3:DataAccessPointArn</code> is considered public. Note that this\n behavior is different than for '
              'bucket policies. For example, a bucket policy that grants access to values of <code class="code">'
              's3:DataAccessPointArn</code> that match <code class="code">arn:aws:s3:us-west-2:123456789012:accesspoint'
              '/*</code> is not considered public.</p>')
      + "</body></html>")


def row(setting: str, *paragraphs: str) -> str:
    """A row of a settings table as the S3 user guide lays one out."""
    return (f'<tr><td tabindex="-1"><code class="code">{setting}</code></td><td tabindex="-1">'
            + "".join(f"<p>{paragraph}</p>" for paragraph in paragraphs) + "</td></tr>")


SETTINGS = ('<h2 id="access-control-block-public-access-options">Block public access settings</h2><div class="table">'
            '<table><tr><th>Name</th><th>Description</th></tr>'
            + row("BlockPublicAcls", 'Setting this option to <code class="code">TRUE</code> causes the following '
                  'behavior:', '<code class="code">PutBucketAcl</code> and <code class="code">PutObjectAcl</code> '
                  'calls fail if the specified access control list (ACL) is public.', '<code class="code">PutObject'
                  '</code> calls fail if the request includes a public ACL.', 'If this setting is applied to an '
                  'account, then <code class="code">PUT Bucket</code> calls fail if the request includes a public '
                  'ACL.', 'If an access point has this setting enabled, requests made through the access point behave '
                  'as though the underlying bucket has this setting enabled, regardless of whether the bucket '
                  'actually has this setting enabled.')
            + row("IgnorePublicAcls", 'This setting enables you to safely block public access granted by ACLs while '
                  'still allowing <code class="code">PutObject</code> calls that include a public ACL (as opposed to '
                  '<code class="code">BlockPublicAcls</code>, which rejects <code class="code">PutObject</code> calls '
                  'that include a public ACL).')
            + row("BlockPublicPolicy", 'Setting this option to <code class="code">TRUE</code> for a bucket also causes '
                  'Amazon S3 to reject calls to <code class="code">PutAccessPointPolicy</code> for all of the '
                  "bucket's same-account access points if the specified policy allows public access.",
                  'Setting this option to <code class="code">TRUE</code> for an access point causes Amazon S3 to '
                  'reject calls to <code class="code">PutAccessPointPolicy</code> and <code class="code">'
                  'PutBucketPolicy</code> that are made through the access point if the specified policy (for '
                  'either the access point or the underlying bucket) allows public access.')
            + '</table></div><p>Calls to <code class="code">GetBucketAcl</code> and <code class="code">GetObjectAcl'
            '</code> always return the effective permissions in place for the specified bucket or object. For '
            'example, suppose that a bucket has an ACL that grants public access, but the bucket also has the <code '
            'class="code">IgnorePublicAcls</code> setting enabled.</p><h2 id="next">Next</h2>')
PUBLIC_ACLS = ('<h2 id="access-control-block-public-access-policy-status">The meaning of "public"</h2><h3 '
               'id="public-acls">ACLs</h3><p>Amazon S3 considers a bucket or object ACL public if it grants any\n '
               'permissions to members of the predefined <code class="code">AllUsers</code> or\n <code class="code">'
               'AuthenticatedUsers</code> groups. For more information about predefined groups, see <a href="./acl-'
               'overview.html#specifying-grantee-predefined-groups">Amazon S3 predefined groups</a>.</p>')
S3 = S3.replace("</body></html>", SETTINGS + PUBLIC_ACLS + "</body></html>")
ACL_OVERVIEW = "https://docs.aws.amazon.com/AmazonS3/latest/userguide/acl-overview.html"


def group(title: str, uri: str) -> str:
    """An item of the list of predefined groups as the S3 user guide lays one out."""
    return (f'<p><b><span class="topcom">{title}</span></b> &ndash; Represented by <code class="code">{uri}</code>.</p>'
            '<p>Access permission to this group allows access to the resource.</p>')


GROUPS = ('<html><body><h3 id="specifying-grantee-predefined-groups">Amazon S3 predefined groups</h3><p>Amazon S3 '
          'provides the following predefined groups:</p>'
          + items(group("Authenticated Users group", "http://acs.amazonaws.com/groups/global/AuthenticatedUsers"),
                  group("All Users group", "http://acs.amazonaws.com/groups/global/AllUsers"),
                  group("Log Delivery group", "http://acs.amazonaws.com/groups/s3/LogDelivery"))
          + "</body></html>")
LAMBDA = ('<html><body><h4 id="web-functions-permissions-resource-policy-public-trusted-keys">Use a trusted condition '
          'key</h4><p>Constrain one of the following condition keys to a fixed value. These keys\n identify the '
          'authenticated caller and cannot be set by the requester.</p>'
          + items(key("aws:PrincipalArn"), key("aws:PrincipalIsAWSService"), key("lambda:SourceFunctionArn"))
          + "<p>Naming a trusted key is not sufficient on its own.</p>" + items("<p>String values must not.</p>")
          + "</body></html>")
DSQL = ('<html><body><p>Along with evaluation of the principal specified in the resource-based policy, the following '
        'trusted condition keys are used to complete the evaluation of a resource-based policy for non-public '
        'access:</p>' + items(key("aws:PrincipalAccount"), key("aws:UserId")) + "</body></html>")
IAM = ('<html><body><p>In a policy that allows <code class="code">"Principal": "*"</code>, also include\n'
       '<code class="code">aws:PrincipalOrgID</code>, <code class="code">aws:PrincipalAccount</code>, or\n'
       '<code class="code">aws:PrincipalArn</code>. S3 Block Public Access decides whether a\n policy is public from a '
       'fixed list of condition keys like these, so a policy limited only by agent keys counts as public.</p>'
       '</body></html>')


def section(name: str, data_type: str) -> str:
    return (f'<h2 id="condition-keys-{name.lower()}">aws:{name}</h2><div class="itemizedlist"><ul>'
            f'<li class="listitem"><p><b>Data type</b> &ndash; {data_type}</p></li></ul></div>')


GLOBAL = ("<html><body>" + section("PrincipalArn", "ARN") + section("PrincipalOrgID", "String")
          + section("PrincipalAccount", "String") + section("PrincipalIsAWSService", "Boolean")
          + section("SourceIp", "IP address") + section("UserId", "String") + "</body></html>")
REFERENCES = {
    "s3": {"ConditionKeys": [{"Name": "s3:DataAccessPointArn", "Types": ["ARN"]}]},
    "lambda": {"ConditionKeys": [{"Name": "lambda:SourceFunctionArn", "Types": ["ARN"]}]},
}


# The emulator's handlers: one tests the setting itself, one through a function of its crate, one names it only in a
# comment and a string, one tests it with no check of what is public.
PUT_OBJECT = """pub fn put_object(state: &State, input: Input) -> Result<Output, Error> {
    let settings = state.public_access_block(&input.bucket);
    if settings.block_public_acls && acl_is_public(&input.acl) {
        return Err(Error::access_denied());
    }
    Ok(Output::default())
}"""
GUARD = """pub fn refuse_public_acl(settings: &Settings, acl: &str) -> Result<(), Error> {
    let blocked = settings.block_public_acls;
    if blocked && is_public_acl(acl) { return Err(Error::access_denied()); }
    Ok(())
}"""
PUT_BUCKET_ACL = """pub fn put_bucket_acl(state: &State, input: Input) -> Result<Output, Error> {
    refuse_public_acl(&state.settings(&input.bucket), &input.acl)?;
    Ok(Output::default())
}"""
GET_OBJECT = """// settings.block_public_acls && acl_is_public(acl) is never tested here.
pub fn get_object(state: &State, input: Input) -> Result<Output, Error> {
    let said = "settings.block_public_acls && acl_is_public(acl)";
    Ok(Output::default())
}"""
PUT_BUCKET_POLICY = """pub fn put_bucket_policy(state: &State, input: Input) -> Result<Output, Error> {
    if state.settings(&input.bucket).block_public_policy && policy_is_public(&input.policy) {
        return Err(Error::access_denied());
    }
    Ok(Output::default())
}"""
GET_POLICY_STATUS = """pub fn get_bucket_policy_status(state: &State, input: Input) -> Result<Output, Error> {
    Ok(Output { is_public: state.settings(&input.bucket).block_public_policy })
}"""
PUT_ACCESS_POINT_POLICY = """pub fn put_access_point_policy(state: &State, input: Input) -> Result<Output, Error> {
    let blocks_public_policy = state.access_point(&input.name).block_public_policy;
    if blocks_public_policy && policy_is_public(&input.policy) { return Err(Error::access_denied()); }
    Ok(Output::default())
}"""
CREATE_MULTIPART_UPLOAD = """pub fn create_multipart_upload(state: &State, input: Input) -> Result<Output, Error> {
    // Worded as crate::state::QUOTED_IN_A_COMMENT, never.
    let blocked = state.settings(&input.bucket).block_public_acls;
    if blocked && is_public_acl(&input.acl) {
        return Err(Error::denied(crate::state::INITIATION_MESSAGE, ACCESS_DENIED_MESSAGE));
    }
    Ok(Output::default())
}"""
MESSAGES = """// const QUOTED_IN_A_COMMENT: &str = "the BlockPublicAcls setting, in a comment";
pub const INITIATION_MESSAGE: &str =
    "public ACLs are prevented by the BlockPublicAcls setting in S3 \\"Block\\" Public Access.";
const ACCESS_DENIED_MESSAGE: &str = "Access Denied";
"""
CRATES = {
    "s3": {"src/ops/put_object.rs": PUT_OBJECT, "src/ops/put_bucket_acl.rs": PUT_BUCKET_ACL,
           "src/ops/create_multipart_upload.rs": CREATE_MULTIPART_UPLOAD, "src/state/messages.rs": MESSAGES,
           "src/ops/get_object.rs": GET_OBJECT, "src/ops/put_bucket_policy.rs": PUT_BUCKET_POLICY,
           "src/ops/get_bucket_policy_status.rs": GET_POLICY_STATUS, "src/service/guard.rs": GUARD},
    "s3control": {"src/ops/put_access_point_policy.rs": PUT_ACCESS_POINT_POLICY},
}


def emulator(crates: dict[str, dict[str, str]]) -> dict[str, str]:
    """The emulator's listings and files as GitHub serves them, for each crate serving S3."""
    served = {}
    for client, crate in f.EMULATOR_CRATES["s3"].items():
        files = crates.get(client, {})
        for directory in f.CRATE_DIRECTORIES:
            names = [path.removeprefix(directory + "/") for path in files
                     if path.rsplit("/", 1)[0] == directory]
            served[f.LISTING.format(path=f"{crate}/{directory}")] = json.dumps(
                [{"type": "file", "name": name} for name in names] + [{"type": "file", "name": "mod.rs"}])
        served.update({f.RAW.format(path=f"{crate}/{path}"): source for path, source in files.items()})
    return served


def pages(overrides: dict[str, str] | None = None):
    served = {f.S3_PAGE: S3, f.LAMBDA_PAGE: LAMBDA, f.DSQL_PAGE: DSQL, f.IAM_WORKLOAD_PAGE: IAM,
              f.GLOBAL_KEYS_PAGE: GLOBAL, ACL_OVERVIEW: GROUPS}
    served.update(emulator(CRATES))
    served.update({f.REFERENCE.format(namespace=namespace): json.dumps(reference)
                   for namespace, reference in REFERENCES.items()})
    served.update(overrides or {})
    return lambda url: served[url]


def test_each_list_item_keeps_its_words_and_the_keys_it_names_in_code():
    listed = f.read_list(S3, f.S3_PAGE, f.LISTS["s3"][1])
    assert listed["sentence"].startswith("When evaluating a bucket policy")
    assert [(item["text"], item["keys"]) for item in listed["items"]] == [
        ("An AWS principal, user, role, or service principal (e.g. aws:PrincipalOrgID)", ["aws:PrincipalOrgID"]),
        ("A set of CIDR blocks, using aws:SourceIp.", ["aws:SourceIp"]),
        ('aws:userid, outside the pattern "AROLEID:*"', ["aws:userid"]),
        ("aws:SourceOwner", ["aws:SourceOwner"]),
        ("s3:DataAccessPointArn", ["s3:DataAccessPointArn"])]


def test_an_item_whose_note_allows_a_wildcard_with_a_fixed_account_keeps_that_sentence():
    listed = f.read_list(S3, f.S3_PAGE, f.LISTS["s3"][1])
    assert listed["items"][-1]["fixedAccount"] == ("When used in a bucket policy, this value can contain a wildcard for "
                                                   "the access point name without rendering the policy public, as long "
                                                   "as the account ID is fixed.")
    assert all("fixedAccount" not in item for item in listed["items"][:-1])


def test_only_the_list_after_the_paragraph_is_read():
    listed = f.read_list(LAMBDA, f.LAMBDA_PAGE, f.LISTS["lambda"][1])
    assert [key for item in listed["items"] for key in item["keys"]] == [
        "aws:PrincipalArn", "aws:PrincipalIsAWSService", "lambda:SourceFunctionArn"]


def test_a_sentence_elsewhere_keeps_the_keys_it_names_and_not_its_other_code():
    named = f.read_named(IAM, f.IAM_WORKLOAD_PAGE, f.NAMED["s3"][0][1])
    assert named["keys"] == ["aws:PrincipalOrgID", "aws:PrincipalAccount", "aws:PrincipalArn"]
    assert named["sentence"].startswith('In a policy that allows "Principal": "*", also include aws:PrincipalOrgID,')


def test_a_reworded_page_is_refused():
    with pytest.raises(ValueError, match="was reworded"):
        f.read_list(S3.replace("To be\n considered non-public", "To count as private"), f.S3_PAGE, f.LISTS["s3"][1])
    with pytest.raises(ValueError, match="names no condition key"):
        f.read_list(DSQL.replace("aws:", "global "), f.DSQL_PAGE, f.LISTS["dsql"][1])
    with pytest.raises(ValueError, match="was reworded"):
        f.read_named(IAM.replace("fixed list", "set"), f.IAM_WORKLOAD_PAGE, f.NAMED["s3"][0][1])


def test_each_access_point_exception_keeps_its_words_and_what_it_says():
    listed = f.read_exceptions(S3, f.S3_PAGE, f.ACCESS_POINT_EXCEPTIONS["s3"][1])
    assert listed["sentence"].startswith("Amazon S3 evaluates block public access settings slightly differently")
    origin, public = listed["items"]
    assert origin == {"text": "An access point that has a VPC network origin is always considered non-public, "
                              "regardless of the contents of its access point policy.",
                      "keys": [], "nonPublicOrigin": "VPC"}
    assert public["text"].startswith("An access point policy that grants access to a set of access points using "
                                     "s3:DataAccessPointArn is considered public.")
    assert public["keys"] == ["s3:DataAccessPointArn"]
    assert public["publicSet"] == ["s3:DataAccessPointArn"]
    assert f.build(pages())["accessPointExceptions"]["s3"] == listed


def test_an_access_point_exception_saying_something_else_is_refused():
    added = S3.replace("regardless of the contents of its access point policy.</p></li>",
                       "regardless of the contents of its access point policy.</p></li><li class=\"listitem\"><p>An "
                       "access point policy naming an organization is considered private.</p></li>")
    with pytest.raises(ValueError, match="does not say how to read"):
        f.read_exceptions(added, f.S3_PAGE, f.ACCESS_POINT_EXCEPTIONS["s3"][1])
    with pytest.raises(ValueError, match="was reworded"):
        f.read_exceptions(S3.replace("except in the following\n situations", "with these exceptions"), f.S3_PAGE,
                          f.ACCESS_POINT_EXCEPTIONS["s3"][1])


def test_every_key_named_gets_the_data_type_aws_gives_it():
    built = f.build(pages())
    assert built["dataTypes"]["aws:PrincipalArn"] == {"type": "ARN", "source": f.GLOBAL_KEYS_PAGE}
    assert built["dataTypes"]["aws:SourceIp"]["type"] == "IP address"
    assert built["dataTypes"]["aws:userid"]["type"] == "String"
    assert built["dataTypes"]["lambda:SourceFunctionArn"] == {
        "type": "ARN", "source": f.REFERENCE.format(namespace="lambda")}
    assert "aws:SourceOwner" not in built["dataTypes"]
    assert built["undocumented"] == ["aws:SourceOwner"]


def test_a_named_key_whose_section_gives_no_data_type_is_refused():
    untyped = GLOBAL.replace('<p><b>Data type</b> &ndash; IP address</p>', "<p>Use it for addresses.</p>")
    with pytest.raises(ValueError, match="aws:SourceIp a section but no data type"):
        f.build(pages({f.GLOBAL_KEYS_PAGE: untyped}))


def test_a_list_that_does_not_follow_the_paragraph_is_refused():
    moved = LAMBDA.replace("cannot be set by the requester.</p>", "cannot be set by the requester.</p><p>Also:</p>")
    with pytest.raises(ValueError, match="no list of keys right after"):
        f.read_list(moved, f.LAMBDA_PAGE, f.LISTS["lambda"][1])


def test_a_service_key_the_reference_gives_no_single_type_is_refused():
    with pytest.raises(ValueError, match="no single type"):
        f.build(pages({f.REFERENCE.format(namespace="s3"): json.dumps({"ConditionKeys": []})}))


def test_the_file_is_stale_when_a_page_says_something_else():
    vendored = f.build(pages())
    assert not f.stale(vendored, f.build(pages()))
    assert f.stale(vendored, f.build(pages({f.DSQL_PAGE: DSQL.replace("aws:UserId", "aws:SourceVpce")})))
    assert f.stale(vendored, f.build(pages({f.GLOBAL_KEYS_PAGE: GLOBAL.replace("&ndash; ARN", "&ndash; String")})))


def test_each_setting_sentence_keeps_its_words_and_the_calls_it_says_fail_where():
    rows = {row["setting"]: row["sentences"] for row in f.read_settings(S3, f.S3_PAGE)["rows"]}
    assert rows["BlockPublicAcls"][1] == {
        "text": "PutBucketAcl and PutObjectAcl calls fail if the specified access control list (ACL) is public.",
        "operations": ["PutBucketAcl", "PutObjectAcl"]}
    assert rows["BlockPublicAcls"][3]["operations"] == ["PUT Bucket"]
    assert rows["BlockPublicAcls"][3]["level"] == "account"
    assert rows["BlockPublicAcls"][4]["passthrough"] is True
    assert rows["IgnorePublicAcls"][0]["allows"] == ["PutObject"]
    assert rows["IgnorePublicAcls"][0]["opposedTo"] == {"setting": "BlockPublicAcls", "rejects": ["PutObject"]}
    assert rows["BlockPublicPolicy"][0]["scope"] == "for all of the bucket's same-account access points"
    assert rows["BlockPublicPolicy"][1]["operations"] == ["PutAccessPointPolicy", "PutBucketPolicy"]
    assert rows["BlockPublicPolicy"][1]["scope"] == "that are made through the access point"
    assert rows["BlockPublicPolicy"][1]["level"] == "access point"


def test_the_calls_said_to_return_the_effective_permissions_are_read_after_the_table():
    effective = f.read_settings(S3, f.S3_PAGE)["effective"]
    assert [(said["operations"], said["settings"]) for said in effective] == [
        (["GetBucketAcl", "GetObjectAcl"], ["IgnorePublicAcls"])]


def test_a_setting_sentence_naming_a_call_it_does_not_read_is_refused():
    reworded = S3.replace("calls fail if the request includes a public ACL.</p><p>If",
                          'calls fail if the request includes a public ACL.</p><p>So do <code class="code">'
                          'PutBucketCors</code> calls.</p><p>If', 1)
    with pytest.raises(ValueError, match="in a sentence it does not read"):
        f.read_settings(reworded, f.S3_PAGE)


def test_the_groups_making_an_acl_public_keep_their_sentence_and_the_uris_their_list_gives():
    read = f.read_public_acls(pages(), f.S3_PAGE, "public-acls")
    assert read == {
        "page": f.S3_PAGE,
        "text": "Amazon S3 considers a bucket or object ACL public if it grants any permissions to members of the "
                "predefined AllUsers or AuthenticatedUsers groups.",
        "groups": ["AllUsers", "AuthenticatedUsers"],
        "predefinedGroups": {"page": ACL_OVERVIEW + "#specifying-grantee-predefined-groups",
                             "uris": ["http://acs.amazonaws.com/groups/global/AuthenticatedUsers",
                                      "http://acs.amazonaws.com/groups/global/AllUsers",
                                      "http://acs.amazonaws.com/groups/s3/LogDelivery"]}}
    assert f.build(pages())["publicAcls"] == {"s3": read}


def test_a_reworded_sentence_on_public_acls_is_refused():
    reworded = S3.replace("considers a bucket or object ACL public", "treats a bucket or object ACL as public")
    with pytest.raises(ValueError, match="saying which grantees make an ACL public"):
        f.read_public_acls(pages({f.S3_PAGE: reworded}), f.S3_PAGE, "public-acls")


def test_a_list_of_predefined_groups_giving_no_uri_is_refused():
    with pytest.raises(ValueError, match="gives no URI a predefined group is represented by"):
        f.read_public_acls(pages({ACL_OVERVIEW: GROUPS.replace("Represented by", "Written as")}), f.S3_PAGE,
                           "public-acls")


def test_a_table_saying_no_call_fails_is_refused():
    table = '<table>' + row("RestrictPublicBuckets", "Setting this option restricts access to a bucket.") + "</table>"
    with pytest.raises(ValueError, match="names no call a setting refuses"):
        f.read_settings(table, f.S3_PAGE)


def test_a_handler_refuses_a_setting_it_tests_with_a_public_check_itself_or_through_a_function():
    found = f.read_emulator(pages(), "s3", f.read_settings(S3, f.S3_PAGE))
    assert found["refuses"] == {
        "BlockPublicAcls": {"s3": ["create_multipart_upload.rs", "put_bucket_acl.rs", "put_object.rs"],
                            "s3control": []},
        "BlockPublicPolicy": {"s3": ["put_bucket_policy.rs"], "s3control": ["put_access_point_policy.rs"]}}


def test_a_handler_wording_its_refusal_with_a_constant_naming_the_setting_records_its_text():
    found = f.read_emulator(pages(), "s3", f.read_settings(S3, f.S3_PAGE))
    assert found["messages"] == {"BlockPublicAcls": {"s3": {
        "create_multipart_upload.rs": 'public ACLs are prevented by the BlockPublicAcls setting in S3 "Block" Public '
                                      "Access."}}}


@pytest.mark.parametrize("literal, said", [
    ('S3 \\"Block\\" Public', 'S3 "Block" Public'),
    ("one line\\\n        continued", "one linecontinued"),
    ("a\\nb\\tc\\rd\\0e\\\\f\\'g", "a\nb\tc\rd\0e\\f'g"),
    ("\\x41\\u{2013}\\u{1F_600}", "A\u2013\U0001F600"),
])
def test_a_rust_literal_says_what_its_escapes_stand_for(literal, said):
    assert f.rust_text(literal) == said


@pytest.mark.parametrize("literal", ["\\q", "\\x80", "\\u{}", "\\u{1234567}"])
def test_an_escape_rust_does_not_give_is_refused(literal):
    with pytest.raises(ValueError, match="which Rust does not give"):
        f.rust_text(literal)


def test_a_handler_naming_two_messages_of_its_setting_is_refused():
    second = MESSAGES + 'const OTHER_MESSAGE: &str = "BlockPublicAcls refused it";\n'
    twice = CREATE_MULTIPART_UPLOAD.replace("ACCESS_DENIED_MESSAGE)", "OTHER_MESSAGE)")
    crates = dict(CRATES, s3={**CRATES["s3"], "src/state/messages.rs": second,
                              "src/ops/create_multipart_upload.rs": twice})
    with pytest.raises(ValueError, match="not one message of BlockPublicAcls"):
        f.read_emulator(pages(emulator(crates)), "s3", f.read_settings(S3, f.S3_PAGE))


def test_an_emulator_refusing_nothing_is_refused():
    refusing_nothing = {"s3": {"src/ops/get_object.rs": GET_OBJECT},
                        "s3control": {"src/ops/get_bucket_policy_status.rs": GET_POLICY_STATUS}}
    with pytest.raises(ValueError, match="refuses no request"):
        f.read_emulator(pages(emulator(refusing_nothing)), "s3", f.read_settings(S3, f.S3_PAGE))


def test_a_crate_with_no_handlers_is_refused():
    with pytest.raises(ValueError, match="has no handlers"):
        f.read_emulator(pages(emulator({"s3": {"src/service/guard.rs": GUARD}})), "s3",
                        f.read_settings(S3, f.S3_PAGE))


def test_the_file_is_stale_when_the_emulator_refuses_elsewhere():
    vendored = f.build(pages())
    moved = dict(CRATES, s3={**CRATES["s3"], "src/ops/put_bucket_acl.rs": GET_OBJECT})
    assert f.stale(vendored, f.build(pages(emulator(moved))))
