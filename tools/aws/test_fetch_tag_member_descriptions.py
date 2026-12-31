#!/usr/bin/env python3
"""Tests for fetch_tag_member_descriptions.py, on pages in the API references' markup."""
from __future__ import annotations

import json

import pytest

import fetch_tag_member_descriptions as f

URL = "https://docs.aws.amazon.com/goto/WebAPI/svc-2020-01-01/CreateThing"


def parameter(name: str, *paragraphs: str, linked: bool = False) -> str:
    """A request parameter as an API reference lists it: a JSON API's names link their shape inside the bold."""
    shown = f'<a href="API_{name}.html">{name}</a>' if linked else name
    body = "".join(f"<p>{paragraph}</p>" for paragraph in paragraphs)
    return f'<dt><span class="term"><b>{shown}</b></span></dt><dd>{body}<p>Type: Array</p></dd>'


def page(*entries: str, operation: str = "CreateThing", headings: tuple[str, ...] = ("Request Parameters",)) -> str:
    sections = "".join(f'<h2 id="h{index}">{heading}</h2><div class="variablelist"><dl>{entries[index]}</dl></div>'
                       for index, heading in enumerate(headings))
    return (f'<div id="main-col-body"><h1 class="topictitle" id="API_{operation}">{operation}</h1>'
            f'<p>Creates a thing.</p>{sections}<h2 id="response">Response Elements</h2><div class="variablelist"><dl>'
            f'{parameter("ResourceTags", "Tags that are required for resources that use the thing.")}</dl></div></div>')


def request(parameter_name: str, question: str, operation: str = "svc:CreateThing") -> dict:
    return {"operation": operation, "parameter": parameter_name, "question": question, "page": URL}


ASSIGN = "The tags to assign to the thing. Each tag consists of a key and an optional value."
EITHER = ("To assign tags when you create a thing, you must have either the svc:TagResource or svc:TagThing "
          "permission.")


def test_a_member_whose_description_gives_its_tags_to_what_the_operation_makes_attaches():
    found = f.answer(request("ResourceTags", "attaches"),
                     page(parameter("Name", "The name.") + parameter("ResourceTags", ASSIGN, linked=True)))
    assert found == {"operation": "svc:CreateThing", "parameter": "ResourceTags", "page": URL, "attaches": True,
                     "sentence": "The tags to assign to the thing."}


@pytest.mark.parametrize("sentence", [
    "The tags associated with the resource.",
    "A list of tag key-value pairs to be added to the resource.",
    "Tags to add to this resource.",
    "A list of tags to add or update.",
    # Billing's, Invoicing's and Billing and Cost Management Dashboards' TagResource.
    "A list of tag key value pairs that are associated with the resource.",
    "Adds a tag to a resource.",
    "The tags to add to the dashboard resource.",
])
def test_a_tagging_operation_s_member_giving_its_tags_to_the_resource_it_tags_attaches(sentence):
    found = f.answer(request("ResourceTags", "attaches", "svc:TagResource"),
                     page(parameter("ResourceTags", sentence), operation="TagResource"))
    assert found["attaches"] is True
    assert found["sentence"] == sentence


def test_a_member_whose_description_gives_the_tags_to_add_attaches():
    found = f.answer(request("AddTags", "attaches", "svc:UpdateThing"),
                     page(parameter("AddTags", "The tags to add."), operation="UpdateThing"))
    assert found["attaches"] is True and found["sentence"] == "The tags to add."


@pytest.mark.parametrize("sentence", [
    "Tags that are required for resources that use CIDRs from this IPAM pool.",
    "The list of tags that a security profile uses to restrict access to resources in Amazon Connect.",
    "Tags to apply to certificates issued through this ACME endpoint.",
    "The Amazon EC2 tags on which to filter.",
    "The tags to apply when the resource provider's resource targets are created.",
    "The tags to apply to the IAM roles provisioned in linked accounts.",
    "A set of tags to be associated with all resources created in the replication staging area: EC2 replication server, "
    "EBS volumes, EBS snapshots, etc.",
    "Request to configure Staging Area tags during Replication Settings template creation.",
    "The tags that Image Builder applies to the Image Builder image resource that this pipeline's scheduled executions "
    "create.",
    "Tags that are applied to the AMI that Image Builder creates during the Build phase prior to image distribution.",
    "The metadata tags to assign to the Amazon EC2 instance that Image Builder launches during the build process.",
    "A map of the key-value pairs of the tag or tags to assign to the newly created devices for this environment.",
    "Scope tags for the network migration definition to control access and organization.",
])
def test_a_member_holding_tags_of_something_else_does_not_attach(sentence):
    found = f.answer(request("AllowedTags", "attaches"), page(parameter("AllowedTags", sentence)))
    assert found["attaches"] is False
    assert found["sentence"] == sentence


