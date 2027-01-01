"""Tests for regen_iam_tag_on_create.

Run with: pytest tools/aws -q  (or: make iam-tag-on-create-test)
"""
from __future__ import annotations

import json
from types import SimpleNamespace

import pytest

import regen_iam_tag_on_create as r


def reference(namespace: str, operations: dict[str, list[str]], clients: dict[str, list[str]] | None = None,
              tagging: dict[str, list[str]] | None = None, keys: dict[str, list[str]] | None = None) -> dict:
    """A Service Reference document. Each operation maps to the actions it lists beside its own; `tagging`
    names the namespace's actions that only tag, each with its condition keys, `keys` an operation's own
    action's condition keys, and `clients` an operation's SDK clients, the namespace by default."""
    tagging = {"TagResource": [], "UntagResource": []} if tagging is None else tagging
    actions = [{"Name": name, "ActionConditionKeys": keys,
                "Annotations": {"Properties": {"IsTaggingOnly": True}}} for name, keys in tagging.items()]
    actions += [{"Name": name, "ActionConditionKeys": (keys or {}).get(name, []),
                 "Annotations": {"Properties": {"IsTaggingOnly": False}}}
                for name in operations if name not in tagging]
    entries = []
    for name, beside in operations.items():
        authorized = [{"Service": namespace, "Name": name}]
        authorized += [{"Service": action.split(":")[0], "Name": action.split(":")[1]} for action in beside]
        sdk = [{"Name": c, "Method": name, "Package": "Boto3"} for c in (clients or {}).get(name, [namespace])]
        entries.append({"Name": name, "AuthorizedActions": authorized, "SDK": sdk})
    return {"Name": namespace, "Actions": actions, "Operations": entries}


def model(operations: dict[str, dict], shapes: dict[str, dict], protocol: str = "json") -> dict:
    """A botocore model whose operations take the input shape each names."""
    return {"metadata": {"protocol": protocol},
            "operations": {name: {"input": {"shape": shape}} for name, shape in operations.items()},
            "shapes": {"String": {"type": "string"}, **shapes}}


def structure(**members) -> dict:
    return {"type": "structure", "members": {name: ({"shape": spec} if isinstance(spec, str) else spec)
                                             for name, spec in members.items()}}


TAG_SHAPES = {
    "TagList": {"type": "list", "member": {"shape": "Tag"}},
    "Tag": structure(Key="String", Value="String"),
    "TagMap": {"type": "map", "key": {"shape": "String"}, "value": {"shape": "String"}},
}


@pytest.fixture
def corrections(monkeypatch, tmp_path):
    """No vendored sources at all, so a test sees the rule alone and sets what it needs."""
    for name in ("TAG_ACTION_SOURCES", "REQUEST_TAG_KEY_SOURCES", "REQUEST_TAG_ACTION_SOURCES", "QUERY_SERVICES",
                 "MEASURED_ON_OPERATION", "MEASURED_RESOURCE_TAGS_ON_CREATE", "GUIDE_TAGGING_FETCHERS", "NOT_READ"):
        monkeypatch.setattr(r, name, {})
    monkeypatch.setattr(r, "NAMESPACES", ("svc",))
    descriptions(monkeypatch, tmp_path)
    query_names(monkeypatch, tmp_path, {})
    rest_models(monkeypatch, {})
    return monkeypatch


def descriptions(monkeypatch, tmp_path, members: dict[tuple[str, str], bool] | None = None,
                 tagging: dict[str, tuple[str, list[str]]] | None = None, requests: list[dict] | None = None,
                 keys: dict[tuple[str, str], bool] | None = None, scoped: dict[str, tuple[str, str]] | None = None,
                 needs: dict[str, tuple[str, list[str]]] | None = None):
    """What the API reference says of tag members, as fetch_tag_member_descriptions writes it: `members` gives an
    operation's parameter whether it holds the tags of what the operation makes, `tagging` an operation the parameter
    and the tagging actions its tags need either of, `keys` an operation's list of strings whether it lists the keys of
    the tags it removes, and `requests` the members asked about, those and `needs` by default. `scoped` gives an
    operation the tagging action a guide says is checked for one member alone, and that member, and `needs` an
    operation the parameter and the tagging actions its API reference says the tags need."""
    members, tagging, keys, needs = members or {}, tagging or {}, keys or {}, needs or {}
    asked = [{"operation": operation, "parameter": parameter, "question": "attaches"}
             for operation, parameter in members]
    asked += [{"operation": operation, "parameter": parameter, "question": "keys"} for operation, parameter in keys]
    asked += [{"operation": operation, "parameter": parameter, "question": "eitherOf"}
              for operation, (parameter, _actions) in tagging.items()]
    asked += [{"operation": operation, "parameter": parameter, "question": "needs"}
              for operation, (parameter, _actions) in needs.items()]
    path = tmp_path / "inputs" / "tag-member-descriptions.json"
    path.parent.mkdir(exist_ok=True)
    path.write_text(json.dumps({
        "requests": asked if requests is None else requests,
        "members": [{"operation": operation, "parameter": parameter, "attaches": value}
                    for (operation, parameter), value in members.items()],
        "keys": [{"operation": operation, "parameter": parameter, "keys": value}
                 for (operation, parameter), value in keys.items()],
        "tagging": [{"operation": operation, "parameter": parameter, "eitherOf": list(actions)}
                    for operation, (parameter, actions) in tagging.items()],
        "needs": [{"operation": operation, "parameter": parameter, "needs": list(actions)}
                  for operation, (parameter, actions) in needs.items()],
        "scopedTagging": [{"operation": operation, "action": action, "member": member}
                          for operation, (action, member) in (scoped or {}).items()]}), encoding="utf-8")
    monkeypatch.setattr(r, "TAG_MEMBER_DESCRIPTIONS", path)


def query_names(monkeypatch, tmp_path, clients: dict[str, dict[str, dict[str, str]]]):
    """The Query names of each client's operations' members, as fetch_query_member_names writes them."""
    path = tmp_path / "inputs" / "query-member-names.json"
    path.parent.mkdir(exist_ok=True)
    path.write_text(json.dumps({"clients": {client: {"operations": operations}
                                            for client, operations in clients.items()}}), encoding="utf-8")
    monkeypatch.setattr(r, "QUERY_NAMES", path)


def rest_models(monkeypatch, scopes: dict[str, str]):
    """The REST models whose routes are read, each under the namespace its model signs for, as a test's botocore holds them."""
    monkeypatch.setattr(r, "rest_scopes", lambda data: dict(scopes))


# --------------------------------------------------------------------------- #
# The Service Reference
# --------------------------------------------------------------------------- #
def test_only_operations_listing_an_action_that_adds_tags_are_kept_with_their_clients():
    found = r.tag_on_create_operations([reference(
        "svc", {"CreateThing": ["svc:TagResource"], "UpdateThing": ["svc:UntagResource"], "GetThing": [],
                "TagResource": []},
        {"CreateThing": ["svc", "svcv2"]})])
    assert found == {"svc:CreateThing": {"tagging": ["svc:TagResource"], "createAction": False,
                                         "requestTags": False, "clients": ["svc", "svcv2"]}}


def test_an_operation_whose_own_action_takes_the_request_s_tags_is_kept_with_no_tagging_action():
    document = reference("svc", {"CreateThing": [], "TagResource": [], "UntagResource": [], "GetThing": []},
                         tagging={"TagResource": ["aws:RequestTag/${TagKey}", "aws:TagKeys"],
                                  "UntagResource": ["aws:TagKeys"]},
                         keys={"CreateThing": ["aws:RequestTag/${TagKey}"]})
    found = r.tag_on_create_operations([document])
    # A create listing no tagging action, and the tagging operations themselves, whose own action is the one that
    # tags: no tagging action beside their own, which takes the request's tags. One taking none is left out.
    assert found == {operation: {"tagging": [], "createAction": False, "requestTags": True, "clients": ["svc"]}
                     for operation in ("svc:CreateThing", "svc:TagResource", "svc:UntagResource")}


def test_a_tagging_operation_needs_no_tagging_action_beside_its_own_even_one_the_reference_lists():
    document = reference("svc", {"TagResource": ["other:TagResource"]},
                         tagging={"TagResource": ["aws:RequestTag/${TagKey}"]})
    found = r.tag_on_create_operations([document, reference("other", {}, tagging={"TagResource": []})])
    assert found == {"svc:TagResource": {"tagging": [], "createAction": False, "requestTags": True,
                                         "clients": ["svc"]}}


def test_an_action_the_reference_does_not_mark_as_only_tagging_is_no_tagging_action():
    document = reference("svc", {"CreateThing": ["svc:TagSession"]})
    assert r.tag_on_create_operations([document]) == {}


def test_a_tagging_action_of_another_namespace_counts():
    found = r.tag_on_create_operations([reference("svc", {"CreateThing": ["other:TagResource"]}, tagging={}),
                                        reference("other", {}, tagging={"TagResource": []})])
    assert found["svc:CreateThing"]["tagging"] == ["other:TagResource"]


def test_a_tagging_action_taking_its_namespace_s_create_action_key_marks_the_operation():
    document = reference("svc", {"RunThing": ["svc:CreateTags"]},
                         tagging={"CreateTags": ["svc:CreateAction", "svc:Region"]})
    assert r.tag_on_create_operations([document])["svc:RunThing"]["createAction"] is True


def test_an_own_action_taking_the_request_s_tags_marks_the_operation():
    document = reference("svc", {"CreateThing": ["svc:TagResource"], "CreateOther": ["svc:TagResource"]},
                         keys={"CreateThing": ["aws:RequestTag/${TagKey}", "aws:TagKeys"]})
    found = r.tag_on_create_operations([document])
    assert found["svc:CreateThing"]["requestTags"] is True
    assert found["svc:CreateOther"]["requestTags"] is False


def test_a_resource_s_keys_count_whether_the_action_names_them_or_its_namespace_does():
    document = reference("svc", {"CreateThing": ["svc:TagResource"], "CreateOther": ["svc:TagResource"]})
    document["Actions"][-2]["Resources"] = [{"Name": "thing", "ConditionKeys": ["aws:TagKeys"]}]
    document["Actions"][-1]["Resources"] = [{"Name": "other"}]
    document["Resources"] = [{"Name": "other", "ConditionKeys": ["aws:RequestTag/${TagKey}"]}]
    found = r.tag_on_create_operations([document])
    assert found["svc:CreateThing"]["requestTags"] is True
    assert found["svc:CreateOther"]["requestTags"] is True


def test_an_operation_with_no_action_of_its_name_goes_by_the_other_actions_of_its_namespace():
    document = reference("svc", {"CreateBudget": ["svc:ModifyBudget", "svc:TagResource"]},
                         keys={"ModifyBudget": ["aws:TagKeys"]})
    document["Actions"] = [action for action in document["Actions"] if action["Name"] != "CreateBudget"]
    document["Actions"].append({"Name": "ModifyBudget", "ActionConditionKeys": ["aws:TagKeys"],
                                "Annotations": {"Properties": {"IsTaggingOnly": False}}})
    assert r.tag_on_create_operations([document])["svc:CreateBudget"]["requestTags"] is True
    # The action of its name is found in any case.
    document = reference("svc", {"CreateACL": ["svc:TagResource"]})
    document["Actions"].append({"Name": "CreateAcl", "ActionConditionKeys": ["aws:RequestTag/${TagKey}"],
                                "Annotations": {"Properties": {"IsTaggingOnly": False}}})
    document["Actions"] = [action for action in document["Actions"] if action["Name"] != "CreateACL"]
    assert r.tag_on_create_operations([document])["svc:CreateACL"]["requestTags"] is True


def test_a_rest_operation_the_reference_does_not_list_needs_the_tagging_of_the_operations_needing_its_action(
        monkeypatch):
    document = reference("svc", {"CreateLegacyThing": ["svc:CreateThing", "svc:PutThing", "other:DescribeThing",
                                                       "svc:AddTags"], "PutThing": []}, tagging={"AddTags": []})
    document["Actions"] += [{"Name": name, "ActionConditionKeys": keys,
                             "Annotations": {"Properties": {"IsTaggingOnly": False}}}
                            for name, keys in (("CreateThing", ["aws:RequestTag/${TagKey}"]), ("DescribeThing", []))]
    found = r.with_rest_operations(r.tag_on_create_operations([document]), [document], {
        "svcv2": {"CreateLegacyThing", "CreateThing", "PutThing", "DescribeThing", "AddTags", "Unknown"}},
        {"svc": "svc", "svcv2": "svc"})
    # The action of its name needs the legacy create's tagging action; the legacy create gains the client.
    assert found["svc:CreateThing"] == {"tagging": ["svc:AddTags"], "createAction": False, "requestTags": True,
                                        "clients": ["svcv2"]}
    assert found["svc:CreateLegacyThing"]["clients"] == ["svc", "svcv2"]
    # Listed with no tagging action, listed for another namespace only, a tagging action whose action takes no request
    # tags, or of no action: left out.
    assert set(found) == {"svc:CreateLegacyThing", "svc:CreateThing"}


def test_a_rest_operation_the_reference_does_not_list_is_kept_where_its_own_action_takes_the_request_s_tags(
        monkeypatch):
    document = reference("svc", {"CreateThing": []}, tagging={"AddTags": ["aws:RequestTag/${TagKey}"],
                                                              "RemoveTags": []})
    found = r.with_rest_operations(r.tag_on_create_operations([document]), [document],
                                   {"svcv2": {"AddTags", "RemoveTags"}}, {"svc": "svc", "svcv2": "svc"})
    assert found == {"svc:AddTags": {"tagging": [], "createAction": False, "requestTags": True,
                                     "clients": ["svcv2"]}}


def test_an_unusable_namespace_is_rejected():
    with pytest.raises(ValueError, match="not usable"):
        r.tag_on_create_operations([{"Name": "Not A Namespace", "Operations": []}])


# --------------------------------------------------------------------------- #
# botocore: the members that carry the tags
# --------------------------------------------------------------------------- #
def test_a_tag_list_and_a_tag_map_are_read_with_their_key_and_value_names():
    m = model({"Op": "In"}, {
        "In": structure(Tags="TagList", ResourceTags="KmsTags", UserPoolTags="TagMap", Name="String"),
        "KmsTags": {"type": "list", "member": {"shape": "KmsTag"}},
        "KmsTag": structure(TagKey="String", TagValue="String"),
        **TAG_SHAPES,
    })
    assert r.tag_members(m, "Op")[0] == [
        {"member": "Tags[]", "key": "Key", "value": "Value"},
        {"member": "ResourceTags[]", "key": "TagKey", "value": "TagValue"},
        {"member": "UserPoolTags{}"},
    ]


def test_tag_specifications_are_read_through_their_list():
    m = model({"Op": "In"}, {
        "In": structure(TagSpecifications={"shape": "Specs", "locationName": "TagSpecification"}),
        "Specs": {"type": "list", "member": {"shape": "Spec", "locationName": "item"}},
        "Spec": structure(ResourceType="String", Tags={"shape": "Ec2Tags", "locationName": "Tag"}),
        "Ec2Tags": {"type": "list", "member": {"shape": "Ec2Tag", "locationName": "item"}},
        "Ec2Tag": structure(Key={"shape": "String", "locationName": "key"},
                            Value={"shape": "String", "locationName": "value"}),
    }, protocol="ec2")
    assert r.tag_members(m, "Op")[0] == [
        {"member": "TagSpecification[item].Tag[item]", "key": "Key", "value": "Value", "resourceType": "ResourceType",
         "modelPath": "TagSpecifications[item].Tags[item]"}]


