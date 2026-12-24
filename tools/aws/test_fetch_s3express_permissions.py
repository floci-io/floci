import json

import pytest

import fetch_s3express_permissions as f

REFERENCE = {"Actions": [{"Name": name} for name in (
    "CreateSession", "CreateBucket", "PutEncryptionConfiguration", "TagResource", "CreateAccessPoint")],
             "ConditionKeys": [{"Name": "s3express:SessionMode"}, {"Name": "s3express:BucketTag/${TagKey}"}]}
HEADER = "<tr><th>API</th><th>Endpoint type</th><th>IAM action</th><th>Cross-account access</th></tr>"


def guide(*rows):
    cells = "".join(f"<tr><td><code>{api}</code></td><td>{endpoint}</td><td><code>{action}</code></td>"
                    f"<td>{cross}</td></tr>" for api, endpoint, action, cross in rows)
    return f'<div id="main-col-body"><table id="d0e1"><thead>{HEADER}</thead>{cells}</table></div>'


def index(client, *operations):
    prefix = f.PAGE_PREFIXES[client]
    links = "".join(f'<li><a href="./API_{prefix}{operation}.html">{operation}</a></li>' for operation in operations)
    return f'<div id="main-col-body"><ul>{links}</ul></div>'


def page(*paragraphs):
    return '<div id="main-col-body">' + "".join(f"<p>{paragraph}</p>" for paragraph in paragraphs) + "</div>"


ZONAL = ("Directory bucket permissions - To grant access to this API operation on a directory bucket, we recommend "
         "that you use the CreateSession API operation for session-based authorization. Specifically, you grant the "
         "<code>s3express:CreateSession</code> permission to the directory bucket in a bucket policy or an IAM "
         "identity-based policy. Then, you make the CreateSession API call on the bucket to obtain a session token.")
TAGS = ('<dt id="AmazonS3-CreateBucket-request-Tags"><span class="term">Tags</span></dt><dd><p>An array of tags.</p>'
        "<p>You must have the <code>s3:TagResource</code> permission to create a general purpose bucket with tags or "
        "the <code>s3express:TagResource</code> permission to create a directory bucket with tags.</p></dd>")


def sources(**changed):
    read = {
        f.REFERENCE: json.dumps(REFERENCE),
        f.GUIDE_PAGE: guide(("CreateBucket", "Regional", "s3express:CreateBucket", "No"),
                            ("PutObject", "Zonal", "s3express:CreateSession", "Yes")),
        f.INDEXES["s3"]: index("s3", "CreateBucket", "PutObject", "CopyObject", "DeleteBucketEncryption",
                               "CreateSession"),
        f.INDEXES["s3control"]: index("s3control", "CreateAccessPoint", "CreateBucket"),
        f.page_url("s3", "CreateBucket"): page(
            "Directory bucket permissions - You must have the <code>s3express:CreateBucket</code> permission in an IAM "
            "identity-based policy instead of a bucket policy. Cross-account access to this API operation isn't "
            "supported.") + TAGS,
        f.page_url("s3", "PutObject"): page(ZONAL),
        f.page_url("s3", "CopyObject"): page(
            "If the source object that you want to copy is in a directory bucket, you must have the "
            "<code>s3express:CreateSession</code> permission in the Action element of a policy to read the object.",
            "If the copy destination is a directory bucket, you must have the <code>s3express:CreateSession</code> "
            "permission in the Action element of a policy to write the object to the destination. The "
            "<code>s3express:SessionMode</code> condition key can't be set to ReadOnly on the copy destination."),
        f.page_url("s3", "DeleteBucketEncryption"): page(
            "Directory bucket permissions - To grant access to this API operation, you must have the "
            "<code>s3express:PutEncryptionConfiguration</code> permission in an IAM identity-based policy instead of a "
            "bucket policy."),
        f.page_url("s3", "CreateSession"): page(
            "To grant cross-account access to Zonal endpoint API operations, the bucket policy should also grant both "
            "accounts the <code>s3express:CreateSession</code> permission."),
        f.IAM_PAGE: page("You can specify the following actions in the <code>Action</code> element of an IAM policy "
                         "statement. When you use an action in a policy, you usually allow or deny access to the API "
                         "operation with the same name. However, in some cases, a single action controls access to "
                         "more than one API operation."),
        f.TAGGING_PAGES[0]: page("You can create a directory bucket with tags. To allow tagging during the "
                                 "CreateBucket API operation, you must create a policy that includes both the "
                                 "s3express:TagResource and s3express:CreateBucket actions."),
        f.TAGGING_PAGES[1]: page("To allow tagging during the CreateAccessPoint API operation, you must create a "
                                 "policy that includes both the s3express:TagResource and s3express:CreateAccessPoint "
                                 "actions. You can then use the aws:TagKeys condition key."),
        f.page_url("s3control", "CreateAccessPoint"): page("Creates an access point."),
        f.page_url("s3control", "CreateBucket"): page("This action creates an Amazon S3 on Outposts bucket."),
    }
    return {**read, **changed}


