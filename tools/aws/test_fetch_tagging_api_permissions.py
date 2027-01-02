#!/usr/bin/env python3
"""Tests for fetch_tagging_api_permissions.py, on pages in the Resource Groups Tagging API reference's markup."""
from __future__ import annotations

import json

import pytest

import fetch_tagging_api_permissions as f

TAG_URL = f.API_PAGE.format(operation="TagResources")
UNTAG_URL = f.API_PAGE.format(operation="UntagResources")

MINIMUM = ('<p>In addition to the <code class="code">tag:{operation}</code> permission required by this\n'
           '  operation, you must also have the {what} permission defined by the service that created\n'
           '  the resource. For example, to {verb} an Amazon EC2 instance using the <code class="code">{operation}</code>\n'
           '  operation, you must have both of the following permissions:</p>')
LIST = ('<div class="itemizedlist"><ul class="itemizedlist"><li class="listitem"><p><code class="code">tag:{operation}'
        '</code></p></li><li class="listitem"><p><code class="code">{action}</code></p></li></ul></div>')
NOTE = ('<div class="awsdocs-note"><div class="awsdocs-note-title"><div class="awsdocs-block-title">Note</div></div>'
        '<div class="awsdocs-note-text"><p>In addition, some services might have specific requirements for {gerund} '
        'some types\n of resources. {also} If the expected minimum permissions\n don\'t work, check the documentation '
        'for that service\'s tagging APIs for more\n information.</p></div></div>')
S3_ALSO = ('For example, to tag an Amazon S3 bucket, you must also have the\n <code class="code">s3:GetBucketTagging'
           '</code> permission.')
GLUE_ALSO = ('For example, to untag AWS Glue Connection, you must also have the <code class="code">glue:GetConnection'
             '</code> permission.')
FAILURE = ('<div id="main-col-body"><h1>FailureInfo</h1><dl><dt><b>ErrorCode</b></dt><dd><p>Valid values: this can be '
           'any one of these. For example, one.</p><ul class="itemizedlist">'
           '<li class="listitem">\n <p>\n <b>InternalServiceException</b> – This can mean that the Resource Groups '
           'Tagging API didn\'t receive a response from another AWS service.</p></li><li class="listitem">\n <p>\n '
           '<b>AccessDeniedException</b> – This can mean that you need permission to call the tagging operations in the '
           'AWS service\n that contains the resource. For example, to use the Resource Groups Tagging API to tag a '
           'Amazon CloudWatch\n alarm resource, you need permission to call both <a href="API_TagResources.html">'
           '<code class="code">TagResources</code></a>\n <em>and</em>\n <a href="API_TagResource.html">'
           '<code class="code">TagResource</code></a> in the CloudWatch API. </p></li></ul></dd></dl></div>')


def page(operation: str = "TagResources", what: str = "tagging", verb: str = "tag", action: str = "ec2:CreateTags",
         gerund: str = "tagging", also: str = S3_ALSO, minimum: str | None = None) -> str:
    body = (minimum if minimum is not None else MINIMUM.format(operation=operation, what=what, verb=verb)) \
        + LIST.format(operation=operation, action=action) + NOTE.format(gerund=gerund, also=also)
    return (f'<div id="main-col-body"><h1>{operation}</h1><p>Applies one or more tags.</p><p>\n <b>Minimum '
            f'permissions</b>\n</p>{body}\n<h2 id="API_{operation}_RequestSyntax">Request Syntax</h2>'
            f'<pre>{{"ResourceARNList": [ "string" ]}}</pre></div>')


def untag_page(**changes) -> str:
    return page(**{"operation": "UntagResources", "what": "remove tags", "verb": "remove the tags from",
                   "action": "ec2:DeleteTags", "gerund": "untagging", "also": GLUE_ALSO, **changes})


def tagging_api(authorized: dict[str, str]) -> str:
    """The tagging API's Service Reference document, linking each operation to the action authorizing it."""
    return json.dumps({"Name": "tag", "Operations": [
        {"Name": operation, "AuthorizedActions": [dict(zip(("Service", "Name"), action.split(":")))]}
        for operation, action in authorized.items()]})


def reference(service: str, actions: dict[str, list[str]], operations: dict[str, list[str]] | None = None) -> str:
    """A Service Reference document naming its service and listing each action with its resource types, and each of
    `operations` with the actions authorizing it."""
    return json.dumps({"Name": service.lower(), "ServiceName": service,
                       "Actions": [{"Name": name, "Resources": [{"Name": kind} for kind in kinds]}
                                   for name, kinds in actions.items()],
                       "Operations": [{"Name": name, "AuthorizedActions": [dict(zip(("Service", "Name"),
                                                                                    action.split(":")))
                                                                           for action in authorized]}
                                      for name, authorized in (operations or {}).items()]})