def test_a_specification_naming_no_resource_type_gives_none():
    m = model({"Op": "In"}, {"In": structure(TagSpecifications="Specs"), "Specs": {"type": "list", "member": {"shape": "Spec"}},
                             "Spec": structure(Tags="TagList"), **TAG_SHAPES})
    assert r.tag_members(m, "Op")[0] == [{"member": "TagSpecifications[].Tags[]", "key": "Key", "value": "Value"}]


def test_each_resource_type_s_arn_keeps_the_partition_region_and_account_and_leaves_the_rest_open():
    document = {"Name": "svc", "Resources": [
        {"Name": "thing", "ARNFormats": ["arn:${Partition}:svc:${Region}:${Account}:thing/${ThingId}"]},
        {"Name": "image", "ARNFormats": ["arn:${Partition}:svc:${Region}::image/${ImageId}"]},
        {"Name": "pair", "ARNFormats": ["arn:${Partition}:svc:${Region}:${Account}:a/${A}/b/${B}", "arn:other"]},
        {"Name": "nameless"}]}
    assert r.resource_arns([document, {"Name": "other", "Resources": []}], {"svc"}) == {"svc": {
        "image": "arn:${Partition}:svc:${Region}::image/*",
        "pair": "arn:${Partition}:svc:${Region}:${Account}:a/*/b/*",
        "thing": "arn:${Partition}:svc:${Region}:${Account}:thing/*"}}


def test_an_ec2_query_name_wins_over_its_location_name():
    m = model({"Op": "In"}, {"In": structure(Tags={"shape": "TagList", "locationName": "tags", "queryName": "Tag"}),
                             **TAG_SHAPES}, protocol="ec2")
    assert r.tag_members(m, "Op")[0] == [{"member": "Tag[]", "key": "Key", "value": "Value", "modelPath": "Tags[]"}]


def test_members_named_otherwise_nested_deeper_or_holding_no_tags_are_not_read():
    m = model({"Op": "In"}, {
        "In": structure(Filters="TagList", Config="Config", Tag="TagList", Tags="String",
                        TagKeys="Keys"),
        "Config": structure(Tags="TagList"),
        "Keys": {"type": "list", "member": {"shape": "String"}},
        **TAG_SHAPES,
    })
    # Config's tags are nested deeper than the members read, which says so; without them, nothing carries tags.
    assert r.tag_members(m, "Op") == ([], r.NESTED_TAGS)
    m["shapes"]["Config"] = structure(Name="String")
    assert r.tag_members(m, "Op") == ([], r.NO_TAGS)


def test_a_member_with_a_word_for_tags_in_its_name_is_read_where_its_api_reference_says_it_holds_the_tags(
        corrections, tmp_path):
    models = {"svc": model({"TagThing": "In"}, {"In": structure(Arn="String", TagsToAdd="TagMap",
                                                                TagFilters="TagList"), **TAG_SHAPES})}
    assert r.tag_members(models["svc"], "TagThing")[0] == [{"member": "TagsToAdd{}"},
                                                           {"member": "TagFilters[]", "key": "Key", "value": "Value"}]
    with pytest.raises(ValueError, match="says nothing of whether TagsToAdd holds"):
        r.entry_for("svc:TagThing", upstream(request_tags=True), models)
    # "Tags to add to this resource." and "The thing tags on which to filter."
    descriptions(corrections, tmp_path, members={("svc:TagThing", "TagsToAdd"): True,
                                                 ("svc:TagThing", "TagFilters"): False})
    assert r.entry_for("svc:TagThing", upstream(request_tags=True), models) == {
        "tagging": [], "requestTags": True, "tags": [{"member": "TagsToAdd{}"}]}


def test_a_member_bound_to_the_uri_a_header_or_the_query_string_is_not_read():
    m = model({"Op": "In"}, {"In": structure(Tags={"shape": "TagMap", "location": "header"},
                                             tags="TagMap"), **TAG_SHAPES}, protocol="rest-json")
    assert r.tag_members(m, "Op")[0] == [{"member": "tags{}"}]


def test_a_model_whose_requests_are_not_read_has_no_members():
    m = model({"Op": "In"}, {"In": structure(Tags="TagList"), **TAG_SHAPES}, protocol="a-protocol-not-read")
    assert r.tag_members(m, "Op") == ([], r.UNREADABLE_PROTOCOL)


XML_TAG_SHAPES = {
    "Tags": structure(Items="TagList"),
    "TagList": {"type": "list", "member": {"shape": "Tag", "locationName": "Tag"}},
    "Tag": structure(Key="String", Value="String"),
    "TagKeys": structure(Items="TagKeyList"),
    "TagKeyList": {"type": "list", "member": {"shape": "String", "locationName": "Key"}},
}


def test_an_xml_body_is_read_through_a_structure_holding_nothing_but_its_tags():
    """CloudFront's creates carry `Tags`, a structure whose one member `Items` lists `Tag` elements: the path steps
    through it, the member named by `Tags`, a bare tag name."""
    m = model({"Op": "In"}, {"In": {**structure(Name="String", Tags="Tags"), "locationName": "OpRequest"},
                             **XML_TAG_SHAPES}, protocol="rest-xml")
    assert r.tag_members(m, "Op")[0] == [
        {"member": "Tags.Items[Tag]", "key": "Key", "value": "Value", "named": "Tags"}]
    assert not r.named_otherwise(r.naming(r.tag_members(m, "Op")[0][0]))
    # A structure holding anything beside its tags is no wrapper of them.
    m["shapes"]["Tags"] = structure(Items="TagList", Quantity="String")
    assert r.tag_members(m, "Op")[0] == []


def test_a_structure_payload_is_the_body_and_one_named_as_tags_is_read_below_it():
    """A structure payload is the whole body, an XML one's document element: CloudFront's CreateDistributionWithTags
    sends `DistributionConfigWithTags`, its tags at `Tags.Items[Tag]` below it, and its TagResource sends the `Tags`
    themselves, the tags at `Items[Tag]`; its UntagResource sends `TagKeys`, the keys at `Items[Key]`."""
    m = model({"Create": "CreateIn", "Tag": "TagIn", "Untag": "UntagIn", "Stream": "StreamIn"}, {
        "CreateIn": {**structure(Config="ConfigWithTags"), "payload": "Config"},
        "ConfigWithTags": structure(Config="String", Tags="Tags"),
        "TagIn": {**structure(Resource={"shape": "String", "location": "querystring"},
                              Tags={"shape": "Tags", "locationName": "Tags"}), "payload": "Tags"},
        "UntagIn": {**structure(Resource={"shape": "String", "location": "querystring"},
                                TagKeys={"shape": "TagKeys", "locationName": "TagKeys"}), "payload": "TagKeys"},
        "StreamIn": {**structure(Body="Events", Tags="Tags"), "payload": "Body"},
        "Events": {**structure(Tags="Tags"), "eventstream": True},
        **XML_TAG_SHAPES}, protocol="rest-xml")
    assert r.tag_members(m, "Create")[0] == [
        {"member": "Tags.Items[Tag]", "key": "Key", "value": "Value", "named": "Tags"}]
    assert r.tag_members(m, "Tag")[0] == [{"member": "Items[Tag]", "key": "Key", "value": "Value", "named": "Tags"}]
    assert r.tag_key_members(m, "Untag") == [("TagKeys", {"member": "Items[Key]"})]
    assert r.named_as_tag_keys("Items[Key]", "TagKeys")
    # An event stream is no body of members.
    assert r.tag_members(m, "Stream") == ([], r.OPAQUE_PAYLOAD)


def test_an_entry_reads_a_wrapped_member_by_the_name_it_is_named_by(corrections):
    models = {"svc": model({"TagThing": "In"}, {"In": {**structure(Tags={"shape": "Tags", "locationName": "Tags"}),
                                                       "payload": "Tags"}, **XML_TAG_SHAPES}, protocol="rest-xml")}
    assert r.entry_for("svc:TagThing", upstream(request_tags=True), models) == {
        "tagging": [], "requestTags": True, "tags": [{"member": "Items[Tag]", "key": "Key", "value": "Value"}]}


def test_tags_an_xml_body_holds_in_a_map_or_a_flattened_list_fail():
    """Neither nests as a path's steps do, so the generation fails rather than reading them wrong."""
    m = model({"Op": "In"}, {"In": structure(Tags="TagMap"), **TAG_SHAPES}, protocol="rest-xml")
    with pytest.raises(ValueError, match="map or a flattened list"):
        r.tag_members(m, "Op")
    m["shapes"]["In"] = structure(Tags="Flat")
    m["shapes"]["Flat"] = {"type": "list", "member": {"shape": "Tag", "locationName": "Tag"}, "flattened": True}
    with pytest.raises(ValueError, match="map or a flattened list"):
        r.tag_members(m, "Op")
    # A flattened list a structure wraps, as a member or as the payload, is refused too.
    m["shapes"]["In"] = structure(Tags="Wrapper")
    m["shapes"]["Wrapper"] = structure(Items="Flat")
    with pytest.raises(ValueError, match="map or a flattened list"):
        r.tag_members(m, "Op")
    m["shapes"]["In"] = {**structure(Tags={"shape": "Wrapper", "locationName": "Tags"}), "payload": "Tags"}
    with pytest.raises(ValueError, match="map or a flattened list"):
        r.tag_members(m, "Op")


# --------------------------------------------------------------------------- #
# One operation's entry
# --------------------------------------------------------------------------- #
SIMPLE = {"svc": model({"CreateThing": "In"}, {"In": structure(Tags="TagList"), **TAG_SHAPES})}


def upstream(*tagging: str, create_action: bool = False, request_tags: bool = False) -> dict:
    return {"tagging": list(tagging), "createAction": create_action, "requestTags": request_tags, "clients": ["svc"]}


def test_an_operation_reads_its_members_for_its_one_tagging_action(corrections):
    assert r.entry_for("svc:CreateThing", upstream("svc:TagResource", create_action=True, request_tags=True),
                       SIMPLE) == {"tagging": ["svc:TagResource"], "createAction": True, "requestTags": True,
                                   "tags": [{"member": "Tags[]", "key": "Key", "value": "Value"}]}


def test_an_operation_needing_no_tagging_action_reads_its_members_for_its_own_action(corrections):
    assert r.entry_for("svc:CreateThing", upstream(request_tags=True), SIMPLE) == {
        "tagging": [], "requestTags": True, "tags": [{"member": "Tags[]", "key": "Key", "value": "Value"}]}


def test_a_modeled_operation_without_tag_members_derives_no_tags(corrections):
    models = {"svc": model({"CreateThing": "In"}, {"In": structure(Name="String")})}
    assert r.entry_for("svc:CreateThing", upstream("svc:TagResource"), models) == {
        "tagging": ["svc:TagResource"], "notRead": r.NO_TAGS}


def test_an_unreadable_client_does_not_derive_no_tags_from_another_client(corrections):
    models = {
        "svc": model({"CreateThing": "In"}, {"In": structure(Name="String")}),
        "svc-xml": model({"CreateThing": "In"}, {"In": structure(Tags="TagList"), **TAG_SHAPES},
                         protocol="a-protocol-not-read"),
    }
    assert r.entry_for("svc:CreateThing", upstream("svc:TagResource"), models) == {
        "tagging": ["svc:TagResource"], "notRead": r.UNREADABLE_PROTOCOL}


def test_an_unreadable_client_does_not_hide_another_client_s_tag_members(corrections):
    models = {
        "svc": model({"CreateThing": "In"}, {"In": structure(Tags="TagList"), **TAG_SHAPES}),
        "svc-xml": model({"CreateThing": "In"}, {"In": structure(Tags="TagList"), **TAG_SHAPES},
                         protocol="a-protocol-not-read"),
    }
    assert r.entry_for("svc:CreateThing", upstream("svc:TagResource"), models) == {
        "tagging": ["svc:TagResource"], "tags": [{"member": "Tags[]", "key": "Key", "value": "Value"}]}


def test_an_opaque_client_does_not_hide_another_client_s_tag_members(corrections):
    opaque = model({"CreateThing": "In"}, {"In": structure(Tags="TagList"), **TAG_SHAPES})
    opaque["shapes"]["In"]["payload"] = "Tags"
    models = {"svc": opaque, "svcv2": SIMPLE["svc"]}
    assert r.entry_for("svc:CreateThing", upstream("svc:TagResource"), models) == {
        "tagging": ["svc:TagResource"], "tags": [{"member": "Tags[]", "key": "Key", "value": "Value"}]}


def test_an_unreadable_client_derives_its_reason_without_a_hand_entry(corrections):
    models = {"svc-xml": model({"CreateThing": "In"}, {"In": structure(Tags="TagList"), **TAG_SHAPES},
                               protocol="a-protocol-not-read")}
    assert r.entry_for("svc:CreateThing", upstream("svc:TagResource"), models) == {
        "tagging": ["svc:TagResource"], "notRead": r.UNREADABLE_PROTOCOL}


def test_an_opaque_payload_does_not_derive_no_tags(corrections):
    opaque = model({"CreateThing": "In"}, {"In": structure(Tags="TagList"), **TAG_SHAPES})
    opaque["shapes"]["In"]["payload"] = "Tags"
    assert r.entry_for("svc:CreateThing", upstream("svc:TagResource"), {"svc": opaque}) == {
        "tagging": ["svc:TagResource"], "notRead": r.OPAQUE_PAYLOAD}
    tagless = model({"CreateThing": "In"}, {"In": structure(Name="String")})
    assert r.entry_for("svc:CreateThing", upstream("svc:TagResource"), {"svc": tagless, "svcv2": opaque}) == {
        "tagging": ["svc:TagResource"], "notRead": r.OPAQUE_PAYLOAD}


def test_an_operation_absent_from_the_pinned_models_derives_not_in_botocore(corrections):
    models = {"svc": model({"CreateOther": "In"}, {"In": structure(Tags="TagList"), **TAG_SHAPES})}
    assert r.entry_for("svc:CreateThing", upstream("svc:TagResource"), models) == {
        "tagging": ["svc:TagResource"], "notRead": r.NOT_IN_BOTOCORE}


def test_a_modeled_operation_without_input_derives_no_tags(corrections):
    no_input = model({}, {})
    no_input["operations"]["CreateThing"] = {}
    assert r.tag_members(no_input, "CreateThing") == ([], r.NO_TAGS)
    assert r.entry_for("svc:CreateThing", upstream("svc:TagResource"), {"svc": no_input}) == {
        "tagging": ["svc:TagResource"], "notRead": r.NO_TAGS}


def test_a_malformed_modeled_operation_is_not_reported_as_absent(corrections):
    malformed = model({}, {})
    malformed["operations"]["CreateThing"] = None
    with pytest.raises(ValueError, match="botocore operation is not an object"):
        r.entry_for("svc:CreateThing", upstream("svc:TagResource"), {"svc": malformed})