@pytest.mark.parametrize("sentence", [
    "The tags to apply to the dashboard resource for organization and management.",
    "The tags to apply to this procurement portal preference resource.",
    "A list of key value map specifying tags associated to the billing view being created.",
    "The key-value pairs that can be used to tag and organize the flow.",
])
def test_a_create_s_member_giving_its_tags_to_the_resource_it_makes_attaches(sentence):
    found = f.answer(request("ResourceTags", "attaches"), page(parameter("ResourceTags", sentence)))
    assert found["attaches"] is True and found["sentence"] == sentence


def test_a_member_saying_neither_is_refused():
    with pytest.raises(ValueError, match="says neither that ResourceTags holds the tags"):
        f.answer(request("ResourceTags", "attaches"), page(parameter("ResourceTags", "Some tags.")))


def test_a_sentence_giving_either_of_two_tagging_actions_is_copied_from_any_paragraph():
    found = f.answer(request("tags", "eitherOf"),
                     page(parameter("tags", "The key-value pairs to use for the tags. You can apply tags.", EITHER)))
    assert found == {"operation": "svc:CreateThing", "parameter": "tags", "page": URL,
                     "eitherOf": ["svc:TagResource", "svc:TagThing"], "sentence": EITHER}


def test_the_tagging_actions_keep_the_order_the_sentence_names_them_in():
    reversed_order = ("To assign tags when you create a thing, you must have either the svc:TagThing or "
                      "svc:TagResource permission.")
    found = f.answer(request("tags", "eitherOf"), page(parameter("tags", reversed_order)))
    assert found["eitherOf"] == ["svc:TagThing", "svc:TagResource"]


def test_a_member_giving_no_tagging_actions_answers_nothing_and_build_leaves_it_out():
    pages = {URL: page(parameter("tags", ASSIGN))}
    assert f.answer(request("tags", "eitherOf"), pages[URL]) is None
    built = f.build([request("tags", "eitherOf")], pages.__getitem__, ())
    assert built["tagging"] == [] and built["members"] == []
    assert built["requests"] == [request("tags", "eitherOf")]


NEEDS = ("You must have the svc:TagResource permission to create a general purpose thing with tags or the "
         "other:TagResource permission to create a directory thing with tags.")


def test_a_sentence_saying_the_tags_need_tagging_actions_is_copied_with_every_action_it_names():
    found = f.answer(request("Tags", "needs"), page(parameter("Tags", "An array of tags. Tags are pairs.", NEEDS)))
    assert found == {"operation": "svc:CreateThing", "parameter": "Tags", "page": URL,
                     "needs": ["svc:TagResource", "other:TagResource"], "sentence": NEEDS}
    one = "You must have the svc:TagResource permission to create a thing with tags."
    assert f.answer(request("Tags", "needs"), page(parameter("Tags", one)))["needs"] == ["svc:TagResource"]


def test_a_member_saying_its_tags_need_no_tagging_action_answers_nothing_and_build_keeps_the_request():
    pages = {URL: page(parameter("Tags", ASSIGN, EITHER))}
    assert f.answer(request("Tags", "needs"), pages[URL]) is None
    built = f.build([request("Tags", "needs")], pages.__getitem__, ())
    assert built["needs"] == [] and built["tagging"] == []
    assert built["requests"] == [request("Tags", "needs")]
    # Nor is a sentence saying the tags need a tagging action read as one giving either of two.
    assert f.answer(request("Tags", "eitherOf"), page(parameter("Tags", NEEDS))) is None