DOCUMENTS = {"tag": tagging_api({"TagResources": "tag:TagResources", "UntagResources": "tag:UntagResources"}),
             "ec2": reference("EC2", {"CreateTags": ["image", "instance"], "DeleteTags": ["instance", "volume"]}),
             "s3": reference("S3", {"GetBucketTagging": ["bucket"], "PutBucketTagging": ["bucket"]}),
             "glue": reference("Glue", {"GetConnection": ["catalog", "connection"]}),
             # CloudWatch's TagResource is listed for the action of a namespace beside its own too, and Lightsail has a
             # type and an operation of the same names.
             "cloudwatch": reference("CloudWatch", {"TagResource": ["alarm", "dashboard"]},
                                     {"TagResource": ["cloudwatch:TagResource", "oam:TagResource"]}),
             "lightsail": reference("Lightsail", {"TagResource": ["Alarm"]},
                                    {"TagResource": ["lightsail:TagResource"]})}
PAGES = {TAG_URL: page(), UNTAG_URL: untag_page(), f.FAILURE_PAGE: FAILURE,
         **{f.SERVICE.format(namespace=namespace): document for namespace, document in DOCUMENTS.items()}}


@pytest.fixture(autouse=True)
def mapped(monkeypatch, tmp_path):
    """The request resources table's types: an alarm of two namespaces, and a queue of one more."""
    path = tmp_path / "request-resources.json"
    path.write_text(json.dumps({"arnFormats": {"cloudwatch": {"alarm": ""}, "lightsail": {"Alarm": ""},
                                               "sqs": {"queue": ""}}}))
    monkeypatch.setattr(f, "REQUEST_RESOURCES", path)


def test_each_operation_s_sentences_are_copied_as_they_stand_with_the_resources_they_name():
    operations = f.build(PAGES.__getitem__)["operations"]
    assert operations == [
        {"operation": "TagResources", "action": "tag:TagResources",
         "sentence": "In addition to the tag:TagResources permission required by this operation, you must also have "
                     "the tagging permission defined by the service that created the resource.",
         "examples": [
             {"namespace": "ec2", "type": "instance", "permissions": ["tag:TagResources", "ec2:CreateTags"],
              "sentence": "For example, to tag an Amazon EC2 instance using the TagResources operation, you must have "
                          "both of the following permissions:"},
             {"namespace": "cloudwatch", "type": "alarm", "permissions": ["tag:TagResources", "cloudwatch:TagResource"],
              "sentence": "For example, to use the Resource Groups Tagging API to tag a Amazon CloudWatch alarm "
                          "resource, you need permission to call both TagResources and TagResource in the CloudWatch "
                          "API."}],
         "also": [{"namespace": "s3", "type": "bucket", "action": "s3:GetBucketTagging",
                   "sentence": "For example, to tag an Amazon S3 bucket, you must also have the s3:GetBucketTagging "
                               "permission."}]},
        {"operation": "UntagResources", "action": "tag:UntagResources",
         "sentence": "In addition to the tag:UntagResources permission required by this operation, you must also have "
                     "the remove tags permission defined by the service that created the resource.",
         "examples": [
             {"namespace": "ec2", "type": "instance", "permissions": ["tag:UntagResources", "ec2:DeleteTags"],
              "sentence": "For example, to remove the tags from an Amazon EC2 instance using the UntagResources "
                          "operation, you must have both of the following permissions:"}],
         "also": [{"namespace": "glue", "type": "connection", "action": "glue:GetConnection",
                   "sentence": "For example, to untag AWS Glue Connection, you must also have the glue:GetConnection "
                               "permission."}]}]


@pytest.mark.parametrize("changed, problem", [
    ({"minimum": "<p>You need tag:TagResources and the service's own permission.</p>"}, "in one sentence"),
    ({"verb": "label"}, "one example"),
    ({"action": "PutBucketTagging"}, "one other action"),
    ({"action": "s3:PutBucketTagging"}, "no resource of the service the Service Reference names s3 for"),
    ({"also": S3_ALSO.replace("Amazon S3 bucket", "Amazon S3 directory bucket")}, "no resource of the service"),
    ({"also": S3_ALSO.replace("Amazon S3 bucket", "Amazon S3 object")}, "do not include one 'object'"),
    ({"also": S3_ALSO.replace("s3:GetBucketTagging", "glue:GetConnection")},
     "no resource of the service the Service Reference names glue for"),
    ({"also": S3_ALSO.replace("you must also have the", "you also need the")}, "no longer names any action"),
    ({"also": S3_ALSO.replace("For example, to tag", "To tag")}, "wording this script does not read"),
    ({"gerund": "labelling"}, "one note"),
])
def test_a_reworded_page_is_refused(changed, problem):
    with pytest.raises(ValueError, match=problem):
        f.read_operation("TagResources", page(**changed), FAILURE, DOCUMENTS.__getitem__)