@pytest.mark.parametrize("operation, client, member", [
    ("ecs:CreateGateway", "ecs", {"member": "tags[]", "key": "key", "value": "value"}),
    ("rds:CreateDBCapacityReservation", "rds", {"member": "Tags[Tag]", "key": "Key", "value": "Value"}),
])
def test_a_stale_no_tags_verdict_cannot_hide_modeled_request_tags(operation, client, member):
    data, _ = r.resolve_botocore_data(None)
    models = r.load_models(data, {client})
    assert r.entry_for(operation, upstream(f"{client}:TagResource"), models) == {
        "tagging": [f"{client}:TagResource"], "tags": [member]}


def test_several_tagging_actions_need_a_source_saying_which_the_tags_need(corrections, tmp_path):
    with pytest.raises(ValueError, match="neither TAG_ACTION_SOURCES nor its API reference"):
        r.entry_for("svc:CreateThing", upstream("svc:TagResource", "svc:TagThing"), SIMPLE)
    # "To assign tags when you create a thing, you must have either the svc:TagThing or svc:TagResource permission."
    descriptions(corrections, tmp_path, tagging={"svc:CreateThing": ("Tags", ["svc:TagThing", "svc:TagResource"])})
    # The actions keep the sentence's order, so a refusal names the one it names first.
    assert r.entry_for("svc:CreateThing", upstream("svc:TagResource", "svc:TagThing"), SIMPLE) == {
        "tagging": ["svc:TagThing", "svc:TagResource"], "anyTagging": True,
        "tags": [{"member": "Tags[]", "key": "Key", "value": "Value"}]}


def test_an_api_reference_giving_other_tagging_actions_than_the_reference_lists_fails(corrections, tmp_path):
    descriptions(corrections, tmp_path, tagging={"svc:CreateThing": ("Tags", ["svc:TagOther", "svc:TagResource"])})
    with pytest.raises(ValueError, match="tag-member-descriptions.json gives .* while the reference lists"):
        r.entry_for("svc:CreateThing", upstream("svc:TagResource", "svc:TagThing"), SIMPLE)


def test_an_operation_given_every_tagging_action_and_either_of_them_fails(corrections, tmp_path):
    tag_action_source(corrections, tmp_path, [{"operation": "CreateThing", "tagging": ["svc:TagResource",
                                                                                       "svc:TagThing"]}])
    descriptions(corrections, tmp_path, tagging={"svc:CreateThing": ("Tags", ["svc:TagResource", "svc:TagThing"])})
    with pytest.raises(ValueError, match="TAG_ACTION_SOURCES gives every one of"):
        r.entry_for("svc:CreateThing", upstream("svc:TagResource", "svc:TagThing"), SIMPLE)


def tag_action_source(corrections, tmp_path, operations: list[dict]):
    """A vendored source granted for svc, giving the tagging actions each of `operations` needs."""
    path = tmp_path / "svc-tag-actions.json"
    path.write_text(json.dumps({"_source": {"pages": ["https://example.com"],
                                            "fetcher": "tools/aws/fetch_svc_tag_actions.py"},
                                "operations": operations}), encoding="utf-8")
    corrections.setattr(r, "TAG_ACTION_SOURCES", {"svc": path})


def test_several_tagging_actions_a_vendored_source_says_the_tags_need_are_all_read(corrections, tmp_path):
    tag_action_source(corrections, tmp_path, [{"operation": "CreateThing", "tagging": ["svc:TagThing",
                                                                                       "svc:TagResource"]}])
    assert r.entry_for("svc:CreateThing", upstream("svc:TagResource", "svc:TagThing", request_tags=True), SIMPLE) == {
        "tagging": ["svc:TagResource", "svc:TagThing"], "requestTags": True,
        "tags": [{"member": "Tags[]", "key": "Key", "value": "Value"}]}
    # Another operation listing several still needs its own answer.
    with pytest.raises(ValueError, match="neither TAG_ACTION_SOURCES nor its API reference"):
        r.entry_for("svc:CreateOther", upstream("svc:TagResource", "svc:TagThing"),
                    {"svc": model({"CreateOther": "In"}, {"In": structure(Tags="TagList"), **TAG_SHAPES})})


def test_a_refresh_cannot_drop_a_measured_operation():
    document = json.loads(r.OUTPUT.read_text(encoding="utf-8"))
    del document["operations"]["s3tables:CreateTable"]
    assert r.validate(document) == ["MEASURED_ON_OPERATION names s3tables:CreateTable, missing from operations"]


def test_a_refresh_cannot_drop_a_measured_resource_tag_create():
    document = json.loads(r.OUTPUT.read_text(encoding="utf-8"))
    del document["operations"]["secretsmanager:CreateSecret"]
    assert r.validate(document) == [
        "MEASURED_RESOURCE_TAGS_ON_CREATE names secretsmanager:CreateSecret, missing from operations"]


def test_only_a_measured_create_reads_its_request_tags_as_resource_tags(corrections):
    assert "resourceTagsOnCreate" not in r.entry_for("svc:CreateThing", upstream("svc:TagResource"), SIMPLE)
    corrections.setitem(r.MEASURED_RESOURCE_TAGS_ON_CREATE, "svc:CreateThing",
                        ("svc:TagResource", "The tagged create succeeded. https://example.org/record"))
    assert r.entry_for("svc:CreateThing", upstream("svc:TagResource"), SIMPLE)["resourceTagsOnCreate"] is True
    with pytest.raises(ValueError, match="MEASURED_RESOURCE_TAGS_ON_CREATE"):
        r.entry_for("svc:CreateThing", upstream("svc:TagThing"), SIMPLE)


def test_an_unmeasured_operation_cannot_claim_resource_tags_on_create(corrections):
    document = good_document()
    document["operations"]["svc:A"]["resourceTagsOnCreate"] = True
    assert r.validate(document) == ["svc:A resource tags on create differ from MEASURED_RESOURCE_TAGS_ON_CREATE"]


@pytest.mark.parametrize("evidence", [
    "",
    "The tagged create succeeded.",
    "The tagged create succeeded. http://example.org/record",
    "https://example.org/record",
])
def test_measured_resource_tags_need_the_result_and_its_https_link(corrections, evidence):
    document = good_document()
    document["operations"]["svc:D"]["resourceTagsOnCreate"] = True
    corrections.setitem(r.MEASURED_RESOURCE_TAGS_ON_CREATE, "svc:D", ("svc:TagResource", evidence))
    assert r.validate(document) == [
        "MEASURED_RESOURCE_TAGS_ON_CREATE needs a probe result and an https link for svc:D"]


def test_only_the_measured_tagging_action_uses_the_operation_resource(corrections):
    corrections.setitem(r.MEASURED_ON_OPERATION, "svc:CreateThing",
                        ("svc:TagResource", "The parent grant succeeded. https://example.org/probe"))
    entry = r.entry_for("svc:CreateThing", upstream("svc:TagResource"), SIMPLE)
    assert entry["onOperation"] is True
    with pytest.raises(ValueError, match="MEASURED_ON_OPERATION"):
        r.entry_for("svc:CreateThing", upstream("svc:TagThing"), SIMPLE)


def test_an_unmeasured_operation_cannot_claim_the_operation_scope(corrections):
    document = good_document()
    document["operations"]["svc:A"]["onOperation"] = True
    assert r.validate(document) == ["svc:A tagging scope differs from MEASURED_ON_OPERATION"]


@pytest.mark.parametrize("evidence", [
    "",
    "The parent grant succeeded.",
    "The parent grant succeeded. http://example.org/probe",
    "https://example.org/probe",
])
def test_a_measured_scope_needs_the_probe_result_and_its_https_link(corrections, evidence):
    document = good_document()
    document["operations"]["svc:D"]["onOperation"] = True
    corrections.setitem(r.MEASURED_ON_OPERATION, "svc:D", ("svc:TagResource", evidence))
    assert r.validate(document) == ["MEASURED_ON_OPERATION needs a probe result and an https link for svc:D"]


def test_tagging_actions_a_vendored_source_grants_on_any_resource_are_checked_on_any(corrections, tmp_path):
    tag_action_source(corrections, tmp_path, [{"operation": "CreateThing", "tagging": ["svc:TagThing",
                                                                                       "svc:TagResource"],
                                               "grantedOn": "*"}])
    assert r.entry_for("svc:CreateThing", upstream("svc:TagResource", "svc:TagThing", request_tags=True), SIMPLE) == {
        "tagging": ["svc:TagResource", "svc:TagThing"], "requestTags": True, "anyResource": True,
        "tags": [{"member": "Tags[]", "key": "Key", "value": "Value"}]}


def test_a_document_checks_tags_on_any_resource_only_where_its_source_grants_them_there(corrections, tmp_path):
    document = good_document()
    document["operations"]["svc:A"]["tagging"] = ["svc:CreateTags", "svc:TagResource"]
    document["operations"]["svc:A"]["anyResource"] = True
    tag_action_source(corrections, tmp_path, [{"operation": "A", "tagging": ["svc:TagResource", "svc:CreateTags"]}])
    assert r.validate(document) == ["svc:A is checked on any resource, while TAG_ACTION_SOURCES does not grant its "
                                    "tagging actions on *"]
    tag_action_source(corrections, tmp_path, [{"operation": "A", "tagging": ["svc:TagResource", "svc:CreateTags"],
                                               "grantedOn": "*"}])
    assert r.validate(document) == []
    del document["operations"]["svc:A"]["anyResource"]
    assert r.validate(document) == ["svc:A is not checked on any resource, while TAG_ACTION_SOURCES grants its "
                                    "tagging actions on *"]
    document["operations"]["svc:A"]["anyResource"] = False
    assert r.validate(document) == ["svc:A carries an unknown field"]


def test_a_vendored_source_giving_other_actions_than_the_reference_lists_fails(corrections, tmp_path):
    tag_action_source(corrections, tmp_path, [{"operation": "CreateThing", "tagging": ["svc:TagResource"]}])
    with pytest.raises(ValueError, match="while the reference lists"):
        r.entry_for("svc:CreateThing", upstream("svc:TagResource", "svc:TagThing"), SIMPLE)


def test_an_operation_no_page_settles_the_tagging_actions_of_is_left_unread_with_its_reason(corrections, tmp_path):
    corrections.setattr(r, "NOT_READ", {"svc:CreateThing": "no page says which"})
    assert r.entry_for("svc:CreateThing", upstream("svc:TagResource", "svc:TagThing"), SIMPLE) == {
        "tagging": ["svc:TagResource", "svc:TagThing"], "notRead": "no page says which"}
    # It lasts only while the reference lists several.
    write_models(tmp_path, SIMPLE)
    with pytest.raises(ValueError, match="NOT_READ names svc:CreateThing"):
        r.build([reference("svc", {"CreateThing": ["svc:TagResource"]})], "test", tmp_path, "botocore test")


def test_a_service_under_two_prefixes_needs_the_tagging_action_of_the_one_the_request_is_made_under():
    """CodeConnections' CreateConnection lists each of its actions as `codeconnections` and `codestar-connections`."""
    def given(*names: str) -> list[dict]:
        return [dict(zip(("Service", "Name"), name.split(":"))) for name in names]

    both = given("svc:CreateThing", "svc:TagResource", "old-svc:CreateThing", "old-svc:TagResource")
    assert r.of_own_prefix("svc", "CreateThing", both) == given("svc:CreateThing", "svc:TagResource")
    assert r.of_own_prefix("old-svc", "CreateThing", both) == given("old-svc:CreateThing", "old-svc:TagResource")
    # A tagging action of another service is kept: that service lists no action of the operation's own name, or its action has
    # no twin of the operation's namespace.
    for kept in (given("svc:CreateThing", "svc:TagResource", "other:TagResource"),
                 given("svc:CreateThing", "old-svc:CreateThing", "old-svc:TagResource"),
                 given("svc:PutThing", "old-svc:CreateThing", "old-svc:TagResource")):
        assert kept[-1] in r.of_own_prefix("svc", "CreateThing", kept)


def test_tags_going_by_a_bare_name_below_their_payload_ask_nothing_of_the_payload_s_name(corrections):
    """Pinpoint's TagResource sends its payload `TagsModel` as the body, whose `tags` is a map."""
    models = {"svc": model({"TagResource": "In"}, {
        "In": {**structure(TagsModel="TagsModel"), "payload": "TagsModel"},
        "TagsModel": structure(tags="TagMap"), **TAG_SHAPES}, protocol="rest-json")}
    assert r.entry_for("svc:TagResource", upstream(request_tags=True), models)["tags"] == [{"member": "tags{}"}]


def test_a_vendored_source_outliving_the_reference_s_several_tagging_actions_fails(corrections, tmp_path):
    write_models(tmp_path, SIMPLE)
    tag_action_source(corrections, tmp_path, [{"operation": "CreateThing", "tagging": ["svc:TagResource",
                                                                                       "svc:TagThing"]}])
    with pytest.raises(ValueError, match="TAG_ACTION_SOURCES gives svc:CreateThing"):
        r.build([reference("svc", {"CreateThing": ["svc:TagResource"]})], "test", tmp_path, "botocore test")


def test_a_document_reading_tags_for_several_actions_validates_only_as_its_source_gives_them(corrections, tmp_path):
    document = good_document()
    document["operations"]["svc:A"]["tagging"] = ["svc:CreateTags", "svc:TagResource"]
    assert any("not one tagging action" in problem for problem in r.validate(document))
    tag_action_source(corrections, tmp_path, [{"operation": "A", "tagging": ["svc:TagResource", "svc:CreateTags"]}])
    assert r.validate(document) == []


def request_tag_key_source(corrections, tmp_path, keys: list[dict]):
    """A vendored source granted for svc, giving the keys naming a resource type's tags each create's request tags go
    to."""
    path = tmp_path / "svc-tag-keys.json"
    path.write_text(json.dumps({"_source": {"pages": ["https://example.com"],
                                            "fetcher": "tools/aws/fetch_svc_tag_keys.py"},
                                "keys": keys}), encoding="utf-8")
    corrections.setattr(r, "REQUEST_TAG_KEY_SOURCES", {"svc": path})


def test_a_key_a_vendored_source_says_acts_on_the_request_s_tags_is_given_them(corrections, tmp_path):
    request_tag_key_source(corrections, tmp_path, [{"key": "svc:ThingTag/", "operation": "CreateThing"}])
    assert r.entry_for("svc:CreateThing", upstream("svc:TagResource", request_tags=True), SIMPLE) == {
        "tagging": ["svc:TagResource"], "requestTags": True, "requestTagKeys": ["svc:ThingTag/"],
        "tags": [{"member": "Tags[]", "key": "Key", "value": "Value"}]}
    write_models(tmp_path, SIMPLE)
    document = r.build([reference("svc", {"CreateThing": ["svc:TagResource"]},
                                  keys={"CreateThing": ["aws:RequestTag/${TagKey}", "svc:ThingTag/${TagKey}"]})],
                       "test", tmp_path, "botocore test")
    assert document["operations"]["svc:CreateThing"]["requestTagKeys"] == ["svc:ThingTag/"]
    assert r.validate(document) == []
    assert r.derive(document, tmp_path) == []