@pytest.mark.parametrize("sentence", [
    "The tag keys.",
    "A list of tag keys to remove.",
    # Elastic Load Balancing's 2012-06-01 RemoveTags `Tags`.
    "The list of tag keys to remove.",
    "The tag keys that are associated with the resource ARN.",
    "A list of tag keys associated with tags that need to be removed from the resource.",
    "Specifies the keys in the tags that you want to remove.",
    "The keys of the tags to be removed.",
    "The key that's associated with the tag.",
    "Tags to remove from this resource.",
    "The tags to remove.",
    "The tags to remove from the product.",
    "The keys of the tags to remove from the dashboard resource.",
    "Keys for the tags to be removed.",
    "Tag keys that you remove from a resource.",
])
def test_a_list_whose_description_names_the_keys_of_the_tags_removed_lists_tag_keys(sentence):
    found = f.answer(request("Keys", "keys", "svc:UntagThing"),
                     page(parameter("Keys", sentence + " Each is a string."), operation="UntagThing"))
    assert found == {"operation": "svc:UntagThing", "parameter": "Keys", "page": URL, "keys": True,
                     "sentence": sentence}
    built = f.build([request("Keys", "keys", "svc:UntagThing")],
                    lambda url: page(parameter("Keys", sentence), operation="UntagThing"), ())
    assert built["keys"] == [found] and built["members"] == [] and built["tagging"] == []


@pytest.mark.parametrize("sentence", [
    "The list of resources that a security profile applies tag restrictions to in Connect Customer.",
    "A list of public keys to be used by the development endpoints for authentication.",
    "A list of tags keys that Redshift Identity Center applications copy to IAM Identity Center.",
    "A list of keys for session tags that you want to set as transitive.",
    "Enter the existing custom tag keys for custom applications in your system.",
    "The tag keys whose values are synchronized from external resources to their resource targets.",
    "The public key portion of one or more key pairs used for SSH access to the VM cluster.",
    "The tags keys to propagate to the S3 objects associated with read sets in the sequence store.",
    "To have the tags that you apply to this canary also be applied to the Lambda function that the canary uses, "
    "specify this parameter with the value lambda-function.",
])
def test_a_list_of_keys_of_something_other_than_tags_removed_lists_no_tag_keys(sentence):
    assert f.answer(request("Keys", "keys", "svc:CreateThing"), page(parameter("Keys", sentence)))["keys"] is False


def test_a_list_of_tag_keys_described_as_the_tags_themselves_lists_them_only_where_it_is_named_so_and_untags():
    pairs = "A list of tag key value pairs that are associated with the resource."

    def asked(name: str, operation: str) -> dict:
        return f.answer(request(name, "keys", f"svc:{operation}"), page(parameter(name, pairs), operation=operation))

    assert asked("resourceTagKeys", "UntagResource")["keys"] is True
    for name, operation in (("resourceTags", "UntagResource"), ("resourceTagKeys", "UpdateThing")):
        with pytest.raises(ValueError, match="says neither that"):
            asked(name, operation)


def test_a_list_of_something_else_lists_no_tag_keys_and_one_saying_neither_is_refused():
    found = f.answer(request("cacheKeyParameters", "keys", "svc:PutThing"), page(parameter(
        "cacheKeyParameters", "A list of request parameters whose values the thing caches. They are strings."),
        operation="PutThing"))
    assert found["keys"] is False
    assert found["sentence"] == "A list of request parameters whose values the thing caches."
    with pytest.raises(ValueError, match="says neither that Keys lists the keys"):
        f.answer(request("Keys", "keys", "svc:UntagThing"), page(parameter("Keys", "The keys."), operation="UntagThing"))


def test_an_operation_returning_nothing_ends_its_request_parameters_at_its_errors():
    text = ('<div id="main-col-body"><h1 class="topictitle" id="API_TagThing">TagThing</h1>'
            '<h2 id="request">Request Parameters</h2><div class="variablelist"><dl>'
            + parameter("TagsToAdd", "Tags to add to this resource.") + '</dl></div>'
            '<h2 id="errors">Errors</h2><div class="variablelist"><dl>'
            + parameter("TagsToAdd", "An error, not this parameter.") + '</dl></div></div>')
    assert f.answer(request("TagsToAdd", "attaches", "svc:TagThing"), text)["attaches"] is True


def test_a_rest_api_s_body_parameters_and_an_ec2_numbered_name_are_read():
    rest = page(parameter("thingId", "The thing."), parameter("ResourceTags", ASSIGN),
                headings=("URI Request Parameters", "Request Body"))
    assert f.answer(request("ResourceTags", "attaches"), rest)["attaches"] is True
    ec2 = page(parameter("AllocationResourceTag.N", "Tags that are required for resources that use the pool."))
    assert f.answer(request("AllocationResourceTag", "attaches"), ec2)["attaches"] is False