@pytest.mark.parametrize("words, changed, problem", [
    ("you need permission to call both", "you must be allowed", "no longer gives one example"),
    ("<b>InternalServiceException</b>", "For example, to use the Resource Groups Tagging API to tag an Amazon EC2 "
     "instance resource, you need permission to call both TagResources and CreateTags in the EC2 API. "
     "<b>InternalServiceException</b>", "no longer gives one example"),
    (">TagResources<", ">GetResources<", "no longer gives one example"),
    ("Amazon CloudWatch\n alarm", "CloudWatch\n alarm", "no longer gives one example"),
    (">TagResource<", ">LabelResource<", r"links to \[\], not to one action"),
    ("in the CloudWatch API", "in the CloudWatch Logs API", r"links to \[\], not to one action"),
    ("in the CloudWatch API", "in the Lightsail API", "no resource of the service the Service Reference names"),
    ("alarm resource", "queue resource", r"links to \[\], not to one action"),
])
def test_a_reworded_failure_page_is_refused(words, changed, problem):
    assert FAILURE.count(words) == 1
    documents = {**DOCUMENTS, "sqs": reference("SQS", {"TagQueue": ["queue"]})}
    with pytest.raises(ValueError, match=problem):
        f.read_operation("TagResources", page(), FAILURE.replace(words, changed), documents.__getitem__)


def test_the_failure_page_s_example_is_the_operation_s_it_names():
    failure = FAILURE.replace(">TagResources<", ">UntagResources<").replace(">TagResource<", ">UntagResource<")
    cloudwatch = reference("CloudWatch", {"UntagResource": ["alarm"]}, {"UntagResource": ["cloudwatch:UntagResource"]})
    documents = {**DOCUMENTS, "cloudwatch": cloudwatch}
    tagged = f.read_operation("TagResources", page(), failure, documents.__getitem__)["examples"]
    untagged = f.read_operation("UntagResources", untag_page(), failure, documents.__getitem__)["examples"]
    assert [example["permissions"][1] for example in tagged] == ["ec2:CreateTags"]
    assert [example["permissions"] for example in untagged] == [["tag:UntagResources", "ec2:DeleteTags"],
                                                                ["tag:UntagResources", "cloudwatch:UntagResource"]]


def test_a_page_s_own_permission_is_the_one_the_service_reference_links_its_operation_to():
    """`AuthorizedActions` says it, whatever the action is called: one named otherwise than its operation is read, and
    one the reference does not link to the operation is refused though it has the operation's name."""
    renamed = page(minimum=MINIMUM.format(operation="WriteTags", what="tagging", verb="tag").replace(
        "WriteTags</code>\n  operation", "TagResources</code>\n  operation")).replace(
        "<p><code class=\"code\">tag:TagResources", "<p><code class=\"code\">tag:WriteTags")
    documents = {**DOCUMENTS, "tag": tagging_api({"TagResources": "tag:WriteTags"})}
    assert f.read_operation("TagResources", renamed, FAILURE, documents.__getitem__)["action"] == "tag:WriteTags"
    for page_text, tag in ((renamed, DOCUMENTS["tag"]), (page(), documents["tag"]),
                           (page(), tagging_api({"UntagResources": "tag:TagResources"}))):
        with pytest.raises(ValueError, match="does not list among the actions TagResources is authorized by"):
            f.read_operation("TagResources", page_text, FAILURE, {**DOCUMENTS, "tag": tag}.__getitem__)


def test_a_resource_s_namespace_and_type_come_from_the_service_reference_of_the_action_beside_it():
    """The page's words name the service as its document does and the type in any case: "AWS Glue Connection" is
    glue's connection, of the types glue:GetConnection lists."""
    assert f.resource("AWS Glue Connection", "glue:GetConnection", json.loads(DOCUMENTS["glue"]), TAG_URL) == (
        "glue", "connection")
    assert f.resource("Amazon EC2 instance", "ec2:CreateTags", json.loads(DOCUMENTS["ec2"]), TAG_URL) == (
        "ec2", "instance")