@pytest.mark.parametrize("keys, problem", [
    ({"CreateThing": ["svc:ThingTag/${TagKey}"]},
     "which the reference does not list with a tagging action and the request's tags"),
    ({"CreateThing": ["aws:RequestTag/${TagKey}"]}, "which the reference does not give its action"),
])
def test_a_vendored_key_the_reference_does_not_give_the_create_fails(corrections, tmp_path, keys, problem):
    write_models(tmp_path, SIMPLE)
    request_tag_key_source(corrections, tmp_path, [{"key": "svc:ThingTag/", "operation": "CreateThing"}])
    with pytest.raises(ValueError, match=f"REQUEST_TAG_KEY_SOURCES gives svc:CreateThing svc:ThingTag/, {problem}"):
        r.build([reference("svc", {"CreateThing": ["svc:TagResource"]}, keys=keys)], "test", tmp_path,
                "botocore test")


def test_a_document_gives_the_request_s_tags_only_the_keys_its_source_names(corrections, tmp_path):
    document = good_document()
    document["operations"]["svc:A"]["requestTagKeys"] = ["svc:ThingTag/"]
    problem = ("svc:A reads the request's tags as {}, not the keys REQUEST_TAG_KEY_SOURCES gives an operation whose "
               "own action takes them")
    assert r.validate(document) == [problem.format(["svc:ThingTag/"])]
    request_tag_key_source(corrections, tmp_path, [{"key": "svc:ThingTag/", "operation": "A"}])
    assert r.validate(document) == []
    del document["operations"]["svc:A"]["requestTags"]
    assert r.validate(document) == [problem.format(["svc:ThingTag/"])]
    del document["operations"]["svc:A"]["requestTagKeys"]
    assert r.validate(document) == [problem.format([])]


def request_tag_action_source(corrections, tmp_path, prefix: str = "svc:req-tag/"):
    path = tmp_path / "svc-condition-keys.json"
    path.write_text(json.dumps({"requestTagKey": {"prefix": prefix}}), encoding="utf-8")
    corrections.setattr(r, "REQUEST_TAG_ACTION_SOURCES", {"svc": path})


def test_a_namespace_s_key_for_a_request_s_tags_is_given_the_actions_the_reference_lists_it_on(corrections, tmp_path):
    request_tag_action_source(corrections, tmp_path)
    write_models(tmp_path, SIMPLE)
    documents = [reference("svc", {"CreateThing": ["svc:TagResource"]},
                           tagging={"TagResource": ["svc:req-tag/${TagKey}"], "TagOther": ["svc:req-tag/${TagKey}"]},
                           keys={"CreateThing": ["aws:RequestTag/${TagKey}"]})]
    document = r.build(documents, "test", tmp_path, "botocore test")
    # Neither a create the reference does not list the key on, nor an action the file checks for no operation.
    assert document["requestTagActions"] == {"svc:req-tag/": ["svc:TagResource"]}
    assert json.loads(r.render(document)) == document
    assert r.validate(document) == []
    assert r.request_tag_action_changes(documents, document) == []
    documents[0]["Actions"][-1]["ActionConditionKeys"].append("svc:req-tag/${TagKey}")
    assert r.build(documents, "test", tmp_path, "botocore test")["requestTagActions"] == {
        "svc:req-tag/": ["svc:CreateThing", "svc:TagResource"]}
    assert r.request_tag_action_changes(documents, document) == [
        "AWS lists svc:req-tag/${TagKey} otherwise than the file for svc:CreateThing"]


def test_a_document_gives_only_a_source_s_key_and_only_actions_it_checks_with_tags(corrections, tmp_path):
    document = good_document()
    request_tag_action_source(corrections, tmp_path)
    assert r.validate(document) == ["requestTagActions gives [], not the keys REQUEST_TAG_ACTION_SOURCES gives, "
                                    "['svc:req-tag/']"]
    for actions in ([], ["svc:Unread"], ["svc:TagResource", "svc:A"], "svc:A"):
        document["requestTagActions"] = {"svc:req-tag/": actions}
        assert r.validate(document) == [
            "requestTagActions gives svc:req-tag/ no sorted list of actions the file checks with tags"]
    document["requestTagActions"] = {"svc:req-tag/": ["svc:A"]}
    assert r.validate(document) == []
    request_tag_action_source(corrections, tmp_path, "other:req-tag/")
    with pytest.raises(ValueError, match="gives other:req-tag/, not a key of svc"):
        r.validate(document)


def test_a_key_the_reference_lists_on_no_action_checked_with_tags_fails(corrections, tmp_path):
    request_tag_action_source(corrections, tmp_path)
    write_models(tmp_path, SIMPLE)
    with pytest.raises(ValueError, match="on no action the file checks with tags"):
        r.build([reference("svc", {"CreateThing": ["svc:TagResource"]})], "test", tmp_path, "botocore test")


def test_verify_fails_when_a_vendored_source_s_page_says_something_else(corrections, tmp_path):
    tag_action_source(corrections, tmp_path, [{"operation": "CreateThing", "tagging": ["svc:TagResource"]}])

    class Fetcher:
        changed = False

        @staticmethod
        def fetch_all():
            return ("<page>",)

        @classmethod
        def stale(cls, source, page):
            return cls.changed

    corrections.setattr(r, "TAG_ACTION_FETCHERS", {"svc": Fetcher})
    assert r.verify_tag_action_sources() == []
    Fetcher.changed = True
    assert r.verify_tag_action_sources() == [
        "https://example.com no longer give what svc-tag-actions.json holds for svc: run "
        "tools/aws/fetch_svc_tag_actions.py"]


def test_several_tagging_actions_need_no_source_when_the_request_cannot_be_read(corrections):
    models = {"svc": model({"CreateOther": "In"}, {"In": structure(Tags="TagList"), **TAG_SHAPES})}
    assert r.entry_for("svc:CreateThing", upstream("svc:TagResource", "svc:TagThing"), models) == {
        "tagging": ["svc:TagResource", "svc:TagThing"], "notRead": r.NOT_IN_BOTOCORE}


def test_an_operation_absent_from_botocore_is_read_after_a_model_bump(corrections):
    before = {"svc": model({"CreateOther": "In"}, {"In": structure(Name="String")})}
    assert r.entry_for("svc:CreateThing", upstream("svc:TagResource"), before) == {
        "tagging": ["svc:TagResource"], "notRead": r.NOT_IN_BOTOCORE}
    bumped = {"svc": model({"CreateThing": "In"}, {"In": structure(Tags="TagList"), **TAG_SHAPES})}
    assert r.entry_for("svc:CreateThing", upstream("svc:TagResource"), bumped) == {
        "tagging": ["svc:TagResource"], "tags": [{"member": "Tags[]", "key": "Key", "value": "Value"}]}


def test_tags_nested_below_the_members_read_give_their_own_reason(corrections):
    # As RequestSpotFleet's are, in its SpotFleetRequestConfig.
    models = {"svc": model({"CreateThing": "In"}, {"In": structure(Config="Config"),
                                                   "Config": structure(TagSpecifications="TagList"), **TAG_SHAPES})}
    assert r.entry_for("svc:CreateThing", upstream("svc:TagResource"), models) == {
        "tagging": ["svc:TagResource"], "notRead": r.NESTED_TAGS}


def test_a_member_named_otherwise_is_read_only_where_its_api_reference_says_it_holds_the_tags(corrections, tmp_path):
    models = {"svc": model({"CreateThing": "In"}, {"In": structure(Tags="TagList", AllowedTags="TagList"),
                                                   **TAG_SHAPES})}
    with pytest.raises(ValueError, match="says nothing of whether AllowedTags holds"):
        r.entry_for("svc:CreateThing", upstream("svc:TagResource"), models)
    # "The list of tags that a thing uses to restrict access to resources."
    descriptions(corrections, tmp_path, members={("svc:CreateThing", "AllowedTags"): False})
    assert r.entry_for("svc:CreateThing", upstream("svc:TagResource"), models)["tags"] == [
        {"member": "Tags[]", "key": "Key", "value": "Value"}]
    # "The tags to assign to the thing."
    descriptions(corrections, tmp_path, members={("svc:CreateThing", "AllowedTags"): True})
    assert [member["member"] for member in r.entry_for("svc:CreateThing", upstream("svc:TagResource"),
                                                       models)["tags"]] == ["AllowedTags[]", "Tags[]"]


def test_a_client_served_over_query_its_model_no_longer_speaks_takes_the_names_of_its_last_query_release(
        corrections, tmp_path):
    corrections.setattr(r, "QUERY_SERVICES", {"svc": ["svc"]})
    models = {"svc": model({"CreateThing": "In"}, {"In": structure(tags="TagMap"), **TAG_SHAPES})}
    with pytest.raises(ValueError, match="gives no Query names of svc"):
        r.entry_for("svc:CreateThing", upstream("svc:TagResource"), models)
    query_names(corrections, tmp_path, {"svc": {"CreateThing": {"tags": "Tag"}}})
    assert r.entry_for("svc:CreateThing", upstream("svc:TagResource"), models)["tags"] == [
        {"member": "tags{}", "query": "Tag{}"}]
    # A model speaking Query names its members itself.
    spoken = {"svc": model({"CreateThing": "In"}, {"In": structure(tags="TagMap"), **TAG_SHAPES}, protocol="query")}
    assert r.entry_for("svc:CreateThing", upstream("svc:TagResource"), spoken)["tags"] == [{"member": "tags{}"}]


def scoped_models() -> dict[str, dict]:
    """A model of svc:CreateThing carrying the thing's own tags and, in its Settings, the tags of what it runs on."""
    return {"svc": model({"CreateThing": "In", "UpdateThing": "Update"}, {
        "In": structure(Name="String", Settings="Settings", tags="TagMap"),
        "Update": structure(Name="String", Settings="Settings"),
        "Settings": structure(Size="String", hostTags="TagMap", Inner="Settings"), **TAG_SHAPES})}


def test_a_tagging_action_checked_for_one_member_alone_reads_it_wherever_it_sits(corrections, tmp_path):
    # As AWS Batch checks batch:SetCapacityTags for a compute environment's computeResources.capacityTags.
    with pytest.raises(ValueError, match="needs some of"):
        r.entry_for("svc:CreateThing", upstream("svc:SetHostTags", "svc:TagResource", request_tags=True),
                    scoped_models())
    descriptions(corrections, tmp_path, scoped={"svc:CreateThing": ("svc:SetHostTags", "hostTags"),
                                                "svc:UpdateThing": ("svc:SetHostTags", "hostTags")})
    assert r.entry_for("svc:CreateThing", upstream("svc:SetHostTags", "svc:TagResource", request_tags=True),
                       scoped_models()) == {
        "tagging": ["svc:TagResource"], "requestTags": True,
        "tags": [{"member": "Settings.hostTags{}", "tagging": ["svc:SetHostTags"]}, {"member": "tags{}"}]}
    # An update carrying no other tags needs no tagging action beside it.
    assert r.entry_for("svc:UpdateThing", upstream("svc:SetHostTags"), scoped_models()) == {
        "tagging": [], "tags": [{"member": "Settings.hostTags{}", "tagging": ["svc:SetHostTags"]}]}
    # The action alone is asked about no more as one of several.
    assert r.requests_for({"svc:CreateThing": ["svc:SetHostTags", "svc:TagResource"]}, {"svc": ["svc"]},
                          write_scoped(tmp_path)) == []


def write_scoped(tmp_path):
    root = tmp_path / "models"
    write_models(root, scoped_models())
    return root


def test_a_member_a_tagging_action_is_checked_for_alone_is_found_or_refused(corrections, tmp_path):
    descriptions(corrections, tmp_path, scoped={"svc:CreateThing": ("svc:SetHostTags", "otherTags")})
    with pytest.raises(ValueError, match="checks svc:SetHostTags for otherTags, which no model of its request carries"):
        r.entry_for("svc:CreateThing", upstream("svc:SetHostTags", "svc:TagResource"), scoped_models())
    # One read as the tags of what the operation makes cannot need another action alone.
    descriptions(corrections, tmp_path, scoped={"svc:CreateThing": ("svc:SetHostTags", "tags")})
    with pytest.raises(ValueError, match="checks svc:SetHostTags for tags alone, which this file reads as tags"):
        r.entry_for("svc:CreateThing", upstream("svc:SetHostTags", "svc:TagResource"), scoped_models())
    # A page naming an action the reference does not list for the operation outlives it.
    descriptions(corrections, tmp_path, scoped={"svc:CreateThing": ("svc:SetHostTags", "hostTags")})
    with pytest.raises(ValueError, match="which the reference does not list for it"):
        r._check_scoped({"svc:CreateThing": upstream("svc:TagResource")})
    r._check_scoped({"svc:CreateThing": upstream("svc:SetHostTags", "svc:TagResource")})


def test_a_document_gives_a_member_a_tagging_action_of_its_own_only_where_a_page_says_so(corrections, tmp_path):
    root = write_scoped(tmp_path)
    descriptions(corrections, tmp_path, scoped={"svc:CreateThing": ("svc:SetHostTags", "hostTags"),
                                                "svc:UpdateThing": ("svc:SetHostTags", "hostTags")})
    document = r.build([reference("svc", {"CreateThing": ["svc:SetHostTags", "svc:TagResource"],
                                          "UpdateThing": ["svc:SetHostTags"]},
                                  tagging={"TagResource": [], "SetHostTags": []},
                                  keys={"CreateThing": ["aws:RequestTag/${TagKey}"]})],
                       "test", root, "botocore test")
    assert r.validate(document) == [] and r.derive(document, root) == []
    assert r.all_tagging(document["operations"]["svc:CreateThing"]) == ["svc:SetHostTags", "svc:TagResource"]
    entry = document["operations"]["svc:CreateThing"]
    entry["tags"][0]["tagging"] = ["svc:TagResource"]
    assert any("not the tagging action" in problem for problem in r.validate(document))
    entry["tags"][1]["tagging"] = ["svc:SetHostTags"]
    entry["tags"][0]["tagging"] = ["svc:SetHostTags"]
    assert any("not the tagging action" in problem for problem in r.validate(document))


def test_a_list_of_tag_keys_the_model_names_as_tag_keys_is_read_by_the_name_the_request_sends(corrections):
    # QuickSight's UntagResource sends its TagKeys as keys, in the query string.
    models = untag(TagKeys={"shape": "KeyList", "location": "querystring", "locationName": "keys"})
    assert r.entry_for("svc:UntagThing", upstream(request_tags=True), models)["tagKeys"] == [
        {"member": "keys[]", "modelPath": "TagKeys[]", "location": "querystring"}]


KEY_SHAPES = {"KeyList": {"type": "list", "member": {"shape": "String"}}}


def untag(**members) -> dict:
    """A model of svc:UntagThing taking `members`, KeyList a list of strings."""
    return {"svc": model({"UntagThing": "In"}, {"In": structure(**members), **TAG_SHAPES, **KEY_SHAPES})}


def test_an_operation_removing_tags_is_read_for_the_keys_it_lists_beside_any_tags_it_adds(corrections):
    models = untag(Arn="String", TagKeys="KeyList")
    assert r.entry_for("svc:UntagThing", upstream(request_tags=True), models) == {
        "tagging": [], "requestTags": True, "tagKeys": [{"member": "TagKeys[]"}]}
    # Where its own action takes no tags of the request, there is nothing to check them with.
    assert r.entry_for("svc:UntagThing", upstream("svc:TagResource"), models) == {
        "tagging": ["svc:TagResource"], "notRead": r.NO_TAGS}
    # One adding tags and removing others, as Elastic Beanstalk's UpdateTagsForResource does, is read for both.
    assert r.entry_for("svc:UntagThing", upstream(request_tags=True), untag(Tags="TagList", TagKeys="KeyList")) == {
        "tagging": [], "requestTags": True, "tags": [{"member": "Tags[]", "key": "Key", "value": "Value"}],
        "tagKeys": [{"member": "TagKeys[]"}]}