@pytest.mark.parametrize("text, wanted, problem", [
    (page(parameter("ResourceTags", ASSIGN), operation="CreateOther"), "ResourceTags", "is about CreateOther"),
    (page(parameter("ResourceTags", ASSIGN), headings=("Examples",)), "ResourceTags", "no request parameters before"),
    (page(parameter("Name", "The name.")), "ResourceTags", "describes no parameter ResourceTags"),
])
def test_a_page_that_does_not_describe_the_parameter_is_refused(text, wanted, problem):
    with pytest.raises(ValueError, match=problem):
        f.answer(request(wanted, "attaches"), text)


def test_each_page_is_read_once_and_stale_compares_everything_but_the_date():
    reads = []

    def fetch(url):
        reads.append(url)
        return page(parameter("ResourceTags", ASSIGN, EITHER))

    requests = [request("ResourceTags", "attaches"), request("ResourceTags", "eitherOf")]
    built = f.build(requests, fetch, ())
    assert reads == [URL]
    assert not f.stale(dict(built, _source={"retrieved": "2000-01-01"}), f.cached(fetch), ())
    assert f.stale(built, lambda url: page(parameter("ResourceTags", ASSIGN)), ())


def test_the_vendored_file_is_what_its_fetcher_writes():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    assert vendored["_source"]["fetcher"] == "tools/aws/fetch_tag_member_descriptions.py"
    assert all(item["page"].startswith("https://docs.aws.amazon.com/goto/WebAPI/") for item in vendored["requests"])
    answered = {(item["operation"], item["parameter"])
                for item in vendored["members"] + vendored["keys"] + vendored["tagging"]}
    assert answered <= {(item["operation"], item["parameter"]) for item in vendored["requests"]}
    attaches = {(item["operation"], item["parameter"]): item["attaches"] for item in vendored["members"]}
    assert attaches[("backup:CreateBackupPlan", "BackupPlanTags")] is True
    assert attaches[("connect:CreateSecurityProfile", "AllowedAccessControlTags")] is False
    assert attaches[("ec2:CreateIpamPool", "AllocationResourceTag")] is False
    assert attaches[("glue:TagResource", "TagsToAdd")] is True
    assert attaches[("codedeploy:CreateDeploymentGroup", "ec2TagFilters")] is False
    assert attaches[("aws-marketplace:StartChangeSet", "ChangeSetTags")] is True
    assert {(item["operation"], item["action"], item["member"]) for item in vendored["scopedTagging"]} == {
        ("batch:CreateComputeEnvironment", "batch:SetCapacityTags", "capacityTags"),
        ("batch:UpdateComputeEnvironment", "batch:SetCapacityTags", "capacityTags")}
    keys = {(item["operation"], item["parameter"]): item["keys"] for item in vendored["keys"]}
    assert keys[("glue:UntagResource", "TagsToRemove")] is True
    assert keys[("logs:UntagLogGroup", "tags")] is True
    assert keys[("apigateway:PutIntegration", "cacheKeyParameters")] is False
    assert vendored["tagging"] == [{
        "operation": "logs:CreateLogGroup", "parameter": "tags",
        "page": "https://docs.aws.amazon.com/goto/WebAPI/logs-2014-03-28/CreateLogGroup",
        "eitherOf": ["logs:TagResource", "logs:TagLogGroup"],
        "sentence": "To assign tags when you create a log group, you must have either the logs:TagResource or "
                    "logs:TagLogGroup permission."}]


GUIDE = "https://docs.aws.amazon.com/svc/latest/guide/access-control.html"
SCOPED = "https://docs.aws.amazon.com/svc/latest/guide/thing-tags.html"


def guide(*paragraphs: str) -> str:
    """A guide page's body, as the AWS documentation marks it up."""
    body = "".join(f"<p>{paragraph}</p>" for paragraph in paragraphs)
    return f'<div id="main-col-body"><h1 class="topictitle">Access</h1>{body}</div><div id="footer"></div>'


ADDS = ("The following is an example of a CreateThing request. This request adds a tag to the thing set that's created "
        "with this request by including the tag in the <code>ResourceTags</code> property.")