def test_the_tagging_api_s_own_namespace_is_the_one_of_the_actions_its_pages_name_as_their_operations_own():
    permissions = f.build(PAGES.__getitem__)
    assert f.own_namespace(permissions) == "tag"
    for entry in permissions["operations"]:
        entry["action"] = entry["action"].replace("tag:", "tagging:")
    assert f.own_namespace(permissions) == "tagging"
    permissions["operations"][0]["action"] = "tag:TagResources"
    with pytest.raises(ValueError, match="not in one namespace"):
        f.own_namespace(permissions)


def test_an_operation_s_side_is_the_one_its_row_of_the_authorized_actions_table_has(tmp_path):
    source, table = tmp_path / "permissions.json", tmp_path / "authorized.json"
    source.write_text(json.dumps({"operations": [{"operation": "TagResources", "action": "tag:TagResources"},
                                                 {"operation": "UntagResources", "action": "tag:UntagResources"}]}))
    rows = {"TagResources": [{"byResourceType": "untag"}], "UntagResources": [{"byResourceType": "tag"}]}
    table.write_text(json.dumps({"perEntry": {"tag": rows}}))
    assert [entry["side"] for entry in f.load(source, table)["operations"]] == ["untag", "tag"]
    for lacking in ({"tag": {"TagResources": rows["TagResources"]}},
                    {"tag": {**rows, "UntagResources": [{"action": "tag:UntagResources", "type": "tag"}]}},
                    {"other": rows}):
        table.write_text(json.dumps({"perEntry": lacking}))
        with pytest.raises(ValueError, match="chooses no action by resource type for .*'UntagResources'"):
            f.load(source, table)


def test_a_page_without_its_minimum_permissions_is_refused():
    with pytest.raises(ValueError, match="no Minimum permissions section"):
        f.read_operation("TagResources", "<div id=\"main-col-body\"><h2>Request Syntax</h2></div>", FAILURE,
                         DOCUMENTS.__getitem__)


def test_stale_compares_everything_but_the_date():
    built = f.build(PAGES.__getitem__)
    assert not f.stale(dict(built, _source={"retrieved": "2000-01-01"}), PAGES)
    assert f.stale(built, {**PAGES, UNTAG_URL: untag_page(action="ec2:CreateTags")})
    assert f.stale(built, {**PAGES, f.SERVICE.format(namespace="ec2"): reference("EC2", {
        "CreateTags": ["Instance"], "DeleteTags": ["Instance"]})})


def test_fetch_all_reads_each_page_and_the_documents_of_the_actions_they_name():
    assert f.fetch_all(PAGES.__getitem__) == (PAGES,)


def test_verify_compares_the_vendored_file_with_the_pages_and_documents(monkeypatch, tmp_path, capsys):
    output = tmp_path / "tools/aws/sources/tagging-api-permissions.json"
    output.parent.mkdir(parents=True)
    monkeypatch.setattr(f, "OUTPUT", output)
    monkeypatch.setattr(f.vendored_sources, "REPO_ROOT", tmp_path)
    assert f.main([], fetch=PAGES.__getitem__) == 0
    assert f.main(["--verify"], fetch=PAGES.__getitem__) == 0
    moved = {**PAGES, f.SERVICE.format(namespace="glue"): reference("Glue", {"GetConnection": ["Connection"]})}
    assert f.main(["--verify"], fetch=moved.__getitem__) == 1
    assert "no longer matches" in capsys.readouterr().err


def test_the_vendored_file_is_what_its_fetcher_writes():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    assert vendored["_source"]["fetcher"] == "tools/aws/fetch_tagging_api_permissions.py"
    assert vendored["_source"]["pages"] == list(f.SOURCES)
    assert [entry["operation"] for entry in vendored["operations"]] == list(f.OPERATIONS)
    # No page says which side its operation is, so the file does not: `load` adds it.
    assert not any("side" in entry for entry in vendored["operations"])
    assert [(entry["operation"], entry["side"]) for entry in f.load()["operations"]] == [
        ("TagResources", "tag"), ("UntagResources", "untag")]
    assert [[(example["namespace"], example["type"], *example["permissions"]) for example in entry["examples"]]
            for entry in vendored["operations"]] == [
        [("ec2", "instance", "tag:TagResources", "ec2:CreateTags"),
         ("cloudwatch", "alarm", "tag:TagResources", "cloudwatch:TagResource")],
        [("ec2", "instance", "tag:UntagResources", "ec2:DeleteTags")]]
    assert [[(also["namespace"], also["type"], also["action"]) for also in entry["also"]]
            for entry in vendored["operations"]] == [[("s3", "bucket", "s3:GetBucketTagging")],
                                                     [("glue", "connection", "glue:GetConnection")]]