def test_a_list_of_tag_keys_is_read_in_the_body_or_the_query_string_by_the_name_it_goes_by_there(corrections):
    models = untag(TagKeys={"shape": "KeyList", "location": "querystring", "locationName": "tagKeys"},
                   Keys={"shape": "Named", "locationName": "tagKeyList"})
    models["svc"]["shapes"]["Named"] = {"type": "list", "member": {"shape": "String", "locationName": "Key"}}
    assert r.entry_for("svc:UntagThing", upstream(request_tags=True), models)["tagKeys"] == [
        {"member": "tagKeyList[Key]", "modelPath": "Keys[Key]"}, {"member": "tagKeys[]", "location": "querystring"}]


@pytest.mark.parametrize("members", [
    {"Accounts": "KeyList", "Regions": "KeyList"},
    {"TagKeys": {"shape": "KeyList", "location": "header", "locationName": "x-tag-keys"}},
    {"TagKeys": "String"},
])
def test_no_list_of_strings_naming_tags_or_keys_in_the_body_or_the_query_string_is_read_as_tag_keys(corrections,
                                                                                                       members):
    assert r.entry_for("svc:UntagThing", upstream(request_tags=True), untag(**members)) == {
        "tagging": [], "requestTags": True, "notRead": r.NO_TAGS}


def test_a_list_of_tag_keys_named_otherwise_is_read_only_where_its_api_reference_says_it_lists_them(corrections,
                                                                                                    tmp_path):
    models = untag(TagsToRemove="KeyList")
    with pytest.raises(ValueError, match="says nothing of whether TagsToRemove lists"):
        r.entry_for("svc:UntagThing", upstream(request_tags=True), models)
    # "Tags to remove from this resource."
    descriptions(corrections, tmp_path, keys={("svc:UntagThing", "TagsToRemove"): True})
    assert r.entry_for("svc:UntagThing", upstream(request_tags=True), models)["tagKeys"] == [
        {"member": "TagsToRemove[]"}]
    # "A list of request parameters whose values the thing caches."
    descriptions(corrections, tmp_path, keys={("svc:UntagThing", "TagsToRemove"): False})
    assert r.entry_for("svc:UntagThing", upstream(request_tags=True), models) == {
        "tagging": [], "requestTags": True, "notRead": r.NO_TAGS}


def test_a_client_served_over_query_names_its_list_of_tag_keys_as_its_last_query_release_does(corrections, tmp_path):
    corrections.setattr(r, "QUERY_SERVICES", {"svc": ["svc"]})
    query_names(corrections, tmp_path, {"svc": {"UntagThing": {"TagKeys": "TagKey"}}})
    assert r.entry_for("svc:UntagThing", upstream(request_tags=True), untag(TagKeys="KeyList"))["tagKeys"] == [
        {"member": "TagKeys[]", "query": "TagKey[]"}]
    # An older API version is its client's, served over Query by the same names.
    older = {"svc@2014-01-01": untag(TagKeys="KeyList")["svc"]}
    assert r.entry_for("svc:UntagThing", upstream(request_tags=True), older)["tagKeys"] == [
        {"member": "TagKeys[]", "query": "TagKey[]"}]


def test_a_list_of_structures_each_holding_a_key_alone_is_read_for_that_key(corrections, tmp_path):
    """Elastic Load Balancing's 2012-06-01 RemoveTags sends `Tags` of `TagKeyOnly`, each with its `Key` alone: "The
    list of tag keys to remove." """
    models = untag(Tags="KeyOnlyList")
    models["svc"]["shapes"]["KeyOnlyList"] = {"type": "list", "member": {"shape": "KeyOnly"}}
    models["svc"]["shapes"]["KeyOnly"] = structure(Key="String")
    descriptions(corrections, tmp_path, keys={("svc:UntagThing", "Tags"): True})
    assert r.entry_for("svc:UntagThing", upstream(request_tags=True), models)["tagKeys"] == [
        {"member": "Tags[]", "key": "Key"}]
    assert r.validate(with_tag_keys({"member": "Tags[]", "key": "Key"})) == []


@pytest.mark.parametrize("fields", [{"Key": "String", "Value": "String"}, {"Arn": "String"}, {"Key": "KeyList"}])
def test_a_list_of_structures_holding_more_than_a_key_or_no_key_is_no_list_of_tag_keys(corrections, tmp_path, fields):
    models = untag(Tags="Elements")
    models["svc"]["shapes"]["Elements"] = {"type": "list", "member": {"shape": "Element"}}
    models["svc"]["shapes"]["Element"] = structure(**fields)
    descriptions(corrections, tmp_path, keys={("svc:UntagThing", "Tags"): True})
    assert "tagKeys" not in r.entry_for("svc:UntagThing", upstream(request_tags=True), models)


@pytest.mark.parametrize("member", [{"member": "Tags[]", "key": "Key Name"}, {"member": "Tags[]", "key": 1},
                                    {"member": "Tags[]", "key": "Key\n"}, {"member": "Tags[]", "key": "Kéy"},
                                    {"member": "Tags[]", "key": "Key", "location": "querystring"}])
def test_a_key_of_listed_structures_that_is_no_member_or_is_in_the_query_string_is_refused(member):
    problems = r._key_member_problems("svc:UntagThing", member)
    assert any("each a structure's" in problem for problem in problems)


def test_a_flattened_list_of_tag_keys_naming_its_elements_in_a_query_model_is_refused(corrections):
    models = untag(TagKeys="Flat")
    models["svc"]["metadata"]["protocol"] = "query"
    models["svc"]["shapes"]["Flat"] = {"type": "list", "member": {"shape": "String", "locationName": "TagKey"},
                                       "flattened": True}
    with pytest.raises(ValueError, match="under the name it gives its elements"):
        r.entry_for("svc:UntagThing", upstream(request_tags=True), models)


@pytest.mark.parametrize("named", [True, False])
def test_a_flattened_list_of_tag_keys_in_an_xml_body_is_refused_whatever_it_names_its_elements(corrections, named):
    models = untag(TagKeys="Flat")
    models["svc"]["metadata"]["protocol"] = "rest-xml"
    models["svc"]["shapes"]["Flat"] = {"type": "list", "member": {"shape": "String", **(
        {"locationName": "Key"} if named else {})}, "flattened": True}
    with pytest.raises(ValueError, match="flattened list"):
        r.entry_for("svc:UntagThing", upstream(request_tags=True), models)
    # So is one the payload's structure wraps, as CloudFront's `TagKeys` wraps its `Items`.
    models["svc"]["shapes"]["In"] = {**structure(TagKeys={"shape": "Keys", "locationName": "TagKeys"}),
                                     "payload": "TagKeys"}
    models["svc"]["shapes"]["Keys"] = structure(Items="Flat")
    with pytest.raises(ValueError, match="flattened list"):
        r.entry_for("svc:UntagThing", upstream(request_tags=True), models)


def test_lists_of_tag_keys_named_otherwise_are_asked_about_where_the_operation_takes_the_request_s_tags(corrections,
                                                                                                      tmp_path):
    models = {"svc": model({"UntagThing": "In", "UntagPlain": "Plain", "TagThing": "Tagged"},
                           {"In": structure(Keys="KeyList"), "Plain": structure(TagKeys="KeyList"),
                            "Tagged": structure(Tags="TagList", Keys="KeyList"), **TAG_SHAPES, **KEY_SHAPES})}
    models["svc"]["metadata"]["uid"] = "svc-2020-01-01"
    write_models(tmp_path, models)
    tagging = {"svc:UntagThing": [], "svc:UntagPlain": [], "svc:TagThing": []}
    assert r.requests_for(tagging, {"svc": ["svc"]}, tmp_path, set(tagging)) == [
        {"operation": "svc:TagThing", "parameter": "Keys", "question": "keys", "uid": "svc-2020-01-01"},
        {"operation": "svc:UntagThing", "parameter": "Keys", "question": "keys", "uid": "svc-2020-01-01"}]
    # Nor of an operation whose own action takes no tags of the request.
    assert r.requests_for(tagging, {"svc": ["svc"]}, tmp_path) == []


def test_query_names_are_given_for_exactly_the_clients_needing_them(corrections, tmp_path):
    write_models(tmp_path, SIMPLE)
    corrections.setattr(r, "QUERY_SERVICES", {"svc": ["svc"]})
    assert r.query_name_problems({"svc": ["svc"]}, tmp_path) == [
        "query-member-names.json lacks the Query names of svc: add it to fetch_query_member_names.RELEASES and run "
        "the script"]
    query_names(corrections, tmp_path, {"svc": {}})
    assert r.query_name_problems({"svc": ["svc"]}, tmp_path) == []
    corrections.setattr(r, "QUERY_SERVICES", {})
    assert r.query_name_problems({"svc": ["svc"]}, tmp_path) == [
        "query-member-names.json still gives the Query names of svc: take it out of "
        "fetch_query_member_names.RELEASES and run the script"]


def test_members_named_otherwise_and_operations_with_several_tagging_actions_are_asked_about(corrections, tmp_path):
    models = {"svc": model({"CreateThing": "In", "CreateOther": "In", "CreatePlain": "Plain"},
                           {"In": structure(ResourceTags="TagList"), "Plain": structure(Tags="TagList"),
                            **TAG_SHAPES})}
    models["svc"]["metadata"]["uid"] = "svc-2020-01-01"
    write_models(tmp_path, models)
    tagging = {"svc:CreateThing": ["svc:TagResource"], "svc:CreateOther": ["svc:TagResource", "svc:TagOther"],
               "svc:CreatePlain": ["svc:TagResource"]}

    def asked(operation, question):
        return {"operation": operation, "parameter": "ResourceTags", "question": question, "uid": "svc-2020-01-01"}

    assert r.requests_for(tagging, {"svc": ["svc"]}, tmp_path) == [
        asked("svc:CreateOther", "attaches"), asked("svc:CreateOther", "eitherOf"),
        asked("svc:CreateThing", "attaches")]
    # Which actions an operation a vendored source gives needs is not asked.
    tag_action_source(corrections, tmp_path, [{"operation": "CreateOther", "tagging": ["svc:TagOther",
                                                                                       "svc:TagResource"]}])
    assert r.requests_for(tagging, {"svc": ["svc"]}, tmp_path) == [
        asked("svc:CreateOther", "attaches"), asked("svc:CreateThing", "attaches")]


def test_the_tag_members_of_a_granted_namespace_are_asked_whether_the_tags_need_a_tagging_action(corrections,
                                                                                                  tmp_path):
    corrections.setattr(r, "STATED_TAGGING_NAMESPACES", ("svc",))
    models = {"svc": model({"CreatePlain": "Plain", "CreateListed": "Plain"},
                           {"Plain": structure(Tags="TagList"), **TAG_SHAPES})}
    models["svc"]["metadata"]["uid"] = "svc-2020-01-01"
    write_models(tmp_path, models)
    tagging = {"svc:CreatePlain": [], "svc:CreateListed": ["svc:TagResource"]}

    def asked(operation):
        return {"operation": operation, "parameter": "Tags", "question": "needs", "uid": "svc-2020-01-01"}

    # Whatever the reference lists, so the question stays the same once the answer joins the operation's actions.
    assert r.requests_for(tagging, {"svc": ["svc"]}, tmp_path) == [asked("svc:CreateListed"), asked("svc:CreatePlain")]
    corrections.setattr(r, "STATED_TAGGING_NAMESPACES", ())
    assert r.requests_for(tagging, {"svc": ["svc"]}, tmp_path) == []


def test_an_operation_listed_with_no_tagging_action_needs_the_ones_of_its_namespace_its_api_reference_names(
        corrections, tmp_path):
    documents = [reference("svc", {"CreatePlain": [], "CreateListed": ["svc:TagResource"]},
                           tagging={"TagResource": [], "TagThing": ["svc:CreateAction"]})]
    upstream = {"svc:CreatePlain": {"tagging": [], "createAction": False, "requestTags": True, "clients": ["svc"]},
                "svc:CreateListed": {"tagging": ["svc:TagResource"], "createAction": False, "requestTags": False,
                                     "clients": ["svc"]}}
    descriptions(corrections, tmp_path, needs={"svc:CreatePlain": ("Tags", ["svc:TagThing", "other:TagResource"]),
                                               "svc:CreateListed": ("Tags", ["svc:TagThing"])})
    found = r.with_stated_tagging(upstream, documents)
    # Another namespace's action is for what a request of that namespace creates; the reference's own list stands.
    assert found["svc:CreatePlain"] == {"tagging": ["svc:TagThing"], "createAction": True, "requestTags": True,
                                        "clients": ["svc"]}
    assert found["svc:CreateListed"] == upstream["svc:CreateListed"]
    assert r.stated_tagging_problems(documents, upstream) == []


def test_a_stated_tagging_action_the_reference_does_not_list_as_only_tagging_fails(corrections, tmp_path):
    documents = [reference("svc", {"CreatePlain": []})]
    upstream = {"svc:CreatePlain": {"tagging": [], "createAction": False, "requestTags": True, "clients": ["svc"]}}
    descriptions(corrections, tmp_path, needs={"svc:CreatePlain": ("Tags", ["svc:CreatePlain"]),
                                               "svc:Gone": ("Tags", ["svc:TagResource"])})
    assert r.stated_tagging_problems(documents, upstream) == [
        "tag-member-descriptions.json gives svc:CreatePlain svc:CreatePlain, which the reference does not list as an "
        "action that only tags",
        "tag-member-descriptions.json gives svc:Gone a tagging action, while the reference lists no tagging action for "
        "it nor gives its own action the request's tags"]


def test_an_operation_its_user_guide_says_needs_a_tagging_action_needs_the_one_named_that_only_tags(
        corrections, monkeypatch, tmp_path):
    # S3's page on tagging access points: "To allow tagging during the CreateAccessPoint API operation, you must create
    # a policy that includes both the s3:TagResource and s3:CreateAccessPoint actions".
    source = tmp_path / "svc-guide.json"
    source.write_text(json.dumps({"tagOnCreate": [{"sentence": "To allow tagging during the CreatePlain API operation",
                                                   "operation": "CreatePlain",
                                                   "actions": ["svc:TagResource", "svc:CreatePlain"]}]}),
                      encoding="utf-8")
    monkeypatch.setattr(r, "GUIDE_TAGGING_FETCHERS", {"svc": SimpleNamespace(OUTPUT=source)})
    documents = [reference("svc", {"CreatePlain": [], "CreateOther": []})]
    upstream = {"svc:CreatePlain": {"tagging": [], "createAction": False, "requestTags": True, "clients": ["svc"]},
                "svc:CreateOther": {"tagging": [], "createAction": False, "requestTags": True, "clients": ["svc"]}}
    found = r.with_stated_tagging(upstream, documents)
    assert found["svc:CreatePlain"]["tagging"] == ["svc:TagResource"]
    assert found["svc:CreateOther"] == upstream["svc:CreateOther"]
    assert r.stated_tagging_problems(documents, upstream) == []
    # A sentence for an operation the reference does not list needing a tagging action is a problem.
    assert r.stated_tagging_problems(documents, {"svc:CreateOther": upstream["svc:CreateOther"]}) == [
        "svc-guide.json says 'To allow tagging during the CreatePlain API operation', while the reference lists no "
        "svc:CreatePlain needing a tagging action, or no action it names as one that only tags"]