def test_a_guide_sentence_on_the_operation_answers_what_its_api_reference_does_not(monkeypatch):
    monkeypatch.setitem(f.GUIDE_PAGES, "svc:CreateThing", GUIDE)
    reference = page(parameter("ResourceTags", "A list of objects specifying each key name and value."))
    with pytest.raises(ValueError, match="says neither that ResourceTags holds"):
        f.answer(request("ResourceTags", "attaches"), reference)
    found = f.answer(request("ResourceTags", "attaches"), reference, guide(ADDS))
    assert found == {"operation": "svc:CreateThing", "parameter": "ResourceTags", "page": GUIDE, "attaches": True,
                     "sentence": "This request adds a tag to the thing set that's created with this request by "
                                 "including the tag in the ResourceTags property."}
    # A sentence about another member, or in a paragraph about another operation, says nothing of this one.
    with pytest.raises(ValueError, match="says neither"):
        f.answer(request("ResourceTags", "attaches"), reference, guide(ADDS.replace("ResourceTags", "OtherTags")))
    with pytest.raises(ValueError, match="says neither"):
        f.answer(request("ResourceTags", "attaches"), reference, guide(ADDS.replace("CreateThing", "DeleteThing")))
    built = f.build([request("ResourceTags", "attaches")], {URL: reference, GUIDE: guide(ADDS)}.__getitem__, ())
    assert built["members"] == [found]


SCHEMA = "https://schema.cloudformation.us-east-1.amazonaws.com/aws-svc-thing.json"


def schema(tag_property: str = "/properties/ResourceTags", on_create: bool = True, creates: str = "svc:CreateThing"):
    return json.dumps({"typeName": "AWS::Svc::Thing", "tagging": {"tagOnCreate": on_create, "tagProperty": tag_property},
                       "handlers": {"create": {"permissions": [creates, "svc:TagResource"]}}})


def test_the_schema_of_what_the_operation_creates_answers_what_its_api_reference_does_not(monkeypatch):
    monkeypatch.setitem(f.SCHEMAS, "svc:CreateThing", SCHEMA)
    reference = page(parameter("ResourceTags", "The tag structure that contains a tag key and value."))
    found = f.answer(request("ResourceTags", "attaches"), reference, schema())
    assert found == {"operation": "svc:CreateThing", "parameter": "ResourceTags", "page": SCHEMA, "attaches": True,
                     "tagProperty": "/properties/ResourceTags"}
    # Another property, tags not given on creation, or a resource another operation creates says nothing of it.
    for other in (schema("/properties/Tags"), schema(on_create=False), schema(creates="svc:PutThing")):
        with pytest.raises(ValueError, match="says neither that ResourceTags holds"):
            f.answer(request("ResourceTags", "attaches"), reference, other)
    built = f.build([request("ResourceTags", "attaches")], {URL: reference, SCHEMA: schema()}.__getitem__, ())
    assert built["members"] == [found] and SCHEMA in built["_source"]["pages"]


PERMISSION_ONLY = ("<code>svc:SetThingTags</code> is a permission-only action. It is not a standalone API operation. "
                   "Instead, the service evaluates it as an additional authorization check whenever a "
                   "<code>CreateThing</code> or <code>UpdateThing</code> request includes <code>thingTags</code>. If "
                   "the request does not include <code>thingTags</code>, the check is not performed.")


def test_a_guide_paragraph_checking_a_tagging_action_for_one_member_alone_gives_each_operation_it_names():
    built = f.build([], {SCOPED: guide("Control access to thing tags.", PERMISSION_ONLY)}.__getitem__, (SCOPED,))
    sentence = ("svc:SetThingTags is a permission-only action. It is not a standalone API operation. Instead, the "
                "service evaluates it as an additional authorization check whenever a CreateThing or UpdateThing "
                "request includes thingTags. If the request does not include thingTags, the check is not performed.")
    assert built["scopedTagging"] == [
        {"operation": "svc:CreateThing", "action": "svc:SetThingTags", "member": "thingTags", "page": SCOPED,
         "sentence": sentence},
        {"operation": "svc:UpdateThing", "action": "svc:SetThingTags", "member": "thingTags", "page": SCOPED,
         "sentence": sentence}]
    assert SCOPED in built["_source"]["pages"]
    with pytest.raises(ValueError, match="no longer says a tagging action is checked only for one member"):
        f.build([], {SCOPED: guide(PERMISSION_ONLY.replace("permission-only", "standalone"))}.__getitem__, (SCOPED,))
    with pytest.raises(ValueError, match="has no body"):
        f.build([], {SCOPED: "<html></html>"}.__getitem__, (SCOPED,))