def test_a_directory_bucket_operation_is_read_from_the_guides_table_and_its_page():
    read = sources()
    built = f.build(read.__getitem__)

    assert built["table"] == [
        {"operation": "CreateBucket", "endpoint": "Regional", "action": "s3express:CreateBucket",
         "crossAccount": False},
        {"operation": "PutObject", "endpoint": "Zonal", "action": "s3express:CreateSession", "crossAccount": True}]
    entries = [{key: value for key, value in entry.items() if key != "says"} for entry in built["permissions"]]
    assert entries == [
        {"operation": "CreateBucket", "client": "s3", "action": "s3express:CreateBucket"},
        {"operation": "CreateBucket", "client": "s3", "action": "s3express:TagResource", "element": "Tags"},
        {"operation": "PutObject", "client": "s3", "action": "s3express:CreateSession"},
        {"operation": "CopyObject", "client": "s3", "action": "s3express:CreateSession", "copy": "source"},
        {"operation": "CopyObject", "client": "s3", "action": "s3express:CreateSession", "copy": "target"},
        {"operation": "DeleteBucketEncryption", "client": "s3", "action": "s3express:PutEncryptionConfiguration"}]
    assert built["permissions"][2]["says"].startswith("Specifically, you grant the s3express:CreateSession permission")
    # The CreateSession page's own action is left out, and CreateAccessPoint, which no page names, is read by name.
    assert built["sameName"] == f.SAME_NAME
    assert [(row["operation"], row["actions"]) for row in built["tagOnCreate"]] == [
        ("CreateBucket", ["s3express:TagResource", "s3express:CreateBucket"]),
        ("CreateAccessPoint", ["s3express:TagResource", "s3express:CreateAccessPoint"])]
    assert built["namesakes"] == {"s3express:CreateAccessPoint": ["s3control"]}


def test_a_tagging_page_saying_nothing_of_tagging_during_an_operation_is_refused():
    read = sources(**{f.TAGGING_PAGES[1]: page("You can tag an access point.")})

    with pytest.raises(ValueError, match="says nothing of tagging during an operation"):
        f.build(read.__getitem__)


def test_a_page_no_longer_saying_an_action_is_the_operation_of_its_name_is_refused():
    read = sources(**{f.IAM_PAGE: page("Actions correspond to specific API operations.")})

    with pytest.raises(ValueError, match="no longer says once"):
        f.build(read.__getitem__)


def test_a_sentence_naming_an_action_in_another_wording_is_refused():
    read = sources(**{f.page_url("s3", "PutObject"): page(
        "Directory bucket permissions - you may want the <code>s3express:CreateSession</code> permission.")})

    with pytest.raises(ValueError, match="in a sentence no wording reads"):
        f.build(read.__getitem__)


@pytest.mark.parametrize("sentence", [
    "Directory bucket permissions - You must have the <code>s3express:PutNewConfiguration</code> permission in an IAM "
    "identity-based policy to use this operation.",
    "Directory bucket permissions - you need <code>s3express:CreateSession</code> and "
    "<code>s3express:PutNewConfiguration</code>.",
])
def test_a_sentence_naming_an_action_the_reference_does_not_publish_is_refused(sentence):
    # Alone, or beside a published one: the page names a permission the generators would otherwise never read.
    read = sources(**{f.page_url("s3", "PutObject"): page(sentence)})

    with pytest.raises(ValueError, match=r"names \['s3express:PutNewConfiguration'\], which .* does not publish"):
        f.build(read.__getitem__)


def test_a_sentence_naming_only_a_condition_key_the_reference_publishes_is_left_out():
    read = sources(**{f.page_url("s3", "PutObject"): page(
        "You can restrict it with the <code>s3express:BucketTag/department</code> condition key.")})

    assert not [row for row in f.build(read.__getitem__)["permissions"] if row["operation"] == "PutObject"]


def test_a_row_its_page_gives_another_action_is_refused():
    read = sources(**{f.GUIDE_PAGE: guide(("DeleteBucketEncryption", "Regional", "s3express:CreateBucket", "No"))})

    with pytest.raises(ValueError, match="gives DeleteBucketEncryption s3express:CreateBucket, its page"):
        f.build(read.__getitem__)


def test_a_row_no_operations_page_links_to_and_a_table_of_other_columns_are_refused():
    unlisted = sources(**{f.GUIDE_PAGE: guide(("RenameObject", "Zonal", "s3express:CreateSession", "No"))})
    with pytest.raises(ValueError, match="lists RenameObject, which no operations page links to"):
        f.build(unlisted.__getitem__)

    reworded = sources(**{f.GUIDE_PAGE: guide().replace("<th>IAM action</th>", "<th>Action</th>")})
    with pytest.raises(ValueError, match="has 0 tables headed"):
        f.build(reworded.__getitem__)


def test_the_vendored_file_pairs_each_row_with_one_client_and_names_only_published_actions():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    clients = {}
    for entry in vendored["permissions"]:
        clients.setdefault(entry["operation"], set()).add(entry["client"])
    assert vendored["table"] and all(len(clients.get(row["operation"], ())) == 1 for row in vendored["table"])
    assert {"operation": "GetObject", "client": "s3", "action": "s3express:CreateSession"} in [
        {key: value for key, value in entry.items() if key != "says"} for entry in vendored["permissions"]]
    assert all(len(named) == 1 for named in vendored["namesakes"].values())