def test_s3s_create_access_point_needs_s3_tag_resource_for_its_tags():
    document = json.loads(r.OUTPUT.read_text(encoding="utf-8"))
    assert document["operations"]["s3:CreateAccessPoint"]["tagging"] == ["s3:TagResource"]


TYPED_KEYS = ["svc:RequestThingTag/<key>", "svc:RequestThingTagKeys"]
TYPED_NAMES = {"tag": "svc:RequestThingTag/", "keys": "svc:RequestThingTagKeys"}
TYPED_PAIRS = {"svc": {"key": "svc:RequestThingTag/<key>", **TYPED_NAMES}}


def test_the_s3_user_guide_gives_s3_its_request_tag_keys():
    r.typed_request_tag_pairs.cache_clear()
    assert r.typed_request_tag_pairs() == {"s3": {"key": "s3:RequestObjectTag/<key>", "tag": "s3:RequestObjectTag/",
                                                  "keys": "s3:RequestObjectTagKeys"}}


def test_a_vendored_source_giving_no_pair_of_one_namespace_is_refused(corrections, tmp_path):
    class Fetcher:
        OUTPUT = tmp_path / "tags.json"
    corrections.setattr(r, "TYPED_REQUEST_TAG_FETCHERS", (Fetcher,))
    for keys in ([{"key": "svc:RequestThingTag/<key>", "holds": "requestTags"}],
                 [{"key": "svc:RequestThingTag/<key>", "holds": "requestTags"},
                  {"key": "other:RequestThingTagKeys", "holds": "requestTagKeys"}]):
        Fetcher.OUTPUT.write_text(json.dumps({"keys": keys}), encoding="utf-8")
        r.typed_request_tag_pairs.cache_clear()
        with pytest.raises(ValueError, match="gives no key for each tag a request adds"):
            r.typed_request_tag_pairs()


def test_actions_taking_the_request_s_tags_under_keys_named_after_a_type_are_read_under_them(corrections):
    corrections.setattr(r, "typed_request_tag_pairs", lambda: TYPED_PAIRS)
    documents = [reference("svc", {"PutThing": ["svc:TagThing"], "TagThing": [], "GetThing": []},
                           tagging={"TagThing": TYPED_KEYS}, keys={"PutThing": TYPED_KEYS,
                                                                   "GetThing": ["svc:RequestThingTag/<key>"]})]
    found = r.tag_on_create_operations(documents)
    assert found["svc:PutThing"] == {"tagging": ["svc:TagThing"], "createAction": False, "requestTags": True,
                                     "clients": ["svc"], "requestTagNames": TYPED_NAMES}
    # A tagging operation's own action takes them too; a key without its list of keys is not the pair.
    assert found["svc:TagThing"] == {"tagging": [], "createAction": False, "requestTags": True, "clients": ["svc"],
                                     "requestTagNames": TYPED_NAMES}
    assert "svc:GetThing" not in found
    # Not granted, the keys are not read.
    corrections.setattr(r, "typed_request_tag_pairs", lambda: {})
    assert r.tag_on_create_operations(documents)["svc:PutThing"] == {
        "tagging": ["svc:TagThing"], "createAction": False, "requestTags": False, "clients": ["svc"]}


def test_actions_taking_the_request_s_tags_under_different_keys_fail(corrections):
    corrections.setattr(r, "typed_request_tag_pairs", lambda: TYPED_PAIRS)
    documents = [reference("svc", {"PutThing": ["svc:TagThing"]}, tagging={"TagThing": TYPED_KEYS},
                           keys={"PutThing": ["aws:RequestTag/${TagKey}", "aws:TagKeys"]})]
    with pytest.raises(ValueError, match="svc:PutThing: its actions take the request's tags under different keys"):
        r.tag_on_create_operations(documents)
    # One action taking both is two readings too: the table checks the tags under one pair of keys.
    documents = [reference("svc", {"PutThing": []}, keys={"PutThing": TYPED_KEYS + ["aws:RequestTag/${TagKey}",
                                                                                     "aws:TagKeys"]})]
    with pytest.raises(ValueError, match="svc:PutThing: its actions take the request's tags under different keys"):
        r.tag_on_create_operations(documents)


def header_model(documentation: str, directive: list[str] | None = None) -> dict:
    """A REST-XML model whose PutThing sends `Tagging` in a header, documented as `documentation`, and a directive."""
    members = {"Tagging": {"shape": "TagHeader", "location": "header", "locationName": "x-amz-tagging",
                           "documentation": documentation},
               "Other": {"shape": "TagHeader", "location": "header", "locationName": "x-amz-other",
                         "documentation": "<p>The tag-set for the thing.</p>"}}
    shapes = {"In": {"type": "structure", "members": members}, "TagHeader": {"type": "string"}}
    if directive is not None:
        members["Directive"] = {"shape": "Directive", "location": "header", "locationName": "x-amz-directive"}
        shapes["Directive"] = {"type": "string", "enum": directive}
    return model({"PutThing": "In"}, shapes, protocol="rest-xml")


ENCODED = "<p>The tag-set for the thing. The tag-set must be encoded as URL Query parameters.</p>"
APPLIED = ("<p>This value must be used in conjunction with the <code>x-amz-directive</code> if you choose "
           "<code>REPLACE</code> for the <code>x-amz-directive</code>.</p>")


def test_a_header_member_documented_as_a_query_string_tag_set_is_read_from_its_header(corrections):
    header = {"member": "Tagging", "header": "x-amz-tagging", "encoding": "query"}
    assert r.header_tag_members(header_model(ENCODED), "PutThing") == [header]
    assert r.header_tag_members(header_model(ENCODED + APPLIED, ["COPY", "REPLACE"]), "PutThing") == [
        {**header, "when": {"header": "x-amz-directive", "is": "REPLACE"}}]
    with pytest.raises(ValueError, match="applies Tagging only when x-amz-directive is REPLACE, which no header "
                                         "member of the request takes"):
        r.header_tag_members(header_model(ENCODED + APPLIED, ["COPY"]), "PutThing")
    upstream = {"tagging": ["svc:TagThing"], "createAction": False, "requestTags": True,
                "requestTagNames": TYPED_NAMES}
    # Read in any namespace whose documentation says so, and in none whose documentation does not.
    assert r.entry_for("svc:PutThing", upstream, {"svc": header_model(ENCODED)}) == {
        "tagging": ["svc:TagThing"], "requestTags": True, "requestTagNames": TYPED_NAMES, "tags": [header]}
    assert r.entry_for("svc:PutThing", upstream, {"svc": header_model("<p>The tag-set for the thing.</p>")}) == {
        "tagging": ["svc:TagThing"], "requestTags": True, "requestTagNames": TYPED_NAMES, "notRead": r.NO_TAGS}



def test_a_header_tag_set_is_read_in_each_of_the_words_aws_documents_it_with():
    # IoT's CreateTopicRule documents its `tags` header as a query string in other words than S3's, its `&` escaped.
    iot = ("<p>Metadata which can be used to manage the topic rule.</p> <note> <p>For URI Request parameters use "
           "format: ...key1=value1&amp;key2=value2...</p> </note>")
    header = {"member": "Tagging", "header": "x-amz-tagging", "encoding": "query"}
    assert r.header_tag_members(header_model(iot), "PutThing") == [header]
    assert r.header_tag_members(header_model(iot), "PutThing", (r.HEADER_TAG_WORDINGS[0],)) == []
    assert r.header_tag_members(header_model(ENCODED), "PutThing", (r.HEADER_TAG_WORDINGS[1],)) == []

def test_s3_s_tag_set_is_a_bare_tag_name():
    assert not r.named_otherwise("TagSet[Tag]")
    assert r.named_otherwise("AllowedTagSet[Tag]")


def test_a_document_reads_typed_keys_only_where_their_namespace_is_granted(corrections):
    corrections.setattr(r, "typed_request_tag_pairs", lambda: TYPED_PAIRS)
    document = good_document()
    document["operations"]["svc:F"] = {"tagging": ["svc:TagThing"], "requestTags": True,
                                       "requestTagNames": dict(TYPED_NAMES),
                                       "tags": [{"member": "Tagging", "header": "x-amz-tagging", "encoding": "query",
                                                 "when": {"header": "x-amz-directive", "is": "REPLACE"}}]}
    assert r.validate(document) == []
    document["operations"]["svc:F"]["requestTagNames"]["keys"] = "svc:RequestOtherTagKeys"
    assert any("svc:F reads the request's tags under" in p for p in r.validate(document))
    # Present, the names are a pair, never null, and only for an operation whose own action takes the tags.
    document["operations"]["svc:F"]["requestTagNames"] = None
    assert any("svc:F reads the request's tags under None" in p for p in r.validate(document))
    document["operations"]["svc:F"]["requestTagNames"] = {"tag": 1, "keys": 2}
    assert any("svc:F reads the request's tags under" in p for p in r.validate(document))
    document["operations"]["svc:F"]["requestTagNames"] = dict(TYPED_NAMES)
    del document["operations"]["svc:F"]["requestTags"]
    assert any("while its own action takes no request tags" in p for p in r.validate(document))
    document["operations"]["svc:F"]["requestTags"] = True
    document["operations"]["svc:F"]["tags"][0]["encoding"] = "json"
    assert any("no header holding a tag set" in p for p in r.validate(document))
    document["operations"]["svc:F"]["tags"][0]["encoding"] = "query"
    corrections.setattr(r, "typed_request_tag_pairs", lambda: {})
    problems = r.validate(document)
    assert any("svc:F reads the request's tags under" in p for p in problems), problems


def test_verify_fails_where_aws_takes_the_request_s_tags_under_other_keys():
    document = good_document()
    upstream = {operation: {"tagging": r.all_tagging(entry), "createAction": entry.get("createAction", False),
                            "requestTags": entry.get("requestTags", False), "clients": ["svc"]}
                for operation, entry in document["operations"].items()}
    assert r.verify_against(document, upstream) == ([], [])
    upstream["svc:E"]["requestTagNames"] = TYPED_NAMES
    untrue, _added = r.verify_against(document, upstream)
    assert untrue == ["AWS's actions for svc:E take the request's tags under "
                      f"{TYPED_NAMES}, not aws:RequestTag and aws:TagKeys"]


# --------------------------------------------------------------------------- #
# The whole document
# --------------------------------------------------------------------------- #
def write_models(root, models: dict[str, dict]):
    for name, value in models.items():
        directory = root / name / "2020-01-01"
        directory.mkdir(parents=True)
        (directory / "service-2.json").write_text(json.dumps(value), encoding="utf-8")


def test_a_built_document_validates_and_matches_botocore(corrections, tmp_path):
    write_models(tmp_path, SIMPLE)
    document = r.build([reference("svc", {"CreateThing": ["svc:TagResource"]}),
                        reference("elsewhere", {"Op": ["elsewhere:TagResource"]})], "test", tmp_path, "botocore test")
    assert r.validate(document) == []
    assert r.derive(document, tmp_path) == []
    assert document["namespaces"] == {"svc": ["svc"]}
    assert document["otherNamespaces"] == ["elsewhere"]
    assert json.loads(r.render(document)) == document


def test_a_hand_edited_member_does_not_match_botocore(corrections, tmp_path):
    write_models(tmp_path, SIMPLE)
    document = r.build([reference("svc", {"CreateThing": ["svc:TagResource"]})], "test", tmp_path, "botocore test")
    document["operations"]["svc:CreateThing"]["tags"].append({"member": "Other{}"})
    assert r.validate(document) == []
    assert len(r.derive(document, tmp_path)) == 1


def test_a_stale_not_read_verdict_does_not_match_botocore(corrections, tmp_path):
    write_models(tmp_path, SIMPLE)
    document = r.build([reference("svc", {"CreateThing": ["svc:TagResource"]})], "test", tmp_path, "botocore test")
    document["operations"]["svc:CreateThing"] = {
        "tagging": ["svc:TagResource"], "notRead": r.NO_TAGS}
    assert r.validate(document) == []
    assert len(r.derive(document, tmp_path)) == 1


def test_descriptions_fetched_for_other_members_than_the_file_asks_about_fail(corrections, tmp_path):
    write_models(tmp_path, SIMPLE)
    descriptions(corrections, tmp_path, requests=[{"operation": "svc:Gone", "parameter": "Tags",
                                                   "question": "eitherOf"}])
    with pytest.raises(ValueError, match="still holds what the API reference says of svc:Gone's Tags"):
        r.build([reference("svc", {"CreateThing": ["svc:TagResource"]})], "test", tmp_path, "botocore test")


def test_descriptions_read_on_a_page_the_model_no_longer_links_fail():
    """A model whose uid changes moves its operations to other API reference pages, so descriptions read on the old
    page no longer answer for them."""
    def asked(uid):
        return {"operation": "svc:CreateThing", "parameter": "ResourceTags", "question": "attaches", "uid": uid}

    def fetched(uid):
        return {"operation": "svc:CreateThing", "parameter": "ResourceTags", "question": "attaches",
                "page": r.fetch_tag_member_descriptions.page_for("svc:CreateThing", uid)}

    with pytest.MonkeyPatch.context() as patch, __import__("tempfile").TemporaryDirectory() as directory:
        descriptions(patch, __import__("pathlib").Path(directory), requests=[fetched("svc-2020-01-01")])
        assert r.description_problems([asked("svc-2020-01-01")]) == []
        assert r.description_problems([asked("svc-2021-01-01")]) == [
            "tag-member-descriptions.json still holds what the API reference says of svc:CreateThing's ResourceTags "
            "(attaches) on https://docs.aws.amazon.com/goto/WebAPI/svc-2020-01-01/CreateThing: run "
            "tools/aws/fetch_tag_member_descriptions.py",
            "tag-member-descriptions.json lacks what the API reference says of svc:CreateThing's ResourceTags "
            "(attaches) on https://docs.aws.amazon.com/goto/WebAPI/svc-2021-01-01/CreateThing: run "
            "tools/aws/fetch_tag_member_descriptions.py"]


def vendored_inputs(monkeypatch, tmp_path, failure: Exception | None):
    """Both inputs read for every namespace, the descriptions' fetcher failing with `failure`."""
    class Failing:
        @staticmethod
        def fetch_all():
            return ()

        @staticmethod
        def stale(source):
            if failure is not None:
                raise failure
            return False

    class Unchanged:
        @staticmethod
        def fetch_all():
            return ()

        @staticmethod
        def stale(source):
            return False

    for name, fetcher, attribute in (("tag-member-descriptions.json", Failing, "TAG_MEMBER_DESCRIPTIONS"),
                                     ("query-member-names.json", Unchanged, "QUERY_NAMES")):
        path = tmp_path / name
        path.write_text(json.dumps({"_source": {"fetcher": f"tools/aws/fetch_{name[:-5]}.py"}}), encoding="utf-8")
        monkeypatch.setattr(r, attribute, path)
    monkeypatch.setattr(r, "fetch_tag_member_descriptions", Failing)
    monkeypatch.setattr(r, "fetch_query_member_names", Unchanged)


def test_verify_reports_wording_the_fetcher_does_not_know_as_drift(monkeypatch, tmp_path):
    vendored_inputs(monkeypatch, tmp_path, None)
    assert r.verify_vendored_inputs() == []
    vendored_inputs(monkeypatch, tmp_path, ValueError("says neither"))
    assert r.verify_vendored_inputs() == [
        "what tag-member-descriptions.json was copied from no longer reads as it did (says neither): run "
        "tools/aws/fetch_tag-member-descriptions.py"]


def test_verify_reports_a_source_it_cannot_reach_as_an_outage(monkeypatch, tmp_path):
    vendored_inputs(monkeypatch, tmp_path, OSError("404"))
    with pytest.raises(OSError, match="could not read what tag-member-descriptions.json was copied from"):
        r.verify_vendored_inputs()


def good_document() -> dict:
    return {"namespaces": {"svc": ["svc"]}, "operations": {
        "svc:A": {"tagging": ["svc:CreateTags"], "createAction": True, "requestTags": True,
                  "tags": [{"member": "TagSpecification[item].Tag[item]", "key": "Key", "value": "Value"}]},
        "svc:B": {"tagging": ["svc:TagResource", "svc:TagThing"], "notRead": r.NOT_IN_BOTOCORE},
        "svc:C": {"tagging": ["svc:TagResource"], "notRead": "no member of the request carries tags"},
        "svc:D": {"tagging": ["svc:TagResource"], "tags": [{"member": "tags{}", "query": "Tag{}"}]},
        "svc:E": {"tagging": [], "requestTags": True, "tags": [{"member": "Tags[]", "key": "Key", "value": "Value"}]}}}


def test_a_well_formed_document_validates(corrections):
    assert r.validate(good_document()) == []
    document = good_document()
    document["operations"]["svc:A"]["tags"][0].update(queryNumbering={"flattened": True},
                                                      modelPath="TagSpecifications[item].Tags[item]")
    document["operations"]["svc:D"]["tags"][0]["queryNumbering"] = {"flattened": True, "key": "Key", "value": "Value"}
    assert r.validate(document) == []
    document = good_document()
    document["resourceArns"] = {"svc": {"thing": "arn:${Partition}:svc:${Region}:${Account}:thing/*"}}
    document["operations"]["svc:A"]["tags"][0]["resourceType"] = "ResourceType"
    assert r.validate(document) == []


def typed(document: dict) -> dict:
    document["operations"]["svc:A"]["tags"][0]["resourceType"] = "ResourceType"
    document["resourceArns"] = {"svc": {"thing": "arn:${Partition}:svc:${Region}:${Account}:thing/*"}}
    return document


@pytest.mark.parametrize("change, problem", [
    (lambda d: d["operations"]["svc:A"].update(notRead="x"), "or is both"),
    (lambda d: d["operations"]["svc:A"]["tags"][0].update(member="TagSpecification..Tag[]"), "no path"),
    (lambda d: d["operations"]["svc:A"]["tags"][0].update(member="TagSpecification[item].Key"), "no path"),
    (lambda d: d["operations"]["svc:A"]["tags"][0].pop("value"), "names no key and value"),
    (lambda d: d["operations"]["svc:D"]["tags"][0].update(key="Key", value="Value"), "names a key and value"),
    (lambda d: d["operations"]["svc:D"]["tags"][0].update(query="Tag[]"), "Query protocol"),
    (lambda d: d["operations"]["svc:A"].update(createAction=False), "unknown field"),
    (lambda d: d["operations"]["svc:A"].update(requestTags=False), "unknown field"),
    (lambda d: d["operations"]["svc:A"].update(tagging=["svc:CreateTags", "svc:TagResource"]), "not one tagging"),
    (lambda d: d["operations"]["svc:C"].update(tagging=[]), "its own action takes no tags of the request"),
    (lambda d: d["operations"]["svc:E"].pop("requestTags"), "its own action takes no tags of the request"),
    (lambda d: d["operations"]["svc:C"].update(tagging="svc:TagResource"), "no usable tagging"),
    (lambda d: d["operations"].update({"other:E": {"tagging": ["other:TagResource"], "notRead": "x"}}),
     "namespace the file reads"),
    (lambda d: d["operations"]["svc:D"]["tags"][0].update(resourceType="ResourceType"), "no list of tag specifications"),
    (lambda d: typed(d).pop("resourceArns"), "resourceArns has no resource types of svc"),
    (lambda d: typed(d)["resourceArns"]["svc"].update(thing="*"), "resourceArns is not an ARN"),
    (lambda d: typed(d)["resourceArns"].update(other={"thing": "arn:${Partition}:other:::thing/*"}),
     "resourceArns is not an ARN"),
    (lambda d: d["operations"]["svc:D"]["tags"][0].update(queryNumbering={"flattened": True}), "numbered in the Query"),
    (lambda d: d["operations"]["svc:D"]["tags"][0].update(queryNumbering={"flattened": "yes", "key": "K",
                                                                          "value": "V"}), "numbered in the Query"),
    (lambda d: d["operations"]["svc:E"]["tags"][0].update(queryNumbering={"flattened": True, "key": "K",
                                                                          "value": "V"}), "numbered in the Query"),
    (lambda d: d["operations"]["svc:E"]["tags"][0].update(modelPath="tags[]"), "in the model"),
    (lambda d: d["operations"]["svc:E"]["tags"][0].update(modelPath="Tags{}"), "in the model"),
    (lambda d: d["operations"]["svc:A"]["tags"][0].update(modelPath="TagSpecifications[item]"), "in the model"),
])
def test_a_malformed_document_is_rejected(change, problem):
    document = good_document()
    change(document)
    assert any(problem in p for p in r.validate(document)), r.validate(document)


def with_tag_keys(*lists: dict, **fields) -> dict:
    """The good document with svc:F reading `lists`, its fields as `fields` give them, one given as None left out."""
    document = good_document()
    entry = {"tagging": [], "requestTags": True, "tagKeys": list(lists), **fields}
    document["operations"]["svc:F"] = {key: value for key, value in entry.items() if value is not None}
    return document


def test_a_document_reading_lists_of_tag_keys_validates(corrections):
    assert r.validate(with_tag_keys({"member": "TagKeys[]", "query": "TagKey[]"},
                                    {"member": "tagKeys[]", "location": "querystring"})) == []
    # Beside the tags it adds.
    assert r.validate(with_tag_keys({"member": "TagsToRemove[]"},
                                    tags=[{"member": "TagsToAdd[]", "key": "Key", "value": "Value"}])) == []


@pytest.mark.parametrize("document, problem", [
    (with_tag_keys({"member": "TagKeys[]"}, requestTags=None), "its own action takes no tags of the request"),
    (with_tag_keys({"member": "TagKeys[]"}, tagging=["svc:TagResource"], requestTags=None),
     "though its own action takes no tags of the request"),
    (with_tag_keys({"member": "TagKeys"}), "no path to a top-level list of tag keys"),
    (with_tag_keys({"member": "Specs[].TagKeys[]"}), "no path to a top-level list of tag keys"),
    (with_tag_keys({"member": "TagKeys{}"}), "no path to a top-level list of tag keys"),
    (with_tag_keys({"member": "TagKeys[]", "query": "TagKey{}"}), "in the Query protocol"),
    (with_tag_keys({"member": "TagKeys[]", "location": "header"}), "which this file does not read"),
    (with_tag_keys({"member": "TagKeys[]", "value": "Value"}), "unknown field"),
    (with_tag_keys({"member": "Tags[]", "key": "Key Name"}), "each a structure's"),
    (with_tag_keys(), "reads no list of tag keys"),
    (with_tag_keys({"member": "TagKeys[]"}, notRead="x"), "or is both"),
])
def test_a_malformed_list_of_tag_keys_is_rejected(document, problem):
    assert any(problem in p for p in r.validate(document)), r.validate(document)


def test_a_document_lets_tags_through_on_either_action_only_where_its_api_reference_says_so(corrections, tmp_path):
    document = good_document()
    document["operations"]["svc:B"] = {"tagging": ["svc:TagResource", "svc:TagThing"], "anyTagging": True,
                                       "tags": [{"member": "Tags[]", "key": "Key", "value": "Value"}]}
    assert ("svc:B is let through on any one of its tagging actions, while its API reference "
            "(tag-member-descriptions.json) does not give them as either of them") in r.validate(document)
    descriptions(corrections, tmp_path, tagging={"svc:B": ("Tags", ["svc:TagResource", "svc:TagThing"])})
    assert r.validate(document) == []
    del document["operations"]["svc:B"]["anyTagging"]
    assert r.validate(document) == ["svc:B is not let through on any one of its tagging actions, while its API "
                                    "reference (tag-member-descriptions.json) gives them as either of them"]


def test_verify_fails_on_a_claim_aws_does_not_make_and_reports_an_added_operation():
    def found(tagging, create_action=False, request_tags=False, clients=("svc",)):
        return {"tagging": tagging, "createAction": create_action, "requestTags": request_tags,
                "clients": list(clients)}

    upstream_operations = {
        "svc:A": found(["svc:CreateTags"], create_action=True),
        "svc:B": found(["svc:TagResource"]),
        "svc:D": found(["svc:TagResource"], create_action=True),
        "svc:E": found([], request_tags=True),
        "svc:F": found(["svc:TagResource"]),
        "elsewhere:E": found(["elsewhere:TagResource"], clients=("elsewhere",))}
    untrue, added = r.verify_against(good_document(), upstream_operations)
    assert len(untrue) == 4 and any("svc:B" in u for u in untrue) and any("svc:C" in u for u in untrue)
    assert any("svc:D" in u and "CreateAction" in u for u in untrue)
    assert any("svc:A" in u and "request's tags" in u for u in untrue)
    # One of a namespace AWS has added since is reported too, unless the file says it leaves the namespace out.
    assert added == ["elsewhere:E", "svc:F"]
    left_out = {**good_document(), "notCovered": {"elsewhere": "not read here yet"}}
    assert r.verify_against(left_out, upstream_operations)[1] == ["svc:F"]


def test_verify_fails_when_aws_gives_a_resource_type_another_arn():
    document = typed(good_document())
    upstream_operations = {operation: {"tagging": entry["tagging"], "createAction": entry.get("createAction", False),
                                       "requestTags": entry.get("requestTags", False), "clients": ["svc"]}
                           for operation, entry in document["operations"].items()}
    assert r.verify_against(document, upstream_operations, {"svc": dict(document["resourceArns"]["svc"])}) == ([], [])
    untrue, _ = r.verify_against(document, upstream_operations,
                                 {"svc": {"thing": "arn:${Partition}:svc:${Region}:${Account}:thing:*"}})
    assert untrue == ["AWS no longer gives svc's thing the ARN the file does"]


def test_verify_fails_when_aws_lists_an_operation_for_a_client_the_file_does_not_read():
    document = good_document()
    untrue, _ = r.verify_against(document, {
        "svc:A": {"tagging": ["svc:CreateTags"], "createAction": True, "requestTags": True, "clients": ["svc", "svcv2"]},
        "svc:B": {"tagging": ["svc:TagResource", "svc:TagThing"], "createAction": False, "requestTags": False,
                  "clients": ["svc"]},
        "svc:C": {"tagging": ["svc:TagResource"], "createAction": False, "requestTags": False, "clients": ["svc"]},
        "svc:D": {"tagging": ["svc:TagResource"], "createAction": False, "requestTags": False, "clients": ["svc"]},
        "svc:E": {"tagging": [], "createAction": False, "requestTags": True, "clients": ["svc"]}})
    assert untrue == ["AWS lists svc:A for ['svc', 'svcv2'], which the file does not read"]


def test_the_vendored_file_is_well_formed():
    document = json.loads(r.OUTPUT.read_text(encoding="utf-8"))
    assert r.validate(document) == []
    assert r.stale_namespaces(document) == []
    operations = document["operations"]
    assert operations["sqs:CreateQueue"] == {"tagging": ["sqs:TagQueue"], "requestTags": True,
                                             "tags": [{"member": "tags{}", "query": "Tag{}", "queryNumbering": {
                                                 "flattened": True, "key": "Key", "value": "Value"}}]}
    assert operations["kms:CreateKey"]["tags"] == [{"member": "Tags[]", "key": "TagKey", "value": "TagValue"}]
    assert operations["ec2:RunInstances"] == {"tagging": ["ec2:CreateTags"], "createAction": True, "requestTags": True,
                                              "tags": [{"member": "TagSpecification[item].Tag[item]", "key": "Key",
                                                        "value": "Value", "resourceType": "ResourceType",
                                                        "queryNumbering": {"flattened": True},
                                                        "modelPath": "TagSpecifications[item].Tags[item]"}],
                                              "sharedKeys": {"ec2:CreateTags": ["ec2:Region"]}}
    # sts:TagSession takes the transitive tag keys an AssumeRole names, as the reference gives both actions the key.
    assert operations["sts:AssumeRole"]["sharedKeys"] == {
        "sts:TagSession": ["sts:RequestContextProviders", "sts:TransitiveTagKeys"]}
    assert document["resourceArns"]["ec2"]["instance"] == "arn:${Partition}:ec2:${Region}:${Account}:instance/*"
    assert document["resourceArns"]["ec2"]["image"] == "arn:${Partition}:ec2:${Region}::image/*"
    assert operations["budgets:CreateBudget"]["requestTags"] is True
    # A tagging operation and a create the reference lists no tagging action for need none beside their own.
    assert operations["sqs:TagQueue"] == {"tagging": [], "requestTags": True,
                                          "tags": [{"member": "Tags{}", "query": "Tag{}", "queryNumbering": {
                                              "flattened": True, "key": "Key", "value": "Value"}}]}
    assert operations["elasticbeanstalk:CreateApplication"] == {
        "tagging": [], "requestTags": True, "tags": [{"member": "Tags[]", "key": "Key", "value": "Value"}]}
    assert operations["cloudwatch:TagResource"]["tagging"] == []
    # Glue's TagsToAdd, "Tags to add to this resource."
    assert operations["glue:TagResource"]["tags"] == [{"member": "TagsToAdd{}"}]
    # An operation removing tags is read for their keys: SQS's UntagQueue by its Query name, TagKey.N, Lambda's in
    # its query string, and Glue's TagsToRemove, "Tags to remove from this resource."
    assert operations["sqs:UntagQueue"] == {"tagging": [], "requestTags": True,
                                            "tagKeys": [{"member": "TagKeys[]", "query": "TagKey[]",
                                                         "queryNumbering": {"flattened": True}}]}
    assert operations["lambda:UntagResource"]["tagKeys"] == [{"member": "tagKeys[]", "location": "querystring"}]
    assert operations["glue:UntagResource"]["tagKeys"] == [{"member": "TagsToRemove[]"}]
    assert operations["iam:UntagRole"]["tagKeys"] == [{"member": "TagKeys[]"}]
    assert operations["elasticbeanstalk:UpdateTagsForResource"] == {
        "tagging": [], "requestTags": True, "tags": [{"member": "TagsToAdd[]", "key": "Key", "value": "Value"}],
        "tagKeys": [{"member": "TagsToRemove[]"}]}
    assert operations["ecs:CreateGateway"]["tags"] == [
        {"member": "tags[]", "key": "key", "value": "value"}]
    assert operations["rds:CreateDBCapacityReservation"]["tags"] == [
        {"member": "Tags[Tag]", "key": "Key", "value": "Value"}]
    assert operations["network-firewall:CreateFirewallPolicyV2"]["tags"] == [{"member": "Tags[]", "key": "Key", "value": "Value"}]
    assert operations["ec2:RequestSpotFleet"]["notRead"] == r.NESTED_TAGS
    # The opensearch client's CreateDomain, which the reference does not list, as es's CreateElasticsearchDomain.
    assert document["namespaces"]["es"] == ["es", "opensearch"]
    for operation in ("es:CreateDomain", "es:CreateElasticsearchDomain"):
        assert operations[operation] == {"tagging": ["es:AddTags"], "requestTags": True,
                                         "tags": [{"member": "TagList[]", "key": "Key", "value": "Value"}]}
    # "To assign tags when you create a log group, you must have either the logs:TagResource or logs:TagLogGroup
    # permission."
    assert operations["logs:CreateLogGroup"] == {"tagging": ["logs:TagResource", "logs:TagLogGroup"],
                                                 "requestTags": True, "anyTagging": True,
                                                 "tags": [{"member": "tags{}"}]}
    # A security profile's AllowedAccessControlTags are "The list of tags that a security profile uses to restrict
    # access to resources", and an IPAM pool's AllocationResourceTag "Tags that are required for resources that use
    # CIDRs from this IPAM pool": neither is the tags of what the operation makes.
    assert operations["connect:CreateSecurityProfile"]["tags"] == [{"member": "Tags{}"}]
    assert [member["member"] for member in operations["ec2:CreateIpamPool"]["tags"]] == [
        "TagSpecification[item].Tag[item]"]
    # Named otherwise, and the tags of what the operation makes: "The tags to assign to the backup plan."
    assert operations["backup:CreateBackupPlan"]["tags"] == [{"member": "BackupPlanTags{}"}]
    # The Aurora User Guide: "To add tags when you create a data group, grant rds:AddTagsToResource and
    # rds:AddTagsToDataGroup on *".
    assert operations["rds:CreateDataGroup"]["tagging"] == ["rds:AddTagsToDataGroup", "rds:AddTagsToResource"]
    assert operations["rds:CreateDataGroup"]["anyResource"] is True
    assert operations["rds:CreateDataGroup"]["tags"] == [{"member": "Tags[Tag]", "key": "Key", "value": "Value"}]


def test_cloudfront_xml_emits_wrapped_tags_in_operation_entry(corrections):
    m = model({"CreateKeyValueStore": "In"}, {
        "In": structure(Tags="Tags"),
        "Tags": structure(Items="XmlTags"),
        "XmlTags": {"type": "list", "member": {"shape": "Tag", "locationName": "Tag"}},
        **TAG_SHAPES,
    }, protocol="rest-xml")
    m["metadata"]["endpointPrefix"] = "cloudfront"
    emitted = r.entry_for("cloudfront:CreateKeyValueStore", {
        "tagging": ["cloudfront:TagResource"], "createAction": False, "requestTags": True,
    }, {"cloudfront": m})
    assert emitted == {"tagging": ["cloudfront:TagResource"], "requestTags": True,
                       "tags": [{"member": "Tags.Items[Tag]", "key": "Key", "value": "Value"}]}


def test_a_query_member_is_given_how_the_serializer_numbers_it_where_an_sdk_does_not_by_default():
    """A flattened member, or a map whose entries name their key and value otherwise, carries `queryNumbering`; EC2's
    serializer numbers every list right under its name; a member numbered as by default carries none."""
    member = {"member": "tags{}", "query": "Tag{}"}
    assert r.with_query_numbering(member, {"flattened": True, "key": "Key", "value": "Value"}) == {
        **member, "queryNumbering": {"flattened": True, "key": "Key", "value": "Value"}}
    assert r.with_query_numbering(member, {"flattened": False, "key": "key", "value": "value"}) == member
    assert r.with_query_numbering(member, None) == member
    assert r.with_query_numbering({"member": "TagKeys[]"}, {"flattened": True}) == {
        "member": "TagKeys[]", "queryNumbering": {"flattened": True}}
    with pytest.raises(ValueError, match="top-level list or map"):
        r.with_query_numbering({"member": "Specs[].Tags[]"}, {"flattened": True})
    assert r.with_ec2_numbering({"member": "TagSpecification[item].Tag[item]"}) == {
        "member": "TagSpecification[item].Tag[item]", "queryNumbering": {"flattened": True}}
    with pytest.raises(ValueError, match="numbers a map"):
        r.with_ec2_numbering({"member": "Tags{}"})


def test_a_member_named_otherwise_in_the_model_carries_its_model_path_unless_only_its_case_differs():
    assert r.with_model_path({"member": "Tag[]"}, "Tags[]") == {"member": "Tag[]", "modelPath": "Tags[]"}
    assert r.with_model_path({"member": "tags[]"}, "Tags[]") == {"member": "tags[]"}


# --------------------------------------------------------------------------- #
# The actions a create's tags need as its namespace's tagging operation needs them
# --------------------------------------------------------------------------- #

def routed_model(api_version: str, routes: dict[str, tuple[str, str]], shapes: dict[str, dict]) -> dict:
    """A rest-json botocore model whose operations each take their input shape at their method."""
    return {"metadata": {"protocol": "rest-json", "apiVersion": api_version},
            "operations": {name: {"http": {"method": method, "requestUri": "/"}, "input": {"shape": shape}}
                           for name, (method, shape) in routes.items()},
            "shapes": {"String": {"type": "string"}, **shapes}}


V1_TAGS = {"MapOfString": {"type": "map", "key": {"shape": "String"}, "value": {"shape": "String"}},
           "CreateStageRequest": structure(stageName="String", tags="MapOfString"),
           "TagResourceRequest": structure(tags="MapOfString")}
MODELS = {"svc": routed_model("2015-07-09", {"CreateStage": ("POST", "CreateStageRequest"),
                                             "TagResource": ("PUT", "TagResourceRequest")}, V1_TAGS),
          "svcv2": routed_model("2018-11-29", {"CreateStage": ("POST", "CreateStageRequest"),
                                               "TagResource": ("POST", "TagResourceRequest")}, V1_TAGS)}
LISTED = {"svc:CreateStage": {"svc:POST", "svc:PUT"}, "svc:TagResource": {"svc:POST", "svc:PUT", "svc:PATCH"}}


def test_a_create_s_tags_need_the_method_its_api_s_tagging_operation_is_authorized_as():
    assert r.tagged_through("svc:CreateStage", MODELS, lambda operation: LISTED.get(operation, set())) == [
        {"action": "svc:PUT", "operation": "svc:TagResource", "apis": ["rest-json/2015-07-09"], "endpoints": ["svc"]}]


@pytest.mark.parametrize("listed", [
    # The reference lists the tagging operation's method for neither, or for one of them alone.
    {},
    {"svc:CreateStage": {"svc:POST", "svc:PUT"}},
    {"svc:TagResource": {"svc:PUT"}},
])
def test_a_create_s_tags_need_no_more_where_the_reference_does_not_list_the_method_for_both(listed):
    assert r.tagged_through("svc:CreateStage", MODELS, lambda operation: listed.get(operation, set())) == []


def test_a_create_without_tags_or_of_the_tagging_method_needs_no_more_for_its_tags():
    untagged = {"svc": routed_model("2015-07-09", {"CreateStage": ("POST", "Untagged"),
                                                   "TagResource": ("PUT", "TagResourceRequest")},
                                    {**V1_TAGS, "Untagged": structure(stageName="String")})}
    assert r.tagged_through("svc:CreateStage", untagged, lambda operation: LISTED.get(operation, set())) == []
    put = {"svc": routed_model("2015-07-09", {"CreateStage": ("PUT", "CreateStageRequest"),
                                              "TagResource": ("PUT", "TagResourceRequest")}, V1_TAGS)}
    assert r.tagged_through("svc:CreateStage", put, lambda operation: LISTED.get(operation, set())) == []


def test_the_listed_actions_are_those_of_the_namespace_the_reference_lists_beside_each_operation():
    document = reference("svc", {"CreateStage": ["svc:POST", "svc:PUT", "other:Get"]})
    assert r.listed_actions([document]) == {"svc:CreateStage": {"svc:CreateStage", "svc:POST", "svc:PUT"}}


THROUGH = [{"action": "svc:PUT", "operation": "svc:TagResource", "apis": ["rest-json/2015-07-09"],
            "endpoints": ["svc"]}]


@pytest.mark.parametrize("through", [
    [],
    {"action": "svc:PUT"},
    # Another namespace's action, or an operation that does not tag.
    [{**THROUGH[0], "action": "other:PUT"}],
    [{**THROUGH[0], "operation": "svc:CreateTags2"}],
    # No APIs, one that is no protocol and version, or out of order.
    [{**THROUGH[0], "apis": []}],
    [{**THROUGH[0], "apis": ["2015-07-09"]}],
    [{**THROUGH[0], "apis": ["rest-json/2018-11-29", "rest-json/2015-07-09"]}],
    # A client the namespace does not list, none, or no list; or no APIs or clients at all.
    [{**THROUGH[0], "endpoints": ["other"]}],
    [{**THROUGH[0], "endpoints": []}],
    [{**THROUGH[0], "endpoints": "svc"}],
    [{"action": "svc:PUT", "operation": "svc:TagResource"}],
])
def test_a_document_s_tagged_through_names_actions_of_the_namespace_s_tagging_operation(corrections, through):
    document = good_document()
    document["operations"]["svc:E"]["taggedThrough"] = THROUGH
    assert r.validate(document) == []
    document["operations"]["svc:E"]["taggedThrough"] = through
    assert any("not the actions of its namespace's tagging operation" in p for p in r.validate(document))


def test_a_document_s_tagged_through_needs_tags_it_reads_and_no_tagging_of_either_kind(corrections):
    document = good_document()
    document["operations"]["svc:C"]["taggedThrough"] = THROUGH
    assert any("svc:C needs" in p for p in r.validate(document))
    document = good_document()
    document["operations"]["svc:D"]["tagging"] = ["svc:TagResource", "svc:TagThing"]
    document["operations"]["svc:D"]["anyTagging"] = True
    document["operations"]["svc:D"]["taggedThrough"] = THROUGH
    assert any("svc:D needs" in p for p in r.validate(document))


def test_verify_fails_where_the_reference_no_longer_lists_an_action_a_create_s_tags_need():
    document = good_document()
    document["operations"]["svc:E"]["taggedThrough"] = THROUGH
    upstream = {operation: {"tagging": r.all_tagging(entry), "createAction": entry.get("createAction", False),
                            "requestTags": entry.get("requestTags", False), "clients": ["svc"]}
                for operation, entry in document["operations"].items()}
    listed = {"svc:E": {"svc:PUT"}, "svc:TagResource": {"svc:PUT"}}
    assert r.verify_against(document, upstream, listed=listed) == ([], [])
    listed["svc:TagResource"] = {"svc:POST"}
    untrue, _added = r.verify_against(document, upstream, listed=listed)
    assert untrue == ["AWS no longer lists svc:PUT for svc:E and for svc:TagResource"]


def test_a_tagging_action_takes_the_keys_of_the_request_the_reference_gives_both_actions():
    documents = [reference("svc", {"AssumeThing": ["svc:TagThing"], "PutPlain": ["svc:TagResource"]},
                           tagging={"TagThing": ["aws:RequestTag/${TagKey}", "aws:TagKeys", "svc:CreateAction",
                                                 "svc:Transitive", "svc:Context/${ContextKey}", "svc:TagOnly",
                                                 "svc:ExistingThingTag/<key>", "svc:ResourceTag/tag-key"],
                                    "TagResource": ["aws:RequestTag/${TagKey}", "aws:TagKeys"]},
                           keys={"AssumeThing": ["aws:RequestTag/${TagKey}", "aws:TagKeys", "svc:CreateAction",
                                                 "svc:Transitive", "svc:Context/${ContextKey}", "svc:OwnOnly",
                                                 "svc:ExistingThingTag/<key>", "svc:ResourceTag/tag-key"],
                                 "PutPlain": ["aws:RequestTag/${TagKey}", "svc:OwnOnly"]})]
    found = r.with_shared_keys(r.tag_on_create_operations(documents), documents)
    # The request's tags, the CreateAction key and a family of keys are the tags' check's own, or no key a request
    # names; a key one action takes alone is not shared.
    assert found["svc:AssumeThing"]["sharedKeys"] == {"svc:TagThing": ["svc:Transitive"]}
    assert "sharedKeys" not in found["svc:PutPlain"]


def test_an_entry_carries_the_shared_keys_and_check_reads_them_back(corrections):
    upstream = {"tagging": ["svc:TagResource"], "createAction": False, "requestTags": False,
                "sharedKeys": {"svc:TagResource": ["svc:Transitive"]}}
    models = {"svc": model({"PutThing": "PutThingRequest"},
                           {"PutThingRequest": structure(Tags="TagList"),
                            "TagList": {"type": "list", "member": {"shape": "Tag"}},
                            "Tag": structure(Key="String", Value="String")})}
    entry = r.entry_for("svc:PutThing", upstream, models)
    assert entry["sharedKeys"] == {"svc:TagResource": ["svc:Transitive"]}


@pytest.mark.parametrize("shared", [
    {},
    {"svc:TagResource": []},
    {"svc:TagResource": ["svc:B", "svc:A"]},
    {"svc:TagResource": ["svc:A", "svc:A"]},
    {"svc:TagResource": ["svc:Context/${ContextKey}"]},
    {"svc:TagResource": ["svc:ExistingThingTag/<key>"]},
    {"svc:TagResource": ["NoNamespace"]},
    {"svc:Other": ["svc:A"]},
    ["svc:A"],
])
def test_a_document_s_shared_keys_are_sorted_keys_for_tagging_actions_it_checks(corrections, shared):
    document = good_document()
    document["operations"]["svc:D"]["sharedKeys"] = {"svc:TagResource": ["svc:A", "svc:B"]}
    assert r.validate(document) == []
    document["operations"]["svc:D"]["sharedKeys"] = shared
    assert any("as sharedKeys" in p for p in r.validate(document))


def test_verify_fails_where_the_reference_gives_a_tagging_action_other_keys_of_the_request():
    document = good_document()
    document["operations"]["svc:D"]["sharedKeys"] = {"svc:TagResource": ["svc:A"]}
    upstream = {operation: {"tagging": r.all_tagging(entry), "createAction": entry.get("createAction", False),
                            "requestTags": entry.get("requestTags", False), "clients": ["svc"],
                            **({"sharedKeys": entry["sharedKeys"]} if "sharedKeys" in entry else {})}
                for operation, entry in document["operations"].items()}
    assert r.verify_against(document, upstream) == ([], [])
    upstream["svc:D"] = {**upstream["svc:D"], "sharedKeys": {"svc:TagResource": ["svc:B"]}}
    untrue, _added = r.verify_against(document, upstream)
    assert untrue == ["AWS gives the tagging actions of svc:D the keys of its request {'svc:TagResource': ['svc:B']}, "
                      "not {'svc:TagResource': ['svc:A']}"]
