"""Tests for regen_iam_request_resources.

Run with: pytest tools/aws -q  (or: make iam-request-resources-test)
"""
from __future__ import annotations

import inspect
import json
import re
from pathlib import Path
from types import SimpleNamespace

import pytest

import regen_iam_request_resources as r

REAL_MADE_BY = r.made_by
REAL_CREATIONS = r.creations
# What the fixtures' operations make, where the generated sources would give it (`made_by`): one named Create<X>
# makes an X, as AWS Tools for PowerShell names `New` the cmdlet of nearly every AWS operation so named; any other is
# listed.
FIXTURE_MADE: dict[str, tuple[str, ...]] = {
    "controltower:EnableControl": ("Control",),
    "ec2:AllocateAddress": ("Address",),
    "svc:EnableControl": ("Control",),
    "svc:ImportCertificate": ("Certificate",),
    "svc:ImportHostKey": ("HostKey",),
    "svc:PutWebhook": ("Webhook",),
    "svc:RunJobFlow": ("JobFlow",),
    "svc:StartConfigurationSession": ("ConfigurationSession",),
}


def fixture_made_by(operation: str) -> tuple[str, ...]:
    if operation in FIXTURE_MADE:
        return FIXTURE_MADE[operation]
    name = operation.split(":", 1)[-1]
    return (name.removeprefix("Create"),) if name.startswith("Create") and name != "Create" else ()


@pytest.fixture(autouse=True)
def _fixture_creations(monkeypatch):
    monkeypatch.setattr(r, "made_by", fixture_made_by)
    monkeypatch.setattr(r, "creations", lambda namespaces, data: {})


FORMATS = {
    "thing": "arn:${Partition}:svc:${Region}:${Account}:thing/${ThingName}",
    "group": "arn:${Partition}:svc:${Region}:${Account}:group/${GroupName}/${GroupId}",
    "pool": "arn:${Partition}:svc:${Region}:${Account}:pool/${PoolId}",
    "catalog": "arn:${Partition}:svc:${Region}:${Account}:catalog",
    "lb": "arn:${Partition}:svc:${Region}:${Account}:loadbalancer/${LoadBalancerName}",
    "lb/app/": "arn:${Partition}:svc:${Region}:${Account}:loadbalancer/app/${LoadBalancerName}/${LoadBalancerId}",
}


def members(*names: str) -> dict[str, str]:
    return {name.rstrip("[]"): name for name in names}


def test_a_member_holding_an_arn_names_any_type_the_action_acts_on():
    assert r.resources_for("svc:DescribeThing", ["thing", "pool"], FORMATS, members("ThingArn", "ResourceArns[]")) == [
        {"types": ["thing", "pool"], "arn": "ResourceArns[]"}, {"types": ["thing", "pool"], "arn": "ThingArn"}]


def test_a_member_fills_a_variable_its_stem_relates_to_and_of_its_kind():
    assert r.resources_for("svc:GetThing", ["thing"], FORMATS, members("ThingName")) == [
        {"type": "thing", "fill": {"ThingName": "ThingName"}}]
    # A name fills a name and leaves an id open; an identifier fills either.
    assert r.resources_for("svc:UpdateGroup", ["group"], FORMATS, members("GroupName")) == [
        {"type": "group", "fill": {"GroupName": "GroupName"}}]
    assert r.resources_for("svc:UpdatePool", ["pool"], FORMATS, members("PoolIdentifier")) == [
        {"type": "pool", "fill": {"PoolId": "PoolIdentifier"}}]
    # A longer name ending with the variable's stem fills it.
    assert r.resources_for("svc:GetThing", ["thing"], FORMATS, members("SpecialThingName")) == [
        {"type": "thing", "fill": {"ThingName": "SpecialThingName"}}]


def test_a_member_naming_the_type_before_the_variable_wins_over_a_bare_one():
    formats = {"snapshot": "arn:${Partition}:svc:${Region}:${Account}:snapshot:${ClusterName}/${SnapshotName}",
               "cluster": FORMATS["thing"].replace("thing/${ThingName}", "cluster:${ClusterName}")}
    # The snapshot's cluster is the one its SnapshotClusterIdentifier names; ClusterIdentifier is the cluster's own.
    assert r.resources_for("svc:RestoreFromClusterSnapshot", ["cluster", "snapshot"], formats,
                           members("ClusterIdentifier", "SnapshotIdentifier", "SnapshotClusterIdentifier")) == [
        {"type": "cluster", "fill": {"ClusterName": "ClusterIdentifier"}},
        {"type": "snapshot", "fill": {"ClusterName": "SnapshotClusterIdentifier", "SnapshotName": "SnapshotIdentifier"}}]
    # The tenant's id is its own, not the bare Id of the invalidation the operation reads.
    assert r.resources_for("svc:GetInvalidationForTenant", ["tenant"],
                           {"tenant": "arn:${Partition}:svc::${Account}:tenant/${Id}"}, members("TenantId", "Id")) == [
        {"type": "tenant", "fill": {"Id": "TenantId"}}]


def test_a_bare_name_fills_the_type_the_operation_is_about_and_no_other():
    assert r.resources_for("svc:CreateThing", ["thing"], FORMATS, members("Name")) == [
        {"type": "thing", "fill": {"ThingName": "Name"}}]
    assert r.resources_for("svc:DescribeGroups", ["group"], FORMATS, members("Names[]")) == [
        {"type": "group", "fill": {"GroupName": "Names[]"}}]
    # StartRun's name is the run's, not the thing's.
    assert r.resources_for("svc:StartRun", ["thing"], FORMATS, members("name")) == []
    # A member holding the type's ARN leaves the bare name to something else.
    assert r.resources_for("svc:CreateThingAlias", ["thing"], FORMATS, members("Name")) == []


def test_a_fixed_format_and_a_creates_own_type_are_named_without_members():
    assert r.resources_for("svc:GetCatalog", ["catalog"], FORMATS, {}) == [{"type": "catalog", "fill": {}}]
    assert r.resources_for("svc:CreatePool", ["pool"], FORMATS, members("Description")) == [{"type": "pool", "fill": {}}]
    # Another type the action lists, which the request does not name, is not checked.
    assert r.resources_for("svc:CreatePool", ["pool", "thing"], FORMATS, members("Description")) == [
        {"type": "pool", "fill": {}}]


def test_a_create_makes_its_own_type_whatever_a_member_holding_the_resources_it_acts_on_names():
    # CreateResourceShare's resourceArns are what the share it makes holds, never the share itself.
    assert r.resources_for("svc:CreatePool", ["pool", "thing"], FORMATS, members("resourceArns[]")) == [
        {"types": ["pool", "thing"], "arn": "resourceArns[]"}, {"type": "pool", "fill": {}}]
    # A member named after the type it makes still holds it, and a non-create makes nothing.
    assert r.resources_for("svc:CreatePool", ["pool"], FORMATS, members("PoolArn")) == [
        {"types": ["pool"], "arn": "PoolArn"}]
    assert r.resources_for("svc:UpdatePool", ["pool"], FORMATS, members("resourceArns[]")) == [
        {"types": ["pool"], "arn": "resourceArns[]"}]


def test_a_creates_bare_name_fills_what_it_makes_only_when_the_type_says_its_a_name_or_an_id():
    # CreateResourceShare's share is `resource-share/${ResourcePath}`, a path RAM mints, which no name fills.
    formats = {"share": "arn:${Partition}:svc:${Region}:${Account}:share/${ResourcePath}", "thing": FORMATS["thing"]}
    assert r.resources_for("svc:CreateShare", ["share", "thing"], formats, members("name", "resourceArns[]")) == [
        {"types": ["share", "thing"], "arn": "resourceArns[]"}, {"type": "share", "fill": {}}]
    # A type whose variable is a name or an id takes the create's bare one.
    named = {"share": "arn:${Partition}:svc:${Region}:${Account}:share/${ShareName}", "thing": FORMATS["thing"]}
    assert r.resources_for("svc:CreateShare", ["share", "thing"], named, members("name", "resourceArns[]")) == [
        {"types": ["share", "thing"], "arn": "resourceArns[]"}, {"type": "share", "fill": {"ShareName": "name"}}]


def test_an_optional_arn_member_of_a_type_without_variables_names_it_when_absent():
    named = [{"types": ["catalog", "thing"], "arn": "CatalogArn"}]
    assert r.with_absent_arn(named, FORMATS, {"CatalogArn"}) == named + [
        {"type": "catalog", "fill": {}, "when": {"CatalogArn": [None]}}]
    # A required member is always there.
    assert r.with_absent_arn(named, FORMATS, set()) == named
    # A format ending in a wildcard (DMS's `cert:*`) names every resource of its type, so a request leaving the member
    # out names none of them.
    wildcard = {"cert": "arn:${Partition}:svc:${Region}:${Account}:cert:*"}
    assert r.with_absent_arn([{"types": ["cert"], "arn": "CertificateArn"}], wildcard, {"CertificateArn"}) == [
        {"types": ["cert"], "arn": "CertificateArn"}]


def test_an_optional_arn_member_of_a_type_with_variables_names_its_services_default_when_absent():
    # Resource Explorer's Search with no ViewArn searches with the Region's default view, which its service finds.
    named = [{"types": ["thing"], "arn": "ThingArn"}]
    default = {"type": "thing", "fill": {}, "when": {"ThingArn": [None]}, "default": True}
    assert r.with_absent_arn(named, FORMATS, {"ThingArn"}) == named + [default]
    assert r.with_absent_arn(named, FORMATS, set()) == named
    # A member named after another type names no default of this one, and the default takes no account member.
    assert r.with_absent_arn([{"types": ["thing"], "arn": "PoolArn"}], FORMATS, {"PoolArn"}) == [
        {"types": ["thing"], "arn": "PoolArn"}]
    assert r.with_account([default], FORMATS, ["registryId"]) == [default]


VIEWS = {"view": "arn:${Partition}:svc:${Region}:${Account}:view/${ViewName}/${ViewUuid}",
         "managed-view": "arn:${Partition}:svc:${Region}:${Account}:managed-view/${ManagedViewName}/${ManagedViewUuid}",
         "index": "arn:${Partition}:svc:${Region}:${Account}:index/${IndexUuid}",
         "userpool": "arn:${Partition}:svc:${Region}:${Account}:userpool/${UserPoolId}",
         "grouppool": "arn:${Partition}:svc:${Region}:${Account}:grouppool/${GroupPoolId}"}


def test_a_create_whose_action_acts_on_no_type_makes_the_one_named_as_it_is():
    # Its tags are checked on what it makes: the type of its own name before one ending with it, its ids open.
    assert r.makes_for("svc:CreateView", [], VIEWS, members("ViewName", "ClientToken")) == [
        {"type": "view", "fill": {"ViewName": "ViewName"}}]
    assert r.makes_for("svc:CreateIndex", [], VIEWS, members("ClientToken")) == [{"type": "index", "fill": {}}]
    # A create whose action acts on types is checked on them, and an operation creating nothing makes nothing.
    assert r.makes_for("svc:CreateView", ["view"], VIEWS, members("ViewName")) == []
    assert r.makes_for("svc:DescribeView", [], VIEWS, members("ViewName")) == []
    # Nor does a create named after no type, or one named after none exactly and related to two.
    assert r.makes_for("svc:CreateSearch", [], VIEWS, {}) == []
    assert r.makes_for("svc:CreatePool", [], VIEWS, {}) == []


def test_a_create_named_after_no_type_makes_the_one_its_action_is_named_after():
    # CloudFront's CreateDistributionWithTags is authorized as cloudfront:CreateDistribution and makes a distribution.
    assert r.makes_for("svc:CreateIndexWithTags", [], VIEWS, members("ClientToken"), action="svc:CreateIndex") == [
        {"type": "index", "fill": {}}]
    # Its own name wins where it names one type, and an action named after no type, or not a create, gives none.
    assert r.makes_for("svc:CreateIndex", [], VIEWS, members("ClientToken"), action="svc:CreateView") == [
        {"type": "index", "fill": {}}]
    assert r.makes_for("svc:CreateIndexWithTags", [], VIEWS, {}, action="svc:CreateSearch") == []
    assert r.makes_for("svc:CreateIndexWithTags", [], VIEWS, {}, action="svc:DescribeIndex") == []


def test_a_create_joining_a_related_type_by_a_member_of_its_own_makes_the_type_named_as_it_is(tmp_path):
    # MemoryDB's CreateCluster names the multi-Region cluster it may join and makes a cluster, whose tags it carries.
    write_models(tmp_path, {"svc": model({
        "CreateCluster": {"ClusterName": "String", "MultiRegionClusterName": "String", "Tags": "Strings"},
        "CreatePermission": {"name": "String", "Tags": "Strings"}})})
    models = r.load_models(tmp_path, {"svc"})
    clusters = {"cluster": "arn:${Partition}:svc:${Region}:${Account}:cluster/${ClusterName}",
                "multiregioncluster": "arn:${Partition}:svc::${Account}:multiregioncluster/${ClusterName}"}
    assert r.makes_for("svc:CreateCluster", ["multiregioncluster"], clusters,
                       members("ClusterName", "MultiRegionClusterName"), models=models) == [
        {"type": "cluster", "fill": {"ClusterName": "ClusterName"}}]
    # RAM's CreatePermission names no customer managed permission: that is the one it makes, not the AWS managed one.
    permissions = {"permission": "arn:${Partition}:svc::${Account}:permission/${ResourcePath}",
                   "customer-managed-permission":
                       "arn:${Partition}:svc:${Region}:${Account}:permission/${ResourcePath}"}
    assert r.makes_for("svc:CreatePermission", ["customer-managed-permission"], permissions, members("name"),
                       models=models) == []


def test_a_create_leaves_open_the_id_its_response_answers_and_its_request_carries_none_of(tmp_path):
    # Transfer Family's ImportCertificate carries the certificate's body in `Certificate` and answers the
    # `CertificateId` it mints, so the certificate it makes has that id open; ImportHostKey's host key keeps the
    # `ServerId` its request carries and answers, and leaves its `HostKeyId` open.
    service = model({"ImportCertificate": {"Certificate": "String"},
                     "ImportHostKey": {"ServerId": "String", "HostKeyBody": "HostKey", "Tags": "Strings"},
                     "CreateUser": {"ServerId": "String", "UserName": "String"}})
    for name, answered in (("ImportCertificate", ["CertificateId"]), ("ImportHostKey", ["ServerId", "HostKeyId"]),
                           ("CreateUser", ["ServerId", "UserName"])):
        service["shapes"][name + "Out"] = {"type": "structure",
                                           "members": {member: {"shape": "String"} for member in answered}}
        service["operations"][name]["output"] = {"shape": name + "Out"}
    service["shapes"]["HostKey"] = {"type": "string"}
    write_models(tmp_path, {"svc": service})
    models = r.load_models(tmp_path, {"svc"})
    formats = {"certificate": "arn:${Partition}:svc:${Region}:${Account}:certificate/${CertificateId}",
               "host-key": "arn:${Partition}:svc:${Region}:${Account}:host-key/${ServerId}/${HostKeyId}",
               "user": "arn:${Partition}:svc:${Region}:${Account}:user/${ServerId}/${UserName}",
               "server": "arn:${Partition}:svc:${Region}:${Account}:server/${ServerId}"}
    assert r.minted_by_the_create(models, "ImportCertificate") == {"CertificateId"}
    assert r.makes_for("svc:ImportCertificate", [], formats, members("Certificate"), models=models) == [
        {"type": "certificate", "fill": {}}]
    assert r.makes_for("svc:ImportHostKey", ["server"], formats, members("ServerId", "HostKeyBody", "Tags"),
                       models=models) == [{"type": "host-key", "fill": {"ServerId": "ServerId"}}]
    # A create whose request carries what its response answers keeps it filled.
    assert r.minted_by_the_create(models, "CreateUser") == set()


def test_a_built_document_with_what_a_create_makes_a_default_and_a_maps_ids_validates(isolated, tmp_path):
    service = model({"CreateThing": {"ThingName": "String"}, "ListThings": {"ThingArn": "String"}, "ApplySteps": {}})
    service["shapes"]["Step"] = {"type": "structure", "members": {"poolId": {"shape": "String"},
                                                                  "note": {"shape": "String"}}}
    service["shapes"]["Steps"] = {"type": "map", "key": {"shape": "String"}, "value": {"shape": "Step"}}
    service["shapes"]["ApplyStepsIn"]["members"]["steps"] = {"shape": "Steps"}
    write_models(tmp_path, {"svc": service})
    documents = [reference("svc", {"CreateThing": [], "ListThings": ["thing"], "ApplySteps": ["pool"]},
                           {"thing": FORMATS["thing"], "pool": FORMATS["pool"]})]
    document = r.build(documents, "test", tmp_path, "botocore test")
    assert r.validate(with_apis_named(document)) == [] and r.derive(document, tmp_path) == []
    operations = document["operations"]
    assert operations["svc:CreateThing"] == {"action": "svc:CreateThing", "types": [], "resources": [],
                                             "makes": [{"type": "thing", "fill": {"ThingName": "ThingName"}}]}
    assert without_apis(operations["svc:ListThings"]["resources"]) == [
        {"types": ["thing"], "arn": "ThingArn"}, {"type": "thing", "fill": {}, "when": {"ThingArn": [None]}, "default": True}]
    # A field of each value of a map of structures, named after a type the action acts on, names one of it each.
    assert without_apis(operations["svc:ApplySteps"]["resources"]) == [{"type": "pool", "fill": {"PoolId": "steps{}.poolId"}}]
    assert json.loads(r.render(document)) == document
    # A create acting on types makes nothing this way, and a default is for a request naming none, by no member.
    operations["svc:ListThings"]["makes"] = [{"type": "thing", "fill": {}}]
    operations["svc:CreateThing"]["resources"] = [{"type": "thing", "fill": {"ThingName": "ThingName"},
                                                   "when": {"ThingArn": [None]}, "default": True,
                                                   "apis": ["json/2020-01-01"]}]
    assert len(r.validate(document)) == 2


def test_types_named_only_through_the_same_members_are_alternatives():
    # A classic load balancer's name fills its whole ARN, not an application one's id: the classic one is kept.
    assert r.resources_for("svc:DeleteLoadBalancer", ["lb", "lb/app/"], FORMATS, members("LoadBalancerName")) == [
        {"type": "lb", "fill": {"LoadBalancerName": "LoadBalancerName"}}]


def test_types_of_one_format_named_through_the_same_members_are_one_resource():
    # AppConfig's `hostedconfigurationversion` has its `configurationprofile`'s format: whichever type the request names
    # in full, the ARN is the same, so both are checked, where two types of different formats name neither.
    formats = {"application": "arn:${Partition}:svc:${Region}:${Account}:application/${ApplicationId}",
               "configurationprofile": "arn:${Partition}:svc:${Region}:${Account}:application/${ApplicationId}/"
                                       "configurationprofile/${ConfigurationProfileId}",
               "hostedconfigurationversion": "arn:${Partition}:svc:${Region}:${Account}:application/${ApplicationId}/"
                                             "configurationprofile/${ConfigurationProfileId}"}
    profile = {"ApplicationId": "ApplicationId", "ConfigurationProfileId": "ConfigurationProfileId"}
    assert r.resources_for("svc:GetHostedConfigurationVersion", list(formats), formats,
                           members("ApplicationId", "ConfigurationProfileId")) == [
        {"type": "application", "fill": {"ApplicationId": "ApplicationId"}},
        {"type": "configurationprofile", "fill": profile},
        {"type": "hostedconfigurationversion", "fill": profile}]
    other = dict(formats, hostedconfigurationversion="arn:${Partition}:svc:${Region}:${Account}:application/"
                                                     "${ApplicationId}/hostedconfigurationversion/"
                                                     "${ConfigurationProfileId}")
    assert r.resources_for("svc:GetHostedConfigurationVersion", list(other), other,
                           members("ApplicationId", "ConfigurationProfileId")) == [
        {"type": "application", "fill": {"ApplicationId": "ApplicationId"}}]


def test_a_type_is_filled_from_one_list_at_most():
    formats = {"pair": "arn:${Partition}:svc:${Region}:${Account}:pair/${LeftName}/${RightName}"}
    assert r.resources_for("svc:GetPair", ["pair"], formats, members("LeftNames[]", "RightNames[]")) == []
    # Only an operation that creates its type names it with every variable open.
    assert r.resources_for("svc:GetPair", ["pair"], formats, {}) == []


LISTENERS = {
    "loadbalancer/app/": FORMATS["lb/app/"],
    "listener/app": "arn:${Partition}:svc:${Region}:${Account}:listener/app/${LoadBalancerName}/${LoadBalancerId}/${ListenerId}",
    "rule/app": "arn:${Partition}:svc:${Region}:${Account}:rule/app/${LoadBalancerName}/${LoadBalancerId}/${ListenerId}/${RuleId}",
    "pair": "arn:${Partition}:svc:${Region}:${Account}:pair/app/${LoadBalancerName}/${LoadBalancerId}/${A}/${B}",
}


def test_a_child_format_is_its_parents_with_the_type_word_replaced_and_one_id_appended():
    assert r.child_id(LISTENERS["listener/app"], LISTENERS["loadbalancer/app/"]) == "ListenerId"
    assert r.child_id(LISTENERS["rule/app"], LISTENERS["listener/app"]) == "RuleId"
    # Two ids appended, a grandchild, the parent itself and the same type word are no children.
    assert r.child_id(LISTENERS["pair"], LISTENERS["loadbalancer/app/"]) is None
    assert r.child_id(LISTENERS["rule/app"], LISTENERS["loadbalancer/app/"]) is None
    assert r.child_id(LISTENERS["loadbalancer/app/"], LISTENERS["loadbalancer/app/"]) is None
    assert r.child_id(FORMATS["group"], FORMATS["lb"]) is None


def test_a_create_of_a_child_of_a_type_its_action_acts_on_names_it_from_the_parents_arn():
    assert r.creates_for("svc:CreateListener", ["loadbalancer/app/"], LISTENERS, members("LoadBalancerArn", "RoleArn")) == [
        {"type": "listener/app", "parent": "loadbalancer/app/", "arn": "LoadBalancerArn"}]
    assert r.creates_for("svc:CreateRule", ["listener/app"], LISTENERS, members("ListenerArn")) == [
        {"type": "rule/app", "parent": "listener/app", "arn": "ListenerArn"}]
    # Only a creating verb, a child named after what it creates, and a type its action does not act on.
    assert r.creates_for("svc:DescribeListeners", ["loadbalancer/app/"], LISTENERS, members("LoadBalancerArn")) == []
    assert r.creates_for("svc:CreateRule", ["loadbalancer/app/"], LISTENERS, members("LoadBalancerArn")) == []
    assert r.creates_for("svc:CreateListener", ["loadbalancer/app/", "listener/app"], LISTENERS, members("LoadBalancerArn")) == []
    # A parent's ARN in no member, or in one of another type, names nothing.
    assert r.creates_for("svc:CreateListener", ["loadbalancer/app/"], LISTENERS, members("Name")) == []
    assert r.creates_for("svc:CreateListener", ["loadbalancer/app/"], LISTENERS, members("RoleArn")) == []


def test_a_rest_xml_request_is_read_for_its_path_and_query_members_alone():
    # RequestResources reads a path label or a query parameter whatever the protocol, but not a REST-XML body.
    shapes = {"String": {"type": "string"},
              "In": {"type": "structure", "members": {
                  "Id": {"shape": "String", "location": "uri", "locationName": "Id"},
                  "Marker": {"shape": "String", "location": "querystring", "locationName": "Marker"},
                  "Comment": {"shape": "String"}}}}
    for protocol, read in (("rest-xml", {"Id": "Id", "Marker": "Marker"}),
                           ("rest-json", {"Id": "Id", "Marker": "Marker", "Comment": "Comment"})):
        models = {"svc": {"metadata": {"apiVersion": "2020-01-01", "protocol": protocol}, "operations": {"GetThing": {"input": {"shape": "In"}}},
                          "shapes": shapes}}
        assert r.request_members(models, "GetThing") == read, protocol
        assert set(r.string_patterns(models, "GetThing")) == set(read), protocol
        assert r.located_members(models, "GetThing") == ({"Id": "{Id}", "Marker": "?Marker"}, {}), protocol


def test_a_member_in_a_header_is_located_by_the_headers_name():
    # SageMaker Runtime's InvokeEndpoint names the inference component it invokes in a header; a map of the headers a
    # prefix names (S3's x-amz-meta-) is no one member's value.
    shapes = {"String": {"type": "string"}, "Map": {"type": "map", "key": {"shape": "String"},
                                                     "value": {"shape": "String"}},
              "In": {"type": "structure", "members": {
                  "EndpointName": {"shape": "String", "location": "uri", "locationName": "EndpointName"},
                  "InferenceComponentName": {"shape": "String", "location": "header",
                                             "locationName": "X-Amzn-SageMaker-Inference-Component"},
                  "Metadata": {"shape": "Map", "location": "headers", "locationName": "x-amz-meta-"}}}}
    models = {"svc": {"metadata": {"apiVersion": "2017-05-13", "protocol": "rest-json"},
                      "operations": {"InvokeEndpoint": {"input": {"shape": "In"}}}, "shapes": shapes}}
    assert r.located_members(models, "InvokeEndpoint") == ({
        "EndpointName": "{EndpointName}",
        "InferenceComponentName": "^X-Amzn-SageMaker-Inference-Component"}, {})
    assert r.LOCATED_RE.match("^X-Amzn-SageMaker-Inference-Component")


def test_an_arn_inside_a_structure_or_a_lists_structures_is_read_by_its_path():
    shapes = {"String": {"type": "string"}, "Strings": {"type": "list", "member": {"shape": "String"}},
              "Priority": {"type": "structure", "members": {"RuleArn": {"shape": "String"}, "Priority": {"shape": "String"},
                                                            "TargetArns": {"shape": "Strings"}}},
              "Priorities": {"type": "list", "member": {"shape": "Priority"}},
              "Config": {"type": "structure", "members": {"RoleArn": {"shape": "String"}, "Name": {"shape": "String"}}},
              "In": {"type": "structure", "members": {"RulePriorities": {"shape": "Priorities"}, "Config": {"shape": "Config"},
                                                      "ListenerArn": {"shape": "String"}}}}
    models = {"svc": {"metadata": {"apiVersion": "2020-01-01", "protocol": "query"}, "operations": {"SetRulePriorities": {"input": {"shape": "In"}}},
                      "shapes": shapes}}
    found = r.request_members(models, "SetRulePriorities")
    assert found == {"RulePriorities[].RuleArn": "RulePriorities[].RuleArn",
                     "RulePriorities[].TargetArns": "RulePriorities[].TargetArns[]", "Config.RoleArn": "Config.RoleArn",
                     "ListenerArn": "ListenerArn"}
    # Each holds the ARN of any type the action acts on, as a top-level one does, and neither holds the type
    # the way a top-level member named for it does, nor names the parent of a create.
    resources = r.resources_for("svc:SetRulePriorities", ["thing"], FORMATS, found)
    assert {"types": ["thing"], "arn": "RulePriorities[].RuleArn"} in resources
    assert r.creates_for("svc:CreateThing", ["thing"], FORMATS, {"Parts[].ThingArn": "Parts[].ThingArn"}) == []


def test_a_create_makes_no_resource_its_request_names_by_arn():
    # Glue's CreateCatalog links the catalog it makes to a Redshift catalog its CatalogInput names by ARN: that one
    # exists already, so its tags are not the create's to check, while the catalog and root catalog rows are made.
    formats = {"catalog": "arn:${Partition}:glue:${Region}:${Account}:catalog/${CatalogName}",
               "rootcatalog": "arn:${Partition}:glue:${Region}:${Account}:catalog"}
    target = {"types": ["catalog", "rootcatalog"], "arn": "CatalogInput.TargetRedshiftCatalog.CatalogArn"}
    catalog = {"type": "catalog", "fill": {"CatalogName": "Name"}}
    root = {"type": "rootcatalog", "fill": {}}
    assert r.with_made([target, catalog, root], "glue:CreateCatalog", formats) == [
        target, dict(catalog, made=True), dict(root, made=True)]
    # Nor one it names through another member, whose resource the service finds among those the caller has: a firewall
    # Network Firewall's CreateFirewall names through its VpcId, beside the firewall its FirewallName fills, which it
    # makes.
    firewalls = {"Firewall": "arn:${Partition}:network-firewall:${Region}:${Account}:firewall/${Name}"}
    through = {"types": ["Firewall"], "through": "VpcId"}
    firewall = {"type": "Firewall", "fill": {"Name": "FirewallName"}}
    assert r.with_made([firewall, through], "network-firewall:CreateFirewall", firewalls) == [
        dict(firewall, made=True), through]


def test_a_create_named_with_a_version_makes_what_its_subject_names():
    # MSK's CreateClusterV2 makes a cluster, as CreateCluster does, and names the configuration its brokers start from:
    # read past its version, the cluster is what it makes. A subject naming a type with the version keeps it.
    formats = {"cluster": "arn:${Partition}:kafka:${Region}:${Account}:cluster/${ClusterName}/${Uuid}",
               "configuration":
                   "arn:${Partition}:kafka:${Region}:${Account}:configuration/${ConfigurationName}/${Uuid}",
               "event-busv2": "arn:${Partition}:events:${Region}:${Account}:event-bus/${EventBusName}",
               "rule": "arn:${Partition}:events:${Region}:${Account}:rule/${RuleName}"}
    configuration = {"types": ["cluster", "configuration"], "arn": "provisioned.configurationInfo.arn"}
    cluster = {"type": "cluster", "fill": {"ClusterName": "clusterName"}}
    assert r.with_made([configuration, cluster], "kafka:CreateClusterV2", formats) == [configuration,
                                                                                       dict(cluster, made=True)]
    bus = {"type": "event-busv2", "fill": {"EventBusName": "Name"}}
    rule = {"type": "rule", "fill": {"RuleName": "Rule"}}
    assert r.with_made([bus, rule], "events:CreateEventBusV2", formats) == [dict(bus, made=True), rule]


def test_a_create_naming_others_marks_what_it_makes():
    formats = {"webhook": "arn:${Partition}:svc:${Region}:${Account}:webhook:${WebhookName}",
               "pipeline": "arn:${Partition}:svc:${Region}:${Account}:${PipelineName}",
               "lb": FORMATS["lb"], "lb/app/": FORMATS["lb/app/"]}
    webhook = {"type": "webhook", "fill": {"WebhookName": "webhook.name"}}
    pipeline = {"type": "pipeline", "fill": {"PipelineName": "webhook.targetPipeline"}}
    assert r.with_made([webhook, pipeline], "svc:PutWebhook", formats) == [dict(webhook, made=True), pipeline]
    # A type made by its ARN format's leading resource word, so every load balancer type is made; with every
    # resource made, or none, or for no create, nothing is marked.
    classic = {"type": "lb", "fill": {"LoadBalancerName": "LoadBalancerName"}}
    app = {"type": "lb/app/", "fill": {"LoadBalancerName": "Name"}}
    assert r.with_made([classic, app], "svc:CreateLoadBalancer", formats) == [classic, app]
    assert r.with_made([pipeline], "svc:PutWebhook", formats) == [pipeline]
    assert r.with_made([webhook, pipeline], "svc:DescribeWebhook", formats) == [webhook, pipeline]
    # A member that may hold the ARN of the parent too names no resource the create makes.
    parent = {"types": ["pipeline", "webhook"], "arn": "PipelineArn"}
    assert r.with_made([parent, webhook], "svc:PutWebhook", formats) == [parent, dict(webhook, made=True)]
    # Where a type is named as the create is, a type whose name merely ends in that word is one it joins, not makes:
    # ElastiCache's CreateReplicationGroup makes a replication group, not the global one it may join.
    groups = {"replicationgroup": "arn:${Partition}:svc:${Region}:${Account}:replicationgroup:${ReplicationGroupId}",
              "globalreplicationgroup": "arn:${Partition}:svc::${Account}:globalreplicationgroup:${GlobalId}"}
    made = {"type": "replicationgroup", "fill": {"ReplicationGroupId": "ReplicationGroupId"}}
    joined = {"type": "globalreplicationgroup", "fill": {"GlobalId": "GlobalReplicationGroupId"}}
    assert r.with_made([made, joined], "svc:CreateReplicationGroup", groups) == [dict(made, made=True), joined]
    # A type's whole name counts before its stem, which drops a trailing word: SageMaker's CreateEndpoint makes an
    # endpoint, not the endpoint-config whose stem is endpoint too.
    endpoints = {"endpoint": "arn:${Partition}:svc:${Region}:${Account}:endpoint/${EndpointName}",
                 "endpoint-config": "arn:${Partition}:svc:${Region}:${Account}:endpoint-config/${EndpointConfigName}"}
    endpoint = {"type": "endpoint", "fill": {"EndpointName": "EndpointName"}}
    config = {"type": "endpoint-config", "fill": {"EndpointConfigName": "EndpointConfigName"}}
    assert r.with_made([endpoint, config], "svc:CreateEndpoint", endpoints) == [dict(endpoint, made=True), config]


def test_a_type_made_in_another_takes_that_ones_id_from_the_arn_member_named_after_it():
    formats = {"instance": "arn:${Partition}:svc:::instance/${InstanceId}",
               "set": "arn:${Partition}:svc:::set/${InstanceId}/${SetId}",
               "pool": FORMATS["pool"]}
    made = {"type": "set", "fill": {}, "made": True}
    instance = {"types": ["instance", "set"], "arn": "InstanceArn"}
    assert r.with_parent_ids([instance, made], formats, ["instance", "set"], members("InstanceArn", "Name")) == [
        instance, {"type": "set", "fill": {"InstanceId": "InstanceArn"}, "arnOf": {"InstanceArn": "instance"},
                   "made": True}]
    # Not from a type the action does not act on, a member in a structure or a list's elements (keyed by its path, as
    # RAM's permissionTemplateParameters[].permissionArn is), or with two ARN members to pick from, and not over a
    # variable a member fills already.
    assert r.with_parent_ids([made], formats, ["set"], members("InstanceArn")) == [made]
    assert r.with_parent_ids([made], formats, ["instance", "set"], {"InstanceArn": "Config.InstanceArn"}) == [made]
    for path in ("Config.InstanceArn", "Configs[].InstanceArn"):
        assert r.with_parent_ids([made], formats, ["instance", "set"], {path: path}) == [made]
    assert r.with_parent_ids([made], formats, ["instance", "set"],
                             members("InstanceArn", "SourceInstanceArn")) == [made]
    filled = {"type": "set", "fill": {"InstanceId": "InstanceId"}}
    assert r.with_parent_ids([filled], formats, ["instance", "set"], members("InstanceArn", "InstanceId")) == [filled]


def test_stems_drop_the_suffixes_names_carry():
    assert r.stem("TargetGroupArns") == "targetgroup"
    assert r.stem("DBInstanceIdentifier") == "dbinstance"
    # A plural's s goes, from a type's name and a member's alike, so they still meet.
    assert r.related(r.stem("EventBusName"), r.stem("event-bus"))
    assert r.related("autoscalinggroup", "group") and not r.related("ab", "b")
    # A read of a resource's config is a read of the resource, and a type may carry the config in its name.
    assert r.stem("DistributionConfig") == "distribution"
    assert r.related(r.stem("FieldLevelEncryption"), r.stem("field-level-encryption-config"))


def test_a_bare_id_names_the_resource_whose_config_an_operation_reads():
    formats = {"distribution": "arn:${Partition}:cloudfront::${Account}:distribution/${DistributionId}"}
    assert r.resources_for("cloudfront:GetDistributionConfig", ["distribution"], formats, {"Id": "Id"}) == [
        {"type": "distribution", "fill": {"DistributionId": "Id"}}]


def lever_model(request_uri: str, label: str = "id") -> dict:
    """A rest-json model whose UpdateSafetyLeverState takes `id` from the path label given, and a `state`."""
    return {"metadata": {"apiVersion": "2020-01-01", "protocol": "rest-json"},
            "operations": {"UpdateSafetyLeverState": {"http": {"method": "PATCH", "requestUri": request_uri},
                                                      "input": {"shape": "In"}}},
            "shapes": {"In": {"type": "structure", "members": {
                           "id": {"shape": "String", "location": "uri", "locationName": label},
                           "state": {"shape": "String"}}},
                       "String": {"type": "string"}}}


def test_a_bare_path_label_names_the_type_the_segment_before_it_names():
    formats = {"safety-lever": "arn:${Partition}:fis:${Region}:${Account}:safety-lever/${Id}",
               "experiment": "arn:${Partition}:fis:${Region}:${Account}:experiment/${Id}"}
    labels = r.path_labels({"fis": lever_model("/safetyLevers/{id}/state")}, "UpdateSafetyLeverState")
    assert labels == {"id": "safetylever"}
    # The lever's state is the lever's: its path says so where the operation's name goes on past the type.
    assert r.resources_for("fis:UpdateSafetyLeverState", ["safety-lever"], formats, members("id"), labels=labels) == [
        {"type": "safety-lever", "fill": {"Id": "id"}}]
    assert r.resources_for("fis:UpdateSafetyLeverState", ["safety-lever"], formats, members("id")) == []
    # A segment naming another type, a label after another label and a member that is no bare name name nothing.
    assert r.resources_for("fis:UpdateSafetyLeverState", ["experiment"], formats, members("id"), labels=labels) == []
    assert r.path_labels({"fis": lever_model("/{other}/{id}/state")}, "UpdateSafetyLeverState") == {}
    named = lever_model("/safetyLevers/{leverId}", label="leverId")
    named["shapes"]["In"]["members"]["leverId"] = named["shapes"]["In"]["members"].pop("id")
    assert r.path_labels({"fis": named}, "UpdateSafetyLeverState") == {}


def test_a_resource_member_taking_only_an_arn_holds_the_resource_the_action_acts_on():
    model = {
        "metadata": {"apiVersion": "2020-01-01", "protocol": "rest-xml", "endpointPrefix": "svc"},
        "operations": {"TagResource": {"input": {"shape": "Input"}}},
        "shapes": {"Input": {"type": "structure", "members": {
                       "Resource": {"shape": "Value", "location": "querystring", "locationName": "Resource"}}},
                   "Value": {"type": "string", "pattern": "arn:aws(-cn)?:svc::[0-9]+:.*"}},
    }
    formats = {"distribution": "arn:${Partition}:svc::${Account}:distribution/${DistributionId}",
               "function": "arn:${Partition}:svc::${Account}:function/${Name}"}
    entry = r.entry_for("svc:TagResource", {"action": "svc:TagResource", "types": ["distribution", "function"]},
                        formats, {"svc": model}, {})
    assert entry["resources"] == [{"types": ["distribution", "function"], "arn": "Resource"}]
    assert entry["located"] == {"Resource": "?Resource"}


def test_a_member_documented_to_take_one_type_by_its_name_and_another_by_its_arn_alone_reads_each_so():
    """DocumentDB's RestoreDBClusterFromSnapshot `SnapshotIdentifier`, which its lead names a `snapshot` by, says it
    takes a cluster snapshot by its name or its ARN and a snapshot by its ARN alone."""
    documentation = ("<p>The identifier for the snapshot or cluster snapshot to restore from.</p> <p>You can use "
                     "either the name or the Amazon Resource Name (ARN) to specify a cluster snapshot. However, you "
                     "can use only the ARN to specify a snapshot.</p>")
    model = {"metadata": {"apiVersion": "2014-10-31", "protocol": "query"},
             "operations": {"RestoreDBClusterFromSnapshot": {"input": {"shape": "In"}}},
             "shapes": {"In": {"type": "structure", "members": {
                            "SnapshotIdentifier": {"shape": "String", "documentation": documentation}}},
                        "String": {"type": "string"}}}
    formats = {"cluster-snapshot": "arn:${Partition}:rds:${Region}:${Account}:cluster-snapshot:${ClusterSnapshotName}",
               "snapshot": "arn:${Partition}:rds:${Region}:${Account}:snapshot:${SnapshotName}"}
    read = [{"type": "snapshot", "fill": {}, "find": ["SnapshotIdentifier"]}]
    types = ["cluster-snapshot", "snapshot"]
    assert r.with_specified(read, "rds:RestoreDBClusterFromSnapshot", types, formats, {"docdb": model}) == [
        {"type": "cluster-snapshot", "fill": {"ClusterSnapshotName": "SnapshotIdentifier"}},
        {"types": ["snapshot"], "arn": "SnapshotIdentifier"}]
    # Each model sharing the namespace is read, whichever comes first: RDS's "DB cluster snapshot" names no type.
    rds = json.loads(json.dumps(model))
    rds["shapes"]["In"]["members"]["SnapshotIdentifier"]["documentation"] = documentation.replace(
        "cluster snapshot", "DB cluster snapshot").replace("a snapshot", "a DB snapshot")
    assert r.with_specified(read, "rds:RestoreDBClusterFromSnapshot", types, formats, {"rds": rds}) == read
    assert r.with_specified(read, "rds:RestoreDBClusterFromSnapshot", types, formats,
                            {"rds": rds, "docdb": model}) == [
        {"type": "cluster-snapshot", "fill": {"ClusterSnapshotName": "SnapshotIdentifier"}},
        {"types": ["snapshot"], "arn": "SnapshotIdentifier"}]
    # A type of more than one variable a name fills none of alone is found by its service by the member.
    two = dict(formats, **{"cluster-snapshot": "arn:${Partition}:rds:${Region}:${Account}:cluster-snapshot:"
                                               "${ClusterId}/${ClusterSnapshotName}"})
    assert r.with_specified(read, "rds:RestoreDBClusterFromSnapshot", types, two, {"docdb": model}) == [
        {"type": "cluster-snapshot", "fill": {}, "find": ["SnapshotIdentifier"]},
        {"types": ["snapshot"], "arn": "SnapshotIdentifier"}]
    # A member saying neither is read as it was.
    model["shapes"]["In"]["members"]["SnapshotIdentifier"]["documentation"] = "<p>The identifier for the snapshot.</p>"
    assert r.with_specified(read, "rds:RestoreDBClusterFromSnapshot", types, formats, {"docdb": model}) == read


RDS_BACKUP_FORMATS = {
    "cluster": "arn:${Partition}:rds:${Region}:${Account}:cluster:${DbClusterInstanceName}",
    "cluster-auto-backup": "arn:${Partition}:rds:${Region}:${Account}:cluster-auto-backup:"
                           "${DbClusterAutomatedBackupId}",
    "cluster-group-auto-backup": "arn:${Partition}:rds:${Region}:${Account}:cluster-group-auto-backup:"
                                 "${DbClusterGroupAutomatedBackupId}",
    "branch": "arn:${Partition}:rds:${Region}:${Account}:branch:${DbClusterResourceId}/${BranchResourceId}",
    "cluster-snapshot": "arn:${Partition}:rds:${Region}:${Account}:cluster-snapshot:${ClusterSnapshotName}",
}


def rds_request(operation: str, members: dict[str, str], documentation: str = "") -> dict:
    """An RDS Query model of one operation, its documentation `documentation`, whose request holds `members`, each a
    string documented as given."""
    return {"metadata": {"apiVersion": "2014-10-31", "protocol": "query"},
            "operations": {operation: {"input": {"shape": "In"}, "documentation": documentation}},
            "shapes": {"In": {"type": "structure", "members": {
                           member: {"shape": "String", "documentation": doc} for member, doc in members.items()}},
                       "String": {"type": "string"}}}


def test_an_operation_acting_on_a_thing_by_a_members_value_or_its_arn_finds_it_by_the_member_or_reads_its_arn():
    """RDS's DeleteDBClusterAutomatedBackup: "Deletes automated backups using the DbClusterResourceId value of the
    source DB cluster or the Amazon Resource Name (ARN) of the automated backups"."""
    model = rds_request("DeleteDBClusterAutomatedBackup", {"DbClusterResourceId": "<p>The identifier for the source DB "
                                                                                 "cluster.</p>"},
                        "<p>Deletes automated backups using the <code>DbClusterResourceId</code> value of the source "
                        "DB cluster or the Amazon Resource Name (ARN) of the automated backups.</p>")
    assert r.with_source_resource_ids([], "rds:DeleteDBClusterAutomatedBackup", ["cluster-auto-backup"],
                                      RDS_BACKUP_FORMATS, {"rds": model}) == [
        {"type": "cluster-auto-backup", "fill": {}, "find": ["DbClusterResourceId"]},
        {"types": ["cluster-auto-backup"], "arn": "DbClusterResourceId"}]
    # A thing no type's own variable ends with, or a member the request does not hold, names nothing.
    assert r.with_source_resource_ids([], "rds:DeleteDBClusterAutomatedBackup", ["cluster"], RDS_BACKUP_FORMATS,
                                      {"rds": model}) == []
    model["operations"]["DeleteDBClusterAutomatedBackup"]["documentation"] = model["operations"][
        "DeleteDBClusterAutomatedBackup"]["documentation"].replace("DbClusterResourceId", "DbiResourceId")
    assert r.with_source_resource_ids([], "rds:DeleteDBClusterAutomatedBackup", ["cluster-auto-backup"],
                                      RDS_BACKUP_FORMATS, {"rds": model}) == []


def test_a_member_naming_a_thing_by_the_resource_id_of_what_it_is_of_finds_it_by_the_member():
    """RDS's DescribeDBClusterAutomatedBackups' "The resource ID of the DB cluster that is the source of the automated
    backup", and DeleteDBClusterGroupAutomatedBackup's "The resource ID of the DB cluster group whose automated backups
    you want to delete"."""
    model = rds_request("DescribeDBClusterAutomatedBackups", {
        "DbClusterResourceId": "<p>The resource ID of the DB cluster that is the source of the automated backup. This "
                               "parameter isn't case-sensitive.</p>",
        "DBClusterIdentifier": "<p>(Optional) The user-supplied DB cluster identifier.</p>"})
    types = ["cluster", "cluster-auto-backup"]
    assert r.with_source_resource_ids([], "rds:DescribeDBClusterAutomatedBackups", types, RDS_BACKUP_FORMATS,
                                      {"rds": model}) == [
        {"type": "cluster-auto-backup", "fill": {}, "find": ["DbClusterResourceId"]}]
    group = rds_request("DeleteDBClusterGroupAutomatedBackup", {
        "DBClusterGroupResourceId": "<p>The resource ID of the DB cluster group whose automated backups you want to "
                                    "delete.</p>"}, "<p>Deletes the automated backups of a DB cluster group.</p>")
    assert r.with_source_resource_ids([], "rds:DeleteDBClusterGroupAutomatedBackup", ["cluster-group-auto-backup"],
                                      RDS_BACKUP_FORMATS, {"rds": group}) == [
        {"type": "cluster-group-auto-backup", "fill": {}, "find": ["DBClusterGroupResourceId"]}]
    # A type whose variable both a cluster's and a group's backups end with is no one type.
    assert r.with_source_resource_ids([], "rds:DescribeDBClusterAutomatedBackups",
                                      ["cluster-auto-backup", "cluster-group-auto-backup"], RDS_BACKUP_FORMATS,
                                      {"rds": model}) == []


def test_a_member_naming_a_thing_within_what_another_member_names_is_found_by_the_two_and_read_as_its_arn():
    """RDS's DeleteBranch: "The name or Amazon Resource Name (ARN) of the branch to delete. The branch must belong to
    the DB cluster that you specify in DBClusterIdentifier", a branch's format holding no name to fill; and
    DescribeBranches' "Specify either the Amazon Resource Name (ARN) of the branch, or the name of the branch together
    with DBClusterIdentifier"."""
    read = [{"type": "cluster", "fill": {"DbClusterInstanceName": "DBClusterIdentifier"}}]
    types = ["branch", "cluster"]
    cluster = "<p>The name of the root DB cluster of the branch.</p>"
    deleting = rds_request("DeleteBranch", {
        "BranchName": "<p>The name or Amazon Resource Name (ARN) of the branch to delete. The branch must belong to "
                      "the DB cluster that you specify in <code>DBClusterIdentifier</code>.</p>",
        "DBClusterIdentifier": cluster})
    both = [{"type": "branch", "fill": {}, "find": ["DBClusterIdentifier", "BranchName"]},
            {"types": ["branch"], "arn": "BranchName"}]
    assert r.with_named_within(read, "rds:DeleteBranch", types, RDS_BACKUP_FORMATS, {"rds": deleting}) == read + both
    describing = rds_request("DescribeBranches", {
        "BranchName": "<p>The branch to describe. Specify either the Amazon Resource Name (ARN) of the branch, or the "
                      "name of the branch together with <code>DBClusterIdentifier</code>.</p>",
        "DBClusterIdentifier": cluster})
    assert r.with_named_within(read, "rds:DescribeBranches", types, RDS_BACKUP_FORMATS, {"rds": describing}) \
        == read + both
    # A member documented as a name alone is found by the two and not read as an ARN.
    deleting["shapes"]["In"]["members"]["BranchName"]["documentation"] = deleting["shapes"]["In"]["members"][
        "BranchName"]["documentation"].replace("The name or Amazon Resource Name (ARN) of", "The name of")
    assert r.with_named_within(read, "rds:DeleteBranch", types, RDS_BACKUP_FORMATS, {"rds": deleting}) \
        == read + both[:1]
    # What the other member names must be what the documentation says the thing lies in, and a type a resource fills.
    deleting["shapes"]["In"]["members"]["BranchName"]["documentation"] = deleting["shapes"]["In"]["members"][
        "BranchName"]["documentation"].replace("the DB cluster that", "the DB cluster group that")
    assert r.with_named_within(read, "rds:DeleteBranch", types, RDS_BACKUP_FORMATS, {"rds": deleting}) == read
    assert r.with_named_within([], "rds:DescribeBranches", types, RDS_BACKUP_FORMATS, {"rds": describing}) == []


def test_a_member_naming_the_new_thing_an_operation_makes_as_it_acts_on_another_fills_it_as_made():
    """RDS's DeleteDBCluster: "The DB cluster snapshot identifier of the new DB cluster snapshot created when
    SkipFinalSnapshot is disabled"; DocumentDB's and Neptune's say "is set to false"."""
    for switch in ("is disabled", "is set to false"):
        model = rds_request("DeleteDBCluster", {
            "DBClusterIdentifier": "<p>The DB cluster identifier for the DB cluster to be deleted.</p>",
            "FinalDBSnapshotIdentifier": "<p>The DB cluster snapshot identifier of the new DB cluster snapshot "
                                         f"created when <code>SkipFinalSnapshot</code> {switch}.</p>"})
        assert r.with_new_one([], "rds:DeleteDBCluster", ["cluster", "cluster-snapshot"], RDS_BACKUP_FORMATS,
                              {"rds": model}) == [
            {"type": "cluster-snapshot", "fill": {"ClusterSnapshotName": "FinalDBSnapshotIdentifier"}, "made": True}]
    # A type the action does not act on is not made.
    assert r.with_new_one([], "rds:DeleteDBCluster", ["cluster"], RDS_BACKUP_FORMATS, {"rds": model}) == []


def reference(namespace: str, operations: dict[str, list[str]], resources: dict[str, str]) -> dict:
    """A Service Reference document: each operation its own action, acting on the types given."""
    return {"Name": namespace,
            "Actions": [{"Name": name, "Resources": [{"Name": kind} for kind in types]} for name, types in operations.items()],
            "Operations": [{"Name": name, "AuthorizedActions": [{"Service": namespace, "Name": name}],
                            "SDK": [{"Name": namespace, "Method": name, "Package": "Boto3"}]} for name in operations],
            "Resources": [{"Name": kind, "ARNFormats": [arn]} for kind, arn in resources.items()]}


def model(operations: dict[str, dict[str, str]], protocol: str = "json") -> dict:
    """A botocore model whose operations take the members given, each a string or a list of strings."""
    shapes = {"String": {"type": "string"}, "Strings": {"type": "list", "member": {"shape": "String"}},
              "AccountId": {"type": "string", "pattern": "[0-9]{12}"}}
    ops = {}
    for name, fields in operations.items():
        shapes[name + "In"] = {"type": "structure", "members": {field: {"shape": shape} for field, shape in fields.items()}}
        ops[name] = {"input": {"shape": name + "In"}}
    return {"metadata": {"apiVersion": "2020-01-01", "protocol": protocol}, "operations": ops, "shapes": shapes}


def test_response_actions_read_the_documented_selector_and_its_reference_condition_key(tmp_path, monkeypatch):
    source = tmp_path / "discovery.json"
    source.write_text(json.dumps({
        "discovery": {"operation": "ListThings", "member": "ActionScope", "actions": ["GetThing"]},
        "condition": "svc:Dimensions",
    }), encoding="utf-8")
    monkeypatch.setattr(r, "DIMENSION_SOURCES", {"svc": source})
    service = model({"ListThings": {"ActionScope": "ActionList"}, "GetThing": {}})
    service["shapes"].update(ActionList={"type": "list", "member": {"shape": "Action"}},
                             Action={"type": "string", "enum": ["GetThing"]})
    write_models(tmp_path, {"svc": service})
    document = reference("svc", {"ListThings": ["thing"], "GetThing": ["thing"]}, {"thing": FORMATS["thing"]})
    document["Operations"][0]["AuthorizedActions"].append({"Service": "svc", "Name": "GetThing"})
    document["Actions"][1]["ActionConditionKeys"] = ["aws:ResourceTag/${TagKey}", "svc:Dimensions"]
    namespaces = {"svc": ["svc"]}
    assert r.response_actions([document], namespaces, tmp_path) == {
        "svc:ListThings": {"GetThing": {"action": "svc:GetThing", "keys": ["svc:Dimensions"]}}}
    document["Actions"].pop()
    with pytest.raises(ValueError, match="documented selector differs"):
        r.response_actions([document], namespaces, tmp_path)


def test_a_response_selector_value_needs_another_action_of_its_namespace_and_its_keys():
    operations = {"svc:ListThings": {}, "svc:GetThing": {}, "other:GetThing": {}}
    given = {"action": "svc:GetThing", "keys": ["svc:Dimensions"]}
    assert r._response_action_problems({"svc:ListThings": {"GetThing": given}}, operations) == []
    for broken in ({**given, "action": "svc:ListThings"}, {**given, "action": "other:GetThing"},
                   {**given, "action": "svc:Unlisted"}, {**given, "keys": []}, {**given, "keys": ["other:Key"]},
                   ["svc:Dimensions"]):
        assert len(r._response_action_problems({"svc:ListThings": {"GetThing": broken}}, operations)) == 1
    assert len(r._response_action_problems({"svc:Unlisted": {"GetThing": given}}, operations)) == 1


def test_a_row_only_some_clients_read_applies_to_the_requests_of_their_apis():
    # SES v1 (Query) and v2 (REST) share the `email` endpoint and the operation's name; v1's request has a `SourceArn`,
    # v2's a `FromArn`. Each row names the APIs it is read for, so a v2 request never reads v1's member.
    v1 = model({"SendThing": {"SourceArn": "String", "ThingName": "String"}}, protocol="query")
    v2 = model({"SendThing": {"FromArn": "String", "ThingName": "String"}}, protocol="rest-json")
    v1["metadata"].update(apiVersion="2010-12-01", endpointPrefix="email")
    v2["metadata"].update(apiVersion="2019-09-27", endpointPrefix="email")
    models = {"svc": v1, "svcv2": v2}
    formats = {"thing": FORMATS["thing"]}
    read = r.by_client("svc:SendThing", models, lambda chosen: r.read_resources("svc:SendThing", ["thing"], formats,
                                                                               chosen), formats)
    assert {row.get("arn"): row.get("apis") for row in read if "arn" in row} == {
        "SourceArn": ["query/2010-12-01"], "FromArn": ["rest-json/2019-09-27"]}
    # A row every client reads is read for all of them once the entry is done.
    named = r.with_read_apis({"resources": read}, "svc:SendThing", models)["resources"]
    assert [row["apis"] for row in named if "fill" in row] == [["query/2010-12-01", "rest-json/2019-09-27"]]
    # A model giving several protocols is read for each.
    v2["metadata"]["protocols"] = ["rest-json", "rest-xml"]
    assert r.apis_of(models, ["svcv2"]) == ["rest-json/2019-09-27", "rest-xml/2019-09-27"]


def test_an_older_api_version_is_read_only_for_an_operation_no_newer_version_has():
    # Floci serves every version by its latest's handler, which reads what the latest reads: EventBridge's 2014-02-03
    # reading (no event bus, the default one's rule) would apply to a request naming a custom bus too, and an EC2
    # DeleteKeyPair declaring 2014-09-01 still deletes the key its KeyPairId names.
    latest = model({"DeleteRule": {"Name": "String", "EventBusName": "String"}})
    older = model({"DeleteRule": {"Name": "String"}, "Gone": {"Name": "String"}})
    oldest = model({"Gone": {"Name": "String"}})
    models = {"svc": latest, "svc@2014-02-03": older, "svc@2013-01-01": oldest}
    assert list(r.told_apart(models, "DeleteRule")) == ["svc", "svc@2013-01-01"]
    # An operation only older versions have is read as the newest of them reads it.
    assert list(r.told_apart(models, "Gone")) == ["svc", "svc@2014-02-03"]
    # Whatever the protocol: a Query request names its version, but the handler reads it as the latest's.
    for protocol in ("query", "ec2", "rest-json"):
        named = model({"DeleteRule": {"Name": "String"}}, protocol=protocol)
        assert list(r.told_apart({"svc": latest, "svc@2014-02-03": named}, "DeleteRule")) == ["svc"], protocol
    # Another client of the namespace is never left out.
    assert list(r.told_apart({"svc": latest, "svcv2": older}, "DeleteRule")) == ["svc", "svcv2"]


def test_a_row_is_read_for_the_clients_whose_input_has_its_member_paths():
    # API Gateway v1's request names its API by restApiId, v2's by ApiId: each row is its own client's.
    v1 = model({"Create": {"restApiId": "String", "Layers": "Strings"}}, protocol="rest-json")
    v2 = model({"Create": {"ApiId": "String"}}, protocol="rest-json")
    v2["metadata"]["apiVersion"] = "2018-11-29"
    models = {"svc": v1, "svcv2": v2}
    entry = {"resources": [{"type": "api", "fill": {"ApiId": "restApiId"}},
                           {"type": "api", "fill": {"ApiId": "ApiId"}},
                           {"types": ["layer"], "arn": "Layers[]"},
                           {"type": "api", "fill": {}, "made": True}]}
    read = r.with_read_apis(entry, "svc:Create", models)["resources"]
    assert [row["apis"] for row in read] == [r.apis_of(models, ["svc"]), r.apis_of(models, ["svcv2"]),
                                             r.apis_of(models, ["svc"]), r.apis_of(models, ["svc", "svcv2"])]
    # A row no client's input has the member paths of is read for every client having the operation.
    alone = {"resources": [{"types": ["thing"], "arn": "Gone"}]}
    assert r.with_read_apis(alone, "svc:Create", {"svc": v1})["resources"][0]["apis"] == r.apis_of({"svc": v1}, ["svc"])


def test_a_member_path_is_had_step_by_step_through_lists_and_maps_and_by_what_finds_the_resource():
    built = model({"Run": {"Placement": "Placement", "Items": "Strings"}})
    built["shapes"]["Placement"] = {"type": "structure", "members": {"GroupName": {"shape": "String"}}}
    assert r.has_members(built, "Run", {"type": "group", "fill": {"GroupName": "Placement.GroupName"}})
    assert not r.has_members(built, "Run", {"type": "group", "fill": {"GroupName": "Placement.Other"}})
    assert r.has_members(built, "Run", {"types": ["item"], "arn": "Items[]"})
    assert not r.has_members(built, "Run", {"types": ["item"], "arn": "Items{}"})
    assert not r.has_members(built, "Run", {"type": "group", "fill": {}, "find": ["Missing"]})
    assert r.has_members(built, "Run", {"type": "group", "fill": {}, "made": True})
    assert not r.has_members(built, "Gone", {"types": ["item"], "arn": "Items[]"})


def test_every_row_names_the_apis_it_is_read_for():
    document = good_document()
    assert r.validate(document) == []
    for apis in (None, [], ["json"], ["json/2020-01-01", "json/2020-01-01"], ["rest-json/2020-01-01", "json/2020-01-01"]):
        broken = good_document()
        row = broken["operations"]["svc:A"]["resources"][0]
        if apis is None:
            del row["apis"]
        else:
            row["apis"] = apis
        assert any("no protocol and API version" in problem for problem in r.validate(broken)), apis


# The file the Responses API's fetcher vendors, as far as the reader reads it: the stored-response routes, the type the
# page says they are on, and the one project the endpoint takes.
ROUTED = {"_source": {"page": "https://docs.aws.amazon.com/bedrock/latest/userguide/inference-responses-api.html"},
          "authorized": {"on": "project", "routes": [
              {"method": "GET", "path": "/openai/v1/responses/{id}", "action": "bedrock:GetInvoke"},
              {"method": "POST", "path": "/openai/v1/responses/{id}/cancel", "action": "bedrock:CancelInvoke"}]},
          "project": {"id": "default"}}
PROJECT = "arn:${Partition}:bedrock:${Region}:${Account}:project/${ResourceId}"
ON_PROJECT = {"bedrock:GetInvoke": ["project"], "bedrock:CancelInvoke": ["project"]}


def test_a_routed_endpoints_operation_is_checked_on_the_one_resource_its_page_says_it_takes():
    found = r.routed_operations({"bedrock": {"project": PROJECT}}, ON_PROJECT, {"bedrock"},
                                {"bedrock-runtime-openai": ROUTED})

    assert found == {
        action: {"action": action, "types": ["project"],
                 "resources": [{"type": "project", "fill": {}, "fixed": {"ResourceId": "default"}}]}
        for action in ("bedrock:GetInvoke", "bedrock:CancelInvoke")}


@pytest.mark.parametrize(("formats", "acted"), [
    # The reference gives the action another type besides, or does not list it.
    ({"bedrock": {"project": PROJECT}}, {**ON_PROJECT, "bedrock:GetInvoke": ["inference-profile", "project"]}),
    ({"bedrock": {"project": PROJECT}}, {"bedrock:CancelInvoke": ["project"]}),
    # The type's format has no variable of its own to take the ID, or two, or there is none.
    ({"bedrock": {"project": "arn:${Partition}:bedrock:${Region}:${Account}:project"}}, ON_PROJECT),
    ({"bedrock": {"project": "arn:${Partition}:bedrock:${Region}:${Account}:project/${ProjectId}/${ResourceId}"}},
     ON_PROJECT),
    ({}, ON_PROJECT),
])
def test_a_routed_operation_the_reference_does_not_bear_out_is_refused(formats, acted):
    with pytest.raises(ValueError, match="which the Service Reference gives the types"):
        r.routed_operations(formats, acted, {"bedrock"}, {"bedrock-runtime-openai": ROUTED})


# The file the Claude Managed Agents fetcher vendors, as far as the reader reads it: the base URL's path, what the page
# says operations are authorized on, the header naming a request's project and the default project's ID, and routes.
MANAGED = {"_source": {"page": "https://docs.aws.amazon.com/bedrock/latest/userguide/"
                               "claude-managed-agents-bedrock-api-reference.html"},
           "endpoint": {"path": "/anthropic/v1"},
           "naming": {"on": {"lists": "project", "creates": "*"}},
           "project": {"header": "anthropic-workspace-id", "default": {"id": "default"}},
           "authorized": {"routes": [
               {"method": "POST", "path": "/anthropic/v1/agents", "action": "bedrock:CreateAnthropicAgent"},
               {"method": "GET", "path": "/anthropic/v1/agents", "action": "bedrock:ListAnthropicAgents"},
               {"method": "GET", "path": "/anthropic/v1/memory_stores/{id}/memories/{memory_id}",
                "action": "bedrock:GetAnthropicMemory"},
               {"method": "GET", "path": "/anthropic/v1/bedrock/encryption_configuration",
                "action": "bedrock:GetAnthropicEncryptionConfiguration"}]}}
IN_PROJECT = "arn:${Partition}:bedrock:${Region}:${Account}:project/${ProjectId}/"
MANAGED_FORMATS = {"bedrock": {
    "project": PROJECT,
    "anthropic-agent": IN_PROJECT + "anthropic-agent/${AgentId}",
    "anthropic-memory-store": IN_PROJECT + "anthropic-memory-store/${MemoryStoreId}",
    "anthropic-encryption-configuration": IN_PROJECT + "anthropic-encryption-configuration/default",
    "agentcore-gateway": "arn:${Partition}:bedrock-agentcore:${Region}:${Account}:gateway/${GatewayId}"}}
MANAGED_TYPES = {"bedrock:CreateAnthropicAgent": ["agentcore-gateway", "anthropic-agent"],
                 "bedrock:ListAnthropicAgents": ["project"],
                 "bedrock:GetAnthropicMemory": ["anthropic-memory-store"],
                 "bedrock:GetAnthropicEncryptionConfiguration": ["anthropic-encryption-configuration"]}


def in_project(kind: str, fill: dict[str, str], variable: str = "ProjectId", fixed: dict[str, str] | None = None,
               alone: str | None = None):
    """The two rows of a Claude Managed Agents resource: in the default project without the header, and in the one
    the header names, as an ID or a project ARN, with it; each, of one of an action's several routes, only where the
    request gives the member that route alone locates (`alone`)."""
    unless = {alone: [None]} if alone else {}
    return [{"type": kind, "fill": fill, "fixed": {variable: "default", **(fixed or {})},
             "when": {"anthropic_workspace_id": [None]}, **({"unless": unless} if unless else {})},
            {"type": kind, "fill": dict(sorted({variable: "anthropic_workspace_id", **fill}.items())),
             "arnOf": {"anthropic_workspace_id": "project"}, **({"fixed": fixed} if fixed else {}),
             "unless": dict(sorted({"anthropic_workspace_id": [None], **unless}.items()))}]


def test_a_routed_endpoints_operation_is_checked_in_the_project_its_header_names():
    found = r.routed_operations(MANAGED_FORMATS, MANAGED_TYPES, {"bedrock"}, {"bedrock-anthropic": MANAGED})

    assert found == {
        # A create is on its type's prefix in the project; the gateway its body names is no type the route names.
        "bedrock:CreateAnthropicAgent": {
            "action": "bedrock:CreateAnthropicAgent", "types": ["agentcore-gateway", "anthropic-agent"],
            "resources": in_project("anthropic-agent", {}, fixed={"AgentId": "*"})},
        # A list is on the project itself, whose own variable the header fills.
        "bedrock:ListAnthropicAgents": {
            "action": "bedrock:ListAnthropicAgents", "types": ["project"],
            "resources": in_project("project", {}, "ResourceId")},
        # A memory is checked on the store the first label names.
        "bedrock:GetAnthropicMemory": {
            "action": "bedrock:GetAnthropicMemory", "types": ["anthropic-memory-store"],
            "resources": in_project("anthropic-memory-store", {"MemoryStoreId": "id"})},
        # The one configuration of a project has no variable of its own.
        "bedrock:GetAnthropicEncryptionConfiguration": {
            "action": "bedrock:GetAnthropicEncryptionConfiguration", "types": ["anthropic-encryption-configuration"],
            "resources": in_project("anthropic-encryption-configuration", {})},
    }


@pytest.mark.parametrize(("route", "types"), [
    # A label following a collection no type of the action names.
    ({"method": "GET", "path": "/anthropic/v1/widgets/{id}", "action": "bedrock:GetAnthropicAgent"},
     ["anthropic-agent"]),
    # A list the reference gives another type than the project, and a create of a type it does not give.
    ({"method": "GET", "path": "/anthropic/v1/agents", "action": "bedrock:ListAnthropicAgents"}, ["anthropic-agent"]),
    ({"method": "POST", "path": "/anthropic/v1/sessions", "action": "bedrock:CreateAnthropicSession"},
     ["anthropic-agent"]),
    # A route of no label that is neither a list nor a create, on a type of its own variable, or on one of none
    # beside a type of its own variable.
    ({"method": "POST", "path": "/anthropic/v1/agents", "action": "bedrock:StartAnthropicAgent"}, ["anthropic-agent"]),
    ({"method": "GET", "path": "/anthropic/v1/bedrock/encryption_configuration",
      "action": "bedrock:GetAnthropicEncryptionConfiguration"},
     ["anthropic-agent", "anthropic-encryption-configuration"]),
])
def test_a_routed_operation_no_one_type_of_its_project_is_left_for_is_refused(route, types):
    source = {**MANAGED, "authorized": {"routes": [route]}}
    with pytest.raises(ValueError, match="in a project the route names, not one"):
        r.routed_operations(MANAGED_FORMATS, {route["action"]: types}, {"bedrock"}, {"bedrock-anthropic": source})


TAGGED = {**MANAGED, "authorized": {"routes": []}, "tags": {"rows": [
    {"name": "Tag an agent or memory store", "action": "bedrock:TagResource",
     "routes": [{"method": "POST", "path": "/anthropic/v1/agents/{id}/tags"},
                {"method": "POST", "path": "/anthropic/v1/memory_stores/{id}/tags"}]}]}}
# The shared tagging action acts on types of other models too, which no tag route names.
TAG_TYPES = {"bedrock:TagResource": ["agent", "anthropic-agent", "anthropic-memory-store", "project"]}


def test_a_routed_tag_rows_routes_are_each_checked_on_their_own_type_where_the_request_gives_their_member():
    found = r.routed_operations({"bedrock": {**MANAGED_FORMATS["bedrock"], "agent": "arn:${Partition}:bedrock:"
                                             "${Region}:${Account}:agent/${AgentId}"}},
                                TAG_TYPES, {"bedrock"}, {"bedrock-anthropic": TAGGED})

    # An agent's tag route reads an agent, by the member it alone locates, and no memory store, and the other way
    # round, so a request of one route is not checked on the other's type.
    assert found == {"bedrock:TagResource": {
        "action": "bedrock:TagResource", "types": TAG_TYPES["bedrock:TagResource"],
        "resources": [*in_project("anthropic-agent", {"AgentId": "agents_id"}, alone="agents_id"),
                      *in_project("anthropic-memory-store", {"MemoryStoreId": "memory_stores_id"},
                                  alone="memory_stores_id")]}}


def test_a_routed_tag_row_whose_route_locates_no_label_of_its_own_is_refused():
    untold = {**TAGGED, "tags": {"rows": [{**TAGGED["tags"]["rows"][0], "routes": [
        {"method": "POST", "path": "/anthropic/v1/agents/tags"},
        {"method": "POST", "path": "/anthropic/v1/memory_stores/tags"}]}]}}
    with pytest.raises(ValueError, match="one of its routes, which locates no label of its own"):
        r.routed_operations(MANAGED_FORMATS, TAG_TYPES, {"bedrock"}, {"bedrock-anthropic": untold})


def test_a_routed_tag_row_on_an_endpoint_naming_no_project_is_refused():
    source = {**ROUTED, "tags": {"rows": [{"action": "bedrock:GetInvoke", "routes": ROUTED["authorized"]["routes"]}]}}
    with pytest.raises(ValueError, match="2 routes as bedrock:GetInvoke, on an endpoint naming no project"):
        r.routed_operations({"bedrock": {"project": PROJECT}}, ON_PROJECT, {"bedrock"},
                            {"bedrock-runtime-openai": source})


WORKSPACE = "arn:${Partition}:aps:${Region}:${Account}:workspace/${WorkspaceId}"
# The file the AMP Prometheus-compatible APIs' fetcher vendors, as far as the reader reads it: no type its routes are
# authorized on and no project, each API with its action and routes.
PROMETHEUS = {"_source": {"page": "https://docs.aws.amazon.com/service-authorization/latest/reference/list_amp.html"},
              "endpoint": {"endpointPrefix": "aps-workspaces", "signingName": "aps", "path": ""},
              "authorized": {"apis": [
                  {"name": "QueryMetrics", "action": "aps:QueryMetrics", "routes": [
                      {"method": "GET", "path": "/workspaces/{workspaceId}/api/v1/query"},
                      {"method": "POST", "path": "/workspaces/{workspaceId}/api/v1/query_range"}]},
                  {"name": "DeleteAlertManagerSilence", "action": "aps:DeleteAlertManagerSilence", "routes": [
                      {"method": "DELETE",
                       "path": "/workspaces/{workspaceId}/alertmanager/api/v2/silence/{silenceID}"}]}]}}
ON_WORKSPACE = {"aps:QueryMetrics": ["workspace"], "aps:DeleteAlertManagerSilence": ["workspace"]}


def test_a_routed_apis_routes_are_checked_on_the_one_type_its_action_takes_filled_from_the_label_naming_it():
    found = r.routed_operations({"aps": {"workspace": WORKSPACE}}, ON_WORKSPACE, {"aps"},
                                {"aps-prometheus": PROMETHEUS})

    # Each route's workspace is the label after /workspaces; the silence's ID names no resource of the action's.
    assert found == {action: {"action": action, "types": ["workspace"],
                              "resources": [{"type": "workspace", "fill": {"WorkspaceId": "workspaceId"}}]}
                     for action in ON_WORKSPACE}


@pytest.mark.parametrize(("formats", "acted", "path", "message"), [
    # The reference gives the action no type or two, or the type's format has no variable of its own.
    ({"workspace": WORKSPACE}, {**ON_WORKSPACE, "aps:QueryMetrics": ["workspace", "rulegroupsnamespace"]}, None,
     "which the Service Reference gives the types"),
    ({"workspace": WORKSPACE}, {"aps:DeleteAlertManagerSilence": ["workspace"]}, None,
     "which the Service Reference gives the types None"),
    ({"workspace": "arn:${Partition}:aps:${Region}:${Account}:workspace"}, ON_WORKSPACE, None,
     "not one whose format has one variable of its own"),
    # A route naming its workspace after no collection named workspaces, or in no label of its own.
    ({"workspace": WORKSPACE}, ON_WORKSPACE, "/ws/{workspaceId}/api/v1/query", "names no one label after the"),
    ({"workspace": WORKSPACE}, ON_WORKSPACE, "/workspaces/ws-{workspaceId}/api/v1/query",
     "names no one label after the"),
])
def test_a_routed_api_the_reference_does_not_bear_out_or_whose_route_names_no_resource_is_refused(formats, acted,
                                                                                                 path, message):
    source = PROMETHEUS
    if path is not None:
        query = {**PROMETHEUS["authorized"]["apis"][0], "routes": [{"method": "GET", "path": path}]}
        source = {**PROMETHEUS, "authorized": {"apis": [query]}}
    with pytest.raises(ValueError, match=message):
        r.routed_operations({"aps": formats}, acted, {"aps"}, {"aps-prometheus": source})


def test_a_routed_actions_resources_follow_botocore_s_own_where_botocore_has_the_operation():
    own = {"action": "bedrock:TagResource", "types": ["agent", "anthropic-agent"],
           "resources": [{"types": ["agent"], "arn": "resourceArn", "endpoint": "bedrock-agent",
                          "apis": ["rest-json/2023-06-05"]}]}
    routed = {"action": "bedrock:TagResource", "types": ["agent", "anthropic-agent"],
              "resources": in_project("anthropic-agent", {"AgentId": "agents_id"}, alone="agents_id")}
    assert r.with_routed(own, routed) == {**own, "resources": own["resources"] + routed["resources"]}
    assert r.with_routed(None, routed) == routed
    with pytest.raises(ValueError, match="botocore's operation acts on"):
        r.with_routed({**own, "types": ["agent"]}, routed)


def test_a_routed_endpoints_actions_are_those_of_the_namespaces_read():
    sources = {"bedrock-runtime-openai": ROUTED}
    assert r.routed_actions(None, {"bedrock-anthropic": TAGGED}) == {"bedrock:TagResource"}
    assert r.routed_actions(None, sources) == {"bedrock:GetInvoke", "bedrock:CancelInvoke"}
    assert r.routed_actions({"bedrock"}, sources) == {"bedrock:GetInvoke", "bedrock:CancelInvoke"}
    assert r.routed_actions({"svc"}, sources) == set()


def test_a_routed_endpoint_of_a_namespace_the_file_does_not_read_gives_no_operation():
    assert r.routed_operations({}, {}, {"svc"}, {"bedrock-runtime-openai": ROUTED}) == {}


def unversioned(document: dict) -> list[str]:
    return [problem for problem in r.validate(document) if "no protocol and API version" in problem]


def test_a_routed_operations_rows_alone_name_no_apis_as_their_page_gives_none(monkeypatch):
    monkeypatch.setattr(r, "routed_sources", lambda: {"svc-routed": {"authorized": {"routes": [
        {"action": "svc:A", "method": "GET", "path": "/v1/things/{id}"}]}}})
    document = good_document()
    botocore, routed = document["operations"]["svc:A"]["resources"][0], {"type": "thing", "fill": {"ThingName": "id"}}
    document["operations"]["svc:A"]["resources"].append(routed)
    assert r.validate(document) == []
    # A row of another operation names its APIs, and so does a row of botocore's beside the routed ones.
    del document["operations"]["svc:B"]["resources"][0]["apis"]
    assert unversioned(document) == [
        f"svc:B reads {document['operations']['svc:B']['resources'][0]!r} for no protocol and API version it names "
        f"(`apis`)"]
    document["operations"]["svc:B"] = good_document()["operations"]["svc:B"]
    del botocore["apis"]
    assert unversioned(document) == [f"svc:A reads {botocore!r} for no protocol and API version it names (`apis`)"]
    botocore["apis"] = ["json"]
    assert unversioned(document) == [f"svc:A reads {botocore!r} for no protocol and API version it names (`apis`)"]
    botocore["apis"] = ["json/2020-01-01"]
    # A row reading a member its action's routes do not locate, or nothing beside botocore's, is none of theirs.
    for row in ({"type": "thing", "fill": {"ThingName": "ThingName"}}, {"type": "thing", "fill": {"ThingName": "id"},
                                                                         "unless": {"ThingName": [None]}},
                {"type": "thing", "fill": {}, "fixed": {"ThingName": "default"}}):
        document["operations"]["svc:A"]["resources"][1] = row
        assert unversioned(document) == [f"svc:A reads {row!r} for no protocol and API version it names (`apis`)"]
    # A routed operation botocore does not share takes one reading nothing (Amazon Bedrock's stored responses).
    document["operations"]["svc:A"]["resources"] = [{"type": "thing", "fill": {}, "fixed": {"ThingName": "default"}}]
    assert r.validate(document) == []


@pytest.mark.parametrize("resources", ["rows", 7, [None], ["row"], [{"type": "thing", "fill": ["id"]}],
                                       [{"type": "thing", "fill": {"ThingName": ["id"]}}]])
def test_a_routed_operations_rows_that_are_no_rows_are_refused_as_any_are(monkeypatch, resources):
    monkeypatch.setattr(r, "routed_sources", lambda: {"svc-routed": {"authorized": {"routes": [
        {"action": "svc:A", "method": "GET", "path": "/v1/things/{id}"}]}}})
    document = good_document()
    document["operations"]["svc:A"]["resources"] = resources
    assert any(problem.startswith("svc:A ") for problem in r.validate(document))


@pytest.fixture
def isolated(monkeypatch):
    monkeypatch.setattr(r, "NAMESPACES", ("svc",))
    monkeypatch.setattr(r, "NOT_COVERED", {"later": "a later batch"})
    monkeypatch.setattr(r, "MEASURED", {})
    monkeypatch.setattr(r, "STATEMENT_SOURCES", {})
    monkeypatch.setattr(r, "ROLE_STATEMENT_SOURCES", {})
    monkeypatch.setattr(r, "PATH_SOURCES", {})
    monkeypatch.setattr(r, "PERMISSION_SOURCES", {})
    monkeypatch.setattr(r, "ACCESS_POINT_SOURCES", {})
    monkeypatch.setattr(r, "RECORD_FORWARDED_SOURCES", {})
    monkeypatch.setattr(r, "verify_sources", lambda sources, fetchers: [])
    monkeypatch.setattr(r, "verify_required_type_source", list)
    monkeypatch.setattr(r, "verify_smithy_source", list)
    monkeypatch.setattr(r, "KEY_RESOURCE_SOURCES", ())
    monkeypatch.setattr(r, "DEFAULT_SOURCES", ())
    monkeypatch.setattr(r, "ALIKE_SOURCES", ())
    rest_models(monkeypatch, {})
    return monkeypatch


def rest_models(monkeypatch, scopes: dict[str, str]):
    """The REST models whose routes are read, each under the namespace its model signs for, as a test's botocore holds them."""
    monkeypatch.setattr(r, "REST_CLIENTS", tuple(scopes))
    monkeypatch.setattr(r, "rest_scopes", lambda data: dict(scopes))


def write_models(root, models: dict[str, dict]):
    for name, value in models.items():
        directory = root / name / "2020-01-01"
        directory.mkdir(parents=True)
        (directory / "service-2.json").write_text(json.dumps(value), encoding="utf-8")


def tables_model() -> dict:
    """A rest-json model naming a table by its table bucket's ARN, its namespace and its name, as S3 Tables does: in its
    path, documented as the table's name or holding a `TableName`, and in `GetTable`'s query string beside an optional
    `tableArn`."""
    def table_members(location: str, name_doc: str) -> dict:
        return {"tableBucketARN": {"shape": "TableBucketARN", "location": location, "locationName": "tableBucketARN",
                                   "documentation": "<p>The Amazon Resource Name (ARN) of the table bucket that "
                                                    "contains the table.</p>"},
                "namespace": {"shape": "NamespaceName", "location": location, "locationName": "namespace",
                              "documentation": "<p>The namespace associated with the table.</p>"},
                "name": {"shape": "TableName", "location": location, "locationName": "name",
                         "documentation": name_doc}}
    get = table_members("querystring", "<p>The name of the table.</p>")
    get["tableArn"] = {"shape": "TableARN", "location": "querystring", "locationName": "tableArn",
                       "documentation": "<p>The Amazon Resource Name (ARN) of the table.</p>"}
    return {"metadata": {"apiVersion": "2020-01-01", "protocol": "rest-json"},
            "operations": {
                "DeleteTable": {"http": {"method": "DELETE",
                                         "requestUri": "/tables/{tableBucketARN}/{namespace}/{name}"},
                                "input": {"shape": "DeleteIn"}},
                "GetTablePolicy": {"http": {"method": "GET",
                                            "requestUri": "/tables/{tableBucketARN}/{namespace}/{name}/policy"},
                                   "input": {"shape": "PolicyIn"}},
                "GetTable": {"http": {"method": "GET", "requestUri": "/get-table"}, "input": {"shape": "GetIn"}},
                "GetTableBucket": {"http": {"method": "GET", "requestUri": "/buckets/{tableBucketARN}"},
                                   "input": {"shape": "BucketIn"}}},
            "shapes": {
                "DeleteIn": {"type": "structure", "required": ["tableBucketARN", "namespace", "name"],
                             "members": table_members("uri", "<p>The name of the table.</p>")},
                "PolicyIn": {"type": "structure", "required": ["tableBucketARN", "namespace", "name"],
                             "members": table_members("uri", "<p>The table name.</p>")},
                "GetIn": {"type": "structure", "members": get},
                "BucketIn": {"type": "structure", "required": ["tableBucketARN"],
                             "members": {"tableBucketARN": table_members("uri", "")["tableBucketARN"]}},
                "TableBucketARN": {"type": "string", "pattern": "(arn:aws[-a-z0-9]*:[a-z0-9]+:[-a-z0-9]*:[0-9]{12}"
                                                                ":bucket/[a-z0-9_-]{3,63})"},
                "TableARN": {"type": "string", "pattern": "(arn:aws[-a-z0-9]*:[a-z0-9]+:[-a-z0-9]*:[0-9]{12}"
                                                          ":bucket/[a-z0-9_-]{3,63}/table/[0-9a-f_-]{36})"},
                "NamespaceName": {"type": "string"},
                "TableName": {"type": "string"}}}


def test_a_type_ending_in_a_minted_id_is_found_by_the_path_members_naming_it():
    formats = {"Table": "arn:${Partition}:s3tables:${Region}:${Account}:bucket/${TableBucketName}/table/${TableID}",
               "TableBucket": "arn:${Partition}:s3tables:${Region}:${Account}:bucket/${TableBucketName}"}
    models = {"s3tables": tables_model()}
    found = {"type": "Table", "fill": {}, "find": ["tableBucketARN", "namespace", "name"]}

    def resources(operation: str, types: list[str]) -> list[dict]:
        return r.entry_for(f"s3tables:{operation}", {"action": f"s3tables:{operation}", "types": types},
                           formats, models, {})["resources"]

    # Its table bucket's ARN scopes the table rather than holding the table's ARN, and the table's name fills no
    # variable of the bucket: the table is found by all three, documented as its name or holding a `TableName`.
    assert resources("DeleteTable", ["Table"]) == [found]
    assert resources("GetTablePolicy", ["Table"]) == [found]
    # The same from a query string, unless the request gives the table's own ARN.
    assert resources("GetTable", ["Table"]) == [{"types": ["Table"], "arn": "tableArn"},
                                                dict(found, when={"tableArn": [None]})]
    # A type its ARN member holds, of one variable, is read as before.
    assert resources("GetTableBucket", ["TableBucket"]) == [{"types": ["TableBucket"], "arn": "tableBucketARN"}]


def test_a_create_making_a_type_nested_under_its_parent_names_it_from_the_parents_arn():
    formats = {"Table": "arn:${Partition}:s3tables:${Region}:${Account}:bucket/${TableBucketName}/table/${TableID}",
               "TableBucket": "arn:${Partition}:s3tables:${Region}:${Account}:bucket/${TableBucketName}"}
    # The table's format is the bucket's whole with a word of its own and the table's id, so a create acting on the
    # bucket makes a table under it, whose tags are checked there.
    assert r.child_id(formats["Table"], formats["TableBucket"]) == "TableID"
    assert r.creates_for("s3tables:CreateTable", ["TableBucket"], formats,
                         members("tableBucketARN", "namespace", "name")) == [
        {"type": "Table", "parent": "TableBucket", "arn": "tableBucketARN"}]
    # A namespace is no type of its own here, so creating one makes nothing.
    assert r.creates_for("s3tables:CreateNamespace", ["TableBucket"], formats,
                         members("tableBucketARN", "namespace")) == []
    # The same word with no word of the child's own between is no child.
    assert r.child_id("arn:${Partition}:svc:${Region}:${Account}:thing/${ThingName}/${PartId}",
                      "arn:${Partition}:svc:${Region}:${Account}:thing/${ThingName}") is None


def test_a_member_documented_as_stored_as_a_lowercase_string_fills_its_variable_in_lower_case(isolated, tmp_path):
    formats = {"group": "arn:${Partition}:svc:${Region}:${Account}:group:${GroupName}",
               "thing": "arn:${Partition}:svc:${Region}:${Account}:thing:${ThingId}"}
    api = model({"CreateGroup": {"GroupName": "String"}, "GetThing": {"ThingId": "String"}})
    api["shapes"]["CreateGroupIn"]["members"]["GroupName"]["documentation"] = (
        "<p>The name of the group. This value is stored as a lowercase string.</p>")
    api["shapes"]["GetThingIn"]["members"]["ThingId"]["documentation"] = "<p>The id of the thing.</p>"
    write_models(tmp_path, {"svc": api})
    document = r.build([reference("svc", {"CreateGroup": ["group"], "GetThing": ["thing"]}, formats)], "test",
                       tmp_path, "botocore test")
    assert document["lowercasedVariables"] == {"svc": {"group": ["GroupName"]}}
    assert r.derive(document, tmp_path) == []
    document["lowercasedVariables"] = {}
    assert any("lowercasedVariables differs from botocore" in problem for problem in r.derive(document, tmp_path))
    document["lowercasedVariables"] = {"svc": {"group": ["Account"]}}
    assert r.validate(document) == ["lowercasedVariables names no ARN variables for svc:group"]


def suffixed_model(documentation: str) -> dict:
    api = model({"DeleteLogGroup": {"name": "String"}})
    api["shapes"]["LogGroup"] = {"type": "structure", "members": {"arn": {"shape": "String",
                                                                         "documentation": documentation}}}
    api["shapes"]["LogGroupName"] = {"type": "string", "pattern": "[a-z]+"}
    return api


SUFFIXED = ("<p>The Amazon Resource Name (ARN) of the log group. This version of the ARN includes a trailing "
            "<code>:*</code> after the log group name. </p> <p>Use this version to refer to the ARN in IAM policies when "
            "specifying permissions for most API actions. The exception is when specifying permissions for "
            '<a href="https://docs/API_TagResource.html">TagResource</a>, <a>UntagResource</a>, and '
            "<a>ListTags</a>. The permissions for those three actions require the ARN version that doesn't include a "
            "trailing <code>:*</code>.</p>")


def test_an_arn_documented_with_a_suffix_is_named_by_it_for_every_action_but_the_excepted(isolated, tmp_path):
    formats = {"log-group": "arn:${Partition}:svc:${Region}:${Account}:log-group:${LogGroupName}",
               "stream": "arn:${Partition}:svc:${Region}:${Account}:log-group:${LogGroupName}:log-stream:${Name}"}
    actions = {"DeleteLogGroup": ["log-group"], "TagResource": ["log-group"], "UntagResource": ["log-group"],
               "ListTags": ["log-group"], "PutEvents": ["stream"], "DescribeStreams": ["log-group"]}
    write_models(tmp_path, {"svc": suffixed_model(SUFFIXED)})
    document = r.build([reference("svc", actions, formats)], "test", tmp_path, "botocore test")
    assert document["suffixedFormats"] == {
        "svc": {"log-group": {"suffix": ":*", "name": "[a-z]+", "actions": ["DeleteLogGroup", "DescribeStreams"]}}}
    assert r.derive(document, tmp_path) == []
    document["suffixedFormats"] = {}
    assert any("suffixedFormats differ from botocore" in problem for problem in r.derive(document, tmp_path))
    for entry in ({"suffix": "", "name": "a", "actions": ["DeleteLogGroup"]},
                  {"suffix": ":*", "name": "", "actions": ["DeleteLogGroup"]},
                  {"suffix": ":*", "name": "a", "actions": []}, {"suffix": ":*", "name": "a", "actions": ["PutEvents"]},
                  {"suffix": ":*", "actions": ["DeleteLogGroup"]}):
        document["suffixedFormats"] = {"svc": {"log-group": entry}}
        assert any(problem.startswith("suffixedFormats is not") for problem in r.validate(document)), entry


@pytest.mark.parametrize("said, instead", [
    ("for most API actions", "for some API actions"), ("of the log group. This", "of the thing. This"),
    ("<a>ListTags</a>", "<a>ListEverything</a>")])
def test_an_arn_suffix_documented_in_other_words_is_refused(isolated, tmp_path, said, instead):
    write_models(tmp_path, {"svc": suffixed_model(SUFFIXED.replace(said, instead))})
    listed = {"svc": {action: ["log-group"] for action in ("TagResource", "UntagResource", "ListTags")}}
    with pytest.raises(ValueError, match="an ARN with a suffix, but its type or the actions"):
        r.suffixed_formats({"svc": ["svc"]}, tmp_path, {"svc": {"log-group": "arn:${LogGroupName}"}}, listed)


def test_an_arn_member_a_raw_message_header_stands_in_for_names_the_header_and_the_member_holding_it(isolated,
                                                                                                    tmp_path):
    # SES's SendRawEmail documents SourceArn as one an X-header of the raw message stands in for, and RawMessage.Data
    # as the raw message that may carry X-headers; v2's SendEmail documents FromEmailAddressIdentityArn as overriding
    # two, and Content.Raw.Data as the raw email message.
    formats = {"thing": FORMATS["thing"]}
    api = model({"SendThing": {"SourceArn": "String", "RawMessage": "RawMessage"}, "GetThing": {"ThingArn": "String"},
                 "SendOther": {"FromIdArn": "String", "Content": "Content"}}, protocol="query")
    api["shapes"]["Blob"] = {"type": "blob"}
    api["shapes"]["Content"] = {"type": "structure", "members": {"Raw": {"shape": "RawContent"}}}
    api["shapes"]["RawContent"] = {"type": "structure", "members": {"Data": {"shape": "Blob", "documentation": (
        "<p>The raw email message. The message has to meet the following criteria:</p>")}}}
    api["shapes"]["SendOtherIn"]["members"]["FromIdArn"]["documentation"] = (
        "<p>This parameter is used only for sending authorization. For Raw emails, the <code>FromIdArn</code> value "
        "overrides the X-SVC-SOURCE-ARN and X-SVC-FROM-ARN headers specified in raw email message content.</p>")
    api["shapes"]["RawMessage"] = {"type": "structure", "members": {"Data": {"shape": "Blob", "documentation": (
        "<p>If you are using <code>SendRawEmail</code> with sending authorization, you can include X-headers in the "
        "raw message to specify the \"Source,\" \"From,\" and \"Return-Path\" addresses.</p>")}}}
    sentence = ("<p>Instead of using this parameter, you can use the X-header <code>X-SVC-SOURCE-ARN</code> in the raw "
                "message of the email. If you use both the <code>{0}</code> parameter and the corresponding X-header, "
                "Amazon SES uses the value of the <code>{0}</code> parameter.</p>")
    api["shapes"]["SendThingIn"]["members"]["SourceArn"]["documentation"] = sentence.format("SourceArn")
    # A sentence naming another member is no stand-in for this one.
    api["shapes"]["GetThingIn"]["members"]["ThingArn"]["documentation"] = sentence.format("SourceArn")
    write_models(tmp_path, {"svc": api})
    document = r.build([reference("svc", {"SendThing": ["thing"], "GetThing": ["thing"], "SendOther": ["thing"]},
                                  formats)], "test", tmp_path, "botocore test")
    assert document["headerArns"] == {
        "svc:SendOther": [{"member": "FromIdArn", "header": "X-SVC-SOURCE-ARN", "in": "Content.Raw.Data"},
                          {"member": "FromIdArn", "header": "X-SVC-FROM-ARN", "in": "Content.Raw.Data"}],
        "svc:SendThing": [{"member": "SourceArn", "header": "X-SVC-SOURCE-ARN", "in": "RawMessage.Data"}]}
    assert r.derive(document, tmp_path) == []
    document["headerArns"] = {}
    assert any("headerArns differ from botocore" in problem for problem in r.derive(document, tmp_path))
    document["headerArns"] = {"svc:SendThing": [{"member": "ThingName", "header": "X-SVC-SOURCE-ARN",
                                                 "in": "RawMessage.Data"}]}
    assert any(problem.startswith("headerArns is not") for problem in r.validate(document))
    # A request holding the raw message in two members, or in none, could not have the header read.
    api["shapes"]["SendThingIn"]["members"]["Other"] = {"shape": "RawMessage"}
    write_models(tmp_path / "two", {"svc": api})
    with pytest.raises(ValueError, match="2 members of its request hold, not one"):
        r.build([reference("svc", {"SendThing": ["thing"]}, formats)], "test", tmp_path / "two", "botocore test")


def test_a_resource_a_source_names_by_a_keys_value_stands_unless_an_arn_member_names_the_address_instead(isolated,
                                                                                                        tmp_path):
    # The AWS emulator checks a send on the identity of its From address, read from Source or the raw message's From
    # line; botocore's SourceArn covers "the email address specified in the Source parameter" and FromArn "a particular
    # "From" address in the header of the raw email", the line read only where the request names no Source, while
    # ReturnPathArn covers the ReturnPath, no From address.
    formats = {"thing": FORMATS["thing"]}
    api = model({"SendThing": {"Source": "String", "SourceArn": "String", "ReturnPathArn": "String"},
                 "SendRaw": {"Source": "String", "FromArn": "String"}}, protocol="query")
    covers = "<p>It is the ARN of the identity that is associated with the sending authorization policy that {0}</p>"
    members = api["shapes"]
    members["SendThingIn"]["members"]["SourceArn"]["documentation"] = covers.format(
        "permits you to send for the email address specified in the <code>Source</code> parameter.")
    members["SendThingIn"]["members"]["ReturnPathArn"]["documentation"] = covers.format(
        "permits you to use the email address specified in the <code>ReturnPath</code> parameter.")
    members["SendRawIn"]["members"]["FromArn"]["documentation"] = covers.format(
        "permits you to specify a particular \"From\" address in the header of the raw email.")
    write_models(tmp_path, {"svc": api})
    vendored = tmp_path / "keys.json"
    vendored.write_text(json.dumps({"identity": {"type": "thing", "key": "svc:FromAddress"}, "keys": [
        {"key": "svc:FromAddress", "form": "addrSpec", "request": {
            "SendThing": {"paths": ["Source"]},
            "SendRaw": {"paths": ["Source"], "headers": {"in": "RawMessage.Data", "names": ["From"],
                                                         "instances": "first"}}}}]}))
    source = SimpleNamespace(__name__="fetch_svc", OUTPUT=vendored, MODEL=Path("svc/2020-01-01"))
    isolated.setattr(r, "KEY_RESOURCE_SOURCES", (source,))
    document = r.build([reference("svc", {"SendThing": ["thing"], "SendRaw": ["thing"]}, formats)], "test",
                       tmp_path, "botocore test")
    spec = {"type": "thing", "variable": "ThingName", "key": "svc:FromAddress", "apis": ["query/2020-01-01"]}
    assert document["keyResources"] == {
        "svc:SendRaw": [{**spec, "unless": [{"member": "FromArn", "covers": "^From"}]}],
        "svc:SendThing": [{**spec, "unless": [{"member": "SourceArn", "covers": "Source"}]}]}
    assert r.derive(document, tmp_path) == []
    document["keyResources"] = {}
    assert any("keyResources differ" in problem for problem in r.derive(document, tmp_path))
    for unless in ({"member": "ThingArn", "covers": "Source"}, "SourceArn", {"member": "SourceArn"}):
        document["keyResources"] = {"svc:SendThing": [{**spec, "unless": [unless]}]}
        assert any(problem.startswith("keyResources is not") for problem in r.validate(document)), unless


def test_a_source_names_a_resource_by_a_key_it_reads_in_its_own_client_s_model_alone(isolated, tmp_path):
    # SES's v2 sends are checked on the identity of their FromEmailAddress, read in the sesv2 model; a source's entry
    # of another client's requests, as the v1 SendBounce's BounceSender, is not the one it names the resource by.
    formats = {"thing": FORMATS["thing"]}
    api = model({"SendThing": {"Source": "String", "SourceArn": "String", "ReturnPathArn": "String"}},
                protocol="query")
    covers = "<p>It is the ARN of the identity that is associated with the sending authorization policy that {0}</p>"
    members = api["shapes"]["SendThingIn"]["members"]
    members["SourceArn"]["documentation"] = covers.format(
        "permits you to send for the email address specified in the <code>Source</code> parameter.")
    members["ReturnPathArn"]["documentation"] = covers.format(
        "permits you to use the email address specified in the <code>ReturnPath</code> parameter.")
    write_models(tmp_path, {"svc": api})
    vendored = tmp_path / "keys.json"
    vendored.write_text(json.dumps({"identity": {"type": "thing", "key": "svc:FromAddress"}, "keys": [
        {"key": "svc:FromAddress", "form": "addrSpec", "client": "other",
         "request": {"SendThing": {"paths": ["ReturnPath"]}}},
        {"key": "svc:FromAddress", "form": "addrSpec", "client": "svc",
         "request": {"SendThing": {"paths": ["Source"]}}}]}))
    source = SimpleNamespace(__name__="fetch_svc", OUTPUT=vendored, MODEL=Path("svc/2020-01-01"))
    isolated.setattr(r, "KEY_RESOURCE_SOURCES", (source,))
    document = r.build([reference("svc", {"SendThing": ["thing"]}, formats)], "test", tmp_path, "botocore test")
    assert document["keyResources"] == {"svc:SendThing": [
        {"type": "thing", "variable": "ThingName", "key": "svc:FromAddress", "apis": ["query/2020-01-01"],
         "unless": [{"member": "SourceArn", "covers": "Source"}]}]}
    # A source reading the key for no request of its own client's names nothing by it.
    vendored.write_text(json.dumps({"identity": {"type": "thing", "key": "svc:FromAddress"}, "keys": [
        {"key": "svc:FromAddress", "form": "addrSpec", "client": "other",
         "request": {"SendThing": {"paths": ["Source"]}}}]}))
    with pytest.raises(ValueError, match="names a resource by svc:FromAddress, which it reads from no request"):
        r.build([reference("svc", {"SendThing": ["thing"]}, formats)], "test", tmp_path, "botocore test")


ALIKE = {"sentence": "Permission to send, such as svc:SendThing or svc:SendMany on the thing that the request uses.",
         "category": "Tracking", "items": [], "own": ["svc:SendThing", "svc:SendMany"], "on": ["thing"],
         "action": "svc:ApplyOverrides"}
COVERS = ("<p>It is the ARN of the identity that is associated with the sending authorization policy that permits you "
          "to use the email address specified in the <code>FromAddress</code> parameter.</p>")


def alike_build(isolated, tmp_path, requirements: list[dict], many: dict[str, str] | None = None,
                described: str = "<p>The \"From\" address.</p>") -> tuple[dict, Path]:
    """SendThing checked on the thing its FromAddress names unless its FromArn names one, as a source reads the key,
    and a source naming sends checked alike on what their request uses (`requirements`), with SendMany's request
    (`many`, SendThing's where not given), its FromAddress documented as `described`."""
    api = model({"SendThing": {"FromAddress": "String", "FromArn": "String"},
                 "SendMany": many or {"FromAddress": "String", "FromArn": "String"}}, protocol="rest-json")
    for name in ("SendThing", "SendMany"):
        members = api["shapes"][name + "In"]["members"]
        if "FromArn" in members:
            members["FromArn"]["documentation"] = COVERS
        if "FromAddress" in members:
            members["FromAddress"]["documentation"] = described if name == "SendMany" else "<p>The \"From\" address. </p>"
    root = tmp_path / f"alike-{len(list(tmp_path.iterdir()))}"
    write_models(root, {"svc": api})
    keys = root / "keys.json"
    keys.write_text(json.dumps({"identity": {"type": "thing", "key": "svc:FromAddress"}, "keys": [
        {"key": "svc:FromAddress", "form": "addrSpec", "request": {"SendThing": {"paths": ["FromAddress"]}}}]}))
    overrides = root / "overrides.json"
    overrides.write_text(json.dumps({"requirements": requirements}))
    isolated.setattr(r, "KEY_RESOURCE_SOURCES", (SimpleNamespace(__name__="fetch_svc", OUTPUT=keys,
                                                                 MODEL=Path("svc/2020-01-01")),))
    isolated.setattr(r, "ALIKE_SOURCES", (SimpleNamespace(__name__="fetch_overrides", OUTPUT=overrides),))
    return r.build([reference("svc", {"SendThing": ["thing"], "SendMany": ["thing"]}, {"thing": FORMATS["thing"]})],
                   "test", root, "botocore test"), root


def test_a_send_a_source_says_is_checked_alike_with_another_reads_its_key_as_that_one_does(isolated, tmp_path):
    # SES's configuration overrides page: "Permission to send the email, such as ses:SendEmail or ses:SendBulkEmail
    # on the identity and configuration set that the request uses", so v2's SendBulkEmail is checked on the identity
    # of its FromEmailAddress as v2's SendEmail is, its own FromEmailAddressIdentityArn covering the address. A
    # documentation differing in markup and spacing alone is the same.
    document, root = alike_build(isolated, tmp_path, [ALIKE])
    spec = {"type": "thing", "variable": "ThingName", "key": "svc:FromAddress",
            "unless": [{"member": "FromArn", "covers": "FromAddress"}], "apis": ["rest-json/2020-01-01"]}
    assert document["keyResources"] == {"svc:SendMany": [{**spec, "readAs": "svc:SendThing"}],
                                        "svc:SendThing": [spec]}
    assert r.validate(document) == []
    assert r.derive(document, root) == []
    for read_as in ("svc:SendMany", "svc:SendNone"):
        document["keyResources"]["svc:SendMany"][0]["readAs"] = read_as
        assert any(problem.startswith("keyResources is not") for problem in r.validate(document)), read_as
    # A type the source names not, or a send it names not, is read alike with none.
    for requirement in ({**ALIKE, "on": ["set"]}, {**ALIKE, "own": ["svc:SendThing"]}):
        assert "svc:SendMany" not in alike_build(isolated, tmp_path, [requirement])[0]["keyResources"]


@pytest.mark.parametrize("many,described", [({"FromArn": "String"}, "<p>The \"From\" address.</p>"),
                                            ({"FromAddress": "String", "FromArn": "String"}, "<p>The reply-to.</p>")])
def test_a_send_named_alike_whose_request_carries_not_the_member_the_key_is_read_from_is_refused(isolated, tmp_path,
                                                                                                 many, described):
    with pytest.raises(ValueError, match="its rest-json/2020-01-01 request carries no FromAddress as svc:SendThing's does"):
        alike_build(isolated, tmp_path, [ALIKE], many, described)


def defaulting(tmp_path, defaults: list[dict], applied: list[dict] | None = None) -> SimpleNamespace:
    """A source naming the thing a send is checked on by the address its key reads (SendThing's FromAddress, SendOther's
    and SendBare's Source), saying SendThing uses what that thing records by default (`defaults`), and, given
    `applied`, that the default applies to all that is sent from it; with the model of sends of which SendThing and
    SendOther name a set by their SetName, and a GetThing answering the thing's SetName."""
    api = model({"SendThing": {"FromAddress": "String", "SetName": "String"},
                 "SendOther": {"Source": "String", "SetName": "String"}, "SendBare": {"Source": "String"},
                 "GetThing": {"ThingName": "String"}})
    api["shapes"]["GetThingOut"] = {"type": "structure", "members": {"SetName": {"shape": "String"}}}
    api["operations"]["GetThing"]["output"] = {"shape": "GetThingOut"}
    write_models(tmp_path, {"svc": api})
    vendored = tmp_path / "keys.json"
    vendored.write_text(json.dumps({"identity": {"type": "thing", "key": "svc:FromAddress"}, "keys": [
        {"key": "svc:FromAddress", "form": "addrSpec", "request": {
            "SendThing": {"paths": ["FromAddress"]}, "SendOther": {"paths": ["Source"]},
            "SendBare": {"paths": ["Source"]}}}],
        "defaults": defaults, **({"applied": applied} if applied is not None else {})}))
    return SimpleNamespace(__name__="fetch_svc", OUTPUT=vendored, MODEL=Path("svc/2020-01-01"))


DEFAULT = {"operation": "SendThing", "member": "SetName", "type": "set", "action": "svc:SendThing", "client": "svc"}
SET_FORMATS = {"thing": FORMATS["thing"], "set": "arn:${Partition}:svc:${Region}:${Account}:set/${SetName}"}
SENDS = {"SendThing": ["thing", "set"], "SendOther": ["thing", "set"], "SendBare": ["thing", "set"],
         "GetThing": ["thing"]}
APPLIED = {"page": "https://example/sets.html", "type": "set", "sentence": "A default set applies to all sent."}
SET_DEFAULT = {"type": "set", "described": "SetName", "when": {"SetName": [None]}}


def defaulted_build(isolated, tmp_path, defaults: list[dict], applied: list[dict] | None = None,
                    sends: dict[str, list[str]] | None = None) -> dict:
    root = tmp_path / f"build-{len(list(tmp_path.iterdir()))}"
    source = defaulting(root, defaults, applied)
    isolated.setattr(r, "KEY_RESOURCE_SOURCES", (source,))
    isolated.setattr(r, "DEFAULT_SOURCES", (source,))
    return r.build([reference("svc", sends or SENDS, SET_FORMATS)], "test", root, "botocore test")


def test_a_send_leaving_a_member_out_reads_what_its_identity_records_by_default(isolated, tmp_path):
    # SES's transactional email page: a v2 SendEmail omitting ConfigurationSetName uses the sending identity's default
    # configuration set, which SES checks permission for; the identity is the one its FromEmailAddress names, whose
    # default GetEmailIdentity answers as its ConfigurationSetName. Only that send reads it where the source says not
    # that the default applies to all that is sent from the identity.
    document = defaulted_build(isolated, tmp_path, [DEFAULT])
    assert document["keyResources"]["svc:SendThing"][0]["defaults"] == [SET_DEFAULT]
    assert "defaults" not in document["keyResources"]["svc:SendOther"][0]
    assert all("described" not in resource for resource in document["operations"]["svc:SendThing"]["resources"])
    assert r.validate(document) == []
    assert r.derive(document, tmp_path / "build-0") == []
    del document["keyResources"]["svc:SendThing"][0]["defaults"]
    assert any("keyResources differ" in problem for problem in r.derive(document, tmp_path / "build-0"))


def test_a_default_applied_to_all_sent_from_the_identity_is_read_on_every_send_checked_on_it(isolated, tmp_path):
    # The configuration sets page: "A default configuration set automatically applies its rules to all messages that
    # you send from the email identity associated with that configuration set", so SES's v1 sends, checked on the
    # identity of their From address, read it too; a send whose request names no set (SendBare) reads none.
    document = defaulted_build(isolated, tmp_path, [DEFAULT], [APPLIED])
    assert [operation for operation, specs in document["keyResources"].items()
            if any("defaults" in spec for spec in specs)] == ["svc:SendOther", "svc:SendThing"]
    assert document["keyResources"]["svc:SendOther"][0]["defaults"] == [SET_DEFAULT]
    assert r.validate(document) == []
    assert r.derive(document, tmp_path / "build-0") == []
    # One whose operation acts on no set reads none either.
    acting = {**SENDS, "SendOther": ["thing"]}
    document = defaulted_build(isolated, tmp_path, [DEFAULT], [APPLIED], acting)
    assert "defaults" not in document["keyResources"]["svc:SendOther"][0]


def test_each_action_the_source_says_has_to_be_granted_the_default_reads_it(isolated, tmp_path):
    # Mail Manager's role: "allow ses:SendEmail and ses:SendRawEmail for the sending identity. Include the
    # configuration-set resource when the sending identity uses a default configuration set".
    named = {**APPLIED, "actions": ["svc:SendThing", "svc:SendOther"]}
    document = defaulted_build(isolated, tmp_path, [DEFAULT], [APPLIED, named])
    assert document["keyResources"]["svc:SendOther"][0]["defaults"] == [SET_DEFAULT]
    with pytest.raises(ValueError, match="svc:SendBare has to be granted the identity's default set"):
        defaulted_build(isolated, tmp_path, [DEFAULT], [APPLIED, {**named, "actions": ["svc:SendBare"]}])
    # A source naming the actions alone says not that the default applies to all that is sent from the identity.
    with pytest.raises(ValueError, match="svc:SendOther has to be granted"):
        defaulted_build(isolated, tmp_path, [DEFAULT], [named])


@pytest.mark.parametrize("default", [{**DEFAULT, "member": "TagName"}, {**DEFAULT, "type": "pool"},
                                     {**DEFAULT, "client": "other"}, {**DEFAULT, "operation": "SendBare"},
                                     {**DEFAULT, "operation": "SendNone"}])
def test_a_default_read_through_no_member_naming_the_identity_or_of_no_type_acted_on_is_refused(isolated, tmp_path,
                                                                                                 default):
    with pytest.raises(ValueError, match="uses its identity's default"):
        defaulted_build(isolated, tmp_path, [default])


def test_a_default_no_operation_answers_is_refused(isolated, tmp_path):
    source = defaulting(tmp_path, [DEFAULT])
    unanswered = json.loads((tmp_path / "svc/2020-01-01/service-2.json").read_text(encoding="utf-8"))
    del unanswered["operations"]["GetThing"]["output"]
    (tmp_path / "svc/2020-01-01/service-2.json").write_text(json.dumps(unanswered), encoding="utf-8")
    isolated.setattr(r, "KEY_RESOURCE_SOURCES", (source,))
    isolated.setattr(r, "DEFAULT_SOURCES", (source,))
    with pytest.raises(ValueError, match="a member botocore answers with"):
        r.build([reference("svc", SENDS, SET_FORMATS)], "test", tmp_path, "botocore test")


@pytest.mark.parametrize("default", [{**SET_DEFAULT, "type": "pool"}, {**SET_DEFAULT, "described": "a b"},
                                     {**SET_DEFAULT, "when": {"SetName": ["x"]}}, {**SET_DEFAULT, "when": {}},
                                     {"type": "set", "described": "SetName"}, "set"])
def test_a_key_resource_default_of_no_type_acted_on_or_read_no_way_is_refused(isolated, tmp_path, default):
    document = defaulted_build(isolated, tmp_path, [DEFAULT])
    document["keyResources"]["svc:SendThing"][0]["defaults"] = [default]
    assert any(problem.startswith("keyResources is not") for problem in r.validate(document)), default
    document["keyResources"]["svc:SendThing"][0]["defaults"] = []
    assert any(problem.startswith("keyResources is not") for problem in r.validate(document))


def test_a_member_whose_documented_example_arn_drops_the_ids_leading_slash_fills_its_variable_without_it(isolated,
                                                                                                        tmp_path):
    # SSM's SettingId gives an example ARN and lists the same setting's id with one more leading slash.
    formats = {"setting": "arn:${Partition}:svc:${Region}:${Account}:setting/${ResourceId}",
               "thing": "arn:${Partition}:svc:${Region}:${Account}:thing/${ThingId}"}
    api = model({"UpdateSetting": {"SettingId": "String"}, "GetThing": {"ThingId": "String"}})
    api["shapes"]["UpdateSettingIn"]["members"]["SettingId"]["documentation"] = (
        "<p>The ARN of the setting. For example, <code>arn:aws:svc:us-east-1:111122223333:setting/svc/a/b</code>."
        "</p><p>The setting ID can be one of the following.</p><ul><li><p><code>/svc/a/b</code></p></li></ul>")
    # An example whose id the documentation does not list with a slash names it as given.
    api["shapes"]["GetThingIn"]["members"]["ThingId"]["documentation"] = (
        "<p>For example, <code>arn:aws:svc:us-east-1:111122223333:thing/t-1</code>, or <code>t-1</code>.</p>")
    write_models(tmp_path, {"svc": api})
    document = r.build([reference("svc", {"UpdateSetting": ["setting"], "GetThing": ["thing"]}, formats)], "test",
                       tmp_path, "botocore test")
    assert document["withoutLeadingSlash"] == {"svc": {"setting": ["ResourceId"]}}
    assert r.derive(document, tmp_path) == []
    document["withoutLeadingSlash"] = {}
    assert any("withoutLeadingSlash differs from botocore" in problem for problem in r.derive(document, tmp_path))
    document["withoutLeadingSlash"] = {"svc": {"setting": ["Account"]}}
    assert r.validate(document) == ["withoutLeadingSlash names no ARN variables for svc:setting"]


def test_rest_arn_alternatives_and_integer_shapes_fill_versioned_resources(isolated, tmp_path):
    formats = {
        "product": "arn:${Partition}:svc:${Region}:${Account}:product:${ProductName}",
        "productVersion": "arn:${Partition}:svc:${Region}:${Account}:product:${ProductName}:${ProductVersion}",
    }
    api = model({"GetProductVersion": {"ProductName": "ProductName", "VersionNumber": "ProductVersionNumber"},
                 "GetProductVersionByArn": {"Arn": "String"}}, "rest-json")
    api["shapes"]["ProductName"] = {
        "type": "string", "pattern": "(arn:(aws[a-z-]*)?:svc:[a-z0-9-]+:[0-9]{12}:product:[a-z]+)|[a-z]+"}
    api["shapes"]["ProductVersionNumber"] = {"type": "long"}
    api["shapes"]["GetProductVersionIn"]["required"] = ["ProductName", "VersionNumber"]
    api["operations"]["GetProductVersion"]["http"] = {
        "method": "GET", "requestUri": "/products/{ProductName}/versions/{VersionNumber}"}
    for name, member in api["shapes"]["GetProductVersionIn"]["members"].items():
        member.update(location="uri", locationName=name)
    api["operations"]["GetProductVersionByArn"]["http"] = {"method": "GET", "requestUri": "/products"}
    api["shapes"]["GetProductVersionByArnIn"]["members"]["Arn"].update(location="querystring", locationName="Arn")
    write_models(tmp_path, {"svc": api})
    documents = [reference("svc", {"GetProductVersion": ["productVersion"],
                                   "GetProductVersionByArn": ["productVersion"]}, formats)]
    document = r.build(documents, "test", tmp_path, "botocore test")
    entry = document["operations"]["svc:GetProductVersion"]
    assert without_apis(entry["resources"]) == [{
        "type": "productVersion", "fill": {"ProductName": "ProductName", "ProductVersion": "VersionNumber"},
        "arnOf": {"ProductName": "product"}}]
    assert entry["located"] == {"ProductName": "{ProductName}", "VersionNumber": "{VersionNumber}"}
    assert without_apis(document["operations"]["svc:GetProductVersionByArn"]["resources"]) == [
        {"types": ["productVersion"], "arn": "Arn"}]
    assert document["integerVariables"] == {"svc": {"productVersion": ["ProductVersion"]}}
    assert r.validate(with_apis_named(document)) == []
    assert r.derive(document, tmp_path) == []
    document["integerVariables"] = {}
    assert any("integerVariables differ from botocore" in problem for problem in r.derive(document, tmp_path))
    document["integerVariables"] = {"svc": {"productVersion": ["Account"]}}
    assert r.validate(document) == ["integerVariables names no ARN variables for svc:productVersion"]


def test_an_integer_path_label_fills_the_variable_it_is_named_as_whatever_its_shape(isolated, tmp_path):
    formats = {
        "environment": "arn:${Partition}:svc:${Region}:${Account}:application/${ApplicationId}/environment/"
                       "${EnvironmentId}",
        "deployment": "arn:${Partition}:svc:${Region}:${Account}:application/${ApplicationId}/environment/"
                      "${EnvironmentId}/deployment/${DeploymentNumber}",
    }
    # AppConfig's GetDeployment: the deployment's number is a label of the path, in botocore's generic `Integer`.
    api = model({"GetDeployment": {"ApplicationId": "Id", "EnvironmentId": "Id", "DeploymentNumber": "Integer"},
                 "PutDeployment": {"ApplicationId": "Id", "EnvironmentId": "Id", "DeploymentNumber": "Integer"}},
                "rest-json")
    api["shapes"]["Integer"] = {"type": "integer"}
    api["shapes"]["Id"] = {"type": "string"}
    api["operations"]["GetDeployment"]["http"] = {
        "method": "GET", "requestUri": "/applications/{ApplicationId}/environments/{EnvironmentId}/deployments/"
                                       "{DeploymentNumber}"}
    for name, member in api["shapes"]["GetDeploymentIn"]["members"].items():
        member.update(location="uri", locationName=name)
    # The same number in a body names nothing: only a label of the path names what the path names.
    api["operations"]["PutDeployment"]["http"] = {
        "method": "PUT", "requestUri": "/applications/{ApplicationId}/environments/{EnvironmentId}"}
    for name in ("ApplicationId", "EnvironmentId"):
        api["shapes"]["PutDeploymentIn"]["members"][name].update(location="uri", locationName=name)
    write_models(tmp_path, {"svc": api})
    documents = [reference("svc", {"GetDeployment": ["deployment", "environment"],
                                   "PutDeployment": ["deployment", "environment"]}, formats)]
    document = r.build(documents, "test", tmp_path, "botocore test")
    deployment = {"ApplicationId": "ApplicationId", "DeploymentNumber": "DeploymentNumber",
                  "EnvironmentId": "EnvironmentId"}
    assert [resource["fill"] for resource in document["operations"]["svc:GetDeployment"]["resources"]
            if resource.get("type") == "deployment"] == [deployment]
    assert document["operations"]["svc:GetDeployment"]["located"]["DeploymentNumber"] == "{DeploymentNumber}"
    assert [resource for resource in document["operations"]["svc:PutDeployment"]["resources"]
            if resource.get("type") == "deployment"] == []
    # The reader canonicalizes the number's leading zeroes, as it does for an integer shape named as the variable.
    assert document["integerVariables"] == {"svc": {"deployment": ["DeploymentNumber"]}}
    assert r.derive(document, tmp_path) == []


def test_numeric_shapes_do_not_guess_between_members_or_accept_floats():
    api = model({"UpdateThing": {"MinCapacity": "Capacity", "MaxCapacity": "Capacity",
                                 "Weight": "WeightNumber"}})
    api["shapes"]["Capacity"] = {"type": "integer"}
    api["shapes"]["WeightNumber"] = {"type": "double"}
    assert r.integer_members({"svc": api}, "UpdateThing") == {}


def test_an_arn_alternative_requires_the_same_name_pattern():
    shape = {"type": "string", "pattern": "(arn:aws:svc:us-east-1:123456789012:thing:[a-z]+)|[0-9]+"}
    assert r._name_or_arn(shape) is None


DOCUMENTS = [reference("svc", {"GetThing": ["thing"], "ListThings": []}, {"thing": FORMATS["thing"]}),
             reference("other", {"Op": ["x"]}, {"x": "arn:${Partition}:other:::x"}),
             reference("later", {"Op": ["y"]}, {"y": "arn:${Partition}:later:::y"})]


def test_a_built_document_validates_matches_botocore_and_names_the_namespaces_it_does_not_read(isolated, tmp_path):
    write_models(tmp_path, {"svc": model({"GetThing": {"ThingName": "String"}, "ListThings": {}})})
    document = r.build(DOCUMENTS, "test", tmp_path, "botocore test")
    assert r.validate(with_apis_named(document)) == []
    assert r.derive(document, tmp_path) == []
    assert entry_without_apis(document["operations"]["svc:GetThing"]) == {"action": "svc:GetThing", "types": ["thing"],
                                                      "resources": [{"type": "thing", "fill": {"ThingName": "ThingName"}}]}
    assert without_apis(document["operations"]["svc:ListThings"]["resources"]) == []
    assert document["otherNamespaces"] == ["other"]
    assert json.loads(r.render(document)) == document


def test_a_member_holding_an_account_id_gives_the_account_of_the_types_named_by_variables(isolated, tmp_path):
    write_models(tmp_path, {"svc": model({"GetThing": {"ThingName": "String", "registryId": "AccountId"},
                                          "ListThings": {"registryId": "AccountId"}})})
    document = r.build(DOCUMENTS, "test", tmp_path, "botocore test")
    assert r.validate(with_apis_named(document)) == [] and r.derive(document, tmp_path) == []
    assert without_apis(document["operations"]["svc:GetThing"]["resources"]) == [
        {"type": "thing", "fill": {"ThingName": "ThingName"}, "account": "registryId"}]
    # An ARN carries its own account, and a format without one takes none.
    assert r.with_account([{"types": ["thing"], "arn": "ThingArn"}], FORMATS, ["registryId"]) == [
        {"types": ["thing"], "arn": "ThingArn"}]
    assert r.with_account([{"type": "catalog", "fill": {}}], {"catalog": "arn:${Partition}:svc:::catalog"},
                          ["registryId"]) == [{"type": "catalog", "fill": {}}]
    # Two account members, either of which it could be, give none.
    assert r.with_account([{"type": "thing", "fill": {}}], FORMATS, ["a", "b"]) == [{"type": "thing", "fill": {}}]


def test_an_account_and_a_region_a_format_names_beside_its_own_take_the_requests_members(tmp_path):
    # Config's aggregation authorization: arn:...:<caller>:aggregation-authorization/<authorized account>/<Region>.
    formats = {"grant": "arn:${Partition}:svc:${Region}:${Account}:grant/${GranteeAccount}/${GranteeRegion}"}
    write_models(tmp_path, {"svc": model({"PutGrant": {"AuthorizedAccountId": "AccountId",
                                                       "AuthorizedAwsRegion": "String"}})})
    models = r.load_models(tmp_path, {"svc"})
    assert r.region_members(models, "PutGrant") == ["AuthorizedAwsRegion"]
    filled = r.with_account_variables([{"type": "grant", "fill": {}}], formats,
                                      r.account_members(models, "PutGrant"), r.region_members(models, "PutGrant"))
    assert filled == [{"type": "grant", "fill": {"GranteeAccount": "AuthorizedAccountId",
                                                 "GranteeRegion": "AuthorizedAwsRegion"}}]
    # The member that fills the format's own account variable is not also the ARN's account, which stays the caller's.
    assert r.with_account(filled, formats, ["AuthorizedAccountId"]) == filled
    # A format naming no other account or Region is left as it is.
    assert r.with_account_variables([{"type": "thing", "fill": {}}], FORMATS, ["registryId"], ["Region"]) == [
        {"type": "thing", "fill": {}}]


def test_lists_a_request_adds_or_removes_name_a_type_no_resource_names_yet():
    # ElastiCache's ModifyUserGroup changes the users of its UserIdsToAdd and UserIdsToRemove.
    formats = {"group": "arn:${Partition}:svc:${Region}:${Account}:group:${GroupId}",
               "user": "arn:${Partition}:svc:${Region}:${Account}:user:${UserId}"}
    members = {"GroupId": "GroupId", "UserIdsToAdd": "UserIdsToAdd[]", "UserIdsToRemove": "UserIdsToRemove[]"}
    resources = [{"type": "group", "fill": {"GroupId": "GroupId"}}]
    assert r.with_change_lists(resources, ["group", "user"], formats, members) == resources + [
        {"type": "user", "fill": {"UserId": "UserIdsToAdd[]"}}, {"type": "user", "fill": {"UserId": "UserIdsToRemove[]"}}]
    # A type another resource names already, or a list named after something else, adds nothing.
    named = resources + [{"type": "user", "fill": {"UserId": "UserIds[]"}}]
    assert r.with_change_lists(named, ["group", "user"], formats, members) == named
    assert r.with_change_lists(resources, ["group", "user"], formats, {"TagsToAdd": "TagsToAdd[]"}) == resources


def membership_model() -> dict:
    """A model of Identity Store's memberships: a record of the membership's group and member, a call naming it by its
    id, and lookups returning the id of a membership, a group or a user its request names otherwise."""
    service = model({"DeleteMembership": {"StoreId": "String", "MembershipId": "String"},
                     "GetMembershipId": {"StoreId": "String", "GroupId": "String", "MemberId": "MemberId"},
                     "GetGroupId": {"StoreId": "String", "AlternateIdentifier": "AlternateIdentifier"},
                     "ListMembers": {"StoreId": "String", "GroupIds": "Strings"}})
    service["shapes"].update({
        "GroupMembership": {"type": "structure", "members": {"StoreId": {"shape": "String"},
                                                             "MembershipId": {"shape": "String"},
                                                             "GroupId": {"shape": "String"},
                                                             "MemberId": {"shape": "MemberId"}}},
        "MemberId": {"type": "structure", "union": True, "members": {"UserId": {"shape": "String"}}},
        "AlternateIdentifier": {"type": "structure", "union": True,
                                "members": {"ExternalId": {"shape": "ExternalId"},
                                            "UniqueAttribute": {"shape": "UniqueAttribute"}}},
        "ExternalId": {"type": "structure", "members": {"Issuer": {"shape": "String"}, "Id": {"shape": "String"}}},
        "UniqueAttribute": {"type": "structure", "members": {"AttributePath": {"shape": "String"},
                                                             "AttributeValue": {"shape": "Document"}}},
        "Document": {"type": "structure", "members": {}, "document": True},
        "GetMembershipIdOut": {"type": "structure", "members": {"StoreId": {"shape": "String"},
                                                                "MembershipId": {"shape": "String"}}},
        "GetGroupIdOut": {"type": "structure", "members": {"StoreId": {"shape": "String"},
                                                           "GroupId": {"shape": "String"}}},
        "ListMembersOut": {"type": "structure", "members": {"MembershipId": {"shape": "String"}}}})
    for name in ("GetMembershipId", "GetGroupId", "ListMembers"):
        service["operations"][name]["output"] = {"shape": name + "Out"}
    return service


MEMBERSHIP_FORMATS = {"Group": "arn:${Partition}:svc:::group/${GroupId}",
                      "GroupMembership": "arn:${Partition}:svc:::membership/${MembershipId}",
                      "User": "arn:${Partition}:svc:::user/${UserId}"}


def test_a_record_names_the_types_it_links_beside_the_id_a_request_names_it_by(tmp_path):
    # Identity Store's DeleteGroupMembership names the membership, whose record holds its group and its member.
    write_models(tmp_path, {"svc": membership_model()})
    models = r.load_models(tmp_path, {"svc"})
    types = ["Group", "GroupMembership", "User"]
    reached = r.record_reached(models, "DeleteMembership", types)
    assert reached == {"MembershipId": {"GroupMembership": ["Group", "User"]}}
    named = [{"type": "GroupMembership", "fill": {"MembershipId": "MembershipId"}}]
    assert r.with_record_through(named, MEMBERSHIP_FORMATS, reached, {"Group", "GroupMembership", "User"}) == named + [
        {"types": ["Group", "User"], "through": "MembershipId"}]
    # Only a type the action requires is named so, and only through the member that names the record's own type.
    assert r.with_record_through(named, MEMBERSHIP_FORMATS, reached, {"GroupMembership", "User"}) == named + [
        {"types": ["User"], "through": "MembershipId"}]
    assert r.with_record_through(named, MEMBERSHIP_FORMATS, reached, set()) == named
    assert r.with_record_through([], MEMBERSHIP_FORMATS, reached, {"Group", "User"}) == []


def peering_record_model(documentation):
    string = {"shape": "String"}
    side = {"VpcId": string, "OwnerId": string, "Region": string}
    return {"metadata": {"protocol": "ec2", "apiVersion": "2016-11-15"},
            "operations": {"AcceptPeering": {"input": {"shape": "AcceptPeeringIn"}, "documentation": documentation}},
            "shapes": {
                "String": {"type": "string"},
                "AcceptPeeringIn": {"type": "structure", "members": {"PeeringId": string}},
                "Peering": {"type": "structure", "members": {
                    "PeeringId": string,
                    "AccepterVpcInfo": {"shape": "VpcInfo",
                                        "documentation": "<p>Information about the accepter VPC. CIDR blocks are "
                                                         "returned once active.</p>"},
                    "RequesterVpcInfo": {"shape": "VpcInfo",
                                         "documentation": "<p>Information about the requester VPC.</p>"}}},
                "VpcInfo": {"type": "structure", "members": side}}}


PEERING_RECORD_FORMATS = {"peering": "arn:${Partition}:svc:${Region}:${Account}:peering/${PeeringId}",
                          "vpc": "arn:${Partition}:svc:${Region}:${Account}:vpc/${VpcId}"}


def test_a_type_a_record_gives_in_two_fields_is_the_one_the_operations_documentation_names(tmp_path):
    types = ["peering", "vpc"]
    named = [{"type": "peering", "fill": {"PeeringId": "PeeringId"}}]

    def through(documentation):
        data = tmp_path / str(len(list(tmp_path.iterdir())))
        write_models(data, {"svc": peering_record_model(documentation)})
        models = r.load_models(data, {"svc"})
        reached = r.record_reached(models, "AcceptPeering", types)
        assert reached == {"PeeringId": {"peering": ["vpc"]}}
        return r.record_described(models, "AcceptPeering",
                                  r.with_record_through(named, PEERING_RECORD_FORMATS, reached, {"vpc"}), types)

    # AcceptVpcPeeringConnection's documentation names the accepter VPC, the words AccepterVpcInfo's documentation
    # leads with past those both sides' lead with ("information about the"), and not the requester VPC.
    assert through("<p>You must accept the connection in the Region of the accepter VPC. If the requester allows "
                   "it, so does the accepter VPC.</p>") == named + [
        {"types": ["vpc"], "through": "PeeringId", "described": "AccepterVpcInfo"}]
    # Naming both sides, or neither, tells none apart, and the VPC stays named by every field giving one.
    assert through("<p>Either the accepter VPC or the requester VPC.</p>") == named + [
        {"types": ["vpc"], "through": "PeeringId"}]
    assert through("<p>Accepts a peering request.</p>") == named + [{"types": ["vpc"], "through": "PeeringId"}]
    # A type the record gives in one field needs no telling apart.
    model = peering_record_model("<p>In the Region of the accepter VPC.</p>")
    del model["shapes"]["Peering"]["members"]["RequesterVpcInfo"]
    data = tmp_path / "one"
    write_models(data, {"svc": model})
    models = r.load_models(data, {"svc"})
    rows = r.with_record_through(named, PEERING_RECORD_FORMATS, r.record_reached(models, "AcceptPeering", types),
                                 {"vpc"})
    assert r.record_described(models, "AcceptPeering", rows, types) == named + [
        {"types": ["vpc"], "through": "PeeringId"}]


def test_a_lookup_finds_the_type_whose_id_it_returns_by_what_its_request_names(tmp_path):
    # GetGroupMembershipId returns the id of the membership of its GroupId and MemberId.UserId.
    write_models(tmp_path, {"svc": membership_model()})
    models = r.load_models(tmp_path, {"svc"})
    keys = r.lookup_keys(models, "GetMembershipId")
    assert keys == {"MembershipId": [["StoreId", "GroupId", "MemberId.UserId"]]}
    named = [{"type": "Group", "fill": {"GroupId": "GroupId"}}]
    types = ["Group", "GroupMembership", "User"]
    assert r.with_lookup_find(named, types, MEMBERSHIP_FORMATS, keys, {"Group", "GroupMembership"}) == named + [
        {"type": "GroupMembership", "fill": {}, "find": ["StoreId", "GroupId", "MemberId.UserId"]}]
    # A union is given one way at a time, so each way finds the type apart; a document is one value.
    assert r.lookup_keys(models, "GetGroupId") == {"GroupId": [
        ["StoreId", "AlternateIdentifier.ExternalId.Issuer", "AlternateIdentifier.ExternalId.Id"],
        ["StoreId", "AlternateIdentifier.UniqueAttribute.AttributePath",
         "AlternateIdentifier.UniqueAttribute.AttributeValue"]]}
    # A request holding a list looks nothing up, and a type the action does not require is not found.
    assert r.lookup_keys(models, "ListMembers") == {}
    assert r.with_lookup_find(named, types, MEMBERSHIP_FORMATS, keys, {"Group"}) == named


def association_model() -> dict:
    """A model of EC2's IAM instance profile associations: calls naming an association by its id answering its record,
    which holds the instance it links; a create answering the task it makes for the instance its request names; and a
    call answering two records that hold the same instance, each named by another member of its request."""
    service = model({"DisassociateProfile": {"AssociationId": "String"},
                     "ReplaceProfile": {"AssociationId": "String", "Profile": "ProfileSpecification"},
                     "CreateTask": {"InstanceId": "String"},
                     "MoveBoth": {"AssociationId": "String", "AttachmentId": "String"}})
    service["shapes"].update({
        "ProfileSpecification": {"type": "structure", "members": {"Arn": {"shape": "String"},
                                                                  "Name": {"shape": "String"}}},
        "ProfileAssociation": {"type": "structure", "members": {"AssociationId": {"shape": "String"},
                                                                "InstanceId": {"shape": "String"},
                                                                "Profile": {"shape": "ProfileSpecification"}}},
        "Task": {"type": "structure", "members": {"TaskId": {"shape": "String"}, "InstanceId": {"shape": "String"}}},
        "Attachment": {"type": "structure", "members": {"AttachmentId": {"shape": "String"},
                                                        "InstanceId": {"shape": "String"}}},
        "AssociationOut": {"type": "structure", "members": {"Association": {"shape": "ProfileAssociation"}}},
        "CreateTaskOut": {"type": "structure", "members": {"Task": {"shape": "Task"}}},
        "MoveBothOut": {"type": "structure", "members": {"Association": {"shape": "ProfileAssociation"},
                                                         "Attachment": {"shape": "Attachment"}}}})
    service["operations"]["DisassociateProfile"]["output"] = {"shape": "AssociationOut"}
    service["operations"]["ReplaceProfile"]["output"] = {"shape": "AssociationOut"}
    service["operations"]["CreateTask"]["output"] = {"shape": "CreateTaskOut"}
    service["operations"]["MoveBoth"]["output"] = {"shape": "MoveBothOut"}
    return service


def test_a_record_answered_for_the_id_its_request_names_it_by_finds_the_types_it_links(tmp_path, monkeypatch):
    # EC2's DisassociateIamInstanceProfile names the association, whose record it answers holds the instance it links.
    write_models(tmp_path, {"svc": association_model()})
    models = r.load_models(tmp_path, {"svc"})
    keys = r.record_lookup_keys(models, "DisassociateProfile")
    assert keys == {"InstanceId": [["AssociationId"]]}
    assert r.record_lookup_keys(models, "ReplaceProfile") == keys
    # A record holding the request's id of another resource is what a create makes, not a record it names; a field two
    # records hold, each named by another member, is found by neither.
    assert r.record_lookup_keys(models, "CreateTask") == {}
    assert r.record_lookup_keys(models, "MoveBoth") == {}
    formats = {"instance": "arn:${Partition}:svc:${Region}:${Account}:instance/${InstanceId}"}
    assert r.with_lookup_find([], ["instance"], formats, keys, {"instance"}) == [
        {"type": "instance", "fill": {}, "find": ["AssociationId"]}]
    # The profile the request passes, read as an instance's ARN before the passed role's row is dropped, names no
    # instance.
    passed = tmp_path / "iam-passed-roles.json"
    passed.write_text(json.dumps({"operations": {"svc:ReplaceProfile": {
        "passedTo": ["ec2"], "roles": [{"member": "Profile.Arn", "passedTo": "ec2"}]}}}), encoding="utf-8")
    monkeypatch.setattr(r, "PASSED_ROLES", passed)
    profile = [{"types": ["instance"], "arn": "Profile.Arn"}]
    assert r.with_lookup_find(profile, ["instance"], formats, keys, {"instance"}, "svc:ReplaceProfile") == profile + [
        {"type": "instance", "fill": {}, "find": ["AssociationId"]}]
    assert r.with_lookup_find(profile, ["instance"], formats, keys, {"instance"}) == profile


def test_an_id_named_beside_its_records_type_finds_the_types_that_record_links(tmp_path):
    # EC2's ReplaceNetworkAclAssociation names the association it replaces by `AssociationId` beside its new
    # `NetworkAclId`; the `NetworkAclAssociation` holds its `NetworkAclAssociationId` beside the subnet it links.
    service = model({"ReplaceAclAssociation": {"AssociationId": "String", "NetworkAclId": "String"},
                     "ReplaceOther": {"AssociationId": "String", "RouteTableId": "String"},
                     "DisassociateBare": {"AssociationId": "String"}})
    service["shapes"].update({
        "NetworkAclAssociation": {"type": "structure", "members": {"NetworkAclAssociationId": {"shape": "String"},
                                                                   "NetworkAclId": {"shape": "String"},
                                                                   "SubnetId": {"shape": "String"}}},
        "RouteTableAssociation": {"type": "structure", "members": {"RouteTableId": {"shape": "String"},
                                                                   "SubnetId": {"shape": "String"}}}})
    write_models(tmp_path, {"svc": service})
    models = r.load_models(tmp_path, {"svc"})
    assert r.prefixed_record_keys(models, "ReplaceAclAssociation") == {"SubnetId": [["AssociationId"]]}
    # A record not holding its own id under the prefixed name, and an id named beside no type, name no record.
    assert r.prefixed_record_keys(models, "ReplaceOther") == {}
    assert r.prefixed_record_keys(models, "DisassociateBare") == {}


def test_the_vendored_table_finds_what_an_association_links():
    table = json.loads(r.OUTPUT.read_text(encoding="utf-8"))["operations"]
    for operation in ("ec2:DisassociateIamInstanceProfile", "ec2:ReplaceIamInstanceProfileAssociation"):
        assert table[operation]["resources"] == [
            {"type": "instance", "fill": {}, "find": ["AssociationId"], "apis": ["ec2/2016-11-15"]}]
    assert {"type": "subnet", "fill": {}, "find": ["AssociationId"], "apis": ["ec2/2016-11-15"]} in \
        table["ec2:ReplaceNetworkAclAssociation"]["resources"]


def test_the_vendored_table_checks_appconfig_requests_on_the_profile_or_run_their_route_names():
    document = json.loads(r.OUTPUT.read_text(encoding="utf-8"))
    table = document["operations"]
    profile = {"ApplicationId": "ApplicationId", "ConfigurationProfileId": "ConfigurationProfileId"}
    for operation in ("appconfig:GetHostedConfigurationVersion", "appconfig:DeleteHostedConfigurationVersion"):
        rows = [{key: value for key, value in row.items() if key != "apis"} for row in table[operation]["resources"]]
        assert {"type": "configurationprofile", "fill": profile} in rows
        assert {"type": "hostedconfigurationversion", "fill": profile} in rows
    assert {"type": "configurationprofile", "fill": {"ApplicationId": "Application",
                                                     "ConfigurationProfileId": "Configuration"},
            "endpoint": "appconfig", "apis": ["rest-json/2019-10-09"]} in \
        table["appconfig:GetConfiguration"]["resources"]
    for operation in ("GetExperimentRun", "StopExperimentRun", "UpdateExperimentRun", "ListExperimentRunEvents"):
        assert {"type": "experimentrun", "fill": {"ApplicationId": "ApplicationIdentifier",
                                                  "ExperimentDefinitionId": "ExperimentDefinitionIdentifier",
                                                  "ExperimentRunNumber": "Run"},
                "apis": ["rest-json/2019-10-09"]} in table["appconfig:" + operation]["resources"]
    assert document["integerVariables"]["appconfig"]["experimentrun"] == ["ExperimentRunNumber"]


def test_the_vendored_reference_gives_the_types_an_action_requires():
    assert r.required_types("identitystore:DeleteGroupMembership", ["Group", "GroupMembership", "Identitystore",
                                                                    "User"]) == {"Group", "GroupMembership",
                                                                                 "Identitystore", "User"}
    # A namespace the source is not granted for requires nothing it says.
    assert r.required_types("elasticache:CreateCacheCluster", ["cluster", "parametergroup"]) == set()
    # A required type the Service Reference does not give the action is refused.
    with pytest.raises(ValueError, match="does not give it"):
        r.required_types("identitystore:DeleteGroupMembership", ["Group", "GroupMembership", "Identitystore"])


def test_an_actions_scenarios_give_the_types_its_service_says_a_request_uses():
    types = ["image", "instance", "key-pair", "network-interface", "security-group", "subnet", "volume"]
    # Every type a scenario of RunInstances stars, whichever scenario: the request's shape decides which apply.
    assert r.scenario_types("ec2:RunInstances", types) == {"image", "instance", "network-interface", "security-group",
                                                           "subnet", "volume"}
    # An action with no scenario, and a namespace the source is not granted for, have none.
    assert r.scenario_types("ec2:StartInstances", ["instance"]) == set()
    assert r.scenario_types("elasticache:CreateCacheCluster", ["cluster", "parametergroup"]) == set()
    with pytest.raises(ValueError, match="does not give it"):
        r.scenario_types("ec2:RunInstances", [kind for kind in types if kind != "volume"])
    # Each one the operation does not make is read as its service uses it; one it makes stays as it is read.
    named = [{"type": "image", "fill": {"ImageId": "ImageId"}}, {"type": "instance", "fill": {}, "made": True}]
    assert r.with_used(named, {"image", "instance", "volume"}) == named + [
        {"type": "image", "fill": {}, "used": True}, {"type": "volume", "fill": {}, "used": True}]
    assert r.with_used(named, set()) == named


def test_a_create_makes_each_type_its_action_requires_that_its_request_names_none_of():
    named = [{"type": "fleet", "fill": {}, "made": True}, {"type": "subnet", "fill": {"SubnetId": "SubnetId"}}]
    # The reference stars `fleet*` and `instance*`: the fleet it makes already, the instances it launches added.
    assert r.with_required_made(named, "ec2:CreateFleet", {"fleet", "instance", "subnet"}) == named + [
        {"type": "instance", "fill": {}, "made": True}]
    assert r.with_required_made(named, "ec2:CreateFleet", set()) == named
    # An operation of another verb makes nothing it does not name: an instance profile's disassociation.
    assert r.with_required_made([], "ec2:DisassociateIamInstanceProfile", {"instance"}) == []


def test_a_create_does_not_make_what_it_may_make_its_own_from():
    source = {"type": "ipam-pool", "fill": {"IpamPoolId": "SourceIpamPoolId"}}
    scope = {"type": "ipam-scope", "fill": {"IpamScopeId": "IpamScopeId"}}
    named = [dict(source, made=True), scope]
    pool = {"type": "ipam-pool", "fill": {}, "made": True}

    def models(answered: str, *required: str) -> dict[str, dict]:
        text = {"shape": "String"}
        return {"ec2": {"metadata": {"protocol": "ec2"}, "operations": {
            "CreateIpamPool": {"input": {"shape": "Request"}, "output": {"shape": "Result"}}}, "shapes": {
                "String": {"type": "string"},
                "Request": {"type": "structure", "required": list(required), "members": {"SourceIpamPoolId": text}},
                "Result": {"type": "structure", "members": {"IpamPool": {"shape": "IpamPool"}}},
                "IpamPool": {"type": "structure", "members": {"SourceIpamPoolId": text, answered: text}}}}}

    def required_made(kinds: set[str], models: dict[str, dict]) -> list[dict]:
        return r.with_required_made(named, "ec2:CreateIpamPool", kinds, models)

    kinds = {"ipam-pool", "ipam-scope"}
    assert required_made(kinds, models("IpamPoolId")) == [source, scope, pool]
    # The reference requires no pool, every request names the source, or the answer gives no other pool.
    assert required_made({"ipam-scope"}, models("IpamPoolId")) == named
    assert required_made(kinds, models("IpamPoolId", "SourceIpamPoolId")) == named
    assert required_made(kinds, models("State")) == named


def test_the_vendored_table_checks_a_new_ipam_pool_beside_its_source():
    resources = json.loads(r.OUTPUT.read_text(encoding="utf-8"))["operations"]["ec2:CreateIpamPool"]["resources"]
    apis = {"apis": ["ec2/2016-11-15"]}
    assert resources == [{"type": "ipam-pool", "fill": {"IpamPoolId": "SourceIpamPoolId"}, **apis},
                         {"type": "ipam-scope", "fill": {"IpamScopeId": "IpamScopeId"}, **apis},
                         {"type": "ipam-pool", "fill": {}, "made": True, **apis}]


def test_the_vendored_table_checks_a_fleet_on_the_instances_it_launches():
    table = json.loads(r.OUTPUT.read_text(encoding="utf-8"))["operations"]
    assert {"type": "instance", "fill": {}, "made": True, "apis": ["ec2/2016-11-15"]} in \
        table["ec2:CreateFleet"]["resources"]
    assert {"type": "snapshot", "fill": {}, "made": True, "apis": ["ec2/2016-11-15"]} in \
        table["ec2:CreateImage"]["resources"]


def test_a_list_documented_as_defining_things_a_launch_attaches_names_their_type_for_its_service_to_say():
    shapes = {"Req": {"type": "structure", "members": {"Configs": {"shape": "Configs"}}},
              "Configs": {"type": "list", "member": {"shape": "Config"}},
              "Config": {"type": "structure", "members": {"Overrides": {"shape": "Overrides"}}},
              "Overrides": {"type": "list", "member": {"shape": "Override"}},
              "Override": {"type": "structure", "members": {"BlockDeviceMappings": {
                  "shape": "Mappings", "documentation": "<p>The block device mappings, which define the EBS volumes "
                                                        "and instance store volumes to attach to the instance at "
                                                        "launch.</p>"}}},
              "Mappings": {"type": "list", "member": {"shape": "Mapping"}},
              "Mapping": {"type": "structure", "members": {"DeviceName": {"shape": "String"}}},
              "String": {"type": "string"}}
    models = {"ec2": {"metadata": {"protocol": "ec2", "apiVersion": "2016-11-15"},
                      "operations": {"CreateFleet": {"input": {"shape": "Req"}}}, "shapes": shapes}}
    # The plural naming a type the action acts on, at any depth; "ebs" names no `eb`.
    assert r.defined_types(models, "CreateFleet", ["fleet", "volume"], []) == {"volume"}
    # A type the action does not act on, or one a resource already names, is not added.
    assert r.defined_types(models, "CreateFleet", ["fleet"], []) == set()
    assert r.defined_types(models, "CreateFleet", ["volume"], [{"type": "volume", "fill": {}, "made": True}]) == set()
    assert r.with_used([], r.defined_types(models, "CreateFleet", ["volume"], [])) == [
        {"type": "volume", "fill": {}, "used": True}]


def test_the_vendored_table_reads_a_capacity_reservation_two_structures_deep_and_a_fleets_volumes():
    table = json.loads(r.OUTPUT.read_text(encoding="utf-8"))["operations"]
    assert {"type": "capacity-reservation", "fill": {
        "CapacityReservationId": "CapacityReservationSpecification.CapacityReservationTarget.CapacityReservationId"},
        "apis": ["ec2/2016-11-15"]} in table["ec2:RunInstances"]["resources"]
    # A list there names one reservation for each of its values.
    assert {"type": "capacity-reservation", "fill": {
        "CapacityReservationId": "ReservedCapacityOptions.CapacityReservationTarget.CapacityReservationIds[]"},
        "apis": ["ec2/2016-11-15"]} in table["ec2:CreateFleet"]["resources"]
    assert table["ec2:CreateFleet"]["ec2Query"][
        "ReservedCapacityOptions.CapacityReservationTarget.CapacityReservationIds[]"] == \
        "ReservedCapacityOptions.CapacityReservationTarget.CapacityReservationId"
    # A field two structures deep naming a placement group fills no security group, on an action acting on none.
    assert not any("Placement.GroupId" in json.dumps(resource) for resource in table["ec2:ImportInstance"]["resources"])
    # A list inside a top-level structure names one resource for each value, an imported instance's security groups,
    # unless it holds what its operation leaves out, the data volumes CreateSnapshots does not snapshot, or ARNs.
    assert {"type": "security-group", "fill": {"SecurityGroupId": "LaunchSpecification.GroupIds[]"},
            "apis": ["ec2/2016-11-15"]} in table["ec2:ImportInstance"]["resources"]
    assert not any("ExcludeDataVolumeIds" in json.dumps(resource)
                   for resource in table["ec2:CreateSnapshots"]["resources"])
    assert not any("multiRegionProperties.clusters" in json.dumps(resource)
                   for resource in table["dsql:CreateCluster"]["resources"])
    # A bare field two structures deep is no Glue catalog's: UpdateCatalog's own CatalogId finds it.
    assert {"type": "catalog", "fill": {}, "find": ["CatalogId"], "apis": ["json/2017-03-31"]} in \
        table["glue:UpdateCatalog"]["resources"]
    # The volumes a fleet's overrides define are its service's to say.
    assert {"type": "volume", "fill": {}, "used": True, "apis": ["ec2/2016-11-15"]} in \
        table["ec2:CreateFleet"]["resources"]


def test_the_vendored_table_checks_a_create_read_through_its_targets_on_what_it_makes():
    table = json.loads(r.OUTPUT.read_text(encoding="utf-8"))["operations"]
    # CreateFlowLogs is read through the ids it names, and the reference stars `vpc-flow-log*`, which none of the
    # types they are read as is: the flow log it makes is checked beside them.
    flow_logs = table["ec2:CreateFlowLogs"]
    assert flow_logs["resources"] == [{"type": "vpc-flow-log", "fill": {}, "made": True, "apis": ["ec2/2016-11-15"]}]
    assert "vpc-flow-log" not in flow_logs["targets"]["prefixes"]
    # No other operation read through its targets makes anything: a type its targets read is named. Outside
    # EC2 an id list stands beside the request's named resources, which the entry keeps.
    makers = [operation for operation, entry in table.items() if "targets" in entry and entry["resources"]
              and r.namespace_of(operation) == "ec2"]
    assert makers == ["ec2:CreateFlowLogs"]


def test_a_type_its_service_uses_is_read_no_other_way():
    types, formats = ["volume"], {"volume": "arn:${Partition}:ec2:${Region}:${Account}:volume/${VolumeId}"}
    assert r._resource_problems("ec2:RunInstances", {"type": "volume", "fill": {}, "used": True}, types, formats) == []
    for bad in ({"type": "volume", "fill": {}, "used": False},
                {"type": "volume", "fill": {"VolumeId": "VolumeId"}, "used": True},
                {"type": "volume", "fill": {}, "used": True, "made": True},
                {"type": "volume", "fill": {}, "used": True, "when": {"VolumeId": [None]}}):
        assert r._resource_problems("ec2:RunInstances", bad, types, formats), bad


def test_a_member_holding_another_services_arn_names_nothing_of_the_namespace(tmp_path):
    # Route 53 Resolver's CreateOutpostResolver names the Outpost it runs on in its OutpostArn, an outposts ARN, whose
    # name begins its own outpost resolver's.
    service = model({"CreateOutpostResolver": {"Name": "String", "OutpostArn": "OutpostArn",
                                               "ResolverArn": "ResolverArn"}})
    service["shapes"]["OutpostArn"] = {"type": "string",
                                       "pattern": "^arn:aws([a-z-]+)?:outposts:[a-z\\d-]+:\\d{12}:outpost/.+"}
    service["shapes"]["ResolverArn"] = {"type": "string", "pattern": "^arn:aws([a-z-]+)?:svc:[a-z\\d-]+:\\d{12}:.+"}
    write_models(tmp_path, {"svc": service})
    models = r.load_models(tmp_path, {"svc"})
    formats = {"outpost-resolver": "arn:${Partition}:svc:${Region}:${Account}:outpost-resolver/${ResourceId}"}
    assert r.foreign_arn_members(models, "CreateOutpostResolver", formats) == {"OutpostArn"}
    members = {"Name": "Name", "OutpostArn": "OutpostArn"}
    assert r.resources_for("svc:CreateOutpostResolver", ["outpost-resolver"], formats, members) == [
        {"types": ["outpost-resolver"], "arn": "OutpostArn"}]
    assert r.resources_for("svc:CreateOutpostResolver", ["outpost-resolver"], formats, members,
                           foreign={"OutpostArn"}) == [{"type": "outpost-resolver", "fill": {}}]


def test_a_member_named_after_a_type_and_its_variable_fills_that_type():
    # MemoryDB's cluster and multi-Region cluster both name their variable ClusterName.
    formats = {"cluster": "arn:${Partition}:svc:${Region}:${Account}:cluster/${ClusterName}",
               "multiregioncluster": "arn:${Partition}:svc::${Account}:multiregioncluster/${ClusterName}",
               "snapshot": "arn:${Partition}:svc:${Region}:${Account}:snapshot/${SnapshotName}"}
    members = {"ClusterName": "ClusterName", "MultiRegionClusterName": "MultiRegionClusterName",
               "FinalSnapshotName": "FinalSnapshotName"}
    # DeleteCluster: nothing read its cluster, which ClusterName names.
    read = [{"type": "multiregioncluster", "fill": {"ClusterName": "MultiRegionClusterName"}}]
    assert r.with_type_named_members(read, ["cluster", "multiregioncluster", "snapshot"], formats, members) == read + [
        {"type": "cluster", "fill": {"ClusterName": "ClusterName"}}]
    # CreateCluster: the multi-Region cluster took the new regional cluster's ClusterName.
    created = [{"type": "multiregioncluster", "fill": {"ClusterName": "ClusterName"}, "made": True}]
    assert r.with_type_named_members(created, ["multiregioncluster"], formats, members) == [
        {"type": "multiregioncluster", "fill": {"ClusterName": "MultiRegionClusterName"}, "made": True}]
    # A member that does not end in the variable's name names nothing: RDS's DBName is a database, not
    # `${DbInstanceName}`.
    db = {"db": "arn:${Partition}:svc:${Region}:${Account}:db:${DbInstanceName}"}
    assert r.with_type_named_members([], ["db"], db, {"DBName": "DBName"}) == []
    # A member two types may take names neither alone: SSM's InstanceId, an instance or a managed instance.
    shared = {"instance": "arn:${Partition}:ec2:${Region}:${Account}:instance/${InstanceId}",
              "managed-instance": "arn:${Partition}:svc:${Region}:${Account}:managed-instance/${InstanceId}"}
    assert r.with_type_named_members([], ["instance", "managed-instance"], shared, {"InstanceId": "InstanceId"}) == []
    # For the type an operation is about, a member the variable's name ends in names it: SageMaker's JobName, of an
    # inference recommendations job, read where nothing names it and where a create leaves its id open.
    jobs = {"inference-recommendations-job": "arn:${Partition}:svc:${Region}:${Account}:"
            "inference-recommendations-job/${InferenceRecommendationsJobName}"}
    named_job = {"type": "inference-recommendations-job", "fill": {"InferenceRecommendationsJobName": "JobName"}}
    assert r.with_type_named_members([], ["inference-recommendations-job"], jobs, {"JobName": "JobName"},
                                     "inferencerecommendationsjob") == [named_job]
    assert r.with_type_named_members([{"type": "inference-recommendations-job", "fill": {}}],
                                     ["inference-recommendations-job"], jobs, {"JobName": "JobName"},
                                     "inferencerecommendationsjob") == [named_job]
    # Not for an operation about something else, nor from a bare Name.
    assert r.with_type_named_members([], ["inference-recommendations-job"], jobs, {"JobName": "JobName"},
                                     "model") == []
    assert r.with_type_named_members([], ["inference-recommendations-job"], jobs, {"Name": "Name"},
                                     "inferencerecommendationsjob") == []


def test_a_structure_named_after_the_type_gives_its_name_to_a_type_named_by_nothing_else(tmp_path):
    # Config's PutConfigurationRecorder names its recorder in ConfigurationRecorder.name.
    service = model({"PutRecorder": {"Recorder": "Recorder"}})
    service["shapes"]["Recorder"] = {"type": "structure", "members": {"name": {"shape": "String"},
                                                                      "roleARN": {"shape": "String"}}}
    write_models(tmp_path, {"svc": service})
    models = r.load_models(tmp_path, {"svc"})
    assert r.structure_name_fields(models, "PutRecorder", ["recorder"]) == {"recorder": "Recorder.name"}
    formats = {"recorder": "arn:${Partition}:svc:${Region}:${Account}:recorder/${RecorderName}/${RecorderId}"}
    assert r.with_structure_names([{"type": "recorder", "fill": {}}], formats, {"recorder": "Recorder.name"}) == [
        {"type": "recorder", "fill": {"RecorderName": "Recorder.name"}}]
    # A row another rule filled keeps its fill, and a format of two names says nothing about which one it is.
    given = [{"type": "recorder", "fill": {"RecorderId": "Id"}}]
    assert r.with_structure_names(given, formats, {"recorder": "Recorder.name"}) == given
    two = {"recorder": "arn:${Partition}:svc:${Region}:${Account}:recorder/${GroupName}/${RecorderName}"}
    assert r.with_structure_names([{"type": "recorder", "fill": {}}], two, {"recorder": "Recorder.name"}) == [
        {"type": "recorder", "fill": {}}]


def test_a_structure_named_after_the_type_inside_a_request_structure_selects_it_by_its_name_or_arn(tmp_path):
    # SES v2's SendEmail names its template in Content.Template.TemplateName or Content.Template.TemplateArn.
    service = model({"SendThing": {"Content": "Content", "Other": "Content"}})
    service["shapes"]["Content"] = {"type": "structure", "members": {"Template": {"shape": "Template"},
                                                                     "Simple": {"shape": "Template"}}}
    service["shapes"]["Template"] = {"type": "structure", "members": {"TemplateName": {"shape": "String"},
                                                                     "TemplateArn": {"shape": "String"},
                                                                     "TemplateData": {"shape": "String"}}}
    write_models(tmp_path, {"svc": service})
    models = r.load_models(tmp_path, {"svc"})
    # Two request structures holding it say nothing about which one selects it.
    assert r.nested_type_selectors(models, "SendThing", ["template", "pool"]) == {}
    del service["shapes"]["SendThingIn"]["members"]["Other"]
    write_models(tmp_path / "one", {"svc": service})
    models = r.load_models(tmp_path / "one", {"svc"})
    selectors = r.nested_type_selectors(models, "SendThing", ["template", "pool"])
    assert selectors == {"template": {"Name": "Content.Template.TemplateName", "Arn": "Content.Template.TemplateArn"}}
    formats = {"template": "arn:${Partition}:svc:${Region}:${Account}:template/${TemplateName}",
               "pool": "arn:${Partition}:svc:${Region}:${Account}:pool/${PoolName}"}
    given = [{"type": "pool", "fill": {"PoolName": "Pool"}}]
    assert r.with_nested_type_selectors(given, ["template", "pool"], formats, selectors) == given + [
        {"types": ["template", "pool"], "arn": "Content.Template.TemplateArn"},
        {"type": "template", "fill": {"TemplateName": "Content.Template.TemplateName"}}]
    assert r.FILL_PATH_RE.match("Content.Template.TemplateName")
    assert r.ARN_PATH_RE.match("Content.Template.TemplateArn")


def test_each_list_element_holding_a_structure_named_after_the_type_names_it_by_its_identifier(tmp_path):
    # Marketplace's StartChangeSet names the entity each change acts on in ChangeSet[].Entity.Identifier.
    service = model({"StartThing": {"Catalog": "String", "Changes": "Changes"}})
    service["shapes"]["Changes"] = {"type": "list", "member": {"shape": "Change"}}
    service["shapes"]["Change"] = {"type": "structure", "members": {"ChangeType": {"shape": "String"},
                                                                    "Entity": {"shape": "Entity"}}}
    service["shapes"]["Entity"] = {"type": "structure", "members": {"Type": {"shape": "String"},
                                                                    "Identifier": {"shape": "String"}}}
    service["shapes"]["StartThingIn"]["required"] = ["Catalog", "Changes"]
    write_models(tmp_path, {"svc": service})
    models = r.load_models(tmp_path, {"svc"})
    identifiers = r.entry_identifiers(models, "StartThing", ["entity"])
    assert identifiers == {"entity": "Changes[].Entity.Identifier"}
    formats = {"entity": "arn:${Partition}:svc:${Region}:${Account}:${Catalog}/${EntityType}/${ResourceId}"}
    assert r.read_resources("svc:StartThing", ["entity"], formats, models) == [
        {"type": "entity", "fill": {"Catalog": "Catalog", "ResourceId": "Changes[].Entity.Identifier"}}]
    # A type no row names yet is named by it alone, one whose id a member fills already keeps it, and a format of
    # other than one id variable says nothing about which one it fills.
    assert r.with_entry_identifiers([], formats, identifiers) == [
        {"type": "entity", "fill": {"ResourceId": "Changes[].Entity.Identifier"}}]
    given = [{"type": "entity", "fill": {"ResourceId": "EntityId"}}]
    assert r.with_entry_identifiers(given, formats, identifiers) == given
    two = {"entity": "arn:${Partition}:svc:${Region}:${Account}:${Catalog}/${GroupId}/${ResourceId}"}
    assert r.with_entry_identifiers([], two, identifiers) == []
    # Two lists holding such a structure say nothing about which one names it.
    service["shapes"]["StartThingIn"]["members"]["Undo"] = {"shape": "Changes"}
    write_models(tmp_path / "two", {"svc": service})
    assert r.entry_identifiers(r.load_models(tmp_path / "two", {"svc"}), "StartThing", ["entity"]) == {}


def test_a_batch_checked_as_another_operations_action_names_in_each_entry_what_its_request_names(tmp_path):
    # Marketplace's BatchDescribeEntities is checked as DescribeEntity, each EntityRequestList entry giving a Catalog
    # and an EntityId as DescribeEntity's request does.
    def service(protocol: str = "rest-json", both: bool = False) -> dict:
        built = model({"DescribeThing": {"Catalog": "String", "ThingId": "String"},
                       "BatchDescribeThings": {"Requests": "Requests", "Others": "Others"}}, protocol)
        built["shapes"]["Requests"] = {"type": "list", "member": {"shape": "Request"}}
        built["shapes"]["Request"] = {"type": "structure", "members": {"Catalog": {"shape": "String"},
                                                                       "ThingId": {"shape": "String"}}}
        built["shapes"]["Others"] = {"type": "list", "member": {"shape": "Other"}}
        built["shapes"]["Other"] = {"type": "structure", "members": {"Catalog": {"shape": "String"}}}
        if both:
            built["shapes"]["Other"]["members"]["ThingId"] = {"shape": "String"}
        return built
    formats = {"thing": "arn:${Partition}:svc:${Region}:${Account}:${Catalog}/thing/${ThingId}"}
    write_models(tmp_path, {"svc": service()})
    models = r.load_models(tmp_path, {"svc"})
    batch = "svc:BatchDescribeThings"
    assert r.with_batch_entries([], batch, "svc:DescribeThing", ["thing"], formats, models) == [
        {"type": "thing", "fill": {"Catalog": "Requests[].Catalog", "ThingId": "Requests[].ThingId"}}]
    # A request the rules read already, one checked as its own action or one of another namespace stays as it is.
    given = [{"type": "thing", "fill": {"ThingId": "Id"}}]
    assert r.with_batch_entries(given, batch, "svc:DescribeThing", ["thing"], formats, models) == given
    assert r.with_batch_entries([], batch, batch, ["thing"], formats, models) == []
    assert r.with_batch_entries([], batch, "other:DescribeThing", ["thing"], formats, models) == []
    # Two lists whose elements hold every member say nothing about which one names the entries.
    write_models(tmp_path / "both", {"svc": service(both=True)})
    assert r.with_batch_entries([], batch, "svc:DescribeThing", ["thing"], formats,
                                r.load_models(tmp_path / "both", {"svc"})) == []
    # A request of another protocol than JSON, whose elements the reader does not read one at a time, is refused.
    write_models(tmp_path / "query", {"svc": service("query")})
    with pytest.raises(ValueError, match="one element at a time"):
        r.with_batch_entries([], batch, "svc:DescribeThing", ["thing"], formats,
                             r.load_models(tmp_path / "query", {"svc"}))


def test_fields_of_each_of_one_lists_structures_may_fill_several_variables():
    document = good_document()
    document["operations"]["svc:B"]["resources"][0]["fill"] = {"GroupName": "Groups[].Name", "GroupId": "Groups[].Id"}
    assert r.validate(document) == []
    document["operations"]["svc:B"]["resources"][0]["fill"]["GroupId"] = "Others[].Id"
    assert any("more than one list" in problem for problem in r.validate(document))


def test_an_account_member_of_a_types_own_structure_gives_that_types_account_alone(tmp_path):
    service = model({"RestoreThing": {"ThingName": "String", "PoolId": "String", "OwnerAccount": "String"}})
    service["shapes"]["Thing"] = {"type": "structure", "members": {"OwnerAccount": {"shape": "String"}}}
    service["shapes"]["Pool"] = {"type": "structure", "members": {"PoolId": {"shape": "String"}}}
    write_models(tmp_path, {"svc": service})
    models = r.load_models(tmp_path, {"svc"})
    assert r.structure_account_members(models, "RestoreThing", ["thing", "pool"]) == {"thing": "OwnerAccount"}
    resources = [{"type": "thing", "fill": {"ThingName": "ThingName"}}, {"type": "pool", "fill": {"PoolId": "PoolId"}},
                 {"types": ["thing"], "arn": "ThingArn"}]
    assert r.with_structure_account(resources, FORMATS, {"thing": "OwnerAccount"}) == [
        {"type": "thing", "fill": {"ThingName": "ThingName"}, "account": "OwnerAccount"},
        {"type": "pool", "fill": {"PoolId": "PoolId"}}, {"types": ["thing"], "arn": "ThingArn"}]
    # An account another rule gave stays, and a format without an account takes none.
    given = [{"type": "thing", "fill": {}, "account": "registryId"}]
    assert r.with_structure_account(given, FORMATS, {"thing": "OwnerAccount"}) == given
    assert r.with_structure_account([{"type": "catalog", "fill": {}}], {"catalog": "arn:${Partition}:svc:::catalog"},
                                    {"catalog": "OwnerAccount"}) == [{"type": "catalog", "fill": {}}]
    # A structure with two such members says nothing about which one is its account.
    service["shapes"]["Thing"]["members"]["SourceAccount"] = {"shape": "String"}
    service["shapes"]["RestoreThingIn"]["members"]["SourceAccount"] = {"shape": "String"}
    write_models(tmp_path / "two", {"svc": service})
    assert r.structure_account_members(r.load_models(tmp_path / "two", {"svc"}), "RestoreThing", ["thing"]) == {}


ACCOUNTS = {"account": "arn:${Partition}:account::${Account}:account",
            "accountInOrganization":
                "arn:${Partition}:account::${ManagementAccountId}:account/o-${OrganizationId}/${MemberAccountId}"}


def test_an_account_member_names_the_account_an_arn_names_before_the_one_it_is_in():
    # AccountId is the member account; the management account, the ARN's own, and the organization stay open.
    assert r.resources_for("account:GetAlternateContact", ["accountInOrganization"], ACCOUNTS,
                           members("AccountId")) == [
        {"type": "accountInOrganization", "fill": {"MemberAccountId": "AccountId"}}]


def test_an_account_alone_applies_to_a_request_leaving_out_the_optional_account_member_naming_another():
    named = r.resources_for("account:GetAlternateContact", ["account", "accountInOrganization"], ACCOUNTS,
                            members("AccountId"))
    assert named == [{"type": "account", "fill": {}},
                     {"type": "accountInOrganization", "fill": {"MemberAccountId": "AccountId"}}]
    absent = r.with_absent_account(named, ACCOUNTS, ["AccountId"], {"AccountId"})
    assert absent == [{"type": "account", "fill": {}, "when": {"AccountId": [None]}}, named[1]]
    # The account member then gives the account of neither: the caller's own, or the one the member fills.
    assert r.with_account(absent, ACCOUNTS, ["AccountId"]) == absent
    # A required member is always there; one naming nothing else gives the account its account.
    assert r.with_absent_account(named, ACCOUNTS, ["AccountId"], set()) == named
    alone = [{"type": "account", "fill": {}}]
    assert r.with_absent_account(alone, ACCOUNTS, ["AccountId"], {"AccountId"}) == alone
    assert r.with_account(alone, ACCOUNTS, ["AccountId"]) == [{"type": "account", "fill": {}, "account": "AccountId"}]


@pytest.mark.parametrize("member", ["ownerAccount", "resourceAccount"])
@pytest.mark.parametrize("pattern", ["[0-9]{12}", r"(\d{12})"])
def test_an_account_member_typed_elsewhere_in_the_service_is_inferred_only_for_non_creates(tmp_path, member, pattern):
    service = model({"GetThing": {member: "String"},
                     "CreateThing": {member: "String"},
                     "ListThings": {member: "AccountId"},
                     "CreateOther": {member: "DirectAccountId"}})
    service["shapes"]["AccountId"]["pattern"] = pattern
    service["shapes"]["DirectAccountId"] = {"type": "string", "pattern": "[0-9]{12}"}
    write_models(tmp_path, {"svc": service})
    models = r.load_models(tmp_path, {"svc"})
    assert r.account_members(models, "GetThing") == [member]
    assert r.account_members(models, "CreateThing") == []
    assert r.account_members(models, "ListThings") == [member]
    assert r.account_members(models, "CreateOther") == [member]


def test_an_account_member_naming_another_records_account_gives_none(tmp_path):
    # CloudFormation's StackInstanceAccount is the account of a StackInstance, not of the stack set it belongs to.
    service = model({"DescribeStackInstance": {"StackInstanceAccount": "AccountId", "OwnerAccount": "AccountId"}})
    service["shapes"]["AccountId"]["pattern"] = "^[0-9]{12}$"
    service["shapes"]["StackInstance"] = {"type": "structure", "members": {}}
    write_models(tmp_path, {"svc": service})
    models = r.load_models(tmp_path, {"svc"})
    assert r.account_members(models, "DescribeStackInstance") == ["OwnerAccount"]


def test_account_member_inference_does_not_cross_service_models(tmp_path):
    write_models(tmp_path, {"svc": model({"GetThing": {"ownerAccount": "String"}}),
                            "other": model({"ListThings": {"ownerAccount": "AccountId"}})})
    models = r.load_models(tmp_path, {"svc", "other"})
    assert r.account_members(models, "GetThing") == []


def test_redshift_serverless_account_inference_preserves_the_generated_resources():
    from regen_partitions import resolve_botocore_data

    document = json.loads(r.OUTPUT.read_text())
    data, _ = resolve_botocore_data(None)
    models = r.load_models(data, set(document["namespaces"]["redshift-serverless"]))
    account_operations = set()
    for operation, entry in document["operations"].items():
        if not operation.startswith("redshift-serverless:"):
            continue
        # An operation checked as several actions is read, as the file is built, with the ones it is checked as.
        upstream = {"action": entry["action"], "types": entry["types"], **(
            {"actions": entry["actions"], "authorized": sorted(entry["actions"])} if "actions" in entry else {})}
        derived = r.with_read_apis(r.entry_for(operation, upstream, document["arnFormats"]["redshift-serverless"],
                                               models, {}, document["forwardedActions"]), operation, models)
        assert derived == entry, operation
        if any(resource.get("account") == "ownerAccount" for resource in entry["resources"]):
            account_operations.add(operation.split(":", 1)[1])
    # The snapshot a request names is its ownerAccount's: botocore 1.44.14 types the member `.*(\d{12}).*`, no
    # account id pattern, so it is the Snapshot structure's own ownerAccount that says so (structure_account_members).
    assert account_operations == {"GetSnapshot", "RestoreFromSnapshot"}


def test_a_format_whose_account_is_an_account_id_variable_takes_the_account_every_other_format_does():
    documents = [reference("svc", {}, {"agent": "arn:${Partition}:svc:${Region}:${AccountId}:agent/${AgentId}",
                                       "account": "arn:${Partition}:svc:::account/${AccountId}",
                                       "thing": FORMATS["thing"]})]
    # An account id in the resource, past the account, stays a variable a member fills.
    assert r.arn_formats(documents, {"svc"}) == {"svc": {
        "account": "arn:${Partition}:svc:::account/${AccountId}",
        "agent": "arn:${Partition}:svc:${Region}:${Account}:agent/${AgentId}",
        "thing": FORMATS["thing"]}}


def test_a_file_that_is_not_json_is_reported_and_not_read(isolated, tmp_path, capsys):
    output = tmp_path / "iam-request-resources.json"
    output.write_text("{not json", encoding="utf-8")

    for mode in ("--check", "--verify"):
        assert r.main([mode, "--output", str(output)]) == 1
        assert "could not be read" in capsys.readouterr().err


def test_a_file_that_cannot_be_read_is_reported(isolated, tmp_path, capsys):
    output = tmp_path / "iam-request-resources.json"
    output.write_text("{}", encoding="utf-8")

    def refuse(*args, **kwargs):
        raise PermissionError(13, "Permission denied")

    # The read is refused rather than the file made unreadable, which a run as root could read anyway.
    isolated.setattr(Path, "read_text", refuse)
    assert r.main(["--check", "--output", str(output)]) == 1
    assert "could not be read" in capsys.readouterr().err


def test_a_hand_edited_entry_does_not_match_botocore(isolated, tmp_path):
    write_models(tmp_path, {"svc": model({"GetThing": {"ThingName": "String"}, "ListThings": {}})})
    document = r.build(DOCUMENTS, "test", tmp_path, "botocore test")
    document["operations"]["svc:GetThing"]["resources"] = []
    assert r.validate(with_apis_named(document)) == []
    assert len(r.derive(document, tmp_path)) == 1


THINGS = {"thing": "arn:${Partition}:svc:${Region}:${Account}:thing/${ThingName}",
          "thingversion": "arn:${Partition}:svc:${Region}:${Account}:thing/${ThingName}:${ThingVersion}"}


def test_a_type_another_qualifies_and_no_action_acts_on_is_checked_without_the_qualifier(isolated, tmp_path):
    write_models(tmp_path, {"svc": model({"GetThing": {"ThingName": "String"}, "ListThings": {}})})
    documents = [reference("svc", {"GetThing": ["thing"], "ListThings": []}, THINGS)]
    document = r.build(documents, "test", tmp_path, "botocore test")
    # `thingversion` is a thing's format and one more `:${...}`, and no action acts on it.
    assert document["unqualified"] == {"svc": ["thing"]}
    assert r.validate(with_apis_named(document)) == [] and r.derive(document, tmp_path) == []
    # A hand edit no longer matches.
    document["unqualified"] = {}
    assert r.validate(with_apis_named(document)) == [] and len(r.derive(document, tmp_path)) == 1
    # An action acting on the qualified type checks it on its own ARN.
    documents = [reference("svc", {"GetThing": ["thing"], "ListThings": ["thingversion"]}, THINGS)]
    assert r.build(documents, "test", tmp_path, "botocore test")["unqualified"] == {}


def test_a_member_documented_to_take_a_selector_after_the_name_checks_its_type_without_it(isolated, tmp_path):
    documented_ = model({"GetThing": {"ThingName": "String"}, "ListThings": {}})
    documented_["shapes"]["GetThingIn"]["members"]["ThingName"]["documentation"] = (
        '<p>The thing. To read a version, use "ThingName": "name:version".</p>')
    write_models(tmp_path, {"svc": documented_})
    document = r.build([reference("svc", {"GetThing": ["thing"], "ListThings": []}, {"thing": THINGS["thing"]})],
                       "test", tmp_path, "botocore test")
    assert document["unqualified"] == {"svc": ["thing"]}
    assert r.derive(document, tmp_path) == []
    # Without that form documented, the thing is checked as given.
    write_models(tmp_path / "plain", {"svc": model({"GetThing": {"ThingName": "String"}, "ListThings": {}})})
    assert r.build([reference("svc", {"GetThing": ["thing"], "ListThings": []}, {"thing": THINGS["thing"]})],
                   "test", tmp_path / "plain", "botocore test")["unqualified"] == {}


def test_a_type_whose_arn_shape_takes_a_segment_past_its_name_has_an_id_its_service_mints(isolated, tmp_path):
    minted = model({"GetThing": {"ThingName": "String"}, "ListThings": {}})
    minted["shapes"]["ThingArn"] = {"type": "string",
                                    "pattern": "^arn:aws:svc:[a-z0-9-]+:[0-9]{12}:thing\\/[\\.\\-_A-Za-z0-9]+\\/[\\-A-Za-z0-9]+$"}
    write_models(tmp_path, {"svc": minted})
    document = r.build(DOCUMENTS, "test", tmp_path, "botocore test")
    assert document["mintedIds"] == {"svc": ["thing"]}
    assert r.validate(with_apis_named(document)) == [] and r.derive(document, tmp_path) == []
    document["mintedIds"] = {}
    assert len(r.derive(document, tmp_path)) == 1
    # One segment that may hold slashes is the name alone.
    minted["shapes"]["ThingArn"]["pattern"] = "^arn:aws:svc:[a-z0-9-]+:[0-9]{12}:thing\\/([a-zA-Z0-9-_\\.\\/]*)"
    write_models(tmp_path / "plain", {"svc": minted})
    assert r.build(DOCUMENTS, "test", tmp_path / "plain", "botocore test")["mintedIds"] == {}


def test_a_create_documenting_characters_its_service_mints_after_a_name_gives_them_open(isolated, tmp_path):
    # Secrets Manager: "automatically adds a hyphen and six random characters after the secret name at the end of
    # the ARN".
    service = model({"CreateThing": {"Name": "String"}, "GetThing": {"ThingName": "String"}, "ListThings": {}})
    service["shapes"]["CreateThingIn"]["members"]["Name"]["documentation"] = (
        "<p>The name of the new thing.</p> <p>Svc automatically adds a hyphen and six random characters after the "
        "thing name at the end of the ARN.</p>")
    write_models(tmp_path, {"svc": service})
    documents = [reference("svc", {"CreateThing": ["thing"], "GetThing": ["thing"], "ListThings": []},
                           {"thing": FORMATS["thing"]})]
    document = r.build(documents, "test", tmp_path, "botocore test")
    assert document["mintedSuffixes"] == {"svc": {"thing": "-??????"}}
    assert without_apis(document["operations"]["svc:CreateThing"]["resources"]) == [{"type": "thing", "fill": {"ThingName": "Name"}}]
    assert r.validate(with_apis_named(document)) == [] and r.derive(document, tmp_path) == []
    document["mintedSuffixes"] = {}
    assert any("minted suffix" in problem for problem in r.derive(document, tmp_path))
    for bad in ({"svc": {"thing": "??????"}}, {"svc": {"group": "-??"}}, {"svc": {"thing": "-ab"}}, {"svc": {}}):
        document["mintedSuffixes"] = bad
        assert any("mintedSuffixes" in problem for problem in r.validate(document)), bad
    # Undocumented, the thing has no suffix.
    write_models(tmp_path / "plain", {"svc": model({"CreateThing": {"Name": "String"},
                                                    "GetThing": {"ThingName": "String"}, "ListThings": {}})})
    assert r.build(documents, "test", tmp_path / "plain", "botocore test")["mintedSuffixes"] == {}


def test_a_type_whose_arn_is_all_an_id_its_service_mints_is_found_by_its_documented_key_or_its_name(isolated, tmp_path):
    documents = [reference("svc", {"PutTarget": ["target"], "TagTarget": ["target"], "GetByResource": ["target"],
                                   "RunOn": ["target", "group"], "RenameGroup": ["group"]},
                           {"target": "arn:${Partition}:svc:${Region}:${Account}:target/${ResourceId}",
                            "group": "arn:${Partition}:svc:${Region}:${Account}:group/${GroupId}"})]
    found = model({"PutTarget": {"Namespace": "String", "ResourceId": "String", "Dimension": "String"},
                   "TagTarget": {"ResourceArn": "String"},
                   "GetByResource": {"ResourceId": "String"},
                   "RunOn": {"GroupName": "String"}, "RenameGroup": {"GroupName": "String"}})
    found["operations"]["PutTarget"]["documentation"] = (
        "<p>Targets are uniquely identified by the combination of namespace, resource ID, and dimension.</p>")
    write_models(tmp_path, {"svc": found})
    document = r.build(documents, "test", tmp_path, "botocore test")
    assert r.validate(with_apis_named(document)) == [] and r.derive(document, tmp_path) == []
    operations = document["operations"]
    # Found by its documented key, in the request's order, rather than filled by ResourceId, not the id its ARN ends in.
    assert without_apis(operations["svc:PutTarget"]["resources"]) == [
        {"type": "target", "fill": {}, "find": ["Namespace", "ResourceId", "Dimension"]}]
    # Its ARN names it as given, and a request lacking a member of its key names none.
    assert without_apis(operations["svc:TagTarget"]["resources"]) == [{"types": ["target"], "arn": "ResourceArn"}]
    assert without_apis(operations["svc:GetByResource"]["resources"]) == []
    # Found by its name, its id being one no request gives.
    assert without_apis(operations["svc:RunOn"]["resources"]) == [{"type": "group", "fill": {}, "find": ["GroupName"]}]
    # Where a request gives the id, a name beside it is a new name, not the group's.
    found["shapes"]["RenameGroupIn"]["members"]["GroupId"] = {"shape": "String"}
    write_models(tmp_path / "given", {"svc": found})
    renamed = r.build(documents, "test", tmp_path / "given", "botocore test")["operations"]
    assert without_apis(renamed["svc:RenameGroup"]["resources"]) == [{"type": "group", "fill": {"GroupId": "GroupId"}}]
    assert not any("find" in resource for resource in renamed["svc:RunOn"]["resources"])
    # A hand edit no longer matches.
    operations["svc:PutTarget"]["resources"] = [{"type": "target", "fill": {"ResourceId": "ResourceId"}}]
    assert len(r.derive(document, tmp_path)) == 1


def test_a_member_naming_a_resource_of_no_type_names_what_its_record_says_it_runs_on_through_it(isolated, tmp_path):
    documents = [reference("svc", {"Run": ["cluster", "group"], "RunOnGroup": ["group"], "RunOnCluster": ["cluster"],
                                   "ListSessions": []},
                           {"cluster": "arn:${Partition}:svc:${Region}:${Account}:cluster:${ClusterName}",
                            "group": "arn:${Partition}:svc:${Region}:${Account}:group/${GroupId}"})]
    sessions = model({"Run": {"SessionId": "String"}, "RunOnGroup": {"SessionId": "String"},
                      "RunOnCluster": {"Sql": "String"}, "ListSessions": {"SessionId": "String"}})
    # A session's record holds its id beside the cluster or group it runs on.
    sessions["shapes"]["SessionData"] = {"type": "structure", "members": {
        "SessionId": {"shape": "String"}, "ClusterIdentifier": {"shape": "String"}, "GroupId": {"shape": "String"},
        "Status": {"shape": "String"}}}
    write_models(tmp_path, {"svc": sessions})
    document = r.build(documents, "test", tmp_path, "botocore test")
    assert r.validate(with_apis_named(document)) == [] and r.derive(document, tmp_path) == []
    operations = document["operations"]
    assert without_apis(operations["svc:Run"]["resources"]) == [{"types": ["cluster", "group"], "through": "SessionId"}]
    assert without_apis(operations["svc:RunOnGroup"]["resources"])[-1] == {"types": ["group"], "through": "SessionId"}
    # Not by a request without the member, nor for an action acting on none of the types.
    assert not any("through" in resource for resource in operations["svc:RunOnCluster"]["resources"])
    assert without_apis(operations["svc:ListSessions"]["resources"]) == []
    # Without the record, the session reaches nothing.
    del sessions["shapes"]["SessionData"]
    write_models(tmp_path / "plain", {"svc": sessions})
    assert r.build(documents, "test", tmp_path / "plain", "botocore test")["operations"]["svc:Run"]["resources"] == []


def test_a_member_whose_shape_takes_an_alias_names_its_type_with_a_word_before_it():
    formats = {"key": "arn:${Partition}:svc:${Region}:${Account}:key/${KeyArn}"}
    keys = model({"ReEncrypt": {"IncomingKeyIdentifier": "KeyArnOrKeyAliasType",
                                "OutgoingKeyIdentifier": "KeyArnOrKeyAliasType"}})
    keys["shapes"]["KeyArnOrKeyAliasType"] = {
        "type": "string", "pattern": "arn:aws:svc:[a-z0-9-]+:[0-9]{12}:(key/[0-9a-zA-Z]{16,64}|alias/[a-zA-Z0-9/_-]+)$|^alias/[a-zA-Z0-9/_-]+"}
    assert r.alias_members({"svc": keys}, "ReEncrypt") == {"IncomingKeyIdentifier", "OutgoingKeyIdentifier"}
    keys["shapes"]["KeyArnOrKeyAliasType"]["pattern"] = "arn:aws:svc:[a-z0-9-]+:[0-9]{12}:key/[0-9a-zA-Z]{16,64}"
    assert r.alias_members({"svc": keys}, "ReEncrypt") == set()


def test_a_member_taking_an_arn_before_a_name_is_read_as_the_variable_of_that_types_arn():
    shapes = {"String": {"type": "string"},
              "BusNameOrArn": {"type": "string", "pattern": "(arn:aws[\\w-]*:svc:[a-z]+-[a-z]+-[\\w-]+:[0-9]{12}:bus\\/)?[/\\.\\-_A-Za-z0-9]+"},
              "In": {"type": "structure", "members": {"Name": {"shape": "String"}, "BusName": {"shape": "BusNameOrArn"}}}}
    models = {"svc": {"metadata": {"apiVersion": "2020-01-01", "protocol": "json"}, "operations": {"PutRule": {"input": {"shape": "In"}}}, "shapes": shapes}}
    assert r.name_or_arn_members(models, "PutRule") == {"BusName": "bus"}
    formats = {"bus": "arn:${Partition}:svc:${Region}:${Account}:bus/${BusName}",
               "rule": "arn:${Partition}:svc:${Region}:${Account}:rule/${BusName}/${RuleName}"}
    assert r.named_by("bus", formats) == "bus" and r.named_by("rule", formats) is None
    rules = [{"type": "rule", "fill": {"BusName": "BusName", "RuleName": "Name"}},
             {"type": "rule", "fill": {"RuleName": "Name"}, "when": {"BusName": ["default"]}},
             {"types": ["rule"], "arn": "RuleArn"}]
    assert r.with_arn_of(rules, formats, {"BusName": "bus"}) == [
        dict(rules[0], arnOf={"BusName": "bus"}), dict(rules[1], arnOf={"BusName": "bus"}), rules[2]]


def test_a_field_of_each_of_a_lists_structures_taking_an_arn_before_a_name_is_read_by_its_path():
    shapes = {"String": {"type": "string"},
              "BusNameOrArn": {"type": "string", "pattern": "(arn:aws[\\w-]*:svc:[a-z]+-[a-z]+-[\\w-]+:[0-9]{12}:bus\\/)?[\\.\\-_A-Za-z0-9]+"},
              "Entry": {"type": "structure", "members": {"Source": {"shape": "String"}, "BusName": {"shape": "BusNameOrArn"}}},
              "Entries": {"type": "list", "member": {"shape": "Entry"}},
              "Config": {"type": "structure", "members": {"BusName": {"shape": "BusNameOrArn"}}},
              "In": {"type": "structure", "members": {"Entries": {"shape": "Entries"}, "Config": {"shape": "Config"}}}}
    models = {"svc": {"metadata": {"apiVersion": "2020-01-01", "protocol": "json"}, "operations": {"PutEvents": {"input": {"shape": "In"}}}, "shapes": shapes}}
    # Only a list's structures give one value for each, so a lone structure's field is not read.
    assert r.name_or_arn_members(models, "PutEvents") == {"Entries[].BusName": "bus"}
    formats = {"bus": "arn:${Partition}:svc:${Region}:${Account}:bus/${BusName}"}
    buses = [{"type": "bus", "fill": {"BusName": "Entries[].BusName"}}]
    assert r.with_arn_of(buses, formats, r.name_or_arn_members(models, "PutEvents")) == [
        dict(buses[0], arnOf={"Entries[].BusName": "bus"})]


def without_apis(rows: list[dict]) -> list[dict]:
    """Rows as the readings give them, without the APIs every row of a built document names (`with_read_apis`)."""
    return [{key: value for key, value in row.items() if key != "apis"} for row in rows]


def entry_without_apis(entry: dict) -> dict:
    return {**entry, "resources": without_apis(entry["resources"])}


def with_apis_named(document: dict, api: str = "json/2020-01-01") -> dict:
    """A hand-built document, each row naming an API it is read for, as every row of the file does."""
    for entry in document["operations"].values():
        entry["resources"] = [dict(row, apis=[api]) if isinstance(row, dict) and "apis" not in row else row
                              for row in entry["resources"]]
    return document


def good_document() -> dict:
    return {"namespaces": {"svc": ["svc"]},
            "notCovered": {"later": "a later batch"},
            "otherNamespaces": ["other"], "arnFormats": {"svc": {"thing": FORMATS["thing"], "group": FORMATS["group"]}},
            "pathFormats": {},
            "policyActions": {"svc": {"A": ["thing"], "B": ["group"], "C": []}},
            "policyConditionKeys": {"svc": {"keys": ["svc:Mode"], "variable": [["svc:Tag/", ""]]}},
            "unqualified": {"svc": ["thing"]}, "mintedIds": {"svc": ["thing"]}, "mintedSuffixes": {},
            "forwardedActions": {},
            "operations": {
                "svc:A": {"action": "svc:A", "types": ["thing"],
                          "resources": [{"types": ["thing"], "arn": "ThingArn", "apis": ["json/2020-01-01"]}]},
                "svc:B": {"action": "svc:B", "types": ["group"],
                          "resources": [{"type": "group", "fill": {"GroupName": "Names[]"}, "apis": ["json/2020-01-01"]}]},
                "svc:C": {"action": "svc:C", "types": [], "resources": []}}}


GUIDE = {
    "action": {"sentence": "The API-managing Action expression has the format svc:{action}, where {action} is one of "
                           "the following actions: GET, POST, PUT, DELETE, PATCH, or *.",
               "actions": ["GET", "POST", "PUT", "DELETE", "PATCH", "*"]},
    "resource": {"sentence": "API Gateway resources have the following ARN format:",
                 "format": "arn:aws:svc:{region}::{resource-path-specifier}"},
    "tables": [
        {"heading": "REST API resources",
         "rows": [{"resource": "Stage", "arn": "arn:{partition}:svc:{region}::/restapis/{api-id}/stages/{stage-name}"},
                  {"resource": "Associations", "arn": "arn:{partition}:svc:{region}:{account-id}:/associations"}]},
        {"heading": "execute-api",
         "rows": [{"resource": "endpoint",
                   "arn": "arn:{partition}:execute-api:{region}:{account-id}:{api-id}/{stage}"}]}],
}
NO_ROUTE_ACTIONS = {"byMethod": {}, "byModel": {}}


def routed_model(routes: dict[str, tuple[str, str, dict[str, str]]]) -> dict:
    """A rest-json model: each operation its method, its path, and the member each label of its path carries."""
    shapes = {"String": {"type": "string"}}
    operations = {}
    for name, (method, uri, labels) in routes.items():
        shapes[name + "In"] = {"type": "structure", "members": {
            member: {"shape": "String", "location": "uri", "locationName": label} for label, member in labels.items()}}
        operations[name] = {"http": {"method": method, "requestUri": uri}, "input": {"shape": name + "In"}}
    return {"metadata": {"apiVersion": "2020-01-01", "protocol": "rest-json"}, "operations": operations, "shapes": shapes}


def test_a_route_authorized_by_its_method_names_the_reference_type_of_its_own_path():
    formats = {"Api": "arn:${Partition}:svc:${Region}::/apis/${ApiId}", "Apis": "arn:${Partition}:svc:${Region}::/apis"}
    models = {"svc": routed_model({"GetApi": ("GET", "/apis/{api_id}", {"api_id": "restApiId"})}),
              "svcv2": routed_model({"GetApi": ("GET", "/v2/apis/{apiId}", {"apiId": "ApiId"}),
                                   "CreateApi": ("POST", "/v2/apis", {})})}
    operations = {"svc:GetApi": {"action": "svc:GET", "types": ["Api"]},
                  "svc:CreateApi": {"action": "svc:CreateApi", "types": []}}
    # CreateApi is authorized as the method of its route, which the reference gives no single action.
    resources, needed = r.routed_resources("svc", operations, formats, GUIDE, models,
                                           {"byMethod": {"svc": {"CreateApi"}}, "byModel": {}})
    assert resources == {
        "svc:CreateApi": [{"type": "Apis", "fill": {}}],
        "svc:GetApi": [{"type": "Api", "fill": {"ApiId": "restApiId"}}, {"type": "Api", "fill": {"ApiId": "ApiId"}}],
    }
    assert needed == {}


def test_a_path_the_reference_does_not_give_takes_the_guides_row_and_else_the_guides_format():
    models = {"svc": routed_model({
        "GetStage": ("GET", "/restapis/{restapi_id}/stages/{stage_name}",
                     {"restapi_id": "restApiId", "stage_name": "stageName"}),
        "GetAssociations": ("GET", "/associations", {}),
        "GetSdkType": ("GET", "/sdktypes/{sdktype_id}", {"sdktype_id": "id"})})}
    operations = {f"svc:{name}": {"action": "svc:GET", "types": []}
                  for name in ("GetStage", "GetAssociations", "GetSdkType")}
    resources, needed = r.routed_resources("svc", operations, {}, GUIDE, models, NO_ROUTE_ACTIONS)
    assert resources == {
        "svc:GetAssociations": [{"type": "Associations (REST API resources)", "fill": {}}],
        "svc:GetSdkType": [{"type": "/sdktypes/{sdktype_id} (resource-path-specifier)", "fill": {"SdktypeId": "id"}}],
        "svc:GetStage": [{"type": "Stage (REST API resources)",
                          "fill": {"ApiId": "restApiId", "StageName": "stageName"}}],
    }
    # The guide's row keeps the account it gives; its ARN format gives none.
    assert needed == {
        "/sdktypes/{sdktype_id} (resource-path-specifier)": "arn:${Partition}:svc:${Region}::/sdktypes/${SdktypeId}",
        "Associations (REST API resources)": "arn:${Partition}:svc:${Region}:${Account}:/associations",
        "Stage (REST API resources)": "arn:${Partition}:svc:${Region}::/restapis/${ApiId}/stages/${StageName}",
    }


def test_a_route_whose_label_holds_an_arn_or_checked_as_a_named_action_is_left_to_the_rules():
    models = {"svc": routed_model({
        "DeleteAssociation": ("DELETE", "/associations/{association_arn}", {"association_arn": "associationArn"}),
        "DeletePortal": ("DELETE", "/portals/{portal_id}", {"portal_id": "PortalId"})})}
    operations = {"svc:DeleteAssociation": {"action": "svc:DELETE", "types": []},
                  "svc:DeletePortal": {"action": "svc:DeletePortal", "types": []}}
    assert r.routed_resources("svc", operations, {}, GUIDE, models, NO_ROUTE_ACTIONS) == ({}, {})


def test_published_paths_leaving_out_different_leading_segments_of_one_clients_routes_are_refused():
    formats = {"Apis": "arn:${Partition}:svc:${Region}::/apis", "Things": "arn:${Partition}:svc:${Region}::/things"}
    models = {"svcv2": routed_model({"GetApis": ("GET", "/v2/apis", {}), "GetThings": ("GET", "/v3/things", {})})}
    operations = {f"svc:{name}": {"action": "svc:GET", "types": []} for name in ("GetApis", "GetThings")}
    with pytest.raises(ValueError, match="different leading segments"):
        r.routed_resources("svc", operations, formats, GUIDE, models, NO_ROUTE_ACTIONS)


def test_route_types_are_read_only_for_a_namespace_with_a_path_source_and_never_named_as_a_reference_type(monkeypatch):
    document = good_document()
    document["pathFormats"] = {
        "svc": {"/sdktypes (resource-path-specifier)": "arn:${Partition}:svc:${Region}::/sdktypes"}}
    assert any("pathFormats" in problem for problem in r.validate(document))
    monkeypatch.setattr(r, "PATH_SOURCES", {"svc": Path("svc.json")})
    assert r.validate(with_apis_named(document)) == []
    document["pathFormats"] = {"svc": {"thing": "arn:${Partition}:svc:${Region}::/things"}}
    assert any("pathFormats" in problem for problem in r.validate(document))


def test_a_well_formed_document_validates():
    assert r.validate(good_document()) == []
    document = good_document()
    document["operations"]["svc:B"]["resources"][0]["when"] = {"Type": ["application", None]}
    document["operations"]["svc:B"]["resources"][0]["account"] = "registryId"
    document["operations"]["svc:B"]["resources"][0]["unless"] = {"Bus": ["default"]}
    document["operations"]["svc:B"]["resources"][0]["arnOf"] = {"Bus": "thing"}
    assert r.validate(with_apis_named(document)) == []
    assert r.validate(with_a_create()) == []
    # A found type's fill names it from members it is found by, where its service finds none.
    document = good_document()
    document["operations"]["svc:B"]["resources"][0].update(fill={"GroupName": "Namespace"},
                                                           find=["Namespace", "Name"])
    assert r.validate(with_apis_named(document)) == []
    # A field of each of a list's structures fills a variable, read as given, or as an ARN.
    document = good_document()
    document["operations"]["svc:B"]["resources"][0].update(
        fill={"GroupName": "Groups[].Name"}, arnOf={"Groups[].Name": "thing"})
    assert r.validate(with_apis_named(document)) == []
    # A field of a structure fills a variable, read as one value, and a variable no member fills may be fixed.
    document = good_document()
    document["operations"]["svc:B"]["resources"][0].update(
        fill={"GroupName": "Group.Name"}, fixed={"GroupId": "g-1"}, made=True)
    document["operations"]["svc:A"]["resources"][0]["made"] = True
    assert r.validate(with_apis_named(document)) == []
    # A type whose ARN is all an id its service mints, found by the members naming it, or each value of one list.
    document = good_document()
    document["operations"]["svc:B"]["resources"][0].update(fill={}, find=["Namespace", "Id"])
    assert r.validate(with_apis_named(document)) == []
    document["operations"]["svc:B"]["resources"][0].update(find=["Ids[]"])
    assert r.validate(with_apis_named(document)) == []
    # A member filling the one variable of another type's format names that type's default when left out.
    document = good_document()
    document["arnFormats"]["svc"]["service"] = "arn:${Partition}:svc:${Region}:${Account}:service/${ThingName}/${Name}"
    document["operations"]["svc:A"]["types"] = ["service"]
    document["operations"]["svc:A"]["resources"] = [{"type": "service", "fill": {"ThingName": "thing", "Name": "Names[]"},
                                                     "defaults": {"thing": "thing"}}]
    assert r.validate(with_apis_named(document)) == []
    # A resource named through a member naming another of its service's own, which it runs on, or through each
    # value of a list's field when another member is absent.
    document = good_document()
    document["operations"]["svc:A"]["resources"] = [{"types": ["thing"], "through": "SessionId"},
                                                    {"types": ["thing"], "through": "Parts[].PartId",
                                                     "when": {"ThingName": [None]}}]
    assert r.validate(with_apis_named(document)) == []


def with_a_create() -> dict:
    document = good_document()
    document["arnFormats"]["svc"]["part"] = "arn:${Partition}:svc:${Region}:${Account}:part/${ThingName}/${PartId}"
    document["operations"]["svc:A"]["creates"] = [{"type": "part", "parent": "thing", "arn": "ThingArn"}]
    return document


@pytest.mark.parametrize("change, problem", [
    (lambda d: d["operations"]["svc:A"]["resources"][0].update(types=["pool"]), "not resource types"),
    (lambda d: d["operations"]["svc:A"]["resources"][0].update(arn="a..d"), "no member"),
    (lambda d: d["operations"]["svc:A"]["resources"][0].update(arn="a[][]"), "no member"),
    (lambda d: d["operations"]["svc:A"]["resources"].__setitem__(0, {"types": ["thing"], "through": "Ids[][]"}),
     "no member"),
    (lambda d: d["operations"]["svc:A"]["resources"].__setitem__(0, {"types": ["thing"], "through": "a..d"}),
     "no member"),
    (lambda d: d["operations"]["svc:A"]["resources"].__setitem__(0, {"types": ["thing"], "through": "SessionId",
                                                                     "when": {"Ids[]": ["a"]}}), "no member's values"),
    (lambda d: d["operations"]["svc:A"]["resources"].__setitem__(0, {"types": ["thing"], "through": "SessionId",
                                                                     "unless": {"Id": ["a"]}}), "neither an ARN member"),
    (lambda d: d["operations"]["svc:A"]["resources"].__setitem__(0, {"types": ["pool"], "through": "SessionId"}),
     "not resource types"),
    (lambda d: d["operations"]["svc:A"]["resources"].__setitem__(0, {"types": ["thing"], "through": "SessionId",
                                                                     "before": "#"}), "neither an ARN member"),
    (lambda d: d["operations"]["svc:B"]["resources"][0]["fill"].update(GroupName="A..Names[]"), "no variables"),
    (lambda d: d["operations"]["svc:B"]["resources"][0]["fill"].update(GroupName="A..Name"), "no variables"),
    (lambda d: d["operations"]["svc:B"]["resources"][0].update(fixed={"Other": "x"}), "fixes"),
    (lambda d: d["operations"]["svc:B"]["resources"][0].update(fixed={"GroupName": "x"}), "fixes"),
    (lambda d: d["operations"]["svc:B"]["resources"][0].update(fixed={"GroupId": 1}), "fixes"),
    (lambda d: d["operations"]["svc:B"]["resources"][0].update(fixed=["GroupId"]), "fixes"),
    (lambda d: d["operations"]["svc:A"]["resources"][0].update(fixed={"GroupId": "x"}), "neither an ARN member"),
    (lambda d: d["operations"]["svc:B"]["resources"][0].update(made=False), "not true"),
    (lambda d: d["operations"]["svc:A"]["resources"][0].update(made="true"), "not true"),
    (lambda d: d["operations"]["svc:B"]["resources"][0]["fill"].update(GroupName="Groups[].Names[][]"),
     "no variables"),
    (lambda d: d["operations"]["svc:B"]["resources"][0]["fill"].update(GroupName="Groups[].Names[]..Name"),
     "no variables"),
    (lambda d: d["operations"]["svc:B"]["resources"][0]["fill"].update(GroupId="Groups[].Id"), "more than one list"),
    (lambda d: d["operations"]["svc:B"]["resources"][0].update(arnOf={"Groups[].Name": "thing"}), "types of one variable"),
    (lambda d: d["operations"]["svc:B"]["resources"][0]["fill"].update(Other="Name"), "no variables"),
    (lambda d: d["operations"]["svc:B"]["resources"][0]["fill"].update(GroupId="Ids[]"), "more than one list"),
    (lambda d: d["operations"]["svc:A"].update(action="other:A"), "no action of its namespace"),
    (lambda d: d["operations"]["svc:A"].pop("types"), "an action, its types"),
    (lambda d: d["arnFormats"]["svc"].update(thing="*"), "arnFormats"),
    (lambda d: d["operations"].update({"other:X": {"action": "other:X", "types": [], "resources": []}}),
     "namespace the file reads"),
    (lambda d: d["notCovered"].update(later=""), "reason"),
    (lambda d: d["operations"]["svc:B"]["resources"][0].update(when={"Type": []}), "no member's values"),
    (lambda d: d["operations"]["svc:B"]["resources"][0].update(when={"Types[]": ["a"]}), "no member's values"),
    (lambda d: d["operations"]["svc:B"]["resources"][0].update(when={"Type": [1]}), "no member's values"),
    # A value read as given for a member left out, or up to a character, is no key of a resource any more.
    (lambda d: d["operations"]["svc:A"]["resources"][0].update(before="#"), "neither an ARN member"),
    (lambda d: d["operations"]["svc:B"]["resources"][0].update(before=":"), "neither an ARN member"),
    (lambda d: d["operations"]["svc:B"]["resources"][0].update(absent={"Bus": "default"}), "neither an ARN member"),
    (lambda d: d["operations"]["svc:B"]["resources"][0].update(account="Ids[]"), "no account of its ARN"),
    (lambda d: d["operations"]["svc:B"]["resources"][0].update(account="a.b"), "no account of its ARN"),
    (lambda d: d["arnFormats"]["svc"].update(group="arn:${Partition}:svc:::group/${GroupName}")
     or d["operations"]["svc:B"]["resources"][0].update(account="registryId"), "no account of its ARN"),
    (lambda d: d["operations"]["svc:B"]["resources"][0].update(unless={"Type": []}), "no member's values"),
    (lambda d: d["operations"]["svc:B"]["resources"][0].update(arnOf={"Bus": "pool"}), "types of one variable"),
    (lambda d: d["arnFormats"]["svc"].update(group="arn:${Partition}:svc:${Region}:${Account}:group/${GroupName}/${Id}")
     or d["operations"]["svc:B"]["resources"][0].update(arnOf={"Bus": "group"}), "types of one variable"),
    (lambda d: d["operations"]["svc:A"]["resources"][0].update(unless={"Type": ["a"]}), "neither an ARN member"),
    (lambda d: d.update(unqualified={"svc": ["pool"]}), "unqualified"),
    (lambda d: d.update(unqualified={"other": ["thing"]}), "unqualified"),
    (lambda d: d.update(unqualified={"svc": []}), "unqualified"),
    (lambda d: d.pop("unqualified"), "unqualified"),
    (lambda d: d.update(mintedIds={"svc": ["group"]}), "mintedIds"),
    (lambda d: d.update(mintedIds={"other": ["thing"]}), "mintedIds"),
    (lambda d: d.update(mintedIds={"svc": []}), "mintedIds"),
    (lambda d: d.pop("mintedIds"), "mintedIds"),
    (lambda d: d["operations"]["svc:B"]["resources"][0].update(find=["Namespace"]), "beside a fill of other members"),
    (lambda d: d["operations"]["svc:B"]["resources"][0].update(fill={}, find=[]), "beside a fill of other members"),
    (lambda d: d["operations"]["svc:B"]["resources"][0].update(fill={}, find=["Ids[]", "Namespace"]), "beside a fill of other members"),
    (lambda d: d["operations"]["svc:B"]["resources"][0].update(defaults={"Names[]": "thing"}), "defaults of types"),
    (lambda d: d["operations"]["svc:B"]["resources"][0].update(defaults={"Other": "thing"}), "defaults of types"),
    (lambda d: d["operations"]["svc:B"]["resources"][0].update(defaults={}), "defaults of types"),
    (lambda d: d["operations"]["svc:B"]["resources"][0].update(defaults=["thing"]), "defaults of types"),
    (lambda d: d["operations"]["svc:B"]["resources"][0].update(fill={}, find="Namespace"), "beside a fill of other members"),
    (lambda d: d["operations"]["svc:B"]["resources"][0].update(fill={}, find=["Namespace"], fixed={"GroupId": "g"}),
     "beside a fill of other members"),
    (lambda d: d["operations"]["svc:A"]["resources"][0].update(find=["Namespace"]), "neither an ARN member"),
])
def test_a_malformed_document_is_rejected(change, problem):
    document = good_document()
    change(document)
    assert any(problem in p for p in r.validate(document)), r.validate(document)


@pytest.mark.parametrize("change, problem", [
    (lambda d: d["operations"]["svc:A"]["creates"][0].update(parent="group"), "no parent of it"),
    (lambda d: d["operations"]["svc:A"]["creates"][0].update(type="group"), "no parent of it"),
    (lambda d: d["operations"]["svc:A"]["creates"][0].update(arn="a.b"), "no type made under"),
    (lambda d: d["operations"]["svc:A"]["creates"][0].pop("parent"), "no type made under"),
    (lambda d: d["arnFormats"]["svc"].update(part="arn:${Partition}:svc:${Region}:${Account}:part/${PartId}"),
     "no parent of it"),
])
def test_a_malformed_create_is_rejected(change, problem):
    document = with_a_create()
    change(document)
    assert any(problem in p for p in r.validate(document)), r.validate(document)


def test_verify_fails_on_an_action_type_or_format_aws_does_not_give_and_reports_an_added_operation():
    document = good_document()
    upstream = {"svc:A": {"action": "svc:A", "types": ["thing"], "clients": ["svc"]},
                "svc:B": {"action": "svc:Other", "types": ["group"], "clients": ["svc"]},
                "svc:C": {"action": "svc:C", "types": ["thing"], "clients": ["svc"]},
                "svc:D": {"action": "svc:D", "types": [], "clients": ["svc"]}}
    untrue, added = r.verify_against(document, upstream, {"svc": {"thing": FORMATS["thing"], "group": "arn:${Partition}:svc:::g"}})
    assert any("svc:B" in u for u in untrue) and any("svc:C" in u for u in untrue)
    assert any("group" in u and "ARN format" in u for u in untrue)
    assert added == ["svc:D"]


def test_the_vendored_file_is_well_formed():
    document = json.loads(r.OUTPUT.read_text(encoding="utf-8"))
    assert r.validate(document) == []
    assert r.stale_namespaces(document) == []
    # Every row names the APIs it is read for; SES v1's and v2's SendEmail share the entry, each member its own API's.
    send = {row.get("arn"): row["apis"] for row in document["operations"]["ses:SendEmail"]["resources"] if "arn" in row}
    assert send["SourceArn"] == ["query/2010-12-01"]
    assert send["FromEmailAddressIdentityArn"] == ["rest-json/2019-09-27"]
    operations = {operation: entry_without_apis(entry) for operation, entry in document["operations"].items()}
    assert without_apis(operations["elasticloadbalancing:CreateTargetGroup"]["resources"]) == [
        {"type": "targetgroup", "fill": {"TargetGroupName": "Name"}}]
    assert without_apis(operations["states:DescribeStateMachine"]["resources"]) == [{"types": ["statemachine"], "arn": "stateMachineArn"}]
    assert without_apis(operations["ecr:DescribeRepositories"]["resources"]) == [
        {"type": "repository", "fill": {"RepositoryName": "repositoryNames[]"}, "account": "registryId"}]
    # Its request has no registryId, so the repositories are the caller's.
    assert without_apis(operations["ecr:BatchGetRepositoryScanningConfiguration"]["resources"]) == [
        {"type": "repository", "fill": {"RepositoryName": "repositoryNames[]"}}]
    assert without_apis(operations["cognito-idp:DescribeUserPool"]["resources"]) == [{"type": "userpool", "fill": {"UserPoolId": "UserPoolId"}}]
    # StartExecution's name is the execution's, so only its state machine ARN is read; Step Functions drops a test
    # case's `#` from it at runtime (StoredResourceArns.canonical).
    assert without_apis(operations["states:StartExecution"]["resources"]) == [{"types": ["statemachine"], "arn": "stateMachineArn"}]
    # An ARN inside a structure or each of a list's structures.
    assert without_apis(operations["elasticloadbalancing:SetRulePriorities"]["resources"]) == [
        {"types": ["listener-rule/app", "listener-rule/net"], "arn": "RulePriorities[].RuleArn"}]
    assert without_apis(operations["states:CreateStateMachineAlias"]["resources"]) == [
        {"types": ["statemachine"], "arn": "routingConfiguration[].stateMachineVersionArn"}]
    # An EventBridge rule is on the bus EventBusName names, by name or ARN; a rule on the default bus, the one a
    # request naming none acts on, which EventBridge gives at runtime, has no bus in its ARN, and a default bus's ARN
    # puts it in that ARN's account.
    assert without_apis(operations["events:DescribeRule"]["resources"]) == [
        {"type": "rule-on-custom-event-bus", "fill": {"EventBusName": "EventBusName", "RuleName": "Name"},
         "arnOf": {"EventBusName": "event-bus"}, "unlessDefault": {"EventBusName": "event-bus"}},
        {"type": "rule-on-default-event-bus", "fill": {"RuleName": "Name"}, "whenDefault": {"EventBusName": "event-bus"},
         "arnOf": {"EventBusName": "event-bus"}}]
    # A DescribeEventBus naming no bus is checked on the default one, as botocore documents ("If you omit this, the
    # default event bus is displayed").
    assert without_apis(operations["events:DescribeEventBus"]["resources"]) == [
        {"types": ["event-busv2"], "arn": "EventBusArn", "endpoint": "eventsv2"},
        {"type": "event-bus", "fill": {"EventBusName": "Name"}, "arnOf": {"Name": "event-bus"},
         "defaults": {"Name": "event-bus"}, "endpoint": "events"}]
    # Each PutEvents entry is on the bus it names, by name or ARN, and the default one when it names none, as botocore
    # documents an entry's ("If you omit this, the default event bus is used"); an EventBridge V2 request is on the
    # one bus its EventBusArn names.
    assert without_apis(operations["events:PutEvents"]["resources"]) == [
        {"types": ["event-busv2"], "arn": "EventBusArn", "endpoint": "eventsv2"},
        {"type": "event-bus", "fill": {"EventBusName": "Entries[].EventBusName"},
         "arnOf": {"Entries[].EventBusName": "event-bus"}, "defaults": {"Entries[].EventBusName": "event-bus"},
         "endpoint": "events"}]
    # EventBridge V2 is read beside EventBridge, and where both name an operation's resources, which one applies is
    # the endpoint serving the request, never a member a caller could add.
    assert document["namespaces"]["events"] == ["eventbridgev2", "events"]
    assert without_apis(operations["events:DeleteSubscriber"]["resources"]) == [{"types": ["subscriber"], "arn": "SubscriberArn"}]
    assert without_apis(operations["events:DeleteEventBus"]["resources"]) == [
        {"types": ["event-busv2"], "arn": "EventBusArn", "endpoint": "eventsv2"},
        {"type": "event-bus", "fill": {"EventBusName": "Name"}, "endpoint": "events"}]
    created = without_apis(operations["events:CreateEventBus"]["resources"])
    assert {"type": "event-bus", "fill": {"EventBusName": "Name"}, "endpoint": "events", "made": True} in created
    assert {"type": "event-busv2", "fill": {"EventBusName": "Name"}, "endpoint": "eventsv2"} in created
    # A create's tags are checked on what it makes: not a dead-letter target or the bus a subscriber is made on.
    assert [resource for resource in created if "arn" in resource and resource.get("made")] == []
    assert [resource for resource in without_apis(operations["events:CreateSubscriber"]["resources"]) if resource.get("made")] == [
        {"type": "subscriber", "fill": {"SubscriberName": "Name"}, "made": True}]
    assert not any("when" in resource or "unless" in resource
                   for operation, entry in operations.items() if operation.startswith("events:")
                   and "endpoint" in json.dumps(entry) for resource in entry["resources"])
    # A state machine's version or alias is checked on the state machine; a Lambda function's on itself, without a
    # Qualifier past one the name gives.
    assert document["unqualified"] == {"lambda": ["function alias", "function version"], "ssm": ["parameter"],
                                       "states": ["statemachine"]}
    assert document["integerVariables"] == {"appconfig": {"deployment": ["DeploymentNumber"],
                                                           "experimentrun": ["ExperimentRunNumber"]},
                                             "connect": {"customer-managed-view-version": ["ViewVersion"]},
                                             "lambda": {"layerVersion": ["LayerVersion"]}}
    # Lambda is read whole: a partial ARN names a function, a provisioned concurrency config acts on the version or
    # alias its Qualifier names, the action the reference gives it, and AddPermission's SourceAccount is its source's.
    # An invoke acts on the version or alias its Qualifier names, which the guide's page on policies says, and on the
    # function when it gives none, each in the account its ARN names, as the guide lists what other accounts are granted.
    assert "lambda" in document["namespaces"]
    assert without_apis(operations["lambda:Invoke"]["resources"]) == [
        {"type": "function", "fill": {"FunctionName": "FunctionName"}, "partialArn": True,
         "when": {"Qualifier": [None]}, "inItsAccount": True},
        *({"type": kind, "fill": {"FunctionName": "FunctionName", variable: "Qualifier"},
           "arnOf": {"FunctionName": "function"}, "partialArn": True, "unless": {"Qualifier": [None]},
           "inItsAccount": True}
          for kind, variable in (("function alias", "Alias"), ("function version", "Version")))]
    assert without_apis(operations["lambda:PublishVersion"]["resources"]) == [
        {"type": "function", "fill": {"FunctionName": "FunctionName"}, "partialArn": True, "inItsAccount": True}]
    assert without_apis(operations["lambda:GetProvisionedConcurrencyConfig"]["resources"]) == [
        {"type": kind, "fill": {"FunctionName": "FunctionName", variable: "Qualifier"},
         "arnOf": {"FunctionName": "function"}, "partialArn": True, "inItsAccount": True}
        for kind, variable in (("function alias", "Alias"), ("function version", "Version"))]
    assert not any("account" in resource for resource in operations["lambda:AddPermission"]["resources"])
    # Every operation of the guide's list is read in the account the ARN names alone; the others are not.
    for operation in ("lambda:GetFunction", "lambda:ListAliases"):
        assert without_apis(operations[operation]["resources"]) == [
            {"type": "function", "fill": {"FunctionName": "FunctionName"}, "partialArn": True,
             "inItsAccount": True}], operation
    assert not any("inItsAccount" in resource for resource in operations["lambda:AddPermission"]["resources"])
    assert without_apis(operations["lambda:InvokeWithResponseStream"]["resources"]) == without_apis(
        operations["lambda:Invoke"]["resources"])
    assert without_apis(operations["lambda:GetMicrovm"]["resources"]) == [{"types": ["microvmImage"], "through": "microvmIdentifier"}]
    assert without_apis(operations["lambda:SendDurableExecutionCallbackSuccess"]["resources"]) == [
        {"types": ["durable execution"], "through": "CallbackId"}]
    assert operations["lambda:GetWebFunctionEndpoint"]["resources"][0]["arnOf"] == {"functionName": "webFunction"}
    # A listener is made under a load balancer, and a rule under a listener.
    assert operations["elasticloadbalancing:CreateListener"]["creates"] == [
        {"type": f"listener/{kind}", "parent": f"loadbalancer/{kind}/", "arn": "LoadBalancerArn"}
        for kind in ("app", "gwy", "net")]
    assert operations["elasticloadbalancing:CreateRule"]["creates"] == [
        {"type": f"listener-rule/{kind}", "parent": f"listener/{kind}", "arn": "ListenerArn"} for kind in ("app", "net")]
    # S3 is read from the table: an object by its bucket and key, a bucket per client, and DeleteObjects, whose keys
    # its XML body names, left to S3.
    assert "s3" in document["namespaces"]
    assert without_apis(operations["s3:PutObject"]["resources"]) == [
        {"type": "object", "fill": {"BucketName": "Bucket", "ObjectName": "Key"}}]
    assert operations["s3:CreateBucket"]["locatedApart"] == {"s3": {"Bucket": "{Bucket}"}, "s3control": {"Bucket": "{name}"}}
    assert operations["s3:DeleteObjects"]["unread"] == ["Delete.Objects[].Key"]
    # An SQS request names its queue by URL, which SQS finds as its handlers do; a create names it by name.
    assert without_apis(operations["sqs:SendMessage"]["resources"]) == [{"type": "queue", "fill": {}, "find": ["QueueUrl"]}]
    assert without_apis(operations["sqs:CreateQueue"]["resources"]) == [{"type": "queue", "fill": {"QueueName": "QueueName"}}]
    # Transfer Family is read whole: a server by its id, a user by its server and name.
    assert "transfer" in document["namespaces"] and "transfer" not in document["notCovered"]
    assert without_apis(operations["transfer:DescribeUser"]["resources"]) == [
        {"type": "user", "fill": {"ServerId": "ServerId", "UserName": "UserName"}}]
    # An import makes a resource whose id Transfer Family mints, open, not filled from the body it imports.
    assert operations["transfer:ImportCertificate"]["makes"] == [{"type": "certificate", "fill": {}}]
    assert operations["transfer:ImportHostKey"]["makes"] == [{"type": "host-key", "fill": {"ServerId": "ServerId"}}]
    # CloudWatch is read whole: each alarm a list names, and a dashboard by its name, its ARN with no Region.
    assert "cloudwatch" in document["namespaces"] and "cloudwatch" not in document["notCovered"]
    assert without_apis(operations["cloudwatch:DeleteAlarms"]["resources"]) == [
        {"type": "alarm", "fill": {"AlarmName": "AlarmNames[]"}}]
    assert without_apis(operations["cloudwatch:DeleteDashboards"]["resources"]) == [
        {"type": "dashboard", "fill": {"DashboardName": "DashboardNames[]"}}]
    assert document["arnFormats"]["cloudwatch"]["dashboard"] == (
        "arn:${Partition}:cloudwatch::${Account}:dashboard/${DashboardName}")
    # Comprehend is read whole; its detection actions act on no resource type, and a classifier's are read by ARN.
    assert "comprehend" in document["namespaces"] and "comprehend" not in document["notCovered"]
    assert operations["comprehend:DetectSentiment"] == {
        "action": "comprehend:DetectSentiment", "types": [], "resources": []}
    assert without_apis(operations["comprehend:DescribeDocumentClassifier"]["resources"]) == [
        {"types": ["document-classifier"], "arn": "DocumentClassifierArn"}]
    # Config is read whole: a rule is found by its name, its ARN ending in the id Config mints; a conformance pack is
    # its name, the id it mints after it found the same way when Config holds the pack.
    assert "config" in document["namespaces"] and "config" not in document["notCovered"]
    assert without_apis(operations["config:DeleteConfigRule"]["resources"]) == [
        {"type": "ConfigRule", "fill": {}, "find": ["ConfigRuleName"]}]
    assert without_apis(operations["config:DeleteConformancePack"]["resources"]) == [
        {"type": "ConformancePack", "fill": {"ConformancePackName": "ConformancePackName"}}]
    # An aggregation authorization is the caller's, its path the account and Region it authorizes; a recorder put
    # names its recorder in the ConfigurationRecorder structure, the one it makes, not one an ARN there names.
    assert without_apis(operations["config:PutAggregationAuthorization"]["resources"]) == [
        {"type": "AggregationAuthorization",
         "fill": {"AggregatorAccount": "AuthorizedAccountId", "AggregatorRegion": "AuthorizedAwsRegion"}}]
    assert {"type": "ConfigurationRecorder", "fill": {"RecorderName": "ConfigurationRecorder.name"},
            "made": True} in operations[
        "config:PutConfigurationRecorder"]["resources"]
    # DMS is read whole: an existing resource by the ARN its request names it by, each format the DMS User Guide's
    # syntax gives where the Service Reference ends it in a wildcard (`ARN_FORMAT_SOURCES`), and a subnet group by its
    # identifier, which the reader finds as DMS stores it.
    assert document["arnFormats"]["dms"]["Endpoint"] == \
        "arn:${Partition}:dms:${Region}:${Account}:endpoint:${resourcename}"
    assert "dms" in document["namespaces"] and "dms" not in document["notCovered"]
    assert without_apis(operations["dms:DeleteEndpoint"]["resources"]) == [{"types": ["Endpoint"], "arn": "EndpointArn"}]
    assert without_apis(operations["dms:DeleteReplicationSubnetGroup"]["resources"]) == [
        {"type": "ReplicationSubnetGroup", "fill": {"resourcename": "ReplicationSubnetGroupIdentifier"}}]
    # AWS answers a create with an ARN ending in an id DMS mints (the source's recorded `creates`), so the instance a
    # create makes is left open, though its request names it; a subnet group's ARN ends in the identifier it is given.
    assert {"type": "ReplicationInstance", "fill": {}, "made": True} in without_apis(
        operations["dms:CreateReplicationInstance"]["resources"])
    assert {"type": "ReplicationSubnetGroup", "fill": {"resourcename": "ReplicationSubnetGroupIdentifier"},
            "made": True} in without_apis(operations["dms:CreateReplicationSubnetGroup"]["resources"])
    # So is the task whose tags a CreateReplicationTask checks, which its action does not act on.
    assert without_apis(operations["dms:CreateReplicationTask"]["makes"]) == [{"type": "ReplicationTask", "fill": {}}]
    # An endpoint written with no CertificateArn names the certificate DMS uses for one naming none, which the reader
    # asks DMS for, and DMS has none.
    assert [resource for resource in without_apis(operations["dms:CreateEndpoint"]["resources"])
            if resource.get("type") == "Certificate"] == [
        {"type": "Certificate", "fill": {}, "when": {"CertificateArn": [None]}, "default": True}]
    # ElastiCache is read whole: a cluster, group or user by the identifier its request names.
    assert "elasticache" in document["namespaces"] and "elasticache" not in document["notCovered"]
    assert operations["elasticache:DeleteCacheCluster"]["resources"][0] == {
        "type": "cluster", "fill": {"CacheClusterId": "CacheClusterId"}}
    # MemoryDB's DeleteCluster is checked on the cluster its ClusterName names, CreateCluster on the multi-Region
    # cluster its MultiRegionClusterName names.
    assert {"type": "cluster", "fill": {"ClusterName": "ClusterName"}} in \
        operations["memorydb:DeleteCluster"]["resources"]
    assert {"type": "multiregioncluster", "fill": {"ClusterName": "MultiRegionClusterName"}} in \
        operations["memorydb:CreateCluster"]["resources"]
    # CreateCluster makes a cluster, whose tags are checked on it, not on the multi-Region cluster it may join.
    assert operations["memorydb:CreateCluster"]["makes"] == [
        {"type": "cluster", "fill": {"ClusterName": "ClusterName"}}]
    assert without_apis(operations["elasticache:ModifyUserGroup"]["resources"]) == [
        {"type": "usergroup", "fill": {"UserGroupId": "UserGroupId"}},
        {"type": "user", "fill": {"UserId": "UserIdsToAdd[]"}}, {"type": "user", "fill": {"UserId": "UserIdsToRemove[]"}}]
    # Identity Store is read whole: the identity store and the user or group a request names by id.
    assert "identitystore" in document["namespaces"] and "identitystore" not in document["notCovered"]
    assert {"type": "User", "fill": {"UserId": "UserId"}} in operations["identitystore:DescribeUser"]["resources"]
    # A membership's group and user are read through its id, and a lookup's group, user or membership found by what
    # its request names, as the vendored reference requires those types.
    assert {"types": ["Group", "User"], "through": "MembershipId"} in operations[
        "identitystore:DeleteGroupMembership"]["resources"]
    assert {"type": "GroupMembership", "fill": {}, "find": ["IdentityStoreId", "GroupId", "MemberId.UserId"]} in \
        operations["identitystore:GetGroupMembershipId"]["resources"]
    assert {"type": "User", "fill": {}, "find": ["IdentityStoreId", "AlternateIdentifier.ExternalId.Issuer",
                                                 "AlternateIdentifier.ExternalId.Id"]} in \
        operations["identitystore:GetUserId"]["resources"]
    # MemoryDB is read whole: a cluster, ACL or user by its name.
    assert "memorydb" in document["namespaces"] and "memorydb" not in document["notCovered"]
    assert without_apis(operations["memorydb:DeleteACL"]["resources"]) == [{"type": "acl", "fill": {"AclName": "ACLName"}}]
    # Route 53 Resolver is read whole: a rule, an endpoint or a domain list by the id its request names.
    assert "route53resolver" in document["namespaces"] and "route53resolver" not in document["notCovered"]
    assert {"type": "inference-recommendations-job", "fill": {"InferenceRecommendationsJobName": "JobName"}} in \
        operations["sagemaker:DescribeInferenceRecommendationsJob"]["resources"]
    assert without_apis(operations["route53resolver:GetResolverRule"]["resources"]) == [
        {"type": "resolver-rule", "fill": {"ResourceId": "ResolverRuleId"}}]
    # CreateOutpostResolver's OutpostArn is an Outpost's ARN, so it holds no resolver: it makes its own, id open.
    assert without_apis(operations["route53resolver:CreateOutpostResolver"]["resources"]) == [
        {"type": "outpost-resolver", "fill": {}}]
    # SageMaker is read whole: a model, an endpoint or a training job by its name.
    assert "sagemaker" in document["namespaces"] and "sagemaker" not in document["notCovered"]
    assert without_apis(operations["sagemaker:DescribeModel"]["resources"]) == [{"type": "model", "fill": {"ModelName": "ModelName"}}]
    # Transcribe is read whole: a transcription job or a vocabulary by its name.
    assert "transcribe" in document["namespaces"] and "transcribe" not in document["notCovered"]
    assert without_apis(operations["transcribe:GetTranscriptionJob"]["resources"]) == [
        {"type": "transcriptionjob", "fill": {"JobName": "TranscriptionJobName"}}]
    # A scalable target is found by the three members naming it, its ARN ending in the id the service mints.
    assert without_apis(operations["application-autoscaling:DeregisterScalableTarget"]["resources"]) == [
        {"type": "ScalableTarget", "fill": {}, "find": ["ServiceNamespace", "ResourceId", "ScalableDimension"]}]
    assert without_apis(operations["application-autoscaling:TagResource"]["resources"]) == [
        {"types": ["ScalableTarget"], "arn": "ResourceARN"}]
    # A Data API request runs on the cluster it names, or on the serverless workgroup its name or ARN finds.
    assert operations["redshift-data:ExecuteStatement"]["resources"][1:] == [
        {"type": "cluster", "fill": {"ClusterName": "ClusterIdentifier"}},
        {"type": "workgroup", "fill": {}, "find": ["WorkgroupName"]},
        {"types": ["cluster", "workgroup"], "through": "SessionId"}]
    # A request naming its session alone runs on the cluster or workgroup the session was opened on.
    assert operations["redshift-data:BatchExecuteStatement"]["resources"][-1] == {
        "types": ["cluster", "workgroup"], "through": "SessionId"}
    assert without_apis(operations["redshift-data:ListStatements"]["resources"]) == []
    assert without_apis(operations["redshift-data:ListSessions"]["resources"]) == []
    # The v2 API's Type picks the load balancer it creates, application when it gives none.
    assert operations["elasticloadbalancing:CreateLoadBalancer"]["resources"][1] == {
        "type": "loadbalancer/app/", "fill": {"LoadBalancerName": "Name"}, "when": {"Type": ["application", None]}}


MEASURED_FORMATS = {"thing": "arn:${Partition}:probed:${Region}:${Account}:thing/${ThingName}"}
PROBED = "real AWS probes in https://example.com/probes accept an allow and enforce a deny on thing/*"


def measured_documents(tmp_path, listed: list[str]) -> list[dict]:
    probed = model({"ListThings": {"StartName": "String"}})
    probed["metadata"]["endpointPrefix"] = "probed"
    write_models(tmp_path, {"svc": model({"GetThing": {"ThingName": "String"}, "ListThings": {}}), "probed": probed})
    return DOCUMENTS + [reference("probed", {"ListThings": listed}, MEASURED_FORMATS)]


def test_a_measured_operation_takes_the_resources_aws_was_measured_to_check_where_the_reference_lists_none(
        isolated, tmp_path):
    isolated.setattr(r, "NAMESPACES", ("svc", "probed"))
    isolated.setattr(r, "MEASURED", {"probed:ListThings": ([{"type": "thing", "fill": {}}], PROBED)})
    document = r.build(measured_documents(tmp_path, []), "test", tmp_path, "botocore test")
    # The measured resources replace what the rules read, keeping the reference's empty types.
    assert entry_without_apis(document["operations"]["probed:ListThings"]) == {
        "action": "probed:ListThings", "types": [], "resources": [{"type": "thing", "fill": {}}]}
    assert r.reads("probed:ListThings")
    assert r.validate(with_apis_named(document)) == []
    assert r.derive(document, tmp_path) == []


@pytest.mark.parametrize("measured, listed, problem", [
    # No link to the measurement it rests on.
    (([{"type": "thing", "fill": {}}], "probed against AWS, results not published"), [], "no link to the measurement"),
    # A type the reference lists for the action: the rules read it, so a measurement of it belongs in a rule.
    (([{"type": "thing", "fill": {}}], PROBED), ["thing"], "which the Service Reference lists for its action"),
    # A type with no ARN format.
    (([{"type": "gadget", "fill": {}}], PROBED), [], "no ARN format"),
    # What the rules already give: an entry a later rule or reference update makes redundant is taken out.
    (([], PROBED), [], "what the rules already give"),
])
def test_a_measured_entry_is_refused_unless_it_cites_aws_for_what_the_metadata_does_not_say(
        isolated, tmp_path, measured, listed, problem):
    isolated.setattr(r, "NAMESPACES", ("svc", "probed"))
    isolated.setattr(r, "MEASURED", {"probed:ListThings": measured})
    with pytest.raises(ValueError, match=problem):
        r.build(measured_documents(tmp_path, listed), "test", tmp_path, "botocore test")


def test_a_measured_entry_must_name_an_operation_the_file_reads(isolated, tmp_path):
    isolated.setattr(r, "NAMESPACES", ("svc", "probed"))
    isolated.setattr(r, "MEASURED", {"probed:Gone": ([{"type": "thing", "fill": {}}], PROBED)})
    with pytest.raises(ValueError, match="MEASURED gives probed:Gone, which the file does not read"):
        r.build(measured_documents(tmp_path, []), "test", tmp_path, "botocore test")


GUIDE_SAYS = "the guide (https://example.com/guide) says 'restoring a thing needs keys:Decrypt on its key'"
KEY_FORMAT = "arn:${Partition}:keys:${Region}:${Account}:key/${KeyId}"


def keys_reference(resources: list[str] | None = None, condition_keys: list[str] | None = None) -> dict:
    """A Service Reference document of a key service whose `Decrypt` acts on keys and takes its `ViaService` key."""
    document = reference("keys", {"Decrypt": ["key"] if resources is None else resources}, {"key": KEY_FORMAT})
    document["Actions"][0]["ActionConditionKeys"] = ["keys:ViaService"] if condition_keys is None else condition_keys
    return document


def forwarding_documents(tmp_path, record_member: str = "KeysKeyId", listed: bool = False,
                         keys: dict | None = None) -> list[dict]:
    """`svc`, whose `GetThing` restores a thing its record says a key of `keys` encrypts, and that key service."""
    svc = model({"GetThing": {"ThingName": "String"}, "ListThings": {}})
    svc["metadata"]["endpointPrefix"] = "svc"
    svc["shapes"]["Thing"] = {"type": "structure", "members": {"ThingName": {"shape": "String"},
                                                               record_member: {"shape": "String"}}}
    write_models(tmp_path, {"svc": svc})
    documents = [dict(DOCUMENTS[0]), *DOCUMENTS[1:], keys or keys_reference()]
    if listed:
        documents[0] = json.loads(json.dumps(DOCUMENTS[0]))
        documents[0]["Operations"][0]["AuthorizedActions"].append({"Service": "keys", "Name": "Decrypt"})
    return documents


def test_a_forwarded_operation_is_also_checked_as_the_action_on_what_its_record_holds(isolated, tmp_path):
    isolated.setattr(r, "MEASURED", {"svc:GetThing": ([{"action": "keys:Decrypt", "of": "thing"}], GUIDE_SAYS)})
    document = r.build(forwarding_documents(tmp_path), "test", tmp_path, "botocore test")
    # The member is the record's, named after the action's namespace and its type's variable, whatever its case.
    assert document["operations"]["svc:GetThing"]["forwarded"] == [
        {"action": "keys:Decrypt", "of": "thing", "member": "KeysKeyId", "endpoint": "svc"}]
    assert document["forwardedActions"] == {
        "keys:Decrypt": {"type": "key", "format": KEY_FORMAT, "viaService": "keys:ViaService"}}
    assert "forwarded" not in document["operations"]["svc:ListThings"]
    assert r.validate(with_apis_named(document)) == []
    assert r.derive(document, tmp_path) == []
    assert json.loads(r.render(document)) == document
    # An action the reference gives no ViaService key carries none.
    documents = forwarding_documents(tmp_path / "plain", keys=keys_reference(condition_keys=[]))
    assert r.build(documents, "test", tmp_path / "plain", "botocore test")["forwardedActions"] == {
        "keys:Decrypt": {"type": "key", "format": KEY_FORMAT}}


@pytest.mark.parametrize("forwarded, change, problem", [
    # No link to where AWS says it.
    ((["keys:Decrypt", "thing"], "the guide says so"), {}, "no link to the evidence"),
    # The reference lists the action for the operation: a rule reads it.
    ((["keys:Decrypt", "thing"], GUIDE_SAYS), {"listed": True}, "which the Service Reference lists for it"),
    # An action the reference does not list, or one acting on no one type.
    ((["keys:Encrypt", "thing"], GUIDE_SAYS), {}, "which the Service Reference does not list"),
    ((["keys:Decrypt", "thing"], GUIDE_SAYS), {"keys": keys_reference(resources=[])}, "not one resource type"),
    # What a type the operation's action does not act on holds.
    ((["keys:Decrypt", "group"], GUIDE_SAYS), {}, "no type its action acts on"),
    # A record holding no member named after the action's namespace and its type's variable.
    ((["keys:Decrypt", "thing"], GUIDE_SAYS), {"record_member": "EncryptionKey"}, "has no keysKeyId member"),
])
def test_a_forwarded_entry_is_refused_unless_it_cites_aws_for_what_the_metadata_does_not_say_and_is_read(
        isolated, tmp_path, forwarded, change, problem):
    (action, of), evidence = forwarded
    isolated.setattr(r, "MEASURED", {"svc:GetThing": ([{"action": action, "of": of}], evidence)})
    with pytest.raises(ValueError, match=problem):
        r.build(forwarding_documents(tmp_path, **change), "test", tmp_path, "botocore test")


def test_a_forwarded_entry_must_name_an_operation_the_file_reads(isolated, tmp_path):
    isolated.setattr(r, "MEASURED", {"svc:Gone": ([{"action": "keys:Decrypt", "of": "thing"}], GUIDE_SAYS)})
    with pytest.raises(ValueError, match="MEASURED gives svc:Gone, which the file does not read"):
        r.build(forwarding_documents(tmp_path), "test", tmp_path, "botocore test")


def forwarding_document() -> dict:
    document = good_document()
    document["forwardedActions"] = {"keys:Decrypt": {"type": "key", "format": KEY_FORMAT, "viaService": "keys:ViaService"}}
    document["operations"]["svc:A"]["forwarded"] = [
        {"action": "keys:Decrypt", "of": "thing", "member": "KeysKeyId", "endpoint": "svc"}]
    return document


@pytest.mark.parametrize("change, problem", [
    (lambda d: d["operations"]["svc:A"]["forwarded"][0].update(action="keys:Encrypt"), "forwards no recorded action"),
    (lambda d: d["operations"]["svc:A"]["forwarded"][0].update(of="group"), "forwards no recorded action"),
    (lambda d: d["operations"]["svc:A"]["forwarded"][0].update(member="Keys[]"), "forwards no recorded action"),
    (lambda d: d["operations"]["svc:A"]["forwarded"][0].pop("endpoint"), "forwards no recorded action"),
    (lambda d: d["operations"]["svc:A"].update(forwarded=[]), "forwards no recorded action"),
    (lambda d: d["forwardedActions"]["keys:Decrypt"].update(viaService="other:ViaService"), "forwardedActions is not"),
    (lambda d: d["forwardedActions"]["keys:Decrypt"].update(format="arn:${Partition}:other:::key/${KeyId}"),
     "forwardedActions is not"),
    (lambda d: d.pop("forwardedActions"), "forwardedActions is not"),
])
def test_a_malformed_forwarded_entry_is_rejected(change, problem):
    assert r.validate(forwarding_document()) == []
    document = forwarding_document()
    change(document)
    assert any(problem in found for found in r.validate(document))


def test_verify_fails_when_aws_changes_what_it_gives_a_forwarded_action_or_lists_it_for_the_operation(isolated):
    isolated.setattr(r, "MEASURED", {"svc:A": ([{"action": "keys:Decrypt", "of": "thing"}], GUIDE_SAYS)})
    document = forwarding_document()
    documents = [reference("svc", {"A": ["thing"]}, {"thing": FORMATS["thing"]}), keys_reference()]
    assert r.verify_forwarded(document, documents) == []
    assert r.verify_forwarded(document, [documents[0], keys_reference(condition_keys=[])]) == [
        'AWS gives keys:Decrypt {"type": "key", "format": "' + KEY_FORMAT + '"}, not '
        '{"type": "key", "format": "' + KEY_FORMAT + '", "viaService": "keys:ViaService"}']
    documents[0]["Operations"][0]["AuthorizedActions"].append({"Service": "keys", "Name": "Decrypt"})
    assert r.verify_forwarded(document, documents) == [
        "AWS now lists ['keys:Decrypt'] for svc:A: a rule reads those, so MEASURED should not give them"]


def test_check_fails_when_the_file_records_other_forwarded_actions_than_forwarded_names(isolated, tmp_path):
    isolated.setattr(r, "MEASURED", {"svc:GetThing": ([{"action": "keys:Decrypt", "of": "thing"}], GUIDE_SAYS)})
    document = r.build(forwarding_documents(tmp_path), "test", tmp_path, "botocore test")
    isolated.setattr(r, "MEASURED", {})
    document["operations"]["svc:GetThing"].pop("forwarded")
    assert r.derive(document, tmp_path) == [
        "the file records ['keys:Decrypt'] as forwarded actions, MEASURED names []"]


def test_a_variable_no_member_fills_takes_the_one_value_of_its_enum_the_operations_name_gives():
    formats = {"actiontype": "arn:${Partition}:svc:${Region}:${Account}:actiontype:${Owner}/${Category}"}
    owners = model({"CreateCustomActionType": {"category": "String"}})
    owners["shapes"]["ActionOwner"] = {"type": "string", "enum": ["AWS", "ThirdParty", "Custom"]}
    named = [{"type": "actiontype", "fill": {"Category": "category"}}]
    assert r.with_enum_named("svc:CreateCustomActionType", named, formats, {"svc": owners}) == [
        dict(named[0], fixed={"Owner": "Custom"})]
    # A name giving none of its values, or a word inside another, fixes nothing.
    assert r.with_enum_named("svc:CreateActionType", named, formats, {"svc": owners}) == named
    assert r.with_enum_named("svc:CreateCustomizedActionType", named, formats, {"svc": owners}) == named


def test_a_type_named_by_a_member_documented_as_holding_the_operations_subject_is_reached_through_it_when_left_out():
    groups = model({"ModifyInstanceGroups": {"ClusterId": "String"}})
    groups["shapes"]["ModifyInstanceGroupsIn"]["members"]["ClusterId"]["documentation"] = \
        "<p>The ID of the cluster to which the instance group belongs.</p>"
    named = [{"type": "cluster", "fill": {"ClusterId": "ClusterId"}}]
    fields = {"InstanceGroups[].InstanceGroupId": "InstanceGroupId"}
    assert r.with_subject_through("svc:ModifyInstanceGroups", named, {"ClusterId": "ClusterId"}, fields,
                                  {"ClusterId"}, {"svc": groups}) == named + [
        {"types": ["cluster"], "through": "InstanceGroups[].InstanceGroupId", "when": {"ClusterId": [None]}}]
    # A member that must be given, or one not documented as holding the subject, is all that names the type.
    assert r.with_subject_through("svc:ModifyInstanceGroups", named, {"ClusterId": "ClusterId"}, fields,
                                  set(), {"svc": groups}) == named
    groups["shapes"]["ModifyInstanceGroupsIn"]["members"]["ClusterId"]["documentation"] = "<p>The cluster.</p>"
    assert r.with_subject_through("svc:ModifyInstanceGroups", named, {"ClusterId": "ClusterId"}, fields,
                                  {"ClusterId"}, {"svc": groups}) == named


# --------------------------------------------------------------------------- #
# REST requests: members in the path and the query, and the REST models' operations
# --------------------------------------------------------------------------- #
def rest_model(operations: dict[str, dict[str, str]], located: dict[str, dict[str, str]]) -> dict:
    """A rest-json model whose operations take the members given, `located` giving a member's `location` and
    `locationName` as `uri:Name` or `querystring:name`."""
    built = model(operations, protocol="rest-json")
    for operation, members in located.items():
        for member, where in members.items():
            location, name = where.split(":", 1)
            built["shapes"][operation + "In"]["members"][member].update(location=location, locationName=name)
    return built


def test_a_rest_request_reads_its_path_and_query_members_and_records_where_the_ones_it_reads_are(isolated, tmp_path):
    svc = rest_model({"GetThing": {"ThingName": "String", "Marker": "String"}, "ListThings": {"Marker": "String"}},
                     {"GetThing": {"ThingName": "uri:Name", "Marker": "querystring:marker"},
                      "ListThings": {"Marker": "querystring:marker"}})
    write_models(tmp_path, {"svc": svc})
    document = r.build(DOCUMENTS, "test", tmp_path, "botocore test")
    assert entry_without_apis(document["operations"]["svc:GetThing"]) == {
        "action": "svc:GetThing", "types": ["thing"], "resources": [{"type": "thing", "fill": {"ThingName": "ThingName"}}],
        "located": {"ThingName": "{Name}"}}
    assert "located" not in document["operations"]["svc:ListThings"]
    assert r.validate(with_apis_named(document)) == []
    assert r.derive(document, tmp_path) == []


def test_a_member_two_clients_locate_apart_is_read_under_each_client(monkeypatch):
    # S3's CreateBucket carries its Bucket as {Bucket}, S3 Control's as {name}: a request's route tells which it is.
    one = rest_model({"GetThing": {"ThingName": "String", "Marker": "String"}},
                     {"GetThing": {"ThingName": "uri:ThingName", "Marker": "querystring:marker"}})
    two = rest_model({"GetThing": {"ThingName": "String", "Marker": "String"}},
                     {"GetThing": {"ThingName": "uri:name", "Marker": "querystring:marker"}})
    rest_models(monkeypatch, {"one": "svc", "two": "svc"})
    assert r.located_members({"one": one, "two": two}, "GetThing") == (
        {"Marker": "?marker"}, {"one": {"ThingName": "{ThingName}"}, "two": {"ThingName": "{name}"}})


def test_a_member_an_older_api_version_locates_apart_is_read_under_that_version(monkeypatch):
    # Lambda's 2014-11-11 UpdateFunctionConfiguration carries its Description as ?Description, the latest in its body:
    # the route a request matched names its API version.
    older = rest_model({"UpdateThing": {"ThingName": "String", "Description": "String"}},
                       {"UpdateThing": {"ThingName": "uri:ThingName", "Description": "querystring:Description"}})
    latest = rest_model({"UpdateThing": {"ThingName": "String", "Description": "String"}},
                        {"UpdateThing": {"ThingName": "uri:ThingName"}})
    rest_models(monkeypatch, {"svc": "svc"})
    assert r.located_members({"svc": latest, "svc@2014-11-11": older}, "UpdateThing") == (
        {"ThingName": "{ThingName}"}, {"svc@2014-11-11": {"Description": "?Description"}})
    rest_models(monkeypatch, {})
    with pytest.raises(ValueError, match="svc@2014-11-11 has no vendored routes"):
        r.located_members({"svc": latest, "svc@2014-11-11": older}, "UpdateThing")


def _wire_model(protocol: str = "rest-json", name_on_wire: str = "name") -> dict:
    return {"metadata": {"protocol": protocol},
            "operations": {"CreateThing": {"input": {"shape": "CreateThingRequest"}}},
            "shapes": {
                "CreateThingRequest": {"type": "structure", "members": {
                    "Name": {"shape": "String", "locationName": name_on_wire},
                    "ClusterArn": {"shape": "String", "location": "uri", "locationName": "clusterArn"},
                    "ConfigurationInfo": {"shape": "ConfigurationInfo", "locationName": "configurationInfo"},
                    "Items": {"shape": "Items", "locationName": "items"},
                    "Kept": {"shape": "String"}}},
                "ConfigurationInfo": {"type": "structure",
                                      "members": {"Arn": {"shape": "String", "locationName": "arn"}}},
                "Items": {"type": "list", "member": {"shape": "Item"}},
                "Item": {"type": "structure", "members": {"ItemArn": {"shape": "String", "locationName": "itemArn"}}},
                "String": {"type": "string"}}}


def test_a_json_body_member_is_read_by_the_name_its_request_carries_it_by():
    # MSK's Name is `name` on the wire, and its handler reads `name`: a rule reading `Name` would find nothing.
    models = {"kafka": _wire_model()}
    assert r.wire_path("Name", models, "CreateThing") == "name"
    assert r.wire_path("ConfigurationInfo.Arn", models, "CreateThing") == "configurationInfo.arn"
    assert r.wire_path("Items[].ItemArn", models, "CreateThing") == "items[].itemArn"
    assert r.wire_path("Kept", models, "CreateThing") == "Kept"
    # A member its path locates keeps the name `located` gives it, and a path of no member is left as it is.
    assert r.wire_path("ClusterArn", models, "CreateThing") == "ClusterArn"
    assert r.wire_path("Missing.Arn", models, "CreateThing") == "Missing.Arn"
    # A client that is not JSON, or clients naming the member apart, leave it as botocore names it.
    assert r.wire_path("Name", {"kafka": _wire_model(), "xml": _wire_model("rest-xml")}, "CreateThing") == "Name"
    assert r.wire_path("Name", {"one": _wire_model(), "two": _wire_model(name_on_wire="thingName")},
                       "CreateThing") == "Name"
    entry = {"action": "kafka:CreateThing", "types": ["thing"], "resources": [
        {"type": "thing", "fill": {"ThingName": "Name"}, "fixed": {"Name": ""}, "when": {"Name": [None]}},
        {"types": ["thing"], "arn": "ConfigurationInfo.Arn"}], "unread": ["Items[].ItemArn"]}
    assert r.wire_named(entry, models, "CreateThing") == {
        "action": "kafka:CreateThing", "types": ["thing"], "resources": [
            {"type": "thing", "fill": {"ThingName": "name"}, "fixed": {"Name": ""}, "when": {"name": [None]}},
            {"types": ["thing"], "arn": "configurationInfo.arn"}], "unread": ["items[].itemArn"]}


def test_a_member_one_client_locates_and_another_carries_in_a_body_it_reads_is_located_for_the_first_alone(monkeypatch):
    # A request of the client carrying it in its body is read from its body, not from a path it has no label in.
    one = rest_model({"GetThing": {"ThingName": "String"}}, {"GetThing": {"ThingName": "uri:ThingName"}})
    two = model({"GetThing": {"ThingName": "String"}})
    rest_models(monkeypatch, {"one": "svc"})
    assert r.located_members({"one": one, "two": two}, "GetThing") == ({}, {"one": {"ThingName": "{ThingName}"}})
    # A REST-XML body is not read, so a client carrying the member there leaves it shared.
    xml = {**two, "metadata": {**two.get("metadata", {}), "protocol": "rest-xml"}}
    assert r.located_members({"one": one, "two": xml}, "GetThing") == ({"ThingName": "{ThingName}"}, {})
    rest_models(monkeypatch, {})
    with pytest.raises(ValueError, match="one has no vendored routes"):
        r.located_members({"one": one, "two": two}, "GetThing")


def test_a_member_located_apart_by_a_client_whose_routes_are_not_vendored_is_an_error(monkeypatch):
    one = rest_model({"GetThing": {"ThingName": "String"}}, {"GetThing": {"ThingName": "uri:ThingName"}})
    two = rest_model({"GetThing": {"ThingName": "String"}}, {"GetThing": {"ThingName": "querystring:thing"}})
    rest_models(monkeypatch, {"one": "svc"})
    with pytest.raises(ValueError, match="GetThing's ThingName is located apart by one, two, and two has no vendored"):
        r.located_members({"one": one, "two": two}, "GetThing")


# S3's object types: an access point's object and a bucket's.
OBJECTS = {"accesspointobject": "arn:${Partition}:s3:${Region}:${Account}:accesspoint/${AccessPointName}/object/"
                                "${ObjectName}",
           "object": "arn:${Partition}:s3:::${BucketName}/${ObjectName}"}
OBJECT_MEMBERS = {"Bucket": "Bucket", "Key": "Key", "ContentType": "ContentType"}
OBJECT_SHAPES = {"Bucket": "BucketName", "Key": "ObjectKey", "ContentType": "ContentType"}


def test_a_member_whose_shape_is_named_as_the_type_and_key_fills_the_types_name():
    assert r._filling("ObjectName", "object", 2, {"Key": "Key", "Bucket": "Bucket"}, bare=set(),
                      shapes={"Key": "ObjectKey", "Bucket": "BucketName"}) == "Key"
    assert r.resources_for("s3:GetObject", ["accesspointobject", "object"], OBJECTS, OBJECT_MEMBERS,
                           shapes=OBJECT_SHAPES) == [
        {"type": "object", "fill": {"BucketName": "Bucket", "ObjectName": "Key"}}]
    # A shape named as another type and Key names that one.
    assert r._filling("ObjectName", "object", 2, {"Key": "Key"}, bare=set(), shapes={"Key": "BucketKey"}) is None


def test_a_type_named_exactly_as_what_the_operation_makes_rules_out_one_only_ending_with_it():
    # A create of an object makes an `object`, not an `accesspointobject`, whose access point the request does not name.
    assert r.resources_for("s3:CreateObject", ["accesspointobject", "object"], OBJECTS, OBJECT_MEMBERS,
                           shapes=OBJECT_SHAPES) == [
        {"type": "object", "fill": {"BucketName": "Bucket", "ObjectName": "Key"}}]
    # With no type named exactly so, one ending with the name is still what it makes.
    assert r.resources_for("s3:CreateObject", ["accesspointobject"], OBJECTS, OBJECT_MEMBERS,
                           shapes=OBJECT_SHAPES) == [
        {"type": "accesspointobject", "fill": {}}]


def test_a_type_a_body_the_reader_does_not_read_names_by_a_key_shape_is_left_unread():
    # S3's DeleteObjects names each object it deletes in Delete.Objects[].Key, an ObjectKey, in a REST-XML body.
    shapes = {"String": {"type": "string"}, "ObjectKey": {"type": "string"},
              "Identifier": {"type": "structure", "members": {"Key": {"shape": "ObjectKey"}}},
              "Identifiers": {"type": "list", "member": {"shape": "Identifier"}},
              "Delete": {"type": "structure", "members": {"Objects": {"shape": "Identifiers"}}},
              "In": {"type": "structure", "members": {
                  "Bucket": {"shape": "String", "location": "uri", "locationName": "Bucket"},
                  "Delete": {"shape": "Delete"}}}}
    models = {"s3": {"metadata": {"apiVersion": "2020-01-01", "protocol": "rest-xml"}, "operations": {"DeleteObjects": {"input": {"shape": "In"}}},
                     "shapes": shapes}}
    bucket_only = [{"type": "object", "fill": {"BucketName": "Bucket"}}]
    assert r.body_only_identifiers(["object"], OBJECTS, bucket_only, models, "DeleteObjects") == ["Delete.Objects[].Key"]
    # The type's own variable filled by what the reader reads, nothing is left.
    assert r.body_only_identifiers(["object"], OBJECTS, [{"type": "object", "fill": {
        "BucketName": "Bucket", "ObjectName": "Key"}}], models, "DeleteObjects") == []
    # A body the reader reads leaves nothing unread.
    rest_json = {"s3": {**models["s3"], "metadata": {"apiVersion": "2020-01-01", "protocol": "rest-json"}}}
    assert r.body_only_identifiers(["object"], OBJECTS, bucket_only, rest_json, "DeleteObjects") == []


def test_a_located_member_must_be_a_path_label_or_a_query_parameter(isolated, tmp_path):
    write_models(tmp_path, {"svc": rest_model({"GetThing": {"ThingName": "String"}, "ListThings": {}},
                                              {"GetThing": {"ThingName": "uri:ThingName"}})})
    document = r.build(DOCUMENTS, "test", tmp_path, "botocore test")
    document["operations"]["svc:GetThing"]["located"] = {"ThingName": "header:x"}
    assert any("does not give each member it locates" in problem for problem in r.validate(document))


def test_a_member_located_apart_names_a_client_whose_routes_are_vendored_and_an_unread_one_a_body_path(
        isolated, tmp_path, monkeypatch):
    write_models(tmp_path, {"svc": rest_model({"GetThing": {"ThingName": "String"}, "ListThings": {}},
                                              {"GetThing": {"ThingName": "uri:ThingName"}})})
    document = r.build(DOCUMENTS, "test", tmp_path, "botocore test")
    rest_models(monkeypatch, {"one": "svc"})
    entry = document["operations"]["svc:GetThing"]
    entry.update(locatedApart={"one": {"ThingName": "{name}"}}, unread=["Delete.Objects[].Key"])
    assert r.validate(with_apis_named(document)) == []
    for broken in ({"locatedApart": {"two": {"ThingName": "{name}"}}}, {"locatedApart": {"one": {"ThingName": "x"}}},
                   {"locatedApart": {}}):
        assert any("locates apart" in problem for problem in r.validate(
            {**document, "operations": {**document["operations"], "svc:GetThing": {**entry, **broken}}}))
    for broken in (["Delete..Key"], [], "Delete.Objects[].Key"):
        assert any("leaves unread" in problem for problem in r.validate(
            {**document, "operations": {**document["operations"], "svc:GetThing": {**entry, "unread": broken}}}))


SPLIT = [reference("svc", {"GetThing": ["thing"], "ListThings": []}, {"thing": FORMATS["thing"]}),
         reference("other", {"Op": ["x"]}, {"x": "arn:${Partition}:other:::x"}),
         reference("later", {"Op": ["y"]}, {"y": "arn:${Partition}:later:::y"})]
# The reference lists svc's operations for its first client alone: DescribeThing is an action with no operation.
SPLIT[0]["Actions"].append({"Name": "DescribeThing", "Resources": [{"Name": "thing"}]})


def test_a_rest_models_operations_the_reference_lists_for_no_client_take_their_own_actions(isolated):
    rest_models(isolated, {"svc-v2": "svc"})
    found = r.with_rest_operations(r.checked_actions(SPLIT), SPLIT, {"svc-v2": {"GetThing", "DescribeThing", "Gone"}},
                                   {"svc-v2": "svc"})
    assert found["svc:GetThing"]["clients"] == ["svc", "svc-v2"]
    assert found["svc:DescribeThing"] == {"action": "svc:DescribeThing", "types": ["thing"], "clients": ["svc-v2"]}
    # An operation whose action the reference does not have is left out, not given no types.
    assert "svc:Gone" not in found


def test_an_operation_authorized_as_its_own_name_in_another_namespace_is_that_namespaces_on_its_types(isolated):
    # The Jobs data plane's StartCommandExecution, listed under iotjobsdata, is iot:StartCommandExecution, which acts
    # on iot's commands and things; the iot-jobs-data client sends it.
    control = reference("iot", {"StartCommandExecution": ["command", "thing"]},
                        {"command": "arn:${Partition}:iot:${Region}:${Account}:command/${CommandId}",
                         "thing": "arn:${Partition}:iot:${Region}:${Account}:thing/${ThingName}"})
    control["Operations"] = []
    jobs = reference("iotjobsdata", {"DescribeJobExecution": ["thing"], "StartCommandExecution": []},
                     {"thing": "arn:${Partition}:iot:${Region}:${Account}:thing/${ThingName}"})
    jobs["Actions"] = [action for action in jobs["Actions"] if action["Name"] == "DescribeJobExecution"]
    for operation in jobs["Operations"]:
        operation["SDK"][0]["Name"] = "iot-jobs-data"
    jobs["Operations"][1]["AuthorizedActions"] = [{"Service": "iot", "Name": "StartCommandExecution"}]
    found = r.checked_actions([control, jobs])
    assert found["iot:StartCommandExecution"] == {"action": "iot:StartCommandExecution", "types": ["command", "thing"],
                                                  "clients": ["iot-jobs-data"]}
    assert "iotjobsdata:StartCommandExecution" not in found
    assert found["iotjobsdata:DescribeJobExecution"]["action"] == "iotjobsdata:DescribeJobExecution"


def test_a_namespace_reads_the_operations_of_the_rest_models_floci_routes_under_it(isolated, tmp_path):
    rest_models(isolated, {"svc-v2": "svc"})
    write_models(tmp_path, {"svc": model({"GetThing": {"ThingName": "String"}, "ListThings": {}}),
                            "svc-v2": rest_model({"DescribeThing": {"ThingName": "String"}},
                                                 {"DescribeThing": {"ThingName": "uri:ThingName"}})})
    sources = tmp_path / "reference"
    sources.mkdir()
    for document in SPLIT:
        (sources / f"{document['Name']}.json").write_text(json.dumps(document), encoding="utf-8")
    output = tmp_path / "table.json"
    assert r.main(["--source-dir", str(sources), "--botocore-data", str(tmp_path), "--output", str(output)]) == 0
    document = json.loads(output.read_text())
    assert document["namespaces"]["svc"] == ["svc", "svc-v2"]
    assert entry_without_apis(document["operations"]["svc:DescribeThing"]) == {
        "action": "svc:DescribeThing", "types": ["thing"],
        "resources": [{"type": "thing", "fill": {"ThingName": "ThingName"}}], "located": {"ThingName": "{ThingName}"}}
    assert r.main(["--check", "--botocore-data", str(tmp_path), "--output", str(output)]) == 0
    assert r.main(["--verify", "--source-dir", str(sources), "--output", str(output)]) == 0


def test_verify_reports_a_rest_models_operation_whose_action_aws_no_longer_has(isolated, tmp_path):
    rest_models(isolated, {"svc-v2": "svc"})
    write_models(tmp_path, {"svc": model({"GetThing": {"ThingName": "String"}, "ListThings": {}}),
                            "svc-v2": rest_model({"DescribeThing": {"ThingName": "String"}},
                                                 {"DescribeThing": {"ThingName": "uri:ThingName"}})})
    sources = tmp_path / "reference"
    sources.mkdir()
    for document in SPLIT:
        (sources / f"{document['Name']}.json").write_text(json.dumps(document), encoding="utf-8")
    output = tmp_path / "table.json"
    assert r.main(["--source-dir", str(sources), "--botocore-data", str(tmp_path), "--output", str(output)]) == 0
    gone = json.loads(json.dumps(SPLIT[0]))
    gone["Actions"] = [action for action in gone["Actions"] if action["Name"] != "DescribeThing"]
    (sources / "svc.json").write_text(json.dumps(gone), encoding="utf-8")
    assert r.main(["--verify", "--source-dir", str(sources), "--output", str(output)]) == 1


@pytest.mark.parametrize("check", ["verify_sources", "verify_required_type_source", "verify_smithy_source"])
def test_verify_fails_when_a_source_check_reports_drift(isolated, tmp_path, check):
    write_models(tmp_path, {"svc": model({"GetThing": {"ThingName": "String"}, "ListThings": {}})})
    sources = tmp_path / "reference"
    sources.mkdir()
    for document in SPLIT:
        (sources / f"{document['Name']}.json").write_text(json.dumps(document), encoding="utf-8")
    output = tmp_path / "table.json"
    assert r.main(["--source-dir", str(sources), "--botocore-data", str(tmp_path), "--output", str(output)]) == 0
    verify = ["--verify", "--source-dir", str(sources), "--output", str(output)]
    assert r.main(verify) == 0
    isolated.setattr(r, check, lambda *args: ["drift"])
    assert r.main(verify) == 1


def with_instance_example(model_: dict) -> dict:
    """An EC2 model whose documentation gives an instance id's example, as botocore's does."""
    model_["shapes"]["Filter"] = {"type": "structure", "members": {"Value": {
        "shape": "String", "documentation": "<p>For associations, this is the instance ID (for example, "
                                            "i-0123456789abcdef0).</p>"}}}
    return model_


def ec2_entry(operation: str, types: list[str], formats: dict[str, str], ec2: dict) -> dict:
    """The entry of an EC2 operation that is its own action, with the id prefixes the model's documentation gives."""
    action, models = "ec2:" + operation, {"ec2": ec2}
    return r.entry_for(action, {"action": action, "types": types}, formats, models,
                       r.namespace_id_prefixes("ec2", models, tuple(formats)))


def test_create_vpc_reads_the_new_vpc_and_each_optional_pool():
    ec2 = model({"CreateVpc": {"CidrBlock": "String", "Ipv4IpamPoolId": "IpamPoolId",
                               "Ipv6IpamPoolId": "IpamPoolId", "Ipv6Pool": "Ipv6PoolEc2Id"}}, "ec2")
    ec2["shapes"]["IpamPoolId"] = {"type": "string"}
    ec2["shapes"]["Ipv6PoolEc2Id"] = {"type": "string"}
    formats = {"vpc": "arn:${Partition}:ec2:${Region}:${Account}:vpc/${VpcId}",
               "ipam-pool": "arn:${Partition}:ec2::${Account}:ipam-pool/${IpamPoolId}",
               "ipv6pool-ec2": "arn:${Partition}:ec2:${Region}:${Account}:ipv6pool-ec2/${Ipv6PoolEc2Id}"}
    entry = ec2_entry("CreateVpc", ["ipam-pool", "ipv6pool-ec2", "vpc"], formats, ec2)
    assert entry["resources"] == [
        {"type": "ipam-pool", "fill": {"IpamPoolId": "Ipv4IpamPoolId"}},
        {"type": "ipv6pool-ec2", "fill": {"Ipv6PoolEc2Id": "Ipv6Pool"}},
        {"type": "vpc", "fill": {}, "made": True},
        {"type": "ipam-pool", "fill": {"IpamPoolId": "Ipv6IpamPoolId"}}]
    assert "targets" not in entry


def test_id_targets_follow_the_model_and_resource_types_not_operation_names():
    ec2 = with_instance_example(model({"AnnotateResources": {"Resources": "Strings"}}, "ec2"))
    member = ec2["shapes"]["AnnotateResourcesIn"]["members"]["Resources"]
    member["locationName"] = "resourceId"
    formats = {"instance": "arn:${Partition}:ec2:${Region}:${Account}:instance/${InstanceId}"}
    types = ["instance", "volume"]
    entry = ec2_entry("AnnotateResources", types, formats, ec2)
    assert entry["targets"] == {"member": "Resources[]", "query": "ResourceId", "prefixes": {"instance": "i-"}}
    member["queryName"] = "ExactWireName"
    assert ec2_entry("AnnotateResources", types, formats, ec2)["targets"]["query"] == "ExactWireName"
    # Neither a resource type the action does not authorize nor a scalar masquerading as a list is read.
    assert "targets" not in ec2_entry("AnnotateResources", ["volume"], formats, ec2)
    member["shape"] = "String"
    assert "targets" not in ec2_entry("AnnotateResources", types, formats, ec2)
    # With no example of an instance id in botocore's documentation, nothing tells an instance id apart.
    member["shape"] = "Strings"
    del ec2["shapes"]["Filter"]
    assert "targets" not in ec2_entry("AnnotateResources", types, formats, ec2)


@pytest.mark.parametrize("operation,target", [(operation, entry["targets"])
    for operation, entry in json.loads(r.OUTPUT.read_text())["operations"].items() if "targets" in entry])
def test_generated_targets_match_botocores_actual_serialization(operation, target):
    import botocore.session
    from botocore.serialize import create_serializer
    from botocore.utils import ArgumentGenerator

    document = json.loads(r.OUTPUT.read_text())
    namespace, name = operation.split(":", 1)
    first = next(iter(target["prefixes"].values())) + "first"
    ids = [first, "unmodelled-second", first]
    checked = 0
    for client in document["namespaces"][namespace]:
        model = botocore.session.get_session().get_service_model(client)
        if name not in model.operation_names:
            continue
        operation_model = model.operation_model(name)
        parameters = ArgumentGenerator().generate_skeleton(operation_model.input_shape)
        parameters[target["member"].removesuffix("[]")] = ids
        # The skeleton's other members are placeholders (an empty tag key), so only the serialization is checked.
        request = create_serializer(model.metadata["protocol"], include_validation=False).serialize_to_request(
            parameters, operation_model)
        if model.metadata["protocol"] == "ec2":
            assert [request["body"][target["query"] + "." + str(i)] for i in range(1, 4)] == ids
        else:
            assert json.loads(request["body"])[target["member"].removesuffix("[]")] == ids
        checked += 1
    assert checked > 0


def test_instance_target_member_is_derived_from_the_arn_variable_not_the_action_name():
    names = ("StartInstances", "StopInstances", "RebootInstances", "TerminateInstances", "InventedAction")
    ec2 = with_instance_example(model({name: {"InstanceIds": "Strings", "Resources": "Strings"} for name in names}, "ec2"))
    formats = {"instance": "arn:${Partition}:ec2:${Region}:${Account}:instance/${InstanceId}"}
    for name in names:
        member = ec2["shapes"][name + "In"]["members"]["InstanceIds"]
        member["locationName"] = "instanceId"
        entry = ec2_entry(name, ["instance"], formats, ec2)
        assert entry["targets"] == {"member": "InstanceIds[]", "query": "InstanceId", "prefixes": {"instance": "i-"}}
        member["queryName"] = "ExactWireName"
        assert ec2_entry(name, ["instance"], formats, ec2)["targets"]["query"] == "ExactWireName"
    # Unrelated lists cannot become instance targets, even with a familiar action name.
    del ec2["shapes"]["StartInstancesIn"]["members"]["InstanceIds"]
    del ec2["shapes"]["StartInstancesIn"]["members"]["Resources"]
    ec2["shapes"]["StartInstancesIn"]["members"]["DecoyInstanceIds"] = {"shape": "Strings"}
    assert "targets" not in ec2_entry("StartInstances", ["instance"], formats, ec2)
    renamed = with_instance_example(model({"InventedAction": {"MachineIds": "Strings"}}, "ec2"))
    renamed_formats = {"instance": "arn:${Partition}:ec2:${Region}:${Account}:instance/${MachineId}"}
    assert ec2_entry("InventedAction", ["instance"], renamed_formats, renamed)["targets"]["member"] == "MachineIds[]"


def test_resource_tag_prefixes_cover_every_type_with_a_format_of_the_namespaces_read_from_the_reference():
    documents = [{"Name": "ec2", "Resources": [
        {"Name": "instance", "ConditionKeys": ["vendor:ResourceTag/${TagKey}", "aws:RequestTag/${TagKey}",
                                               "aws:ResourceTag/${TagKey}", "ec2:Region"]},
        {"Name": "volume", "ConditionKeys": ["volume:ResourceTag/${TagKey}"]},
        {"Name": "unformatted", "ConditionKeys": ["aws:ResourceTag/${TagKey}"]},
        {"Name": "untaggable", "ConditionKeys": ["ec2:Region"]}]},
        {"Name": "secretsmanager", "Resources": [{"Name": "Secret", "ConditionKeys": [
            "aws:ResourceTag/${TagKey}", "secretsmanager:ResourceTag/tag-key", "secretsmanager:SecretPrimaryRegion"]}]},
        {"Name": "ssm", "Resources": [{"Name": "parameter", "ConditionKeys": [
            "aws:ResourceTag/${TagKey}", "ssm:resourceTag/${TagKey}", "ssm:resourceTag/tag-key",
            "ssm:resourceTag/aws:ssmmessages:session-id"]}]},
        {"Name": "other", "Resources": [{"Name": "thing", "ConditionKeys": ["aws:ResourceTag/${TagKey}"]}]}]
    formats = {"ec2": {kind: f"arn:${{Partition}}:ec2:${{Region}}:${{Account}}:{kind}/${{Id}}"
                       for kind in ("instance", "volume", "untaggable")},
               "secretsmanager": {"Secret": "arn:${Partition}:secretsmanager:${Region}:${Account}:secret:${SecretId}"},
               "ssm": {"parameter": "arn:${Partition}:ssm:${Region}:${Account}:parameter/${ParameterNameWithoutLeadingSlash}"}}
    # A key naming one tag key of its own (`aws:ssmmessages:session-id`) is not a prefix; a namespace not read, or a
    # type without an ARN format, has none.
    assert r.resource_tag_keys(documents, formats) == {
        "ec2": {"instance": ["aws:ResourceTag/", "vendor:ResourceTag/"], "volume": ["volume:ResourceTag/"]},
        "secretsmanager": {"Secret": ["aws:ResourceTag/", "secretsmanager:ResourceTag/"]},
        "ssm": {"parameter": ["aws:ResourceTag/", "ssm:resourceTag/"]}}
    assert r.resource_tag_keys([], formats) == {}


def test_every_namespace_read_gives_the_keys_a_member_of_its_types_shape_names(monkeypatch):
    model = {"shapes": {
        "ResourceShare": {"type": "structure", "members": {
            "name": {"shape": "String"}, "resourceShareConfiguration": {"shape": "Configuration"}}},
        "Configuration": {"type": "structure", "members": {"retainSharingOnAccountLeaveOrganization": {
            "shape": "Boolean"}}},
        "String": {"type": "string"}, "Boolean": {"type": "boolean"}}}
    monkeypatch.setattr(r, "load_models", lambda data, clients: {"ram": model})
    monkeypatch.setattr(r, "RECORD_KEY_SOURCES", {})
    monkeypatch.setattr(r, "ROW_KEY_SOURCES", ())
    document = {"Name": "ram", "ConditionKeys": [], "Resources": [
        {"Name": "resource-share", "ARNFormats": ["arn:${Partition}:ram:${Region}:${Account}:resource-share/${Id}"],
         "ConditionKeys": ["aws:ResourceTag/${TagKey}", "ram:ResourceShareName",
                           "ram:RetainSharingOnAccountLeaveOrganization", "ram:Principal"]}]}
    # A namespace with no ids read and no vendored key source still gives the keys its type's shape names: one a
    # structure the shape holds names a field of. A key named as a member after the shape's own name is not read: no
    # page says the name is made so.
    assert r.resource_keys([document], Path("."), {"ram": ["ram"]}) == {"ram": {"resource-share": {
        "ram:RetainSharingOnAccountLeaveOrganization": {
            "member": "resourceShareConfiguration.retainSharingOnAccountLeaveOrganization"}}}}


def test_resource_keys_are_the_reference_keys_a_member_of_the_types_shape_names(monkeypatch):
    model = {"shapes": {
        "NetworkInterface": {"type": "structure", "members": {
            "VpcId": {"shape": "String", "documentation": "<p>The ID of the VPC.</p>"}, "SubnetId": {"shape": "String"},
            "NetworkInterfaceId": {"shape": "String"}, "Groups": {"shape": "GroupList"}}},
        "String": {"type": "string"}, "GroupList": {"type": "list", "member": {"shape": "String"}}}}
    monkeypatch.setattr(r, "load_models", lambda data, clients: {"ec2": model})
    document = {"Name": "ec2", "ConditionKeys": [
        {"Name": "ec2:Vpc", "Types": ["ARN"]}, {"Name": "ec2:Subnet", "Types": ["ARN"]},
        {"Name": "ec2:NetworkInterfaceID", "Types": ["String"]}, {"Name": "ec2:Region", "Types": ["String"]},
        {"Name": "ec2:Groups", "Types": ["String"]}],
        "Resources": [
            {"Name": "network-interface", "ARNFormats": ["arn:${Partition}:ec2:${Region}:${Account}:network-interface/x"],
             "ConditionKeys": ["aws:ResourceTag/${TagKey}", "ec2:Vpc", "ec2:Subnet", "ec2:NetworkInterfaceID",
                               "ec2:Region", "ec2:Groups", "ec2:Attribute/${AttributeName}"]},
            {"Name": "vpc", "ARNFormats": ["arn:${Partition}:ec2:${Region}:${Account}:vpc/${VpcId}"],
             "ConditionKeys": []}]}
    # A key named as the member, and an ARN key the member botocore documents as the ID of the type the key names
    # holds, with that type's ARN; a list member, a key no member names, an ARN key with no type named as it and a key
    # with a variable are left out.
    assert r.resource_keys([document], Path("."), {"ec2": ["ec2"]}) == {"ec2": {"network-interface": {
        "ec2:NetworkInterfaceID": {"member": "NetworkInterfaceId"}, "ec2:Vpc": {"member": "VpcId", "arn": "vpc"}}}}
    assert r.resource_keys([document], Path("."), {}) == {}
    # A resource's keys are what its service holds for it now: an older API version's shape of it gives none.
    older = {**model, "shapes": {**model["shapes"], "NetworkInterface": {"type": "structure", "members": {
        "NetworkInterfaceId": {"shape": "String"}}}}}
    monkeypatch.setattr(r, "load_models", lambda data, clients: {"ec2": model, "ec2@2014-09-01": older})
    assert r.resource_keys([document], Path("."), {"ec2": ["ec2"]}) == {"ec2": {"network-interface": {
        "ec2:NetworkInterfaceID": {"member": "NetworkInterfaceId"}, "ec2:Vpc": {"member": "VpcId", "arn": "vpc"}}}}
    # A member named as the key with `Id` after it, which botocore does not document as the type's ID, is not the key.
    undocumented = {"shapes": {**model["shapes"], "NetworkInterface": {"type": "structure", "members": {
        **model["shapes"]["NetworkInterface"]["members"], "VpcId": {"shape": "String"}}}}}
    monkeypatch.setattr(r, "load_models", lambda data, clients: {"ec2": undocumented})
    assert r.resource_keys([document], Path("."), {"ec2": ["ec2"]}) == {"ec2": {"network-interface": {
        "ec2:NetworkInterfaceID": {"member": "NetworkInterfaceId"}}}}


def test_an_arn_key_no_member_names_is_the_member_botocore_documents_as_the_id_of_its_type(monkeypatch):
    def documented(text):
        return {"shape": "String", "documentation": f"<p>{text}</p>"}

    model = {"shapes": {
        "Subnet": {"type": "structure", "members": {
            "SubnetId": documented("The ID of the subnet."),
            "VpcId": documented("The ID of the VPC the subnet is in."),
            "Ipv6Pool": documented("The ID of the VPC endpoint the subnet routes to."),
            "OutpostArn": documented("The Amazon Resource Name (ARN) of the Outpost.")}},
        "SecurityGroup": {"type": "structure", "members": {
            "GroupId": documented("The ID of the security group."),
            "VpcId": documented("The ID of the VPC for the security group.")}},
        "String": {"type": "string"}}}
    monkeypatch.setattr(r, "load_models", lambda data, clients: {"ec2": model})

    def arn(kind):
        return f"arn:${{Partition}}:ec2:${{Region}}:${{Account}}:{kind}/${{Id}}"

    document = {"Name": "ec2", "ConditionKeys": [{"Name": "ec2:Vpc", "Types": ["ARN"]},
                                                 {"Name": "ec2:Outpost", "Types": ["ARN"]}],
                "Resources": [{"Name": "subnet", "ARNFormats": [arn("subnet")], "ConditionKeys": ["ec2:Vpc"]},
                              {"Name": "security-group", "ARNFormats": [arn("security-group")],
                               "ConditionKeys": ["ec2:Vpc"]},
                              {"Name": "vpc", "ARNFormats": [arn("vpc")]}]}
    # What the ID is of ends before a clause of its own ("the VPC the subnet is in") or a "for" clause; a member
    # documented as the ID of another type (the VPC endpoint's) is not the key's.
    expected = {"ec2": {"security-group": {"ec2:Vpc": {"member": "VpcId", "arn": "vpc"}},
                        "subnet": {"ec2:Vpc": {"member": "VpcId", "arn": "vpc"}}}}
    assert r.resource_keys([document], Path("."), {"ec2": ["ec2"]}) == expected
    # Two members documented as one type's ID name none of them.
    model["shapes"]["Subnet"]["members"]["DefaultVpcId"] = documented("The ID of the default VPC.")
    assert r.resource_keys([document], Path("."), {"ec2": ["ec2"]}) == {
        "ec2": {"security-group": {"ec2:Vpc": {"member": "VpcId", "arn": "vpc"}}}}


def test_an_arn_key_no_member_names_is_the_member_botocore_documents_as_the_arn_of_its_type(monkeypatch):
    def documented(text):
        return {"shape": "String", "documentation": f"<p>{text}</p>"}

    model = {"shapes": {
        "ServiceDeployment": {"type": "structure", "members": {
            "serviceDeploymentArn": documented("The ARN of the service deployment."),
            "clusterArn": documented("The ARN of the cluster that hosts the service."),
            "serviceArn": documented("The ARN of the service for this service deployment."),
            "hostArn": documented("The Amazon Resource Name (ARN) of the cluster placement group in which it ran."),
            "taskSetArn": documented("The ARN of the deployment it replaced."),
            "alarmArn": {"shape": "Names", "documentation": "<p>The ARN of the alarm.</p>"}}},
        "String": {"type": "string"}, "Names": {"type": "list", "member": {"shape": "String"}}}}
    monkeypatch.setattr(r, "load_models", lambda data, clients: {"ecs": model})
    monkeypatch.setattr(r, "RECORD_KEY_SOURCES", {})

    def arn(kind):
        return f"arn:${{Partition}}:ecs:${{Region}}:${{Account}}:{kind}/${{Name}}"

    keys = ["ecs:cluster", "ecs:service", "ecs:PlacementGroup", "ecs:task-set", "ecs:alarm", "ecs:gateway"]
    document = {"Name": "ecs", "ConditionKeys": [
        {"Name": "ecs:cluster", "Types": ["ARN"]}, {"Name": "ecs:service", "Types": ["String"]},
        {"Name": "ecs:PlacementGroup", "Types": ["ARN"]}, {"Name": "ecs:task-set", "Types": ["ARN"]},
        {"Name": "ecs:alarm", "Types": ["ARN"]}, {"Name": "ecs:gateway", "Types": ["ARN"]}],
        "Resources": [{"Name": "service-deployment", "ARNFormats": [arn("service-deployment")],
                       "ConditionKeys": ["aws:ResourceTag/${TagKey}", *keys]},
                      *({"Name": kind, "ARNFormats": [arn(kind)]}
                        for kind in ("cluster", "service", "placement-group", "task-set", "alarm"))]}
    # The member botocore documents as the ARN of the type the key names holds the ARN the key gives, read as it
    # stands, whatever its name: "the cluster placement group" is a placement group. A key typed as no ARN, a member
    # documented as another type's ARN (`taskSetArn`, the deployment's), a list member and a key no member is
    # documented for are left out.
    expected = {"ecs": {"service-deployment": {"ecs:cluster": {"member": "clusterArn"},
                                               "ecs:PlacementGroup": {"member": "hostArn"}}}}
    assert r.resource_keys([document], Path("."), {"ecs": ["ecs"]}) == expected
    # Two members documented as one type's ARN name none of them.
    members = model["shapes"]["ServiceDeployment"]["members"]
    members["hostClusterArn"] = documented("The ARN of the cluster that hosts it.")
    assert r.resource_keys([document], Path("."), {"ecs": ["ecs"]}) == {
        "ecs": {"service-deployment": {"ecs:PlacementGroup": {"member": "hostArn"}}}}


def test_a_key_no_member_names_may_name_a_field_of_a_structure_the_types_shape_holds(monkeypatch):
    model = {"shapes": {
        "Instance": {"type": "structure", "members": {
            "InstanceId": {"shape": "String"}, "Placement": {"shape": "Placement"},
            "CpuOptions": {"shape": "CpuOptions"}, "NetworkPerformanceOptions": {"shape": "NetworkOptions"},
            "TotalWidgetCount": {"shape": "Integer"}, "Widgets": {"shape": "Widgets"},
            "OtherWidgets": {"shape": "Widgets"}}},
        "Placement": {"type": "structure", "members": {"AvailabilityZone": {"shape": "String"},
                                                       "Tenancy": {"shape": "String"}}},
        "CpuOptions": {"type": "structure", "members": {"AmdSevSnp": {"shape": "String"}}},
        "NetworkOptions": {"type": "structure", "members": {"BandwidthWeighting": {"shape": "String"}}},
        "Widgets": {"type": "structure", "members": {"WidgetCount": {"shape": "Integer"},
                                                     "Shade": {"shape": "String"}}},
        "String": {"type": "string"}, "Integer": {"type": "integer"}}}
    monkeypatch.setattr(r, "load_models", lambda data, clients: {"ec2": model})
    keys = ["ec2:InstanceID", "ec2:AvailabilityZone", "ec2:Tenancy", "ec2:CpuOptionsAmdSevSnp",
            "ec2:InstanceBandwidthWeighting", "ec2:WidgetCount", "ec2:Shade", "ec2:Placement"]
    document = {"Name": "ec2", "ConditionKeys": [{"Name": key, "Types": ["String"]} for key in keys],
                "Resources": [{"Name": "instance",
                               "ARNFormats": ["arn:${Partition}:ec2:${Region}:${Account}:instance/${InstanceId}"],
                               "ConditionKeys": keys}]}
    monkeypatch.setattr(r, "ROW_KEY_SOURCES", ())
    # The field of its name. One named after its structure's name (`ec2:CpuOptionsAmdSevSnp`) or the shape's
    # (`ec2:InstanceBandwidthWeighting`) is not read: no page says the name is made so. A key the shape's own member
    # ends as (`TotalWidgetCount`) is not a field's; one two structures hold (`Shade`) is neither's; a structure is no
    # value.
    assert r.resource_keys([document], Path("."), {"ec2": ["ec2"]}) == {"ec2": {"instance": {
        "ec2:AvailabilityZone": {"member": "Placement.AvailabilityZone"},
        "ec2:InstanceID": {"member": "InstanceId"}, "ec2:Tenancy": {"member": "Placement.Tenancy"}}}}


def test_the_vendored_table_reads_an_instances_zone_and_tenancy_from_its_placement():
    keys = json.loads(r.OUTPUT.read_text(encoding="utf-8"))["resourceKeys"]["ec2"]
    assert keys["instance"]["ec2:AvailabilityZone"] == {"member": "Placement.AvailabilityZone"}
    assert keys["instance"]["ec2:Tenancy"] == {"member": "Placement.Tenancy"}
    # Named after a structure's name or the shape's, which no page says, a key is not read.
    for key in ("ec2:CpuOptionsAmdSevSnp", "ec2:InstanceBandwidthWeighting", "ec2:InstanceAutoRecovery"):
        assert key not in keys["instance"]
    # A Capacity Reservation's own TotalInstanceCount may be what ec2:InstanceCount names: no field of a structure is.
    assert "ec2:InstanceCount" not in keys["capacity-reservation"]


def test_a_record_key_namespace_reads_each_key_at_the_member_its_vendored_source_names(monkeypatch, tmp_path):
    source = tmp_path / "keys.json"
    source.write_text(json.dumps({"keys": [
        {"key": "svc:entryType", "member": "type"}, {"key": "svc:groups", "member": "groups"},
        {"key": "svc:name", "member": "name"}, {"key": "svc:scope", "member": "scope"},
        {"key": "svc:absent", "member": "absent"},
        {"key": "svc:configured", "names": ["configured"], "given": "configured", "value": "true"}]}),
        encoding="utf-8")
    monkeypatch.setattr(r, "RECORD_KEY_SOURCES", {"svc": (source, "keys", "member")})
    monkeypatch.setattr(r, "load_models", lambda data, clients: {"svc": {"shapes": {
        "AccessEntry": {"type": "structure", "members": {
            "type": {"shape": "String"}, "groups": {"shape": "Strings"}, "name": {"shape": "String"},
            "scope": {"shape": "Scope"}}},
        "String": {"type": "string"}, "Strings": {"type": "list", "member": {"shape": "String"}},
        "Scope": {"type": "structure", "members": {"type": {"shape": "String"}}}}}})
    document = {"Name": "svc", "ConditionKeys": [], "Resources": [
        {"Name": "access-entry", "ARNFormats": ["arn:${Partition}:svc:${Region}:${Account}:access-entry/${Id}"],
         "ConditionKeys": ["aws:ResourceTag/${TagKey}", "svc:entryType", "svc:groups", "svc:scope", "svc:absent",
                           "svc:other", "svc:configured"]}]}
    # A key at the member its source names, a scalar or a list of scalars, whatever the key is called; not a key the
    # type's resource does not list (svc:name), a structure member, a member the shape lacks or a key it names none for,
    # one its source reads from a request's names (svc:configured) included.
    assert r.resource_keys([document], Path("."), {"svc": ["svc"]}) == {"svc": {"access-entry": {
        "svc:entryType": {"member": "type"}, "svc:groups": {"member": "groups"}}}}
    monkeypatch.setattr(r, "RECORD_KEY_SOURCES", {})
    assert r.resource_keys([document], Path("."), {"svc": ["svc"]}) == {}


def test_a_record_key_namespace_with_no_shape_named_after_its_type_reads_the_one_output_record_holding_its_members(
        monkeypatch, tmp_path):
    source = tmp_path / "properties.json"
    source.write_text(json.dumps({"properties": [
        {"key": "svc:KeySpec", "property": "KeySpec"}, {"key": "svc:MultiRegion", "property": "MultiRegion"},
        {"key": "svc:MultiRegionKeyType", "property": "MultiRegionKeyType"}]}), encoding="utf-8")
    monkeypatch.setattr(r, "RECORD_KEY_SOURCES", {"svc": (source, "properties", "property")})
    shapes = {
        "DescribeKeyResponse": {"type": "structure", "members": {"KeyMetadata": {"shape": "KeyMetadata"}}},
        "KeyMetadata": {"type": "structure", "members": {
            "KeySpec": {"shape": "String"}, "MultiRegion": {"shape": "Boolean"},
            "MultiRegionConfiguration": {"shape": "MultiRegionConfiguration"}}},
        "MultiRegionConfiguration": {"type": "structure", "members": {"MultiRegionKeyType": {"shape": "String"}}},
        # A request's structure holding them all is no record of the key.
        "CreateKeyRequest": {"type": "structure", "members": {
            "KeySpec": {"shape": "String"}, "MultiRegion": {"shape": "Boolean"},
            "Configuration": {"shape": "MultiRegionConfiguration"}}},
        "String": {"type": "string"}, "Boolean": {"type": "boolean"}}
    operations = {"DescribeKey": {"output": {"shape": "DescribeKeyResponse"}},
                  "CreateKey": {"input": {"shape": "CreateKeyRequest"}}}
    monkeypatch.setattr(r, "load_models", lambda data, clients: {"svc": {"operations": operations, "shapes": shapes}})
    document = {"Name": "svc", "ConditionKeys": [], "Resources": [
        {"Name": "key", "ARNFormats": ["arn:${Partition}:svc:${Region}:${Account}:key/${KeyId}"],
         "ConditionKeys": ["aws:ResourceTag/${TagKey}", "svc:KeySpec", "svc:MultiRegion", "svc:MultiRegionKeyType"]}]}
    # Each key at its own member of the record, or at the member of the structure the record holds it in.
    read = {"svc": {"key": {
        "svc:KeySpec": {"member": "KeySpec"}, "svc:MultiRegion": {"member": "MultiRegion"},
        "svc:MultiRegionKeyType": {"member": "MultiRegionConfiguration.MultiRegionKeyType"}}}}
    assert r.resource_keys([document], Path("."), {"svc": ["svc"]}) == read
    # A second output record holding the same members, of the same shapes, is the same record and reads the keys alike.
    replicate = {**operations, "ReplicateKey": {"output": {"shape": "ReplicaKeyMetadata"}}}
    monkeypatch.setattr(r, "load_models", lambda data, clients: {"svc": {
        "operations": replicate, "shapes": {**shapes, "ReplicaKeyMetadata": shapes["KeyMetadata"]}}})
    assert r.resource_keys([document], Path("."), {"svc": ["svc"]}) == read
    # Two output records holding a member at different places, or none once the record drops a member, name no record
    # of the type: the generation is refused rather than the type's keys read from either, or dropped.
    replica = {"type": "structure", "members": {
        "KeySpec": {"shape": "String"}, "MultiRegion": {"shape": "Boolean"}, "MultiRegionKeyType": {"shape": "String"}}}
    monkeypatch.setattr(r, "load_models", lambda data, clients: {"svc": {
        "operations": replicate, "shapes": {**shapes, "ReplicaKeyMetadata": replica}}})
    with pytest.raises(ValueError, match="no one record of svc's key holding KeySpec, MultiRegion"):
        r.resource_keys([document], Path("."), {"svc": ["svc"]})
    dropped = {name: dict(member) for name, member in shapes["KeyMetadata"]["members"].items() if name != "KeySpec"}
    monkeypatch.setattr(r, "load_models", lambda data, clients: {"svc": {
        "operations": operations,
        "shapes": {**shapes, "KeyMetadata": {"type": "structure", "members": dropped}}}})
    with pytest.raises(ValueError, match="properties.json names for svc:KeySpec"):
        r.resource_keys([document], Path("."), {"svc": ["svc"]})
    # A type its source names no key for has no record to find.
    document["Resources"][0]["ConditionKeys"] = ["aws:ResourceTag/${TagKey}"]
    assert r.resource_keys([document], Path("."), {"svc": ["svc"]}) == {}


def test_a_record_several_answers_hold_is_the_one_with_every_member_its_source_names(monkeypatch, tmp_path):
    source = tmp_path / "keys.json"
    source.write_text(json.dumps({"keys": [
        {"key": "svc:Categories", "member": "CategoryEnum"},
        {"key": "svc:Type", "member": "Type", "partitions": ["aws", "aws-cn"]}]}), encoding="utf-8")
    monkeypatch.setattr(r, "RECORD_KEY_SOURCES", {"svc": (source, "keys", "member")})
    shapes = {
        "DescribeResult": {"type": "structure", "members": {"Document": {"shape": "Description"}}},
        "Description": {"type": "structure", "members": {"Type": {"shape": "String"},
                                                         "CategoryEnum": {"shape": "Strings"}}},
        "ListResult": {"type": "structure", "members": {"Entries": {"shape": "Entries"}}},
        "Entries": {"type": "list", "member": {"shape": "Entry"}},
        "Entry": {"type": "structure", "members": {"Type": {"shape": "String"}}},
        "String": {"type": "string"}, "Strings": {"type": "list", "member": {"shape": "String"}}}
    operations = {"Describe": {"output": {"shape": "DescribeResult"}}, "List": {"output": {"shape": "ListResult"}}}
    monkeypatch.setattr(r, "load_models", lambda data, clients: {"svc": {"operations": operations, "shapes": shapes}})
    document = {"Name": "svc", "ConditionKeys": [], "Resources": [
        {"Name": kind, "ARNFormats": [f"arn:${{Partition}}:svc:${{Region}}:${{Account}}:{kind}/${{Name}}"],
         "ConditionKeys": keys} for kind, keys in (("definition", ["svc:Type"]),
                                                   ("document", ["svc:Categories", "svc:Type"]))]}
    limited = {"member": "Type", "partitions": ["aws", "aws-cn"]}
    # An answer holding the record is not it, and a listing's entry holding the type alone is not the record of either.
    assert r.resource_keys([document], Path("."), {"svc": ["svc"]}) == {"svc": {
        "definition": {"svc:Type": limited},
        "document": {"svc:Categories": {"member": "CategoryEnum"}, "svc:Type": limited}}}


def test_a_key_its_source_gives_of_another_type_is_read_from_the_record_of_the_resource_of_that_type_its_arn_names(
        monkeypatch, tmp_path):
    source = tmp_path / "keys.json"
    source.write_text(json.dumps({"keys": [
        {"key": "svc:PrimaryRegion", "member": "PrimaryRegion", "holder": "Identity Center instance"},
        {"key": "svc:ApplicationAccount", "member": "ApplicationAccount"}]}), encoding="utf-8")
    monkeypatch.setattr(r, "RECORD_KEY_SOURCES", {"svc": (source, "keys", "member")})
    shapes = {
        "Application": {"type": "structure", "members": {"ApplicationAccount": {"shape": "String"}}},
        "DescribeApplicationResponse": {"type": "structure", "members": {"ApplicationAccount": {"shape": "String"}}},
        "PermissionSet": {"type": "structure", "members": {"Name": {"shape": "String"}}},
        # Two records of an instance: the answer describing one holds every member of the listing's entry, and more.
        "DescribeInstanceResponse": {"type": "structure", "members": {"PrimaryRegion": {"shape": "String"},
                                                                      "PermissionSetsEnabled": {"shape": "Boolean"}}},
        "InstanceMetadata": {"type": "structure", "members": {"PrimaryRegion": {"shape": "String"}}},
        "Boolean": {"type": "boolean"},
        "ListInstancesResponse": {"type": "structure", "members": {"Instances": {"shape": "Instances"}}},
        "Instances": {"type": "list", "member": {"shape": "InstanceMetadata"}},
        "String": {"type": "string"}}
    operations = {"DescribeInstance": {"output": {"shape": "DescribeInstanceResponse"}},
                  "ListInstances": {"output": {"shape": "ListInstancesResponse"}},
                  "DescribeApplication": {"output": {"shape": "DescribeApplicationResponse"}}}
    monkeypatch.setattr(r, "load_models", lambda data, clients: {"svc": {"operations": operations, "shapes": shapes}})
    instance = "arn:${Partition}:svc:::instance/${InstanceId}"
    formats = {"Instance": instance,
               "Application": "arn:${Partition}:svc::${Account}:application/${InstanceId}/${ApplicationId}",
               "PermissionSet": "arn:${Partition}:svc:::permissionSet/${InstanceId}/${PermissionSetId}",
               "TrustedTokenIssuer": "arn:${Partition}:svc::${AccountId}:trustedTokenIssuer/${InstanceId}/${Id}"}
    listed = {"Instance": ["svc:PrimaryRegion"], "Application": ["svc:ApplicationAccount", "svc:PrimaryRegion"],
              "PermissionSet": ["svc:PrimaryRegion"], "TrustedTokenIssuer": ["svc:PrimaryRegion"]}
    document = {"Name": "svc", "ConditionKeys": [], "Resources": [
        {"Name": kind, "ARNFormats": [arn], "ConditionKeys": listed[kind]} for kind, arn in formats.items()]}
    held = {"member": "PrimaryRegion", "of": {"type": "Instance", "arn": instance}}
    # The type the words name reads its own record; every other type the key is listed on, whose ARN names an instance,
    # the instance's, even one with no record of its own (a trusted token issuer) or whose record lacks the member.
    assert r.resource_keys([document], Path("."), {"svc": ["svc"]}) == {"svc": {
        "Application": {"svc:ApplicationAccount": {"member": "ApplicationAccount"}, "svc:PrimaryRegion": held},
        "Instance": {"svc:PrimaryRegion": {"member": "PrimaryRegion"}},
        "PermissionSet": {"svc:PrimaryRegion": held}, "TrustedTokenIssuer": {"svc:PrimaryRegion": held}}}
    # A type whose ARN names no instance, words naming no type, instance records each holding a member the other lacks,
    # and instance records holding the member as two shapes, are refused rather than the key read from another record.
    lone = {**document, "Resources": [*document["Resources"], {
        "Name": "Account", "ARNFormats": ["arn:${Partition}:svc:::account/${AccountId}"],
        "ConditionKeys": ["svc:PrimaryRegion"]}]}
    with pytest.raises(ValueError, match="a Instance, whose format has a variable svc's Account lacks"):
        r.resource_keys([lone], Path("."), {"svc": ["svc"]})
    monkeypatch.setitem(shapes, "InstanceMetadata", {"type": "structure", "members": {
        "PrimaryRegion": {"shape": "String"}, "Status": {"shape": "String"}}})
    with pytest.raises(ValueError, match="no one record of svc's Instance holding PrimaryRegion"):
        r.resource_keys([document], Path("."), {"svc": ["svc"]})
    monkeypatch.setitem(shapes, "InstanceMetadata", {"type": "structure", "members": {
        "PrimaryRegion": {"shape": "RegionName"}}})
    monkeypatch.setitem(shapes, "RegionName", {"type": "string"})
    with pytest.raises(ValueError, match="no one record of svc's Instance holding PrimaryRegion"):
        r.resource_keys([document], Path("."), {"svc": ["svc"]})
    source.write_text(json.dumps({"keys": [
        {"key": "svc:PrimaryRegion", "member": "PrimaryRegion", "holder": "directory"}]}), encoding="utf-8")
    with pytest.raises(ValueError, match="of the directory, which names no type of svc, not one"):
        r.resource_keys([document], Path("."), {"svc": ["svc"]})


@pytest.mark.parametrize("holder, valid", [
    ({"type": "Instance", "arn": "arn:${Partition}:svc:::instance/${InstanceId}"}, True),
    ({"type": "Instance", "arn": "arn:${Partition}:svc:::instance/${Id}"}, False),
    ({"type": "Application", "arn": "arn:${Partition}:svc::${Account}:application/${InstanceId}/${ApplicationId}"},
     False),
    ({"type": "Account", "arn": "arn:${Partition}:svc:::account/${AccountId}"}, False),
    ({"type": "Instance"}, False), ("Instance", False)])
def test_a_resource_keys_holder_is_another_type_whose_variables_its_own_format_has(holder, valid):
    formats = {"Instance": "arn:${Partition}:svc:::instance/${InstanceId}",
               "Application": "arn:${Partition}:svc::${Account}:application/${InstanceId}/${ApplicationId}",
               "Account": "arn:${Partition}:svc:::account/${AccountId}"}
    assert r._valid_holder({"member": "PrimaryRegion", "of": holder}, "Application", formats) is valid
    assert not r._valid_holder({"member": "PrimaryRegion", "of": holder, "arn": "Instance"}, "Application", formats)


def test_the_vendored_table_reads_an_identity_center_instances_primary_region_on_every_type_in_it():
    table = json.loads(r.OUTPUT.read_text(encoding="utf-8"))
    instance = "arn:${Partition}:sso:::instance/${InstanceId}"
    held = {"member": "PrimaryRegion", "of": {"type": "Instance", "arn": instance}}
    assert table["resourceKeys"]["sso"] == {
        "Application": {"sso:ApplicationAccount": {"member": "ApplicationAccount"}, "sso:PrimaryRegion": held},
        "Instance": {"sso:PrimaryRegion": {"member": "PrimaryRegion"}},
        "PermissionSet": {"sso:PrimaryRegion": held}, "TrustedTokenIssuer": {"sso:PrimaryRegion": held}}


def test_a_key_naming_a_tag_the_service_supplies_gives_its_type_the_prefix(monkeypatch, tmp_path):
    source = tmp_path / "tags.json"
    source.write_text(json.dumps({"session": {"tags": [
        {"key": "svc:resourceTag/aws:svc:by", "tag": "aws:svc:by"}]}}), encoding="utf-8")
    monkeypatch.setattr(r, "SUPPLIED_TAG_SOURCES", {"svc": (source, ("session", "tags"))})
    documents = [{"Name": "svc", "Resources": [
        {"Name": "session", "ConditionKeys": ["svc:resourceTag/aws:svc:by"]},
        {"Name": "other", "ConditionKeys": ["svc:resourceTag/aws:svc:unknown"]}]}]
    formats = {"svc": {kind: f"arn:${{Partition}}:svc:${{Region}}:${{Account}}:{kind}/${{Id}}"
                       for kind in ("session", "other")}}
    assert r.resource_tag_keys(documents, formats) == {"svc": {"session": ["svc:resourceTag/"]}}
    monkeypatch.setattr(r, "SUPPLIED_TAG_SOURCES", {})
    assert r.resource_tag_keys(documents, formats) == {}


@pytest.mark.parametrize("partitions, valid", [
    (["aws", "aws-us-gov"], True), ([], False), ("aws", False), (["aws", "aws"], False), (["AWS"], False)])
def test_a_keys_partitions_are_partition_names_each_once(partitions, valid):
    assert r._valid_partitions(partitions) is valid


def test_the_vendored_table_reads_a_documents_type_and_a_sessions_tags():
    table = json.loads(r.OUTPUT.read_text(encoding="utf-8"))
    kind = {"member": "DocumentType", "partitions": ["aws", "aws-cn", "aws-us-gov"]}
    assert table["resourceKeys"]["ssm"] == {
        "automation-definition": {"ssm:DocumentType": kind},
        "document": {"ssm:DocumentCategories": {"member": "CategoryEnum"}, "ssm:DocumentType": kind}}
    assert table["resourceTagKeys"]["ssm"]["session"] == ["ssm:resourceTag/"]


def test_a_key_of_what_is_associated_with_a_resource_reads_the_list_an_operation_answers_for_it(monkeypatch,
                                                                                                    tmp_path):
    properties = tmp_path / "properties.json"
    properties.write_text(json.dumps({
        "properties": [{"key": "svc:KeySpec", "property": "KeySpec", "policyType": "Key policies and IAM policies"},
                       {"key": "svc:MultiRegionKeyType", "property": "MultiRegionKeyType"}],
        "associations": [{"key": "svc:ResourceAliases", "plural": "aliases", "kind": "alias", "held": "name",
                          "policyType": "IAM policies only"}]}), encoding="utf-8")
    monkeypatch.setattr(r, "RECORD_KEY_SOURCES", {"svc": (properties, "properties", "property")})
    monkeypatch.setattr(r, "ASSOCIATION_KEY_SOURCES", {"svc": (properties, "associations")})
    listing = "<p>Lists only aliases that are associated with the specified KMS key. Enter a KMS key.</p>"
    shapes = {
        "DescribeKeyResponse": {"type": "structure", "members": {"KeyMetadata": {"shape": "KeyMetadata"}}},
        "KeyMetadata": {"type": "structure", "members": {
            "KeySpec": {"shape": "String"}, "MultiRegionConfiguration": {"shape": "MultiRegionConfiguration"}}},
        "MultiRegionConfiguration": {"type": "structure", "members": {"MultiRegionKeyType": {"shape": "String"}}},
        "ListAliasesRequest": {"type": "structure", "members": {
            "KeyId": {"shape": "String", "documentation": listing}, "Limit": {"shape": "Integer"}}},
        "ListAliasesResponse": {"type": "structure", "members": {
            "Aliases": {"shape": "AliasList"}, "NextMarker": {"shape": "String"}}},
        "AliasList": {"type": "list", "member": {"shape": "AliasListEntry"}},
        "AliasListEntry": {"type": "structure", "members": {
            "AliasName": {"shape": "String"}, "AliasArn": {"shape": "String"}, "TargetKeyId": {"shape": "String"}}},
        # Another listing of aliases, for no one key, is not the key's.
        "ListAllAliasesRequest": {"type": "structure", "members": {
            "Prefix": {"shape": "String", "documentation": "<p>Lists only aliases that begin with the prefix.</p>"}}},
        "String": {"type": "string"}, "Integer": {"type": "integer"}}
    operations = {"DescribeKey": {"output": {"shape": "DescribeKeyResponse"}},
                  "ListAliases": {"input": {"shape": "ListAliasesRequest"}, "output": {"shape": "ListAliasesResponse"}},
                  "ListAllAliases": {"input": {"shape": "ListAllAliasesRequest"},
                                     "output": {"shape": "ListAliasesResponse"}}}
    monkeypatch.setattr(r, "load_models", lambda data, clients: {"svc": {"operations": operations, "shapes": shapes}})
    document = {"Name": "svc", "ConditionKeys": [], "Resources": [
        {"Name": "key", "ARNFormats": ["arn:${Partition}:svc:${Region}:${Account}:key/${KeyId}"],
         "ConditionKeys": ["aws:ResourceTag/${TagKey}", "svc:KeySpec", "svc:MultiRegionKeyType",
                           "svc:ResourceAliases"]}]}
    held = {"svc:KeySpec": {"member": "KeySpec"},
            "svc:MultiRegionKeyType": {"member": "MultiRegionConfiguration.MultiRegionKeyType"}}
    # The key holds the member named as the kind and what of each it holds, of the entries of the list answered for
    # the resource, beside the keys its record holds; one its source gives "IAM policies only" is marked as read by
    # identity policies alone, and one read by both policies, or given no policy type, is not.
    assert r.resource_keys([document], Path("."), {"svc": ["svc"]}) == {"svc": {"key": {
        **held, "svc:ResourceAliases": {"member": "Aliases.AliasName", "identityPoliciesOnly": True}}}}
    # A namespace not granted, or a type not listing the key, has no such key.
    monkeypatch.setattr(r, "ASSOCIATION_KEY_SOURCES", {})
    assert r.resource_keys([document], Path("."), {"svc": ["svc"]}) == {"svc": {"key": held}}
    monkeypatch.setattr(r, "ASSOCIATION_KEY_SOURCES", {"svc": (properties, "associations")})
    listed = dict(document, Resources=[dict(document["Resources"][0],
                                            ConditionKeys=["svc:KeySpec", "svc:MultiRegionKeyType"])])
    assert r.resource_keys([listed], Path("."), {"svc": ["svc"]}) == {"svc": {"key": held}}
    # No listing documented as being of the resource's, or two, is refused rather than the key dropped.
    reworded = {**shapes, "ListAliasesRequest": {"type": "structure", "members": {
        "KeyId": {"shape": "String", "documentation": "<p>Lists aliases of a KMS key.</p>"}}}}
    monkeypatch.setattr(r, "load_models", lambda data, clients: {"svc": {"operations": operations,
                                                                         "shapes": reworded}})
    with pytest.raises(ValueError, match="answers no list for a request of only what is associated with the "
                                         "specified resource of a type svc lists svc:ResourceAliases on, which "
                                         "properties.json names"):
        r.resource_keys([document], Path("."), {"svc": ["svc"]})
    # A policy type naming neither both policies nor identity policies alone is refused.
    for entries, reworded_type in (("associations", "Key policies only"), ("properties", "Some policies")):
        changed = json.loads(properties.read_text(encoding="utf-8"))
        changed[entries][0]["policyType"] = reworded_type
        properties.write_text(json.dumps(changed), encoding="utf-8")
        monkeypatch.setattr(r, "load_models", lambda data, clients: {"svc": {"operations": operations,
                                                                             "shapes": shapes}})
        with pytest.raises(ValueError, match=f"the policy type '{reworded_type}', which names neither"):
            r.resource_keys([document], Path("."), {"svc": ["svc"]})
        changed[entries][0]["policyType"] = ("IAM policies only" if entries == "associations"
                                             else "Key policies and IAM policies")
        properties.write_text(json.dumps(changed), encoding="utf-8")
    doubled = {**operations, "ListKeyAliases": operations["ListAliases"]}
    monkeypatch.setattr(r, "load_models", lambda data, clients: {"svc": {"operations": doubled, "shapes": shapes}})
    with pytest.raises(ValueError, match="answers 2 lists of AliasName"):
        r.resource_keys([document], Path("."), {"svc": ["svc"]})


def test_a_key_of_what_is_associated_with_a_resource_is_held_by_the_type_its_listing_names(monkeypatch, tmp_path):
    source = tmp_path / "associations.json"
    source.write_text(json.dumps({"associations": [
        {"key": "svc:ResourceAliases", "plural": "aliases", "kind": "alias", "held": "name"}]}), encoding="utf-8")
    # A namespace with no record source of its own.
    monkeypatch.setattr(r, "RECORD_KEY_SOURCES", {})
    monkeypatch.setattr(r, "ASSOCIATION_KEY_SOURCES", {"svc": (source, "associations")})
    listing = "<p>The <code>keyARN</code> for which you want to list all aliases.</p>"
    shapes = {
        "ListAliasesInput": {"type": "structure", "members": {
            "KeyArn": {"shape": "String", "documentation": listing}, "NextToken": {"shape": "String"}}},
        "ListAliasesOutput": {"type": "structure", "members": {
            "Aliases": {"shape": "Aliases"}, "NextToken": {"shape": "String"}}},
        "Aliases": {"type": "list", "member": {"shape": "Alias"}},
        "Alias": {"type": "structure", "members": {"AliasName": {"shape": "String"}, "KeyArn": {"shape": "String"}}},
        "Key": {"type": "structure", "members": {"KeyArn": {"shape": "String"}, "KeyState": {"shape": "String"}}},
        "String": {"type": "string"}}
    operations = {"ListAliases": {"input": {"shape": "ListAliasesInput"}, "output": {"shape": "ListAliasesOutput"}}}
    monkeypatch.setattr(r, "load_models", lambda data, clients: {"svc": {"operations": operations, "shapes": shapes}})
    document = {"Name": "svc", "ConditionKeys": [], "Resources": [
        {"Name": "alias", "ARNFormats": ["arn:${Partition}:svc:${Region}:${Account}:alias/${Alias}"],
         "ConditionKeys": ["svc:ResourceAliases"]},
        {"Name": "key", "ARNFormats": ["arn:${Partition}:svc:${Region}:${Account}:key/${KeyId}"],
         "ConditionKeys": ["aws:ResourceTag/${TagKey}", "svc:KeyState", "svc:ResourceAliases"]}]}
    # The key holds the names of the aliases listed for it beside the key its shape names a member of; the alias, which
    # the listing names nothing of, holds none.
    assert r.resource_keys([document], Path("."), {"svc": ["svc"]}) == {"svc": {"key": {
        "svc:KeyState": {"member": "KeyState"}, "svc:ResourceAliases": {"member": "Aliases.AliasName"}}}}
    # A key its shape names a member of and its listing gives too is read two ways, which is refused.
    named = {**shapes, "Key": {"type": "structure", "members": {"ResourceAliases": {"shape": "String"}}}}
    monkeypatch.setattr(r, "load_models", lambda data, clients: {"svc": {"operations": operations, "shapes": named}})
    with pytest.raises(ValueError, match="svc:ResourceAliases on svc's key is read as .* and as .*, not one way"):
        r.resource_keys([document], Path("."), {"svc": ["svc"]})
    # A listing whose member names no type the key is listed on gives no type the key, which is refused.
    named = {**shapes, "ListAliasesInput": {"type": "structure", "members": {
        "TargetArn": {"shape": "String", "documentation": listing}}}}
    monkeypatch.setattr(r, "load_models", lambda data, clients: {"svc": {"operations": operations, "shapes": named}})
    with pytest.raises(ValueError, match="answers no list .* of a type svc lists svc:ResourceAliases on"):
        r.resource_keys([document], Path("."), {"svc": ["svc"]})


def test_the_vendored_table_reads_the_aliases_of_a_payment_cryptography_key():
    table = json.loads(r.OUTPUT.read_text(encoding="utf-8"))
    # Payment Cryptography's alias, whose ARN names no key, holds no such key.
    assert table["resourceKeys"]["payment-cryptography"] == {
        "key": {"payment-cryptography:ResourceAliases": {"member": "Aliases.AliasName"}}}
    assert table["resourceKeys"]["kms"]["key"]["kms:ResourceAliases"] == {
        "member": "Aliases.AliasName", "identityPoliciesOnly": True}


def test_a_resource_tag_key_its_abac_source_gives_identity_policies_alone_is_read_by_them_alone(monkeypatch, tmp_path):
    source = tmp_path / "abac.json"
    rows = [{"key": "aws:RequestTag/tag-key", "policyType": "Key policy and IAM policies",
             "operations": ["TagResource", "UntagResource"]},
            {"key": "aws:ResourceTag", "policyType": "IAM policy only", "operations": ["Key resource operations"]},
            {"key": "aws:TagKeys", "policyType": "Key policy and IAM policies", "operations": ["TagResource"]}]

    def given(row: dict) -> dict:
        source.write_text(json.dumps({"abac": [rows[0], row, rows[2]]}), encoding="utf-8")
        return r.identity_policy_tag_keys({"svc": {"alias": ["svc:AliasTag/"], "key": ["aws:ResourceTag/"]},
                                           "other": {"thing": ["aws:ResourceTag/"]}})

    monkeypatch.setattr(r, "ABAC_KEY_SOURCES", {"svc": (source, "abac", "Key resource operations")})
    # The key's stored tags are read by identity policies alone; a type without them, or a namespace with no source,
    # has none, and a row of the request's tags names no stored tag.
    assert given(rows[1]) == {"svc": {"key": ["aws:ResourceTag/"]}}
    # Read by both policies, they are read as any other.
    assert given(dict(rows[1], policyType="Key policy and IAM policies")) == {}
    # On other operations, or of another policy type, the row is refused rather than read.
    with pytest.raises(ValueError, match=r"gives aws:ResourceTag on \['TagResource'\], not on 'Key resource "
                                         r"operations'"):
        given(dict(rows[1], operations=["TagResource"]))
    with pytest.raises(ValueError, match="the policy type 'Key policy only', which names neither"):
        given(dict(rows[1], policyType="Key policy only"))


def test_the_identity_policy_tag_keys_are_those_of_the_resource_tag_keys_its_abac_sources_give():
    table = json.loads(r.OUTPUT.read_text(encoding="utf-8"))
    problem = ("identityPolicyTagKeys is not stored-tag prefixes of the resourceTagKeys of namespaces with an ABAC "
               "key source")
    assert table["identityPolicyTagKeys"] == {"kms": {"key": ["aws:ResourceTag/"]}}
    assert problem not in r.validate(table)
    for wrong in ({"kms": {"key": ["kms:ResourceTag/"]}}, {"kms": {"alias": ["aws:ResourceTag/"]}},
                  {"s3": {"bucket": ["aws:ResourceTag/"]}}, {"kms": {"key": []}}, {"kms": {}}, []):
        changed = json.loads(json.dumps(table))
        changed["identityPolicyTagKeys"] = wrong
        assert problem in r.validate(changed), wrong


def test_a_principal_page_s_member_is_read_where_the_request_holds_its_data_type_s_shape(monkeypatch, tmp_path):
    source = tmp_path / "principals.json"
    entry = {"type": "access-entry", "shape": "AccessEntry", "member": "principalArn",
             "sentence": "An access entry includes the Amazon Resource Name (ARN) of one, and only one, existing IAM "
                         "principal. An IAM principal can't be included in more than one access entry."}
    source.write_text(json.dumps({"entries": [entry]}), encoding="utf-8")
    monkeypatch.setattr(r, "PRINCIPAL_SOURCES", {"svc": source})
    monkeypatch.setattr(r, "PRINCIPAL_FETCHERS", {"svc": r.fetch_eks_access_entry_principals})
    shapes = {"AccessEntry": {"type": "structure", "members": {"principalArn": {"shape": "PrincipalArn"}}},
              "PrincipalArn": {"type": "string"}, "Other": {"type": "string"},
              "DescribeRequest": {"type": "structure", "members": {"principalArn": {"shape": "PrincipalArn"}}},
              "ListRequest": {"type": "structure", "members": {"principalArn": {"shape": "Other"}}}}
    models = {"svc": {"shapes": shapes, "operations": {"Describe": {"input": {"shape": "DescribeRequest"}},
                                                       "List": {"input": {"shape": "ListRequest"}}}}}
    assert r.principal_entries(models, "svc:Describe") == [entry]
    assert r.principal_entries(models, "svc:List") == []
    assert r.principal_entries(models, "other:Describe") == []
    source.write_text(json.dumps({"entries": [{**entry, "sentence": "An access entry includes a principal."}]}),
                      encoding="utf-8")
    with pytest.raises(ValueError, match="no longer gives a resource one principal's ARN"):
        r.principal_entries(models, "svc:Describe")
    source.write_text(json.dumps({"entries": [{**entry, "member": "principalIdentifier"}]}), encoding="utf-8")
    with pytest.raises(ValueError, match="holds no principalIdentifier"):
        r.principal_entries(models, "svc:Describe")


def test_the_vendored_table_finds_eks_access_entries_by_cluster_and_principal_and_reads_their_keys():
    table = json.loads(r.OUTPUT.read_text(encoding="utf-8"))
    found = {"type": "access-entry", "fill": {"ClusterName": "clusterName"}, "find": ["clusterName", "principalArn"],
             "apis": ["rest-json/2017-11-01"]}
    for operation in ("AssociateAccessPolicy", "DeleteAccessEntry", "DescribeAccessEntry",
                      "ListAssociatedAccessPolicies", "UpdateAccessEntry"):
        assert table["operations"][f"eks:{operation}"]["resources"] == [found], operation
    assert table["operations"]["eks:DisassociateAccessPolicy"]["resources"] == [
        {"types": ["access-entry"], "arn": "policyArn", "apis": ["rest-json/2017-11-01"]}, found]
    assert table["resourceKeys"]["eks"] == {"access-entry": {
        "eks:accessEntryType": {"member": "type"}, "eks:clusterName": {"member": "clusterName"},
        "eks:kubernetesGroups": {"member": "kubernetesGroups"}, "eks:principalArn": {"member": "principalArn"},
        "eks:username": {"member": "username"}}}


PEERING_SHAPES = {
    "VpcPeeringConnection": {"type": "structure", "members": {
        "AccepterVpcInfo": {"shape": "VpcInfo", "locationName": "accepterVpcInfo"},
        "RequesterVpcInfo": {"shape": "VpcInfo", "locationName": "requesterVpcInfo"},
        "VpcPeeringConnectionId": {"shape": "String", "locationName": "vpcPeeringConnectionId"}}},
    "VpcInfo": {"type": "structure", "members": {
        "CidrBlock": {"shape": "String", "locationName": "cidrBlock"},
        "OwnerId": {"shape": "String", "locationName": "ownerId",
                    "documentation": "<p>The ID of the Amazon Web Services account that owns the VPC.</p>"},
        "Region": {"shape": "String", "locationName": "region",
                   "documentation": "<p>The Region in which the VPC is located.</p>"},
        "VpcId": {"shape": "String", "locationName": "vpcId"}}},
    "String": {"type": "string"}}
PEERING_DOCUMENT = {"Name": "ec2", "ConditionKeys": [
    {"Name": "ec2:AccepterVpc", "Types": ["ARN"]}, {"Name": "ec2:RequesterVpc", "Types": ["ARN"]},
    {"Name": "ec2:VpcPeeringConnectionID", "Types": ["String"]}],
    "Resources": [
        {"Name": "vpc-peering-connection",
         "ARNFormats": ["arn:${Partition}:ec2:${Region}:${Account}:vpc-peering-connection/${VpcPeeringConnectionId}"],
         "ConditionKeys": ["aws:ResourceTag/${TagKey}", "ec2:AccepterVpc", "ec2:RequesterVpc",
                           "ec2:VpcPeeringConnectionID"]},
        {"Name": "vpc", "ARNFormats": ["arn:${Partition}:ec2:${Region}:${Account}:vpc/${VpcId}"],
         "ConditionKeys": []}],
    "Actions": [{"Name": "CreateVpcPeeringConnection", "Resources": [
        {"Name": "vpc", "ConditionKeys": []},
        {"Name": "vpc-peering-connection", "ConditionKeys": ["ec2:AccepterVpc", "ec2:RequesterVpc"]}]}]}
PEERING_FILL = {"Account": "OwnerId", "Region": "Region", "VpcId": "VpcId"}


def test_structure_keys_fill_another_types_arn_from_the_structure_the_key_begins(monkeypatch):
    import copy

    monkeypatch.setattr(r, "load_models", lambda data, clients: {"ec2": {"shapes": PEERING_SHAPES}})
    # An ARN key named as another type with a word before it reads the structure member beginning with its name,
    # whose members fill that type's ARN: by name, the Region, and the member documented as an account's id.
    assert r.resource_keys([PEERING_DOCUMENT], Path("."), {"ec2": ["ec2"]}) == {"ec2": {"vpc-peering-connection": {
        "ec2:AccepterVpc": {"member": "AccepterVpcInfo", "arn": "vpc", "fill": PEERING_FILL},
        "ec2:RequesterVpc": {"member": "RequesterVpcInfo", "arn": "vpc", "fill": PEERING_FILL},
        "ec2:VpcPeeringConnectionID": {"member": "VpcPeeringConnectionId"}}}}
    # A structure no member of which is documented as an account's id fills no ARN, and the key is left out.
    undocumented = copy.deepcopy(PEERING_SHAPES)
    del undocumented["VpcInfo"]["members"]["OwnerId"]["documentation"]
    monkeypatch.setattr(r, "load_models", lambda data, clients: {"ec2": {"shapes": undocumented}})
    assert r.resource_keys([PEERING_DOCUMENT], Path("."), {"ec2": ["ec2"]}) == {"ec2": {"vpc-peering-connection": {
        "ec2:VpcPeeringConnectionID": {"member": "VpcPeeringConnectionId"}}}}


VOLUME_ROWS = [
    {"key": "ec2:VolumeSize", "describes": "size of the volume, in GiB"},
    {"key": "ec2:VolumeThroughput", "describes": "throughput of the volume, in MiBps"},
    {"key": "ec2:VolumeIops", "describes": "number of input/output operations per second (IOPS) provisioned for the "
                                           "volume"},
    {"key": "ec2:SnapshotSize", "describes": "size of the snapshot"},
    {"key": "ec2:VolumeAge", "describes": "age of the volume"},
    {"key": "ec2:VolumeCount", "describes": "number of reads of the volume"},
    {"key": "ec2:PlacementGroupStrategy", "values": ["cluster", "spread", "partition"]},
    {"key": "ec2:Tenancy", "values": ["default", "dedicated", "host"]},
    {"key": "ec2:MetadataHttpTokens", "values": ["optional", "required"]}]


def with_documentation(text: str, shape: str = "Integer") -> dict:
    return {"shape": shape, "documentation": f"<p>{text}</p>"}


def test_a_key_whose_row_says_what_it_holds_reads_the_member_documented_as_that(monkeypatch, tmp_path):
    model = {"shapes": {
        "Volume": {"type": "structure", "members": {
            "Size": with_documentation("The size of the volume, in GiBs."),
            "Throughput": with_documentation("The throughput that the volume supports, in MiB/s."),
            "Iops": with_documentation("The number of I/O operations per second (IOPS). For gp3, it is provisioned."),
            "ReadCount": with_documentation("The number of reads."),
            "AgeDays": with_documentation("The age of the volume."),
            "AgeHours": with_documentation("The age of the volume, in hours."),
            "Attachments": with_documentation("The size of the volume.", "List"),
            "VolumeType": {"shape": "String"}}},
        "Integer": {"type": "integer"}, "String": {"type": "string"},
        "List": {"type": "list", "member": {"shape": "String"}}}}
    monkeypatch.setattr(r, "load_models", lambda data, clients: {"ec2": model})
    rows = tmp_path / "ec2-condition-keys.json"
    rows.write_text(json.dumps({"keys": VOLUME_ROWS}), encoding="utf-8")
    monkeypatch.setattr(r, "ROW_KEY_SOURCES", (rows,))
    keys = ["ec2:VolumeSize", "ec2:VolumeThroughput", "ec2:VolumeIops", "ec2:SnapshotSize", "ec2:VolumeAge",
            "ec2:VolumeCount", "ec2:VolumeType", "ec2:VolumeAttachments"]
    arn = "arn:${Partition}:ec2:${Region}:${Account}:volume/${Id}"
    document = {"Name": "ec2", "ConditionKeys": [{"Name": key, "Types": ["Numeric"]} for key in keys],
                "Resources": [{"Name": "volume", "ARNFormats": [arn], "ConditionKeys": keys}]}
    # The member documented with the row's head, of the type (`Size`, past its unit), of nothing (`Throughput`), or of
    # what the row's is of by the abbreviation both give it (`Iops`). A list documented as the same (`Attachments`) is
    # no second match for `ec2:VolumeSize`. A row of another type (`ec2:SnapshotSize`), one two members are documented
    # as (`ec2:VolumeAge`), one whose head's member is of something else (`ec2:VolumeCount`, "the number of reads"), and
    # a key with no row (`ec2:VolumeAttachments`) are left out.
    assert r.resource_keys([document], Path("."), {"ec2": ["ec2"]}) == {"ec2": {"volume": {
        "ec2:VolumeIops": {"member": "Iops"}, "ec2:VolumeSize": {"member": "Size"},
        "ec2:VolumeThroughput": {"member": "Throughput"}, "ec2:VolumeType": {"member": "VolumeType"}}}}


def test_a_key_whose_row_gives_its_values_reads_the_member_whose_enum_holds_them(monkeypatch, tmp_path):
    model = {"shapes": {
        "PlacementGroup": {"type": "structure", "members": {
            "Strategy": {"shape": "PlacementStrategy"}, "SpreadLevel": {"shape": "SpreadLevel"}}},
        "Vpc": {"type": "structure", "members": {
            "InstanceTenancy": {"shape": "Tenancy"}, "DefaultTenancy": {"shape": "Tenancy"}}},
        "Instance": {"type": "structure", "members": {"MetadataOptions": {"shape": "MetadataOptions"}}},
        "Fleet": {"type": "structure", "members": {
            "Tokens": {"shape": "HttpTokensState"}, "Options": {"shape": "MetadataOptions"}}},
        "MetadataOptions": {"type": "structure", "members": {
            "HttpTokens": {"shape": "HttpTokensState"}, "HttpEndpoint": {"shape": "EndpointState"}}},
        "PlacementStrategy": {"type": "string", "enum": ["cluster", "spread", "partition"]},
        "SpreadLevel": {"type": "string", "enum": ["host", "rack"]},
        "Tenancy": {"type": "string", "enum": ["default", "dedicated", "host"]},
        "HttpTokensState": {"type": "string", "enum": ["optional", "required"]},
        "EndpointState": {"type": "string", "enum": ["disabled", "enabled"]}}}
    monkeypatch.setattr(r, "load_models", lambda data, clients: {"ec2": model})
    rows = tmp_path / "ec2-condition-keys.json"
    rows.write_text(json.dumps({"keys": VOLUME_ROWS}), encoding="utf-8")
    monkeypatch.setattr(r, "ROW_KEY_SOURCES", (rows,))
    keys = ["ec2:PlacementGroupStrategy", "ec2:Tenancy", "ec2:MetadataHttpTokens"]
    document = {"Name": "ec2", "ConditionKeys": [{"Name": key, "Types": ["String"]} for key in keys], "Resources": [
        {"Name": kind, "ARNFormats": [f"arn:${{Partition}}:ec2:${{Region}}:${{Account}}:{kind}/${{Id}}"],
         "ConditionKeys": keys} for kind in ("placement-group", "vpc", "instance", "fleet")]}
    # The one member, or field of a structure the shape holds (an instance's `MetadataOptions.HttpTokens`), whose enum
    # holds every value; two such members (a VPC's), or a member and a field (a fleet's), name none.
    assert r.resource_keys([document], Path("."), {"ec2": ["ec2"]}) == {"ec2": {
        "instance": {"ec2:MetadataHttpTokens": {"member": "MetadataOptions.HttpTokens"}},
        "placement-group": {"ec2:PlacementGroupStrategy": {"member": "Strategy"}}}}


def test_a_ram_key_of_a_thing_with_the_specified_name_reads_the_member_documented_as_its_name(monkeypatch, tmp_path):
    model = {"shapes": {
        "ResourceShare": {"type": "structure", "members": {
            "name": with_documentation("The name of the resource share.", "String"),
            "owningAccountId": with_documentation("The ID of the account that owns the resource share.", "String")}},
        "String": {"type": "string"}}}
    monkeypatch.setattr(r, "load_models", lambda data, clients: {"ram": model})
    monkeypatch.setattr(r, "RECORD_KEY_SOURCES", {})
    rows = tmp_path / "ram-condition-keys.json"
    rows.write_text(json.dumps({"keys": [{"key": "ram:ResourceShareName", "thing": "resource share",
                                          "specified": "name"}]}), encoding="utf-8")
    monkeypatch.setattr(r, "ROW_KEY_SOURCES", (rows,))
    document = {"Name": "ram", "ConditionKeys": [], "Resources": [
        {"Name": "resource-share", "ARNFormats": ["arn:${Partition}:ram:${Region}:${Account}:resource-share/${Id}"],
         "ConditionKeys": ["ram:ResourceShareName"]}]}
    assert r.resource_keys([document], Path("."), {"ram": ["ram"]}) == {"ram": {"resource-share": {
        "ram:ResourceShareName": {"member": "name"}}}}


def test_the_vendored_table_reads_the_keys_the_rows_say_what_they_hold():
    keys = json.loads(r.OUTPUT.read_text(encoding="utf-8"))["resourceKeys"]
    assert keys["ec2"]["volume"]["ec2:VolumeSize"] == {"member": "Size"}
    assert keys["ec2"]["volume"]["ec2:VolumeIops"] == {"member": "Iops"}
    assert keys["ec2"]["volume"]["ec2:VolumeThroughput"] == {"member": "Throughput"}
    assert keys["ec2"]["placement-group"]["ec2:PlacementGroupStrategy"] == {"member": "Strategy"}
    assert keys["ec2"]["instance"]["ec2:MetadataHttpTokens"] == {"member": "MetadataOptions.HttpTokens"}
    assert keys["ec2"]["reserved-instances"]["ec2:ReservedInstancesOfferingType"] == {"member": "OfferingType"}
    assert keys["ec2"]["vpc"]["ec2:Tenancy"] == {"member": "InstanceTenancy"}
    assert keys["ec2"]["security-group"]["ec2:SecurityGroupID"] == {"member": "GroupId"}
    assert keys["ram"]["resource-share"]["ram:ResourceShareName"] == {"member": "name"}


IMAGE_SHAPES = {
    "Image": {"type": "structure", "members": {
        "ImageId": {"shape": "String"},
        "OwnerId": {"shape": "String", "documentation": "<p>The ID of the Amazon Web Services account that owns the "
                                                        "image.</p>"},
        "ImageOwnerAlias": {"shape": "String", "documentation": "<p>The owner alias (<code>amazon</code> | "
                                                                "<code>aws-backup-vault</code> | "
                                                                "<code>aws-marketplace</code>).</p>"},
        "Description": {"shape": "String", "documentation": "<p>The description of the AMI.</p>"}}},
    "String": {"type": "string"}}
IMAGE_DOCUMENT = {"Name": "ec2", "ConditionKeys": [
    {"Name": "ec2:Owner", "Types": ["String"]}, {"Name": "ec2:ImageID", "Types": ["String"]}],
    "Resources": [{"Name": "image", "ARNFormats": ["arn:${Partition}:ec2:${Region}::image/${ImageId}"],
                   "ConditionKeys": ["ec2:ImageID", "ec2:Owner"]}]}


def test_a_key_holding_an_alias_or_an_account_reads_the_member_documented_as_holding_the_alias(monkeypatch, tmp_path):
    import copy

    rows = tmp_path / "ec2-condition-keys.json"
    rows.write_text(json.dumps({"keys": [
        {"key": "ec2:Owner", "aliases": ["amazon", "aws-marketplace"], "row": "Filters access by the owner of the "
                                                                              "resource (amazon, aws-marketplace, or "
                                                                              "an AWS account ID)"}]}))
    monkeypatch.setattr(r, "ALIAS_KEY_SOURCES", {"ec2": rows})
    monkeypatch.setattr(r, "load_models", lambda data, clients: {"ec2": {"shapes": IMAGE_SHAPES}})
    # The vendored row gives the key's aliases; the one member documented as holding one of them is read first.
    assert r.resource_keys([IMAGE_DOCUMENT], Path("."), {"ec2": ["ec2"]}) == {"ec2": {"image": {
        "ec2:ImageID": {"member": "ImageId"}, "ec2:Owner": {"member": "OwnerId", "alias": "ImageOwnerAlias"}}}}
    # Two members documented as holding one leave the key on its account's member alone.
    twice = copy.deepcopy(IMAGE_SHAPES)
    twice["Image"]["members"]["Description"]["documentation"] = "<p>Set by <code>amazon</code>.</p>"
    monkeypatch.setattr(r, "load_models", lambda data, clients: {"ec2": {"shapes": twice}})
    assert r.resource_keys([IMAGE_DOCUMENT], Path("."), {"ec2": ["ec2"]})["ec2"]["image"]["ec2:Owner"] == {
        "member": "OwnerId"}
    # The row gives the key as the owner of the resource with an AWS account ID among its values, so it is the one
    # member documented as an account's ID; a row giving it as another resource's owner, or a namespace with no such
    # source, reads no member for the key, no member being named as it.
    monkeypatch.setattr(r, "load_models", lambda data, clients: {"ec2": {"shapes": IMAGE_SHAPES}})
    another = ("Filters access by the service owner of the VPC endpoint service (amazon, aws-marketplace, or an AWS "
               "account ID)")
    rows.write_text(json.dumps({"keys": [{"key": "ec2:Owner", "aliases": ["amazon", "aws-marketplace"],
                                          "row": another}]}))
    assert "ec2:Owner" not in r.resource_keys([IMAGE_DOCUMENT], Path("."), {"ec2": ["ec2"]})["ec2"]["image"]
    monkeypatch.setattr(r, "ALIAS_KEY_SOURCES", {})
    assert "ec2:Owner" not in r.resource_keys([IMAGE_DOCUMENT], Path("."), {"ec2": ["ec2"]})["ec2"]["image"]


PARENT_SHAPES = {
    "Volume": {"type": "structure", "members": {"VolumeId": {"shape": "String"}, "SnapshotId": {"shape": "String"}}},
    "Snapshot": {"type": "structure", "members": {"SnapshotId": {"shape": "String"}, "VolumeId": {"shape": "String"}}},
    "String": {"type": "string"}}
PARENT_DOCUMENT = {"Name": "ec2", "ConditionKeys": [
    {"Name": "ec2:ParentSnapshot", "Types": ["ARN"]}, {"Name": "ec2:ParentVolume", "Types": ["ARN"]}],
    "Resources": [
        {"Name": "volume", "ARNFormats": ["arn:${Partition}:ec2:${Region}:${Account}:volume/${VolumeId}"],
         "ConditionKeys": ["ec2:ParentSnapshot", "ec2:ParentVolume"]},
        {"Name": "snapshot", "ARNFormats": ["arn:${Partition}:ec2:${Region}::snapshot/${SnapshotId}"],
         "ConditionKeys": ["ec2:ParentSnapshot", "ec2:ParentVolume"]}]}


def test_an_arn_key_naming_another_type_with_no_structure_reads_that_types_id(monkeypatch):
    monkeypatch.setattr(r, "load_models", lambda data, clients: {"ec2": {"shapes": PARENT_SHAPES}})
    # A volume's parent snapshot is the snapshot its `SnapshotId` names, a snapshot's parent volume the volume its
    # `VolumeId` names; neither type's own id is a parent of it.
    assert r.resource_keys([PARENT_DOCUMENT], Path("."), {"ec2": ["ec2"]}) == {"ec2": {
        "snapshot": {"ec2:ParentVolume": {"member": "VolumeId", "arn": "volume"}},
        "volume": {"ec2:ParentSnapshot": {"member": "SnapshotId", "arn": "snapshot"}}}}


def peering_create_model(request_members):
    shapes = dict(PEERING_SHAPES)
    shapes["CreateRequest"] = {"type": "structure", "members": request_members}
    shapes["CreateResult"] = {"type": "structure", "members": {
        "VpcPeeringConnection": {"shape": "VpcPeeringConnection", "locationName": "vpcPeeringConnection"}}}
    return {"metadata": {"protocol": "ec2"}, "shapes": shapes, "operations": {"CreateVpcPeeringConnection": {
        "input": {"shape": "CreateRequest"}, "output": {"shape": "CreateResult"}}}}


PEERING_REQUEST = {"PeerOwnerId": {"shape": "String", "locationName": "peerOwnerId"},
                   "PeerVpcId": {"shape": "String", "locationName": "peerVpcId"},
                   "VpcId": {"shape": "String", "locationName": "vpcId"},
                   "PeerRegion": {"shape": "String"}}
PEERING_SAMPLE = {"request": {"VpcId": "vpc-1a2b3c4d", "PeerVpcId": "vpc-a1b2c3d4", "PeerOwnerId": "123456789012"},
                  "response": [
                      {"path": ["vpcPeeringConnection", "requesterVpcInfo", "ownerId"], "value": "777788889999"},
                      {"path": ["vpcPeeringConnection", "requesterVpcInfo", "vpcId"], "value": "vpc-1a2b3c4d"},
                      {"path": ["vpcPeeringConnection", "accepterVpcInfo", "ownerId"], "value": "123456789012"},
                      {"path": ["vpcPeeringConnection", "accepterVpcInfo", "vpcId"], "value": "vpc-a1b2c3d4"}]}


def made_keys(monkeypatch, tmp_path, sample, request=PEERING_REQUEST, document=PEERING_DOCUMENT):
    source = tmp_path / "samples.json"
    source.write_text(json.dumps({"namespace": "ec2", "operations": {
        "CreateVpcPeeringConnection": {"page": "https://example.test", "samples": [sample]}}}))
    monkeypatch.setattr(r, "SAMPLE_SOURCES", {"ec2": source})
    monkeypatch.setattr(r, "load_models", lambda data, clients: {"ec2": peering_create_model(request)})
    keys = {"ec2": {"vpc-peering-connection": {
        "ec2:AccepterVpc": {"member": "AccepterVpcInfo", "arn": "vpc", "fill": PEERING_FILL},
        "ec2:RequesterVpc": {"member": "RequesterVpcInfo", "arn": "vpc", "fill": PEERING_FILL}}}}
    operations = {"ec2:CreateVpcPeeringConnection": {"resources": [
        {"type": "vpc", "fill": {"VpcId": "VpcId"}}, {"type": "vpc-peering-connection", "fill": {}, "made": True}]}}
    return r.made_resource_keys([document], Path("."), {"ec2": ["ec2"]}, keys, operations)


def test_made_resource_keys_join_request_parameters_to_the_structure_by_awss_sample(monkeypatch, tmp_path):
    import copy

    # The parameter AWS's sample answers with in the structure's member fills its variable, and behind the same
    # word the parameter named as another of its members (PeerRegion); a variable none fills is the request's own.
    assert made_keys(monkeypatch, tmp_path, PEERING_SAMPLE) == {"ec2:CreateVpcPeeringConnection": {
        "ec2:AccepterVpc": {"type": "vpc-peering-connection", "arn": "vpc",
                            "query": {"Account": "PeerOwnerId", "Region": "PeerRegion", "VpcId": "PeerVpcId"}},
        "ec2:RequesterVpc": {"type": "vpc-peering-connection", "arn": "vpc", "query": {"VpcId": "VpcId"}}}}
    # A sample whose values join no parameter to the accepter's members fills nothing of its own: the key is left out.
    unjoined = copy.deepcopy(PEERING_SAMPLE)
    unjoined["request"].update({"PeerVpcId": "vpc-ffffffff", "PeerOwnerId": "999999999999"})
    assert made_keys(monkeypatch, tmp_path, unjoined) == {"ec2:CreateVpcPeeringConnection": {
        "ec2:RequesterVpc": {"type": "vpc-peering-connection", "arn": "vpc", "query": {"VpcId": "VpcId"}}}}
    # Parameters joined behind different words name no one side.
    renamed = {**{key: value for key, value in PEERING_REQUEST.items() if key != "PeerOwnerId"},
               "AccepterOwnerId": {"shape": "String", "locationName": "accepterOwnerId"}}
    other_word = copy.deepcopy(PEERING_SAMPLE)
    other_word["request"]["AccepterOwnerId"] = other_word["request"].pop("PeerOwnerId")
    assert "ec2:AccepterVpc" not in made_keys(monkeypatch, tmp_path, other_word, renamed).get(
        "ec2:CreateVpcPeeringConnection", {})
    # A key the reference does not list on the made resource for the create's action is not read from its request.
    unlisted = copy.deepcopy(PEERING_DOCUMENT)
    unlisted["Actions"][0]["Resources"][1]["ConditionKeys"] = ["ec2:RequesterVpc"]
    assert made_keys(monkeypatch, tmp_path, PEERING_SAMPLE, document=unlisted) == {
        "ec2:CreateVpcPeeringConnection": {
            "ec2:RequesterVpc": {"type": "vpc-peering-connection", "arn": "vpc", "query": {"VpcId": "VpcId"}}}}


@pytest.mark.parametrize("mutate", [
    lambda d: d["madeResourceKeys"]["ec2:CreateVpcPeeringConnection"]["ec2:AccepterVpc"]["query"].update(
        {"Partition": "PeerPartition"}),
    lambda d: d["madeResourceKeys"]["ec2:CreateVpcPeeringConnection"]["ec2:AccepterVpc"].update({"arn": "subnet"}),
    lambda d: d["madeResourceKeys"]["ec2:CreateVpcPeeringConnection"]["ec2:AccepterVpc"].update({"type": "vpc"}),
    lambda d: d["madeResourceKeys"].update({"ec2:CreateVpc": d["madeResourceKeys"]["ec2:CreateVpcPeeringConnection"]}),
    lambda d: d["resourceKeys"]["ec2"]["vpc-peering-connection"]["ec2:AccepterVpc"]["fill"].pop("Region"),
    lambda d: d["resourceKeys"]["ec2"]["image"]["ec2:Owner"].update({"alias": 1}),
    lambda d: d["resourceKeys"]["ec2"]["image"]["ec2:Owner"].update({"arn": "image"}),
])
def test_structure_and_made_resource_keys_are_validated(mutate):
    import copy

    document = copy.deepcopy(json.loads(r.OUTPUT.read_text()))
    assert not [problem for problem in r.validate(document) if "esourceKeys" in problem]
    mutate(document)
    assert [problem for problem in r.validate(document) if "esourceKeys" in problem]


def test_id_prefixes_read_botocores_examples_by_the_shape_of_each_member():
    ec2 = model({"DescribeGroups": {"GroupIds": "GroupIdList", "Label": "String"}}, "ec2")
    ec2["shapes"]["SecurityGroupId"] = {"type": "string"}
    ec2["shapes"]["GroupIdList"] = {"type": "list", "member": {"shape": "SecurityGroupId"}}
    ec2["operations"]["DescribeGroups"]["output"] = {"shape": "DescribeGroupsOut"}
    ec2["shapes"]["DescribeGroupsOut"] = {"type": "structure", "members": {"GroupId": {"shape": "SecurityGroupId"}}}
    examples = {"ec2": {"examples": {"DescribeGroups": [
        {"input": {"GroupIds": ["sg-903004f8", "sg-1a2b3c4d"], "Label": "lb-0123456789abcdef"},
         "output": {"GroupId": "sg-0a1b2c3d4e5f60718"}},
        {"input": {"GroupIds": ["xx-12345678"]}}]}}}
    assert r.id_prefixes({"ec2": ec2}, ("security-group",), examples) == {"security-group": "sg-"}
    # A String member's id-like value names no type, and without examples nothing is known.
    assert r.id_prefixes({"ec2": ec2}, ("lb",), examples) == {}
    assert r.id_prefixes({"ec2": ec2}, ("security-group",)) == {}



def test_vpc_endpoint_prefix_remains_unknown_when_botocore_has_none():
    ec2 = model({"DescribeVpcEndpoints": {"VpcEndpointIds": "VpcEndpointIdList"}}, "ec2")
    ec2["shapes"]["VpcEndpointId"] = {"type": "string"}
    ec2["shapes"]["VpcEndpointIdList"] = {"type": "list", "member": {"shape": "VpcEndpointId"}}
    assert r.id_prefixes({"ec2": ec2}, ("vpc-endpoint",)) == {}
    assert r.namespace_id_prefixes("ec2", {"ec2": ec2}, ("vpc-endpoint",)) == {}
    # A namespace whose client speaks no EC2 protocol is not read by id.
    other = model({"DescribeVpcEndpoints": {"VpcEndpointIds": "Strings"}})
    assert r.namespace_id_prefixes("other", {"other": other}, ("vpc-endpoint",)) is None


def test_id_targets_reject_unknown_types_ambiguous_prefixes_and_malformed_members():
    import copy

    document = json.loads(r.OUTPUT.read_text())
    for field, value in (("member", "Resources"), ("query", "ResourceId.member"),
                         ("prefixes", {"not-a-type": "i-"}), ("prefixes", {"instance": ""}),
                         ("prefixes", {"instance": "i-", "volume": "i-"})):
        invalid = copy.deepcopy(document)
        invalid["operations"]["ec2:CreateTags"]["targets"][field] = value
        assert r.validate(invalid), (field, value)


NODE_FORMATS = {"document": "arn:${Partition}:ssm:${Region}:${Account}:document/${DocumentName}",
                "instance": "arn:${Partition}:ec2:${Region}:${Account}:instance/${InstanceId}",
                "managed-instance": "arn:${Partition}:ssm:${Region}:${Account}:managed-instance/${InstanceId}"}
NODE_ACTIONS = {"ssm:CreateAssociation": list(NODE_FORMATS), "ssm:DeregisterManagedInstance": ["managed-instance"]}


def node_model():
    """SSM's `InstanceId`, an EC2 instance's or a managed node's, and the one only a managed node's fits."""
    ssm = model({"SendCommand": {"DocumentName": "String", "InstanceIds": "Strings"},
                 "CreateAssociation": {"Name": "String", "InstanceId": "AnyNode"},
                 "DeregisterManagedInstance": {"InstanceId": "RegisteredNode"}}, "json")
    ssm["shapes"]["AnyNode"] = {"type": "string", "pattern": r"(^i-(\w{8}|\w{17})$)|(^mi-\w{17}$)"}
    ssm["shapes"]["RegisteredNode"] = {"type": "string", "pattern": r"(^mi-[0-9a-f]{17}$)"}
    return ssm


def test_types_with_one_arn_variable_are_told_apart_by_the_ids_their_actions_take():
    ssm = node_model()
    prefixes = {"instance": "i-", "managed-instance": "mi-"}
    assert r.patterned_id_prefixes({"ssm": ssm}, NODE_FORMATS, NODE_ACTIONS) == prefixes
    # The order in which an action lists its types makes no difference.
    assert r.patterned_id_prefixes({"ssm": ssm}, NODE_FORMATS, {
        **NODE_ACTIONS, "ssm:CreateAssociation": list(reversed(NODE_FORMATS))}) == prefixes
    # Which prefix is whose only an action on one of the two says, never the name of a type or a shape.
    with pytest.raises(ValueError, match="unambiguous"):
        r.patterned_id_prefixes({"ssm": ssm}, NODE_FORMATS, {"ssm:CreateAssociation": list(NODE_FORMATS)})
    # The only type with its variable needs no prefix: the member named as the variable is its own.
    assert r.patterned_id_prefixes({"ssm": ssm}, NODE_FORMATS, {
        "ssm:DeregisterManagedInstance": ["managed-instance"]}) == {}


def test_mixed_json_targets_keep_the_named_document_and_derive_disjoint_prefixes():
    ssm, formats = node_model(), NODE_FORMATS
    upstream = {"action": "ssm:SendCommand", "types": list(formats)}
    known = r.patterned_id_prefixes({"ssm": ssm}, formats, NODE_ACTIONS)
    entry = r.entry_for("ssm:SendCommand", upstream, formats, {"ssm": ssm}, known)
    assert entry["resources"] == [{"type": "document", "fill": {"DocumentName": "DocumentName"}}]
    assert entry["targets"] == {"member": "InstanceIds[]", "query": "InstanceIds",
                                "prefixes": {"instance": "i-", "managed-instance": "mi-"}}
    ssm["shapes"]["AnyNode"]["pattern"] = r"(^i-\w{17}$)|(^other-\w{17}$)"
    with pytest.raises(ValueError, match="unambiguous"):
        r.patterned_id_prefixes({"ssm": ssm}, formats, NODE_ACTIONS)


def test_an_association_of_one_node_names_it_by_the_instance_id_with_each_types_prefix():
    models, prefixes = {"ssm": node_model()}, {"instance": "i-", "managed-instance": "mi-"}
    node = {"types": ["instance", "managed-instance"], "through": "InstanceId", "prefixes": prefixes}
    assert r.with_node_ids([], "ssm:CreateAssociation", list(NODE_FORMATS), prefixes, models) == [node]
    # Not where the reference lets the action act on one of the two alone.
    assert r.with_node_ids([], "ssm:CreateAssociation", ["document", "instance"], prefixes, models) == []
    # Nor for a member whose id shape takes one type's ids alone.
    assert r.with_node_ids([], "ssm:DeregisterManagedInstance", ["managed-instance"], prefixes, models) == []
    table = json.loads(r.OUTPUT.read_text())["operations"]
    for operation in ("CreateAssociation", "DescribeInstanceAssociationsStatus",
                      "DescribeEffectiveInstanceAssociations", "DescribeInstancePatches", "UpdateAssociationStatus"):
        assert {**node, "apis": ["json/2014-11-06"]} in table["ssm:" + operation]["resources"]


def test_send_command_checks_the_instances_it_names_beside_its_document():
    entry = json.loads(r.OUTPUT.read_text())["operations"]["ssm:SendCommand"]
    assert entry["targets"] == {"member": "InstanceIds[]", "query": "InstanceIds",
                                "prefixes": {"instance": "i-", "managed-instance": "mi-"}}
    assert {"type": "document", "fill": {"DocumentName": "DocumentName"}, "apis": ["json/2014-11-06"]} \
        in entry["resources"]


def test_outside_the_covered_namespaces_only_two_operations_list_resources_by_id():
    table = json.loads(r.OUTPUT.read_text())["operations"]
    assert [operation for operation, entry in table.items()
            if "targets" in entry and r.namespace_of(operation) != "ec2"] == [
        "ssm:DescribeInstancePatchStates", "ssm:SendCommand"]


@pytest.mark.parametrize("operation", [
    "GetLandingZone", "UpdateLandingZone", "DeleteLandingZone", "ResetLandingZone",
    "GetBaseline", "GetEnabledBaseline", "UpdateEnabledBaseline", "ResetEnabledBaseline", "DisableBaseline",
    "GetEnabledControl", "UpdateEnabledControl", "ResetEnabledControl", "DisableControl", "EnableControl",
])
def test_controltower_entries_are_derived_without_operation_corrections(operation):
    from regen_partitions import resolve_botocore_data

    key = "controltower:" + operation
    document = json.loads(r.OUTPUT.read_text())
    data, _ = resolve_botocore_data(None)
    model = r.load_models(data, {"controltower"})
    expected = document["operations"][key]
    assert r.with_read_apis(r.entry_for(key, {"action": expected["action"], "types": expected["types"]},
                                        document["arnFormats"]["controltower"], model, {}), key, model) == expected


@pytest.mark.parametrize("pattern, expected", [
    (None, False), ("", False), ("arn:aws:service:.*", True),
    (r"^arn:(aws|aws-cn):service:[a-z0-9-]+:.*$", True),
    (r"arn:aws:service:[a|b]+", True), (r"arn:aws:service:foo\|bar", True),
    (r"^arn:aws:service:.*$|plain-name", False),
    (r"(arn:aws:service:.*)?plain-name", False),
    (r"(^arn:aws:service:[a-z]+\/[0-9]+$)", True), (r"(^arn:aws:service:.*$)|(plain-name)", False),
])
def test_arn_only_patterns_distinguish_nested_and_top_level_alternatives(pattern, expected):
    assert r.only_arn(pattern) is expected


def test_a_member_named_with_no_kind_after_an_acted_on_type_and_taking_only_arns_holds_one():
    # DetectModerationLabels' `ProjectVersion` "Expects the ProjectVersionArn as a value".
    patterns = {"ProjectVersion": {r"(^arn:[a-z\d-]+:rekognition:[a-z\d-]+:\d{12}:project\/.+$)"},
                "ProjectVersionId": {r"^arn:aws:rekognition:.*$"}, "opaqueReference": {"arn:.*"},
                "ProjectVersionArn": {r"^arn:aws:rekognition:.*$"}}
    # One named as an ARN holds one by its name, and keeps the reading its name gives it.
    assert r.pattern_arn_members(patterns, ["projectversion"]) == {"ProjectVersion"}


def test_arn_only_identifier_never_fills_a_different_resource_id():
    formats = {"EnabledControl": "arn:${Partition}:svc:${Region}:${Account}:enabledcontrol/${EnabledControlId}"}
    result = r.resources_for("svc:EnableControl", ["EnabledControl"], formats,
                             {"controlIdentifier": "controlIdentifier"}, {"controlIdentifier"})
    assert result == [{"types": ["EnabledControl"], "arn": "controlIdentifier"},
                      {"type": "EnabledControl", "fill": {}}]


def test_explicit_arn_member_set_is_respected_by_resource_mapping():
    formats = {"pool": "arn:${Partition}:svc:${Region}:${Account}:pool/${PoolId}"}
    assert r.resources_for("svc:ReadPool", ["pool"], formats,
                           {"opaqueReference": "opaqueReference"}, {"opaqueReference"}) == [
        {"types": ["pool"], "arn": "opaqueReference"}]



@pytest.mark.parametrize("member", ["opaqueReference", "targetApplicationArn", "applicationArn"])
def test_arn_pattern_does_not_turn_unrelated_members_into_identifiers(member):
    model = {
        "metadata": {"apiVersion": "2020-01-01", "protocol": "json", "endpointPrefix": "svc"},
        "operations": {"ReadPool": {"input": {"shape": "Input"}}},
        "shapes": {"Input": {"type": "structure", "members": {member: {"shape": "Value"}}},
                   "Value": {"type": "string", "pattern": "arn:.*"}},
    }
    formats = {"pool": "arn:${Partition}:svc:${Region}:${Account}:pool/${PoolId}"}
    entry = r.entry_for("svc:ReadPool", {"action": "svc:ReadPool", "types": ["pool"]}, formats, {"svc": model}, {})
    assert entry["resources"] == r.resources_for("svc:ReadPool", ["pool"], formats, {member: member})


def test_no_inferred_identifier_metadata_or_withdrawn_redshift_rows():
    document = json.loads(r.OUTPUT.read_text())
    resource = document["operations"]["redshift:DescribeClusters"]["resources"][0]
    assert "arnOf" not in resource


def test_sso_access_scope_does_not_authorize_target_applications():
    from regen_partitions import resolve_botocore_data

    document = json.loads(r.OUTPUT.read_text())
    data, _ = resolve_botocore_data(None)
    operation = "sso:PutApplicationAccessScope"
    entry = document["operations"][operation]
    models = r.load_models(data, set(document["namespaces"]["sso"]))
    derived = r.entry_for(operation, {"action": entry["action"], "types": entry["types"]},
                          document["arnFormats"]["sso"], models, {})
    assert derived["resources"] == [{"types": ["Application"], "arn": "ApplicationArn"}]


def test_a_path_segment_in_ies_names_the_type_in_y():
    # lever_model's operation stands in for Route 53's ListTrafficPolicyVersions, /trafficpolicies/{Id}/versions.
    labels = r.path_labels({"route53": lever_model("/2013-04-01/trafficpolicies/{id}/versions")},
                           "UpdateSafetyLeverState")
    assert labels == {"id": "trafficpolicy"}
    formats = {"trafficpolicy": "arn:${Partition}:route53:::trafficpolicy/${Id}"}
    assert r.resources_for("route53:ListTrafficPolicyVersions", ["trafficpolicy"], formats, members("id"),
                           labels=labels) == [{"type": "trafficpolicy", "fill": {"Id": "id"}}]
    assert r.resources_for("route53:ListTrafficPolicyVersions", ["trafficpolicy"], formats, members("id")) == []


def test_a_member_whose_enum_lists_two_of_the_actions_types_picks_the_type():
    formats = {"healthcheck": "arn:${Partition}:route53:::healthcheck/${Id}",
               "hostedzone": "arn:${Partition}:route53:::hostedzone/${Id}"}
    members = {"ResourceType": "ResourceType", "ResourceId": "ResourceId"}
    enums = {"ResourceType": {"healthcheck", "hostedzone"}}
    assert r.picked_by_enum("route53:TagResource", ["healthcheck", "hostedzone"], formats, members, enums) == [
        {"type": "healthcheck", "fill": {"Id": "ResourceId"}, "when": {"ResourceType": ["healthcheck"]}},
        {"type": "hostedzone", "fill": {"Id": "ResourceId"}, "when": {"ResourceType": ["hostedzone"]}}]
    # An enum listing one of the action's types, or none of them, picks nothing.
    assert r.picked_by_enum("route53:TagResource", ["hostedzone"], formats, members, enums) is None
    assert r.picked_by_enum("route53:TagResource", ["healthcheck", "hostedzone"], formats, members, {"ResourceType": {"other"}}) is None
    # Without a member naming the resource, the request names none of them.
    assert r.picked_by_enum("route53:TagResource", ["healthcheck", "hostedzone"], formats, {"ResourceType": "ResourceType"}, enums) is None


def test_an_enum_value_picks_a_type_ignoring_case_and_hyphens_and_the_resource_id_fills_it():
    formats = {"document": "arn:${Partition}:ssm:${Region}:${Account}:document/${DocumentName}",
               "managed-instance": "arn:${Partition}:ssm:${Region}:${Account}:managed-instance/${InstanceId}",
               "parameter": "arn:${Partition}:ssm:${Region}:${Account}:parameter/${ParameterNameWithoutLeadingSlash}"}
    members = {"ResourceType": "ResourceType", "ResourceId": "ResourceId"}
    enums = {"ResourceType": {"Document", "ManagedInstance", "Parameter", "Automation"}}
    assert r.picked_by_enum("ssm:AddTagsToResource", ["document", "managed-instance", "parameter"], formats, members,
                            enums) == [
        {"type": "document", "fill": {"DocumentName": "ResourceId"}, "when": {"ResourceType": ["Document"]}},
        {"type": "managed-instance", "fill": {"InstanceId": "ResourceId"},
         "when": {"ResourceType": ["ManagedInstance"]}},
        {"type": "parameter", "fill": {"ParameterNameWithoutLeadingSlash": "ResourceId"},
         "when": {"ResourceType": ["Parameter"]}}]


def test_a_member_whose_shape_is_named_after_the_type_names_it():
    assert r.resources_for("svc:GetThingsByPath", ["thing"], FORMATS, members("Path"),
                           shapes={"Path": "ThingName"}) == [{"type": "thing", "fill": {"ThingName": "Path"}}]
    assert r.resources_for("svc:GetThingsByPath", ["thing"], FORMATS, members("Path")) == []
    # A shape named for something else, a shape of another kind, or a list names nothing.
    assert r.resources_for("svc:GetThingsByPath", ["thing"], FORMATS, members("Path"), shapes={"Path": "PathString"}) == []
    assert r.resources_for("svc:GetPoolsByPath", ["pool"], FORMATS, members("Path"), shapes={"Path": "PoolName"}) == []
    assert r.resources_for("svc:GetThingsByPath", ["thing"], FORMATS, members("Paths[]"),
                           shapes={"Paths": "ThingName"}) == []


# --------------------------------------------------------------------------- #
# What botocore's documentation and shapes say a member names
# --------------------------------------------------------------------------- #
def documented(operation: str, fields: dict[str, tuple[str, str]], output: dict[str, str] | None = None,
               protocol: str = "json") -> dict:
    """A model whose operation takes the members given, each a shape name and its documentation."""
    shapes = {"String": {"type": "string"}, "Strings": {"type": "list", "member": {"shape": "String"}},
              "AccountId": {"type": "string", "pattern": "\\d{12}"},
              "RoleArn": {"type": "string", "pattern": "arn:aws(-[\\w]+)*:iam::[0-9]{12}:role/.*"}}
    shapes["In"] = {"type": "structure", "members": {name: {"shape": shape, "documentation": f"<p>{doc}</p>"}
                                                     for name, (shape, doc) in fields.items()}}
    spec = {"input": {"shape": "In"}}
    if output:
        shapes["Out"] = {"type": "structure", "members": {name: {"shape": shape} for name, shape in output.items()}}
        spec["output"] = {"shape": "Out"}
    return {"metadata": {"apiVersion": "2020-01-01", "protocol": protocol, "endpointPrefix": "svc"}, "operations": {operation: spec}, "shapes": shapes}


DOCUMENTED = {"pipeline": "arn:${Partition}:svc:${Region}:${Account}:pipeline/${PipelineName}",
              "processor": "arn:${Partition}:svc:${Region}:${Account}:processor/${ProcessorId}",
              "trail": "arn:${Partition}:svc:${Region}:${Account}:trail/${TrailName}",
              "dashboard": "arn:${Partition}:svc:${Region}:${Account}:dashboard/${DashboardName}"}


def test_a_member_documented_as_not_supported_names_nothing_beside_the_one_that_does():
    groups = {"security-group": "arn:${Partition}:svc:${Region}:${Account}:security-group/${SecurityGroupId}"}
    built = documented("StartLaunch", {"Spec": ("Spec", "The launch specification.")})
    built["shapes"]["Spec"] = {"type": "structure", "members": {
        "SecurityGroupIds": {"shape": "Strings", "documentation": "<p>The IDs of the security groups.</p>"},
        "SecurityGroups": {"shape": "Strings", "documentation": "<p>Not supported.</p>"}}}
    assert r.with_documented("svc:StartLaunch", ["security-group"], groups, {"svc": built}, []) == [
        {"type": "security-group", "fill": {"SecurityGroupId": "Spec.SecurityGroupIds[]"}}]
    # Without it, the two members named for the type are two candidates, and neither is read.
    built["shapes"]["Spec"]["members"]["SecurityGroups"]["documentation"] = "<p>The security groups.</p>"
    assert r.with_documented("svc:StartLaunch", ["security-group"], groups, {"svc": built}, []) == []

def test_a_member_whose_documentation_names_the_type_fills_it_or_is_found_by_its_service():
    starts = {"svc": documented("StartPipelineExecution", {"name": ("String", "The name of the pipeline to start.")})}
    assert r.with_documented("svc:StartPipelineExecution", ["pipeline"], DOCUMENTED, starts, []) == [
        {"type": "pipeline", "fill": {"PipelineName": "name"}}]
    # A name for an id variable: the type's service finds the resource by it, its id open when it finds none.
    stops = {"svc": documented("StopProcessor", {"Name": ("String", "The name of the processor to stop.")})}
    assert r.with_documented("svc:StopProcessor", ["processor"], DOCUMENTED, stops, []) == [
        {"type": "processor", "fill": {}, "find": ["Name"]}]
    # A type named only past the word the documentation stops at names nothing: a pipeline execution is no pipeline.
    runs = {"svc": documented("GetRun", {"id": ("String", "The ID of the pipeline execution.")})}
    assert r.with_documented("svc:GetRun", ["pipeline"], DOCUMENTED, runs, []) == []
    # A type an ARN member of the request already holds takes no other member: an update's Name is the new name.
    held = [{"types": ["pipeline"], "arn": "PipelineArn"}]
    updates = {"svc": documented("UpdatePipeline", {"Name": ("String", "The name of the pipeline."),
                                                    "PipelineArn": ("String", "The ARN of the pipeline.")})}
    assert r.with_documented("svc:UpdatePipeline", ["pipeline"], DOCUMENTED, updates, held) == held


def test_a_member_whose_documentation_says_it_is_an_arn_holds_one():
    tags = {"svc": documented("AddTags", {"ResourceId": ("String", "Specifies the ARN of the trail or dashboard to "
                                                                  "which one or more tags will be added.")})}
    assert r.with_documented("svc:AddTags", ["dashboard", "trail"], DOCUMENTED, tags, []) == [
        {"types": ["dashboard", "trail"], "arn": "ResourceId"}]
    # A name or an ARN is a name, and an ARN of something else is no ARN of the action's types.
    named = {"svc": documented("GetTrail", {"Name": ("String", "Specifies the name or the ARN of the trail.")})}
    assert r.with_documented("svc:GetTrail", ["trail"], DOCUMENTED, named, []) == [
        {"type": "trail", "fill": {"TrailName": "Name"}}]
    keys = {"svc": documented("UntagResource", {"ResourceTagKeys": ("Strings", "The tag keys associated with the "
                                                                              "resource ARN.")})}
    assert r.with_documented("svc:UntagResource", ["trail"], DOCUMENTED, keys, []) == []
    assert r.doc_head("the amazon resource name (arn) for which you want to describe the tags") == (
        "the amazon resource name (arn)", None)


def test_an_arn_member_whose_pattern_takes_another_services_arns_names_none_of_the_actions_resources():
    models = {"svc": documented("CreatePipeline", {"roleArn": ("RoleArn", "The role it assumes.")})}
    assert r.with_documented("svc:CreatePipeline", ["pipeline"], DOCUMENTED, models,
                             [{"types": ["pipeline"], "arn": "roleArn"}]) == []
    # A pattern whose ARN is optional, in a group of its own: CUR's billing view ARN.
    views = documented("PutPipeline", {"viewArn": ("ViewArn", "The billing view.")})
    views["shapes"]["ViewArn"] = {"type": "string",
                                  "pattern": "(arn:aws(-cn)?:billing::[0-9]{12}:billingview/)?[a-zA-Z0-9_\\+=\\.\\-@].{1,30}"}
    assert r.with_documented("svc:PutPipeline", ["pipeline"], DOCUMENTED, {"svc": views},
                             [{"types": ["pipeline"], "arn": "viewArn"}]) == []


def test_an_arn_member_documented_as_another_types_names_none_of_the_actions_resources():
    # CreateExport's `Export.ExportArn`, "the ARN for this export", is the export's, of no type the action acts on.
    model_ = documented("CreateTrailExport", {})
    model_["shapes"]["Export"] = {"type": "structure", "members": {
        "ExportArn": {"shape": "String", "documentation": "<p>The Amazon Resource Name (ARN) for this dashboard.</p>"}}}
    model_["shapes"]["In"]["members"]["Export"] = {"shape": "Export"}
    assert r.with_documented("svc:CreateTrailExport", ["trail"], DOCUMENTED, {"svc": model_},
                             [{"types": ["trail"], "arn": "Export.ExportArn"}]) == []
    # One documented as an acted-on type's is kept, and so is one named after it, whatever its documentation says.
    model_["shapes"]["Export"]["members"]["ExportArn"]["documentation"] = "<p>The ARN of the trail.</p>"
    assert r.with_documented("svc:CreateTrailExport", ["trail"], DOCUMENTED, {"svc": model_},
                             [{"types": ["trail"], "arn": "Export.ExportArn"}]) == [{"types": ["trail"], "arn": "Export.ExportArn"}]
    named = documented("PutTrailSetting", {"trailArn": ("String", "The Amazon Resource Name (ARN) of the dashboard.")})
    assert r.with_documented("svc:PutTrailSetting", ["trail"], DOCUMENTED, {"svc": named},
                             [{"types": ["trail"], "arn": "trailArn"}]) == [{"types": ["trail"], "arn": "trailArn"}]


def test_a_structures_field_and_each_lists_element_name_the_type_they_are_named_after():
    model_ = documented("CreateBudget", {})
    model_["shapes"]["Budget"] = {"type": "structure", "members": {"BudgetName": {"shape": "String"},
                                                                   "BillingViewArn": {"shape": "String"}}}
    model_["shapes"]["In"]["members"]["Budget"] = {"shape": "Budget"}
    formats = {"budget": "arn:${Partition}:svc::${Account}:budget/${BudgetName}"}
    assert r.with_documented("svc:CreateBudget", ["budget"], formats, {"svc": model_},
                             [{"type": "budget", "fill": {}}]) == [{"type": "budget", "fill": {"BudgetName": "Budget.BudgetName"}}]
    # A field of each element of a list of structures, as of each value of a map.
    entries = documented("PutEvents", {})
    entries["shapes"]["Entry"] = {"type": "structure", "members": {"BusName": {"shape": "String"}}}
    entries["shapes"]["Entries"] = {"type": "list", "member": {"shape": "Entry"}}
    entries["shapes"]["In"]["members"]["Entries"] = {"shape": "Entries"}
    assert r.map_fields({"svc": entries}, "PutEvents") == {"Entries[].BusName": "BusName"}


def test_a_field_of_a_structure_each_element_holds_names_a_type_nothing_else_names():
    # RunInstances' `BlockDeviceMappings[].Ebs.SnapshotId`, and a spot fleet's, two lists and a structure deep.
    model_ = documented("RunInstances", {})
    model_["shapes"]["Ebs"] = {"type": "structure", "members": {"SnapshotId": {"shape": "String"},
                                                                "VolumeSize": {"shape": "Integer"}}}
    model_["shapes"]["Integer"] = {"type": "integer"}
    model_["shapes"]["Mapping"] = {"type": "structure", "members": {"DeviceName": {"shape": "String"},
                                                                    "Ebs": {"shape": "Ebs"}}}
    model_["shapes"]["Mappings"] = {"type": "list", "member": {"shape": "Mapping"}}
    model_["shapes"]["Spec"] = {"type": "structure", "members": {"BlockDeviceMappings": {"shape": "Mappings"},
                                                                 "ImageId": {"shape": "String"}}}
    model_["shapes"]["Specs"] = {"type": "list", "member": {"shape": "Spec"}}
    model_["shapes"]["Config"] = {"type": "structure", "members": {"LaunchSpecifications": {"shape": "Specs"}}}
    model_["shapes"]["Placement"] = {"type": "structure", "members": {"GroupName": {"shape": "String"}}}
    model_["shapes"]["In"]["members"]["BlockDeviceMappings"] = {"shape": "Mappings"}
    model_["shapes"]["In"]["members"]["Config"] = {"shape": "Config"}
    model_["shapes"]["In"]["members"]["Placement"] = {"shape": "Placement"}
    fields = r.held_fields({"ec2": model_}, "RunInstances")
    # The own fields of each element of a list inside the request, a spot fleet launch's `ImageId` and each of its
    # mappings' `DeviceName`; not those of a top-level list's elements (`map_fields`'), a field of a structure no
    # element holds (`Placement.GroupName`), nor a field holding no string.
    assert fields == {"BlockDeviceMappings[].Ebs.SnapshotId": "SnapshotId",
                      "Config.LaunchSpecifications[].BlockDeviceMappings[].DeviceName": "DeviceName",
                      "Config.LaunchSpecifications[].BlockDeviceMappings[].Ebs.SnapshotId": "SnapshotId",
                      "Config.LaunchSpecifications[].ImageId": "ImageId"}
    formats = {"snapshot": "arn:${Partition}:ec2:${Region}::snapshot/${SnapshotId}"}
    one = {"BlockDeviceMappings[].Ebs.SnapshotId": "SnapshotId"}
    assert r.with_map_fields([], ["snapshot"], formats, one) == [
        {"type": "snapshot", "fill": {"SnapshotId": "BlockDeviceMappings[].Ebs.SnapshotId"}}]
    # A type a row already names or makes keeps that row alone: CreateImage makes the snapshots of its volumes.
    made = [{"type": "snapshot", "fill": {}, "made": True}]
    assert r.with_map_fields(made, ["snapshot"], formats, one) == made
    # A shape holding itself is walked once.
    model_["shapes"]["Ebs"]["members"]["Inner"] = {"shape": "Mappings"}
    assert r.held_fields({"ec2": model_}, "RunInstances") == fields


def test_each_field_named_after_a_type_names_one_of_its_resources_in_a_list_at_any_depth():
    # CreateApplicationStatusCheck: each health check path's source subnet, and the subnet of each of its
    # destinations, an element of a list inside each element of the top-level list.
    model_ = documented("CreateApplicationStatusCheck", {})
    model_["shapes"]["Source"] = {"type": "structure", "members": {"SubnetId": {"shape": "String"}}}
    model_["shapes"]["Destination"] = {"type": "structure", "members": {"SubnetId": {"shape": "String"}}}
    model_["shapes"]["Destinations"] = {"type": "list", "member": {"shape": "Destination"}}
    model_["shapes"]["Path"] = {"type": "structure", "members": {"Source": {"shape": "Source"},
                                                                 "Destinations": {"shape": "Destinations"}}}
    model_["shapes"]["Paths"] = {"type": "list", "member": {"shape": "Path"}}
    model_["shapes"]["In"]["members"]["HealthCheckPaths"] = {"shape": "Paths"}
    fields = r.held_fields({"ec2": model_}, "CreateApplicationStatusCheck")
    assert fields == {"HealthCheckPaths[].Destinations[].SubnetId": "SubnetId",
                      "HealthCheckPaths[].Source.SubnetId": "SubnetId"}
    formats = {"subnet": "arn:${Partition}:ec2:${Region}:${Account}:subnet/${SubnetId}"}
    # One resource for each field, as for two members naming one type.
    assert r.with_map_fields([], ["subnet"], formats, fields) == [
        {"type": "subnet", "fill": {"SubnetId": "HealthCheckPaths[].Destinations[].SubnetId"}},
        {"type": "subnet", "fill": {"SubnetId": "HealthCheckPaths[].Source.SubnetId"}}]


LAUNCH_FORMATS = {"security-group": "arn:${Partition}:ec2:${Region}:${Account}:security-group/${SecurityGroupId}",
                  "group": "arn:${Partition}:resource-groups:${Region}:${Account}:group/${GroupName}",
                  "placement-group": "arn:${Partition}:ec2:${Region}:${Account}:placement-group/${PlacementGroupName}"}


def test_a_structures_field_documented_as_another_acted_on_types_names_only_that_type():
    # RunInstances' `Placement.GroupId` ends as a security group's id does and `Placement.GroupName` as a resource
    # group's name does, but both are documented as the placement group's.
    model_ = documented("RunInstances", {})
    model_["shapes"]["Placement"] = {"type": "structure", "members": {
        "GroupId": {"shape": "String",
                    "documentation": "<p>The ID of the placement group that the instance is in.</p>"},
        "GroupName": {"shape": "String",
                      "documentation": "<p>The name of the placement group that the instance is in.</p>"}}}
    model_["shapes"]["In"]["members"]["Placement"] = {"shape": "Placement"}
    assert r.with_documented("ec2:RunInstances", ["group", "placement-group", "security-group"], LAUNCH_FORMATS,
                             {"ec2": model_}, []) == [
        {"type": "placement-group", "fill": {"PlacementGroupName": "Placement.GroupName"}}]


def test_a_list_named_for_a_more_qualified_variable_is_reserved_and_takes_its_elements_kind():
    # RunInstances' `SecurityGroups`, named for a security group, fills no resource group's `${GroupName}`.
    named = members("SecurityGroupIds[]", "SecurityGroups[]")
    assert all(resource.get("type") != "group" for resource in
               r.resources_for("ec2:RunInstances", ["group", "security-group"], LAUNCH_FORMATS, named))
    # It holds `SecurityGroupName`s, which fill no `${SecurityGroupId}`: the ids `SecurityGroupIds` holds do.
    elements = {"SecurityGroupIds": "SecurityGroupId", "SecurityGroups": "SecurityGroupName"}
    assert r.resources_for("ec2:RunInstances", ["group", "security-group"], LAUNCH_FORMATS, named,
                           elements=elements) == [
        {"type": "security-group", "fill": {"SecurityGroupId": "SecurityGroupIds[]"}}]
    assert r.resources_for("ec2:RunInstances", ["group", "security-group"], LAUNCH_FORMATS,
                           members("SecurityGroups[]"), elements=elements) == []

def test_the_id_a_create_answers_beside_another_types_arn_is_that_types():
    model_ = documented("TerminateJobFlows", {"JobFlowIds": ("Strings", "A list of job flows to be shut down.")})
    model_["operations"]["RunJobFlow"] = {"input": {"shape": "In"}, "output": {"shape": "RunOut"}}
    model_["shapes"]["RunOut"] = {"type": "structure", "members": {"JobFlowId": {"shape": "String"},
                                                                   "ClusterArn": {"shape": "String"}}}
    assert r.created_aliases({"svc": model_}, "svc") == {"jobflow": "cluster"}
    formats = {"cluster": "arn:${Partition}:svc:${Region}:${Account}:cluster/${ClusterId}"}
    assert r.with_documented("svc:TerminateJobFlows", ["cluster"], formats, {"svc": model_}, []) == [
        {"type": "cluster", "fill": {"ClusterId": "JobFlowIds[]"}}]


def test_an_account_id_member_fills_an_account_id_variable():
    models = {"svc": documented("CreateAssignment", {"TargetId": ("AccountId", "TargetID is an account identifier.")})}
    formats = {"Account": "arn:${Partition}:svc:::account/${AccountId}"}
    assert r.with_documented("svc:CreateAssignment", ["Account"], formats, models, []) == [
        {"type": "Account", "fill": {"AccountId": "TargetId"}}]


def test_a_non_create_about_a_type_its_action_does_not_act_on_reaches_the_acted_types_through_its_service():
    formats = {"build": "arn:${Partition}:svc:${Region}:${Account}:build/${BuildId}",
               "project": "arn:${Partition}:svc:${Region}:${Account}:project/${ProjectName}"}
    gets = {"svc": documented("BatchGetBuilds", {"ids": ("Strings", "The IDs of the builds.")})}
    assert r.with_documented("svc:BatchGetBuilds", ["project"], formats, gets, []) == [
        {"types": ["project"], "through": "ids[]"}]
    # A create's bare name is the new resource's.
    creates = {"svc": documented("CreateBuild", {"name": ("String", "The name of the build.")})}
    assert r.with_documented("svc:CreateBuild", ["project"], formats, creates, []) == []


def test_an_enum_value_the_word_setting_two_formats_apart_abbreviates_picks_the_type():
    formats = {"loadbalancer": "arn:${Partition}:svc:${Region}:${Account}:loadbalancer/${LoadBalancerName}",
               "loadbalancer/app/": "arn:${Partition}:svc:${Region}:${Account}:loadbalancer/app/${LoadBalancerName}/${LoadBalancerId}",
               "loadbalancer/gwy/": "arn:${Partition}:svc:${Region}:${Account}:loadbalancer/gwy/${LoadBalancerName}/${LoadBalancerId}"}
    models = {"svc": documented("CreateLoadBalancer", {"Name": ("String", "The name of the load balancer."),
                                                       "Type": ("String", "The type of load balancer. The default is application.")})}
    picked = r.picked_by_enum("svc:CreateLoadBalancer", ["loadbalancer/app/", "loadbalancer/gwy/"], formats,
                              {"Name": "Name", "Type": "Type"}, {"Type": {"application", "gateway", "network"}}, models)
    assert picked == [
        {"type": "loadbalancer/app/", "fill": {"LoadBalancerName": "Name"}, "when": {"Type": ["application", None]}},
        {"type": "loadbalancer/gwy/", "fill": {"LoadBalancerName": "Name"}, "when": {"Type": ["gateway"]}}]


def test_two_types_differing_by_one_variable_are_marked_for_the_default_its_service_gives():
    formats = {"rule-on-default-bus": "arn:${Partition}:svc:${Region}:${Account}:rule/${RuleName}",
               "rule-on-custom-bus": "arn:${Partition}:svc:${Region}:${Account}:rule/${BusName}/${RuleName}",
               "bus": "arn:${Partition}:svc:${Region}:${Account}:bus/${BusName}"}
    resources = [{"type": "rule-on-custom-bus", "fill": {"BusName": "BusName", "RuleName": "Name"}},
                 {"type": "rule-on-default-bus", "fill": {"RuleName": "Name"}}]
    assert r.with_default_pairs(resources, formats, {"BusName"}) == [
        dict(resources[0], unlessDefault={"BusName": "bus"}), dict(resources[1], whenDefault={"BusName": "bus"})]
    # A required member always names its bus.
    assert r.with_default_pairs(resources, formats, set()) == resources


def test_a_resource_one_optional_member_qualifies_is_named_only_when_the_request_gives_it():
    resources = [{"type": "dbname", "fill": {"ClusterName": "ClusterIdentifier", "DbName": "DbName"}},
                 {"type": "dbuser", "fill": {"ClusterName": "ClusterIdentifier", "DbUser": "DbUser"}}]
    assert r.with_optional_qualifier(resources, {"ClusterIdentifier", "DbName"}) == [
        dict(resources[0], unless={"DbName": [None]}), resources[1]]
    assert r.with_optional_qualifier(resources, {"ClusterIdentifier"}) == resources


def test_an_id_the_service_makes_for_a_request_leaving_it_out_is_open():
    # Amplify's StartJob retries the job of its jobId, or starts a new one, which its response names.
    text = {"shape": "String"}
    models = {"amplify": {"operations": {"StartJob": {"input": {"shape": "In"}, "output": {"shape": "Out"}}},
                          "shapes": {
        "String": {"type": "string"}, "In": {"type": "structure", "members": {"jobId": text, "branchName": text}},
        "Out": {"type": "structure", "members": {"jobSummary": {"shape": "Job"}}},
        "Job": {"type": "structure", "members": {"jobId": text}}}}}
    answered = r.answered_members(models, "StartJob")
    assert answered == {"jobId"}
    job = {"type": "jobs", "fill": {"BranchName": "branchName", "JobId": "jobId"}}
    assert r.with_optional_qualifier([job], {"jobId"}, answered) == [
        {"type": "jobs", "fill": {"BranchName": "branchName"}, "when": {"jobId": [None]}},
        dict(job, unless={"jobId": [None]})]
    # Not where the response does not answer it, nor beside another resource, nor for what is no id of the type.
    assert r.with_optional_qualifier([job], {"jobId"}) == [dict(job, unless={"jobId": [None]})]
    branch = {"type": "branches", "fill": {"BranchName": "branchName"}}
    assert r.with_optional_qualifier([job, branch], {"jobId"}, answered) == [
        dict(job, unless={"jobId": [None]}), branch]
    package = {"type": "package", "fill": {"PackageName": "package", "PackageNamespace": "namespace"}}
    assert r.with_optional_qualifier([package], {"namespace"}, {"namespace"}) == [
        dict(package, unless={"namespace": [None]})]


CLUSTERS = {"cluster": "arn:${Partition}:svc:${Region}:${Account}:cluster/${ClusterName}",
            "service": "arn:${Partition}:svc:${Region}:${Account}:service/${ClusterName}/${ServiceName}",
            "task-definition": "arn:${Partition}:svc:${Region}:${Account}:task-definition/"
                               "${TaskDefinitionFamilyName}:${TaskDefinitionRevisionNumber}"}


def cluster_model(operation: str, docs: dict[str, str], required: tuple[str, ...] = ()) -> dict[str, dict]:
    """A JSON model whose operation takes `docs`' members, `Names` lists for those ending in `s`, others strings."""
    shapes = {"String": {"type": "string"}, "Names": {"type": "list", "member": {"shape": "String"}},
              "In": {"type": "structure", "required": list(required), "members": {
                  name: {"shape": "Names" if name.endswith("s") else "String", "documentation": doc}
                  for name, doc in docs.items()}}}
    return {"svc": {"metadata": {"apiVersion": "2020-01-01", "protocol": "json"}, "operations": {operation: {"input": {"shape": "In"}}},
                    "shapes": shapes}}


def test_an_element_member_whose_service_uses_its_default_when_left_out_names_that_default():
    # EventBridge's PutEvents: an entry's EventBusName, "If you omit this, the default event bus is used".
    model = {"svc": {"metadata": {"apiVersion": "2020-01-01", "protocol": "json"},
                     "operations": {"PutEvents": {"input": {"shape": "In"}}},
                     "shapes": {"String": {"type": "string"},
                                "In": {"type": "structure", "required": ["Entries"],
                                       "members": {"Entries": {"shape": "Entries"}}},
                                "Entries": {"type": "list", "member": {"shape": "Entry"}},
                                "Entry": {"type": "structure", "required": ["Detail"], "members": {
                                    "EventBusName": {"shape": "String", "documentation": "<p>The name or ARN of the "
                                                     "event bus. If you omit this, the default event bus is used.</p>"},
                                    "Detail": {"shape": "String", "documentation": "<p>If you omit this, the default "
                                               "detail is used.</p>"}}}}}}
    assert r.defaulted_members(model, "PutEvents") == {"Entries[].EventBusName": "event-bus"}

CLUSTER_DOC = ("<p>The short name or full Amazon Resource Name (ARN) of the cluster that hosts the service to describe. "
               "If you do not specify a cluster, the default cluster is assumed.</p>")


def test_a_member_whose_service_uses_its_default_when_left_out_names_that_default():
    # ECS: "If you do not specify a cluster, the default cluster is assumed", or "default is used".
    assert r.defaulted_members(cluster_model("DescribeServices", {"cluster": CLUSTER_DOC}), "DescribeServices") == {
        "cluster": "cluster"}
    assert r.defaulted_members(cluster_model("ListThings", {"cluster": "<p>If you don't specify a cluster, default is "
                                                                       "used.</p>"}), "ListThings") == {"cluster": "cluster"}
    assert r.defaulted_members(cluster_model("DescribeClusters", {"clusters": "<p>A list of up to 100 cluster names. If "
                                                                              "you do not specify a cluster, the default "
                                                                              "cluster is assumed.</p>"}),
                               "DescribeClusters") == {"clusters[]": "cluster"}
    # EventBridge: "If you omit this, the default event bus is displayed"; ECS: "If you don't specify a name for your
    # cluster, you create a cluster that's named default"; Athena: "If a workgroup is not specified, the saved queries
    # for the primary workgroup are returned".
    assert r.defaulted_members(cluster_model("DescribeBus", {"Name": "<p>The name or ARN of the event bus to show "
                                                                     "details for. If you omit this, the default event "
                                                                     "bus is displayed.</p>"}),
                               "DescribeBus") == {"Name": "event-bus"}
    assert r.defaulted_members(cluster_model("CreateCluster", {"clusterName": "<p>The name of your cluster. If you "
                                                                              "don't specify a name for your cluster, "
                                                                              "you create a cluster that's named "
                                                                              "<code>default</code>.</p>"}),
                               "CreateCluster") == {"clusterName": "cluster"}
    assert r.defaulted_members(cluster_model("ListNamedQueries", {"WorkGroup": "<p>The name of the workgroup from "
                                                                               "which the named queries are being "
                                                                               "returned. If a workgroup is not "
                                                                               "specified, the saved queries for the "
                                                                               "primary workgroup are returned.</p>"}),
                               "ListNamedQueries") == {"WorkGroup": "workgroup"}
    assert r.defaulted_members(cluster_model("ListNamedQueries", {"WorkGroup": "<p>If a workgroup is not specified, "
                                                                               "the primary bucket is used.</p>"}),
                               "ListNamedQueries") == {}
    # A required member is never left out, and one documenting no default names none.
    assert r.defaulted_members(cluster_model("DeleteCluster", {"cluster": CLUSTER_DOC}, ("cluster",)),
                               "DeleteCluster") == {}
    assert r.defaulted_members(cluster_model("DescribeThing", {"cluster": "<p>The name of the cluster.</p>"}),
                               "DescribeThing") == {}
    service = {"type": "service", "fill": {"ClusterName": "cluster", "ServiceName": "services[]"}}
    defaulted = dict(service, defaults={"cluster": "cluster"})
    assert r.with_documented_defaults([service], CLUSTERS, {"cluster": "cluster"}) == [defaulted]
    # Only the default of the type whose format is that variable alone, named by the documentation's word.
    assert r.with_documented_defaults([service], CLUSTERS, {"cluster": "pool"}) == [service]
    assert r.with_documented_defaults([service], CLUSTERS, {"serviceName": "service"}) == [service]
    # Named then, not only when the request gives it.
    assert r.with_optional_qualifier([defaulted], {"cluster"}) == [defaulted]
    assert r.with_optional_qualifier([service], {"cluster"}) == [dict(service, unless={"cluster": [None]})]


GROUPS = {"schedule": "arn:${Partition}:scheduler:${Region}:${Account}:schedule/${GroupName}/${ScheduleName}",
          "schedule-group": "arn:${Partition}:scheduler:${Region}:${Account}:schedule-group/${GroupName}"}


def test_a_member_whose_service_assumes_its_default_when_omitted_names_that_default():
    # EventBridge Scheduler names the type after "default", in each of the three ways botocore puts it.
    for doc in ("<p>The name of the schedule group to associate with this schedule. If you omit this, the default "
                "schedule group is used.</p>",
                "<p>The name of the schedule group associated with this schedule. If you omit this, EventBridge "
                "Scheduler assumes that the schedule is associated with the default group.</p>",
                "<p>The name of the schedule group with which the schedule is associated. You must provide this value "
                "in order for EventBridge Scheduler to find the schedule you want to update. If you omit this value, "
                "EventBridge Scheduler assumes the group is associated to the default group.</p>"):
        defaulted = r.defaulted_members(cluster_model("GetSchedule", {"GroupName": doc}), "GetSchedule")
        assert set(defaulted) == {"GroupName"}
        schedule = {"type": "schedule", "fill": {"GroupName": "GroupName", "ScheduleName": "Name"}}
        assert r.with_documented_defaults([schedule], GROUPS, defaulted) == [
            dict(schedule, defaults={"GroupName": "schedule-group"})]
    # A filter naming no default names none.
    listing = cluster_model("ListSchedules", {"GroupName": "<p>If specified, only lists the schedules whose associated "
                                                           "schedule group matches the given filter.</p>"})
    assert r.defaulted_members(listing, "ListSchedules") == {}


def test_a_resource_of_a_default_pair_takes_no_default_of_its_own():
    # EventBridge documents EventBusName "If you omit this, the default event bus is used", and a rule on the
    # default bus is the pair's other resource, which applies when the request leaves the bus out.
    formats = {"event-bus": "arn:${Partition}:events:${Region}:${Account}:event-bus/${EventBusName}",
               "rule-on-custom-event-bus": "arn:${Partition}:events:${Region}:${Account}:rule/${EventBusName}/"
                                           "${RuleName}"}
    custom = {"type": "rule-on-custom-event-bus", "fill": {"EventBusName": "EventBusName", "RuleName": "Name"},
              "unlessDefault": {"EventBusName": "event-bus"}}
    assert r.with_documented_defaults([custom], formats, {"EventBusName": "event-bus"}) == [custom]
    unpaired = {key: value for key, value in custom.items() if key != "unlessDefault"}
    assert r.with_documented_defaults([unpaired], formats, {"EventBusName": "event-bus"}) == [
        dict(unpaired, defaults={"EventBusName": "event-bus"})]


def test_a_member_documented_as_a_name_or_an_arn_of_another_type_may_give_that_types_arn():
    for doc in (CLUSTER_DOC, "<p>The short name or full ARN of the cluster that hosts the task.</p>",
                # AWS's own typo, the "of" left out.
                "<p>The short name or full Amazon Resource Name (ARN)the cluster that hosts the service to describe.</p>",
                # The two the other way round, and the type before them past the first sentence.
                "<p>The Amazon Resource Name (ARN) or short name of the cluster the task is running in.</p>",
                "<p>The cluster that hosts the service. This can either be the cluster name or ARN.</p>",
                # Or the ARN offered past the name, as DynamoDB's TableName has it.
                "<p>The name of the cluster to describe. You can also provide the Amazon Resource Name (ARN) of the "
                "cluster in this parameter.</p>"):
        assert r.documented_name_or_arn_members(cluster_model("DescribeServices", {"cluster": doc}),
                                                "DescribeServices") == {"cluster": "cluster"}
    assert r.documented_name_or_arn_members(cluster_model("DescribeServices", {"cluster": "<p>The name of the cluster."
                                                                                          "</p>"}), "DescribeServices") == {}
    service = {"type": "service", "fill": {"ClusterName": "cluster", "ServiceName": "service"}}
    cluster = {"type": "cluster", "fill": {"ClusterName": "cluster"}}
    assert r.with_arn_of([service, cluster], CLUSTERS, {}, {"cluster": "cluster"}) == [
        dict(service, arnOf={"cluster": "cluster"}), cluster]
    # A pattern taking the ARN says so of the resource's own type too.
    assert r.with_arn_of([cluster], CLUSTERS, {"cluster": "cluster"}) == [dict(cluster, arnOf={"cluster": "cluster"})]


def test_each_elements_id_whose_target_type_is_one_type_fills_that_types_last_variable():
    shapes = {"String": {"type": "string"}, "TargetType": {"type": "string", "enum": ["container-instance"]},
              "Attribute": {"type": "structure", "members": {"name": {"shape": "String"},
                                                             "targetType": {"shape": "TargetType"},
                                                             "targetId": {"shape": "String"}}},
              "Attributes": {"type": "list", "member": {"shape": "Attribute"}},
              "In": {"type": "structure", "members": {"cluster": {"shape": "String"},
                                                      "attributes": {"shape": "Attributes"}}}}
    models = {"svc": {"metadata": {"apiVersion": "2020-01-01", "protocol": "json"}, "operations": {"PutAttributes": {"input": {"shape": "In"}}},
                      "shapes": shapes}}
    typed = r.typed_target_fields(models, "PutAttributes")
    assert typed == {"attributes[].targetId": ["container-instance"]}
    formats = {"container-instance": "arn:${Partition}:svc:${Region}:${Account}:container-instance/${ClusterName}/"
                                     "${ContainerInstanceId}"}
    instance = {"type": "container-instance", "fill": {"ClusterName": "cluster"}}
    assert r.with_typed_targets([instance], formats, typed) == [
        {"type": "container-instance", "fill": {"ClusterName": "cluster",
                                                "ContainerInstanceId": "attributes[].targetId"}}]
    # Not a type the enum does not name alone, nor a variable a member fills already.
    assert r.with_typed_targets([instance], formats, {"attributes[].targetId": ["container-instance", "task"]}) == [
        instance]
    filled = {"type": "container-instance", "fill": {"ClusterName": "cluster", "ContainerInstanceId": "instance"}}
    assert r.with_typed_targets([filled], formats, typed) == [filled]


def test_a_type_of_two_variables_its_documentation_spells_is_found_by_its_service():
    assert r.spelled("task-definition", CLUSTERS["task-definition"]) == "(family:revision)"
    assert r.spelled("service", CLUSTERS["service"]) is None
    assert r.spelled("cluster", CLUSTERS["cluster"]) is None
    run = cluster_model("RunTask", {"taskDefinition": "<p>The <code>family</code> and <code>revision</code> (<code>"
                                                      "family:revision</code>) or full ARN of the task definition to "
                                                      "run.</p>"})
    # Read neither as an ARN alone nor left unnamed: its service resolves a family to its latest revision.
    assert r.with_documented("svc:RunTask", ["task-definition"], CLUSTERS, run, []) == [
        {"type": "task-definition", "fill": {}, "find": ["taskDefinition"]}]
    delete = cluster_model("DeleteTaskDefinitions", {"taskDefinitions": "<p>The family and revision (family:revision)"
                                                                        " or full Amazon Resource Name (ARN) of the "
                                                                        "task definition to delete.</p>"})
    assert r.with_documented("svc:DeleteTaskDefinitions", ["task-definition"], CLUSTERS, delete, []) == [
        {"type": "task-definition", "fill": {}, "find": ["taskDefinitions[]"]}]
    # A member holding the ARN alone still names it as one.
    by_arn = cluster_model("RunTask", {"definition": "<p>The full ARN of the task definition to run.</p>"})
    assert r.with_documented("svc:RunTask", ["task-definition"], CLUSTERS, by_arn, []) == [
        {"types": ["task-definition"], "arn": "definition"}]


def test_a_nested_member_documented_as_an_arn_holds_one():
    # A Batch job queue's computeEnvironmentOrder[].computeEnvironment: "The Amazon Resource Name (ARN) of the compute
    # environment", read like a member ending in Arn; one documented otherwise is not.
    shapes = {"String": {"type": "string"},
              "Order": {"type": "structure", "members": {
                  "computeEnvironment": {"shape": "String",
                                         "documentation": "<p>The Amazon Resource Name (ARN) of the compute environment.</p>"},
                  "order": {"shape": "String", "documentation": "<p>The order of the compute environment.</p>"}}},
              "Orders": {"type": "list", "member": {"shape": "Order"}}}
    model = {"shapes": shapes}
    assert r._nested_arns(model, "computeEnvironmentOrder", shapes["Orders"]) == ["computeEnvironmentOrder[].computeEnvironment"]


def test_an_arn_two_structures_deep_is_read_as_one_one_deep_is():
    # Glue's CreateCatalog names its Redshift catalog at CatalogInput.TargetRedshiftCatalog.CatalogArn, and MSK's
    # CreateClusterV2 its configuration at Provisioned.ConfigurationInfo.Arn: a structure's structure's member ending in
    # Arn holding a string is read. A list of them there, or one a list reaches, is not.
    shapes = {"String": {"type": "string"},
              "Strings": {"type": "list", "member": {"shape": "String"}},
              "Target": {"type": "structure", "members": {"CatalogArn": {"shape": "String"},
                                                           "SecondaryArns": {"shape": "Strings"},
                                                           "Name": {"shape": "String"}}},
              "Input": {"type": "structure", "members": {"TargetRedshiftCatalog": {"shape": "Target"},
                                                          "Description": {"shape": "String"}}},
              "Inputs": {"type": "list", "member": {"shape": "Input"}}}
    model = {"shapes": shapes}
    assert r._nested_arns(model, "CatalogInput", shapes["Input"]) == ["CatalogInput.TargetRedshiftCatalog.CatalogArn"]
    assert r._nested_arns(model, "CatalogInputs", shapes["Inputs"]) == []


def test_a_spelled_form_wins_over_the_name_its_member_fills():
    # Batch's job definition revision: a variable sharing words with its type's name is spelled by what is left, and
    # a bare name by its kind, so its documentation's "(name:revision)" names the type whole, where the member's name
    # alone would fill its name only.
    jobs = {"job-definition-revision": "arn:${Partition}:svc:${Region}:${Account}:job-definition/${JobDefinitionName}:"
                                       "${Revision}"}
    assert r.spelled("job-definition-revision", jobs["job-definition-revision"]) == "(name:revision)"
    deregister = cluster_model("DeregisterJobDefinition", {"jobDefinition": "<p>The name and revision (<code>name:revision"
                                                                            "</code>) or full Amazon Resource Name (ARN) "
                                                                            "of the job definition to deregister.</p>"})
    named = {"type": "job-definition-revision", "fill": {"JobDefinitionName": "jobDefinition"}}
    assert r.with_documented("svc:DeregisterJobDefinition", ["job-definition-revision"], jobs, deregister, [named]) == [
        {"type": "job-definition-revision", "fill": {}, "find": ["jobDefinition"]}]
    # SubmitJob lists the forms it takes, the revision's among them, so it names the revision, as Batch runs it, and not
    # the job definition its name alone fills: "the request ARN includes the revision".
    jobs["job-definition"] = "arn:${Partition}:svc:${Region}:${Account}:job-definition/${JobDefinitionName}"
    submit = cluster_model("SubmitJob", {"jobDefinition": "<p>The job definition used by this job. This value can be one "
                                                          "of <code>definition-name</code>, <code>definition-name:revision"
                                                          "</code>, or the Amazon Resource Name (ARN).</p>"})
    by_name = {"type": "job-definition", "fill": {"JobDefinitionName": "jobDefinition"}}
    assert r.with_documented("svc:SubmitJob", ["job-definition", "job-definition-revision"], jobs, submit,
                             [by_name]) == [{"type": "job-definition-revision", "fill": {}, "find": ["jobDefinition"]}]
    # A member of another name filling the type keeps it.
    other = {"type": "job-definition-revision", "fill": {"JobDefinitionName": "definitionName"}}
    assert r.with_documented("svc:DeregisterJobDefinition", ["job-definition-revision"], jobs, deregister, [other]) == [
        other]


def test_a_path_label_after_the_segment_its_types_format_puts_before_a_variable_fills_it():
    # AppSync's `apiId`, after `apis` in `/v1/apis/{apiId}`, fills `apis/${GraphQLAPIId}`: its stem, `api`, is too
    # short to match the variable's alone, and the segment both put before it says it is the API's id.
    graphql = "arn:${Partition}:svc:${Region}:${Account}:apis/${GraphQLAPIId}"
    assert r._aligned_label("GraphQLAPIId", graphql, {"apiId": "apiId"}, {"apiId": "apis"}) == "apiId"
    # Not after another segment, nor a label whose stem does not end the variable's.
    assert r._aligned_label("GraphQLAPIId", graphql, {"apiId": "apiId"}, {"apiId": "domainnames"}) is None
    assert r._aligned_label("GraphQLAPIId", graphql, {"name": "name"}, {"name": "apis"}) is None
    # A route segment qualifying the format's with the variable's first word: `sourceApiIdentifier`, after
    # `sourceApis`, fills the source API's id of a merged API association; the API's own id is not a source API's.
    association = "arn:${Partition}:svc:${Region}:${Account}:apis/${SourceGraphQLAPIId}/mergedApiAssociations/${Id}"
    source = {"sourceApiIdentifier": "sourceApiIdentifier"}
    assert r._aligned_label("SourceGraphQLAPIId", association, source, {"sourceApiIdentifier": "sourceApis"}) == \
        "sourceApiIdentifier"
    assert r._aligned_label("GraphQLAPIId", graphql, source, {"sourceApiIdentifier": "sourceApis"}) is None
    model = {"svc": {"metadata": {"apiVersion": "2017-07-25", "protocol": "rest-json"},
                     "operations": {"GetGraphqlApi": {"http": {"method": "GET", "requestUri": "/v1/apis/{apiId}"},
                                                      "input": {"shape": "In"}}},
                     "shapes": {"In": {"type": "structure", "members": {
                         "apiId": {"shape": "String", "location": "uri", "locationName": "apiId"}}},
                         "String": {"type": "string"}}}}
    assert r.route_segments(model, "GetGraphqlApi") == {"apiId": "apis"}


def spelling_model(uri: str, labels: dict[str, str]) -> dict[str, dict]:
    """A rest-json model whose one operation, `GetThing`, carries each label given in its path, as a string or, for
    `integer`, a number."""
    return {"svc": {"metadata": {"apiVersion": "2019-10-09", "protocol": "rest-json"},
                    "operations": {"GetThing": {"http": {"method": "GET", "requestUri": uri},
                                                "input": {"shape": "In"}}},
                    "shapes": {"In": {"type": "structure", "members": {
                        name: {"shape": shape, "location": "uri", "locationName": name}
                        for name, shape in labels.items()}},
                        "String": {"type": "string"}, "Integer": {"type": "integer"}}}}


APPCONFIG_FORMATS = {
    "configuration": "arn:${Partition}:svc:${Region}:${Account}:application/${ApplicationId}/environment/"
                     "${EnvironmentId}/configuration/${ConfigurationProfileId}",
    "configurationprofile": "arn:${Partition}:svc:${Region}:${Account}:application/${ApplicationId}/"
                            "configurationprofile/${ConfigurationProfileId}",
    "experimentrun": "arn:${Partition}:svc:${Region}:${Account}:application/${ApplicationId}/experimentdefinition/"
                     "${ExperimentDefinitionId}/experimentrun/${ExperimentRunNumber}",
    "appmonitor": "arn:${Partition}:svc:${Region}:${Account}:appmonitor/${Name}",
    "object": "arn:${Partition}:svc:${Region}:${Account}:${BucketName}/${ObjectName}",
}


def test_a_route_spelling_a_format_of_the_namespace_fills_its_variables():
    # AppConfig's `GetConfiguration` route spells the `configuration` type's path in plural segments, so its
    # `Configuration` is that format's `${ConfigurationProfileId}`, which then fills the configuration profile it gets.
    spelled = r.spelled_variables(spelling_model(
        "/applications/{Application}/environments/{Environment}/configurations/{Configuration}",
        {"Application": "String", "Environment": "String", "Configuration": "String"}), "GetThing", APPCONFIG_FORMATS)
    assert spelled == {"ApplicationId": "Application", "ConfigurationProfileId": "Configuration",
                       "EnvironmentId": "Environment"}
    assert r.resources_for("svc:GetConfiguration", ["configurationprofile"], APPCONFIG_FORMATS,
                           members("Application", "Environment", "Configuration"), spelled=spelled) == [
        {"type": "configurationprofile", "fill": {"ApplicationId": "Application",
                                                  "ConfigurationProfileId": "Configuration"}}]
    # A route may add literal segments after the path it spells (`/stop`), and a number fills its variable.
    assert r.spelled_variables(spelling_model(
        "/applications/{ApplicationIdentifier}/experimentdefinitions/{ExperimentDefinitionIdentifier}/"
        "experimentruns/{Run}/stop",
        {"ApplicationIdentifier": "String", "ExperimentDefinitionIdentifier": "String", "Run": "Integer"}),
        "GetThing", APPCONFIG_FORMATS) == {"ApplicationId": "ApplicationIdentifier",
                                           "ExperimentDefinitionId": "ExperimentDefinitionIdentifier",
                                           "ExperimentRunNumber": "Run"}


def test_a_route_spells_only_a_path_of_two_words_each_with_a_variable_of_its_labels_kind():
    # One word and its variable says too little: RUM's `/appmonitors/{Id}` is no `appmonitor/${Name}`.
    assert r.spelled_variables(spelling_model("/appmonitors/{Name}", {"Name": "String"}), "GetThing",
                               APPCONFIG_FORMATS) == {}
    # Nor does a path of no words: S3's `/{Bucket}/{Key+}` beside `${BucketName}/${ObjectName}`.
    assert r.spelled_variables(spelling_model("/{Bucket}/{Key+}", {"Bucket": "String", "Key": "String"}),
                               "GetThing", APPCONFIG_FORMATS) == {}
    # A label of another kind than its variable's says the route spells some other path, and so does a label between
    # the words it spells.
    assert r.spelled_variables(spelling_model(
        "/applications/{ApplicationName}/environments/{EnvironmentId}/configurations/{ConfigurationId}",
        {"ApplicationName": "String", "EnvironmentId": "String", "ConfigurationId": "String"}), "GetThing",
        APPCONFIG_FORMATS) == {}
    assert r.spelled_variables(spelling_model(
        "/applications/{Application}/{Stage}/environments/{Environment}/configurations/{Configuration}",
        {"Application": "String", "Stage": "String", "Environment": "String", "Configuration": "String"}),
        "GetThing", APPCONFIG_FORMATS) == {}


def test_an_arn_patterns_type_words_and_a_clients_versioned_twin():
    assert r.pattern_words("arn:aws:svc:[a-z0-9-]+:([0-9]{12}):(bus-v2|subscriber|source-v2\\/(a|b))\\/[A-Za-z]+") == {
        "bus-v2", "subscriber", "source-v2"}
    assert r.pattern_words("(arn:aws[\\w-]*:svc:[a-z]+:[0-9]{12}:bus\\/)?[A-Za-z]+") == {"bus"}
    # An optional account gives each type word in an alternative of its own (Bedrock's taggable ARNs).
    assert r.pattern_words("(^arn:aws:svc:[a-z0-9-]{1,20}:[0-9]{12}:model/(imported)/[a-z0-9]{12}$)|"
                           "(^arn:aws:svc:[a-z0-9-]{1,20}:([0-9]{12}|)((:(job|model)/[a-z0-9]+$)|(:guardrail/[a-z0-9]+$)|"
                           "(:(profile|app-profile)/[a-z0-9]+$)))") == {"model", "job", "guardrail", "profile", "app-profile"}
    formats = {"bus": "arn:${Partition}:svc:${Region}:${Account}:bus/${BusName}",
               "busv2": "arn:${Partition}:svc:${Region}:${Account}:busv2/${BusName}/${OpaqueId}"}
    model_ = documented("CreateBus", {"Name": ("String", "The name of the bus.")})
    # A client whose patterns name only the versioned type reads the other as it.
    assert r.narrowed([{"type": "bus", "fill": {"BusName": "Name"}}], {"busv2"}, model_, "CreateBus", formats) == [
        {"type": "busv2", "fill": {"BusName": "Name"}}]
    assert r.narrowed([{"type": "bus", "fill": {"BusName": "Name"}}], {"bus", "busv2"}, model_, "CreateBus", formats) == [
        {"type": "bus", "fill": {"BusName": "Name"}}]


def test_a_lone_resource_id_in_a_rest_request_is_found_by_its_path_labels_and_the_member_named_after_it():
    model_ = documented("DescribeUser", {"AwsAccountId": ("String", "The account."), "Namespace": ("String", "The namespace."),
                                         "UserName": ("String", "The name of the user that you want to describe.")},
                        protocol="rest-json")
    model_["operations"]["DescribeUser"]["http"] = {
        "method": "GET", "requestUri": "/accounts/{AwsAccountId}/namespaces/{Namespace}/users/{UserName}"}
    for name in ("AwsAccountId", "Namespace", "UserName"):
        model_["shapes"]["In"]["members"][name].update(location="uri", locationName=name)
    formats = {"user": "arn:${Partition}:svc:${Region}:${Account}:user/${ResourceId}"}
    assert r.with_documented("svc:DescribeUser", ["user"], formats, {"svc": model_}, []) == [
        {"type": "user", "fill": {}, "find": ["AwsAccountId", "Namespace", "UserName"]}]
    # A member holding the user's ARN names it by that ARN, and its service has nothing to find.
    embeds = documented("GenerateEmbedUrlForRegisteredUser", {"AwsAccountId": ("String", "The account."),
                                                              "UserArn": ("String", "The ARN of the user.")},
                        protocol="rest-json")
    embeds["operations"]["GenerateEmbedUrlForRegisteredUser"]["http"] = {
        "method": "POST", "requestUri": "/accounts/{AwsAccountId}/embed-url/registered-user"}
    embeds["shapes"]["In"]["members"]["AwsAccountId"].update(location="uri", locationName="AwsAccountId")
    held = [{"types": ["user"], "arn": "UserArn"}]
    assert r.with_documented("svc:GenerateEmbedUrlForRegisteredUser", ["user"], formats, {"svc": embeds}, held) == held
    # A label after the member's own names something inside it: a membership's member is not its group's.
    members_ = documented("DescribeGroupMembership", {name: ("String", "A label.") for name in
                                                      ("AwsAccountId", "Namespace", "GroupName", "MemberName")},
                          protocol="rest-json")
    members_["operations"]["DescribeGroupMembership"]["http"] = {
        "method": "GET",
        "requestUri": "/accounts/{AwsAccountId}/namespaces/{Namespace}/groups/{GroupName}/members/{MemberName}"}
    for name in ("AwsAccountId", "Namespace", "GroupName", "MemberName"):
        members_["shapes"]["In"]["members"][name].update(location="uri", locationName=name)
    groups = {"group": "arn:${Partition}:svc:${Region}:${Account}:group/${ResourceId}"}
    found = [{"type": "group", "fill": {}, "find": ["GroupName"]}]
    assert r.with_documented("svc:DescribeGroupMembership", ["group"], groups, {"svc": members_}, found) == [
        {"type": "group", "fill": {}, "find": ["AwsAccountId", "Namespace", "GroupName"]}]


def test_a_resource_id_naming_whatever_the_action_acts_on_reaches_it_through_its_service():
    formats = {"cluster": "arn:${Partition}:svc:${Region}:${Account}:cluster/${ClusterId}",
               "studio": "arn:${Partition}:svc:${Region}:${Account}:studio/${StudioId}"}
    models = {"svc": documented("AddTags", {"ResourceId": ("String", "The resource identifier to tag."),
                                            "ClusterId": ("String", "The cluster that scopes the call.")})}
    # Another member then scopes the call rather than names a resource.
    assert r.with_documented("svc:AddTags", ["cluster", "studio"], formats, models,
                             [{"type": "cluster", "fill": {"ClusterId": "ClusterId"}}]) == [
        {"types": ["cluster", "studio"], "through": "ResourceId"}]


def test_a_resource_id_variable_takes_a_member_named_so_and_a_bare_id_the_member_named_after_the_type():
    # CreateOpsMetadata names `opsmetadata/${ResourceId}` by its `ResourceId`.
    assert r._filling("ResourceId", "opsmetadata", 1, {"ResourceId": "ResourceId", "Tags": "Tags[]"}, set()) == \
        "ResourceId"
    # A QuickSight ingestion's `ResourceId` is its `IngestionId` when no member is named so.
    assert r._filling("ResourceId", "ingestion", 1, {"IngestionId": "IngestionId"}, set()) == "IngestionId"
    # A bare `Id` is whatever the operation is about: the tenant's is its `DistributionTenantId`.
    assert r._filling("Id", "distributiontenant", 1, {"Id": "Id", "DistributionTenantId": "DistributionTenantId"},
                      {"Id"}) == "DistributionTenantId"


def test_vpc_operations_read_vpc_ids_and_stored_tag_keys():
    ec2 = model({"ModifyVpcAttribute": {"VpcId": "String"}}, "ec2")
    formats = {"vpc": "arn:${Partition}:ec2:${Region}:${Account}:vpc/${VpcId}"}
    assert ec2_entry("ModifyVpcAttribute", ["vpc"], formats, ec2)["resources"] == [
        {"type": "vpc", "fill": {"VpcId": "VpcId"}}]
    assert r.resource_tag_keys([{"Name": "ec2", "Resources": [{"Name": "vpc", "ConditionKeys": [
        "aws:ResourceTag/${TagKey}", "ec2:ResourceTag/${TagKey}", "ec2:Region"]}]}], {"ec2": formats}) == {
            "ec2": {"vpc": ["aws:ResourceTag/", "ec2:ResourceTag/"]}}


@pytest.mark.parametrize("operation,kind,variable", [
    ("CreateSubnet", "subnet", "SubnetId"),
    ("CreateRouteTable", "route-table", "RouteTableId"),
    ("CreateSecurityGroup", "security-group", "SecurityGroupId"),
    ("CreateInternetGateway", "internet-gateway", "InternetGatewayId"),
])
def test_network_creates_authorize_new_resource_and_existing_vpc(operation, kind, variable):
    has_parent = operation != "CreateInternetGateway"
    members = {"VpcId": "String"} if has_parent else {}
    ec2 = model({operation: members}, "ec2")
    formats = {kind: f"arn:${{Partition}}:ec2:${{Region}}:${{Account}}:{kind}/${{{variable}}}",
               "vpc": "arn:${Partition}:ec2:${Region}:${Account}:vpc/${VpcId}"}
    types = [kind, "vpc"] if has_parent else [kind]
    entry = ec2_entry(operation, types, formats, ec2)
    expected = [{"type": kind, "fill": {}}]
    if has_parent:
        expected[0]["made"] = True
        expected.append({"type": "vpc", "fill": {"VpcId": "VpcId"}})
    assert entry["resources"] == expected


@pytest.mark.parametrize("documentation,output_id,input_id,expected", [
    ("<p>Allocates an Elastic IP address to your account.</p>", True, False, True),
    ("Allocates a pool for an Elastic IP address.", True, False, False),
    ("Describes an Elastic IP address.", True, False, False),
    ("Allocates an Elastic IP address.", False, False, False),
    ("Allocates an Elastic IP address.", True, True, False),
])
def test_documented_creation_requires_direct_object_and_new_response_id(documentation, output_id, input_id, expected):
    ec2 = model({"AllocateAddress": {"AllocationId": "String"} if input_id else {}}, "ec2")
    ec2["operations"]["AllocateAddress"].update(documentation=documentation, output={"shape": "Out"})
    ec2["shapes"]["Out"] = {"type": "structure", "members": {
        "AllocationId" if output_id else "PublicIp": {"shape": "String"}}}
    formats = {"elastic-ip": "arn:${Partition}:ec2:${Region}:${Account}:elastic-ip/${AllocationId}"}
    assert r.with_documented_creation([], "ec2:AllocateAddress", ["elastic-ip"], formats, {"ec2": ec2}) == (
        [{"type": "elastic-ip", "fill": {}, "made": True}] if expected else [])


@pytest.mark.parametrize("operation,inputs,fill,made", [
    ("SubmitJob", {"jobName": "String"}, {}, True),
    ("SubmitJob", {"jobName": "String", "jobId": "String"}, {}, False),
    ("UpdateJob", {"jobIdentifier": "String"}, {"JobId": "jobIdentifier"}, False),
    ("SubmitJobQueue", {"jobName": "String"}, {}, False),
])
def test_an_operation_of_another_verb_makes_the_type_its_name_gives_where_it_answers_a_new_id(operation, inputs,
                                                                                               fill, made):
    batch = model({operation: inputs}, "batch")
    batch["operations"][operation]["output"] = {"shape": "Out"}
    batch["shapes"]["Out"] = {"type": "structure", "members": {"jobArn": {"shape": "String"},
                                                               "jobId": {"shape": "String"}}}
    formats = {"job": "arn:${Partition}:batch:${Region}:${Account}:job/${JobId}",
               "job-queue": "arn:${Partition}:batch:${Region}:${Account}:job-queue/${JobQueueName}"}
    job = {"type": "job", "fill": fill}
    queue = {"type": "job-queue", "fill": {"JobQueueName": "jobQueue"}}
    assert r.with_made([queue, job], f"batch:{operation}", formats, {"batch": batch}) == (
        [queue, dict(job, made=True)] if made else [queue, job])


def test_ec2_query_names_follow_model_serialization_and_only_read_resource_members():
    ec2 = model({"CreateNetworkInterface": {"Groups": "Strings", "SubnetId": "String", "Ignored": "Strings"}}, "ec2")
    group = ec2["shapes"]["CreateNetworkInterfaceIn"]["members"]["Groups"]
    group["locationName"] = "securityGroupId"
    assert r.ec2_query_members("ec2:CreateNetworkInterface", {"ec2": ec2}, {"Groups", "SubnetId"}) == {
        "Groups[]": "SecurityGroupId"}
    group["queryName"] = "ExactGroupWireName"
    assert r.ec2_query_members("ec2:CreateNetworkInterface", {"ec2": ec2}, {"Groups"}) == {
        "Groups[]": "ExactGroupWireName"}
    ec2["metadata"]["protocol"] = "query"
    assert r.ec2_query_members("ec2:CreateNetworkInterface", {"ec2": ec2}, {"Groups"}) == {}



def test_a_filled_member_botocore_documents_as_several_values_separated_by_commas_is_read_separated():
    ec2 = model({"CreateFleet": {"Configs": "Configs", "SubnetId": "String", "ImageId": "String"}}, "ec2")
    ec2["shapes"].update({
        "Configs": {"type": "list", "member": {"shape": "Config"}},
        "Config": {"type": "structure", "members": {"Overrides": {"shape": "Overrides"}}},
        "Overrides": {"type": "list", "member": {"shape": "Override"}},
        "Override": {"type": "structure", "members": {"SubnetId": {"shape": "String", "documentation": (
            "<p>The IDs of the subnets in which to launch the instances. Separate multiple subnet IDs using commas "
            "(for example, <code>subnet-1234abcdeexample1, subnet-0987cdef6example2</code>).</p>")}}}})
    members = ec2["shapes"]["CreateFleetIn"]["members"]
    members["SubnetId"]["documentation"] = ("<p>The IDs of the subnets. To specify multiple subnets, separate them "
                                            "using commas; for example, \"subnet-1, subnet-2\".</p>")
    members["ImageId"]["documentation"] = "<p>The ID of the AMI.</p>"
    resources = [{"type": "subnet", "fill": {"SubnetId": "Configs[].Overrides[].SubnetId"}},
                 {"type": "subnet", "fill": {"SubnetId": "SubnetId"}},
                 {"type": "image", "fill": {"ImageId": "ImageId"}}]
    assert r.separated_members("ec2:CreateFleet", {"ec2": ec2}, resources) == {
        "Configs[].Overrides[].SubnetId": ",", "SubnetId": ","}
    # A member no resource fills from is not read, documented so or not.
    assert r.separated_members("ec2:CreateFleet", {"ec2": ec2}, resources[2:]) == {}


def test_separated_members_are_paths_a_resource_of_the_operation_fills_from_with_a_comma():
    document = good_document()
    document["operations"]["svc:B"]["separated"] = {"Names[]": ","}
    assert r.validate(document) == []
    for separated in ({"Other": ","}, {"Names[]": ";"}, {}, ["Names[]"]):
        document["operations"]["svc:B"]["separated"] = separated
        assert any("separated" in problem for problem in r.validate(document)), separated


def launch_model() -> dict:
    """An EC2 model whose RunInstances takes security groups and a subnet at its top level or on each network
    interface, as botocore's does."""
    ec2 = model({"RunInstances": {"SecurityGroupIds": "SecurityGroupIdList", "SubnetId": "SubnetId",
                                  "NetworkInterfaces": "Interfaces"}}, "ec2")
    ec2["shapes"].update({
        "SecurityGroupId": {"type": "string"}, "SubnetId": {"type": "string"},
        "SecurityGroupIdList": {"type": "list", "member": {"shape": "SecurityGroupId", "locationName": "SecurityGroupId"}},
        "Interfaces": {"type": "list", "member": {"shape": "Interface", "locationName": "item"}},
        "Interface": {"type": "structure", "members": {
            "Groups": {"shape": "SecurityGroupIdList", "locationName": "SecurityGroupId"},
            "SubnetId": {"shape": "String", "locationName": "subnetId"},
            "Description": {"shape": "String"}}}})
    members = ec2["shapes"]["RunInstancesIn"]["members"]
    members["NetworkInterfaces"]["locationName"] = "networkInterface"
    for name, things in (("SecurityGroupIds", "security groups"), ("SubnetId", "subnets")):
        members[name]["documentation"] = (f"<p>If you specify a network interface, you must specify any {things} as "
                                          "part of the network interface instead of using this parameter.</p>")
    return ec2


def test_a_member_documented_as_given_on_each_element_of_a_list_instead_is_read_there_too():
    ec2 = launch_model()
    assert r.instead_fields({"ec2": ec2}, "RunInstances") == {
        "SecurityGroupIds[]": ["NetworkInterfaces[].Groups[]"], "SubnetId": ["NetworkInterfaces[].SubnetId"]}
    resources = [{"type": "security-group", "fill": {"SecurityGroupId": "SecurityGroupIds[]"}},
                 {"type": "subnet", "fill": {"SubnetId": "SubnetId"}}]
    assert r.with_instead_fields(resources, r.instead_fields({"ec2": ec2}, "RunInstances")) == resources + [
        {"type": "security-group", "fill": {"SecurityGroupId": "NetworkInterfaces[].Groups[]"}},
        {"type": "subnet", "fill": {"SubnetId": "NetworkInterfaces[].SubnetId"}}]
    # A member documented otherwise is read at its own path alone.
    ec2["shapes"]["RunInstancesIn"]["members"]["SubnetId"]["documentation"] = "<p>The ID of the subnet.</p>"
    assert "SubnetId" not in r.instead_fields({"ec2": ec2}, "RunInstances")


def test_ec2_query_names_each_step_of_a_path_into_a_list_of_structures():
    ec2 = launch_model()
    paths = {"NetworkInterfaces[].Groups[]", "NetworkInterfaces[].SubnetId", "NetworkInterfaces[].Description",
             "NetworkInterfaces[].Missing", "SubnetId.Field"}
    assert r.ec2_query_members("ec2:RunInstances", {"ec2": ec2}, {"NetworkInterfaces"}, paths) == {
        "NetworkInterfaces[].Groups[]": "NetworkInterface.SecurityGroupId",
        "NetworkInterfaces[].SubnetId": "NetworkInterface.SubnetId",
        "NetworkInterfaces[].Description": "NetworkInterface.Description"}
    assert r._paths([{"fill": {"SubnetId": "NetworkInterfaces[].SubnetId"}}, {"arn": "Placement.HostArn"}]) == {
        "NetworkInterfaces[].SubnetId", "Placement.HostArn"}


def test_each_path_into_a_member_a_renamed_path_starts_from_is_named_too():
    # The reader takes a member any path of which is renamed by the named paths alone: RequestSpotInstances'
    # `LaunchSpecification.ImageId` is named as sent beside its block device mappings' snapshot.
    ec2 = model({"RequestSpotInstances": {"LaunchSpecification": "Spec", "Placement": "Place"}}, "ec2")
    ec2["shapes"].update({
        "Spec": {"type": "structure", "members": {"ImageId": {"shape": "String"},
                                                  "BlockDeviceMappings": {"shape": "Mappings",
                                                                          "locationName": "blockDeviceMapping"}}},
        "Mappings": {"type": "list", "member": {"shape": "Mapping", "locationName": "item"}},
        "Mapping": {"type": "structure", "members": {"SnapshotId": {"shape": "String"}}},
        "Place": {"type": "structure", "members": {"GroupName": {"shape": "String"}}}})
    paths = {"LaunchSpecification.ImageId", "Placement.GroupName"}
    assert r.ec2_query_members("ec2:RequestSpotInstances", {"ec2": ec2}, set(), paths) == {}
    assert r.ec2_query_members("ec2:RequestSpotInstances", {"ec2": ec2}, set(),
                               paths | {"LaunchSpecification.BlockDeviceMappings[].SnapshotId"}) == {
        "LaunchSpecification.BlockDeviceMappings[].SnapshotId": "LaunchSpecification.BlockDeviceMapping.SnapshotId",
        "LaunchSpecification.ImageId": "LaunchSpecification.ImageId"}

def test_a_typed_list_is_the_targets_only_when_the_request_names_nothing_else_the_action_acts_on():
    ec2 = model({"Launch": {"SecurityGroupIds": "Strings", "ImageId": "String"},
                 "ApplyGroups": {"SecurityGroupIds": "Strings"},
                 "AnnotateResources": {"Resources": "Strings"}}, "ec2")
    formats = {"security-group": "arn:${Partition}:ec2:${Region}:${Account}:security-group/${SecurityGroupId}",
               "image": "arn:${Partition}:ec2:${Region}::image/${ImageId}"}
    known = {"security-group": "sg-"}
    # A launch's groups sit beside its image: the ordinary rules read both, and the groups are not its targets.
    launch = r.entry_for("ec2:Launch", {"action": "ec2:Launch", "types": ["image", "security-group"]},
                         formats, {"ec2": ec2}, known)
    assert "targets" not in launch
    assert {"type": "image", "fill": {"ImageId": "ImageId"}} in launch["resources"]
    applied = r.entry_for("ec2:ApplyGroups", {"action": "ec2:ApplyGroups", "types": ["security-group"]},
                          formats, {"ec2": ec2}, known)
    assert applied["targets"] == {"member": "SecurityGroupIds[]", "query": "SecurityGroupIds",
                                  "prefixes": {"security-group": "sg-"}}
    tags = r.entry_for("ec2:AnnotateResources", {"action": "ec2:AnnotateResources", "types": ["security-group"]},
                       formats, {"ec2": ec2}, known)
    assert tags["targets"]["prefixes"] == {"security-group": "sg-"}


def test_a_list_inside_a_top_level_structure_is_read_unless_it_holds_what_is_left_out_or_arns():
    ec2 = model({"CreateSnapshots": {"InstanceSpecification": "Specification"}}, "ec2")
    ec2["shapes"]["Arn"] = {"type": "string", "pattern": "^arn:aws[-a-z]*:ec2:[a-z0-9-]+:[0-9]{12}:volume/.+$"}
    ec2["shapes"]["Arns"] = {"type": "list", "member": {"shape": "Arn"}}
    ec2["shapes"]["Specification"] = {"type": "structure", "members": {
        "InstanceId": {"shape": "String"},
        # ImportInstance's `LaunchSpecification.GroupIds`, a list of what the operation acts on.
        "GroupIds": {"shape": "Strings", "documentation": "<p>The security group IDs.</p>"},
        # CreateSnapshots' own, left out by its name and by its documentation.
        "ExcludeDataVolumeIds": {"shape": "Strings", "documentation": "<p>The IDs of the data (non-root) volumes to "
                                                                      "exclude from the multi-volume snapshot set.</p>"},
        "SkippedVolumeIds": {"shape": "Strings", "documentation": "<p>The volume IDs to exclude.</p>"},
        # ARNs, by the element's pattern or by the documentation (DSQL's peer clusters).
        "VolumeArns": {"shape": "Arns"},
        "Clusters": {"shape": "Strings", "documentation": "<p>The Amazon Resource Names (ARNs) of the clusters.</p>"}}}
    found = r.documented_members({"ec2": ec2}, "CreateSnapshots")
    assert "InstanceSpecification.InstanceId" in found
    assert found["InstanceSpecification.GroupIds"]["path"] == "InstanceSpecification.GroupIds[]"
    for left in ("ExcludeDataVolumeIds", "SkippedVolumeIds", "VolumeArns", "Clusters"):
        assert f"InstanceSpecification.{left}" not in found, left


def test_lists_of_several_types_are_read_by_the_ordinary_rules():
    ec2 = model({"CreateEndpoint": {"RouteTableIds": "Strings", "SecurityGroupIds": "Strings"}}, "ec2")
    formats = {"route-table": "arn:${Partition}:ec2:${Region}:${Account}:route-table/${RouteTableId}",
               "security-group": "arn:${Partition}:ec2:${Region}:${Account}:security-group/${SecurityGroupId}"}
    entry = r.entry_for("ec2:CreateEndpoint", {"action": "ec2:CreateEndpoint", "types": ["route-table", "security-group"]},
                        formats, {"ec2": ec2}, {"route-table": "rtb-", "security-group": "sg-"})
    assert "targets" not in entry
    assert {kind for resource in entry["resources"] for kind in r._kinds(resource)} == {"route-table", "security-group"}


@pytest.mark.parametrize("operation,members,kinds", [
    ("AssociateAddress", {"AllocationId": "String", "InstanceId": "String", "NetworkInterfaceId": "String"},
     ["elastic-ip", "instance", "network-interface"]),
    ("ReleaseAddress", {"AllocationId": "String"}, ["elastic-ip"]),
])
def test_eip_operations_read_scalar_targets_from_models(operation, members, kinds):
    variables = {"elastic-ip": "AllocationId", "instance": "InstanceId", "network-interface": "NetworkInterfaceId"}
    formats = {kind: f"arn:${{Partition}}:ec2:${{Region}}:${{Account}}:{kind}/${{{variables[kind]}}}" for kind in kinds}
    ec2 = model({operation: members}, "ec2")
    entry = ec2_entry(operation, kinds, formats, ec2)
    assert entry["resources"] == [{"type": kind, "fill": {variables[kind]: variables[kind]}} for kind in kinds]


@pytest.mark.parametrize("documentation,expected", [
    ("<p>The resource to tag. This value is an Amazon Resource Name (ARN).</p>", True),
    ("<p>This value is an Amazon Resource Name (ARN).</p>", True),
    ("<p>The resource to tag. This value is an Amazon Resource Name (ARN) or a name.</p>", False),
    ("<p>The resource to tag. This value can be an Amazon Resource Name (ARN).</p>", False),
    ("<p>The resource to tag. Its parent is an Amazon Resource Name (ARN).</p>", False),
])
def test_an_explicit_arn_value_sentence_identifies_the_request_resource(documentation, expected):
    modeled = model({"AddTagsToResource": {"ResourceName": "String"}}, protocol="query")
    modeled["shapes"]["AddTagsToResourceIn"]["members"]["ResourceName"]["documentation"] = documentation
    result = r.with_documented("svc:AddTagsToResource", ["thing", "pool"], FORMATS, {"svc": modeled}, [])
    assert result == ([{"types": ["thing", "pool"], "arn": "ResourceName"}] if expected else [])


@pytest.mark.parametrize("documentation,expected", [
    ("<p>The client or application. This value is an application ARN that has OAuth grants configured.</p>",
     ["application"]),
    ("<p>This value is a pool ARN.</p>", ["pool"]),
    ("<p>The client or application. This value is a client ARN that has OAuth grants configured.</p>", []),
    ("<p>The client or application. This value can be an application ARN.</p>", []),
    ("<p>The client or application. This value is an application ARN or a name.</p>", []),
])
def test_an_arn_value_sentence_naming_a_type_identifies_that_type_s_resource(documentation, expected):
    """botocore's `CreateTokenWithIAM` documents its `clientId` as "This value is an application ARN that has OAuth
    grants configured": the ARN of the type the sentence names, of those the action acts on, and of no other."""
    formats = {"application": "arn:${Partition}:sso::${Account}:application/${InstanceId}/${ApplicationId}",
               "pool": "arn:${Partition}:svc:${Region}:${Account}:pool/${PoolName}"}
    modeled = model({"CreateTokenWithIAM": {"ClientId": "String"}}, protocol="query")
    modeled["shapes"]["CreateTokenWithIAMIn"]["members"]["ClientId"]["documentation"] = documentation
    result = r.with_documented("svc:CreateTokenWithIAM", ["application", "pool"], formats, {"svc": modeled}, [])
    assert result == ([{"types": expected, "arn": "ClientId"}] if expected else [])


def test_the_vendored_table_reads_create_token_with_iam_on_the_application_its_client_id_names():
    entry = json.loads(r.OUTPUT.read_text(encoding="utf-8"))["operations"]["sso-oauth:CreateTokenWithIAM"]
    assert [{key: resource[key] for key in ("types", "arn")} for resource in entry["resources"]] == [
        {"types": ["Application"], "arn": "clientId"}]


def test_the_vendored_table_reads_the_cluster_service_and_daemon_keys_from_the_arns_ecs_records_hold():
    keys = json.loads(r.OUTPUT.read_text(encoding="utf-8"))["resourceKeys"]
    by_service = {"ecs:cluster": {"member": "clusterArn"}, "ecs:service": {"member": "serviceArn"}}
    assert keys["ecs"] == {
        "daemon-deployment": {"ecs:cluster": {"member": "clusterArn"}},
        "daemon-revision": {"ecs:cluster": {"member": "clusterArn"}, "ecs:daemon": {"member": "daemonArn"}},
        "service-deployment": by_service, "service-revision": by_service}
    assert keys["ec2"]["capacity-reservation"]["ec2:PlacementGroup"] == {"member": "PlacementGroupArn"}


def test_a_creates_subject_can_be_its_sole_arn_variable_for_an_abbreviated_type():
    formats = {"db": "arn:${Partition}:svc:${Region}:${Account}:db:${DbInstanceName}",
               "pg": "arn:${Partition}:svc:${Region}:${Account}:pg:${ParameterGroupName}"}
    database = {"type": "db", "fill": {"DbInstanceName": "DBInstanceIdentifier"}}
    group = {"type": "pg", "fill": {"ParameterGroupName": "DBParameterGroupName"}}
    assert r.with_made([database, group], "svc:CreateDBInstance", formats) == [dict(database, made=True), group]
    assert r.with_made([database, group], "svc:ModifyDBInstance", formats) == [database, group]


def test_a_key_whose_row_gives_it_the_tags_attached_to_a_resource_is_the_tag_of_the_one_type_listing_it():
    """RDS's rows say `rds:pg-tag/${TagKey}` holds "the tag attached to a DB parameter group", and `rds:req-tag/` the
    tags "that can be used to tag a resource", which no resource holds."""
    formats = {"rds": {"pg": "arn:${Partition}:rds:${Region}:${Account}:pg:${PgName}",
                       "db": "arn:${Partition}:rds:${Region}:${Account}:db:${DbInstanceName}"}}
    documents = [{"Name": "rds", "Resources": [{"Name": "pg", "ConditionKeys": [
        "aws:ResourceTag/${TagKey}", "rds:pg-tag/${TagKey}", "rds:pg-tag/tag-key",
        "rds:req-tag/${TagKey}", "rds:new-tag/${TagKey}", "other:pg-tag/${TagKey}", "rds:pg-tag/Owner"]}]}]
    assert r.resource_tag_keys(documents, formats) == {"rds": {"pg": ["aws:ResourceTag/", "rds:pg-tag/"]}}
    documents[0]["Resources"].append({"Name": "db", "ConditionKeys": ["rds:pg-tag/${TagKey}"]})
    with pytest.raises(ValueError, match="rds:pg-tag/.*on several types"):
        r.resource_tag_keys(documents, formats)


def test_the_vendored_table_reads_a_db_instances_keys_from_its_record():
    keys = json.loads(r.OUTPUT.read_text(encoding="utf-8"))["resourceKeys"]["rds"]
    assert list(keys) == ["db"]
    assert keys["db"]["rds:DatabaseClass"] == {"member": "DBInstanceClass", "requestFirst": True}
    assert keys["db"]["rds:Piops"] == {"member": "Iops", "unset": "0", "requestFirst": True}


def test_a_key_in_the_format_a_vendored_page_gives_is_the_tag_of_the_one_type_listing_it(tmp_path, monkeypatch):
    """The DMS User Guide gives the format `dms:{resource type}-tag/{tag key}`, a key that "matches a resource with the
    given tag": each key of the format is the stored-tag prefix of the one type the reference lists it on. The word
    the format keeps for a request's tags (`dms:req-tag/`), a key of another namespace or spelling and a key naming
    one tag key are not read, nor a key of the format in a namespace with no source; a key of the format listed on two
    types, or a source giving another namespace's format, is refused."""
    source = tmp_path / "dms-tag-keys.json"
    vendored = {"_source": {"fetcher": "tools/aws/fetch_dms_tag_keys.py"}, "namespace": "dms", "prefix": "dms:",
                "suffix": "-tag/", "request": {"type": "req"}}
    source.write_text(json.dumps(vendored), encoding="utf-8")
    monkeypatch.setattr(r, "TAG_KEY_FORMAT_SOURCES", {"dms": source})
    formats = {"dms": {"ReplicationInstance": "arn:${Partition}:dms:${Region}:${Account}:rep:${resourcename}",
                       "Endpoint": "arn:${Partition}:dms:${Region}:${Account}:endpoint:${resourcename}"},
               "rds": {"pg": "arn:${Partition}:rds:${Region}:${Account}:pg:${PgName}"}}
    documents = [{"Name": "dms", "Resources": [
        {"Name": "ReplicationInstance", "ConditionKeys": [
            "aws:ResourceTag/${TagKey}", "dms:rep-tag/${TagKey}", "dms:req-tag/${TagKey}", "dms:rep-tag/stage",
            "other:rep-tag/${TagKey}", "dms:Rep-tag/${TagKey}", "dms:rep-label/${TagKey}"]},
        {"Name": "Endpoint", "ConditionKeys": ["dms:endpoint-tag/tag-key"]}]},
        {"Name": "rds", "Resources": [{"Name": "pg", "ConditionKeys": ["rds:pg-tag/${TagKey}", "rds:par-tag/${TagKey}"]}]}]
    assert r.resource_tag_keys(documents, formats) == {
        "dms": {"Endpoint": ["dms:endpoint-tag/"], "ReplicationInstance": ["aws:ResourceTag/", "dms:rep-tag/"]},
        "rds": {"pg": ["rds:pg-tag/"]}}
    assert r.tag_key_formats(formats) == {"dms": {"prefix": "dms:", "suffix": "-tag/", "request": "req"}}
    assert r.tag_key_formats({"rds": formats["rds"]}) == {}
    documents[0]["Resources"][1]["ConditionKeys"].append("dms:rep-tag/${TagKey}")
    with pytest.raises(ValueError, match="on several types"):
        r.resource_tag_keys(documents, formats)
    source.write_text(json.dumps(dict(vendored, namespace="rds", prefix="rds:")), encoding="utf-8")
    with pytest.raises(ValueError, match="fetch_dms_tag_keys"):
        r.resource_tag_keys(documents, formats)


def test_a_key_in_a_tag_key_format_needs_the_format_and_the_format_its_namespace():
    table = json.loads(r.OUTPUT.read_text(encoding="utf-8"))
    keys = "resourceTagKeys is not stored-tag prefixes for supported resource types, a vendored tagging key held by one"
    written = ("tagKeyFormats is not the part of a key for a resource's tag before and after its resource type, and "
               "the word naming a request's tags there, of supported namespaces")
    assert table["resourceTagKeys"]["dms"]["ReplicationInstance"] == ["aws:ResourceTag/", "dms:rep-tag/"]
    assert table["tagKeyFormats"] == {"dms": {"prefix": "dms:", "suffix": "-tag/", "request": "req"}}
    assert keys not in r.validate(table) and written not in r.validate(table)
    for wrong in (["aws:ResourceTag/", "dms:req-tag/"], ["aws:ResourceTag/", "dms:Rep-tag/"],
                  ["aws:ResourceTag/", "rds:rep-tag/"], ["aws:ResourceTag/", "dms:rep-label/"]):
        changed = json.loads(json.dumps(table))
        changed["resourceTagKeys"]["dms"]["ReplicationInstance"] = wrong
        assert keys in r.validate(changed), wrong
    without = json.loads(json.dumps(table))
    del without["tagKeyFormats"]
    assert keys in r.validate(without)
    for wrong in ({"dms": {"prefix": "rds:", "suffix": "-tag/", "request": "req"}},
                  {"nowhere": {"prefix": "nowhere:", "suffix": "-tag/", "request": "req"}},
                  {"dms": {"prefix": "dms:", "suffix": "tag/", "request": "req"}},
                  {"dms": {"prefix": "dms:", "suffix": "-tag/"}},
                  {"dms": {"prefix": "dms:", "suffix": "-tag/", "request": "Req"}}, []):
        changed = json.loads(json.dumps(table))
        changed["tagKeyFormats"] = wrong
        assert written in r.validate(changed), wrong


def test_a_vendored_tagging_key_holds_the_tags_of_the_type_the_others_it_is_listed_on_lie_in(monkeypatch):
    # The guide says `s3:BucketTag/` grants "permissions to specific data in buckets using tags": listed on the bucket
    # and on its objects, whose paths continue the bucket's, it holds the bucket's tags on both. An access point's object
    # lies in its access point's path, and in no bucket's; a key no vendored page gives is not read.
    monkeypatch.setattr(r, "typed_tag_prefixes", lambda: {"s3": ("s3:BucketTag/", "s3:AccessPointTag/")})
    formats = {"s3": {
        "bucket": "arn:${Partition}:s3:::${BucketName}",
        "object": "arn:${Partition}:s3:::${BucketName}/${ObjectName}",
        "accesspoint": "arn:${Partition}:s3:${Region}:${Account}:accesspoint/${AccessPointName}",
        "accesspointobject": "arn:${Partition}:s3:${Region}:${Account}:accesspoint/${AccessPointName}/object/"
                             "${ObjectName}"}}
    tagged = ["aws:ResourceTag/${TagKey}", "s3:BucketTag/${TagKey}"]
    keys = {"bucket": tagged + ["s3:WidgetTag/${TagKey}", "other:BucketTag/${TagKey}"], "object": tagged,
            "accesspoint": ["aws:ResourceTag/${TagKey}", "s3:AccessPointTag/tag-key"],
            "accesspointobject": tagged + ["s3:AccessPointTag/${TagKey}"]}
    documents = [{"Name": "s3", "Resources": [{"Name": kind, "ARNFormats": [formats["s3"][kind]],
                                               "ConditionKeys": keys[kind]} for kind in keys]}]
    assert r.resource_tag_keys(documents, formats) == {"s3": {
        "accesspoint": ["aws:ResourceTag/", "s3:AccessPointTag/"], "accesspointobject": ["aws:ResourceTag/"],
        "bucket": ["aws:ResourceTag/", "s3:BucketTag/"], "object": ["aws:ResourceTag/"]}}
    assert r.container_tag_keys(documents, formats) == {"s3": {
        "accesspointobject": {"s3:AccessPointTag/": {
            "type": "accesspoint", "arn": "arn:${Partition}:s3:${Region}:${Account}:accesspoint/${AccessPointName}"}},
        "object": {"s3:BucketTag/": {"type": "bucket", "arn": "arn:${Partition}:s3:::${BucketName}"}}}}
    # Listed on one type alone, it holds that type's tags; on types none of which another lies in, it is refused.
    alone = [{"Name": "s3", "Resources": [{"Name": "bucket", "ARNFormats": [formats["s3"]["bucket"]],
                                           "ConditionKeys": tagged}]}]
    assert r.held_tag_keys(alone[0]) == {"s3:buckettag/": "bucket"}
    apart = [{"Name": "s3", "Resources": [{"Name": kind, "ARNFormats": [formats["s3"][kind]], "ConditionKeys": tagged}
                                          for kind in ("bucket", "accesspoint")]}]
    with pytest.raises(ValueError, match="lists s3:BucketTag/ on .*not one whose tags it holds"):
        r.held_tag_keys(apart[0])


def test_the_vendored_tagging_pages_give_the_keys_the_table_reads():
    import fetch_s3_typed_tag_keys
    vendored = json.loads(fetch_s3_typed_tag_keys.OUTPUT.read_text(encoding="utf-8"))
    assert [entry["prefix"] for entry in vendored["keys"]] == [
        "s3:AccessPointTag/", "s3:BucketTag/", "s3express:AccessPointTag/", "s3express:BucketTag/",
        "s3tables:TableBucketTag/", "s3vectors:VectorBucketTag/"]
    assert r.typed_tag_prefixes()["s3tables"] == ("s3tables:TableBucketTag/",)


def test_the_vendored_table_reads_the_bucket_tag_keys_of_s3_s3_tables_and_s3_vectors():
    table = json.loads(r.OUTPUT.read_text(encoding="utf-8"))
    assert table["resourceTagKeys"]["s3"]["bucket"] == ["aws:ResourceTag/", "s3:BucketTag/"]
    assert table["containerTagKeys"]["s3"]["object"] == {
        "s3:BucketTag/": {"type": "bucket", "arn": "arn:${Partition}:s3:::${BucketName}"}}
    assert table["containerTagKeys"]["s3tables"]["Table"]["s3tables:TableBucketTag/"]["type"] == "TableBucket"
    assert table["containerTagKeys"]["s3vectors"]["Index"]["s3vectors:VectorBucketTag/"]["type"] == "VectorBucket"


def test_a_container_tag_key_must_name_the_type_whose_path_its_types_continues():
    table = json.loads(r.OUTPUT.read_text(encoding="utf-8"))
    refused = ("containerTagKeys is not the prefixes of vendored tagging keys of a type a supported type lies in, each "
               "among that type's resourceTagKeys")
    assert refused not in r.validate(table)
    # The last pairs a vendored key with a type whose path the object's continues but whose tags it does not hold:
    # resourceTagKeys gives the bucket `s3:BucketTag/`, not `s3:AccessPointTag/`.
    for wrong in ({"s3:BucketTag/": {"type": "bucket", "arn": "arn:${Partition}:s3:::other"}},
                  {"s3:ObjectTag/": {"type": "bucket", "arn": "arn:${Partition}:s3:::${BucketName}"}},
                  {"s3:ObjectTag/": {"type": "object", "arn": "arn:${Partition}:s3:::${BucketName}/${ObjectName}"}},
                  {"s3:AccessPointTag/": {"type": "bucket", "arn": "arn:${Partition}:s3:::${BucketName}"}}):
        changed = json.loads(json.dumps(table))
        changed["containerTagKeys"]["s3"]["object"] = wrong
        assert refused in r.validate(changed), wrong


EB_FORMATS = {"application": "arn:${Partition}:elasticbeanstalk:${Region}:${Account}:application/${ApplicationName}",
              "environment": "arn:${Partition}:elasticbeanstalk:${Region}:${Account}:environment/${ApplicationName}/"
                             "${EnvironmentName}",
              "platform": "arn:${Partition}:elasticbeanstalk:${Region}::platform/${PlatformNameWithVersion}"}


def test_a_key_a_vendored_source_says_holds_the_resource_containing_a_type_s_is_that_resource_s_arn():
    # The Elastic Beanstalk developer guide: `InApplication` "Specifies the application that contains the resource
    # that the action operates on", listed by the Service Reference on an environment.
    document = {"Name": "elasticbeanstalk", "Resources": [
        {"Name": "environment", "ConditionKeys": ["aws:ResourceTag/${TagKey}", "elasticbeanstalk:InApplication"]},
        {"Name": "application", "ConditionKeys": ["aws:ResourceTag/${TagKey}"]}]}
    assert r.container_keys([document], {"elasticbeanstalk": EB_FORMATS}) == {"elasticbeanstalk": {"environment": {
        "elasticbeanstalk:InApplication": {"type": "application", "arn": EB_FORMATS["application"]}}}}
    # A namespace with no such source has none, and a type listing the key that no type contains so is refused.
    assert r.container_keys([dict(document, Name="other")], {"other": EB_FORMATS}) == {}
    for kind in ("platform", "application"):
        listed = dict(document, Resources=[{"Name": kind, "ConditionKeys": ["elasticbeanstalk:InApplication"]}])
        with pytest.raises(ValueError, match="which no other type whose variables its format has is"):
            r.container_keys([listed], {"elasticbeanstalk": EB_FORMATS})


def test_a_container_key_must_hold_the_arn_of_the_type_its_source_names():
    table = json.loads(r.OUTPUT.read_text(encoding="utf-8"))
    refused = ("containerKeys is not the keys a vendored source says hold the resource containing a type's, each with "
               "the type of that resource its format has the variables of")
    assert table["containerKeys"]["elasticbeanstalk"]["environment"] == {"elasticbeanstalk:InApplication": {
        "type": "application", "arn": table["arnFormats"]["elasticbeanstalk"]["application"]}}
    assert refused not in r.validate(table)
    formats = table["arnFormats"]["elasticbeanstalk"]
    for wrong in ({"elasticbeanstalk:InApplication": {"type": "application", "arn": "arn:${Partition}:other"}},
                  {"elasticbeanstalk:InApplication": {"type": "platform", "arn": formats["platform"]}},
                  {"elasticbeanstalk:FromEnvironment": {"type": "application", "arn": formats["application"]}}):
        changed = json.loads(json.dumps(table))
        changed["containerKeys"]["elasticbeanstalk"]["environment"] = wrong
        assert refused in r.validate(changed), wrong


def test_a_type_s_own_tagging_key_is_one_a_vendored_page_gives_and_one_type_holds():
    # A key named after its type is not read by its name: `s3:ObjectTag/` no vendored page gives is refused, and so is
    # `s3:BucketTag/`, which the bucket holds, given to an access point as well.
    table = json.loads(r.OUTPUT.read_text(encoding="utf-8"))
    refused = ("resourceTagKeys is not stored-tag prefixes for supported resource types, a vendored tagging key held "
               "by one")
    assert refused not in r.validate(table)
    for kind, keys in (("object", ["aws:ResourceTag/", "s3:ObjectTag/"]),
                       ("accesspoint", ["aws:ResourceTag/", "s3:AccessPointTag/", "s3:BucketTag/"])):
        changed = json.loads(json.dumps(table))
        changed["resourceTagKeys"]["s3"][kind] = keys
        assert refused in r.validate(changed), kind


def test_distinct_qualified_parameter_groups_do_not_collapse_to_one_ambiguous_member():
    formats = {"cluster-pg": "arn:${Partition}:rds:${Region}:${Account}:cluster-pg:${ClusterParameterGroupName}",
               "pg": "arn:${Partition}:rds:${Region}:${Account}:pg:${ParameterGroupName}"}
    assert r.resources_for("rds:ModifyDBCluster", ["cluster-pg", "pg"], formats,
            members("DBClusterParameterGroupName", "DBInstanceParameterGroupName")) == [
        {"type": "cluster-pg", "fill": {"ClusterParameterGroupName": "DBClusterParameterGroupName"}},
        {"type": "pg", "fill": {"ParameterGroupName": "DBInstanceParameterGroupName"}}]
    assert r.resources_for("rds:ModifyDBCluster", ["cluster-pg", "pg"], formats,
            members("DBClusterParameterGroupName")) == [
        {"type": "cluster-pg", "fill": {"ClusterParameterGroupName": "DBClusterParameterGroupName"}}]


def test_a_shorter_member_is_not_reserved_for_a_more_qualified_variable():
    formats = {"subnet": "arn:${Partition}:ec2:${Region}:${Account}:subnet/${SubnetId}",
               "secondary-subnet": "arn:${Partition}:ec2:${Region}:${Account}:secondary-subnet/${SecondarySubnetId}"}
    assert r.resources_for("ec2:RunInstances", ["subnet", "secondary-subnet"], formats,
            members("SubnetId", "SecondarySubnetId")) == [
        {"type": "subnet", "fill": {"SubnetId": "SubnetId"}},
        {"type": "secondary-subnet", "fill": {"SecondarySubnetId": "SecondarySubnetId"}}]


QUALIFIED_FORMATS = {"function": "arn:${Partition}:svc:${Region}:${Account}:function:${FunctionName}",
                     "function alias": "arn:${Partition}:svc:${Region}:${Account}:function:${FunctionName}:${Alias}",
                     "function version": "arn:${Partition}:svc:${Region}:${Account}:function:${FunctionName}:${Version}"}


def _qualified_model() -> dict:
    functions = model({"Invoke": {"FunctionName": "FunctionName", "Qualifier": "String"},
                       "InvokeStream": {"FunctionName": "FunctionName", "Qualifier": "String"},
                       "GetUrl": {"FunctionName": "FunctionName", "Qualifier": "String"},
                       "GetConfig": {"FunctionName": "FunctionName", "Qualifier": "String"},
                       "CreateAlias": {"FunctionName": "FunctionName", "Name": "String", "FunctionVersion": "String"},
                       "ListAliases": {"FunctionName": "FunctionName", "FunctionVersion": "String"},
                       "Publish": {"FunctionName": "FunctionName"}})
    functions["shapes"]["FunctionName"] = {"type": "string", "pattern": (
        r"(arn:(aws[a-zA-Z-]*)?:svc:)?([a-z]{2}(-gov)?-[a-z]+-\d{1}:)?(\d{12}:)?(function:)?([a-zA-Z0-9-_\.]+)"
        r"(:(\$LATEST|[a-zA-Z0-9-_]+))?")}
    docs = {("Invoke", "Qualifier"): "<p>Specify a version or alias to invoke a published version of the function.</p>",
            ("InvokeStream", "Qualifier"): "<p>The alias name.</p>",
            ("GetUrl", "Qualifier"): "<p>The alias name.</p>",
            ("GetConfig", "Qualifier"): "<p>The version number or alias name.</p>",
            ("CreateAlias", "FunctionVersion"): "<p>The function version that the alias invokes.</p>",
            ("ListAliases", "FunctionVersion"): "<p>Specify a function version to only list aliases that invoke that "
                                                "version.</p>"}
    for (operation, member), text in docs.items():
        functions["shapes"][operation + "In"]["members"][member]["documentation"] = text
    return functions


def test_a_member_documented_as_a_version_or_alias_names_the_qualified_types_an_action_acts_on():
    functions = {"svc": _qualified_model()}
    assert r.qualified_kinds(QUALIFIED_FORMATS) == {
        "function": {"alias": "function alias", "version": "function version"}}
    assert r.qualifier_members(functions, "Invoke", {"alias", "version"}) == ["Qualifier"]
    assert r.qualifier_members(functions, "GetConfig", {"alias", "version"}) == ["Qualifier"]
    # What an alias points to, or a filter naming aliases, is no qualifier of the request's function.
    assert r.qualifier_members(functions, "CreateAlias", {"alias", "version"}) == []
    assert r.qualifier_members(functions, "ListAliases", {"alias", "version"}) == []
    named = [{"type": "function", "fill": {"FunctionName": "FunctionName"}}]
    members = {"FunctionName": "FunctionName", "Qualifier": "Qualifier"}
    # An action acting on the type alone is checked on it as its members name it.
    assert r.with_qualifier(named, ["function"], QUALIFIED_FORMATS, members, functions, "Invoke") == named
    # An action acting on the qualified types names each by the function and the qualifier.
    assert r.with_qualifier([], ["function alias", "function version"], QUALIFIED_FORMATS, members, functions,
                            "GetConfig") == [
        {"type": "function alias", "fill": {"FunctionName": "FunctionName", "Alias": "Qualifier"},
         "arnOf": {"FunctionName": "function"}},
        {"type": "function version", "fill": {"FunctionName": "FunctionName", "Version": "Qualifier"},
         "arnOf": {"FunctionName": "function"}}]
    # A request with no qualifier member is as it was.
    assert r.with_qualifier(named, ["function"], QUALIFIED_FORMATS, {"FunctionName": "FunctionName"}, functions,
                            "Publish") == named


def test_a_member_whose_pattern_takes_an_arn_without_its_leading_parts_names_its_type_by_a_partial_arn():
    functions = {"svc": _qualified_model()}
    assert r.partial_arn_members(functions, "Publish", QUALIFIED_FORMATS) == {
        "FunctionName": {"function", "function alias", "function version"}}
    # A pattern that does not spell the type's resource word takes no partial ARN of it.
    functions["svc"]["shapes"]["FunctionName"]["pattern"] = "[a-zA-Z0-9-_:]+"
    assert r.partial_arn_members(functions, "Publish", QUALIFIED_FORMATS) == {}
    marked = r.with_partial_arns([{"type": "function", "fill": {"FunctionName": "FunctionName"}},
                                  {"types": ["function"], "arn": "Other"}], {"FunctionName": {"function"}})
    assert marked == [{"type": "function", "fill": {"FunctionName": "FunctionName"}, "partialArn": True},
                      {"types": ["function"], "arn": "Other"}]


def test_an_account_id_beside_an_arn_of_the_same_name_is_that_arns_account(tmp_path):
    write_models(tmp_path, {"svc": model({"AddPermission": {"FunctionName": "String", "SourceArn": "String",
                                                            "SourceAccount": "AccountId"},
                                          "GetThing": {"ThingName": "String", "OwnerAccount": "AccountId"}})})
    models = r.load_models(tmp_path, {"svc"})
    assert r.account_members(models, "AddPermission") == []
    assert r.account_members(models, "GetThing") == ["OwnerAccount"]


def test_a_record_field_named_after_the_end_of_a_types_name_reaches_that_type_and_a_request_names_it_by_its_identifier():
    formats = {"microvmImage": "arn:${Partition}:svc:${Region}:${Account}:microvm-image:${MicrovmImageName}"}
    vms = model({"GetMicrovm": {"microvmIdentifier": "String"}})
    vms["shapes"]["MicrovmItem"] = {"type": "structure", "members": {
        "microvmId": {"shape": "String"}, "imageArn": {"shape": "String"}, "state": {"shape": "String"}}}
    models = {"svc": vms}
    assert r.through_members(models, formats) == {"microvmId": ["microvmImage"]}
    assert r.with_through([], ["microvmImage"], {"microvmIdentifier": "microvmIdentifier"},
                          {"microvmId": ["microvmImage"]}) == [{"types": ["microvmImage"], "through": "microvmIdentifier"}]


def test_an_operation_documented_as_acting_on_a_thing_in_a_resource_reaches_that_resource_through_the_things_id():
    formats = {"durable execution": "arn:${Partition}:svc:${Region}:${Account}:function:${FunctionName}:${Version}"
                                    "/durable-execution/${ExecutionName}/${ExecutionId}"}
    def callbacks(documentation):
        built = model({"SendCallbackSuccess": {"CallbackId": "String"}, "Other": {"CallbackId": "String"}})
        built["operations"]["SendCallbackSuccess"]["documentation"] = documentation
        return built
    assert r.documented_through({"svc": callbacks(
        "<p>Sends a successful completion response for a callback operation in a durable execution.</p>")},
        formats) == {"CallbackId": {"durable execution"}}
    assert r.documented_through({"svc": callbacks("<p>Sends a response for a callback.</p>")}, formats) == {}


def test_a_path_member_documented_as_either_a_name_or_an_arn_takes_the_arn_of_the_thing_it_leads_with():
    assert r._documented_name_or_arn(
        "<p>The web function to retrieve. You can specify either of the following:</p> <ul> <li> <p>The function "
        "name, for example <code>my-function</code>.</p> </li> <li> <p>The function ARN.</p> </li> </ul>",
        located=True) == "web-function"
    # A body member keeps the phrasings it had.
    assert r._documented_name_or_arn("<p>The web function. You can specify either of the following: The function "
                                     "name. The function ARN.</p>") is None


def test_clients_sharing_an_endpoint_keep_every_type_an_arn_member_may_name_and_others_narrow_by_the_arns_word():
    formats = {"function": "arn:${Partition}:svc:${Region}:${Account}:function:${FunctionName}",
               "eventSourceMapping": "arn:${Partition}:svc:${Region}:${Account}:event-source-mapping:${UUID}",
               "image": "arn:${Partition}:svc:${Region}:${Account}:image:${ImageName}"}
    tags = model({"TagResource": {"Resource": "TaggableArn"}})
    tags["shapes"]["TaggableArn"] = {"type": "string",
                                     "pattern": "arn:aws:svc:[a-z0-9-]+:[0-9]{12}:(function:[a-z]+|event-source-mapping:[a-f0-9-]+)"}
    resources = [{"types": ["eventSourceMapping", "function", "image"], "arn": "Resource"}]
    assert r.narrowed(resources, set(), tags, "TagResource", formats) == [
        {"types": ["eventSourceMapping", "function"], "arn": "Resource"}]
    assert r.narrowed(resources, set(), tags, "TagResource", formats, arn_types=False) == resources


def test_input_and_list_suffixes_stem_away_like_the_others():
    # Glue names what a create makes in a `<Type>Input` structure, and a batch's names in a `<Type>NameList`.
    assert r.stem("DatabaseInput") == "database"
    assert r.stem("ConnectionNameList") == "connection"
    assert r.resources_for("svc:BatchDeleteThing", ["thing"], FORMATS, members("ThingNameList[]")) == [
        {"type": "thing", "fill": {"ThingName": "ThingNameList[]"}}]


def test_a_list_whose_botocore_shape_is_named_after_the_type_fills_it():
    # Glue's BatchDeleteTable names its tables by TablesToDelete, a BatchDeleteTableNameList.
    assert r.resources_for("svc:BatchDeleteThing", ["thing"], FORMATS, members("ThingsToDelete[]"),
                           shapes={"ThingsToDelete": "BatchDeleteThingNameList"}) == [
        {"type": "thing", "fill": {"ThingName": "ThingsToDelete[]"}}]
    # A list whose shape is named after nothing the action acts on names nothing.
    assert r.resources_for("svc:BatchDeleteThing", ["thing"], FORMATS, members("ThingsToDelete[]"),
                           shapes={"ThingsToDelete": "BatchDeleteNameList"}) == []


def test_a_type_of_no_variables_stays_beside_a_creates_own_unnamed_type():
    # Glue's CreateDatabase names its database only in a field the documented rule reads; the account's catalog,
    # of no variables, is checked all the same rather than dropped as its alternative.
    assert r.resources_for("svc:CreatePool", ["catalog", "pool"], FORMATS, members("Description")) == [
        {"type": "catalog", "fill": {}}]


def test_being_ends_a_types_name_in_documentation():
    # "Name of the workflow being run", Glue's GetWorkflowRun's Name.
    formats = {"workflow": "arn:${Partition}:svc:${Region}:${Account}:workflow/${WorkflowName}"}
    assert r.doc_names("name of the workflow being run", "workflow", formats)
    assert not r.doc_names("name of the workflowrun being run", "workflow", formats)


def test_a_url_of_the_type_is_found_by_its_service():
    # "The URL of the Amazon SQS queue to which a message is sent", SQS's SendMessage's QueueUrl: a URL names the type,
    # but is neither its name nor its id.
    formats = {"queue": "arn:${Partition}:sqs:${Region}:${Account}:${QueueName}"}
    assert r.doc_names("the url of the queue to which a message is sent", "queue", formats)
    assert r.doc_kind("the url of the queue to which a message is sent") == "url"
    assert r.kind_of("QueueUrl") == "url"
    assert not r.compatible("QueueUrl", "QueueName")
    # "The URL of a dead-letter queue", ListDeadLetterSourceQueues' QueueUrl: a hyphenated word qualifies the type.
    assert r.doc_names("the url of a dead-letter queue", "queue", formats)


def test_a_lead_drops_its_own_service_name():
    model = {"metadata": {"serviceFullName": "Amazon Simple Queue Service", "serviceAbbreviation": "Amazon SQS"}}
    assert r._without_service_name("the url of the amazon sqs queue to delete", model) == "the url of the queue to delete"
    assert r._without_service_name("the url of the amazon simple queue service queue", model) == "the url of the queue"
    # Another service's name, or this one's at the end, stays.
    assert r._without_service_name("the arn of the amazon sns topic", model) == "the arn of the amazon sns topic"
    assert r._without_service_name("a queue of amazon sqs", model) == "a queue of amazon sqs"


def widget_model(tags: bool) -> dict:
    """A create whose action acts on the widget's kind alone, naming the widget it makes in `WidgetInput.Name`, and
    carrying tags when asked, as Glue's CreateConnection does."""
    service = model({"CreateWidget": {"KindName": "String"}})
    service["shapes"]["WidgetInput"] = {"type": "structure", "members": {
        "Name": {"shape": "String", "documentation": "<p>The name of the widget.</p>"},
        "Description": {"shape": "String", "documentation": "<p>The description of the widget.</p>"}}}
    service["shapes"]["Tags"] = {"type": "map", "key": {"shape": "String"}, "value": {"shape": "String"}}
    service["shapes"]["CreateWidgetIn"]["members"]["WidgetInput"] = {"shape": "WidgetInput"}
    if tags:
        service["shapes"]["CreateWidgetIn"]["members"]["Tags"] = {"shape": "Tags"}
    return {"svc": service}


def test_a_create_acting_on_other_types_alone_tags_what_it_makes_when_it_names_it_in_full():
    formats = {"widget": "arn:${Partition}:svc:${Region}:${Account}:widget/${WidgetName}",
               "kind": "arn:${Partition}:svc:${Region}:${Account}:kind/${KindName}"}
    made = r.makes_for("svc:CreateWidget", ["kind"], formats, members("KindName"), models=widget_model(True))
    assert made == [{"type": "widget", "fill": {"WidgetName": "WidgetInput.Name"}}]
    # Without tags, what it makes is not needed; and a create acting on the type it makes is checked on it.
    assert r.makes_for("svc:CreateWidget", ["kind"], formats, members("KindName"), models=widget_model(False)) == []
    assert r.makes_for("svc:CreateWidget", ["widget"], formats, members("KindName"), models=widget_model(True)) == []
    # One whose request does not name every variable of what it makes leaves it to the action's own resources.
    formats["widget"] = "arn:${Partition}:svc:${Region}:${Account}:widget/${WidgetName}/${WidgetId}"
    assert r.makes_for("svc:CreateWidget", ["kind"], formats, members("KindName"), models=widget_model(True)) == []
    # A variable its service mints, answered and never carried, counts as named, staying open as in every resource a
    # create makes: EFS's CreateAccessPoint names its file system and answers the AccessPointId. Another one the
    # request leaves out still leaves it to the action's own resources.
    minting = widget_model(True)
    minting["svc"]["shapes"]["CreateWidgetOut"] = {"type": "structure", "members": {"WidgetId": {"shape": "String"}}}
    minting["svc"]["operations"]["CreateWidget"]["output"] = {"shape": "CreateWidgetOut"}
    assert r.makes_for("svc:CreateWidget", ["kind"], formats, members("KindName"), models=minting) == []
    formats["widget"] = "arn:${Partition}:svc:${Region}:${Account}:widget/${WidgetId}"
    assert r.makes_for("svc:CreateWidget", ["kind"], formats, members("KindName"), models=minting) == [
        {"type": "widget", "fill": {}}]
    assert r.makes_for("svc:CreateWidget", ["kind"], formats, members("KindName"), models=widget_model(True)) == []


def change_set_model(tags: bool = True, answered: bool = True) -> dict:
    """A create acting on a kind alone, carrying its tags in a `TagList` under a name of its own and answering the
    `WidgetId` of what it makes, as Marketplace's StartChangeSet carries `ChangeSetTags` and answers `ChangeSetId`."""
    service = widget_model(False)
    shapes = service["svc"]["shapes"]
    shapes["TagList"] = {"type": "list", "member": {"shape": "String"}}
    if tags:
        shapes["CreateWidgetIn"]["members"]["WidgetTags"] = {"shape": "TagList"}
    if answered:
        shapes["CreateWidgetOut"] = {"type": "structure", "members": {"WidgetId": {"shape": "String"}}}
        service["svc"]["operations"]["CreateWidget"]["output"] = {"shape": "CreateWidgetOut"}
    return service


def test_tags_in_a_tag_list_of_another_name_and_an_id_answered_after_the_type_give_what_a_create_makes():
    """A member holding botocore's tag list under a name of its own carries tags, and the one id variable of what the
    create makes is one its service mints when its response answers the id named after that type, whatever the format
    names the variable: StartChangeSet answers the `ChangeSetId` of the change set whose ARN ends in `${ResourceId}`."""
    formats = {"widget": "arn:${Partition}:svc:${Region}:${Account}:${KindName}/widget/${ResourceId}",
               "kind": "arn:${Partition}:svc:${Region}:${Account}:kind/${KindName}"}
    assert r.makes_for("svc:CreateWidget", ["kind"], formats, members("KindName"), models=change_set_model()) == [
        {"type": "widget", "fill": {"KindName": "KindName"}}]
    # Carrying no tags, or answering no id named after the type, it makes nothing the reading can name.
    for modeled in (change_set_model(tags=False), change_set_model(answered=False)):
        assert r.makes_for("svc:CreateWidget", ["kind"], formats, members("KindName"), models=modeled) == []
    # A format of two id variables leaves which one the answered id is open.
    formats["widget"] = "arn:${Partition}:svc:${Region}:${Account}:${KindName}/widget/${ResourceId}/${PartId}"
    assert r.makes_for("svc:CreateWidget", ["kind"], formats, members("KindName"), models=change_set_model()) == []


def test_an_arn_identifying_a_type_is_not_read_as_its_name():
    modeled = model({"RemoveFromPool": {"ThingIdentifier": "String"}}, protocol="query")
    modeled["shapes"]["RemoveFromPoolIn"]["members"]["ThingIdentifier"]["documentation"] = (
        "<p>The Amazon Resource Name (ARN) identifying the thing that was detached from the pool.</p>")
    result = r.with_documented("svc:RemoveFromPool", ["thing"], FORMATS, {"svc": modeled}, [])
    assert result == [{"types": ["thing"], "arn": "ThingIdentifier"}]


def test_a_name_documented_as_an_identifier_finds_a_generated_id():
    formats = {"proxy": "arn:${Partition}:svc:${Region}:${Account}:proxy:${ProxyId}"}
    modeled = model({"ModifyProxy": {"ProxyName": "String"}}, protocol="query")
    modeled["shapes"]["ModifyProxyIn"]["members"]["ProxyName"]["documentation"] = (
        "<p>The identifier for the proxy to modify.</p>")
    assert r.with_documented("svc:ModifyProxy", ["proxy"], formats, {"svc": modeled}, []) == [
        {"type": "proxy", "fill": {}, "find": ["ProxyName"]}]



POINT_FORMATS = {"point": "arn:${Partition}:svc::${Account}:point/${PointAlias}"}


def test_a_member_holding_another_part_of_a_thing_fills_none_and_finds_it_by_that_part():
    # S3 Control's GetMultiRegionAccessPoint takes a `Name` holding a `MultiRegionAccessPointName`, and the model
    # declares the `MultiRegionAccessPointAlias` the ARN's `${AccessPointAlias}` is apart from it.
    assert r.another_part("PointName", "PointAlias", {"PointName", "PointAlias"}) == "Name"
    assert r.another_part("PointId", "PointAlias", {"PointId", "PointAlias"}) == "Id"
    # Lambda's `Name` holds the one `Alias` shape, its `${Alias}`; a variable saying its kind is read by its kind.
    assert r.another_part("Alias", "Alias", {"Alias"}) is None
    assert r.another_part("PointId", "PointName", {"PointId", "PointName"}) is None
    modeled = model({"GetPoint": {"Name": "PointName"}})
    modeled["shapes"]["PointName"] = {"type": "string", "pattern": "^[a-z0-9][-a-z0-9]{1,48}[a-z0-9]$"}
    assert r.read_resources("svc:GetPoint", ["point"], POINT_FORMATS, {"svc": modeled}) == [
        {"type": "point", "fill": {"PointAlias": "Name"}}]
    modeled["shapes"]["PointAlias"] = {"type": "string", "pattern": "^[a-z][a-z0-9]*[.]mrap$"}
    assert r.read_resources("svc:GetPoint", ["point"], POINT_FORMATS, {"svc": modeled}) == [
        {"type": "point", "fill": {}, "find": ["Name"]}]


def test_a_member_documented_whole_as_a_types_arn_holds_its_arn():
    # S3 Control's GetMultiRegionAccessPointRoutes' `Mrap`, "The Multi-Region Access Point ARN.", whose pattern takes
    # more than an ARN and whose name says none.
    modeled = model({"GetPointRoutes": {"Mrap": "PointId"}})
    modeled["shapes"]["PointId"] = {"type": "string", "pattern": "^[a-zA-Z0-9\\:.-]{3,200}$"}
    modeled["shapes"]["GetPointRoutesIn"]["members"]["Mrap"]["documentation"] = "<p>The point ARN.</p>"
    assert r.documented_arn_members({"svc": modeled}, "GetPointRoutes", ["point"], POINT_FORMATS) == {"Mrap"}
    assert r.read_resources("svc:GetPointRoutes", ["point"], POINT_FORMATS, {"svc": modeled}) == [
        {"types": ["point"], "arn": "Mrap"}]
    modeled["shapes"]["GetPointRoutesIn"]["members"]["Mrap"]["documentation"] = "<p>The point ARN or name.</p>"
    assert r.documented_arn_members({"svc": modeled}, "GetPointRoutes", ["point"], POINT_FORMATS) == set()
    modeled["shapes"]["GetPointRoutesIn"]["members"]["Mrap"]["documentation"] = "<p>The role ARN.</p>"
    assert r.documented_arn_members({"svc": modeled}, "GetPointRoutes", ["point"], POINT_FORMATS) == set()

def test_an_arn_identifying_a_type_replaces_the_identifier_name_mapping():
    modeled = model({"RemoveFromPool": {"ThingIdentifier": "String"}}, protocol="query")
    modeled["shapes"]["RemoveFromPoolIn"]["members"]["ThingIdentifier"]["documentation"] = (
        "<p>The Amazon Resource Name (ARN) identifying the thing that was detached from the pool.</p>")
    modeled["shapes"]["RemoveFromPoolIn"]["required"] = ["ThingIdentifier"]
    assert r.read_resources("svc:RemoveFromPool", ["thing"], FORMATS, {"svc": modeled}) == [
        {"types": ["thing"], "arn": "ThingIdentifier"}]


def test_a_found_child_name_is_scoped_by_its_records_associated_parent():
    formats = {"group": "arn:${Partition}:svc:${Region}:${Account}:group:${GroupId}"}
    modeled = model({"ModifyGroup": {"ProxyName": "String", "GroupName": "String"}}, protocol="query")
    modeled["shapes"]["ProxyGroup"] = {"type": "structure", "members": {
        "GroupName": {"shape": "String"}, "ProxyName": {"shape": "String", "documentation":
            "<p>The identifier for the proxy associated with this group.</p>"}}}
    modeled["shapes"]["ModifyGroupIn"]["required"] = ["GroupName", "ProxyName"]
    resources = [{"type": "group", "fill": {}, "find": ["GroupName"]}]
    assert r.with_find_scope(resources, {"svc": modeled}, "ModifyGroup", formats) == [
        {"type": "group", "fill": {}, "find": ["ProxyName", "GroupName"]}]
    modeled["shapes"]["ModifyGroupIn"]["required"] = ["ProxyName"]
    assert r.with_find_scope(resources, {"svc": modeled}, "ModifyGroup", formats) == [
        {"type": "group", "fill": {}, "find": ["ProxyName", "GroupName"], "unless": {"GroupName": [None]}},
        {"type": "group", "fill": {}, "find": ["ProxyName"], "when": {"GroupName": [None]}}]
    # A fully named record, such as a proxy endpoint, already has its independent key.
    modeled["shapes"]["ProxyGroup"]["members"]["ProxyGroupName"] = {"shape": "String"}
    independently_named = [{"type": "group", "fill": {}, "find": ["ProxyGroupName"]}]
    assert r.with_find_scope(independently_named, {"svc": modeled}, "ModifyGroup", formats) == independently_named
    modeled["shapes"]["OtherGroup"] = modeled["shapes"].pop("ProxyGroup")
    assert r.with_find_scope(resources, {"svc": modeled}, "ModifyGroup", formats) == resources


def test_a_task_identifier_reaches_the_source_arn_its_record_documents():
    modeled = model({"DescribeExports": {"ExportTaskIdentifier": "String"}}, protocol="query")
    modeled["shapes"]["ExportTask"] = {"type": "structure", "members": {
        "ExportTaskIdentifier": {"shape": "String"}, "SourceArn": {"shape": "String", "documentation":
            "<p>The Amazon Resource Name (ARN) of the thing that was exported to storage.</p>"}}}
    assert r.read_resources("svc:DescribeExports", ["thing"], FORMATS, {"svc": modeled}) == [
        {"types": ["thing"], "through": "ExportTaskIdentifier"}]


GLUE_FORMATS = {
    "catalog": "arn:${Partition}:glue:${Region}:${Account}:catalog/${CatalogName}",
    "rootcatalog": "arn:${Partition}:glue:${Region}:${Account}:catalog",
    "database": "arn:${Partition}:glue:${Region}:${Account}:database/${DatabaseName}",
    "table": "arn:${Partition}:glue:${Region}:${Account}:table/${DatabaseName}/${TableName}",
}
EXAMPLE = "arn:aws:glue:us-east-1:123456789012:"


def statement_source(**statements) -> dict:
    """A vendored statement source as the fetch script writes it: the page's example names and each statement's
    sentence and example policy."""
    return {"_source": {"page": "https://example.com/page", "fetcher": "fetch.py"},
            "examples": {"example_db": "database", "test": "table"},
            "statements": {name.replace("_", " "): {"text": text, "policy": policy}
                           for name, (text, policy) in statements.items()}}


def allow(actions: list[str], resources: list[str]) -> dict:
    return {"Effect": "Allow", "Action": actions, "Resource": [EXAMPLE + resource for resource in resources]}


GLUE_ACTIONS = {"glue:GetDatabase": ["catalog", "database", "rootcatalog"],
                "glue:GetTable": ["catalog", "database", "rootcatalog", "table"],
                "glue:DeleteTable": ["catalog", "database", "rootcatalog", "table"],
                "glue:GetPartitions": ["catalog", "database", "rootcatalog", "table"]}


def test_a_statement_makes_each_action_of_its_policy_on_each_resource_of_its_statement_the_reference_has_it_act_on():
    source = statement_source(
        DROP_TABLE=("Allows you to drop a partitioned table named test in the example_db database. If your table does "
                    "not have partitions, do not include partition actions.",
                    [allow(["glue:GetDatabase"], ["catalog", "database/example_db"]),
                     allow(["glue:GetTable", "glue:DeleteTable", "glue:GetPartitions"],
                           ["catalog", "database/example_db", "table/example_db/test"])]),
        SHOW_TABLES=("Allows you to list all tables in the example_db database.",
                     [allow(["glue:GetDatabase", "glue:GetTable"],
                            ["catalog", "database/example_db", "table/example_db/*"])]))
    root = {"type": "rootcatalog", "fill": {}}
    database = {"type": "database", "fill": {"DatabaseName": "database"}}
    table = {"type": "table", "fill": {"DatabaseName": "database", "TableName": "table"}}
    assert r.statement_requests(source, GLUE_ACTIONS, {"glue": GLUE_FORMATS}) == {
        # Each action on the resources of its own policy statement, the catalog by the bare format it matches.
        "DROP TABLE": [{"action": "glue:GetDatabase", "resources": [root, database]},
                       {"action": "glue:GetTable", "resources": [root, database, table]},
                       {"action": "glue:DeleteTable", "resources": [root, database, table]},
                       # The sentence says a table without partitions needs no partition action.
                       {"action": "glue:GetPartitions", "resources": [root, database, table], "partitioned": True}],
        # A wildcard leaves its variable open, and an action is not checked on a type it does not act on.
        "SHOW TABLES": [{"action": "glue:GetDatabase", "resources": [root, database]},
                        {"action": "glue:GetTable", "resources": [
                            root, database, {"type": "table", "fill": {"DatabaseName": "database"}}]}],
    }


@pytest.mark.parametrize("policy, problem", [
    # An ARN of no type's format, or of a name the page does not say stands for anything.
    ([allow(["glue:GetTable"], ["function/f"])], "is no resource type's ARN format"),
    ([allow(["glue:GetTable"], ["database/default"])], "whose default the page does not say stands for anything"),
    # An action granted on no resource of a type the reference gives it.
    ([allow(["glue:GetDatabase"], ["table/example_db/test"])], "grants glue:GetDatabase on no resource"),
])
def test_a_statement_policy_the_reference_cannot_read_is_refused(policy, problem):
    with pytest.raises(ValueError, match=problem):
        r.statement_requests(statement_source(DROP_TABLE=("Drops it.", policy)), GLUE_ACTIONS,
                             {"glue": GLUE_FORMATS})


def test_the_statement_actions_are_the_types_the_reference_gives_each_and_an_unlisted_one_is_refused():
    glue = reference("glue", {"GetDatabase": ["catalog", "database", "rootcatalog"]}, GLUE_FORMATS)
    source = statement_source(CREATE_DATABASE=("Creates it.", [allow(["glue:GetDatabase"], ["catalog"])]))
    assert r.statement_actions([glue], {"svc:A": source}) == {"glue:GetDatabase": ["catalog", "database", "rootcatalog"]}
    unlisted = statement_source(CREATE_DATABASE=("Creates it.", [allow(["glue:CreateDatabase"], ["catalog"])]))
    with pytest.raises(ValueError, match="names glue:CreateDatabase, which the Service Reference does not list"):
        r.statement_actions([glue], {"svc:A": unlisted})


def test_the_statements_are_built_checked_offline_and_verified_against_aws_and_the_page(isolated, tmp_path, monkeypatch):
    isolated.setattr(r, "NAMESPACES", ("svc", "glue"))
    source = statement_source(CREATE_DATABASE=("Creates the example_db database.",
                                               [allow(["glue:GetDatabase"], ["catalog", "database/example_db"])]))
    path = tmp_path / "source.json"
    path.write_text(json.dumps(source), encoding="utf-8")
    isolated.setattr(r, "STATEMENT_SOURCES", {"svc": path})
    glue = reference("glue", {"GetDatabase": ["catalog", "database", "rootcatalog"]}, GLUE_FORMATS)
    glue["Operations"] = []
    documents = [*forwarding_documents(tmp_path), glue]
    # The statements are those of the request botocore documents a member of as carrying them.
    written = tmp_path / "svc" / "2020-01-01" / "service-2.json"
    svc = json.loads(written.read_text(encoding="utf-8"))
    svc["shapes"]["GetThingIn"]["members"]["ThingName"]["documentation"] = f"<p>{r.STATEMENTS_MEMBER}</p>"
    written.write_text(json.dumps(svc), encoding="utf-8")
    document = r.build(documents, "test", tmp_path, "botocore test")
    assert document["statementActions"] == {"glue:GetDatabase": ["catalog", "database", "rootcatalog"]}
    assert document["statements"] == {"svc:GetThing": {"CREATE DATABASE": [{"action": "glue:GetDatabase", "resources": [
        {"type": "rootcatalog", "fill": {}}, {"type": "database", "fill": {"DatabaseName": "database"}}]}]}}
    assert r.validate(with_apis_named(document)) == [] and r.derive(document, tmp_path) == []
    assert json.loads(r.render(document)) == document

    # A statement edited by hand, or a source changed without a sync, fails the offline check.
    edited = json.loads(json.dumps(document))
    edited["statements"]["svc:GetThing"]["CREATE DATABASE"][0]["resources"].pop()
    assert any("statements differ from what its sources give" in problem for problem in r.derive(edited, tmp_path))
    edited["statements"]["svc:GetThing"]["CREATE DATABASE"][0]["action"] = "glue:GetTable"
    assert any("something other than requests of statementActions" in problem for problem in r.validate(edited))

    # Online, the types AWS gives each action and the page itself are checked.
    page = {"https://example.com/page": "the page"}
    monkeypatch.setattr(r.fetch_athena_glue_ddl_permissions, "fetch_url", lambda url: page[url])
    monkeypatch.setattr(r.fetch_athena_glue_ddl_permissions, "stale", lambda vendored, text: text != "the page")
    assert r.verify_statements(document, documents, tmp_path) == []
    narrower = reference("glue", {"GetDatabase": ["database"]}, GLUE_FORMATS)
    assert r.verify_statements(document, [*documents[:-1], narrower], tmp_path) == [
        "AWS gives glue:GetDatabase the resource types ['database'], not ['catalog', 'database', 'rootcatalog']"]
    page["https://example.com/page"] = "a changed page"
    assert r.verify_statements(document, documents, tmp_path) == [
        "https://example.com/page no longer gives what source.json holds for svc:GetThing: run fetch.py"]


def role_statement_source(*examples: tuple[list[str], list[dict]]) -> dict:
    """A vendored role statement source as its fetch script writes it: each example's statements and its policy."""
    return {"_source": {"pages": ["https://example.com/role-page"], "fetcher": "fetch_role.py"},
            "examples": [{"section": "Policy for table operations", "query": "The following example query drops it.",
                          "statements": statements, "permissions": "The following IAM policy gives the minimum "
                                                                   "permissions required to drop it.",
                          "policy": policy} for statements, policy in examples]}


def role_allow(actions: list[str], resources: list[str]) -> dict:
    return {"actions": actions, "resources": [EXAMPLE + resource for resource in resources]}


def test_a_role_statement_example_makes_each_action_of_its_policy_on_each_resource_the_reference_has_it_act_on():
    source = role_statement_source(
        (["DROP TABLE example_db.example_tbl0;"],
         [role_allow(["glue:DeleteTable", "glue:GetDatabase"],
                     ["catalog", "database/example_db", "table/example_db/example_tbl0", "table/example_db/*"])]))
    database = {"type": "database", "fill": {"DatabaseName": "example_db"}}
    assert r.role_statement_requests("redshift", source, GLUE_ACTIONS, {"glue": GLUE_FORMATS}) == [{
        "statements": ["DROP TABLE example_db.example_tbl0;"],
        "requests": [
            {"action": "glue:DeleteTable", "resources": [
                {"type": "rootcatalog", "fill": {}}, database,
                {"type": "table", "fill": {"DatabaseName": "example_db", "TableName": "example_tbl0"}},
                {"type": "table", "fill": {"DatabaseName": "example_db"}}]},
            # glue:GetDatabase acts on no table, so the policy's tables are not its.
            {"action": "glue:GetDatabase", "resources": [{"type": "rootcatalog", "fill": {}}, database]}]}]


def test_a_role_statement_policy_granting_an_action_on_no_resource_the_reference_gives_it_is_refused():
    source = role_statement_source((["DROP TABLE example_db.example_tbl0;"],
                                    [role_allow(["glue:GetDatabase"], ["table/example_db/example_tbl0"])]))
    with pytest.raises(ValueError, match="grants glue:GetDatabase on no resource of a type the Service Reference"):
        r.role_statement_requests("redshift", source, GLUE_ACTIONS, {"glue": GLUE_FORMATS})


def test_the_role_statements_are_built_and_checked_offline(isolated, tmp_path):
    isolated.setattr(r, "NAMESPACES", ("svc", "glue"))
    source = role_statement_source((["DROP TABLE example_db.example_tbl0;"],
                                    [role_allow(["glue:GetDatabase"], ["catalog", "database/example_db"])]))
    path = tmp_path / "role-source.json"
    path.write_text(json.dumps(source), encoding="utf-8")
    isolated.setattr(r, "ROLE_STATEMENT_SOURCES", {"redshift": path})
    glue = reference("glue", {"GetDatabase": ["catalog", "database", "rootcatalog"]}, GLUE_FORMATS)
    glue["Operations"] = []
    documents = [*forwarding_documents(tmp_path), glue]
    document = r.build(documents, "test", tmp_path, "botocore test")
    assert document["statementActions"] == {"glue:GetDatabase": ["catalog", "database", "rootcatalog"]}
    assert document["roleStatements"] == {"redshift": [{
        "statements": ["DROP TABLE example_db.example_tbl0;"],
        "requests": [{"action": "glue:GetDatabase", "resources": [
            {"type": "rootcatalog", "fill": {}}, {"type": "database", "fill": {"DatabaseName": "example_db"}}]}]}]}
    assert r.validate(with_apis_named(document)) == [] and r.derive(document, tmp_path) == []
    assert json.loads(r.render(document)) == document

    # An example edited by hand, or a source changed without a sync, fails the offline check.
    edited = json.loads(json.dumps(document))
    edited["roleStatements"]["redshift"][0]["requests"][0]["resources"].pop()
    assert any("role statements differ from what their sources give" in problem
               for problem in r.derive(edited, tmp_path))
    edited["roleStatements"]["redshift"][0]["requests"][0]["action"] = "glue:GetTable"
    assert any("roleStatements gives 'redshift' something other than" in problem for problem in r.validate(edited))
    edited["roleStatements"]["redshift"][0]["statements"] = []
    assert any("roleStatements gives 'redshift' something other than" in problem for problem in r.validate(edited))


def test_a_member_documented_as_a_types_name_or_arn_beyond_the_type_names_the_one_type_its_variable_alone_makes():
    # DynamoDB's SearchVectors: TableName is "The name or Amazon Resource Name (ARN) of the table containing the vector
    # index", whose phrase runs on past the type, and it fills the index's `TableName` beside its `IndexName`.
    formats = {"table": "arn:${Partition}:dynamodb:${Region}:${Account}:table/${TableName}",
               "index": "arn:${Partition}:dynamodb:${Region}:${Account}:table/${TableName}/index/${IndexName}"}
    assert r.named_alone_by("table-containing", "TableName", formats) == "table"
    assert r.named_alone_by("index-x", "TableName", formats) is None
    assert r.named_alone_by("table", "IndexName", formats) is None
    index = {"type": "index", "fill": {"IndexName": "IndexName", "TableName": "TableName"}}
    table = {"type": "table", "fill": {"TableName": "TableName"}}
    assert r.with_arn_of([index, table], formats, {}, {"TableName": "table-containing"}) == [
        {**index, "arnOf": {"TableName": "table"}}, table]


def test_a_statement_source_belongs_to_the_one_request_botocore_documents_as_carrying_the_statements(tmp_path):
    carrying = {"shape": "String", "documentation": f"<p>{r.STATEMENTS_MEMBER}</p>"}
    svc = model({"RunThing": {"Query": "String"}, "GetThing": {"ThingName": "String"}})
    svc["shapes"]["RunThingIn"]["members"]["Query"] = carrying
    write_models(tmp_path / "one", {"svc": svc})
    assert r.statement_operation("svc", {"svc": ["svc"]}, tmp_path / "one") == "svc:RunThing"
    # None documented so, or two, is no one request to read the statements of.
    write_models(tmp_path / "none", {"svc": model({"GetThing": {"ThingName": "String"}})})
    with pytest.raises(ValueError, match="not of one operation carrying the statements"):
        r.statement_operation("svc", {"svc": ["svc"]}, tmp_path / "none")
    svc["shapes"]["GetThingIn"]["members"]["ThingName"] = carrying
    write_models(tmp_path / "two", {"svc": svc})
    with pytest.raises(ValueError, match=r"\['svc:GetThing', 'svc:RunThing'\]"):
        r.statement_operation("svc", {"svc": ["svc"]}, tmp_path / "two")


@pytest.mark.parametrize("operation", ["DeleteWidget", "CreateWidgetVersion"])
def test_documented_alternate_name_resolves_an_optional_id(operation):
    formats = {"widget": "arn:${Partition}:svc:${Region}:${Account}:widget/${WidgetId}"}
    docs = {"WidgetId": "<p>The ID of the widget.</p>",
            "WidgetName": "<p>The name of the widget.</p> <p>Specify either the widget ID or the widget name, "
                          "but not both.</p>"}
    resource = {"type": "widget", "fill": {"WidgetId": "WidgetId"}}
    models = cluster_model(operation, docs)
    assert r.with_documented("svc:" + operation, ["widget"], formats, models, [resource]) == [
        resource, {"type": "widget", "fill": {}, "find": ["WidgetName"], "when": {"WidgetId": [None]}}]
    # A required id, an ordinary rename, and a create's new name are not alternate selectors.
    assert r.with_documented("svc:" + operation, ["widget"], formats,
                             cluster_model(operation, docs, ("WidgetId",)), [resource]) == [resource]
    docs["WidgetName"] = "<p>The name of the widget.</p>"
    assert r.with_documented("svc:" + operation, ["widget"], formats,
                             cluster_model(operation, docs), [resource]) == [resource]


def test_an_id_beside_the_name_filling_a_type_of_no_id_finds_it_when_the_name_is_left_out():
    # Elastic Beanstalk's TerminateEnvironment: an environment's ARN holds its name, and `EnvironmentId`, "The ID of
    # the environment to terminate", names it when `EnvironmentName` is left out.
    formats = {"environment": "arn:${Partition}:svc:${Region}:${Account}:environment/${ApplicationName}/"
                              "${EnvironmentName}"}
    docs = {"EnvironmentName": "<p>The name of the environment to terminate.</p>",
            "EnvironmentId": "<p>The ID of the environment to terminate.</p>"}
    resource = {"type": "environment", "fill": {"EnvironmentName": "EnvironmentName"}}
    found = {"type": "environment", "fill": {}, "find": ["EnvironmentId"], "when": {"EnvironmentName": [None]}}
    models = cluster_model("TerminateEnvironment", docs)
    assert r.with_id_beside_name([resource], formats, models, "TerminateEnvironment") == [resource, found]
    # Not an id documented as anything else (Kinesis's `StreamId`, "Not Implemented. Reserved for future use"), nor a
    # required name or id, nor a row read only when its member is given, nor a format holding an id itself.
    unread = dict(docs, EnvironmentId="<p>Not Implemented. Reserved for future use.</p>")
    assert r.with_id_beside_name([resource], formats, cluster_model("TerminateEnvironment", unread),
                                 "TerminateEnvironment") == [resource]
    for required in (("EnvironmentName",), ("EnvironmentId",)):
        assert r.with_id_beside_name([resource], formats, cluster_model("TerminateEnvironment", docs, required),
                                     "TerminateEnvironment") == [resource]
    given = dict(resource, unless={"EnvironmentName": [None]})
    assert r.with_id_beside_name([given], formats, models, "TerminateEnvironment") == [given]
    ids = {"environment": "arn:${Partition}:svc:${Region}:${Account}:environment/${EnvironmentId}"}
    assert r.with_id_beside_name([resource], ids, models, "TerminateEnvironment") == [resource]
    # An id named as another member is and documented as of another thing (`DestinationEnvironmentId`, "The ID of the
    # destination environment") is not the one beside it.
    swapped = {"SourceEnvironmentName": "<p>The name of the source environment.</p>",
               "DestinationEnvironmentId": "<p>The ID of the destination environment.</p>"}
    source = {"type": "environment", "fill": {"EnvironmentName": "SourceEnvironmentName"}}
    assert r.with_id_beside_name([source], formats, cluster_model("TerminateEnvironment", swapped),
                                 "TerminateEnvironment") == [source]


def test_an_id_documented_as_of_what_the_name_filling_a_type_names_finds_it_when_the_name_is_left_out():
    # RDS's RestoreDBInstanceToPointInTime: `SourceDbiResourceId`, "The resource ID of the source DB instance from which
    # to restore", names what `SourceDBInstanceIdentifier`, "The identifier of the source DB instance from which to
    # restore", does, though the two are named apart.
    formats = {"db": "arn:${Partition}:svc:${Region}:${Account}:db:${DbInstanceName}"}
    operation = "RestoreDBInstanceToPointInTime"
    docs = {"SourceDBInstanceIdentifier": "<p>The identifier of the source DB instance from which to restore.</p>",
            "SourceDbiResourceId": "<p>The resource ID of the source DB instance from which to restore.</p>"}
    resource = {"type": "db", "fill": {"DbInstanceName": "SourceDBInstanceIdentifier"}}
    found = {"type": "db", "fill": {}, "find": ["SourceDbiResourceId"],
             "when": {"SourceDBInstanceIdentifier": [None]}}
    assert r.ids_documented_beside(cluster_model(operation, docs), operation, "SourceDBInstanceIdentifier") == [
        "SourceDbiResourceId"]
    assert r.with_id_beside_name([resource], formats, cluster_model(operation, docs), operation) == [resource, found]
    # Not an id documented as of another thing, nor one documented as no id, nor beside a name documented as of
    # nothing, nor a required one.
    for changed in ({"SourceDbiResourceId": "<p>The resource ID of the source DB cluster from which to restore.</p>"},
                    {"SourceDbiResourceId": "<p>The engine of the source DB instance from which to restore.</p>"},
                    {"SourceDBInstanceIdentifier": "<p>The identifier.</p>"}):
        assert r.with_id_beside_name([resource], formats, cluster_model(operation, {**docs, **changed}),
                                     operation) == [resource]
    assert r.with_id_beside_name([resource], formats, cluster_model(operation, docs, ("SourceDbiResourceId",)),
                                 operation) == [resource]


def template_model(operation: str, name_doc: str, *, listed: bool = False,
                   required: tuple[str, ...] = ()) -> dict[str, dict]:
    """A JSON model whose operation names a template in a `Template` structure by its `TemplateId` or its
    `TemplateName` (`name_doc`), or in each structure of a `Configs` list (`listed`)."""
    shapes = {"String": {"type": "string"},
              "Spec": {"type": "structure", "required": list(required), "members": {
                  "TemplateId": {"shape": "String", "documentation": "<p>The ID of the template.</p>"},
                  "TemplateName": {"shape": "String", "documentation": name_doc}}},
              "Config": {"type": "structure", "members": {"Template": {"shape": "Spec"}}},
              "Configs": {"type": "list", "member": {"shape": "Config"}}}
    member = {"Configs": {"shape": "Configs"}} if listed else {"Template": {"shape": "Spec"}}
    shapes["In"] = {"type": "structure", "members": member}
    return {"svc": {"metadata": {"apiVersion": "2020-01-01", "protocol": "json"},
                    "operations": {operation: {"input": {"shape": "In"}}}, "shapes": shapes}}


def test_a_structures_id_and_name_given_instead_of_each_other_name_one_template():
    either = ("<p>The name of the template.</p> <p>You must specify either the template ID or the template name, "
              "but not both.</p>")
    naming = ("<p>The name of the template.</p> <p>You must specify the TemplateName or the TemplateId, "
              "but not both.</p>")
    assert r.exclusive_siblings(template_model("RunWidgets", either), "RunWidgets", "Template.TemplateId") == {
        "Template.TemplateName"}
    assert r.exclusive_siblings(template_model("RunWidgets", naming, listed=True), "RunWidgets",
                                "Configs[].Template.TemplateId") == {"Configs[].Template.TemplateName"}
    # A required id, a name documented as no alternative, or one not naming the id it stands for, is no selector.
    assert r.exclusive_siblings(template_model("RunWidgets", either, required=("TemplateId",)), "RunWidgets",
                                "Template.TemplateId") == set()
    assert r.exclusive_siblings(template_model("RunWidgets", "<p>The name of the template.</p>"), "RunWidgets",
                                "Template.TemplateId") == set()
    assert r.exclusive_siblings(template_model("RunWidgets", "<p>Give the name or the tag, but not both.</p>"),
                                "RunWidgets", "Template.TemplateId") == set()


def test_a_launch_naming_its_template_by_its_name_finds_that_template():
    formats = {"template": "arn:${Partition}:svc:${Region}:${Account}:template/${TemplateId}",
               "widget": "arn:${Partition}:svc:${Region}:${Account}:widget/${WidgetId}"}
    either = ("<p>The name of the template.</p> <p>You must specify either the template ID or the template name, "
              "but not both.</p>")
    resource = {"type": "template", "fill": {"TemplateId": "Template.TemplateId"}}
    found = {"type": "template", "fill": {}, "find": ["Template.TemplateName"], "when": {"Template.TemplateId": [None]}}
    # A create's too, the template being no type it makes, whether the id was filled before or by this rule.
    models = template_model("RunWidgets", either)
    assert r.with_documented("svc:RunWidgets", ["template", "widget"], formats, models, [resource]) == [
        resource, found]
    assert r.with_documented("svc:RunWidgets", ["template", "widget"], formats, models, []) == [resource, found]
    # A create's own new template is named by no lookup.
    made = template_model("CreateTemplate", either)
    assert r.with_documented("svc:CreateTemplate", ["template"], formats, made, [resource]) == [resource]


def test_the_vendored_table_finds_the_template_a_launch_or_a_fleet_config_names_by_its_name():
    table = json.loads(r.OUTPUT.read_text(encoding="utf-8"))["operations"]
    assert {"type": "launch-template", "fill": {}, "find": ["LaunchTemplate.LaunchTemplateName"],
            "when": {"LaunchTemplate.LaunchTemplateId": [None]}, "apis": ["ec2/2016-11-15"]} in \
        table["ec2:RunInstances"]["resources"]
    configs = "LaunchTemplateConfigs[].LaunchTemplateSpecification."
    for operation in ("ec2:CreateFleet", "ec2:ModifyFleet", "ec2:ModifySpotFleetRequest"):
        assert {"type": "launch-template", "fill": {}, "find": [configs + "LaunchTemplateName"],
                "when": {configs + "LaunchTemplateId": [None]}, "apis": ["ec2/2016-11-15"]} in \
            table[operation]["resources"], operation


def test_a_resource_is_named_when_a_field_of_each_of_a_lists_structures_has_a_value_only_beside_that_lists_find():
    types = ["template"]
    formats = {"template": "arn:${Partition}:svc:${Region}:${Account}:template/${TemplateId}"}
    found = {"type": "template", "fill": {}, "find": ["Configs[].Spec.Name"], "when": {"Configs[].Spec.Id": [None]}}
    nested = {"type": "template", "fill": {}, "find": ["Spec.Name"], "when": {"Spec.Id": [None]}}
    assert r._resource_problems("svc:RunWidgets", found, types, formats) == []
    assert r._resource_problems("svc:RunWidgets", nested, types, formats) == []
    for bad in ({**found, "find": ["Spec.Name"]}, {**found, "find": ["Others[].Spec.Name"]},
                {**found, "when": {"Configs[]": [None]}}):
        assert any("which is no member's values" in problem
                   for problem in r._resource_problems("svc:RunWidgets", bad, types, formats)), bad


def test_create_name_does_not_look_up_an_existing_id():
    formats = {"widget": "arn:${Partition}:svc:${Region}:${Account}:widget/${WidgetId}"}
    docs = {"WidgetId": "<p>The ID of the widget.</p>",
            "WidgetName": "<p>The name of the widget.</p> <p>Specify either the widget ID or the widget name, "
                          "but not both.</p>"}
    resource = {"type": "widget", "fill": {"WidgetId": "WidgetId"}}
    assert r.with_documented("svc:CreateWidget", ["widget"], formats,
                             cluster_model("CreateWidget", docs), [resource]) == [resource]


def test_a_name_for_a_new_resource_does_not_select_an_existing_id():
    formats = {"widget": "arn:${Partition}:svc:${Region}:${Account}:widget/${WidgetId}"}
    models = cluster_model("CreateWidget", {"WidgetName": "<p>A name for the widget.</p>"})
    resource = {"type": "widget", "fill": {}}
    assert r.with_documented("svc:CreateWidget", ["widget"], formats, models, [resource]) == [resource]


def test_paired_added_and_removed_id_lists_both_name_acted_on_resources():
    formats = {"security-group": "arn:${Partition}:ec2:${Region}:${Account}:security-group/${SecurityGroupId}"}
    named = members("AddSecurityGroupIds[]", "RemoveSecurityGroupIds[]")
    shapes = {name: "VpcEndpointSecurityGroupIdList" for name in named}
    resources = r.resources_for("ec2:ModifyVpcEndpoint", ["security-group"], formats, named, shapes=shapes)
    assert resources == [
        {"type": "security-group", "fill": {"SecurityGroupId": "AddSecurityGroupIds[]"}},
        {"type": "security-group", "fill": {"SecurityGroupId": "RemoveSecurityGroupIds[]"}}]
    shapes["RemoveSecurityGroupIds"] = "UnrelatedList"
    assert len(r.resources_for("ec2:ModifyVpcEndpoint", ["security-group"], formats, named, shapes=shapes)) == 1


def test_a_required_arn_of_the_type_leaves_no_open_row_of_it_beside_it():
    # WAF's GetSampledRequests gives a WebAclArn and a Scope: the scope alone would be every web ACL under it.
    formats = {"acl": "arn:${Partition}:svc:${Region}:${Account}:${Scope}/acl/${Name}/${Id}",
               "topic": "arn:${Partition}:svc:${Region}:${Account}:topic/${ClusterName}/${TopicName}"}

    def read(kind: str, required: list[str], **fields: str) -> list[dict]:
        service = model({"GetThing": fields})
        service["shapes"]["GetThingIn"]["required"] = required
        return r.read_resources("svc:GetThing", [kind], formats, {"svc": service})

    by_arn = [{"types": ["acl"], "arn": "AclArn"}]
    open_row = {"type": "acl", "fill": {"Scope": "Scope"}}
    assert read("acl", ["AclArn", "Scope"], AclArn="String", Scope="String") == by_arn
    assert read("acl", ["ResourceArn"], ResourceArn="String", Scope="String") == [
        {"types": ["acl"], "arn": "ResourceArn"}]
    # A request that may leave the ARN out is still checked by what else it gives.
    assert open_row in read("acl", ["Scope"], AclArn="String", Scope="String")

    # The row naming the resource itself, one with a condition, one of another type and one beside another thing's ARN
    # stay.
    for row in ({"type": "acl", "fill": {"Scope": "Scope", "Id": "Id"}}, {**open_row, "when": {"Kind": "ACL"}},
                {"type": "topic", "fill": {"ClusterName": "ClusterName"}}):
        assert r.without_open_beside_arn([*by_arn, row], formats, {"AclArn"}, set()) == [*by_arn, row]
    beside = [{"types": ["topic"], "arn": "ClusterArn"}, {"type": "topic", "fill": {"ClusterName": "ClusterName"}}]
    assert r.without_open_beside_arn(beside, formats, {"ClusterArn"}, set()) == beside

    # An identifier botocore's pattern makes an ARN is one; one that may be a name is not.
    identified = [{"types": ["acl"], "arn": "AclIdentifier"}]
    given, required = [*identified, open_row], {"AclIdentifier"}
    assert r.without_open_beside_arn(given, formats, required, {"AclIdentifier"}) == identified
    assert r.without_open_beside_arn(given, formats, required, set()) == given


def test_nested_record_id_finds_only_containing_and_adjacent_resource_types():
    formats = {kind: "arn:${Partition}:svc:${Region}:${Account}:" + kind + "/${Id}"
               for kind in ("interface", "instance", "subnet")}
    shapes = {
        "String": {"type": "string"},
        "Interface": {"type": "structure", "members": {
            "InterfaceId": {"shape": "String"}, "SubnetId": {"shape": "String"},
            "Attachment": {"shape": "InterfaceAttachment"}}},
        "InterfaceAttachment": {"type": "structure", "members": {
            "AttachmentId": {"shape": "String"}, "InstanceId": {"shape": "String"}}}}
    shapes["Request"] = {"type": "structure", "members": {"AttachmentId": {"shape": "String"}}}
    models = {"svc": {"shapes": shapes, "metadata": {"apiVersion": "2020-01-01", "protocol": "json"},
                      "operations": {"DetachInterface": {"input": {"shape": "Request"}}}}}
    expected = [{"type": kind, "fill": {}, "find": ["AttachmentId"]} for kind in ("instance", "interface")]
    assert r.read_resources("svc:DetachInterface", list(formats), formats, models) == expected
    assert r.with_nested_record_find([], list(formats), formats, members("UnrelatedId"), models) == []
    existing = [{"type": "interface", "fill": {"Id": "InterfaceId"}}]
    assert r.with_nested_record_find(existing, list(formats), formats, members("AttachmentId"), models) == [
        *existing, expected[0]]
    instance = shapes["InterfaceAttachment"]["members"].pop("InstanceId")
    assert r.with_nested_record_find([], list(formats), formats, members("AttachmentId"), models) == []
    shapes["InterfaceAttachment"]["members"]["InstanceId"] = instance
    shapes["Interface"]["members"]["OtherAttachment"] = {"shape": "OtherAttachment"}
    shapes["OtherAttachment"] = {"type": "structure", "members": {
        "OtherAttachmentId": {"shape": "String"}, "InstanceId": {"shape": "String"}}}
    assert r.with_nested_record_find([], list(formats), formats,
                                     members("AttachmentId", "OtherAttachmentId"), models) == []
    shapes["DescribeInterfaceResponse"] = shapes.pop("Interface")
    assert r.with_nested_record_find([], list(formats), formats, members("AttachmentId"), models) == []


# --------------------------------------------------------------------------- #
# PERMISSION_SOURCES: the vendored KMS permissions
# --------------------------------------------------------------------------- #
KEYS_FORMATS = {"alias": "arn:${Partition}:kms:${Region}:${Account}:alias/${Alias}",
                "key": "arn:${Partition}:kms:${Region}:${Account}:key/${KeyId}"}
KEYS_ACTIONS = {"kms:ReEncryptFrom": ["key"], "kms:ReEncryptTo": ["key"], "kms:UpdateAlias": ["alias", "key"],
                "kms:DeleteAlias": ["alias", "key"], "kms:ReplicateKey": ["key"], "kms:CreateKey": []}


def keys_model() -> dict:
    """A model shaped as KMS's: ReEncrypt naming its keys by `SourceKeyId` and `DestinationKeyId`, documented as the
    keys it decrypts and reencrypts with, the alias calls naming an alias whose record holds its `TargetKeyId`."""
    def request(members: dict, required: list[str]) -> dict:
        return {"type": "structure", "members": members, "required": required}
    shapes = {
        "KeyIdType": {"type": "string"}, "AliasNameType": {"type": "string"}, "CiphertextType": {"type": "blob"},
        "RegionType": {"type": "string"},
        "ReEncryptRequest": request({
            "CiphertextBlob": {"shape": "CiphertextType"},
            "SourceKeyId": {"shape": "KeyIdType", "documentation": "<p>Specifies the KMS key that KMS will use to "
                                                                   "decrypt the ciphertext before it is re-encrypted."
                                                                   "</p>"},
            "DestinationKeyId": {"shape": "KeyIdType", "documentation": "<p>A unique identifier for the KMS key that "
                                                                        "is used to reencrypt the data.</p>"}},
            ["DestinationKeyId"]),
        "UpdateAliasRequest": request({"AliasName": {"shape": "AliasNameType"},
                                       "TargetKeyId": {"shape": "KeyIdType"}}, ["AliasName", "TargetKeyId"]),
        "DeleteAliasRequest": request({"AliasName": {"shape": "AliasNameType"}}, ["AliasName"]),
        "ReplicateKeyRequest": request({"KeyId": {"shape": "KeyIdType"}, "ReplicaRegion": {"shape": "RegionType"}},
                                       ["KeyId", "ReplicaRegion"]),
        "KeyMetadata": {"type": "structure", "members": {"KeyId": {"shape": "KeyIdType"}}},
        "AliasListEntry": {"type": "structure", "members": {"AliasName": {"shape": "AliasNameType"},
                                                            "TargetKeyId": {"shape": "KeyIdType"}}},
    }
    operations = {name: {"name": name, "input": {"shape": f"{name}Request"}}
                  for name in ("ReEncrypt", "UpdateAlias", "DeleteAlias", "ReplicateKey")}
    return {"metadata": {"apiVersion": "2020-01-01", "protocol": "json", "endpointPrefix": "kms"}, "operations": operations, "shapes": shapes}


def keys_row(operation: str, actions: list[str], items: list[str]) -> dict:
    return {"operation": operation, "apiReference": f"https://example.com/API_{operation}.html", "actions": actions,
            "description": [], "items": items, "policies": [{"policyType": "Key policy", "resources": "KMS key"}]}


def test_vendored_permissions_check_each_resource_they_list_as_the_action_they_name():
    models = {"kms": keys_model()}
    row = keys_row("ReEncrypt", ["kms:ReEncryptFrom", "kms:ReEncryptTo"],
                   ["kms:ReEncryptFrom on the KMS key used to decrypt",
                    "kms:ReEncryptTo on the KMS key used to encrypt"])
    resources, actions = r.permission_resources("kms:ReEncrypt", "kms:ReEncrypt", [], row, KEYS_ACTIONS,
                                                KEYS_FORMATS, models)
    assert actions == {"kms:ReEncryptFrom": ["key"], "kms:ReEncryptTo": ["key"]}
    assert resources == [{"type": "key", "fill": {"KeyId": "SourceKeyId"}, "action": "kms:ReEncryptFrom"},
                         {"type": "key", "fill": {"KeyId": "DestinationKeyId"}, "action": "kms:ReEncryptTo"}]
    sentence = {"operation": "ReEncrypt", "parameter": "SourceKeyId",
                "sentence": "If you used a symmetric encryption KMS key, AWS KMS can get the KMS key from metadata "
                            "that it adds to the symmetric ciphertext blob."}
    assert r.with_from_metadata(resources, "kms:ReEncrypt", [sentence], models)[2:] == [
        {"types": ["key"], "through": "CiphertextBlob", "when": {"SourceKeyId": [None]}, "action": "kms:ReEncryptFrom"}]


def test_a_listed_resource_no_member_names_is_reached_through_the_record_of_another_it_lists():
    models = {"kms": keys_model()}
    alias = {"type": "alias", "fill": {"Alias": "AliasName"}}
    row = keys_row("UpdateAlias", ["kms:UpdateAlias"],
                   ["The alias", "The currently associated KMS key", "The newly associated KMS key"])
    assert r.permission_resources("kms:UpdateAlias", "kms:UpdateAlias", [alias], row, KEYS_ACTIONS, KEYS_FORMATS,
                                  models) == (
        [alias, {"type": "key", "fill": {"KeyId": "TargetKeyId"}}, {"types": ["key"], "through": "AliasName"}], None)
    row = keys_row("DeleteAlias", ["kms:DeleteAlias"],
                   ["The alias (in an IAM policy)", "The KMS key (in a key policy)"])
    assert r.permission_resources("kms:DeleteAlias", "kms:DeleteAlias", [alias], row, KEYS_ACTIONS, KEYS_FORMATS,
                                  models) == ([alias, {"types": ["key"], "through": "AliasName"}], None)


def test_a_listed_action_on_no_resource_is_one_the_operation_is_checked_as():
    row = keys_row("ReplicateKey", ["kms:ReplicateKey"],
                   ["kms:ReplicateKey on the multi-Region primary key", "kms:CreateKey in an IAM policy in the replica "
                                                                        "Region"])
    assert r.permission_resources("kms:ReplicateKey", "kms:ReplicateKey", [], row, KEYS_ACTIONS, KEYS_FORMATS,
                                  {"kms": keys_model()}) == (
        [{"type": "key", "fill": {"KeyId": "KeyId"}, "action": "kms:ReplicateKey"}],
        {"kms:ReplicateKey": ["key"], "kms:CreateKey": []})


def test_an_action_needed_on_both_keys_is_checked_on_the_named_one_in_the_requests_region_too():
    models = {"kms": keys_model()}
    key = {"type": "key", "fill": {"KeyId": "KeyId"}}
    both = ("To use this operation, the caller needs kms:ReplicateKey permission on both the multi-Region primary key "
            "that will become a replica key and the multi-Region replica key that will become the primary key.")
    row = dict(keys_row("ReplicateKey", ["kms:ReplicateKey"], []), description=[both])
    read = [key], "kms:ReplicateKey", "kms:ReplicateKey", row, ["key"], models
    assert r.with_both_regions(*read) == [key, dict(key, region="ReplicaRegion")]
    assert r.with_both_regions([key], "kms:ReplicateKey", "kms:ReplicateKey", dict(row, description=["Any."]),
                               ["key"], models) == [key]
    with pytest.raises(ValueError, match="names 0 of them"):
        r.with_both_regions([], *read[1:])
    with pytest.raises(ValueError, match="and 0 Regions"):
        r.with_both_regions([key], "kms:DeleteAlias", "kms:ReplicateKey", row, ["key"], models)


def test_vendored_permissions_the_metadata_does_not_bear_out_are_refused():
    models = {"kms": keys_model()}
    unknown = keys_row("ReEncrypt", [], ["kms:ReEncryptAll on the KMS key used to decrypt"])
    with pytest.raises(ValueError, match="does not have"):
        r.permission_resources("kms:ReEncrypt", "kms:ReEncrypt", [], unknown, KEYS_ACTIONS, KEYS_FORMATS, models)
    undocumented = keys_row("ReEncrypt", ["kms:ReEncryptFrom"], ["kms:ReEncryptFrom on the KMS key used to sign"])
    with pytest.raises(ValueError, match="documented as used for"):
        r.permission_resources("kms:ReEncrypt", "kms:ReEncrypt", [], undocumented, KEYS_ACTIONS, KEYS_FORMATS, models)
    sentence = {"operation": "ReEncrypt", "parameter": "SourceKeyId",
                "sentence": "AWS KMS can get the KMS key from metadata that it adds to the envelope."}
    with pytest.raises(ValueError, match="names no member"):
        r.with_from_metadata([], "kms:ReEncrypt", [sentence], models)
    assert r.permission_resources("kms:Encrypt", "kms:Encrypt", [{"type": "key", "fill": {"KeyId": "KeyId"}}],
                                  keys_row("Encrypt", ["kms:Encrypt"], []), KEYS_ACTIONS, KEYS_FORMATS, models) == (
        [{"type": "key", "fill": {"KeyId": "KeyId"}}], None)


def test_an_identifier_given_as_another_arns_resource_names_its_type_by_that_resource():
    identifiers = [{"identifier": "Key ARN", "sentence": "", "format": "arn:{partition}:kms:{region}:{account-id}:key/"
                                                                        "{key-id}"},
                   {"identifier": "Alias ARN", "sentence": "",
                    "format": "arn:{partition}:kms:{region}:{account-id}:alias/{alias-name}"},
                   {"identifier": "Alias name", "sentence": "", "format": "alias/{alias-name}"}]
    assert r.named_resources(identifiers, KEYS_FORMATS) == {"alias"}
    assert r.named_resources(identifiers[:2], KEYS_FORMATS) == set()


def test_an_operation_checked_as_several_actions_checks_each_resource_as_one_of_them(isolated):
    isolated.setattr(r, "PERMISSION_SOURCES", {"svc": Path("svc.json")})
    document = good_document()
    document["arnFormats"]["svc"]["key"] = "arn:${Partition}:svc:${Region}:${Account}:key/${KeyId}"
    entry = {"action": "svc:ReEncrypt", "types": [],
             "actions": {"svc:ReEncryptFrom": ["key"], "svc:ReEncryptTo": ["key"]},
             "resources": [{"type": "key", "fill": {"KeyId": "SourceKeyId"}, "action": "svc:ReEncryptFrom"},
                           {"type": "key", "fill": {"KeyId": "DestinationKeyId"}, "action": "svc:ReEncryptTo"}]}
    document["operations"] = dict(sorted({**document["operations"], "svc:ReEncrypt": entry}.items()))
    assert r.validate(with_apis_named(document)) == []
    unchecked = dict(entry, resources=[{"type": "key", "fill": {"KeyId": "SourceKeyId"}}])
    document["operations"]["svc:ReEncrypt"] = unchecked
    assert any("none of the actions" in problem for problem in r.validate(document))
    # Which operations are so checked --check reads again from what says so; the file only gives each action of the
    # operation's namespace with types it holds ARNs of.
    for several in ({"other:ReEncryptFrom": ["key"], "svc:ReEncryptTo": ["key"]},
                    {"svc:ReEncryptFrom": ["bucket"], "svc:ReEncryptTo": ["key"]}, {}):
        document["operations"]["svc:ReEncrypt"] = dict(entry, actions=several)
        assert any("not several actions of its namespace" in problem for problem in r.validate(document))


def test_every_permission_source_is_written_by_its_own_fetcher():
    for sources, fetchers in ((r.PERMISSION_SOURCES, r.PERMISSION_FETCHERS),
                              (r.ID_EXAMPLE_SOURCES, r.ID_EXAMPLE_FETCHERS),
                              (r.RESOURCE_POLICY_SOURCES, r.RESOURCE_POLICY_FETCHERS)):
        assert set(fetchers) == set(sources)
        for namespace, path in sources.items():
            assert fetchers[namespace].OUTPUT == path, namespace


def test_each_fetcher_verified_by_url_takes_its_pages_whole():
    # verify_sources passes a fetch_all giving its pages by URL to stale as one argument.
    fetchers = {**r.PERMISSION_FETCHERS, **r.ID_EXAMPLE_FETCHERS, **r.ARN_FORMAT_FETCHERS, **r.TAG_INHERITANCE_FETCHERS,
                **r.CATALOG_FETCHERS, **r.STEP_FETCHERS, **r.SAMPLE_FETCHERS, **r.TAG_KEY_FORMAT_FETCHERS}
    for namespace, fetcher in fetchers.items():
        if str(inspect.signature(fetcher.fetch_all).return_annotation).startswith("dict"):
            assert len(inspect.signature(fetcher.stale).parameters) == 2, (namespace, fetcher.__name__)


def test_each_permission_source_is_verified_against_the_pages_its_own_fetcher_reads(tmp_path):
    class Fetcher:
        def __init__(self, page: str):
            self.page = page

        def fetch_all(self):
            return (self.page,)

        def stale(self, source, page):
            return source["says"] != page

    sources = {}
    for namespace, says in (("first", "kept"), ("second", "kept")):
        sources[namespace] = tmp_path / f"{namespace}.json"
        sources[namespace].write_text(json.dumps({"_source": {"pages": [f"https://{namespace}"],
                                                              "fetcher": f"fetch_{namespace}.py"}, "says": says}))
    assert r.verify_sources(sources, {"first": Fetcher("kept"), "second": Fetcher("kept")}) == []
    assert r.verify_sources(sources, {"first": Fetcher("kept"), "second": Fetcher("changed")}) == [
        "https://second and the pages they link to no longer give what second.json holds for second: run "
        "fetch_second.py"]


# --------------------------------------------------------------------------- #
# PERMISSION_SOURCES: the vendored RDS cluster group table
# --------------------------------------------------------------------------- #

def test_an_action_a_vendored_table_authorizes_against_any_resource_alone_is_checked_on_any():
    rows = [{"actions": ["svc:CreateThing"], "authorizedAgainst": "* (the thing doesn't exist yet)", "on": "*"},
            {"actions": ["svc:DeleteThing"], "authorizedAgainst": "The thing (thing)"}]
    named = [{"type": "thing", "fill": {"ThingId": "ThingIdentifier"}}]
    assert r.authorized_against_resources("svc:CreateThing", named, rows) == []
    assert r.authorized_against_resources("svc:DeleteThing", named, rows) == named
    assert r.authorized_against_resources("svc:DescribeThings", named, rows) == named


# --------------------------------------------------------------------------- #
# PERMISSION_SOURCES: the vendored Verified Permissions alias sentence
# --------------------------------------------------------------------------- #

ALIAS_ROW = {"member": "storeId", "alias": "store alias", "resource": "store", "action": "svc:GetStoreAlias",
             "sentences": ["You can use a store alias to reference a store in any operation that accepts a storeId "
                           "field as input."]}
ALIAS_MODELS = {"svc": {"operations": {name: {"input": {"shape": f"{name}Input"}}
                                       for name in ("Get", "Batch", "List", "Filter")},
                        "shapes": {"GetInput": {"type": "structure", "members": {"storeId": {"shape": "Id"}}},
                                   "BatchInput": {"type": "structure", "members": {"requests": {"shape": "Items"}}},
                                   "Items": {"type": "list", "member": {"shape": "Item"}},
                                   "Item": {"type": "structure", "members": {"storeId": {"shape": "Id"},
                                                                             "thingId": {"shape": "Id"}}},
                                   "ListInput": {"type": "structure", "members": {"nextToken": {"shape": "Id"},
                                                                                  "storeIds": {"shape": "Ids"}}},
                                   "Ids": {"type": "list", "member": {"shape": "Id"}},
                                   "FilterInput": {"type": "structure", "members": {"filter": {"shape": "Filter"}}},
                                   "Filter": {"type": "structure", "members": {"storeId": {"shape": "Id"}}},
                                   "Id": {"type": "string"}}}}


def test_a_member_that_may_give_an_alias_checks_the_aliases_action_through_it_beside_the_operations_own():
    known = {"svc:Get": ["store"], "svc:Filter": [], "svc:List": [], "svc:GetStoreAlias": ["store-alias"]}
    store = {"type": "store", "fill": {"StoreId": "storeId"}}
    through = {"types": ["store-alias"], "through": "storeId", "action": "svc:GetStoreAlias"}
    assert r.alias_resources("svc:Get", "svc:Get", [store], [ALIAS_ROW], known, ALIAS_MODELS) == (
        [{**store, "action": "svc:Get"}, through], {"svc:Get": ["store"], "svc:GetStoreAlias": ["store-alias"]})
    # The member in each of a list's structures: the store of each item, and its alias through the same path.
    each = {"type": "store", "fill": {"StoreId": "requests[].storeId"}}
    assert r.alias_resources("svc:Batch", "svc:Get", [each], [ALIAS_ROW], known, ALIAS_MODELS) == (
        [{**each, "action": "svc:Get"}, {**through, "through": "requests[].storeId"}],
        {"svc:Get": ["store"], "svc:GetStoreAlias": ["store-alias"]})
    # An action the Service Reference gives no type of is checked on `*`, the alias's action beside it, here through a
    # structure's member.
    assert r.alias_resources("svc:Filter", "svc:Filter", [], [ALIAS_ROW], known, ALIAS_MODELS) == (
        [{**through, "through": "filter.storeId"}], {"svc:Filter": [], "svc:GetStoreAlias": ["store-alias"]})
    # A list of strings of another name holds no such member.
    assert r.alias_resources("svc:List", "svc:List", [], [ALIAS_ROW], known, ALIAS_MODELS) == ([], None)


def test_an_alias_sentence_naming_another_type_or_a_store_the_rules_read_no_other_way_is_refused():
    known = {"svc:Get": ["store"], "svc:GetStoreAlias": ["store-alias"]}
    with pytest.raises(ValueError, match="not the one type the Service Reference gives that action"):
        r.alias_resources("svc:Get", "svc:Get", [], [{**ALIAS_ROW, "alias": "store nickname"}], known, ALIAS_MODELS)
    with pytest.raises(ValueError, match="which the rules read no store from"):
        r.alias_resources("svc:Get", "svc:Get", [{"type": "store", "fill": {"StoreId": "otherId"}}], [ALIAS_ROW],
                          known, ALIAS_MODELS)


def test_a_member_documented_as_always_prefixed_with_a_types_resource_part_gives_that_part():
    formats = {"store-alias": "arn:${Partition}:svc:${Region}:${Account}:store-alias/${AliasName}",
               "store": "arn:${Partition}:svc::${Account}:store/${StoreId}"}
    models = {"svc": {"operations": {"GetStoreAlias": {"input": {"shape": "GetStoreAliasInput"}}},
                      "shapes": {"GetStoreAliasInput": {"type": "structure", "members": {
                          "aliasName": {"shape": "Id", "documentation": "<p>The alias.</p> <note> <p>The alias name "
                                        "must always be prefixed with <code>store-alias/</code>.</p> </note>"},
                          "storeId": {"shape": "Id", "documentation": "<p>When using an alias name, prefix it with "
                                      "<code>store-alias/</code>.</p>"}}},
                          "Id": {"type": "string"}}}}
    # A member only told to take the prefix when it is an alias (`storeId`) always carries none.
    assert r.prefixed_members(models, "svc:GetStoreAlias", formats) == {"aliasName": {"store-alias"}}


def test_the_vendored_table_checks_a_policy_store_alias_beside_its_store_and_reads_alias_names_whole():
    table = json.loads(r.OUTPUT.read_text(encoding="utf-8"))
    through = {"types": ["policy-store-alias"], "through": "policyStoreId",
               "action": "verifiedpermissions:GetPolicyStoreAlias", "apis": ["json/2021-12-01"]}
    is_authorized = table["operations"]["verifiedpermissions:IsAuthorized"]
    assert is_authorized["actions"] == {"verifiedpermissions:IsAuthorized": ["policy-store"],
                                        "verifiedpermissions:GetPolicyStoreAlias": ["policy-store-alias"]}
    assert is_authorized["resources"] == [
        {"type": "policy-store", "fill": {"PolicyStoreId": "policyStoreId"},
         "action": "verifiedpermissions:IsAuthorized", "apis": ["json/2021-12-01"]}, through]
    # A batch call is checked as the action its API reference includes, on each store its request names.
    assert table["operations"]["verifiedpermissions:BatchIsAuthorized"]["resources"] == [
        {**is_authorized["resources"][0]}, through]
    assert table["operations"]["verifiedpermissions:BatchGetPolicy"]["resources"] == [
        {"type": "policy-store", "fill": {"PolicyStoreId": "requests[].policyStoreId"},
         "action": "verifiedpermissions:GetPolicy", "apis": ["json/2021-12-01"]},
        {**through, "through": "requests[].policyStoreId"}]
    assert table["operations"]["verifiedpermissions:ListPolicyStoreAliases"]["resources"] == [
        {**through, "through": "filter.policyStoreId"}]
    assert table["operations"]["verifiedpermissions:GetPolicyStoreAlias"]["resources"] == [
        {"type": "policy-store-alias", "fill": {"AliasName": "aliasName"}, "partialArn": True,
         "apis": ["json/2021-12-01"]}]
    assert "verifiedpermissions" in table["namespaces"]
    assert "verifiedpermissions" not in table["notCovered"]


def test_a_vendored_table_naming_an_action_the_reference_lacks_or_no_operation_is_checked_as_fails(isolated, tmp_path):
    path = tmp_path / "svc-permissions.json"
    path.write_text(json.dumps({"authorizedAgainst": [{"actions": ["svc:CreateThing"], "authorizedAgainst": "*",
                                                       "on": "*"}]}), encoding="utf-8")
    isolated.setattr(r, "PERMISSION_SOURCES", {"svc": path})
    documents = [{"Name": "svc", "Actions": [{"Name": "CreateThing"}]}]
    r.check_authorized_against(documents, {"svc:CreateThing": {"action": "svc:CreateThing"}})
    with pytest.raises(ValueError, match="authorizes svc:CreateThing against \\*, which no operation the file reads"):
        r.check_authorized_against(documents, {})
    with pytest.raises(ValueError, match="names svc:CreateThing, which the Service Reference does not list"):
        r.check_authorized_against([{"Name": "svc", "Actions": []}], {"svc:CreateThing": {"action": "svc:CreateThing"}})


def test_a_cluster_group_s_create_is_checked_on_any_resource_as_the_aurora_user_guide_has_it():
    operations = json.loads(r.OUTPUT.read_text(encoding="utf-8"))["operations"]
    assert operations["rds:CreateDBClusterGroup"]["resources"] == []
    assert operations["rds:DeleteDBClusterGroup"]["resources"] != []


# --------------------------------------------------------------------------- #
# PERMISSION_SOURCES: the vendored DynamoDB permissions
# --------------------------------------------------------------------------- #
TABLES_FORMATS = {"table": "arn:${Partition}:dynamodb:${Region}:${Account}:table/${TableName}",
                  "index": "arn:${Partition}:dynamodb:${Region}:${Account}:table/${TableName}/index/${IndexName}"}
TABLES_ACTIONS = {"dynamodb:PutItem": ["table"], "dynamodb:DeleteItem": ["table"], "dynamodb:GetItem": ["table"],
                  "dynamodb:ConditionCheckItem": ["table"], "dynamodb:PartiQLSelect": ["index", "table"],
                  "dynamodb:PartiQLInsert": ["table"]}
TABLES_SOURCE = {
    "partiql": {"items": [
        {"text": "To read items using PartiQL for DynamoDB, you must have dynamodb:PartiQLSelect permission on the "
                 "table or index.", "code": ["dynamodb:PartiQLSelect"]},
        {"text": "To insert items using PartiQL for DynamoDB, you must have dynamodb:PartiQLInsert permission on the "
                 "table or index.", "code": ["dynamodb:PartiQLInsert"]}]},
    "transactions": {"sentences": [
        {"text": "Permissions for Put, Delete, and Get actions are governed by the permissions used for the underlying "
                 "PutItem, DeleteItem, and GetItem operations.",
         "code": ["Put", "Delete", "Get", "PutItem", "DeleteItem", "GetItem"]},
        {"text": "For the ConditionCheck action, you can use the dynamodb:ConditionCheckItem permission in IAM "
                 "policies.", "code": ["ConditionCheck", "dynamodb:ConditionCheckItem"]}]},
}


def dynamodb_model() -> dict:
    """A model shaped as DynamoDB's: a transaction's items, PartiQL statements alone and in a list, a batch keyed by
    the shape a table's name has, and a map keyed by any string."""
    shapes = {
        "TableArn": {"type": "string"}, "PartiQLStatement": {"type": "string"}, "Name": {"type": "string"},
        "Item": {"type": "structure", "members": {"TableName": {"shape": "TableArn"}}},
        "TransactWriteItem": {"type": "structure", "members": {"ConditionCheck": {"shape": "Item"},
                                                                "Put": {"shape": "Item"}, "Delete": {"shape": "Item"}}},
        "TransactWriteItemList": {"type": "list", "member": {"shape": "TransactWriteItem"}},
        "BatchStatementRequest": {"type": "structure", "members": {"Statement": {"shape": "PartiQLStatement"}}},
        "PartiQLBatchRequest": {"type": "list", "member": {"shape": "BatchStatementRequest"}},
        "BatchGetRequestMap": {"type": "map", "key": {"shape": "TableArn"}, "value": {"shape": "Item"}},
        "VariablesMap": {"type": "map", "key": {"shape": "Name"}, "value": {"shape": "Name"}},
        "TransactWriteItemsInput": {"type": "structure", "members": {"TransactItems": {"shape":
                                                                                        "TransactWriteItemList"}}},
        "ExecuteStatementInput": {"type": "structure", "members": {"Statement": {"shape": "PartiQLStatement"}}},
        "BatchExecuteStatementInput": {"type": "structure",
                                       "members": {"Statements": {"shape": "PartiQLBatchRequest"}}},
        "BatchGetItemInput": {"type": "structure", "members": {"RequestItems": {"shape": "BatchGetRequestMap"},
                                                               "Variables": {"shape": "VariablesMap"}}},
    }
    operations = {name: {"name": name, "input": {"shape": f"{name}Input"}}
                  for name in ("TransactWriteItems", "ExecuteStatement", "BatchExecuteStatement", "BatchGetItem")}
    return {"metadata": {"apiVersion": "2020-01-01", "protocol": "json", "endpointPrefix": "dynamodb"}, "operations": operations, "shapes": shapes}


def test_each_transaction_item_is_checked_as_the_action_the_vendored_page_gives_its_kind():
    kinds = r.item_actions(TABLES_SOURCE, "dynamodb")
    assert kinds == {"Put": "dynamodb:PutItem", "Delete": "dynamodb:DeleteItem", "Get": "dynamodb:GetItem",
                     "ConditionCheck": "dynamodb:ConditionCheckItem"}
    assert r.item_resources("dynamodb:TransactWriteItems", kinds, TABLES_ACTIONS, TABLES_FORMATS,
                            {"dynamodb": dynamodb_model()}) == [
        {"type": "table", "fill": {"TableName": "TransactItems[].ConditionCheck.TableName"},
         "action": "dynamodb:ConditionCheckItem"},
        {"type": "table", "fill": {"TableName": "TransactItems[].Put.TableName"}, "action": "dynamodb:PutItem"},
        {"type": "table", "fill": {"TableName": "TransactItems[].Delete.TableName"}, "action": "dynamodb:DeleteItem"}]
    assert r.item_resources("dynamodb:ExecuteStatement", kinds, TABLES_ACTIONS, TABLES_FORMATS,
                            {"dynamodb": dynamodb_model()}) == []
    with pytest.raises(ValueError, match="pairs no kinds"):
        r.item_actions({"transactions": {"sentences": [{"text": "Put.", "code": ["Put"]}]}}, "dynamodb")


def test_each_statement_is_checked_as_the_action_of_its_verb_on_its_table_or_index():
    models = {"dynamodb": dynamodb_model()}
    assert r.statement_resources("dynamodb:ExecuteStatement", TABLES_SOURCE, TABLES_ACTIONS, TABLES_FORMATS,
                                 models) == [
        {"types": ["index", "table"], "statement": "Statement", "verb": "SELECT",
         "names": {"TableName": "table", "IndexName": "index"}, "action": "dynamodb:PartiQLSelect"},
        {"types": ["table"], "statement": "Statement", "verb": "INSERT", "names": {"TableName": "table"},
         "action": "dynamodb:PartiQLInsert"}]
    assert [row["statement"] for row in r.statement_resources(
        "dynamodb:BatchExecuteStatement", TABLES_SOURCE, TABLES_ACTIONS, TABLES_FORMATS, models)] == \
        ["Statements[].Statement", "Statements[].Statement"]
    assert r.statement_resources("dynamodb:TransactWriteItems", TABLES_SOURCE, TABLES_ACTIONS, TABLES_FORMATS,
                                 models) == []
    unknown = {"partiql": {"items": [{"text": "To scan items using PartiQL for DynamoDB, you must have "
                                              "dynamodb:PartiQLScan permission on the table.",
                                      "code": ["dynamodb:PartiQLScan"]}]}}
    with pytest.raises(ValueError, match="names no action"):
        r.statement_resources("dynamodb:ExecuteStatement", unknown, TABLES_ACTIONS, TABLES_FORMATS, models)


def test_a_map_keyed_by_the_shape_a_types_name_has_names_that_type_by_its_keys():
    models = {"dynamodb": dynamodb_model()}
    assert r.with_map_keys([], ["table"], TABLES_FORMATS, models, "BatchGetItem") == [
        {"type": "table", "fill": {"TableName": "RequestItems{}"}}]
    # A type a rule already names, and a map keyed by any string, add nothing.
    named = [{"type": "table", "fill": {"TableName": "TableName"}}]
    assert r.with_map_keys(named, ["table"], TABLES_FORMATS, models, "BatchGetItem") == named
    assert r.FILL_PATH_RE.match("RequestItems{}") and r.FILL_PATH_RE.match("TransactItems[].Put.TableName")


def test_a_statement_resource_names_its_member_verb_and_every_variable_of_its_types():
    good = {"types": ["index", "table"], "statement": "Statements[].Statement", "verb": "SELECT",
            "names": {"TableName": "table", "IndexName": "index"}}
    assert r._resource_problems("dynamodb:BatchExecuteStatement", good, {"index", "table"}, TABLES_FORMATS) == []
    for bad in (dict(good, verb="select"), dict(good, names={"TableName": "table"}),
                dict(good, statement="a..d"), dict(good, types=["stream"])):
        assert r._resource_problems("dynamodb:BatchExecuteStatement", bad, {"index", "table"}, TABLES_FORMATS)


BULK_FORMATS = {**TABLES_FORMATS,
                "bulk-operation": "arn:${Partition}:dynamodb:${Region}:${Account}:bulk-operation/${BulkOperationId}"}
BULK_ACTIONS = {"dynamodb:StartBulkPutItems": [], "dynamodb:StartBulkOperation": ["bulk-operation"],
                "dynamodb:BulkPutItems": ["table"], "dynamodb:DescribeBulkOperation": ["bulk-operation"],
                "dynamodb:RestoreTableToPointInTime": ["table"], "dynamodb:PutItem": ["table"],
                "dynamodb:GetItem": ["table"], "dynamodb:CreateTableReplica": ["table"]}
BULK_SOURCE = {"actionTable": {"lead": "Bulk put items requires the following IAM actions.", "rows": [
    {"action": "dynamodb:StartBulkOperation", "scope": "bulk-operation/*",
     "description": "Required to start a bulk put items operation."},
    {"action": "dynamodb:BulkPutItems", "scope": "The target table",
     "description": "Required to write items to the target table during a bulk put items operation."},
    {"action": "dynamodb:DescribeBulkOperation", "scope": "The operation ARN",
     "description": "Required to monitor an operation."}]}}
RESTORE_NOTES = [{"text": "DynamoDB RestoreTableToPointInTime permissions are necessary on the source table, and "
                          "DynamoDB read and write permissions on the target table are necessary for restore "
                          "functionality.", "code": []},
                 {"text": "You can't grant permissions for the ListBackups action on a specific table.", "code": []}]
RESTORE_SOURCE = {"policyNotes": {"examples": [
    {"heading": "Example 1", "lead": {"text": "Allows the CreateBackup action:", "code": ["CreateBackup"]},
     "statements": [{"effect": "Allow", "actions": ["dynamodb:CreateBackup", "dynamodb:PutItem", "dynamodb:GetItem"],
                     "resources": ["*"]}], "notes": RESTORE_NOTES},
    {"heading": "Example 5", "lead": {"text": "Allows DescribeBackup and denies DeleteBackup:",
                                      "code": ["DescribeBackup", "DeleteBackup"]},
     "statements": [{"effect": "Allow", "actions": ["dynamodb:DescribeBackup"], "resources": ["*"]},
                    {"effect": "Allow", "actions": ["dynamodb:PutItem", "dynamodb:GetItem"], "resources": ["*"]},
                    {"effect": "Deny", "actions": ["dynamodb:DeleteBackup"], "resources": ["*"]}],
     "notes": RESTORE_NOTES[:1]}]}}


def bulk_model() -> dict:
    """A model shaped as DynamoDB's bulk put items and restores: a table named by its name or ARN, a source and a target
    table, and a request naming no table."""
    shapes = {"TableArn": {"type": "string"}, "TableName": {"type": "string"}, "ClientToken": {"type": "string"},
              "StartBulkPutItemsInput": {"type": "structure", "members": {"TableName": {"shape": "TableArn"},
                                                                          "ClientToken": {"shape": "ClientToken"}}},
              "RestoreTableToPointInTimeInput": {"type": "structure", "members": {
                  "SourceTableName": {"shape": "TableName"}, "TargetTableName": {"shape": "TableName"}}},
              "ListTablesInput": {"type": "structure", "members": {"ClientToken": {"shape": "ClientToken"}}}}
    operations = {name: {"name": name, "input": {"shape": f"{name}Input"}}
                  for name in ("StartBulkPutItems", "RestoreTableToPointInTime", "ListTables")}
    return {"metadata": {"apiVersion": "2012-08-10", "protocol": "json", "endpointPrefix": "dynamodb"},
            "operations": operations, "shapes": shapes}


def test_an_operation_authorized_by_a_vendored_tables_actions_is_checked_as_each_on_its_scope():
    models = {"dynamodb": bulk_model()}
    expected = ([{"type": "bulk-operation", "fill": {}, "action": "dynamodb:StartBulkOperation"},
                 {"type": "table", "fill": {"TableName": "TableName"}, "action": "dynamodb:BulkPutItems"}],
                {"dynamodb:StartBulkOperation": ["bulk-operation"], "dynamodb:BulkPutItems": ["table"]})
    listed = {"dynamodb:BulkPutItems", "dynamodb:StartBulkOperation"}
    assert r.action_table_resources("dynamodb:StartBulkPutItems", "dynamodb:StartBulkPutItems", [], BULK_SOURCE,
                                    BULK_ACTIONS, listed, BULK_FORMATS, models) == expected
    # --check gives the actions the file records, the operation's own among them.
    assert r.action_table_resources("dynamodb:StartBulkPutItems", "dynamodb:StartBulkPutItems", [], BULK_SOURCE,
                                    BULK_ACTIONS, listed | {"dynamodb:StartBulkPutItems"}, BULK_FORMATS,
                                    models) == expected
    # An operation checked as an action of the table, or authorized by one outside it too, is left as it is.
    named = [{"types": ["bulk-operation"], "arn": "BulkOperationArn"}]
    assert r.action_table_resources("dynamodb:DescribeBulkOperation", "dynamodb:DescribeBulkOperation", named,
                                    BULK_SOURCE, BULK_ACTIONS, {"dynamodb:DescribeBulkOperation"}, BULK_FORMATS,
                                    models) == (named, None)
    assert r.action_table_resources("dynamodb:StartBulkPutItems", "dynamodb:StartBulkPutItems", [], BULK_SOURCE,
                                    BULK_ACTIONS, listed | {"dynamodb:PutItem"}, BULK_FORMATS, models) == ([], None)


@pytest.mark.parametrize("operation, resources, lead", [
    ("dynamodb:StartImport", [], "Bulk put items requires the following IAM actions."),
    ("dynamodb:StartBulkPutItems", [{"type": "table", "fill": {"TableName": "TableName"}}],
     "Bulk put items requires the following IAM actions."),
    ("dynamodb:StartBulkPutItems", [], "Bulk put items needs the following IAM actions."),
])
def test_a_vendored_tables_actions_authorizing_an_operation_it_does_not_name_fail_the_generation(operation, resources,
                                                                                                 lead):
    source = {"actionTable": dict(BULK_SOURCE["actionTable"], lead=lead)}
    with pytest.raises(ValueError, match="names no such operation"):
        r.action_table_resources(operation, operation, resources, source, BULK_ACTIONS,
                                 {"dynamodb:BulkPutItems", "dynamodb:StartBulkOperation"}, BULK_FORMATS,
                                 {"dynamodb": bulk_model()})


def test_an_operation_a_note_under_vendored_example_policies_names_is_checked_as_their_actions_on_its_scope():
    models = {"dynamodb": bulk_model()}
    own = [{"type": "table", "fill": {"TableName": "SourceTableName"}}]
    listed = {"dynamodb:PutItem", "dynamodb:GetItem", "dynamodb:CreateTableReplica"}
    assert r.policy_note_resources("dynamodb:RestoreTableToPointInTime", "dynamodb:RestoreTableToPointInTime", own,
                                   RESTORE_SOURCE, BULK_ACTIONS, listed, BULK_FORMATS, models) == (
        [{"type": "table", "fill": {"TableName": "SourceTableName"}, "action": "dynamodb:RestoreTableToPointInTime"},
         {"type": "table", "fill": {"TableName": "TargetTableName"}, "action": "dynamodb:PutItem"},
         {"type": "table", "fill": {"TableName": "TargetTableName"}, "action": "dynamodb:GetItem"}],
        {"dynamodb:RestoreTableToPointInTime": ["table"], "dynamodb:PutItem": ["table"],
         "dynamodb:GetItem": ["table"]})
    assert r.policy_note_resources("dynamodb:StartBulkPutItems", "dynamodb:StartBulkPutItems", [], RESTORE_SOURCE,
                                   BULK_ACTIONS, listed, BULK_FORMATS, models) == ([], None)
    # Examples allowing the same actions in another order agree, in the first one's order.
    examples = RESTORE_SOURCE["policyNotes"]["examples"]
    reordered = {"policyNotes": {"examples": [examples[0], dict(examples[1], statements=[
        {"effect": "Allow", "actions": ["dynamodb:GetItem", "dynamodb:PutItem"], "resources": ["*"]}])]}}
    assert [row["action"] for row in r.policy_note_resources(
        "dynamodb:RestoreTableToPointInTime", "dynamodb:RestoreTableToPointInTime", own, reordered, BULK_ACTIONS,
        listed, BULK_FORMATS, models)[0]] == ["dynamodb:RestoreTableToPointInTime", "dynamodb:PutItem",
                                              "dynamodb:GetItem"]


def test_vendored_notes_disagreeing_or_naming_an_action_the_reference_does_not_list_fail_the_generation():
    models = {"dynamodb": bulk_model()}
    own = [{"type": "table", "fill": {"TableName": "SourceTableName"}}]
    with pytest.raises(ValueError, match="not all of which"):
        r.policy_note_resources("dynamodb:RestoreTableToPointInTime", "dynamodb:RestoreTableToPointInTime", own,
                                RESTORE_SOURCE, BULK_ACTIONS, {"dynamodb:PutItem"}, BULK_FORMATS, models)
    examples = RESTORE_SOURCE["policyNotes"]["examples"]
    disagreeing = {"policyNotes": {"examples": [examples[0], dict(examples[1], statements=examples[1]["statements"][1:2]
                                                                  + [{"effect": "Allow", "resources": ["*"],
                                                                      "actions": ["dynamodb:Scan"]}])]}}
    with pytest.raises(ValueError, match="not one set of actions"):
        r.policy_note_resources("dynamodb:RestoreTableToPointInTime", "dynamodb:RestoreTableToPointInTime", own,
                                disagreeing, BULK_ACTIONS, {"dynamodb:PutItem", "dynamodb:GetItem", "dynamodb:Scan"},
                                BULK_FORMATS, models)


@pytest.mark.parametrize("operation, action, scope, refusal", [
    ("dynamodb:StartBulkPutItems", "dynamodb:BulkPutItems", "The operation ARN", "names none of the types"),
    ("dynamodb:StartBulkPutItems", "dynamodb:BulkPutItems", "index/*", "names none of the types"),
    ("dynamodb:ListTables", "dynamodb:PutItem", "The target table", "in 0 ways, not one"),
])
def test_a_vendored_scope_naming_no_type_of_its_action_or_none_of_the_request_fails_the_generation(operation, action,
                                                                                                    scope, refusal):
    with pytest.raises(ValueError, match=refusal):
        r._scoped_resource(operation, action, scope, BULK_ACTIONS, BULK_FORMATS, {"dynamodb": bulk_model()})


# --------------------------------------------------------------------------- #
# PERMISSION_SOURCES: the vendored IAM identifiers
# --------------------------------------------------------------------------- #
USERS_FORMATS = {"user": "arn:${Partition}:iam::${Account}:user/${UserNameWithPath}",
                 "group": "arn:${Partition}:iam::${Account}:group/${GroupNameWithPath}",
                 "saml-provider": "arn:${Partition}:iam::${Account}:saml-provider/${SamlProviderName}",
                 "mfa": "arn:${Partition}:iam::${Account}:mfa/${MfaTokenIdWithPath}",
                 "role": "arn:${Partition}:iam::${Account}:role/${RoleNameWithPath}"}
USERS_ARNS = {"syntax": ["arn:aws:iam::{account}:root", "arn:aws:iam::{account}:user/{user-name-with-path}",
                         "arn:aws:iam::{account}:group/{group-name-with-path}",
                         "arn:aws:iam::{account}:mfa/{virtual-device-name-with-path}",
                         "arn:aws:iam::{account}:saml-provider/{provider-name}"],
              "paths": ["If you use the IAM API or AWS Command Line Interface (AWS CLI) to create IAM resources, you "
                        "can add an optional path."]}


def iam_model() -> dict:
    """A model shaped as IAM's: creates taking a path, a rename, an operation acting on its signer, a device by its
    serial number and a deletion task."""
    shapes = {"name": {"type": "string"}}
    members = {
        "CreateUser": ["Path", "UserName"], "CreateVirtualMFADevice": ["Path", "VirtualMFADeviceName"],
        "UpdateGroup": ["GroupName", "NewPath", "NewGroupName"], "UpdateUser": ["UserName", "NewUserName"],
        "GetUser": ["UserName"], "ChangePassword": ["OldPassword", "NewPassword"], "TagMFADevice": ["SerialNumber"],
        "GetServiceLinkedRoleDeletionStatus": ["DeletionTaskId"],
    }
    for operation, names in members.items():
        shapes[f"{operation}Request"] = {"type": "structure", "members": {name: {"shape": "name"} for name in names}}
    operations = {name: {"name": name, "input": {"shape": f"{name}Request"}} for name in members}
    return {"metadata": {"apiVersion": "2020-01-01", "protocol": "query", "endpointPrefix": "iam"}, "operations": operations, "shapes": shapes}


def test_the_identifiers_give_the_types_whose_arn_holds_a_name_after_its_path():
    assert r.path_types(USERS_ARNS, USERS_FORMATS) == {
        "user": (["user", "name"], "path"), "group": (["group", "name"], "path"),
        "mfa": (["virtual", "device", "name"], "path")}


def test_a_create_names_what_it_makes_by_its_name_after_its_path():
    models = {"iam": iam_model()}
    assert r.with_paths([{"type": "user", "fill": {"UserNameWithPath": "Path"}}], "iam:CreateUser", USERS_ARNS,
                        USERS_FORMATS, models) == [
        {"type": "user", "fill": {"UserNameWithPath": "UserName"}, "path": "Path"}]
    assert r.with_paths([{"type": "mfa", "fill": {"MfaTokenIdWithPath": "Path"}}], "iam:CreateVirtualMFADevice",
                        USERS_ARNS, USERS_FORMATS, models) == [
        {"type": "mfa", "fill": {"MfaTokenIdWithPath": "VirtualMFADeviceName"}, "path": "Path"}]
    # A request giving no path, and identifiers saying nothing of paths a create gives, leave the resources as they are.
    named = [{"type": "user", "fill": {"UserNameWithPath": "UserName"}}]
    assert r.with_paths(named, "iam:GetUser", USERS_ARNS, USERS_FORMATS, models) == named
    assert r.with_paths([{"type": "user", "fill": {"UserNameWithPath": "Path"}}], "iam:CreateUser",
                        dict(USERS_ARNS, paths=[]), USERS_FORMATS, models) == [
        {"type": "user", "fill": {"UserNameWithPath": "Path"}}]


def test_a_rename_also_names_the_resource_under_its_new_name_and_path():
    models = {"iam": iam_model()}
    sentence = [{"operation": "UpdateGroup", "parameter": None,
                 "sentence": "The person making the request (the principal), must have permission to change the role "
                             "group with the old name and the new name."}]
    old = [{"type": "group", "fill": {"GroupNameWithPath": "GroupName"}}]
    assert r.with_renames(old, "iam:UpdateGroup", sentence, USERS_ARNS, USERS_FORMATS, models) == old + [
        {"type": "group", "fill": {"GroupNameWithPath": "NewGroupName"}, "path": "NewPath", "renames": "GroupName"}]
    assert r.with_renames(old, "iam:UpdateGroup", [], USERS_ARNS, USERS_FORMATS, models) == old
    # A rename whose request gives no new path is refused rather than read half.
    with pytest.raises(ValueError, match="no NewUserName and NewPath"):
        r.with_renames([{"type": "user", "fill": {"UserNameWithPath": "UserName"}}], "iam:UpdateUser", sentence,
                       USERS_ARNS, USERS_FORMATS, models)


def test_an_operation_acting_on_its_signer_names_that_user_when_its_request_names_none():
    models = {"iam": iam_model()}
    get_user = [{"operation": "GetUser", "parameter": None,
                 "sentence": "If you do not specify a user name, IAM determines the user name implicitly based on the "
                             "AWS access key ID used to sign the request."},
                {"operation": "GetUser", "parameter": "UserName",
                 "sentence": "If it is not included, it defaults to the user making the request."}]
    assert r.with_signing_user([], "iam:GetUser", ["user"], get_user, models) == [
        {"types": ["user"], "signer": True, "when": {"UserName": [None]}}]
    change = [{"operation": "ChangePassword", "parameter": None,
               "sentence": "Changes the password of the IAM user who is calling this operation."}]
    assert r.with_signing_user([], "iam:ChangePassword", ["user"], change, models) == [
        {"types": ["user"], "signer": True}]
    assert r.with_signing_user([], "iam:GetUser", ["user"], [], models) == []
    with pytest.raises(ValueError, match="not one of each"):
        r.with_signing_user([], "iam:GetUser", ["group"], get_user, models)


def test_a_member_whose_value_is_the_resources_arn_names_it_and_a_formats_type_is_named_through_it():
    models = {"iam": iam_model()}
    serial = [{"operation": "TagMFADevice", "parameter": "SerialNumber",
               "sentence": "For virtual MFA devices, the serial number is the same as the ARN."}]
    assert r.with_same_as_arn([], "iam:TagMFADevice", ["mfa"], serial, USERS_FORMATS, models) == [
        {"types": ["mfa"], "arn": "SerialNumber"}]
    task = [{"operation": "GetServiceLinkedRoleDeletionStatus", "parameter": "DeletionTaskId",
             "sentence": "This identifier is returned by the DeleteServiceLinkedRole operation in the format "
                         "task/aws-service-role/<service-principal-name>/<role-name>/<task-uuid>."}]
    assert r.with_formats([], "iam:GetServiceLinkedRoleDeletionStatus", ["role"], task, models) == [
        {"types": ["role"], "through": "DeletionTaskId"}]
    named = [{"type": "role", "fill": {"RoleNameWithPath": "RoleName"}}]
    assert r.with_formats(named, "iam:GetServiceLinkedRoleDeletionStatus", ["role"], task, models) == named


def test_a_resource_named_after_its_path_or_signed_for_is_checked():
    types = {"user", "group"}
    good = {"type": "user", "fill": {"UserNameWithPath": "UserName"}, "path": "Path"}
    renamed = {"type": "group", "fill": {"GroupNameWithPath": "NewGroupName"}, "path": "NewPath",
               "renames": "GroupName"}
    signer = {"types": ["user"], "signer": True, "when": {"UserName": [None]}}
    for resource in (good, renamed, signer, {"types": ["user"], "signer": True}):
        assert r._resource_problems("iam:Op", resource, types, USERS_FORMATS) == [], resource
    for bad in (dict(good, path="Paths[]"), dict(good, find=["UserName"]), dict(renamed, path=None),
                {"type": "group", "fill": {"GroupNameWithPath": "NewGroupName"}, "renames": "GroupName"},
                dict(signer, signer="yes"), dict(signer, types=["user", "group"]), dict(signer, fill={})):
        assert r._resource_problems("iam:Op", bad, types, USERS_FORMATS), bad



def test_botocore_prose_does_not_grant_resource_owner_scope(tmp_path):
    service = model({"GetThing": {"ThingOwnerAWSAccountId": "String"}})
    shape = service["operations"]["GetThing"]["input"]["shape"]
    service["shapes"][shape]["members"]["ThingOwnerAWSAccountId"]["documentation"] = (
        "<p>The AWS account ID of the account that created the thing.</p>")
    write_models(tmp_path, {"svc": service})
    models = r.load_models(tmp_path, {"svc"})
    assert r.account_members(models, "GetThing") == []
    assert r.owner_account_members(models, "svc:GetThing") == set()


def test_vendored_sqs_owner_scope_is_emitted_by_resource_generation(tmp_path):
    service = model({"GetQueueUrl": {"QueueName": "String", "QueueOwnerAWSAccountId": "String"},
                     "CreateQueue": {"QueueName": "String", "QueueOwnerAWSAccountId": "String"}})
    write_models(tmp_path, {"sqs": service})
    models = r.load_models(tmp_path, {"sqs"})
    formats = {"queue": "arn:${Partition}:sqs:${Region}:${Account}:${QueueName}"}
    assert r.read_resources("sqs:GetQueueUrl", ["queue"], formats, models) == [
        {"type": "queue", "fill": {"QueueName": "QueueName"},
         "account": "QueueOwnerAWSAccountId", "accountOnly": True}]
    assert r.read_resources("sqs:CreateQueue", ["queue"], formats, models) == [
        {"type": "queue", "fill": {"QueueName": "QueueName"}}]


def test_vendored_owner_uses_its_namespaces_fetcher(tmp_path, monkeypatch):
    service = model({"GetThing": {"Owner": "String"}})
    write_models(tmp_path, {"svc": service})
    source = tmp_path / "owners.json"
    source.write_text(json.dumps({"owners": [{"operation": "GetThing", "parameter": "Owner",
                                            "sentence": "The thing owner."}]}))
    monkeypatch.setitem(r.OWNER_ACCOUNT_SOURCES, "svc", source)
    monkeypatch.setitem(r.OWNER_ACCOUNT_FETCHERS, "svc", SimpleNamespace(OWNER_RE=re.compile(r"The thing owner\.")))
    assert r.owner_account_members(r.load_models(tmp_path, {"svc"}), "svc:GetThing") == {"Owner"}


def test_vendored_owner_requires_a_modeled_string(tmp_path):
    service = model({"GetQueueUrl": {"QueueName": "String"}})
    write_models(tmp_path, {"sqs": service})
    with pytest.raises(ValueError, match="not a modeled string"):
        r.owner_account_members(r.load_models(tmp_path, {"sqs"}), "sqs:GetQueueUrl")


def reference_endpoint_model():
    return {"ec2": {"operations": {"CreateVpcEndpoint": {"output": {"shape": "Result"}}}, "shapes": {
        "Result": {"type": "structure", "members": {"VpcEndpoint": {
            "shape": "VpcEndpoint", "locationName": "vpcEndpoint"}}},
        "VpcEndpoint": {"type": "structure", "members": {"VpcEndpointId": {
            "shape": "VpcEndpointId", "locationName": "vpcEndpointId"}}},
        "VpcEndpointId": {"type": "string"},
    }}}


def reference_endpoint_source(value="vpce-abc12345"):
    return {"namespace": "ec2", "operations": {"CreateVpcEndpoint": {"examples": [
        {"path": ["vpcEndpoint", "vpcEndpointId"], "value": value}]}}}


def test_reference_prefix_comes_from_the_response_value_and_modeled_shape():
    models = reference_endpoint_model()
    assert r.reference_id_prefixes(models, ("vpc-endpoint",), reference_endpoint_source()) == {
        "vpc-endpoint": "vpce-"}
    assert r.reference_id_prefixes(models, ("vpc-endpoint",), reference_endpoint_source("changed-12345678")) == {
        "vpc-endpoint": "changed-"}
    # EC2 often gives an id the generic String shape: the member's name still names the type.
    models["ec2"]["shapes"]["VpcEndpoint"]["members"]["VpcEndpointId"]["shape"] = "String"
    models["ec2"]["shapes"]["String"] = {"type": "string"}
    assert r.reference_id_prefixes(models, ("vpc-endpoint",), reference_endpoint_source()) == {
        "vpc-endpoint": "vpce-"}
    members = models["ec2"]["shapes"]["VpcEndpoint"]["members"]
    members["UnrelatedId"] = members.pop("VpcEndpointId")
    assert r.reference_id_prefixes(models, ("vpc-endpoint",), reference_endpoint_source()) == {}


def test_reference_example_path_drift_and_conflicting_prefixes_fail_closed():
    models = reference_endpoint_model()
    source = reference_endpoint_source()
    source["operations"]["CreateVpcEndpoint"]["examples"][0]["path"] = ["missing"]
    with pytest.raises(ValueError, match="not in botocore"):
        r.reference_id_prefixes(models, ("vpc-endpoint",), source)
    source = reference_endpoint_source()
    source["operations"]["CreateVpcEndpoint"]["examples"] += reference_endpoint_source("other-12345678")[
        "operations"]["CreateVpcEndpoint"]["examples"]
    with pytest.raises(ValueError, match="conflicting"):
        r.reference_id_prefixes(models, ("vpc-endpoint",), source)


def test_a_reference_prefix_joins_botocores_without_making_a_typed_list(monkeypatch, tmp_path):
    source = tmp_path / "examples.json"
    source.write_text(json.dumps(reference_endpoint_source()))
    monkeypatch.setattr(r, "ID_EXAMPLE_SOURCES", {"ec2": source})
    monkeypatch.setattr(r, "namespace_id_prefixes", lambda *args: {"instance": "i-"})
    found = r.documented_id_prefixes("ec2", reference_endpoint_model(), ("instance", "vpc-endpoint"))
    assert found.prefixes == {"instance": "i-", "vpc-endpoint": "vpce-"}
    assert found.typed == frozenset({"instance"})
    monkeypatch.setattr(r, "namespace_id_prefixes", lambda *args: {"vpc-endpoint": "other-"})
    with pytest.raises(ValueError, match="disagree"):
        r.documented_id_prefixes("ec2", reference_endpoint_model(), ("instance", "vpc-endpoint"))


def test_the_vendored_ec2_examples_give_tag_calls_the_endpoint_prefix_and_leave_endpoint_deletion_typed():
    data, _ = r.resolve_botocore_data(None)
    models = r.load_models(data, {"ec2"})
    examples = r.load_examples(data, {"ec2"})
    kinds = tuple(json.loads(r.OUTPUT.read_text(encoding="utf-8"))["arnFormats"]["ec2"])
    known = r.namespace_id_prefixes("ec2", models, kinds, examples)
    merged = r.documented_id_prefixes("ec2", models, kinds, examples)
    assert "vpc-endpoint" not in known
    assert merged.prefixes["vpc-endpoint"] == "vpce-"
    formats = {"vpc-endpoint": "arn:${Partition}:ec2:${Region}:${Account}:vpc-endpoint/${VpcEndpointId}"}
    for operation in ("ec2:CreateTags", "ec2:DeleteTags"):
        assert r.id_targets(operation, ["vpc-endpoint"], formats, models, merged)["prefixes"] == {
            "vpc-endpoint": "vpce-"}
    assert r.id_targets("ec2:DeleteVpcEndpoints", ["vpc-endpoint"], formats, models, merged) == \
        r.id_targets("ec2:DeleteVpcEndpoints", ["vpc-endpoint"], formats, models, known)


SSM_NODE_PREFIXES = {"instance": "i-", "managed-instance": "mi-"}
SSM_SESSION_TARGET = {"types": ["instance", "managed-instance"], "through": "Target", "prefixes": SSM_NODE_PREFIXES}
SSM_SESSION_FORMATS = {
    "document": "arn:${Partition}:ssm:${Region}:${Account}:document/${DocumentName}",
    "instance": "arn:${Partition}:ec2:${Region}:${Account}:instance/${InstanceId}",
    "managed-instance": "arn:${Partition}:ssm:${Region}:${Account}:managed-instance/${InstanceId}",
    "task": "arn:${Partition}:ecs:${Region}:${Account}:task/${TaskId}",
}


@pytest.fixture
def session_models() -> dict[str, dict]:
    return {"ssm": {
        "metadata": {"apiVersion": "2020-01-01", "protocol": "json"},
        "operations": {operation: {"input": {"shape": operation + "Request"}}
                       for operation in ("StartSession", "GetConnectionStatus", "SendCommand")},
        "shapes": {
            "StartSessionRequest": {"type": "structure", "required": ["Target"], "members": {
                "DocumentName": {"shape": "DocumentName"}, "Target": {"shape": "SessionTarget"}}},
            "GetConnectionStatusRequest": {"type": "structure", "required": ["Target"], "members": {
                "Target": {"shape": "SessionTarget"}}},
            "SendCommandRequest": {"type": "structure", "required": ["Target"], "members": {
                "Target": {"shape": "SessionTarget"}}},
            "DocumentName": {"type": "string"},
            "SessionTarget": {"type": "string", "min": 1, "max": 400},
        },
    }}


def test_start_session_names_both_the_document_and_ec2_target(session_models: dict[str, dict]) -> None:
    operation = "ssm:StartSession"
    upstream = {"action": operation, "types": list(SSM_SESSION_FORMATS)}
    assert r.entry_for(operation, upstream, SSM_SESSION_FORMATS, session_models,
                       SSM_NODE_PREFIXES)["resources"] == [
        {"type": "document", "fill": {"DocumentName": "DocumentName"}, "defaults": {"DocumentName": "document"}},
        SSM_SESSION_TARGET,
    ]


def test_connection_status_names_the_node_its_target_ids(session_models: dict[str, dict]) -> None:
    operation = "ssm:GetConnectionStatus"
    upstream = {"action": operation, "types": ["instance", "managed-instance", "task"]}
    assert r.entry_for(operation, upstream, SSM_SESSION_FORMATS, session_models,
                       SSM_NODE_PREFIXES)["resources"] == [SSM_SESSION_TARGET]


def test_a_session_target_needs_the_id_prefixes_the_guide_tells_nodes_apart_by(
        session_models: dict[str, dict]) -> None:
    operation = "ssm:GetConnectionStatus"
    upstream = {"action": operation, "types": ["instance", "managed-instance", "task"]}
    for prefixes in ({"instance": "i-"}, {"instance": "i-", "managed-instance": "hy-"}, {}):
        with pytest.raises(ValueError, match="not the guide's"):
            r.entry_for(operation, upstream, SSM_SESSION_FORMATS, session_models, prefixes)


def test_session_evidence_does_not_apply_to_another_ssm_target(session_models: dict[str, dict]) -> None:
    operation = "ssm:SendCommand"
    upstream = {"action": operation, "types": ["instance", "managed-instance"]}
    assert r.entry_for(operation, upstream, SSM_SESSION_FORMATS, session_models, {})["resources"] == []


def test_connection_status_requires_the_shared_scalar_shape(session_models: dict[str, dict]) -> None:
    operation = "ssm:GetConnectionStatus"
    session_models["ssm"]["shapes"]["GetConnectionStatusRequest"]["members"]["Target"]["shape"] = "DocumentName"
    upstream = {"action": operation, "types": ["instance", "managed-instance", "task"]}
    with pytest.raises(ValueError, match="shared scalar shape"):
        r.entry_for(operation, upstream, SSM_SESSION_FORMATS, session_models, {})


def test_connection_status_requires_the_ec2_type_in_the_reference(session_models: dict[str, dict]) -> None:
    operation = "ssm:GetConnectionStatus"
    upstream = {"action": operation, "types": ["managed-instance", "task"]}
    with pytest.raises(ValueError, match="EC2 type allowed by the reference"):
        r.entry_for(operation, upstream, SSM_SESSION_FORMATS, session_models, {})


def test_start_session_requires_an_account_owned_default_in_the_policy(session_models: dict[str, dict]) -> None:
    operation = "ssm:StartSession"
    source = r.load_permission_source("ssm")
    source["defaultPolicy"]["Statement"][0]["Resource"].pop()
    with pytest.raises(ValueError, match="no account-owned default document"):
        r.session_permissions([{"type": "document", "fill": {"DocumentName": "DocumentName"}}],
                              operation, source, list(SSM_SESSION_FORMATS),
                              SSM_SESSION_FORMATS, session_models, SSM_NODE_PREFIXES)


def created_model(operation: str, request: dict[str, str], output: str, answered: dict[str, str]) -> dict:
    """A botocore model of one create whose request carries the members given and whose response is the structure named
    `output`, answering the members given, each of a string shape or of a structure the model defines."""
    shapes = {"String": {"type": "string"}, "Tags": {"type": "map", "key": {"shape": "String"},
                                                     "value": {"shape": "String"}},
              "RepositoryAssociation": {"type": "structure", "members": {"AssociationArn": {"shape": "String"},
                                                                         "AssociationId": {"shape": "String"}}}}
    shapes[operation + "In"] = {"type": "structure", "members": {name: {"shape": shape} for name, shape in request.items()}}
    shapes[output] = {"type": "structure", "members": {name: {"shape": shape} for name, shape in answered.items()}}
    return {"metadata": {"apiVersion": "2020-01-01", "protocol": "rest-json"}, "shapes": shapes,
            "operations": {operation: {"input": {"shape": operation + "In"}, "output": {"shape": output}}}}


ENVIRONMENTS = {"application": "arn:${Partition}:svc:${Region}:${Account}:application/${ApplicationId}",
                "environment": "arn:${Partition}:svc:${Region}:${Account}:application/${ApplicationId}/environment/"
                               "${EnvironmentId}"}


def test_a_create_answering_a_bare_id_in_a_structure_named_after_the_type_makes_it_with_that_id_open():
    # AppConfig's CreateEnvironment acts on its application and answers an `Environment` whose `Id` is the new
    # environment's: the environment its tags go on is the application's, its id open.
    made = created_model("CreateEnvironment", {"ApplicationId": "String", "Name": "String", "Tags": "Tags"},
                         "Environment", {"ApplicationId": "String", "Id": "String", "Name": "String"})
    assert r.makes_for("svc:CreateEnvironment", ["application"], ENVIRONMENTS,
                       members("ApplicationId", "Name", "Tags"), models={"svc": made}) == [
        {"type": "environment", "fill": {"ApplicationId": "ApplicationId"}}]
    # A response not named after the type answers no id of it.
    other = created_model("CreateEnvironment", {"ApplicationId": "String", "Name": "String", "Tags": "Tags"},
                          "CreateEnvironmentResponse", {"ApplicationId": "String", "Id": "String"})
    assert r.makes_for("svc:CreateEnvironment", ["application"], ENVIRONMENTS,
                       members("ApplicationId", "Name", "Tags"), models={"svc": other}) == []


def test_an_operation_answering_the_arn_of_the_type_it_makes_with_its_tags_makes_it():
    # CodeGuru Reviewer's AssociateRepository acts on no type and answers the `RepositoryAssociation` whose
    # `AssociationArn` is the association it makes: its tags go on that association, its id open.
    formats = {"association": "arn:${Partition}:svc:${Region}:${Account}:association:${ResourceId}"}
    tagged = created_model("AssociateRepository", {"Repository": "String", "Tags": "Tags"},
                           "AssociateRepositoryResponse", {"RepositoryAssociation": "RepositoryAssociation"})
    assert r.makes_for("svc:AssociateRepository", [], formats, members("Repository", "Tags"),
                       models={"svc": tagged}) == [{"type": "association", "fill": {}}]
    # Without tags it makes nothing a tag check needs, and an action acting on a type is read by its rules.
    untagged = created_model("AssociateRepository", {"Repository": "String"}, "AssociateRepositoryResponse",
                             {"RepositoryAssociation": "RepositoryAssociation"})
    assert r.makes_for("svc:AssociateRepository", [], formats, members("Repository"), models={"svc": untagged}) == []
    assert r.makes_for("svc:AssociateRepository", ["association"], formats, members("Repository", "Tags"),
                       models={"svc": tagged}) == []


def test_a_token_a_create_answers_names_the_types_of_its_action_through_the_service():
    # AppConfig Data's GetLatestConfiguration sends the `Token` its StartConfigurationSession answers.
    session = {"metadata": {"apiVersion": "2021-11-11", "protocol": "rest-json"}, "shapes": {
        "Token": {"type": "string"}, "String": {"type": "string"},
        "StartIn": {"type": "structure", "members": {"ApplicationIdentifier": {"shape": "String"}}},
        "StartOut": {"type": "structure", "members": {"InitialConfigurationToken": {"shape": "Token"}}},
        "GetIn": {"type": "structure", "required": ["ConfigurationToken"],
                  "members": {"ConfigurationToken": {"shape": "Token"}}}},
        "operations": {"StartConfigurationSession": {"input": {"shape": "StartIn"}, "output": {"shape": "StartOut"}},
                       "GetLatestConfiguration": {"input": {"shape": "GetIn"}}}}
    assert r.with_answered_token([], "svc:GetLatestConfiguration", ["configuration"], {"svc": session}) == [
        {"types": ["configuration"], "through": "ConfigurationToken"}]
    # A resource the rules read stays, an action acting on no type names none, and an optional member names nothing.
    read = [{"type": "configuration", "fill": {}}]
    assert r.with_answered_token(read, "svc:GetLatestConfiguration", ["configuration"], {"svc": session}) == read
    assert r.with_answered_token([], "svc:GetLatestConfiguration", [], {"svc": session}) == []
    session["shapes"]["GetIn"]["required"] = []
    assert r.with_answered_token([], "svc:GetLatestConfiguration", ["configuration"], {"svc": session}) == []


def test_an_iterator_another_operation_answers_names_the_types_of_its_action_through_the_service():
    # DynamoDB Streams' GetRecords sends the `ShardIterator` its GetShardIterator answers.
    streams = {"metadata": {"apiVersion": "2012-08-10", "protocol": "json"}, "shapes": {
        "ShardIterator": {"type": "string"}, "String": {"type": "string"},
        "IteratorIn": {"type": "structure", "members": {"StreamArn": {"shape": "String"}}},
        "IteratorOut": {"type": "structure", "members": {"ShardIterator": {"shape": "ShardIterator"}}},
        "RecordsIn": {"type": "structure", "required": ["ShardIterator"],
                      "members": {"ShardIterator": {"shape": "ShardIterator"}}},
        "RecordsOut": {"type": "structure", "members": {"NextShardIterator": {"shape": "ShardIterator"}}}},
        "operations": {"GetShardIterator": {"input": {"shape": "IteratorIn"}, "output": {"shape": "IteratorOut"}},
                       "GetRecords": {"input": {"shape": "RecordsIn"}, "output": {"shape": "RecordsOut"}}}}
    assert r.with_answered_iterator([], "svc:GetRecords", ["stream"], {"svc": streams}) == [
        {"types": ["stream"], "through": "ShardIterator"}]
    # A resource the rules read stays, and an action acting on no type names none.
    read = [{"type": "stream", "arn": "StreamARN"}]
    assert r.with_answered_iterator(read, "svc:GetRecords", ["stream"], {"svc": streams}) == read
    assert r.with_answered_iterator([], "svc:GetRecords", [], {"svc": streams}) == []
    # A type an ARN left out would name is the iterator's too, and is beside one it gives: Kinesis's GetRecords reads
    # its iterator's stream whatever its `StreamARN` names.
    named = {"types": ["stream"], "arn": "StreamARN"}
    absent = {"type": "stream", "fill": {}, "when": {"StreamARN": [None]}, "default": True}
    assert r.with_answered_iterator([named, absent], "svc:GetRecords", ["stream"], {"svc": streams}) == [
        named, {"types": ["stream"], "through": "ShardIterator"}]
    assert r.with_answered_iterator([named, absent], "svc:GetShardIterator", ["stream"], {"svc": streams}) == [
        named, absent]
    # The operation's own answer under another name does not count, nor does an optional member.
    del streams["operations"]["GetShardIterator"]
    assert r.with_answered_iterator([], "svc:GetRecords", ["stream"], {"svc": streams}) == []
    streams["operations"]["GetShardIterator"] = {"input": {"shape": "IteratorIn"}, "output": {"shape": "IteratorOut"}}
    streams["shapes"]["RecordsIn"]["required"] = []
    assert r.with_answered_iterator([], "svc:GetRecords", ["stream"], {"svc": streams}) == []


def test_an_encoded_variable_is_filled_by_the_member_holding_its_shape():
    # CodeArtifact's package group ARN holds the group's `PackageGroupPattern` encoded, after its domain.
    formats = {"package-group": "arn:${Partition}:svc:${Region}:${Account}:package-group/${DomainName}"
                                "${EncodedPackageGroupPattern}"}
    assert r.resources_for("svc:DescribePackageGroup", ["package-group"], formats, members("domain", "packageGroup"),
                           shapes={"domain": "DomainName", "packageGroup": "PackageGroupPattern"}) == [
        {"type": "package-group", "fill": {"DomainName": "domain", "EncodedPackageGroupPattern": "packageGroup"}}]
    # No member of that shape leaves the variable open.
    assert r.resources_for("svc:DescribePackageGroup", ["package-group"], formats, members("domain", "packageGroup"),
                           shapes={"domain": "DomainName", "packageGroup": "String"}) == [
        {"type": "package-group", "fill": {"DomainName": "domain"}}]


REPOSITORIES = {"repository": "arn:${Partition}:svc:${Region}:${Account}:repository/${DomainName}/${RepositoryName}",
                "package": "arn:${Partition}:svc:${Region}:${Account}:package/${DomainName}/${RepositoryName}/"
                           "${PackageFormat}/${PackageNamespace}/${PackageName}"}


def test_the_callers_permissions_check_each_action_on_the_repository_their_words_name():
    copy = model({"CopyPackageVersions": {"domain": "String", "sourceRepository": "String",
                                          "destinationRepository": "String"}})
    rows = [{"operation": "CopyPackageVersions", "permissions": [
        {"action": "svc:ReadFromRepository", "resource": "source repository"},
        {"action": "svc:CopyPackageVersions", "resource": "destination repository"}]}]
    known = {"svc:CopyPackageVersions": ["package", "repository"], "svc:ReadFromRepository": ["repository"]}
    read = [{"type": "repository", "fill": {"DomainName": "domain", "RepositoryName": "sourceRepository"},
             "account": "domainOwner"}]
    assert r.caller_permission_resources("svc:CopyPackageVersions", read, rows, known, REPOSITORIES,
                                         {"svc": copy}) == (
        [{"type": "repository", "fill": {"DomainName": "domain", "RepositoryName": "sourceRepository"},
          "account": "domainOwner", "action": "svc:ReadFromRepository"},
         {"type": "repository", "fill": {"DomainName": "domain", "RepositoryName": "destinationRepository"},
          "account": "domainOwner", "action": "svc:CopyPackageVersions"}],
        {"svc:ReadFromRepository": ["repository"], "svc:CopyPackageVersions": ["package", "repository"]})
    # Another operation is read by its rules, and words naming no member of the request are refused.
    assert r.caller_permission_resources("svc:DescribeRepository", read, rows, known, REPOSITORIES, {"svc": copy}) == (
        read, None)
    missing = [{**rows[0], "permissions": [{"action": "svc:CopyPackageVersions", "resource": "target repository"}]}]
    with pytest.raises(ValueError, match="no member targetRepository"):
        r.caller_permission_resources("svc:CopyPackageVersions", read, missing, known, REPOSITORIES, {"svc": copy})


REDRIVE = {"groups": [
    {"resource": "source queue", "actions": ["svc:StartMessageMoveTask", "svc:CancelMessageMoveTask",
                                             "svc:ListMessageMoveTasks", "svc:ReceiveMessage",
                                             "svc:GetQueueAttributes"]},
    {"resource": "destination queue", "actions": ["svc:SendMessage"]},
    {"resource": "KMS keys", "actions": ["kms:Decrypt"]},
    {"resource": "source queue", "actions": ["svc:StartMessageMoveTask", "svc:ReceiveMessage"]}]}
QUEUE_ACTIONS = {f"svc:{name}": ["queue"] for name in ("StartMessageMoveTask", "CancelMessageMoveTask",
                                                         "ListMessageMoveTasks", "ReceiveMessage", "SendMessage",
                                                         "GetQueueAttributes")}
START = {"svc:StartMessageMoveTask", "svc:ReceiveMessage", "svc:SendMessage"}


def test_each_authorized_action_is_checked_on_the_member_its_groups_words_name():
    read = [{"types": ["queue"], "arn": "DestinationArn"}, {"types": ["queue"], "arn": "SourceArn"}]
    # The operation's own action first, the others in the groups' order.
    assert r.group_permission_resources("svc:StartMessageMoveTask", "svc:StartMessageMoveTask", read, REDRIVE,
                                        QUEUE_ACTIONS, START) == (
        [{"types": ["queue"], "arn": "SourceArn", "action": "svc:StartMessageMoveTask"},
         {"types": ["queue"], "arn": "SourceArn", "action": "svc:ReceiveMessage"},
         {"types": ["queue"], "arn": "DestinationArn", "action": "svc:SendMessage"}],
        {"svc:StartMessageMoveTask": ["queue"], "svc:ReceiveMessage": ["queue"], "svc:SendMessage": ["queue"]})
    listed = [{"types": ["queue"], "arn": "SourceArn"}]
    assert r.group_permission_resources("svc:ListMessageMoveTasks", "svc:ListMessageMoveTasks", listed, REDRIVE,
                                        QUEUE_ACTIONS, {"svc:ListMessageMoveTasks", "svc:GetQueueAttributes"})[0] == [
        {"types": ["queue"], "arn": "SourceArn", "action": "svc:ListMessageMoveTasks"},
        {"types": ["queue"], "arn": "SourceArn", "action": "svc:GetQueueAttributes"}]


def test_an_operation_its_own_action_authorizes_alone_or_a_group_does_not_cover_keeps_its_reading():
    read = [{"type": "queue", "fill": {}, "find": ["QueueUrl"]}]
    assert r.group_permission_resources("svc:ReceiveMessage", "svc:ReceiveMessage", read, REDRIVE, QUEUE_ACTIONS,
                                        {"svc:ReceiveMessage"}) == (read, None)
    assert r.group_permission_resources("svc:PurgeQueue", "svc:PurgeQueue", read, REDRIVE, QUEUE_ACTIONS,
                                        {"svc:PurgeQueue", "svc:ReceiveMessage"}) == (read, None)
    # A request with no member the words name, as a task handle, keeps the rules' reading.
    assert r.group_permission_resources("svc:CancelMessageMoveTask", "svc:CancelMessageMoveTask", [], REDRIVE,
                                        QUEUE_ACTIONS, {"svc:CancelMessageMoveTask", "svc:ReceiveMessage"}) == (
        [], None)


def test_a_task_its_handle_names_is_read_from_the_description_its_service_answers_with():
    model = {"operations": {
        "CancelMessageMoveTask": {"input": {"shape": "CancelRequest"}},
        "ListMessageMoveTasks": {"input": {"shape": "ListRequest"}, "output": {"shape": "ListResult"}}},
        "shapes": {
            "String": {"type": "string"},
            "CancelRequest": {"type": "structure", "members": {"TaskHandle": {"shape": "String"}}},
            "ListRequest": {"type": "structure", "members": {"SourceArn": {"shape": "String"}}},
            "ListResult": {"type": "structure", "members": {"Results": {"shape": "Entries"}}},
            "Entries": {"type": "list", "member": {"shape": "Entry"}},
            "Entry": {"type": "structure", "members": {
                "TaskHandle": {"shape": "String", "documentation": "<p>An identifier of a message movement task.</p>"},
                "SourceArn": {"shape": "String", "documentation": "<p>The ARN of the queue that contains the "
                                                                  "messages to be moved to another queue.</p>"},
                "DestinationArn": {"shape": "String", "documentation": "<p>The ARN of the destination queue if it "
                                                                       "has been specified.</p>"}}}}}
    formats = {"queue": "arn:${Partition}:sqs:${Region}:${Account}:${QueueName}"}
    described = r.described_resources({"sqs": model}, "svc:CancelMessageMoveTask", ["queue"], formats)
    # The destination's documentation names no type by its words, and a member holding an ARN names its own.
    assert described == [{"types": ["queue"], "through": "TaskHandle", "described": "SourceArn"}]
    assert r.described_resources({"sqs": model}, "svc:CancelMessageMoveTask", ["topic"], formats) == []
    assert r.described_resources({"sqs": model}, "svc:ListMessageMoveTasks", ["queue"], formats) == []
    # The group's words pick the source queue among what the description holds.
    assert r.group_permission_resources("svc:CancelMessageMoveTask", "svc:CancelMessageMoveTask", described,
                                        REDRIVE, QUEUE_ACTIONS,
                                        {"svc:CancelMessageMoveTask", "svc:ReceiveMessage"}) == (
        [{"types": ["queue"], "through": "TaskHandle", "described": "SourceArn",
          "action": "svc:CancelMessageMoveTask"},
         {"types": ["queue"], "through": "TaskHandle", "described": "SourceArn", "action": "svc:ReceiveMessage"}],
        {"svc:CancelMessageMoveTask": ["queue"], "svc:ReceiveMessage": ["queue"]})


def test_a_resource_read_from_a_description_names_a_member_of_it():
    # A member holding the resource's ARN (an SQS move task's SourceArn) or naming it (an SES identity's default
    # ConfigurationSetName): its service answers the ARN either way.
    formats = {"queue": "arn:${Partition}:sqs:${Region}:${Account}:${QueueName}"}
    resource = {"types": ["queue"], "through": "TaskHandle", "described": "SourceArn"}
    for described in ("SourceArn", "QueueName"):
        assert r._resource_problems("svc:CancelMessageMoveTask", {**resource, "described": described}, {"queue"},
                                    formats) == [], described
    for described in ("Source Arn", 7, ""):
        assert any("which is no member" in problem for problem in r._resource_problems(
            "svc:CancelMessageMoveTask", {**resource, "described": described}, {"queue"}, formats)), described


MINIMUM_VIEWS = {"minimumPermissions": [{"operation": "BatchGetView", "permissions": [
    {"action": "svc:BatchGetView", "resource": "No specific resource (*)."},
    {"action": "svc:GetView", "resource": "the ARN of each view you want to retrieve."}]}]}


def views_model(member: str = "ViewArns", shape: dict | None = None) -> dict:
    return {"svc": {"operations": {"BatchGetView": {"input": {"shape": "Request"}}}, "shapes": {
        "String": {"type": "string"}, "Arns": shape or {"type": "list", "member": {"shape": "String"}},
        "Request": {"type": "structure", "members": {member: {"shape": "Arns"}}}}}}


def test_an_action_the_minimum_permissions_need_on_each_arn_is_checked_on_each_the_request_gives():
    known = {"svc:BatchGetView": [], "svc:GetView": ["view"]}
    authorized = {"svc:BatchGetView", "svc:GetView"}
    assert r.minimum_permission_resources("svc:BatchGetView", "svc:BatchGetView", [], MINIMUM_VIEWS, known, authorized,
                                          views_model()) == (
        [{"types": ["view"], "arn": "ViewArns[]", "action": "svc:GetView"}], known)
    # An operation listed with its own action alone, or none, keeps the rules' reading.
    assert r.minimum_permission_resources("svc:BatchGetView", "svc:BatchGetView", [], MINIMUM_VIEWS, known,
                                          {"svc:BatchGetView"}, views_model()) == ([], None)
    assert r.minimum_permission_resources("svc:ListViews", "svc:ListViews", [], MINIMUM_VIEWS, known, authorized,
                                          views_model()) == ([], None)
    with pytest.raises(ValueError, match="which 0 members of its request hold"):
        r.minimum_permission_resources("svc:BatchGetView", "svc:BatchGetView", [], MINIMUM_VIEWS, known, authorized,
                                       views_model("Views"))
    with pytest.raises(ValueError, match="no type the Service Reference gives that action"):
        r.minimum_permission_resources("svc:BatchGetView", "svc:BatchGetView", [], MINIMUM_VIEWS,
                                       {**known, "svc:GetView": ["index"]}, authorized, views_model())


def test_a_copy_s_source_reads_the_authorized_actions_table_gives_are_not_listed_unread():
    # The copySource section gives a copy's source reads, without a version ID and with one: both are checked.
    documents = [{"Name": "s3", "Operations": [{"Name": "UploadPartCopy", "AuthorizedActions": [
        {"Name": name, "Service": "s3"} for name in ("PutObject", "GetObject", "GetObjectVersion", "Other")]}]}]
    operations = {"s3:UploadPartCopy": {"action": "s3:PutObject"}}
    table = {"copySource": {"s3": {"UploadPartCopy": {"without": "s3:GetObject", "with": "s3:GetObjectVersion"}}}}
    assert r.unread_actions(documents, operations, table, {}, {}, {}, {}, response={}) == {
        "s3:UploadPartCopy": {"s3:Other": "listed"}}
    vendored = json.loads(r.OUTPUT.read_text(encoding="utf-8"))["unreadActions"]
    assert "s3:CopyObject" not in vendored and "s3:UploadPartCopy" not in vendored


def test_an_action_an_operation_is_listed_as_authorized_by_that_no_table_checks_is_listed_unread():
    documents = [{"Name": "svc", "Operations": [
        {"Name": "Create", "AuthorizedActions": [{"Name": name, "Service": service} for service, name in (
            ("svc", "Create"), ("svc", "Flagged"), ("svc", "Grouped"), ("svc", "TagResource"), ("svc", "Unread"),
            ("svc", "Token"), ("svc", "Untag"), ("svc", "Make"), ("svc", "ReadItem"), ("iam", "PassRole"))]},
        {"Name": "Routed", "AuthorizedActions": [{"Name": "POST", "Service": "svc"}, {"Name": "GET", "Service": "svc"},
                                                 {"Name": "Other", "Service": "svc"}]},
        {"Name": "Unknown", "AuthorizedActions": [{"Name": "Elsewhere", "Service": "svc"}]}],
        "Actions": [{"Name": "Untag", "Annotations": {"Properties": {"IsTaggingOnly": True}}}]},
        {"Name": "lambda", "Operations": [{"Name": "CreateWebFunction", "AuthorizedActions": [
            {"Name": "CreateWebFunction", "Service": "lambda"},
            {"Name": "PassNetworkConnector", "Service": "lambda"}]}]}]
    operations = {"svc:Create": {"action": "svc:Create", "actions": {"svc:Create": [], "svc:Grouped": []}},
                  "svc:Routed": {"action": "svc:Routed"},
                  "lambda:CreateWebFunction": {"action": "lambda:CreateWebFunction"}}
    table = {"companions": {"svc": {"Create": [{"action": "svc:Flagged", "member": "flag"}]}},
             "bearerTokens": {"svc": {"action": "svc:Token"}}, "authorizedByMethod": {"svc": ["Routed"]}}
    connectors = {"operations": {"lambda:CreateWebFunction": {"connectors": [{"member": "egressNetworkConnectorArn"}]}}}
    # A tagging action the tag-on-create table checks the operation as and one the reference marks tagging only are
    # none of them either; an action named as another operation that table reads (svc:Make) still is.
    tagging = {"operations": {"svc:Create": {"tagging": ["svc:TagResource"]}, "svc:Make": {"tagging": []}}}
    smithy = {"requiredActions": {"svc:Create": ["svc:Unread", "svc:Flagged"]}}
    # Another namespace's action, an operation this file reads nothing of and the route's method are none of them; one
    # AWS's Smithy model requires is marked so.
    # The route's method is the one its vendored routes give it; another method is not its own.
    methods = {"svc": {"Routed": ["POST"]}}
    response = {"svc:Create": {"ReadItem": {"action": "svc:ReadItem", "keys": ["svc:Category"]}}}
    assert r.unread_actions(documents, operations, table, tagging, connectors, smithy, methods, response=response) == {
        "svc:Create": {"svc:Make": "listed", "svc:Unread": "required"},
        "svc:Routed": {"svc:GET": "listed", "svc:Other": "listed"}}
    formats = {"svc": {"thing": "arn:${Partition}:svc:${Region}:${Account}:thing/${Name}"}}
    document = {"namespaces": {"svc": ["svc"]}, "arnFormats": formats, "pathFormats": {},
                "operations": {"svc:Create": {"action": "svc:Create", "types": [], "resources": []}}}
    assert not any(problem.startswith("unreadActions is not") for problem in r.validate(
        {**document, "unreadActions": {"svc:Create": {"svc:A": "listed", "svc:B": "required"}}}))
    for unread in ({"svc:Create": {"svc:Create": "listed"}}, {"svc:Create": {"other:Unread": "listed"}},
                   {"svc:Gone": {"svc:Unread": "listed"}}, {"svc:Create": {"svc:Z": "listed", "svc:A": "listed"}},
                   {"svc:Create": {}}, {"svc:Create": {"svc:A": "maybe"}}, {"svc:Create": ["svc:A"]}):
        assert any(problem.startswith("unreadActions is not") for problem in r.validate(
            {**document, "unreadActions": unread})), unread


def test_groups_the_reference_does_not_bear_out_are_refused():
    read = [{"types": ["queue"], "arn": "DestinationArn"}, {"types": ["queue"], "arn": "SourceArn"}]
    split = {"groups": REDRIVE["groups"] + [{"resource": "destination queue", "actions": ["svc:ReceiveMessage"]}]}
    with pytest.raises(ValueError, match="group svc:ReceiveMessage under the source queue and the destination queue"):
        r.group_permission_resources("svc:StartMessageMoveTask", "svc:StartMessageMoveTask", read, split,
                                     QUEUE_ACTIONS, START)
    known = {action: kinds for action, kinds in QUEUE_ACTIONS.items() if action != "svc:ReceiveMessage"}
    with pytest.raises(ValueError, match="check svc:ReceiveMessage, which the Service Reference does not have"):
        r.group_permission_resources("svc:StartMessageMoveTask", "svc:StartMessageMoveTask", read, REDRIVE, known,
                                     START)
    untyped = {**QUEUE_ACTIONS, "svc:SendMessage": ["topic"]}
    with pytest.raises(ValueError, match="no type the Service Reference gives that action"):
        r.group_permission_resources("svc:StartMessageMoveTask", "svc:StartMessageMoveTask", read, REDRIVE,
                                     untyped, START)


VALIDATE = {"required": [
    {"operation": "ValidateResourcePolicy", "permissions": [{"action": "svc:ValidateResourcePolicy"},
                                                            {"action": "svc:PutResourcePolicy"}]},
    {"operation": "BatchGetSecretValue", "permissions": [{"action": "svc:BatchGetSecretValue"},
                                                         {"action": "svc:GetSecretValue", "each": "secret"},
                                                         {"action": "svc:ListSecrets", "when": "filters"}]}]}
SECRET_ACTIONS = {"svc:ValidateResourcePolicy": ["Secret"], "svc:PutResourcePolicy": ["Secret"],
                  "svc:BatchGetSecretValue": [], "svc:GetSecretValue": ["Secret"], "svc:ListSecrets": []}


def test_the_actions_an_operation_always_needs_are_each_checked_on_what_the_rules_read():
    read = [{"type": "Secret", "fill": {"SecretId": "SecretId"}}]
    assert r.required_permission_resources("svc:ValidateResourcePolicy", "svc:ValidateResourcePolicy", read,
                                           VALIDATE, SECRET_ACTIONS,
                                           {"svc:ValidateResourcePolicy", "svc:PutResourcePolicy"}) == (
        [{"type": "Secret", "fill": {"SecretId": "SecretId"}, "action": "svc:ValidateResourcePolicy"},
         {"type": "Secret", "fill": {"SecretId": "SecretId"}, "action": "svc:PutResourcePolicy"}],
        {"svc:ValidateResourcePolicy": ["Secret"], "svc:PutResourcePolicy": ["Secret"]})
    # What is needed for each thing named, or when the request does something, is not always needed.
    assert r.required_permission_resources("svc:BatchGetSecretValue", "svc:BatchGetSecretValue", [], VALIDATE,
                                           SECRET_ACTIONS, set(SECRET_ACTIONS)) == ([], None)


def test_an_always_needed_action_the_reference_does_not_list_is_refused():
    read = [{"type": "Secret", "fill": {"SecretId": "SecretId"}}]
    with pytest.raises(ValueError, match="does not list the operation as authorized by"):
        r.required_permission_resources("svc:ValidateResourcePolicy", "svc:ValidateResourcePolicy", read, VALIDATE,
                                        SECRET_ACTIONS, {"svc:ValidateResourcePolicy"})


CREDENTIALS_DOC = ("<p>Returns credentials. If the <code>DbGroups</code> parameter is specified, the IAM policy must "
                   "allow the <code>redshift:JoinGroup</code> action with access to the listed <code>dbgroups</code>."
                   "</p> <p>In addition, if the <code>AutoCreate</code> parameter is set to <code>True</code>, then "
                   "the policy must include the <code>redshift:CreateClusterUser</code> permission.</p>")
CREDENTIALS_FORMATS = {
    "dbuser": "arn:${Partition}:redshift:${Region}:${Account}:dbuser:${ClusterName}/${DbUser}",
    "dbgroup": "arn:${Partition}:redshift:${Region}:${Account}:dbgroup:${ClusterName}/${DbGroup}",
}
CREDENTIALS_ACTIONS = {"redshift:GetClusterCredentials": ["dbuser"], "redshift:JoinGroup": ["dbgroup"],
                       "redshift:CreateClusterUser": ["dbuser"]}
CREDENTIALS_READ = [{"type": "dbuser", "fill": {"ClusterName": "ClusterIdentifier", "DbUser": "DbUser"}}]


def credentials_models(documentation: str = CREDENTIALS_DOC) -> dict:
    found = model({"GetClusterCredentials": {"ClusterIdentifier": "String", "DbUser": "String",
                                             "DbGroups": "Strings", "AutoCreate": "Boolean"}}, protocol="query")
    found["shapes"]["Boolean"] = {"type": "boolean"}
    found["operations"]["GetClusterCredentials"]["documentation"] = documentation
    return {"redshift": found}


def test_botocore_documentation_clauses_give_their_member_action_and_resources():
    assert r.documented_clauses(credentials_models(), "GetClusterCredentials") == [
        {"member": "DbGroups", "action": "redshift:JoinGroup", "words": "dbgroups"},
        {"member": "AutoCreate", "value": "True", "action": "redshift:CreateClusterUser"}]
    # A sentence saying something else about the member is none.
    assert r.documented_clauses(credentials_models("<p>The <code>DbGroups</code> to join.</p>"),
                                "GetClusterCredentials") == []


def test_an_action_a_clause_needs_is_checked_on_what_the_member_names_and_only_when_it_is_given():
    models = credentials_models()
    clauses = r.documented_clauses(models, "GetClusterCredentials")
    assert r.documented_clause_resources("redshift:GetClusterCredentials", "redshift:GetClusterCredentials",
                                         CREDENTIALS_READ, clauses, CREDENTIALS_ACTIONS, set(CREDENTIALS_ACTIONS),
                                         CREDENTIALS_FORMATS, models) == (
        [{"type": "dbuser", "fill": {"ClusterName": "ClusterIdentifier", "DbUser": "DbUser"},
          "action": "redshift:GetClusterCredentials"},
         # Each listed group, in the cluster the rules read the user's in, and none where the request lists none.
         {"type": "dbgroup", "fill": {"ClusterName": "ClusterIdentifier", "DbGroup": "DbGroups[]"},
          "unless": {"DbGroups[]": [None]}, "action": "redshift:JoinGroup"},
         # The user the rules read, when the member is set to the value, as a boolean is sent.
         {"type": "dbuser", "fill": {"ClusterName": "ClusterIdentifier", "DbUser": "DbUser"},
          "when": {"AutoCreate": ["true"]}, "action": "redshift:CreateClusterUser"}],
        CREDENTIALS_ACTIONS)
    # An operation whose documentation gives no clause keeps its resources and is checked as its own action.
    assert r.documented_clause_resources("redshift:GetClusterCredentials", "redshift:GetClusterCredentials",
                                         CREDENTIALS_READ, [], CREDENTIALS_ACTIONS, set(CREDENTIALS_ACTIONS),
                                         CREDENTIALS_FORMATS, models) == (CREDENTIALS_READ, None)


def test_a_clause_the_reference_or_the_request_does_not_bear_out_is_refused():
    models = credentials_models()
    clauses = r.documented_clauses(models, "GetClusterCredentials")
    with pytest.raises(ValueError, match="does not list it as authorized by"):
        r.documented_clause_resources("redshift:GetClusterCredentials", "redshift:GetClusterCredentials",
                                      CREDENTIALS_READ, clauses, CREDENTIALS_ACTIONS,
                                      {"redshift:GetClusterCredentials", "redshift:CreateClusterUser"},
                                      CREDENTIALS_FORMATS, models)
    with pytest.raises(ValueError, match="of no type the Service Reference gives it"):
        r.documented_clause_resources("redshift:GetClusterCredentials", "redshift:GetClusterCredentials",
                                      CREDENTIALS_READ, clauses,
                                      {**CREDENTIALS_ACTIONS, "redshift:JoinGroup": ["dbuser"]},
                                      set(CREDENTIALS_ACTIONS), CREDENTIALS_FORMATS, models)
    with pytest.raises(ValueError, match="on no resource the rules read"):
        r.documented_clause_resources("redshift:GetClusterCredentials", "redshift:GetClusterCredentials", [],
                                      clauses[1:], CREDENTIALS_ACTIONS, set(CREDENTIALS_ACTIONS),
                                      CREDENTIALS_FORMATS, models)


def test_a_query_list_whose_members_botocore_names_is_read_under_that_name():
    shapes = {"String": {"type": "string"},
              "DbGroupList": {"type": "list", "member": {"shape": "String", "locationName": "DbGroup"}},
              "Plain": {"type": "list", "member": {"shape": "String"}},
              "Node": {"type": "structure", "members": {"Outposts": {"shape": "OutpostList"}}},
              "NodeList": {"type": "list", "member": {"shape": "Node", "locationName": "NodeGroup"}},
              "OutpostList": {"type": "list", "member": {"shape": "String", "locationName": "OutpostArn"}},
              "In": {"type": "structure", "members": {"DbGroups": {"shape": "DbGroupList"}, "Ids": {"shape": "Plain"},
                                                      "Nodes": {"shape": "NodeList"}}}}
    query = {"metadata": {"apiVersion": "2020-01-01", "protocol": "query"},
             "operations": {"Get": {"input": {"shape": "In"}}}, "shapes": shapes}
    assert r.query_list_members("svc:Get", {"svc": query}, {"DbGroups[]", "Ids[]", "Nodes[].Outposts[]"}) == {
        "DbGroups": "DbGroup", "Nodes": "NodeGroup", "Nodes[].Outposts": "OutpostArn"}
    # A JSON request sends a list as an array, whatever botocore names its members.
    assert r.query_list_members("svc:Get", {"svc": {**query, "metadata": {"apiVersion": "2020-01-01",
                                                                         "protocol": "json"}}}, {"DbGroups[]"}) == {}
    assert r._list_paths([{"fill": {"DbGroup": "DbGroups[]", "ClusterName": "ClusterIdentifier"},
                           "unless": {"DbGroups[]": [None]}}]) == {"DbGroups[]"}


LAYERS = {"apiPermissions": [{"sentence": "Make sure that you have permission to call the GetLayerVersion API on the "
                                            "layer version.", "action": "svc:GetLayerVersion", "on": "layer version"}]}
LAYER_ACTIONS = {"svc:CreateFunction": ["function"], "svc:GetLayerVersion": ["layerVersion"],
                 "svc:GetFunction": ["function"]}
LAYER_MODELS = {"svc": {"operations": {
    "CreateFunction": {"input": {"shape": "CreateFunctionRequest"}},
    "GetFunction": {"input": {"shape": "GetFunctionRequest"}}}, "shapes": {
    "CreateFunctionRequest": {"type": "structure", "members": {"FunctionName": {"shape": "FunctionName"},
                                                               "Layers": {"shape": "LayerList"}}},
    "GetFunctionRequest": {"type": "structure", "members": {"FunctionName": {"shape": "FunctionName"}}},
    "FunctionName": {"type": "string"},
    "LayerList": {"type": "list", "member": {"shape": "LayerVersionArn"}},
    "LayerVersionArn": {"type": "string", "pattern": "arn:aws:svc:[a-z0-9-]+:\\d{12}:layer:[a-z]+:[0-9]+"}}}}


def test_an_api_the_guide_asks_permission_for_is_checked_on_each_value_of_the_member_holding_its_types_arn():
    read = [{"type": "function", "fill": {"FunctionName": "FunctionName"}}]
    assert r.api_permission_resources("svc:CreateFunction", "svc:CreateFunction", read, LAYERS, LAYER_ACTIONS,
                                      {"svc:CreateFunction", "svc:GetLayerVersion", "iam:PassRole"},
                                      LAYER_MODELS) == (
        [{"type": "function", "fill": {"FunctionName": "FunctionName"}, "action": "svc:CreateFunction"},
         {"types": ["layerVersion"], "arn": "Layers[]", "action": "svc:GetLayerVersion"}],
        {"svc:CreateFunction": ["function"], "svc:GetLayerVersion": ["layerVersion"]})
    assert r._arn_shape_paths(LAYER_MODELS, "CreateFunction", "layerVersion") == ["Layers[]"]
    # An operation the rules read nothing of is still checked as the action on what the member gives.
    assert r.api_permission_resources("svc:CreateFunction", "svc:CreateFunction", [], LAYERS, LAYER_ACTIONS,
                                      {"svc:CreateFunction", "svc:GetLayerVersion"}, LAYER_MODELS)[0] == [
        {"types": ["layerVersion"], "arn": "Layers[]", "action": "svc:GetLayerVersion"}]


def test_an_operation_not_authorized_by_the_api_or_holding_no_such_member_keeps_its_reading():
    read = [{"type": "function", "fill": {"FunctionName": "FunctionName"}}]
    assert r.api_permission_resources("svc:CreateFunction", "svc:CreateFunction", read, LAYERS, LAYER_ACTIONS,
                                      {"svc:CreateFunction", "iam:PassRole"}, LAYER_MODELS) == (read, None)
    assert r.api_permission_resources("svc:GetFunction", "svc:GetFunction", read, LAYERS, LAYER_ACTIONS,
                                      {"svc:GetFunction", "svc:GetLayerVersion"}, LAYER_MODELS) == (read, None)
    # The API's own operation is checked as that action already.
    assert r.api_permission_resources("svc:GetLayerVersion", "svc:GetLayerVersion", read, LAYERS, LAYER_ACTIONS,
                                      {"svc:GetLayerVersion"}, LAYER_MODELS) == (read, None)


def test_an_api_asked_for_on_no_type_the_reference_gives_its_action_is_refused():
    read = [{"type": "function", "fill": {"FunctionName": "FunctionName"}}]
    with pytest.raises(ValueError, match="check svc:GetLayerVersion on the layer version, no type the Service "
                                         "Reference gives that action"):
        r.api_permission_resources("svc:CreateFunction", "svc:CreateFunction", read, LAYERS,
                                   {**LAYER_ACTIONS, "svc:GetLayerVersion": ["layer"]},
                                   {"svc:CreateFunction", "svc:GetLayerVersion"}, LAYER_MODELS)


RUNTIMES = {"apiPermissions": [
    {"sentence": "CreateFunction or UpdateFunctionConfiguration, with a runtime alias in the function's runtime "
                 "configuration", "action": "svc:AssociateRuntimeAlias", "on": "alias",
     "operations": ["CreateFunction", "UpdateFunctionConfiguration"]},
    {"sentence": "PutRuntimeManagementConfig, to set a function to a specific runtime version",
     "action": "svc:AssociateRuntimeVersion", "on": "runtime version", "operations": ["PutRuntimeManagementConfig"]}]}
RUNTIME_ACTIONS = {"svc:CreateFunction": ["function"], "svc:PutRuntimeManagementConfig": ["function"],
                   "svc:AssociateRuntimeAlias": ["runtimeAlias"], "svc:AssociateRuntimeVersion": ["runtimeVersion"]}
RUNTIME_MODELS = {"svc": {"operations": {
    "CreateFunction": {"input": {"shape": "CreateFunctionRequest"}},
    "PutRuntimeManagementConfig": {"input": {"shape": "PutRuntimeManagementConfigRequest"}}}, "shapes": {
    "CreateFunctionRequest": {"type": "structure", "members": {"FunctionName": {"shape": "FunctionName"},
                                                               "RuntimeVersionArn": {"shape": "RuntimeVersionArn"}}},
    "PutRuntimeManagementConfigRequest": {"type": "structure", "members": {
        "FunctionName": {"shape": "FunctionName"}, "RuntimeVersionArn": {"shape": "RuntimeVersionArn"}}},
    "FunctionName": {"type": "string"},
    "RuntimeVersionArn": {"type": "string"}}}}


def test_an_api_the_guide_checks_on_named_requests_is_read_for_those_alone():
    read = [{"type": "function", "fill": {"FunctionName": "FunctionName"}}]
    assert r.api_permission_resources("svc:PutRuntimeManagementConfig", "svc:PutRuntimeManagementConfig", read,
                                      RUNTIMES, RUNTIME_ACTIONS,
                                      {"svc:PutRuntimeManagementConfig", "svc:AssociateRuntimeVersion"},
                                      RUNTIME_MODELS) == (
        [{"type": "function", "fill": {"FunctionName": "FunctionName"},
          "action": "svc:PutRuntimeManagementConfig"},
         {"types": ["runtimeVersion"], "arn": "RuntimeVersionArn", "action": "svc:AssociateRuntimeVersion"}],
        {"svc:PutRuntimeManagementConfig": ["function"], "svc:AssociateRuntimeVersion": ["runtimeVersion"]})
    # The reference lists the version's action for a create too, which the guide does not check it on, and the alias's,
    # whose type ("the alias" of a `runtimeAlias`) no member of the request holds the ARN of.
    assert r.api_permission_resources("svc:CreateFunction", "svc:CreateFunction", read, RUNTIMES, RUNTIME_ACTIONS,
                                      {"svc:CreateFunction", "svc:AssociateRuntimeAlias",
                                       "svc:AssociateRuntimeVersion"}, RUNTIME_MODELS) == (read, None)


def test_words_ending_the_names_of_two_types_of_the_action_are_refused():
    with pytest.raises(ValueError, match="check svc:AssociateRuntimeAlias on the alias, more than one type"):
        r.api_permission_resources("svc:CreateFunction", "svc:CreateFunction", [], RUNTIMES,
                                   {**RUNTIME_ACTIONS, "svc:AssociateRuntimeAlias": ["runtimeAlias", "functionAlias"]},
                                   {"svc:CreateFunction", "svc:AssociateRuntimeAlias"}, RUNTIME_MODELS)


def test_an_api_check_the_reference_no_longer_lists_as_authorizing_the_operation_is_drift(monkeypatch):
    monkeypatch.setattr(r, "load_permission_source", lambda namespace: LAYERS if namespace == "svc" else None)
    vendored = {"operations": {"svc:CreateFunction": {"action": "svc:CreateFunction", "types": ["function"],
                                                      "actions": {"svc:CreateFunction": ["function"],
                                                                  "svc:GetLayerVersion": ["layerVersion"]}}}}

    def documents(*actions: str) -> list[dict]:
        return [{"Name": "svc", "Operations": [{"Name": "CreateFunction", "AuthorizedActions": [
            {"Service": "svc", "Name": action} for action in actions]}]}]

    assert r.verify_api_actions(vendored, documents("CreateFunction", "GetLayerVersion")) == []
    assert r.verify_api_actions(vendored, documents("CreateFunction")) == [
        "AWS no longer lists svc:GetLayerVersion among the actions svc:CreateFunction is authorized by, as the file "
        "checks it"]


def test_an_example_arn_with_a_variable_empty_names_it_empty_for_a_request_leaving_its_member_out():
    package = {"type": "package", "fill": {"DomainName": "domain", "PackageFormat": "format", "PackageName": "package",
                                           "PackageNamespace": "namespace", "RepositoryName": "repository"},
               "unless": {"namespace": [None]}}
    examples = [{"arn": "arn:aws:svc:region-id:111122223333:package/my_domain/my_repo/npm//react"}]
    assert r.with_empty_variables([package], examples, REPOSITORIES) == [package, {
        "type": "package", "fill": {"DomainName": "domain", "PackageFormat": "format", "PackageName": "package",
                                    "RepositoryName": "repository"},
        "fixed": {"PackageNamespace": ""}, "when": {"namespace": [None]}}]
    # A member the request always gives, and an example with no variable empty, add nothing.
    given = {key: value for key, value in package.items() if key != "unless"}
    assert r.with_empty_variables([given], examples, REPOSITORIES) == [given]
    assert r.with_empty_variables([package], [{"arn": "arn:aws:svc:r:1:package/d/r/npm/scope/react"}],
                                  REPOSITORIES) == [package]


OMITTED_PROJECT = {"operation": "Converse", "sentence": "If you omit projectIdentifier or specify default, this "
                                                        "includes permission on the default project for your account.",
                   "member": "projectIdentifier", "value": "default", "type": "project"}


def test_a_member_the_api_reference_says_a_request_may_leave_out_names_the_default_it_stands_for():
    project = {"type": "project", "fill": {"ResourceId": "projectIdentifier"}, "apis": ["rest-json/2023-09-30"]}
    endpoint = {"type": "bedrock-marketplace-model-endpoint", "fill": {}, "apis": ["rest-json/2023-09-30"]}
    assert r.with_omitted_values("bedrock:Converse", [endpoint, project], [OMITTED_PROJECT], [],
                                 CONVERSE_TYPES) == [endpoint, project, {
        "type": "project", "apis": ["rest-json/2023-09-30"], "fill": {}, "fixed": {"ResourceId": "default"},
        "when": {"projectIdentifier": [None]}}]
    # A sentence naming a member no resource of its type is filled from alone is refused, not dropped.
    with pytest.raises(ValueError, match="read no project the member alone names"):
        r.with_omitted_values("bedrock:Converse", [endpoint], [OMITTED_PROJECT], [], CONVERSE_TYPES)
    with pytest.raises(ValueError, match="read no project the member alone names"):
        r.with_omitted_values("bedrock:Converse", [dict(project, fill={"ResourceId": "projectIdentifier",
                                                                       "Other": "other"})], [OMITTED_PROJECT], [],
                              CONVERSE_TYPES)


CONVERSE_TYPES = ["bedrock-marketplace-model-endpoint", "foundation-model", "project"]
UNREQUIRED_PROJECT = {"operation": "Converse", "sentence": "The Converse, Invoke, and Chat Completions APIs don't "
                                                           "require a project resource.",
                      "api": "Converse", "apis": ["Converse", "Invoke", "Chat Completions"], "type": "project"}


def test_an_api_the_user_guide_says_needs_no_resource_of_a_type_acts_on_no_default_of_it():
    # The user guide: "The Converse, Invoke, and Chat Completions APIs don't require a project resource", so a
    # Converse naming no project acts on none, while one naming a project is still checked on it.
    project = {"type": "project", "fill": {"ResourceId": "projectIdentifier"}, "apis": ["rest-json/2023-09-30"]}
    endpoint = {"type": "bedrock-marketplace-model-endpoint", "fill": {}, "apis": ["rest-json/2023-09-30"]}
    assert r.with_omitted_values("bedrock:Converse", [endpoint, project], [OMITTED_PROJECT], [UNREQUIRED_PROJECT],
                                 CONVERSE_TYPES) == [endpoint, project]
    # An API needing no resource of another type leaves the default the API reference gives.
    other = dict(UNREQUIRED_PROJECT, type="guardrail")
    assert r.with_omitted_values("bedrock:Converse", [endpoint, project], [OMITTED_PROJECT], [other],
                                 CONVERSE_TYPES + ["guardrail"])[2]["fixed"] == {"ResourceId": "default"}
    # A type the operation's action does not act on is refused, rather than read as nothing to leave out.
    with pytest.raises(ValueError, match="needs no \\['guardrail'\\] resource, a type its action does not act on"):
        r.with_omitted_values("bedrock:Converse", [endpoint, project], [OMITTED_PROJECT], [other], CONVERSE_TYPES)


SPECIFIED_MODEL = {"operation": "Converse", "sentence": "To deny all inference access to resources that you specify in "
                                                        "the modelId field, you need to deny access to the "
                                                        "bedrock:InvokeModel and "
                                                        "bedrock:InvokeModelWithResponseStream actions.",
                   "member": "modelId", "actions": ["bedrock:InvokeModel", "bedrock:InvokeModelWithResponseStream"]}


def test_the_vendored_sentences_on_a_member_are_read_again_as_their_fetcher_reads_them(tmp_path, monkeypatch):
    source = tmp_path / "members.json"
    monkeypatch.setitem(r.MEMBER_SOURCES, "bedrock", source)
    source.write_text(json.dumps({"omitted": [OMITTED_PROJECT], "specified": [SPECIFIED_MODEL]}))
    assert r.member_sentences("bedrock:Converse", "omitted") == [OMITTED_PROJECT]
    assert r.member_sentences("bedrock:Converse", "specified") == [SPECIFIED_MODEL]
    assert r.member_sentences("bedrock:ConverseStream", "omitted") == []
    assert r.member_sentences("sqs:SendMessage", "omitted") == []
    source.write_text(json.dumps({"omitted": [dict(OMITTED_PROJECT, value="proj_1")]}))
    with pytest.raises(ValueError, match="does not say what the file records of projectIdentifier"):
        r.member_sentences("bedrock:Converse", "omitted")
    source.write_text(json.dumps({"specified": [dict(SPECIFIED_MODEL, actions=["bedrock:InvokeModel"])]}))
    with pytest.raises(ValueError, match="does not say what the file records of modelId"):
        r.member_sentences("bedrock:Converse", "specified")
    # The guide's sentence on the APIs needing no resource is read again too, the API it is recorded for aside.
    source.write_text(json.dumps({"unrequired": [UNREQUIRED_PROJECT]}))
    assert r.member_sentences("bedrock:Converse", "unrequired") == [UNREQUIRED_PROJECT]
    source.write_text(json.dumps({"unrequired": [dict(UNREQUIRED_PROJECT, type="guardrail")]}))
    with pytest.raises(ValueError, match="does not say what the file records of guardrail"):
        r.member_sentences("bedrock:Converse", "unrequired")


PROFILE_FORMATS = {"bedrock": {
    "application-inference-profile":
        "arn:${Partition}:bedrock:${Region}:${Account}:application-inference-profile/${ResourceId}",
    "foundation-model": "arn:${Partition}:bedrock:${Region}::foundation-model/${ResourceId}",
    "inference-profile": "arn:${Partition}:bedrock:${Region}:${Account}:inference-profile/${ResourceId}"}}
PROFILE_TYPES = ["application-inference-profile", "inference-profile"]
TARGET_TYPES = ["application-inference-profile", "foundation-model", "inference-profile"]
PROFILE_OPERATIONS = {
    "bedrock:Converse": {"action": "bedrock:InvokeModel", "types": TARGET_TYPES,
                         "resources": [{"types": TARGET_TYPES, "through": "modelId"}]},
    "bedrock:GetInferenceProfile": {"action": "bedrock:GetInferenceProfile", "types": PROFILE_TYPES,
                                    "resources": [{"types": PROFILE_TYPES, "through": "inferenceProfileIdentifier"}]}}
PROFILE_MODEL = {"operations": {"GetInferenceProfile": {"output": {"shape": "GetInferenceProfileResponse"}}},
                 "shapes": {"GetInferenceProfileResponse": {"type": "structure", "members": {
                     "inferenceProfileArn": {"shape": "InferenceProfileArn"},
                     "models": {"shape": "InferenceProfileModels"}}},
                     "InferenceProfileModels": {"type": "list", "member": {"shape": "InferenceProfileModel"}},
                     "InferenceProfileModel": {"type": "structure",
                                               "members": {"modelArn": {"shape": "FoundationModelArn"}}},
                     "InferenceProfileArn": {"type": "string"}, "FoundationModelArn": {"type": "string"}}}
LISTED_ROUTE = {"listed": "models.modelArn", "type": "foundation-model", "keys": ["bedrock:InferenceProfileArn"]}
GLOBAL_ROUTE = {"from": "arn:aws:bedrock:${Region}:${Account}:inference-profile/global.${ModelName}",
                "to": ["arn:aws:bedrock:${Region}::foundation-model/${ModelName}",
                       "arn:aws:bedrock:::foundation-model/${ModelName}"],
                "type": "foundation-model", "keys": ["bedrock:InferenceProfileArn"],
                "regionKey": "aws:RequestedRegion", "regionless": "unspecified"}


def profile_sentences(tmp_path, monkeypatch, change=None) -> None:
    """The vendored guide's sentences on inference profiles as the file records them, changed by `change`, with
    Converse's sentence on the member naming its target, and botocore's GetInferenceProfile answer."""
    vendored = json.loads(r.fetch_bedrock_runtime_required_actions.OUTPUT.read_text(encoding="utf-8"))
    rows = {kind: vendored[kind] for kind in (*r.PROFILE_KINDS, "identified")}
    rows["specified"] = [SPECIFIED_MODEL]
    if change is not None:
        change(rows)
    source = tmp_path / "profiles.json"
    source.write_text(json.dumps(rows))
    monkeypatch.setitem(r.MEMBER_SOURCES, "bedrock", source)
    monkeypatch.setattr(r, "load_models", lambda data, clients: {"bedrock": PROFILE_MODEL})


def reworded(kind: str, page: str, old: str, new: str, **parts: str):
    """A change rewording the sentence of a kind on a page, with the parts it then gives."""
    def change(rows: dict) -> None:
        for row in rows[kind]:
            if row["page"].endswith(page):
                row.update(sentence=row["sentence"].replace(old, new), **parts)
    return change


def test_a_request_naming_an_inference_profile_routes_to_the_models_the_guide_says_it_is_checked_on(
        tmp_path, monkeypatch):
    # The prerequisites page: a policy granting a profile "must also specify the foundation model in each Region
    # associated with it", for either kind of profile; the geographic page: those models' evaluations "carry the
    # destination Regions"; the global page: its Region-agnostic model, "for which aws:RequestedRegion is unspecified".
    profile_sentences(tmp_path, monkeypatch)
    assert r.inference_routes(PROFILE_FORMATS, PROFILE_OPERATIONS, Path("."), {"bedrock": ["bedrock"]}) == {
        "bedrock:Converse": {"through": "modelId", "types": {
            "application-inference-profile": [LISTED_ROUTE],
            "inference-profile": [dict(LISTED_ROUTE, regionKey="aws:RequestedRegion"), GLOBAL_ROUTE]}}}


@pytest.mark.parametrize("change, refused", [
    (reworded("prefixes", "prereq.html", "application-inference-profile", "app-profile",
              secondType="app-profile"), "not types of the namespace"),
    (reworded("restricted", "prereq.html", "invoke a foundation model", "invoke a model", reached="model"),
     "limit a model with bedrock:InferenceProfileArn"),
    (reworded("keyed", "geographic-cross-region-inference.html", "bedrock:InferenceProfileArn", "bedrock:ModelArn",
              key="bedrock:ModelArn"), "evaluated otherwise than on the foundation model"),
    (reworded("carried", "geographic-cross-region-inference.html", "Because the foundation model",
              "Because the global foundation model", reached="global foundation model"),
     "carry something other than the destination Region"),
    (lambda rows: rows.update(patterns=rows["patterns"][:2]), "other than as one pattern of each"),
    (reworded("evaluated", "global-cross-region-inference.html", "is unspecified", "is global", value="global"),
     "other than as one pattern of each"),
    (lambda rows: rows.update(identified=[]), "gives 0 identified sentences"),
])
def test_sentences_on_inference_profiles_that_disagree_are_refused(tmp_path, monkeypatch, change, refused):
    profile_sentences(tmp_path, monkeypatch, change)
    with pytest.raises(ValueError, match=refused):
        r.inference_routes(PROFILE_FORMATS, PROFILE_OPERATIONS, Path("."), {"bedrock": ["bedrock"]})


def test_an_arn_the_guide_writes_with_placeholders_is_read_as_a_format_of_one_type():
    written = r.placeholder_format("arn:aws:bedrock:REGION:ACCOUNT:inference-profile/global.MODEL-NAME")
    assert written == "arn:aws:bedrock:${Region}:${Account}:inference-profile/global.${ModelName}"
    assert r.format_type(written, PROFILE_FORMATS["bedrock"]) == "inference-profile"
    assert r.format_type(r.placeholder_format("arn:aws:bedrock:::foundation-model/MODEL-NAME"),
                         PROFILE_FORMATS["bedrock"]) == "foundation-model"
    assert r.format_type("arn:aws:bedrock:${Region}:${Account}:guardrail/${Id}", PROFILE_FORMATS["bedrock"]) is None
    assert r.answer_path({"bedrock": PROFILE_MODEL}, "GetInferenceProfile", "FoundationModelArn") == "models.modelArn"
    assert r.answer_path({"bedrock": PROFILE_MODEL}, "GetInferenceProfile", "GuardrailArn") is None


PROJECT_FORMATS = {"bedrock": dict(PROFILE_FORMATS["bedrock"],
                                   project="arn:${Partition}:bedrock:${Region}:${Account}:project/${ResourceId}")}
RUNTIME_MODEL = {"operations": {"Converse": {}, "ConverseStream": {}}, "shapes": {}}
NEEDED_OPERATIONS = dict(PROFILE_OPERATIONS, **{"bedrock:ConverseStream": dict(
    PROFILE_OPERATIONS["bedrock:Converse"], action="bedrock:InvokeModelWithResponseStream")})


def needed_notes(change=None):
    """A change giving the vendored notes of GPT-6 Sol's, GPT-5.5's and GPT-5.4's model pages, one in each wording the
    guide uses, GPT-5.4's with a GovCloud profile, and ConverseStream's sentence on the member naming its target as
    Converse's, then changed by `change`."""
    vendored = json.loads(r.fetch_bedrock_runtime_required_actions.OUTPUT.read_text(encoding="utf-8"))["needed"]

    def give(rows: dict) -> None:
        rows["specified"].append(dict(SPECIFIED_MODEL, operation="ConverseStream"))
        rows["needed"] = [dict(row) for row in vendored
                          if row["page"].endswith(("gpt-6-sol.html", "gpt-55.html", "gpt-54.html"))]
        if change is not None:
            change(rows)
    return give


def project_route(profile: str, partition: str = "aws") -> dict:
    return {"from": f"arn:{partition}:bedrock:${{Region}}:${{Account}}:inference-profile/{profile}",
            "to": [f"arn:{partition}:bedrock:${{Region}}:${{Account}}:project/default"], "type": "project",
            "action": "bedrock:InvokeModel"}


def needing(tmp_path, monkeypatch, change=None) -> None:
    profile_sentences(tmp_path, monkeypatch, needed_notes(change))
    monkeypatch.setattr(r, "load_models",
                        lambda data, clients: {"bedrock": PROFILE_MODEL, "bedrock-runtime": RUNTIME_MODEL})


def test_a_profile_of_a_model_whose_page_says_it_also_needs_the_default_project_routes_to_it_as_that_action(
        tmp_path, monkeypatch):
    # GPT-5.5's page names its profiles on bedrock-runtime, then "Your IAM identity also needs bedrock:InvokeModel on
    # your account's default project (arn:aws:bedrock:{region}:{account-id}:project/default) in addition to the
    # inference profile.": the note names the endpoint, so a ConverseStream, checked as
    # bedrock:InvokeModelWithResponseStream, needs it too.
    needing(tmp_path, monkeypatch)
    routes = r.inference_routes(PROJECT_FORMATS, NEEDED_OPERATIONS, Path("."),
                                {"bedrock": ["bedrock", "bedrock-runtime"]})
    needed = [project_route(profile) for profile in ("us.openai.gpt-6-sol", "global.openai.gpt-6-sol",
                                                     "us.openai.gpt-5.5", "global.openai.gpt-5.5",
                                                     "us.openai.gpt-5.4", "global.openai.gpt-5.4")]
    needed.append(project_route("us-gov.openai.gpt-5.4", "aws-us-gov"))
    for operation in ("bedrock:Converse", "bedrock:ConverseStream"):
        types = routes[operation]["types"]
        assert routes[operation]["through"] == "modelId"
        assert types["application-inference-profile"] == [LISTED_ROUTE]
        assert types["inference-profile"][:2] == [dict(LISTED_ROUTE, regionKey="aws:RequestedRegion"), GLOBAL_ROUTE]
        assert sorted(types["inference-profile"][2:], key=json.dumps) == sorted(needed, key=json.dumps), operation


def without_gov_project(rows: dict) -> None:
    for row in rows["needed"]:
        if "govProject" in row:
            row["sentence"] = row["sentence"].replace(f", or {row.pop('govProject')} in the AWS GovCloud (US) Regions",
                                                      "")


@pytest.mark.parametrize("change, formats, refused", [
    (reworded("needed", "gpt-55.html", "On bedrock-runtime", "On bedrock-agent-runtime",
              endpoint="bedrock-agent-runtime"), PROJECT_FORMATS, "names bedrock-agent-runtime, no botocore client"),
    (None, PROFILE_FORMATS, "not a profile of type inference-profile to a resource of one type of the namespace"),
    (without_gov_project, PROJECT_FORMATS, "gives a GovCloud profile or project without the other"),
])
def test_a_note_on_what_a_profile_also_needs_that_no_route_can_give_is_refused(tmp_path, monkeypatch, change,
                                                                                formats, refused):
    needing(tmp_path, monkeypatch, change)
    with pytest.raises(ValueError, match=refused):
        r.inference_routes(formats, NEEDED_OPERATIONS, Path("."), {"bedrock": ["bedrock", "bedrock-runtime"]})


def test_an_arn_the_guide_writes_with_braced_placeholders_is_read_as_a_format_and_a_profile_as_its_types():
    assert r.braced_format("arn:aws:bedrock:{region}:{account-id}:project/default") \
        == "arn:aws:bedrock:${Region}:${Account}:project/default"
    assert r.braced_format("arn:aws:bedrock:{region}:{account-id}:project/{project-id}") is None
    assert r.braced_format("arn:aws:bedrock:{region}") is None
    assert r.named_format(PROFILE_FORMATS["bedrock"]["inference-profile"], "aws-us-gov", "us-gov.openai.gpt-5.4") \
        == "arn:aws-us-gov:bedrock:${Region}:${Account}:inference-profile/us-gov.openai.gpt-5.4"
    assert r.named_format("arn:${Partition}:s3:::${BucketName}/${ObjectName}", "aws", "a") is None


def test_a_route_checked_as_an_action_aws_no_longer_lists_acting_on_what_it_reaches_is_reported():
    vendored = {"operations": {"bedrock:Converse": {"action": "bedrock:InvokeModel"}},
                "routes": {"bedrock:Converse": {"through": "modelId", "types": {"inference-profile": [
                    LISTED_ROUTE, project_route("us.openai.gpt-5.5")]}}}}

    def documents(*types: str) -> list[dict]:
        return [{"Name": "bedrock", "Actions": [{"Name": "InvokeModel",
                                                 "ActionConditionKeys": ["bedrock:InferenceProfileArn"],
                                                 "Resources": [{"Name": name} for name in types]}]}]
    assert r.verify_route_keys(vendored, documents("foundation-model", "project")) == []
    assert r.verify_route_keys(vendored, documents("foundation-model")) == [
        "bedrock:Converse: a route from the type inference-profile is checked as bedrock:InvokeModel on a project, "
        "which AWS no longer lists bedrock:InvokeModel acting on"]


def test_the_vendored_table_routes_the_inference_operations_naming_a_profile_to_its_models():
    routes = json.loads(r.OUTPUT.read_text(encoding="utf-8"))["routes"]
    assert sorted(routes) == ["bedrock:Converse", "bedrock:ConverseStream", "bedrock:InvokeModel",
                              "bedrock:InvokeModelWithBidirectionalStream", "bedrock:InvokeModelWithResponseStream",
                              "bedrock:StartAsyncInvoke"]
    assert routes["bedrock:Converse"]["types"]["inference-profile"][1] == GLOBAL_ROUTE
    # GPT-5.5's page: "Your IAM identity also needs bedrock:InvokeModel on your account's default project".
    for operation, entry in routes.items():
        assert project_route("us.openai.gpt-5.5") in entry["types"]["inference-profile"], operation


def test_the_vendored_table_checks_converse_and_invoke_on_the_project_they_name_and_no_default():
    operations = json.loads(r.OUTPUT.read_text(encoding="utf-8"))["operations"]
    for operation in ("bedrock:Converse", "bedrock:ConverseStream", "bedrock:InvokeModel",
                      "bedrock:InvokeModelWithResponseStream"):
        projects = [resource for resource in operations[operation]["resources"] if resource.get("type") == "project"]
        assert projects == [{"type": "project", "fill": {"ResourceId": "projectIdentifier"},
                             "apis": ["rest-json/2023-09-30"]}], operation


def test_the_member_the_api_reference_says_names_what_inference_actions_deny_names_the_rest_through_its_service():
    formats = {"bedrock-marketplace-model-endpoint": "arn:${Partition}:bedrock:${Region}:${Account}:marketplace/"
                                                     "model-endpoint/all-access",
               "foundation-model": "arn:${Partition}:bedrock:${Region}::foundation-model/${ResourceId}",
               "inference-profile": "arn:${Partition}:bedrock:${Region}:${Account}:inference-profile/${ResourceId}",
               "project": "arn:${Partition}:bedrock:${Region}:${Account}:project/${ResourceId}"}
    models = {"bedrock-runtime": {"operations": {"Converse": {"input": {"shape": "ConverseRequest"}}},
                                  "shapes": {"ConverseRequest": {"type": "structure", "members": {
                                      "modelId": {"shape": "ConversationalModelId", "location": "uri"},
                                      "projectIdentifier": {"shape": "ProjectIdentifier"}}},
                                      "ConversationalModelId": {"type": "string"},
                                      "ProjectIdentifier": {"type": "string"}}}}
    project = {"type": "project", "fill": {"ResourceId": "projectIdentifier"}}
    marketplace = {"type": "bedrock-marketplace-model-endpoint", "fill": {}}
    types = ["bedrock-marketplace-model-endpoint", "foundation-model", "inference-profile", "project"]
    # The account's marketplace endpoint, of no variables of its own, is named through modelId too, not by every
    # request: a grant of the model and the project covers a Converse on that model.
    assert r.with_specified_resources("bedrock:Converse", "bedrock:InvokeModel", [marketplace, project], types,
                                      formats, [SPECIFIED_MODEL], models) == [
        project, {"types": ["bedrock-marketplace-model-endpoint", "foundation-model", "inference-profile"],
                  "through": "modelId"}]
    assert r.with_specified_resources("bedrock:Converse", "bedrock:InvokeModel", [marketplace, project], types,
                                      formats, [], models) == [marketplace, project]
    # A sentence naming a member the request does not have, or other actions than the one it is checked as, is refused.
    with pytest.raises(ValueError, match="has no such member or is checked as bedrock:InvokeModel"):
        r.with_specified_resources("bedrock:Converse", "bedrock:InvokeModel", [project], types, formats,
                                   [dict(SPECIFIED_MODEL, member="targetModelId")], models)
    with pytest.raises(ValueError, match="checked as bedrock:InvokeAgent"):
        r.with_specified_resources("bedrock:Converse", "bedrock:InvokeAgent", [project], types, formats,
                                   [SPECIFIED_MODEL], models)


IDENTIFIED_PROFILE = {"operation": "GetInferenceProfile",
                      "sentence": "To get information about an inference profile, send a GetInferenceProfile request "
                                  "with an Amazon Bedrock control plane endpoint and specify the Amazon Resource Name "
                                  "(ARN) or ID of the inference profile in the inferenceProfileIdentifier field.",
                      "member": "inferenceProfileIdentifier"}


def test_the_member_the_user_guide_says_a_request_names_what_it_reads_in_names_the_action_s_types_through_it():
    # The user guide: GetInferenceProfile names the profile it reads by its ARN or ID in inferenceProfileIdentifier,
    # whose botocore pattern takes either type's ARN, so the generic reading names neither: the service answers the
    # one it holds, a system-defined or an application profile.
    formats = {"application-inference-profile": "arn:${Partition}:bedrock:${Region}:${Account}:"
                                                "application-inference-profile/${ResourceId}",
               "inference-profile": "arn:${Partition}:bedrock:${Region}:${Account}:inference-profile/${ResourceId}"}
    models = {"bedrock": {"operations": {"GetInferenceProfile": {"input": {"shape": "GetInferenceProfileRequest"}}},
                          "shapes": {"GetInferenceProfileRequest": {"type": "structure", "members": {
                              "inferenceProfileIdentifier": {"shape": "InferenceProfileIdentifier",
                                                             "location": "uri"},
                              "projectIdentifier": {"shape": "ProjectIdentifier", "location": "querystring"}}},
                              "InferenceProfileIdentifier": {"type": "string"},
                              "ProjectIdentifier": {"type": "string"}}}}
    types = ["application-inference-profile", "inference-profile"]
    assert r.with_identified_resources("bedrock:GetInferenceProfile", [], types, formats, [IDENTIFIED_PROFILE],
                                       models) == [{"types": types, "through": "inferenceProfileIdentifier"}]
    # A type a resource names already is not named again.
    application = {"type": "application-inference-profile", "fill": {"ResourceId": "inferenceProfileIdentifier"}}
    assert r.with_identified_resources("bedrock:GetInferenceProfile", [application], types, formats,
                                       [IDENTIFIED_PROFILE], models) == [
        application, {"types": ["inference-profile"], "through": "inferenceProfileIdentifier"}]
    # A sentence naming a member the request does not have is refused.
    with pytest.raises(ValueError, match="a request names what it reads in inferenceProflieIdentifier, but the "
                                         "request has no such member"):
        r.with_identified_resources("bedrock:GetInferenceProfile", [], types, formats,
                                    [dict(IDENTIFIED_PROFILE, member="inferenceProflieIdentifier")], models)


def test_a_vendored_sentence_naming_its_operation_is_read_again_with_it(tmp_path, monkeypatch):
    source = tmp_path / "members.json"
    monkeypatch.setitem(r.MEMBER_SOURCES, "bedrock", source)
    source.write_text(json.dumps({"identified": [IDENTIFIED_PROFILE]}))
    assert r.member_sentences("bedrock:GetInferenceProfile", "identified") == [IDENTIFIED_PROFILE]
    assert r.member_sentences("bedrock:DeleteInferenceProfile", "identified") == []
    # A row recorded for another operation than the one its sentence names is refused, as one of another member is.
    source.write_text(json.dumps({"identified": [dict(IDENTIFIED_PROFILE, operation="DeleteInferenceProfile")]}))
    with pytest.raises(ValueError, match="does not say what the file records of inferenceProfileIdentifier"):
        r.member_sentences("bedrock:DeleteInferenceProfile", "identified")
    source.write_text(json.dumps({"identified": [dict(IDENTIFIED_PROFILE, member="projectIdentifier")]}))
    with pytest.raises(ValueError, match="does not say what the file records of projectIdentifier"):
        r.member_sentences("bedrock:GetInferenceProfile", "identified")


def test_the_vendored_table_checks_get_inference_profile_on_the_profile_its_identifier_names():
    operations = json.loads(r.OUTPUT.read_text(encoding="utf-8"))["operations"]
    assert operations["bedrock:GetInferenceProfile"]["resources"] == [
        {"types": ["application-inference-profile", "inference-profile"], "through": "inferenceProfileIdentifier",
         "apis": ["rest-json/2023-04-20"]}]


def test_the_table_reads_invoke_model_s_project_and_model_as_converse_s():
    # InvokeModel's page says what Converse's does of its project and its modelId, and InvokeModel carries its project
    # in a header: so it is checked on the project the header names, the account's default one when it names none,
    # and the model its modelId names, not the account's marketplace/model-endpoint/all-access.
    operations = json.loads(r.OUTPUT.read_text(encoding="utf-8"))["operations"]
    for operation, converse in (("bedrock:InvokeModel", "bedrock:Converse"),
                                ("bedrock:InvokeModelWithResponseStream", "bedrock:ConverseStream")):
        entry = operations[operation]
        assert entry["located"]["projectIdentifier"] == "^X-Amzn-Bedrock-ProjectIdentifier"
        assert [{key: value for key, value in resource.items() if key != "apis"}
                for resource in entry["resources"]] == [
            {key: value for key, value in resource.items() if key != "apis"}
            for resource in operations[converse]["resources"]], operation


ACCELERATOR = "arn:${Partition}:globalaccelerator::${Account}:accelerator/${ResourceId}"
LISTENER = "arn:${Partition}:globalaccelerator::${Account}:accelerator/${ResourceId}/listener/${ListenerId}"
ENDPOINT_GROUP = ("arn:${Partition}:globalaccelerator::${Account}:accelerator/${ResourceId}/listener/${ListenerId}"
                  "/endpoint-group/${EndpointGroupId}")


def test_a_format_lies_within_another_when_every_arn_of_it_fits_the_other():
    """A format lies within another when the other's pattern matches every ARN its own does, each variable read as the
    reader reads it: an id takes any character, so an endpoint group's format lies within its accelerator's and its
    listener's; the Region and the account take none or any but a colon, so an empty Region, or the account `aws`,
    lies within a variable one; an id takes a colon too; a literal takes itself alone, and a variable may not
    stand for one."""
    assert r.format_within(ENDPOINT_GROUP, ACCELERATOR)
    assert r.format_within(ENDPOINT_GROUP, LISTENER)
    assert r.format_within(LISTENER, ACCELERATOR)
    assert not r.format_within(ACCELERATOR, LISTENER)
    assert r.format_within("arn:${Partition}:s3::${Account}:accesspoint/${AccessPointAlias}",
                           "arn:${Partition}:s3:${Region}:${Account}:accesspoint/${AccessPointName}")
    assert not r.format_within("arn:${Partition}:s3:${Region}:${Account}:accesspoint/${AccessPointName}",
                               "arn:${Partition}:s3::${Account}:accesspoint/${AccessPointAlias}")
    assert r.format_within("arn:${Partition}:ram::aws:permission/${ResourcePath}",
                           "arn:${Partition}:ram:${Region}:${Account}:permission/${ResourcePath}")
    assert not r.format_within("arn:${Partition}:svc:${Region}:${Account}:a:${Id}",
                               "arn:${Partition}:svc:${Region}:${Account}:a:b${Id}")
    assert r.format_within("arn:${Partition}:svc:${Region}:${Account}:a:b:${Id}",
                           "arn:${Partition}:svc:${Region}:${Account}:a:${Id}")
    assert not r.format_within("arn:${Partition}:svc:${Region}:${Account}:a:${Id}",
                               "arn:${Partition}:svc:${Region}:${Account}:${Kind}/${Id}")


def test_a_namespace_gives_each_format_the_ones_strictly_within_it():
    """Each type is given the types of its namespace whose formats lie within its own and not the other way, route types
    among them; formats that only overlap, or match the same ARNs, give nothing."""
    formats = {"globalaccelerator": {"accelerator": ACCELERATOR, "listener": LISTENER, "endpointgroup": ENDPOINT_GROUP,
                                     "attachment": "arn:${Partition}:globalaccelerator::${Account}:attachment/${Id}"},
               "svc": {"one": "arn:${Partition}:svc:${Region}:${Account}:thing/${Name}",
                       "same": "arn:${Partition}:svc:${Region}:${Account}:thing/${Other}",
                       "left": "arn:${Partition}:svc:${Region}:${Account}:a/${Id}",
                       "right": "arn:${Partition}:svc:${Region}:${Account}:${Id}/b"}}
    assert r.narrower_formats(formats, {"svc": {"route": "arn:${Partition}:svc:${Region}:${Account}:thing/x/y"}}) == {
        "globalaccelerator": {"accelerator": ["endpointgroup", "listener"], "listener": ["endpointgroup"]},
        "svc": {"one": ["route"], "same": ["route"]}}


REST_API = "arn:${Partition}:apigateway:${Region}::/restapis/${RestApiId}"
REST_STAGE = "arn:${Partition}:apigateway:${Region}::/restapis/${ApiId}/stages/${StageName}"
DOMAIN_NAME = "arn:${Partition}:apigateway:${Region}::/domainnames/${DomainName}"
ROUTING_RULE = "arn:${Partition}:apigateway:${Region}:${Account}:/domainnames/${DomainName}/routingrules/${RuleId}"


def test_a_type_whose_path_continues_a_parent_s_has_the_parent_s_format_in_its_names():
    """A type whose resource path continues a parent's past a `/` is under it, the parent's variables standing where the
    type's do, whatever the account part; a path that continues the parent's otherwise, or with a literal where the
    parent has a variable, or of another Region, is not."""
    assert r.parent_format(REST_API, REST_STAGE) == "arn:${Partition}:apigateway:${Region}::/restapis/${ApiId}"
    assert r.parent_format(DOMAIN_NAME, ROUTING_RULE) == DOMAIN_NAME
    assert r.parent_format(DOMAIN_NAME, "arn:${Partition}:apigateway:${Region}::/domainnames/${DomainName}"
                                        "+${DomainIdentifier}/basepathmappings/${BasePath}") is None
    assert r.parent_format(REST_API, "arn:${Partition}:apigateway:${Region}::/restapis/models/${ModelName}/template") \
        is None
    assert r.parent_format(REST_API, REST_API) is None
    assert r.parent_format(REST_API, REST_STAGE.replace("${Region}", "us-east-1")) is None


def test_the_types_under_a_parent_the_source_names_inherit_its_tags(tmp_path, monkeypatch):
    """Each type under a parent the tag inheritance source names is given it, the parents' own types and the types
    under no named parent nothing; a parent the namespace lacks is refused."""
    source = tmp_path / "apigateway-tag-inheritance.json"
    monkeypatch.setattr(r, "TAG_INHERITANCE_SOURCES", {"apigateway": source})
    vendored = {"_source": {"fetcher": "tools/aws/fetch_apigateway_tag_inheritance.py"},
                "parents": [{"type": "RestApi"}, {"type": "DomainName"}]}
    source.write_text(json.dumps(vendored), encoding="utf-8")
    formats = {"apigateway": {"RestApi": REST_API, "DomainName": DOMAIN_NAME, "RoutingRule": ROUTING_RULE,
                              "Api": "arn:${Partition}:apigateway:${Region}::/apis/${ApiId}",
                              "Route": "arn:${Partition}:apigateway:${Region}::/apis/${ApiId}/routes/${RouteId}"}}
    assert r.tag_parents(formats, {"apigateway": {"Stage (REST API resources)": REST_STAGE}}) == {"apigateway": {
        "RoutingRule": {"type": "DomainName", "arn": DOMAIN_NAME},
        "Stage (REST API resources)": {"type": "RestApi",
                                       "arn": "arn:${Partition}:apigateway:${Region}::/restapis/${ApiId}"}}}
    vendored["parents"].append({"type": "UsagePlan"})
    source.write_text(json.dumps(vendored), encoding="utf-8")
    with pytest.raises(ValueError, match="fetch_apigateway_tag_inheritance"):
        r.tag_parents(formats, {})


def test_an_s3_object_is_under_the_bucket_its_example_s_object_lies_in(tmp_path, monkeypatch):
    """The S3 source names no type: its example's `arn:aws:s3:::aws-s3-demo/*` fits a bucket's format and an
    object's, is an object, the narrower, and lies in a bucket, the parent; an object's path continues its bucket's,
    so the object has its bucket as its tag parent, and no other type is under it."""
    source = tmp_path / "s3-tag-inheritance.json"
    written = {"_source": {"fetcher": "tools/aws/fetch_s3_tag_inheritance.py"}, "parents": [{"sentence": "x"}],
               "objectExample": {"resource": "arn:aws:s3:::aws-s3-demo/*"}}
    source.write_text(json.dumps(written), encoding="utf-8")
    monkeypatch.setattr(r, "TAG_INHERITANCE_SOURCES", {"s3": source})
    monkeypatch.setattr(r, "ACCESS_POINT_SOURCES", {})
    formats = {"s3": {"bucket": "arn:${Partition}:s3:::${BucketName}",
                      "object": "arn:${Partition}:s3:::${BucketName}/${ObjectName}",
                      "accesspoint": "arn:${Partition}:s3:${Region}:${Account}:accesspoint/${AccessPointName}"}}
    assert r.tag_parents(formats, {}) == {"s3": {"object": {"type": "bucket",
                                                            "arn": "arn:${Partition}:s3:::${BucketName}"}}}
    # An example whose resource is a bucket lies in no type; one fitting no type gives none.
    for resource in ("arn:aws:s3:::aws-s3-demo", "arn:aws:sqs:us-east-1:1:queue"):
        source.write_text(json.dumps(dict(written, objectExample={"resource": resource})), encoding="utf-8")
        with pytest.raises(ValueError, match="gives no type and its example's resource"):
            r.tag_parents(formats, {})


def test_a_built_document_gives_the_nested_formats_and_the_check_derives_them_again(isolated, tmp_path):
    """The table gives each type the types whose formats lie within its own, and the check derives them again from
    the formats, reporting a file that gives others."""
    write_models(tmp_path, {"svc": model({"DescribeListener": {"ListenerArn": "String"}})})
    formats = {kind: written.replace("globalaccelerator", "svc") for kind, written in
               (("accelerator", ACCELERATOR), ("listener", LISTENER), ("endpointgroup", ENDPOINT_GROUP))}
    document = r.build([reference("svc", {"DescribeListener": ["listener"]}, formats)], "test", tmp_path,
                       "botocore test")
    assert document["narrowerFormats"] == {"svc": {"accelerator": ["endpointgroup", "listener"],
                                                   "listener": ["endpointgroup"]}}
    assert r.validate(with_apis_named(document)) == [] and r.derive(document, tmp_path) == []
    document["narrowerFormats"] = {"svc": {"accelerator": ["listener"]}}
    assert any("narrowerFormats differ from the formats" in problem for problem in r.derive(document, tmp_path))
    assert document["tagParents"] == {}
    document["tagParents"] = {"svc": {"listener": {"type": "accelerator", "arn": formats["accelerator"]}}}
    assert any("tagParents differ from the tag inheritance sources" in problem
               for problem in r.derive(document, tmp_path))
    document["tagParents"] = {}
    document["narrowerFormats"] = {"svc": {"accelerator": ["endpointgroup", "listener"], "listener": ["endpointgroup"]}}
    assert document["tagKeyFormats"] == {} and r.derive(document, tmp_path) == []
    document["tagKeyFormats"] = {"svc": {"prefix": "svc:", "suffix": "-tag/", "request": "req"}}
    assert any("tagKeyFormats differ from the tag key format sources" in problem
               for problem in r.derive(document, tmp_path))


def test_a_vendored_arn_format_replaces_the_reference_wildcard_alone(tmp_path, monkeypatch):
    """A namespace's vendored ARN format takes the place of the Service Reference's where the reference ends the format
    in a wildcard, the vendored one having a variable there; one differing anywhere else is refused, the source being
    one the reference no longer agrees with."""
    source = tmp_path / "dms-arn-formats.json"
    monkeypatch.setitem(r.ARN_FORMAT_SOURCES, "dms", source)
    document = {"Name": "dms", "Resources": [
        {"Name": "Endpoint", "ARNFormats": ["arn:${Partition}:dms:${Region}:${Account}:endpoint:*"]},
        {"Name": "Certificate", "ARNFormats": ["arn:${Partition}:dms:${Region}:${Account}:cert:*"]}]}
    vendored = {"_source": {"fetcher": "tools/aws/fetch_dms_arn_formats.py"}, "arnFormats": {
        "Endpoint": "arn:${Partition}:dms:${Region}:${Account}:endpoint:${resourcename}"}}
    source.write_text(json.dumps(vendored), encoding="utf-8")
    assert r.arn_formats([document], {"dms"})["dms"] == {
        "Certificate": "arn:${Partition}:dms:${Region}:${Account}:cert:*",
        "Endpoint": "arn:${Partition}:dms:${Region}:${Account}:endpoint:${resourcename}"}
    for written in ("arn:${Partition}:dms:${Region}:${Account}:ep:${resourcename}",
                    "arn:${Partition}:dms:${Region}:${Account}:endpoint:x${resourcename}"):
        vendored["arnFormats"]["Endpoint"] = written
        source.write_text(json.dumps(vendored), encoding="utf-8")
        with pytest.raises(ValueError, match="fetch_dms_arn_formats"):
            r.arn_formats([document], {"dms"})


def test_a_vendored_arn_format_replaces_an_account_wildcard(tmp_path, monkeypatch):
    """A vendored ARN format takes the place of the Service Reference's where the reference has a wildcard in the
    account's place, AWS Backup's recovery point, the vendored one having a variable there; one with more changed, or
    for a format with no wildcard, is refused."""
    source = tmp_path / "backup-arn-formats.json"
    monkeypatch.setitem(r.ARN_FORMAT_SOURCES, "backup", source)
    document = {"Name": "backup", "Resources": [
        {"Name": "recoveryPoint",
         "ARNFormats": ["arn:${Partition}:${Vendor}:${Region}:*:${ResourceType}:${RecoveryPointId}"]},
        {"Name": "backupPlan", "ARNFormats": ["arn:${Partition}:backup:${Region}:${Account}:backup-plan:${Id}"]}]}
    vendored = {"_source": {"fetcher": "tools/aws/fetch_backup_arn_formats.py"}, "arnFormats": {
        "recoveryPoint": "arn:${Partition}:${Vendor}:${Region}:${Account}:${ResourceType}:${RecoveryPointId}"}}
    source.write_text(json.dumps(vendored), encoding="utf-8")
    assert r.arn_formats([document], {"backup"})["backup"] == {
        "backupPlan": "arn:${Partition}:backup:${Region}:${Account}:backup-plan:${Id}",
        "recoveryPoint": "arn:${Partition}:${Vendor}:${Region}:${Account}:${ResourceType}:${RecoveryPointId}"}
    for kind, written in (
            ("recoveryPoint", "arn:${Partition}:backup:${Region}:${Account}:${ResourceType}:${RecoveryPointId}"),
            ("recoveryPoint", "arn:${Partition}:${Vendor}:${Region}:1${Account}:${ResourceType}:${RecoveryPointId}"),
            ("backupPlan", "arn:${Partition}:backup:${Region}:${Account}:backup-plan:${Id}")):
        vendored["arnFormats"] = {kind: written}
        source.write_text(json.dumps(vendored), encoding="utf-8")
        with pytest.raises(ValueError, match="fetch_backup_arn_formats"):
            r.arn_formats([document], {"backup"})


RECOVERY_POINT_FORMAT = "arn:${Partition}:${Vendor}:${Region}:${Account}:${ResourceType}:${RecoveryPointId}"
EBS_RECOVERY_POINT = "arn:${Partition}:ec2:${Region}::snapshot/${RecoveryPointId}"


def test_a_member_the_passed_roles_table_gives_as_a_role_is_no_resource_of_the_action(tmp_path, monkeypatch):
    """A row read as an ARN from a member the passed-roles table gives as a role the operation passes is dropped, its
    ARN being iam:PassRole's resource, not the action's; another operation's rows, and rows of other members, stay."""
    passed = tmp_path / "iam-passed-roles.json"
    passed.write_text(json.dumps({"operations": {"backup:StartRestoreJob": {
        "passedTo": ["backup"], "roles": [{"member": "IamRoleArn", "passedTo": "backup"}]}}}), encoding="utf-8")
    monkeypatch.setattr(r, "PASSED_ROLES", passed)
    resources = [{"types": ["recoveryPoint"], "arn": "IamRoleArn"},
                 {"types": ["recoveryPoint"], "arn": "RecoveryPointArn"},
                 {"type": "recoveryPoint", "fill": {"RecoveryPointId": "IamRoleArn"}}]
    assert r.without_passed_roles(resources, "backup:StartRestoreJob") == resources[1:]
    assert r.without_passed_roles(resources, "backup:StartCopyJob") == resources


def test_a_source_s_alternate_formats_are_kept_where_the_type_s_format_does_not_fit_them(tmp_path, monkeypatch):
    """An ARN format source's alternate formats of a type are kept where the type's own format does not fit them
    already, and count when one type's formats lie within another's; one of a type the namespace lacks, or not an
    ARN's, is refused."""
    source = tmp_path / "backup-arn-formats.json"
    monkeypatch.setattr(r, "ARN_FORMAT_SOURCES", {"backup": source})
    vendored = {"_source": {"fetcher": "tools/aws/fetch_backup_arn_formats.py"}, "alternateFormats": {
        "recoveryPoint": [EBS_RECOVERY_POINT, "arn:${Partition}:backup:${Region}:${Account}:recovery-point:${Id}"]}}
    source.write_text(json.dumps(vendored), encoding="utf-8")
    formats = {"backup": {"recoveryPoint": RECOVERY_POINT_FORMAT,
                          "backupVault": "arn:${Partition}:backup:${Region}:${Account}:backup-vault:${Name}"},
               "ec2": {"snapshot": "arn:${Partition}:ec2:${Region}::snapshot/${SnapshotId}"}}
    alternates = r.alternate_formats(formats)
    assert alternates == {"backup": {"recoveryPoint": [EBS_RECOVERY_POINT]}}
    assert r.narrower_formats({"backup": formats["backup"]}, {}, alternates) == {
        "backup": {"recoveryPoint": ["backupVault"]}}
    assert r.narrower_formats({"backup": {**formats["backup"], "snapshot": formats["ec2"]["snapshot"]}}, {},
                              alternates)["backup"]["recoveryPoint"] == ["backupVault", "snapshot"]
    for kind, written in (("unknown", [EBS_RECOVERY_POINT]), ("recoveryPoint", ["snapshot/${Id}"])):
        vendored["alternateFormats"] = {kind: written}
        source.write_text(json.dumps(vendored), encoding="utf-8")
        with pytest.raises(ValueError, match="fetch_backup_arn_formats"):
            r.alternate_formats(formats)


def test_a_create_aws_answers_with_a_minted_arn_leaves_what_it_makes_open(tmp_path, monkeypatch):
    """A create the namespace's ARN format source records AWS answering with an ARN no member of its request gives
    leaves the type it makes open, whatever member a rule filled it from; one recorded as named by a member, or a type
    of another row, keeps its fill."""
    source = tmp_path / "dms-arn-formats.json"
    source.write_text(json.dumps({"creates": {
        "CreateReplicationInstance": {"type": "ReplicationInstance", "arn": "minted", "evidence": []},
        "CreateReplicationSubnetGroup": {"type": "ReplicationSubnetGroup", "arn": "named",
                                         "member": "ReplicationSubnetGroupIdentifier", "evidence": []}}}),
        encoding="utf-8")
    monkeypatch.setitem(r.ARN_FORMAT_SOURCES, "dms", source)
    r._recorded_creates.cache_clear()
    made = {"type": "ReplicationInstance", "fill": {"resourcename": "ReplicationInstanceIdentifier"}, "made": True}
    group = {"type": "ReplicationSubnetGroup", "fill": {"resourcename": "ReplicationSubnetGroupIdentifier"}}
    assert r.with_recorded_mints([made, group], "dms:CreateReplicationInstance") == [
        {"type": "ReplicationInstance", "fill": {}, "made": True}, group]
    assert r.with_recorded_mints([group], "dms:CreateReplicationSubnetGroup") == [group]
    assert r.with_recorded_mints([made], "elasticache:CreateReplicationInstance") == [made]
    r._recorded_creates.cache_clear()



def test_a_fixed_format_within_another_types_is_that_types_resource_and_named_only_by_naming_it():
    # A pool of a fixed name, as Redshift Serverless's Express workgroup is a workgroup: beside the pool the request
    # names, it is not the account's one, which every request would name.
    formats = dict(FORMATS, **{"default-pool": "arn:${Partition}:svc:${Region}:${Account}:pool/default/main"})
    assert r.resources_for("svc:GetPoolCredentials", ["default-pool", "pool"], formats, members("PoolId")) == [
        {"type": "pool", "fill": {"PoolId": "PoolId"}}]
    # Alone, it is what the action acts on, as the account's one is.
    assert r.resources_for("svc:GetDefaultPool", ["default-pool"], formats, {}) == [
        {"type": "default-pool", "fill": {}}]
    # A fixed format within none of the action's other types is still the account's one.
    assert {"type": "catalog", "fill": {}} in r.resources_for("svc:CreatePool", ["catalog", "pool"], FORMATS,
                                                              members("Description"))


def test_redshift_serverless_get_credentials_is_checked_on_the_workgroup_it_names_alone():
    table = json.loads(r.OUTPUT.read_text(encoding="utf-8"))
    assert table["operations"]["redshift-serverless:GetCredentials"]["resources"] == [
        {"type": "workgroup", "fill": {}, "find": ["workgroupName"], "apis": ["json/2021-04-21"]}]


@pytest.mark.parametrize("extra", [
    {"account": "OwnerAccountId", "accountOnly": False},
    {"account": "OwnerAccountId", "accountOnly": "true"},
    {"accountOnly": True},
    {"account": "OwnerAccountId", "accountOnly": True, "find": ["QueueUrl"]},
])
def test_owner_account_scope_rejects_ambiguous_or_unbound_metadata(extra):
    resource = {"type": "queue", "fill": {"QueueName": "QueueName"}, **extra}
    formats = {"queue": "arn:${Partition}:sqs:${Region}:${Account}:${QueueName}"}
    assert any("accountOnly" in problem for problem in r._resource_problems(
        "sqs:GetQueueUrl", resource, {"queue"}, formats))


def test_a_tagged_create_uses_its_mapped_action_only_to_identify_the_created_type():
    formats = {"distribution": "arn:${Partition}:cloudfront::${Account}:distribution/${DistributionId}"}
    upstream = {"action": "cloudfront:CreateDistribution", "types": []}
    entry = r.entry_for("cloudfront:CreateDistributionWithTags", upstream, formats, {}, {})
    assert entry == {"action": "cloudfront:CreateDistribution", "types": [], "resources": [],
                     "makes": [{"type": "distribution", "fill": {}}]}
    assert r.makes_for("cloudfront:CreateDistributionWithTags", [], formats, {},
                       action="other:CreateDistribution") == []
    assert r.makes_for("cloudfront:CreateDistributionWithTags", [], formats, {},
                       action="cloudfront:TagResource") == []
    assert r.makes_for("cloudfront:CreateDistributionWithTags", [], formats, {"DistributionId": "Tagged.Id"},
                       action=upstream["action"]) == [
                           {"type": "distribution", "fill": {"DistributionId": "Tagged.Id"}}]


def test_cloudfront_tagged_create_emits_the_account_distribution_resource_from_pinned_models():
    from regen_partitions import resolve_botocore_data

    document = json.loads(r.OUTPUT.read_text())
    data, _ = resolve_botocore_data(None)
    models = r.load_models(data, set(document["namespaces"]["cloudfront"]))
    operation = "cloudfront:CreateDistributionWithTags"
    entry = document["operations"][operation]
    derived = r.with_read_apis(r.entry_for(operation, {"action": entry["action"], "types": entry["types"]},
                                           document["arnFormats"]["cloudfront"], models, {},
                                           document["forwardedActions"]), operation, models)
    assert derived == entry
    assert derived["action"] == "cloudfront:CreateDistribution"
    assert derived["resources"] == []
    assert derived["makes"] == [{"type": "distribution", "fill": {}}]


def test_a_mapped_create_acting_on_other_types_makes_what_the_create_it_is_authorized_as_makes():
    """QuickSight's CreateTopicV2 is authorized as quicksight:CreateTopic, with the same request: its tags are checked
    on the topic CreateTopic makes."""
    from regen_partitions import resolve_botocore_data

    document = json.loads(r.OUTPUT.read_text())
    data, _ = resolve_botocore_data(None)
    models = r.load_models(data, set(document["namespaces"]["quicksight"]))
    operation = "quicksight:CreateTopicV2"
    entry = document["operations"][operation]
    derived = r.with_read_apis(r.entry_for(operation, {"action": entry["action"], "types": entry["types"]},
                                           document["arnFormats"]["quicksight"], models, {},
                                           document["forwardedActions"]), operation, models)
    assert derived == entry
    assert derived["makes"] == document["operations"]["quicksight:CreateTopic"]["makes"] == [
        {"type": "topic", "fill": {"ResourceId": "TopicId"}}]


# A namespace whose resources are in catalogs of nested catalogs, with the Glue Developer Guide's examples of Data
# Catalog ARNs as tools/aws/fetch_glue_catalog_arns.py vendors them: a nested catalog's database and table under its
# path, and a catalog registered with Lake Formation whose database is two names that a table's ARN also holds.
CATALOG_FORMATS = {
    "rootcatalog": "arn:${Partition}:svc:${Region}:${Account}:catalog",
    "catalog": "arn:${Partition}:svc:${Region}:${Account}:catalog/${CatalogName}",
    "database": "arn:${Partition}:svc:${Region}:${Account}:database/${DatabaseName}",
    "table": "arn:${Partition}:svc:${Region}:${Account}:table/${DatabaseName}/${TableName}",
    "function": "arn:${Partition}:svc:${Region}:${Account}:userDefinedFunction/${DatabaseName}/${FunctionName}",
}
CATALOG_EXAMPLES = (
    "arn:aws:svc:us-east-1:123456789012:catalog",
    "arn:aws:svc:us-east-1:123456789012:database/db1",
    "arn:aws:svc:us-east-1:123456789012:table/db1/tbl1",
    "arn:aws:svc:us-east-1:123456789012:catalog/s3tablescatalog",
    "arn:aws:svc:us-east-1:123456789012:catalog/s3tablescatalog/bucket1",
    "arn:aws:svc:us-east-1:123456789012:database/s3tablescatalog/bucket1/nsdb1",
    "arn:aws:svc:us-east-1:123456789012:table/s3tablescatalog/bucket1/nsdb1/s3tbl1",
    "arn:aws:svc:us-east-1:123456789012:catalog/bucket1",
    "arn:aws:svc:us-east-1:123456789012:database/bucket1/nsdb1",
    "arn:aws:svc:svc:us-east-1:123456789012:catalog/linkcontainer-example",
)
CATALOG_SOURCE = {
    "arns": [{"example": example} for example in CATALOG_EXAMPLES],
    "catalogIds": [{"catalogId": "not required"}, {"catalogId": "accountID"}, {"catalogId": "catalog1/catalog2"},
                   {"catalogId": "accountId:catalog1/catalog2"}],
    "commands": [
        {"command": "create-database", "parameters": {"--region": "region",
                                                      "--catalog-id": "account-id:s3tablescatalog/my-catalog"}},
        {"command": "create-table", "parameters": {"--catalog-id": "account-id:s3tablescatalog/my-catalog",
                                                   "--database-name": "my-database"}},
    ],
}


def catalog_models(**shapes: str) -> dict[str, dict]:
    """A model of the operations the commands are, each taking its catalog ID as a `CatalogIdString` unless given."""
    built = model({"CreateDatabase": {"CatalogId": shapes.get("CreateDatabase", "CatalogIdString"),
                                      "DatabaseInput": "String"},
                   "CreateTable": {"CatalogId": shapes.get("CreateTable", "CatalogIdString"),
                                   "DatabaseName": "String"},
                   "GetThings": {"CatalogID": "CatalogIdString", "DatabaseName": "String"}})
    built["shapes"]["CatalogIdString"] = {"type": "string"}
    return {"svc": built}


def test_a_nested_catalogs_path_goes_before_the_variable_the_examples_put_it_before():
    # The database and table examples under a catalog's put its path before DatabaseName; the root catalog's example
    # is named by the account alone. A database's two names are no catalog's path, though a table's ARN holds them,
    # and an example of no format names nothing.
    assert r.catalog_placement(CATALOG_EXAMPLES, tuple(sorted(CATALOG_FORMATS.items())), "src") == (
        "DatabaseName", ("database", "table"), ("rootcatalog",))
    # Examples putting a path before two variables, or before none, are refused.
    two = (*CATALOG_EXAMPLES, "arn:aws:svc:us-east-1:123456789012:table/db1/s3tablescatalog/bucket1/t")
    with pytest.raises(ValueError, match=r"before the variables \['DatabaseName', 'TableName'], not one"):
        r.catalog_placement(two, tuple(sorted(CATALOG_FORMATS.items())), "src")
    with pytest.raises(ValueError, match=r"before the variables \[], not one"):
        r.catalog_placement(CATALOG_EXAMPLES[:3], tuple(sorted(CATALOG_FORMATS.items())), "src")


def test_a_namespace_granted_a_catalog_source_reads_the_member_the_cli_passes_a_catalog_id_to(tmp_path, monkeypatch):
    source = tmp_path / "glue-catalog-arns.json"
    source.write_text(json.dumps(CATALOG_SOURCE), encoding="utf-8")
    monkeypatch.setattr(r, "CATALOG_SOURCES", {"svc": source})
    assert r.catalog_reading("other", CATALOG_FORMATS, catalog_models()) is None
    reading = r.catalog_reading("svc", CATALOG_FORMATS, catalog_models())
    assert reading == {"shape": "CatalogIdString", "variable": "DatabaseName", "nested": ("database", "table"),
                       "accounts": ("rootcatalog",)}
    # Commands passing it to members of two shapes are refused.
    with pytest.raises(ValueError, match=r"members of the shapes \['CatalogIdString', 'String'], not one"):
        r.catalog_reading("svc", CATALOG_FORMATS, catalog_models(CreateTable="String"))

    rows = [{"type": "database", "fill": {"DatabaseName": "DatabaseName"}},
            {"type": "rootcatalog", "fill": {}},
            {"type": "table", "fill": {"DatabaseName": "DatabaseName", "TableName": "Name"}, "made": True},
            {"type": "catalog", "fill": {}, "find": ["CatalogID"]},
            {"type": "function", "fill": {"DatabaseName": "DatabaseName", "FunctionName": "FunctionName"}},
            {"type": "database", "fill": {"DatabaseName": "DatabaseName"}, "account": "AccountId"},
            {"types": ["catalog", "database"], "arn": "ResourceArn"}]
    # Each row of a type the path goes in reads the request's member of the shape the CLI passes, whatever its name;
    # the root catalog's reads the account alone. A found catalog, a type no example puts under one, a row whose
    # account a member of its own gives, and an ARN member are read as they were.
    read = r.with_catalog(rows, reading, {"CatalogID": "CatalogIdString", "DatabaseName": "String"})
    assert [row.get("catalog") for row in read] == [
        {"member": "CatalogID", "variable": "DatabaseName"}, {"member": "CatalogID"},
        {"member": "CatalogID", "variable": "DatabaseName"}, None, None, None, None]
    assert r.with_catalog(rows, reading, {"DatabaseName": "String"}) == rows
    assert r.with_catalog(rows, None, {"CatalogID": "CatalogIdString"}) == rows
    with pytest.raises(ValueError, match="names a catalog in each of"):
        r.with_catalog(rows, reading, {"CatalogId": "CatalogIdString", "ParentCatalogId": "CatalogIdString"})
    # Read whole, a request's rows of those types name the catalog they are in.
    whole = r.read_resources("svc:GetThings", ["database", "rootcatalog"], CATALOG_FORMATS, catalog_models())
    assert {row["type"]: row.get("catalog") for row in whole if "type" in row} == {
        "database": {"member": "CatalogID", "variable": "DatabaseName"}, "rootcatalog": {"member": "CatalogID"}}


@pytest.mark.parametrize("resource, problem", [
    ({"type": "database", "fill": {"DatabaseName": "DatabaseName"},
      "catalog": {"member": "CatalogId", "variable": "DatabaseName"}}, None),
    ({"type": "rootcatalog", "fill": {}, "catalog": {"member": "CatalogId"}}, None),
    # The variable is one the row fills, and a row filling none names none.
    ({"type": "database", "fill": {"DatabaseName": "DatabaseName"}, "catalog": {"member": "CatalogId"}}, "no member"),
    ({"type": "table", "fill": {"DatabaseName": "DatabaseName"},
      "catalog": {"member": "CatalogId", "variable": "TableName"}}, "no member"),
    ({"type": "rootcatalog", "fill": {}, "catalog": {"member": "CatalogId", "variable": "DatabaseName"}},
     "no member"),
    # A member of one value, beside no member reading the resource otherwise.
    ({"type": "rootcatalog", "fill": {}, "catalog": {"member": "CatalogIds[]"}}, "no member"),
    ({"type": "rootcatalog", "fill": {}, "catalog": {"member": "CatalogId", "path": "x"}}, "no member"),
    ({"type": "database", "fill": {"DatabaseName": "DatabaseName"}, "account": "AccountId",
      "catalog": {"member": "CatalogId", "variable": "DatabaseName"}}, "no member"),
])
def test_a_catalog_names_one_member_and_a_variable_its_row_fills(resource, problem):
    problems = r._resource_problems("svc:GetThings", resource, set(CATALOG_FORMATS), CATALOG_FORMATS)
    assert problems == [] if problem is None else problem in problems[0]


def _launching_model(documentation: str) -> dict:
    """A model whose RunThing names a thing template by a member documented `documentation`, beside members its
    CreateThingTemplate's data holds too, and one it does not (MinCount)."""
    shapes = {"String": {"type": "string"},
              "Spec": {"type": "structure", "members": {"ThingTemplateId": {"shape": "String"},
                                                        "ThingTemplateName": {"shape": "String"},
                                                        "Version": {"shape": "String"}}},
              "Data": {"type": "structure", "members": {"ImageId": {"shape": "String"}, "SubnetId": {"shape": "String"},
                                                        "KeyName": {"shape": "String"}, "Other": {"shape": "String"}}},
              "RunThingIn": {"type": "structure", "members": {
                  "ThingTemplate": {"shape": "Spec", "documentation": documentation},
                  "ImageId": {"shape": "String"}, "SubnetId": {"shape": "String"}, "KeyName": {"shape": "String"},
                  "MinCount": {"shape": "String"}}},
              "CreateThingTemplateIn": {"type": "structure", "members": {"ThingTemplateName": {"shape": "String"},
                                                                         "ThingTemplateData": {"shape": "Data"}}}}
    return {"metadata": {"apiVersion": "2016-11-15", "protocol": "ec2"}, "shapes": shapes,
            "operations": {"RunThing": {"input": {"shape": "RunThingIn"}},
                           "CreateThingTemplate": {"input": {"shape": "CreateThingTemplateIn"}}}}


INHERITING_DOC = ("<p>The thing template. Any additional parameters that you specify for the new thing overwrite the "
                  "corresponding parameters included in the thing template.</p>")


def test_a_request_takes_the_parameters_of_the_thing_a_member_is_documented_to_overwrite(monkeypatch):
    # RunInstances' LaunchTemplate: "Any additional parameters that you specify for the new instance overwrite the
    # corresponding parameters included in the launch template." The parameters are the request's members its create's
    # data holds too, not those it alone has (MinCount), nor the member naming the template.
    monkeypatch.setattr(r, "INHERITED_PARAMETER_SOURCES", {"svc": Path("unused")})
    models = {"svc": _launching_model(INHERITING_DOC)}
    rows = [{"type": "thing-template", "fill": {"ThingTemplateId": "ThingTemplate.ThingTemplateId"}}]
    assert r.inherits_for("svc:RunThing", ["subnet", "thing-template"], rows, models) == {
        "member": "ThingTemplate", "type": "thing-template",
        "names": ["ThingTemplate.ThingTemplateId", "ThingTemplate.ThingTemplateName", "ThingTemplate.Version"],
        "members": ["ImageId", "KeyName", "SubnetId"]}
    # None where the action does not act on the thing, no resource reads it from that member, the member is not so
    # documented, or the namespace is not granted.
    assert r.inherits_for("svc:RunThing", ["subnet"], rows, models) is None
    assert r.inherits_for("svc:RunThing", ["subnet", "thing-template"], [], models) is None
    assert r.inherits_for("svc:RunThing", ["subnet", "thing-template"], rows,
                          {"svc": _launching_model("<p>The thing template.</p>")}) is None
    monkeypatch.setattr(r, "INHERITED_PARAMETER_SOURCES", {})
    assert r.inherits_for("svc:RunThing", ["subnet", "thing-template"], rows, models) is None


def test_a_things_parameters_are_those_of_the_create_structure_sharing_most_names_with_the_request():
    model = _launching_model(INHERITING_DOC)
    assert r.inherited_members(model, "thing-template", {"ImageId", "SubnetId", "MinCount"}) == ["ImageId", "SubnetId"]
    # One shared name is no structure of the thing's parameters, and a type of no create has none.
    assert r.inherited_members(model, "thing-template", {"ImageId", "MinCount"}) == []
    assert r.inherited_members(model, "other-thing", {"ImageId", "SubnetId"}) == []


def test_the_keys_of_a_request_using_a_thing_are_read_from_their_rows_by_what_they_hold(monkeypatch, tmp_path):
    # The Service Authorization Reference: ec2:LaunchTemplate "Filters access by the ARN of a launch template",
    # ec2:IsLaunchTemplateResource "by whether users are able to override resources that are specified in the launch
    # template"; each given to the types the Service Reference gives the key.
    rows = tmp_path / "keys.json"
    rows.write_text(json.dumps({"keys": [
        {"key": "svc:ThingTemplate", "arnOf": "thing template", "row": "Filters access by the ARN of a thing template"},
        {"key": "svc:IsThingTemplateResource", "specifiedIn": "thing template", "row": "..."},
        {"key": "svc:ThingProfile", "arnOf": "thing profile", "row": "..."}]}), encoding="utf-8")
    monkeypatch.setattr(r, "INHERITED_PARAMETER_SOURCES", {"svc": rows})
    documents = [{"Name": "svc", "Resources": [
        {"Name": "subnet", "ConditionKeys": ["svc:IsThingTemplateResource", "svc:ThingTemplate"]},
        {"Name": "thing-template", "ConditionKeys": ["svc:IsThingTemplateResource", "svc:ThingProfile"]},
        {"Name": "volume", "ConditionKeys": []}]}]
    operations = {"svc:RunThing": {"inherits": {"type": "thing-template"}}, "svc:Other": {}}
    keys = r.inherited_keys(documents, operations)
    assert keys == {"svc": {"thing-template": {
        "svc:IsThingTemplateResource": {"value": "specified", "types": ["subnet", "thing-template"]},
        "svc:ThingTemplate": {"value": "arn", "types": ["subnet"]}}}}
    formats = {"svc": {"subnet": "arn:${Partition}:svc:${Region}:${Account}:subnet/${SubnetId}",
                       "thing-template": "arn:${Partition}:svc:${Region}:${Account}:thing-template/${Id}",
                       "volume": "arn:${Partition}:svc:${Region}:${Account}:volume/${VolumeId}"}}
    assert r._valid_inherited_keys(keys, formats)
    # None for a namespace no operation of takes a thing's parameters.
    assert r.inherited_keys(documents, {"svc:Other": {}}) == {}
    # Refused: a value neither the ARN nor the override, a type of no format, or an ungranted namespace.
    bad = json.loads(json.dumps(keys))
    bad["svc"]["thing-template"]["svc:ThingTemplate"]["value"] = "name"
    assert not r._valid_inherited_keys(bad, formats)
    bad = json.loads(json.dumps(keys))
    bad["svc"]["thing-template"]["svc:ThingTemplate"]["types"] = ["nothing"]
    assert not r._valid_inherited_keys(bad, formats)
    monkeypatch.setattr(r, "INHERITED_PARAMETER_SOURCES", {})
    assert not r._valid_inherited_keys(keys, formats)


def test_an_inherits_names_a_thing_of_a_type_the_operation_acts_on_by_members_under_it():
    good = {"member": "ThingTemplate", "type": "thing-template", "names": ["ThingTemplate.ThingTemplateId"],
            "members": ["ImageId", "SubnetId"]}
    assert r._valid_inherits(good, ["subnet", "thing-template"])
    assert not r._valid_inherits(good, ["subnet"])
    assert not r._valid_inherits({**good, "names": ["Other.ThingTemplateId"]}, ["thing-template"])
    assert not r._valid_inherits({**good, "members": ["SubnetId", "ImageId"]}, ["thing-template"])
    assert not r._valid_inherits({**good, "members": ["ImageId"]}, ["thing-template"])
    assert not r._valid_inherits({**good, "members": ["ImageId", "ThingTemplate"]}, ["thing-template"])
    assert not r._valid_inherits({**good, "extra": 1}, ["thing-template"])
    # A malformed entry is reported as invalid, not raised while the entries are sorted or counted.
    for malformed in ({**good, "members": [{"x": 1}, "ImageId"]}, {**good, "names": [{"x": 1}]},
                      {**good, "type": {"x": 1}}):
        assert not r._valid_inherits(malformed, ["thing-template"])
    assert not r._valid_inherited_keys({"ec2": {"launch-template": {"ec2:LaunchTemplate": {
        "value": "arn", "types": [{"x": 1}]}}}}, {"ec2": {"launch-template": "arn"}})


def test_the_resources_a_launch_takes_from_a_thing_are_checked_as_the_action_its_row_names(monkeypatch, tmp_path):
    # The Service Authorization Reference's CreateFleet: "To specify resource-level permissions for resources specified
    # in a launch template, you must include the resources in the RunInstances action statement".
    rows = tmp_path / "keys.json"
    rows.write_text(json.dumps({"keys": [], "actions": [
        {"action": "CreateThingFleet", "thing": "thing template", "checkedAs": "RunThing", "row": "..."}]}),
        encoding="utf-8")
    monkeypatch.setattr(r, "INHERITED_PARAMETER_SOURCES", {"svc": rows})
    documents = [{"Name": "svc", "Actions": [{"Name": "CreateThingFleet"}, {"Name": "RunThing"}],
                  "Operations": [{"Name": "CreateThingFleet",
                                  "AuthorizedActions": [{"Service": "svc", "Name": "CreateThingFleet"}]}]}]
    taker = {"action": "svc:RunThing", "types": ["subnet", "thing-template"], "inherits": {"type": "thing-template"}}
    fleet = {"action": "svc:CreateThingFleet", "types": ["fleet", "thing-template"]}
    operations = {"svc:CreateThingFleet": fleet, "svc:RunThing": taker}
    found = r.inherited_as(documents, operations)
    assert found == {"svc:CreateThingFleet": {"action": "svc:RunThing", "type": "thing-template"}}
    assert r._valid_inherited_as(found, operations)
    # None where the reference lists the action among the operation's own, which a rule reads instead; where it lists
    # no such action; where no operation checked as it takes a thing's parameters; or where the operation acts on no
    # thing of the type.
    listed = json.loads(json.dumps(documents))
    listed[0]["Operations"][0]["AuthorizedActions"].append({"Service": "svc", "Name": "RunThing"})
    assert r.inherited_as(listed, operations) == {}
    unlisted = json.loads(json.dumps(documents))
    unlisted[0]["Actions"] = [{"Name": "CreateThingFleet"}]
    assert r.inherited_as(unlisted, operations) == {}
    assert r.inherited_as(documents, {**operations, "svc:RunThing": {**taker, "inherits": {"type": "other"}}}) == {}
    assert r.inherited_as(documents, {**operations, "svc:CreateThingFleet": {**fleet, "types": ["fleet"]}}) == {}
    # Refused: an operation the file does not read, an action of another namespace, a type it does not act on, an
    # action taking no such thing's parameters, an ungranted namespace, and malformed entries.
    assert not r._valid_inherited_as({"svc:Other": found["svc:CreateThingFleet"]}, operations)
    for bad in ({"action": "other:RunThing", "type": "thing-template"}, {"action": "svc:RunThing", "type": "fleet"},
                {"action": "svc:CreateThingFleet", "type": "thing-template"}, {"action": {"x": 1}, "type": "x"},
                {"action": "svc:RunThing", "type": "thing-template", "extra": 1}):
        assert not r._valid_inherited_as({"svc:CreateThingFleet": bad}, operations)
    assert not r._valid_inherited_as(found, {**operations, "svc:RunThing": "x"})
    monkeypatch.setattr(r, "INHERITED_PARAMETER_SOURCES", {})
    assert not r._valid_inherited_as(found, operations)
    assert r.inherited_as(documents, operations) == {}


def test_a_launch_is_checked_as_the_action_its_row_names_on_what_it_uses_that_the_source_lists(monkeypatch, tmp_path):
    # The Auto Scaling guide: "the resources specified in a launch template: AMIs, instance types, volumes, key pairs,
    # network interfaces, and security groups".
    rows = tmp_path / "keys.json"
    rows.write_text(json.dumps({"keys": [], "actions": [
        {"action": "CreateThingFleet", "thing": "thing template", "checkedAs": "RunThing", "row": "..."}],
        "specified": [{"thing": "thing template", "resources": ["AMIs", "volumes", "network interfaces"],
                       "row": "..."},
                      {"thing": "other template", "resources": ["subnets"], "row": "..."}]}), encoding="utf-8")
    monkeypatch.setattr(r, "INHERITED_PARAMETER_SOURCES", {"svc": rows})
    documents = [{"Name": "svc", "Actions": [{"Name": "CreateThingFleet"}, {"Name": "RunThing"}],
                  "Operations": [{"Name": "CreateThingFleet",
                                  "AuthorizedActions": [{"Service": "svc", "Name": "CreateThingFleet"}]}]}]
    taker = {"action": "svc:RunThing", "types": ["image", "network-interface", "subnet", "thing-template", "volume"],
             "inherits": {"type": "thing-template"},
             "resources": [{"type": "image", "fill": {"ImageId": "ImageId"}},
                           {"type": "image", "fill": {}, "used": True},
                           {"type": "volume", "fill": {}, "used": True},
                           {"type": "subnet", "fill": {}, "used": True},
                           {"type": "network-interface", "fill": {}, "used": True}]}
    fleet = {"action": "svc:CreateThingFleet", "types": ["fleet", "thing-template"]}
    operations = {"svc:CreateThingFleet": fleet, "svc:RunThing": taker}
    found = r.inherited_as(documents, operations)
    # A used type the source lists, by its name with spaces and an "s": not the image ("AMIs"), nor the subnet another
    # thing's list names.
    assert found == {"svc:CreateThingFleet": {"action": "svc:RunThing", "type": "thing-template",
                                              "uses": ["network-interface", "volume"]}}
    assert r._valid_inherited_as(found, operations)
    for bad in (["volume", "network-interface"], ["volume", "volume"], ["fleet"], [], "volume"):
        assert not r._valid_inherited_as({"svc:CreateThingFleet": {**found["svc:CreateThingFleet"], "uses": bad}},
                                         operations)


def _fleet_model(documentation: str) -> dict:
    """A model whose CreateThingFleet holds a list of configs, each naming a thing template and a list of overrides
    documented `documentation`, each an override's subnet, image and placement."""
    shapes = {"String": {"type": "string"}, "Strings": {"type": "list", "member": {"shape": "String"}},
              "Spec": {"type": "structure", "members": {"ThingTemplateId": {"shape": "String"},
                                                        "Version": {"shape": "String"}}},
              "Placement": {"type": "structure", "members": {"GroupName": {"shape": "String"}}},
              "Override": {"type": "structure", "members": {"SubnetId": {"shape": "String"},
                                                            "ImageId": {"shape": "String"},
                                                            "Placement": {"shape": "Placement"},
                                                            "Zones": {"shape": "Strings"}}},
              "Overrides": {"type": "list", "member": {"shape": "Override"}},
              "Config": {"type": "structure", "members": {"ThingTemplateSpecification": {"shape": "Spec"},
                                                          "Overrides": {"shape": "Overrides",
                                                                        "documentation": documentation}}},
              "Configs": {"type": "list", "member": {"shape": "Config"}},
              "CreateThingFleetIn": {"type": "structure", "members": {"ThingTemplateConfigs": {"shape": "Configs"},
                                                                      "Type": {"shape": "String"}}}}
    return {"metadata": {"apiVersion": "2016-11-15", "protocol": "ec2"}, "shapes": shapes,
            "operations": {"CreateThingFleet": {"input": {"shape": "CreateThingFleetIn"}}}}


OVERRIDING_DOC = "<p>Any parameters that you specify override the same parameters in the thing template.</p>"


def test_each_override_of_a_list_overriding_a_things_parameters_is_read_with_its_things_selector():
    # CreateFleet's `LaunchTemplateConfigs[].Overrides`: "Any parameters that you specify override the same parameters
    # in the launch template." Each config's template selector and each override's fields, and the fields of an
    # override's structures, are members the request names resources by; a list inside an override is not.
    found = r.documented_members({"svc": _fleet_model(OVERRIDING_DOC)}, "CreateThingFleet")
    assert {path: fact["path"] for path, fact in found.items() if fact["nested"]} == {
        "ThingTemplateConfigs[].ThingTemplateSpecification.ThingTemplateId":
            "ThingTemplateConfigs[].ThingTemplateSpecification.ThingTemplateId",
        "ThingTemplateConfigs[].ThingTemplateSpecification.Version":
            "ThingTemplateConfigs[].ThingTemplateSpecification.Version",
        "ThingTemplateConfigs[].Overrides[].SubnetId": "ThingTemplateConfigs[].Overrides[].SubnetId",
        "ThingTemplateConfigs[].Overrides[].ImageId": "ThingTemplateConfigs[].Overrides[].ImageId",
        "ThingTemplateConfigs[].Overrides[].Placement.GroupName":
            "ThingTemplateConfigs[].Overrides[].Placement.GroupName"}
    for path in found:
        assert r.FILL_PATH_RE.match(path), path
    # A list of structures whose structures override no thing's parameters is read as before: not at all.
    assert not [path for path, fact in r.documented_members({"svc": _fleet_model("<p>The overrides.</p>")},
                                                            "CreateThingFleet").items() if fact["nested"]]


def test_the_vendored_table_reads_each_fleet_configs_template_and_overrides():
    table = json.loads(r.OUTPUT.read_text(encoding="utf-8"))
    rows = {(row["type"], tuple(row["fill"].values())) for row in
            table["operations"]["ec2:CreateFleet"]["resources"] if "fill" in row and row["fill"]}
    assert rows == {("launch-template", ("LaunchTemplateConfigs[].LaunchTemplateSpecification.LaunchTemplateId",)),
                    ("image", ("LaunchTemplateConfigs[].Overrides[].ImageId",)),
                    ("subnet", ("LaunchTemplateConfigs[].Overrides[].SubnetId",)),
                    ("placement-group", ("LaunchTemplateConfigs[].Overrides[].Placement.GroupName",)),
                    ("capacity-reservation", ("ReservedCapacityOptions.CapacityReservationTarget"
                                              ".CapacityReservationIds[]",))}
    assert {"type": "fleet", "fill": {}, "made": True, "apis": ["ec2/2016-11-15"]} in \
        table["operations"]["ec2:CreateFleet"]["resources"]
    # ModifyFleet's list is sent under another wire name, as botocore gives it.
    assert table["operations"]["ec2:ModifyFleet"]["ec2Query"]["LaunchTemplateConfigs[].Overrides[].SubnetId"] == \
        "LaunchTemplateConfig.Overrides.SubnetId"


def _spot_fleet_model(documentation: str) -> dict:
    """A model whose RequestThingFleet holds, inside its config, the thing template configs of `_fleet_model` and a
    list of thing specifications documented `documentation`, each an image, a placement and security groups."""
    model = _fleet_model(OVERRIDING_DOC)
    shapes = model["shapes"]
    shapes["Group"] = {"type": "structure", "members": {"GroupId": {"shape": "String"}}}
    shapes["Groups"] = {"type": "list", "member": {"shape": "Group"}}
    shapes["ThingSpec"] = {"type": "structure", "members": {"ImageId": {"shape": "String"},
                                                            "Placement": {"shape": "Placement"},
                                                            "SecurityGroups": {"shape": "Groups"},
                                                            "Zones": {"shape": "Strings"}}}
    shapes["ThingSpecs"] = {"type": "list", "member": {"shape": "ThingSpec"}}
    shapes["FleetConfig"] = {"type": "structure", "members": {
        "ThingTemplateConfigs": {"shape": "Configs"},
        "ThingSpecifications": {"shape": "ThingSpecs", "documentation": documentation}}}
    shapes["RequestThingFleetIn"] = {"type": "structure", "members": {"FleetConfig": {"shape": "FleetConfig"}}}
    model["operations"]["RequestThingFleet"] = {"input": {"shape": "RequestThingFleetIn"}}
    return model


INSTEAD_OF_LAUNCHES_DOC = ("<p>The thing specifications. If you specify <code>ThingSpecifications</code>, you can't "
                           "specify <code>ThingTemplateConfigs</code>.</p>")


def test_a_list_given_instead_of_a_list_of_launches_is_read_as_launches_inside_a_structure_too():
    # RequestSpotFleet's `SpotFleetRequestConfig.LaunchSpecifications`, "If you specify LaunchSpecifications, you
    # can't specify LaunchTemplateConfigs", the list beside it whose overrides override a launch template's
    # parameters: each specification's fields, its structures' and each structure of its lists', are a launch's, and
    # so are the configs' and their overrides' inside the config. A list of strings inside a launch is not read.
    found = r.documented_members({"svc": _spot_fleet_model(INSTEAD_OF_LAUNCHES_DOC)}, "RequestThingFleet")
    configs, specs = "FleetConfig.ThingTemplateConfigs[].", "FleetConfig.ThingSpecifications[]."
    assert {path for path, fact in found.items() if fact["launch"]} == {
        configs + "ThingTemplateSpecification.ThingTemplateId", configs + "ThingTemplateSpecification.Version",
        configs + "Overrides[].SubnetId", configs + "Overrides[].ImageId", configs + "Overrides[].Placement.GroupName",
        specs + "ImageId", specs + "Placement.GroupName", specs + "SecurityGroups[].GroupId"}
    for path in found:
        assert r.FILL_PATH_RE.match(path), path
    # A list not documented as given instead of a list of launches is none.
    plain = r.documented_members({"svc": _spot_fleet_model("<p>The thing specifications.</p>")}, "RequestThingFleet")
    assert not [path for path in plain if path.startswith(specs)]
    assert {path for path, fact in plain.items() if fact["launch"]} == {
        path for path in found if path.startswith(configs)}


def test_a_member_may_pass_one_structure_before_a_list_of_structures():
    for good in ("Config.Specs[].ImageId", "Config.Specs[].Groups[].GroupId", "Config.Specs[].Placement.GroupName"):
        assert r.FILL_PATH_RE.match(good), good
    assert r.FIND_PATH_RE.match("Config.Configs[].Spec.Name") and r.WHEN_PATH_RE.match("Config.Configs[].Spec.Id")
    # No service finds a resource by a list of structures past two structures.
    assert not r.FIND_PATH_RE.match("A.B.Specs[].ImageId")
    # A list of strings in a structure, or in a structure inside one, names one resource for each: ImportInstance's
    # security groups, CreateFleet's reserved capacity. No service finds a resource by one.
    assert r.FILL_PATH_RE.match("Config.Names[]") and not r.FIND_PATH_RE.match("Config.Names[]")
    assert r.FILL_PATH_RE.match("Options.Target.Ids[]")


def test_a_member_filling_a_variable_or_holding_an_arn_is_one_at_any_depth():
    # IoT SiteWise's CreateComputationModel, Continuum's CreateEnvironment and Cloud Directory's BatchRead.
    for good in ("computationModelDataBinding{}.list[].assetProperty.assetId",
                 "configuration.codeConfiguration.sourceConfiguration.repositorySources[].integrationId",
                 "Operations[].GetLinkAttributes.TypedLinkSpecifier.TypedLinkFacet.SchemaArn", "A.B.Specs[].ImageId",
                 "A.B.C.Ids[]"):
        assert r.FILL_PATH_RE.match(good) and r.ARN_PATH_RE.match(good), good
    for bad in ("", ".A", "A.", "A..B", "Ids[][]", "Ids[", "A[]B", "Map{}[]", "1A"):
        assert not r.FILL_PATH_RE.match(bad), bad


def test_a_type_its_own_arn_member_names_is_not_filled_from_another_types_arn():
    # Cloud Directory's UpgradePublishedSchema.
    kinds = ["developmentSchema", "publishedSchema"]
    arns = [{"types": kinds, "arn": "DevelopmentSchemaArn"}, {"types": kinds, "arn": "PublishedSchemaArn"}]
    filled = {"type": "publishedSchema", "fill": {"SchemaName": "DevelopmentSchemaArn", "Version": "MinorVersion"},
              "arnOf": {"DevelopmentSchemaArn": "developmentSchema"}}
    assert r.without_named_by_own_arn([*arns, filled]) == arns
    # One the request makes, one no member gives the ARN of, one filled from no ARN, and one whose member takes a name
    # too (ECS's StopTask) are kept.
    task = [{"types": ["task"], "arn": "task"}, {"type": "task", "fill": {"ClusterName": "cluster", "TaskId": "task"},
                                                 "arnOf": {"cluster": "cluster"}}]
    for kept in (task, [*arns, {**filled, "made": True}], [arns[0], filled],
                 [*arns, {"type": "publishedSchema", "fill": {"SchemaName": "Name"}}]):
        assert r.without_named_by_own_arn(kept) == kept


def test_an_action_name_may_hold_a_hyphen_between_its_words():
    # VPC Lattice's AssociateViaAWSService-EventsAndStates.
    assert r.ACTION_NAME_RE.match("vpc-lattice:AssociateViaAWSService-EventsAndStates")
    for bad in ("svc:Get-", "svc:-Get", "svc:Get--It"):
        assert not r.ACTION_NAME_RE.match(bad), bad


def test_the_vendored_table_reads_each_spot_fleet_launch_specification_and_template_config():
    entry = json.loads(r.OUTPUT.read_text(encoding="utf-8"))["operations"]["ec2:RequestSpotFleet"]
    specs, configs = "SpotFleetRequestConfig.LaunchSpecifications[].", "SpotFleetRequestConfig.LaunchTemplateConfigs[]."
    rows = {(row["type"], tuple(row["fill"].values())) for row in entry["resources"] if row.get("fill")}
    # The key pair by its documentation, "The name of the key pair", as RunInstances' `KeyName`; a subnet from each
    # field of a launch named as its ARN's variable, `SubnetId`; the snapshot of each block device mapping's volume.
    assert rows == {("image", (specs + "ImageId",)), ("key-pair", (specs + "KeyName",)),
                    ("placement-group", (specs + "Placement.GroupName",)),
                    ("security-group", (specs + "SecurityGroups[].GroupId",)),
                    ("snapshot", (specs + "BlockDeviceMappings[].Ebs.SnapshotId",)),
                    ("subnet", (specs + "SubnetId",)), ("subnet", (specs + "NetworkInterfaces[].SubnetId",)),
                    ("subnet", (configs + "Overrides[].SubnetId",)),
                    ("launch-template", (configs + "LaunchTemplateSpecification.LaunchTemplateId",))}
    assert {"type": "launch-template", "fill": {}, "find": [configs + "LaunchTemplateSpecification.LaunchTemplateName"],
            "when": {configs + "LaunchTemplateSpecification.LaunchTemplateId": [None]},
            "apis": ["ec2/2016-11-15"]} in entry["resources"]
    # Sent under the names botocore gives: a specification's security groups as `GroupSet`.
    assert entry["ec2Query"][specs + "SecurityGroups[].GroupId"] == \
        "SpotFleetRequestConfig.LaunchSpecifications.GroupSet.GroupId"


def test_the_vendored_table_has_run_instances_take_the_parameters_of_its_launch_template():
    table = json.loads(r.OUTPUT.read_text(encoding="utf-8"))
    inherits = table["operations"]["ec2:RunInstances"]["inherits"]
    assert inherits["member"] == "LaunchTemplate" and inherits["type"] == "launch-template"
    assert inherits["names"] == ["LaunchTemplate.LaunchTemplateId", "LaunchTemplate.LaunchTemplateName",
                                 "LaunchTemplate.Version"]
    assert {"ImageId", "KeyName", "NetworkInterfaces", "SecurityGroupIds"} <= set(inherits["members"])
    # A template gives its subnet in its network interfaces, so a launch's SubnetId is its own.
    assert not {"LaunchTemplate", "MinCount", "MaxCount", "DryRun", "SubnetId"} & set(inherits["members"])
    keys = table["inheritedKeys"]["ec2"]["launch-template"]
    assert {key: spec["value"] for key, spec in keys.items()} == {"ec2:IsLaunchTemplateResource": "specified",
                                                                  "ec2:LaunchTemplate": "arn"}
    assert {"launch-template", "security-group", "subnet"} <= set(keys["ec2:LaunchTemplate"]["types"])


STAGES = {"Stages": "arn:${Partition}:svc:${Region}::/apis/${ApiId}/stages",
          "Stage": "arn:${Partition}:svc:${Region}::/apis/${ApiId}/stages/${StageName}",
          "Stages (REST API resources)": "arn:${Partition}:svc:${Region}::/restapis/${ApiId}/stages",
          "Stage (REST API resources)": "arn:${Partition}:svc:${Region}::/restapis/${ApiId}/stages/${StageName}"}


def test_a_create_named_after_a_type_and_its_collection_makes_the_type():
    # API Gateway's CreateStage acts on the API's `Stages` and makes a `Stage`.
    assert r.made_kinds("CreateStage", STAGES) == ["Stage"]
    assert r.made_kinds("CreateStages", STAGES) == ["Stages"]


def test_a_routed_create_makes_its_own_api_s_form_of_what_it_names_filled_as_each_client_reads_it():
    # API Gateway's v1 CreateStage names its REST API in `restApiId` and its stage in `stageName`, and acts on the
    # REST API's stages; v2's names the HTTP API in `ApiId` and the stage in `StageName`, on the HTTP API's stages.
    v1 = model({"CreateStage": {"restApiId": "String", "stageName": "String"}}, protocol="rest-json")
    v2 = model({"CreateStage": {"ApiId": "String", "StageName": "String"}}, protocol="rest-json")
    v1["metadata"]["apiVersion"], v2["metadata"]["apiVersion"] = "2015-07-09", "2018-11-29"
    routed = [{"type": "Stages (REST API resources)", "fill": {"ApiId": "restApiId"}},
              {"type": "Stages", "fill": {"ApiId": "ApiId"}}]
    assert r.routed_makes("svc:CreateStage", [], routed, STAGES, {"svc": v1, "svcv2": v2}, None) == [
        {"type": "Stage (REST API resources)", "fill": {"ApiId": "restApiId", "StageName": "stageName"},
         "apis": ["rest-json/2015-07-09"]},
        {"type": "Stage", "fill": {"ApiId": "ApiId", "StageName": "StageName"}, "apis": ["rest-json/2018-11-29"]}]
    # A route of no heading makes the plain form, read for each client that has its members.
    assert r.routed_makes("svc:CreateStage", [], routed[1:], STAGES, {"svc": v1, "svcv2": v2}, None) == [
        {"type": "Stage", "fill": {"ApiId": "ApiId", "StageName": "StageName"}, "apis": ["rest-json/2018-11-29"]}]



GUIDE_TABLE = {"qualifiedResources": [
    {"row": "Invoke (Permission: svc:InvokeFunction) Function version Function alias N/A",
     "operations": [{"operation": "Invoke", "action": "svc:InvokeFunction"}, {"operation": "ListAliases"},
                    {"operation": "GetUrl"}],
     "resources": ["Function version", "Function alias"]},
    {"row": "UpdateFunctionConfiguration N/A svc:CodeSigningConfigArn",
     "operations": [{"operation": "GetConfig"}], "resources": []}]}
FUNCTION_ROW = {"type": "function", "fill": {"FunctionName": "FunctionName"}, "partialArn": True,
                "apis": ["rest-json/2015-03-31"]}


def test_an_action_the_guide_restricts_to_a_version_or_alias_is_checked_on_the_one_its_qualifier_names():
    members = {"FunctionName": "FunctionName", "Qualifier": "Qualifier"}
    assert r.qualified_resources("svc:Invoke", "svc:InvokeFunction", [FUNCTION_ROW], GUIDE_TABLE, QUALIFIED_FORMATS,
                                 members, {"svc": _qualified_model()}) == [
        {"type": "function", "fill": {"FunctionName": "FunctionName"}, "partialArn": True,
         "when": {"Qualifier": [None]}, "apis": ["rest-json/2015-03-31"]},
        *({"type": kind, "fill": {"FunctionName": "FunctionName", variable: "Qualifier"},
           "arnOf": {"FunctionName": "function"}, "partialArn": True, "unless": {"Qualifier": [None]},
           "apis": ["rest-json/2015-03-31"]}
          for kind, variable in (("function alias", "Alias"), ("function version", "Version")))]


def test_an_action_the_guide_does_not_restrict_or_no_member_naming_its_qualifier_keeps_its_reading():
    models = {"svc": _qualified_model()}
    members = {"FunctionName": "FunctionName", "Qualifier": "Qualifier"}
    # A row of no version or alias, and an action of no row.
    for operation, action in (("svc:GetConfig", "svc:GetConfig"), ("svc:Publish", "svc:Publish")):
        assert r._qualified_kinds(operation, action, GUIDE_TABLE) == set(), operation
        assert r.qualified_resources(operation, action, [FUNCTION_ROW], GUIDE_TABLE, QUALIFIED_FORMATS, members,
                                     models) == [FUNCTION_ROW]
    # A member botocore documents as a filter names no version or alias of the request's function.
    assert r.qualified_resources("svc:ListAliases", "svc:ListAliases", [FUNCTION_ROW], GUIDE_TABLE, QUALIFIED_FORMATS,
                                 {"FunctionName": "FunctionName", "FunctionVersion": "FunctionVersion"},
                                 models) == [FUNCTION_ROW]


def test_a_row_is_matched_by_the_operation_it_lists_or_by_the_permission_it_names():
    members = {"FunctionName": "FunctionName", "Qualifier": "Qualifier"}
    models = {"svc": _qualified_model()}
    invoke = r.qualified_resources("svc:Invoke", "svc:InvokeFunction", [FUNCTION_ROW], GUIDE_TABLE, QUALIFIED_FORMATS,
                                   members, models)
    # An operation the row lists without a permission, checked as an action of another name (as GetLayerVersionByArn
    # is checked as lambda:GetLayerVersion), and one the row does not list, checked as the permission it names (as
    # InvokeWithResponseStream is checked as Invoke's lambda:InvokeFunction).
    for operation, action in (("svc:GetUrl", "svc:GetUrlConfig"), ("svc:InvokeStream", "svc:InvokeFunction")):
        assert r.qualified_resources(operation, action, [FUNCTION_ROW], GUIDE_TABLE, QUALIFIED_FORMATS, members,
                                     models) == invoke, operation
    # An action of the name of an operation a row lists, but names no permission for, matches no row the operation
    # is not in.
    assert r._qualified_kinds("svc:Publish", "svc:GetUrl", GUIDE_TABLE) == set()


def test_a_row_naming_no_permission_matches_no_action():
    # A document entry of no action (`validate` reports it) is checked as nothing a row names.
    assert r._qualified_kinds("svc:Publish", None, GUIDE_TABLE) == set()


@pytest.mark.parametrize("resources, message", [
    ([], "beside 0 unconditioned rows of the ['function']"),
    ([FUNCTION_ROW, FUNCTION_ROW], "beside 2 unconditioned rows"),
    ([{**FUNCTION_ROW, "when": {"Qualifier": [None]}}], "beside 0 unconditioned rows"),
])
def test_a_qualified_reading_beside_no_single_row_of_the_function_is_refused(resources, message):
    with pytest.raises(ValueError, match=re.escape(message)):
        r.qualified_resources("svc:Invoke", "svc:InvokeFunction", resources, GUIDE_TABLE, QUALIFIED_FORMATS,
                              {"FunctionName": "FunctionName", "Qualifier": "Qualifier"}, {"svc": _qualified_model()})


def test_the_vendored_lambda_guide_restricts_invoke_to_its_version_and_alias():
    for operation in ("lambda:Invoke", "lambda:InvokeWithResponseStream"):
        assert r._qualified_kinds(operation, "lambda:InvokeFunction") == {"function version", "function alias"}
    assert r._qualified_kinds("lambda:GetFunctionUrlConfig", "lambda:GetFunctionUrlConfig") == {"function alias"}
    assert r._qualified_kinds("lambda:GetFunction", "lambda:GetFunction") == set()
    assert r._qualified_kinds("kms:Decrypt", "kms:Decrypt") == set()


def test_the_members_the_guide_names_a_version_or_alias_by_are_the_ones_botocore_reads_them_from():
    members = {"FunctionName": "FunctionName", "Qualifier": "Qualifier"}
    models = {"svc": _qualified_model()}
    said = {**GUIDE_TABLE, "qualifiedBy": {"named": "FunctionName", "qualifier": "Qualifier"}}
    assert (r.qualified_resources("svc:Invoke", "svc:InvokeFunction", [FUNCTION_ROW], said, QUALIFIED_FORMATS, members,
                                  models)
            == r.qualified_resources("svc:Invoke", "svc:InvokeFunction", [FUNCTION_ROW], GUIDE_TABLE,
                                     QUALIFIED_FORMATS, members, models))
    with pytest.raises(ValueError, match=re.escape("the vendored guide by FunctionName or Version")):
        r.qualified_resources("svc:Invoke", "svc:InvokeFunction", [FUNCTION_ROW],
                              {**said, "qualifiedBy": {"named": "FunctionName", "qualifier": "Version"}},
                              QUALIFIED_FORMATS, members, models)


def test_an_action_the_guide_authorizes_on_the_request_s_function_is_read_by_the_member_the_guide_names():
    # ListDurableExecutionJobs' `Qualifier`, "Return only the jobs that you started for this function version", opens
    # with no version or alias, so botocore's documentation names nothing; the guide authorizes the action "against the
    # function ARN from the request" and its `qualifiedBy` names the member.
    jobs = model({"ListJobs": {"FunctionName": "FunctionName", "Qualifier": "String"},
                  "GetJob": {"FunctionName": "FunctionName", "JobId": "String"}})
    jobs["shapes"]["FunctionName"] = _qualified_model()["shapes"]["FunctionName"]
    jobs["shapes"]["ListJobsIn"]["members"]["Qualifier"]["documentation"] = (
        "<p>Return only the jobs that you started for this function version.</p>")
    table = {"qualifiedResources": [{"row": "ListJobs GetJob Function version N/A",
                                     "operations": [{"operation": "ListJobs"}, {"operation": "GetJob"}],
                                     "resources": ["Function version"]}]}
    by = {**table, "qualifiedBy": {"named": "FunctionName", "qualifier": "Qualifier"}}
    said = {**by, "requestFunctionArn": [{"actions": ["svc:ListJobs", "svc:GetJob"]}]}
    members = {"FunctionName": "FunctionName", "Qualifier": "Qualifier"}
    # Without the statement, the guide's member is no reading of an action's: botocore's documentation decides.
    for source in (table, by):
        assert r.qualified_resources("svc:ListJobs", "svc:ListJobs", [FUNCTION_ROW], source, QUALIFIED_FORMATS,
                                     members, {"svc": jobs}) == [FUNCTION_ROW]
    assert r.qualified_resources("svc:ListJobs", "svc:ListJobs", [FUNCTION_ROW], said, QUALIFIED_FORMATS, members,
                                 {"svc": jobs}) == [
        {**FUNCTION_ROW, "when": {"Qualifier": [None]}},
        {"type": "function version", "fill": {"FunctionName": "FunctionName", "Version": "Qualifier"},
         "arnOf": {"FunctionName": "function"}, "partialArn": True, "unless": {"Qualifier": [None]},
         "apis": ["rest-json/2015-03-31"]}]
    # A request without the member the guide names keeps its reading.
    assert r.qualified_resources("svc:GetJob", "svc:GetJob", [FUNCTION_ROW], said, QUALIFIED_FORMATS,
                                 {"FunctionName": "FunctionName", "JobId": "JobId"}, {"svc": jobs}) == [FUNCTION_ROW]


def test_a_version_or_alias_the_guide_names_by_one_member_or_another_is_checked_without_a_qualifier_past_it(
        tmp_path, monkeypatch):
    # The Lambda guide: "a version ARN or alias ARN in the GetFunction FunctionName parameter, or by setting a value in
    # the GetFunction Qualifier parameter". An action acting on both keeps the function itself as given.
    formats = {"lambda": {kind: arn.replace(":svc:", ":lambda:") for kind, arn in QUALIFIED_FORMATS.items()}}
    operations = {"lambda:Invoke": {"types": ["function", "function alias", "function version"], "resources": []}}
    assert r.unqualified_types(formats, operations, {}, tmp_path) == {"lambda": ["function alias", "function version"]}
    # A guide that does not say it checks each as given.
    source = r.load_permission_source("lambda")
    monkeypatch.setattr(r, "load_permission_source",
                        lambda namespace: {key: value for key, value in source.items() if key != "qualifiedBy"})
    assert r.unqualified_types(formats, operations, {}, tmp_path) == {}


def test_a_guide_row_listing_a_type_that_is_no_version_or_alias_is_refused(tmp_path, monkeypatch):
    # A bare "Function" row would make the function itself unqualified, cutting every qualified ARN a request gives.
    formats = {"lambda": {kind: arn.replace(":svc:", ":lambda:") for kind, arn in QUALIFIED_FORMATS.items()}}
    operations = {"lambda:Invoke": {"types": ["function", "function alias", "function version"], "resources": []}}
    source = r.load_permission_source("lambda")
    rows = source["qualifiedResources"] + [{"row": "Invoke Function N/A", "operations": [], "resources": ["Function"]}]
    monkeypatch.setattr(r, "load_permission_source", lambda namespace: {**source, "qualifiedResources": rows})
    with pytest.raises(ValueError, match=re.escape("lists ['function'] as a version or alias")):
        r.unqualified_types(formats, operations, {}, tmp_path)


def test_the_operations_the_lambda_guide_restricts_to_a_version_or_alias_are_checked_on_it():
    # A botocore rewording that stops `with_qualifier` reading a Qualifier would drop an operation's rows silently.
    document = json.loads(r.OUTPUT.read_text(encoding="utf-8"))
    qualified = sorted(operation for operation, entry in document["operations"].items()
                       if operation.startswith("lambda:") and any(resource.get("unless") == {"Qualifier": [None]}
                                                                  for resource in entry["resources"])
                       and not operation.split(":", 1)[1].startswith(("GetProvisioned", "PutProvisioned",
                                                                      "DeleteProvisioned")))
    assert qualified == ["lambda:AddPermission", "lambda:CreateFunctionUrlConfig", "lambda:DeleteFunctionUrlConfig",
                         "lambda:GetFunctionUrlConfig", "lambda:Invoke", "lambda:InvokeWithResponseStream",
                         "lambda:ListDurableExecutionJobs", "lambda:ListDurableExecutionsByFunction",
                         "lambda:RemovePermission",
                         "lambda:StopDurableExecutionsByFunction", "lambda:UpdateFunctionUrlConfig"]


DATASET_FORMATS = {"cloudwatch": {"dataset": "arn:${Partition}:cloudwatch:${Region}:${Account}:dataset/${DatasetId}",
                                  "alarm": "arn:${Partition}:cloudwatch:${Region}:${Account}:alarm:${AlarmName}"}}
DATASET_ACTED = {"cloudwatch:PutMetricData": ["dataset"], "cloudwatch:GetMetricData": ["dataset"],
                 "cloudwatch:ListMetrics": ["dataset"]}
# The operations botocore models.
DATASET_MODELED = {"cloudwatch:PutMetricData", "cloudwatch:GetMetricData"}
# The PromQL operations, by the action the authorized-actions file checks each as.
DATASET_CHECKED = {"cloudwatch:QueryMetrics": "cloudwatch:GetMetricData",
                   "cloudwatch:GetSeries": "cloudwatch:ListMetrics"}
# The file fetch_cloudwatch_dataset_events.py vendors, as far as the reader reads it.
DATASET_SOURCE = {
    "events": [{"event": "GetMetricData", "resourceType": "AWS::CloudWatch::Metric"},
               {"event": "PutMetricData", "resourceType": "AWS::CloudWatch::Metric"},
               {"event": "PutMetricData", "sent": "metrics", "through": "OTLP endpoint",
                "resourceType": "AWS::CloudWatch::Dataset"},
               {"event": "QueryMetrics", "resourceType": "AWS::CloudWatch::Dataset"},
               {"event": "GetSeries", "resourceType": "AWS::CloudWatch::Dataset"},
               {"event": "PutOtelProfiles", "sent": "profile data", "through": "OTLP endpoint",
                "resourceType": "AWS::CloudWatch::Dataset"}],
    "example": {"resources": [{"type": "AWS::CloudWatch::Dataset",
                               "ARN": "arn:aws:cloudwatch:us-east-1:111122223333:dataset/default"}]},
    "dataset": {"id": "default", "arnFormat": "arn:{partition}:cloudwatch:{region}:{account-id}:dataset/default"},
    "endpoint": {"path": "/v1/metrics", "sent": "metrics", "action": "cloudwatch:PutMetricData"},
}
DEFAULT_DATASET = {"type": "dataset", "fill": {}, "fixed": {"DatasetId": "default"}}


def dataset_operations(source: dict = DATASET_SOURCE, formats: dict = DATASET_FORMATS) -> dict:
    return r.dataset_operations(formats, DATASET_ACTED, DATASET_MODELED, DATASET_CHECKED, source)


def test_an_event_the_guide_logs_on_a_dataset_is_checked_on_the_one_dataset_and_one_sent_to_the_otlp_endpoint_there():
    assert dataset_operations() == {
        # Read only for a request of the OTLP endpoint's path: the classic PutMetricData, logged on a Metric, is not.
        "cloudwatch:PutMetricData": {"action": "cloudwatch:PutMetricData", "types": ["dataset"],
                                     "resources": [{**DEFAULT_DATASET, "route": "/v1/metrics"}]},
        "cloudwatch:QueryMetrics": {"action": "cloudwatch:GetMetricData", "types": ["dataset"],
                                    "resources": [DEFAULT_DATASET]},
        "cloudwatch:GetSeries": {"action": "cloudwatch:ListMetrics", "types": ["dataset"],
                                 "resources": [DEFAULT_DATASET]}}
    # Read after the rows botocore gives the operation, where it models it.
    classic = {"action": "cloudwatch:PutMetricData", "types": ["dataset"], "resources": [{"type": "dataset",
                                                                                          "fill": {"DatasetId": "Id"}}]}
    assert r.with_routed(classic, dataset_operations()["cloudwatch:PutMetricData"])["resources"] == [
        {"type": "dataset", "fill": {"DatasetId": "Id"}}, {**DEFAULT_DATASET, "route": "/v1/metrics"}]
    # The classic GetMetricData, logged on a Metric, and the profile ingestion, which no table serves, are left.
    assert r.dataset_event_operations(DATASET_SOURCE) == {"cloudwatch:PutMetricData", "cloudwatch:QueryMetrics",
                                                          "cloudwatch:GetSeries", "cloudwatch:PutOtelProfiles"}


def test_a_dataset_the_guide_does_not_give_one_way_fails_the_generation():
    with pytest.raises(ValueError, match="not one variable of its own"):
        dataset_operations(formats={"cloudwatch": {"dataset": "arn:${Partition}:cloudwatch:${Region}:${Account}:"
                                                              "dataset/${Owner}/${DatasetId}"}})
    with pytest.raises(ValueError, match="do not agree"):
        dataset_operations({**DATASET_SOURCE, "example": {"resources": [
            {"type": "AWS::CloudWatch::Dataset", "ARN": "arn:aws:cloudwatch:us-east-1:111122223333:dataset/main"}]}})
    with pytest.raises(ValueError, match="do not agree"):
        dataset_operations({**DATASET_SOURCE, "dataset": {
            "id": "main", "arnFormat": "arn:{partition}:cloudwatch:{region}:{account-id}:dataset/main"}})
    with pytest.raises(ValueError, match="which is not the endpoint it gives sending metrics"):
        dataset_operations({**DATASET_SOURCE, "events": [{"event": "QueryMetrics", "sent": "queries",
                                                          "through": "OTLP endpoint",
                                                          "resourceType": "AWS::CloudWatch::Dataset"}]})


def test_verify_reads_the_operations_the_guide_logs_on_a_dataset_as_the_reference_gives_their_actions_now():
    listed = {"cloudwatch:PutMetricData": {"action": "cloudwatch:PutMetricData", "types": ["dataset"],
                                           "clients": ["cloudwatch"]}}
    upstream = r.with_dataset_operations(listed, dataset_operations())
    # QueryMetrics and GetSeries, which the reference lists under no name of their own, as the actions they are checked
    # as; PutMetricData, which it lists, as it lists it.
    assert upstream == {**listed,
                        "cloudwatch:QueryMetrics": {"action": "cloudwatch:GetMetricData", "types": ["dataset"],
                                                    "clients": []},
                        "cloudwatch:GetSeries": {"action": "cloudwatch:ListMetrics", "types": ["dataset"],
                                                 "clients": []}}
    vendored = {"namespaces": {"cloudwatch": ["cloudwatch"]}, "arnFormats": {},
                "operations": {operation: {"action": entry["action"], "types": entry["types"]}
                               for operation, entry in upstream.items()}}
    assert r.verify_against(vendored, upstream, {}) == ([], [])
    # An action the reference no longer gives a Dataset leaves its operation out, which the verify reports.
    dropped = r.dataset_operations(DATASET_FORMATS, {**DATASET_ACTED, "cloudwatch:ListMetrics": []}, DATASET_MODELED,
                                   DATASET_CHECKED, DATASET_SOURCE)
    assert r.verify_against(vendored, r.with_dataset_operations(listed, dropped), {})[0] == [
        "AWS no longer lists cloudwatch:GetSeries"]


def test_a_row_read_for_a_route_is_a_path_beside_a_fixed_resource():
    types, formats = {"dataset"}, DATASET_FORMATS["cloudwatch"]
    assert r._resource_problems("cloudwatch:PutMetricData", {**DEFAULT_DATASET, "route": "/v1/metrics"}, types,
                                formats) == []
    for bad in ({**DEFAULT_DATASET, "route": "v1/metrics"}, {**DEFAULT_DATASET, "route": ["/v1/metrics"]},
                {"type": "dataset", "fill": {"DatasetId": "Name"}, "route": "/v1/metrics"},
                {"type": "dataset", "fill": {}, "route": "/v1/metrics"}):
        assert r._resource_problems("cloudwatch:PutMetricData", bad, types, formats), bad


def test_a_variable_no_member_names_takes_each_value_the_guide_gives_beside_a_policy_on_its_arn(monkeypatch, tmp_path):
    source = tmp_path / "roles.json"
    formats = {"environment": "arn:${Partition}:svc:${Region}:${Account}:environment/${EnvironmentName}",
               "rbac-role": "arn:${Partition}:svc:${Region}:${Account}:role/${EnvironmentName}/${RoleName}"}
    entry = {"placeholder": "{role}", "values": ["Admin", "Viewer"], "actions": ["svc:Login"],
             "resource": "arn:aws:svc:us-east-1:111122223333:role/{your-environment}/{role}"}
    document = {"entries": [entry], "oneOrMore": "Amazon MWAA manages access to your environment by mapping your IAM "
                                                 "principals to one or more of Apache Airflow's default roles."}
    monkeypatch.setattr(r, "VALUE_SOURCES", {"svc": source})
    monkeypatch.setattr(r, "VALUE_FETCHERS", {"svc": r.fetch_mwaa_airflow_roles})
    monkeypatch.setattr(r, "read_resources", lambda operation, types, *_: [
        {"type": "environment", "fill": {"EnvironmentName": "Name"}}] if types == ["environment"] else [])

    def given(changed=None, action="svc:Login", operation="svc:Login"):
        source.write_text(json.dumps({**document, **(changed or {})}), encoding="utf-8")
        return r.with_one_of(operation, action, [], ["rbac-role"], formats, {})

    row = {"type": "rbac-role", "fill": {"EnvironmentName": "Name"}, "oneOf": {"RoleName": ["Admin", "Viewer"]}}
    assert given() == [row]
    # Two pages saying the same give one resource; another action, or a namespace with no source, none.
    assert given({"entries": [entry, dict(entry)]}) == [row]
    assert given(action="svc:Other") == []
    assert given(operation="other:Login") == []
    for changed, refusal in (({"oneOrMore": "A principal has a role."}, "no longer gives a caller one or more"),
                             ({"entries": [entry, {**entry, "values": ["Admin"]}]}, "not one resource"),
                             ({"entries": [{**entry, "resource": "arn:aws:svc:us-east-1:111122223333:other/{role}"}]},
                              "not one resource")):
        with pytest.raises(ValueError, match=refusal):
            given(changed)
    assert r._resource_problems("svc:Login", row, {"rbac-role"}, formats) == []
    for wrong in ({"RoleName": []}, {"RoleName": ["Admin", "Admin"]}, {"EnvironmentName": ["a"]}, {}):
        assert any("takes one of" in problem for problem in
                   r._resource_problems("svc:Login", {**row, "oneOf": wrong}, {"rbac-role"}, formats)), wrong


ACCESS_POINT_FORMATS = {"bucket": "arn:${Partition}:s3:::${BucketName}",
                        "object": "arn:${Partition}:s3:::${BucketName}/${ObjectName}",
                        "accesspoint": "arn:${Partition}:s3:${Region}:${Account}:accesspoint/${AccessPointName}",
                        "accesspointobject": "arn:${Partition}:s3:${Region}:${Account}:accesspoint/${AccessPointName}"
                                             "/object/${ObjectName}"}
ACCESS_POINT_OPERATIONS = {"s3:GetObject": {"types": ["accesspointobject", "object"]},
                           "s3:ListObjects": {"types": ["accesspoint", "bucket"]},
                           "s3:PutBucketPolicy": {"types": ["bucket"]},
                           "s3:GetBucketObjectLockConfiguration": {"types": ["bucket"]},
                           "s3:CreateAccessPoint": {"types": ["accesspoint"]}}
TAKES_AN_ACCESS_POINT = ("<p>When you use this action with an access point for general purpose buckets, you must provide "
                         "the alias of the access point in place of the bucket name or specify the access point ARN.</p>")


def access_point_vendored(**changed) -> dict:
    """What the S3 user guide's pages on access points say, as tools/aws/fetch_s3_access_points.py vendors them."""
    return {"_source": {"fetcher": "tools/aws/fetch_s3_access_points.py"},
            "permit": [{"through": "access point", "underlying": ["bucket", "Amazon FSx file system"]}],
            "formats": [{"things": "Access point ARNs", "format": "arn:aws:s3:{region}:{account-id}:accesspoint/{resource}"},
                        {"things": "ARNs for objects accessed through an access point",
                         "format": "arn:aws:s3:{region}:{account-id}:accesspoint/{access-point-name}/object/{resource}"}],
            "encodes": [{"encoded": ["the access point's AWS Region", "the AWS account ID of the access point's owner"]}],
            "keys": [{"key": "s3:DataAccessPointArn", "matches": "an access point ARN"},
                     {"key": "s3:DataAccessPointAccount", "matches": "the account ID of the owner of an access point"},
                     {"key": "s3:AccessPointNetworkOrigin", "matches": "the network origin, either Internet or VPC"}],
            "operations": [{"operation": "ListObjects", "column": "Access point attached to an S3 bucket",
                            "said": "Supported"},
                           {"operation": "ListObjects", "column": "Access point attached to an FSx for ONTAP or FSx "
                            "for OpenZFS volume", "said": "Supported"},
                           {"operation": "PutBucketPolicy", "column": "Access point attached to an S3 bucket",
                            "said": "Not supported"},
                           {"operation": "PutBucketPolicy", "column": "Access point attached to an FSx for ONTAP or "
                            "FSx for OpenZFS volume", "said": "Supported. For supported combinations, see its guide."},
                           {"operation": "Presign", "column": "Access point attached to an S3 bucket",
                            "said": "Supported"}],
            "resourceTags": [{"key": "aws:ResourceTag", "via": "access point ARN", "covers": "access point"}],
            **changed}


def access_point_model() -> dict:
    """An S3 model whose GetObject documents its Bucket as taking an access point, whose GetAccessPoint answers the
    network origin botocore documents by whether a VPC configuration is specified, and whose VPC configuration's VpcId
    confines the connections the access point allows."""
    shapes = {"String": {"type": "string"},
              "NetworkOrigin": {"type": "string", "enum": ["Internet", "VPC"]},
              "VpcConfiguration": {"type": "structure", "members": {"VpcId": {
                  "shape": "String", "documentation": "<p>If this field is specified, this access point will only "
                                                      "allow connections from the specified VPC ID.</p>"}}},
              "GetObjectIn": {"type": "structure", "members": {"Bucket": {"shape": "String",
                                                                         "documentation": TAKES_AN_ACCESS_POINT},
                                                              "Key": {"shape": "String"}}},
              "BucketIn": {"type": "structure", "members": {"Bucket": {"shape": "String"}}},
              "CreateAccessPointIn": {"type": "structure", "members": {
                  "Name": {"shape": "String"}, "VpcConfiguration": {"shape": "VpcConfiguration"}}},
              "GetAccessPointOut": {"type": "structure", "members": {
                  "NetworkOrigin": {"shape": "NetworkOrigin", "documentation":
                                    "<p>If <code>VpcConfiguration</code> is specified for this access point, then "
                                    "<code>NetworkOrigin</code> is <code>VPC</code>, and the access point doesn't "
                                    "allow access from the public internet. Otherwise, <code>NetworkOrigin</code> is "
                                    "<code>Internet</code>, and the access point allows access from the public "
                                    "internet.</p>"},
                  "VpcConfiguration": {"shape": "VpcConfiguration"}}}}
    operations = {"GetObject": {"input": {"shape": "GetObjectIn"}},
                  "ListObjects": {"input": {"shape": "BucketIn"}},
                  "PutBucketPolicy": {"input": {"shape": "BucketIn"}},
                  "CreateAccessPoint": {"input": {"shape": "CreateAccessPointIn"}},
                  "GetAccessPoint": {"input": {"shape": "BucketIn"}, "output": {"shape": "GetAccessPointOut"}}}
    return {"metadata": {"apiVersion": "2020-01-01", "protocol": "rest-xml"}, "operations": operations,
            "shapes": shapes}


def test_a_vendored_access_point_format_is_the_one_reference_type_it_fills():
    # The guide's {placeholder}s stand where the reference has a variable, its `aws` where it has ${Partition}.
    assert r.vendored_format_type("arn:aws:s3:{region}:{account-id}:accesspoint/{resource}",
                                  ACCESS_POINT_FORMATS) == ("accesspoint", {"region": "Region",
                                                                            "account-id": "Account",
                                                                            "resource": "AccessPointName"})
    with pytest.raises(ValueError, match="is the format of 0 types"):
        r.vendored_format_type("arn:aws:s3:{region}:{account-id}:job/{resource}", ACCESS_POINT_FORMATS)



def test_a_vendored_format_with_no_region_is_each_reference_type_it_fills():
    # A Multi-Region Access Point's ARN has no Region, which the reader matches empty where the reference has one.
    formats = {**ACCESS_POINT_FORMATS,
               "multiregionaccesspoint": "arn:${Partition}:s3::${Account}:accesspoint/${AccessPointAlias}"}
    assert r.vendored_format_types("arn:aws:s3::{account-id}:accesspoint/{MultiRegionAccessPoint_alias}",
                                   formats) == [
        ("accesspoint", {"account-id": "Account", "MultiRegionAccessPoint_alias": "AccessPointName"}),
        ("multiregionaccesspoint", {"account-id": "Account", "MultiRegionAccessPoint_alias": "AccessPointAlias"})]


MRAP_FORMATS = {**ACCESS_POINT_FORMATS,
                "multiregionaccesspoint": "arn:${Partition}:s3::${Account}:accesspoint/${AccessPointAlias}"}
MRAP_OPERATIONS = {"s3:GetObject": {"types": ["accesspointobject", "object"]},
                   "s3:ListObjectsV2": {"types": ["accesspoint", "bucket"]},
                   "s3:ListMultipartUploads": {"types": ["bucket"]},
                   "s3:CopyObject": {"types": ["accesspointobject", "object"]},
                   "s3:UploadPartCopy": {"types": ["accesspointobject", "object"]},
                   "s3:GetMultiRegionAccessPoint": {"types": ["multiregionaccesspoint"]}}
COPY_NOTE = ("supports copy operations using Multi-Region Access Points only as a destination when using the "
             "Multi-Region Access Point ARN.")
# What a request through an access point holds for each key (`access_points`).
POINT_KEYS = {"s3": {"keys": {"s3:AccessPointNetworkOrigin": {"member": "NetworkOrigin"},
                              "s3:DataAccessPointAccount": {"variable": "Account"},
                              "s3:DataAccessPointArn": {"arn": "accesspoint"}}}}


def multi_region_vendored(**changed) -> dict:
    """What the S3 user guide's pages on Multi-Region Access Points say, as
    tools/aws/fetch_s3_multi_region_access_points.py vendors them."""
    return {"_source": {"fetcher": "tools/aws/fetch_s3_multi_region_access_points.py"},
            "permit": [{"policies": ["The Multi-Region Access Point policy",
                                     "The underlying AWS Identity and Access Management (IAM) policy",
                                     "The underlying bucket policy (where the request is routed to)"]}],
            "routed": [{"sentence": "Amazon S3 evaluates only the bucket policy of the bucket that the Multi-Region "
                                    "Access Point routes the request to."}],
            "formats": [{"format": "arn:aws:s3::{account-id}:accesspoint/{MultiRegionAccessPoint_alias}"},
                        {"format": "arn:aws:s3::{account_id}:accesspoint/{MultiRegionAccessPoint_alias}/object/{key}"}],
            "conditions": [{"key": "s3:DataAccessPointArn",
                            "value": "arn:aws:s3::{111122223333}:accesspoint/{example-multi-region-access-point}"},
                           {"key": "s3:DataAccessPointAccount", "value": "{444455556666}"}],
            "operations": [{"operation": "GetObject"}, {"operation": "ListObjectsV2"},
                           {"operation": "ListMultipartUploads"}],
            "copy": [{"sentence": "Multi-Region Access Points " + COPY_NOTE}],
            "control": [{"operation": "GetMultiRegionAccessPoint"}],
            **changed}


def multi_region_access_points(tmp_path, monkeypatch, vendored=None, operations=None, points=None):
    """`multi_region_access_points` on the vendored pages and an S3 model whose CopyObject is documented to take one
    only as a destination, as botocore's is, and whose UploadPartCopy is not."""
    source = tmp_path / "s3-multi-region-access-points.json"
    source.write_text(json.dumps(multi_region_vendored() if vendored is None else vendored), encoding="utf-8")
    monkeypatch.setattr(r, "MULTI_REGION_ACCESS_POINT_SOURCES", {"s3": source})
    write_models(tmp_path, {"s3": {"metadata": {"protocol": "rest-xml"}, "shapes": {}, "operations": {
        "CopyObject": {"documentation": f"<p>Creates a copy. Amazon S3 {COPY_NOTE}</p>"},
        "UploadPartCopy": {"documentation": "<p>Uploads a part by copying data.</p>"}}}})
    return r.multi_region_access_points({"s3": MRAP_FORMATS}, MRAP_OPERATIONS if operations is None else operations,
                                        tmp_path, {"s3": ["s3"]}, POINT_KEYS if points is None else points)


def test_a_request_through_a_multi_region_access_point_is_checked_as_one_through_an_access_point(tmp_path,
                                                                                                monkeypatch):
    # Its ARN is an access point's with no Region, the type of the two it fills that the listed operations act on;
    # CopyObject is read from botocore's documentation of it, UploadPartCopy, documented otherwise, is not; the
    # bucket's is the underlying policy, the one whose bucket the request is routed to; and each key the examples
    # compare holds what it does through an access point.
    assert multi_region_access_points(tmp_path, monkeypatch) == {"s3": {
        "type": "accesspoint",
        "operations": {"s3:CopyObject": {"object": "accesspointobject"},
                       "s3:GetObject": {"object": "accesspointobject"},
                       "s3:ListMultipartUploads": {}, "s3:ListObjectsV2": {"bucket": "accesspoint"}},
        "copies": ["s3:CopyObject"],
        "underlying": "bucket",
        "keys": {"s3:DataAccessPointAccount": {"variable": "Account"},
                 "s3:DataAccessPointArn": {"arn": "accesspoint"}}}}


@pytest.mark.parametrize("changed, refusal", [
    ({"vendored": multi_region_vendored(operations=[{"operation": "SelectObjectContent"}])},
     "which the request resources table does not read"),
    ({"vendored": multi_region_vendored(control=[{"operation": "PutMultiRegionAccessPointPolicy"}])},
     "which the request resources table does not read"),
    ({"vendored": multi_region_vendored(formats=[{"format": "arn:aws:s3::{account-id}:job/{id}"}])},
     "is the format of"),
    ({"vendored": multi_region_vendored(routed=[{"sentence": "Amazon S3 evaluates only the object policy of the "
                                                             "object that the point routes the request to."}])},
     "not one"),
    ({"vendored": multi_region_vendored(conditions=[{"key": "s3:DataAccessPointArn", "value": "{111122223333}"}])},
     "no ARN of accesspoint the example fits"),
    ({"vendored": multi_region_vendored(conditions=[{"key": "s3:AccessPointNetworkOrigin", "value": "VPC"}])},
     "no ARN of accesspoint the example fits"),
    ({"points": {}}, "no ARN of accesspoint the example fits"),
])
def test_a_multi_region_access_point_page_read_no_way_or_several_is_refused(tmp_path, monkeypatch, changed, refusal):
    with pytest.raises(ValueError, match=refusal):
        multi_region_access_points(tmp_path, monkeypatch, **changed)

def test_a_request_through_an_access_point_is_checked_on_each_resource_and_its_access_point_form(tmp_path,
                                                                                                monkeypatch):
    source = tmp_path / "s3-access-points.json"
    source.write_text(json.dumps(access_point_vendored()), encoding="utf-8")
    monkeypatch.setattr(r, "ACCESS_POINT_SOURCES", {"s3": source})
    write_models(tmp_path, {"s3": access_point_model()})
    found = r.access_points({"s3": ACCESS_POINT_FORMATS}, ACCESS_POINT_OPERATIONS, tmp_path, {"s3": ["s3"]})
    # GetObject by its botocore member, ListObjects by its supported row; PutBucketPolicy's row says not supported
    # for a bucket, and an operation neither names is not served through one. Each thing that may underlie one, and
    # each column with the operations its cells say are supported (a note after "Supported" too), are kept, served or
    # not; Presign is no operation.
    assert found == {"s3": {
        "type": "accesspoint",
        "operations": {"s3:GetObject": {"object": "accesspointobject"}, "s3:ListObjects": {"bucket": "accesspoint"}},
        "underlying": ["Amazon FSx file system", "bucket"],
        "attached": {"FSx for ONTAP or FSx for OpenZFS volume": ["s3:ListObjects", "s3:PutBucketPolicy"],
                     "S3 bucket": ["s3:ListObjects"]},
        "keys": {"s3:AccessPointNetworkOrigin": {"member": "NetworkOrigin"},
                 "s3:DataAccessPointAccount": {"variable": "Account"},
                 "s3:DataAccessPointArn": {"arn": "accesspoint"}},
        "made": {"s3:CreateAccessPoint": {"s3:AccessPointNetworkOrigin": {
            "specified": "VpcConfiguration", "then": "VPC", "otherwise": "Internet"}}},
        "confined": ["VpcConfiguration.VpcId"]}}


DIRECTORY_ACCESS_POINT_FORMATS = {
    "bucket": "arn:${Partition}:s3express:${Region}:${Account}:bucket/${BucketName}",
    "accesspoint": "arn:${Partition}:s3express:${Region}:${Account}:accesspoint/${AccessPointName}"}


def directory_access_point_vendored(**changed) -> dict:
    """What the S3 user guide's pages on access points for directory buckets and the IAM user guide's page on ARNs
    say, as tools/aws/fetch_s3express_access_points.py vendors them."""
    return {"_source": {"fetcher": "tools/aws/fetch_s3express_access_points.py"},
            "permit": [{"through": "access point", "underlying": ["bucket"]}],
            "formats": [{"thing": "access point", "format": "arn:aws:s3express:{region}:{account-id}:accesspoint/"
                                                            "{myaccesspoint}--{zoneID}--xa-s3"}],
            "defined": [{"placeholder": "region"}, {"placeholder": "account-id"}],
            "keys": [{"key": "s3express:DataAccessPointArn",
                      "matches": "the Amazon resource name (ARN) of an access point"},
                     {"key": "s3express:DataAccessPointAccount",
                      "matches": "the account ID of the owner of an access point"},
                     {"key": "s3express:AccessPointNetworkOrigin",
                      "matches": "the network origin, either Internet or VPC"}],
            "scoped": [{"key": "s3express:Permissions", "permissions": ["PutObject"]}],
            "operations": [{"operation": "PutObject"}, {"operation": "CreateSession"}, {"operation": "Presign"}],
            **changed}


def test_a_request_through_a_directory_bucket_access_point_reads_the_pages_listing_its_operations(tmp_path,
                                                                                                  monkeypatch):
    # The example ARN's name, `{myaccesspoint}--{zoneID}--xa-s3`, stands where the reference has one variable; the
    # account a key holds is the ARN's `{account-id}`, which the IAM user guide defines as "The ID of the AWS account
    # that owns the resource"; and the page lists the operations an access point takes, under no column, so they are
    # those of one attached to the one type the pages say underlies it.
    assert r.vendored_format_type(directory_access_point_vendored()["formats"][0]["format"],
                                  DIRECTORY_ACCESS_POINT_FORMATS) == ("accesspoint",
                                                                      {"region": "Region", "account-id": "Account"})
    source = tmp_path / "s3express-access-points.json"
    source.write_text(json.dumps(directory_access_point_vendored()), encoding="utf-8")
    monkeypatch.setattr(r, "ACCESS_POINT_SOURCES", {"s3express": source})
    model = access_point_model()
    model["operations"]["PutObject"] = model["operations"].pop("ListObjects")
    model["operations"]["CreateSession"] = {"input": {"shape": "BucketIn"}}
    write_models(tmp_path, {"s3": model})
    operations = {"s3express:PutObject": {"types": ["accesspoint", "bucket"]},
                  "s3express:CreateSession": {"types": ["accesspoint", "bucket"]},
                  "s3express:GetObject": {"types": ["accesspoint", "bucket"]},
                  "s3express:CreateAccessPoint": {"types": ["accesspoint"]}}
    found = r.access_points({"s3express": DIRECTORY_ACCESS_POINT_FORMATS}, operations, tmp_path, {"s3express": ["s3"]})
    assert found == {"s3express": {
        "type": "accesspoint",
        "operations": {"s3express:CreateSession": {"bucket": "accesspoint"},
                       "s3express:GetObject": {"bucket": "accesspoint"},
                       "s3express:PutObject": {"bucket": "accesspoint"}},
        "underlying": ["bucket"],
        "attached": {"bucket": ["s3express:CreateSession", "s3express:PutObject"]},
        "keys": {"s3express:AccessPointNetworkOrigin": {"member": "NetworkOrigin"},
                 "s3express:DataAccessPointAccount": {"variable": "Account"},
                 "s3express:DataAccessPointArn": {"arn": "accesspoint"}},
        "made": {"s3express:CreateAccessPoint": {"s3express:AccessPointNetworkOrigin": {
            "specified": "VpcConfiguration", "then": "VPC", "otherwise": "Internet"}}},
        "confined": ["VpcConfiguration.VpcId"]}}
    # Without the IAM user guide's definition, nothing says the ARN's account is the owner's: the key is refused.
    source.write_text(json.dumps(directory_access_point_vendored(defined=[{"placeholder": "region"}])),
                      encoding="utf-8")
    with pytest.raises(ValueError, match="s3express:DataAccessPointAccount matches on"):
        r.access_points({"s3express": DIRECTORY_ACCESS_POINT_FORMATS}, operations, tmp_path, {"s3express": ["s3"]})


def test_an_access_point_page_read_two_ways_or_none_is_refused(tmp_path):
    write_models(tmp_path, {"s3": access_point_model()})
    models = r.load_models(tmp_path, {"s3"})
    typed = {"Access point": "accesspoint"}
    variables = {"region": "Region", "account-id": "Account", "resource": "AccessPointName"}
    keys = access_point_vendored()["keys"] + [{"key": "s3:Other", "matches": "the bucket's owner"}]
    with pytest.raises(ValueError, match="s3:Other matches on \"the bucket's owner\""):
        r.access_point_keys(access_point_vendored(keys=keys), typed, "accesspoint", variables, models, "s3")
    operations = [{"operation": "ListObjects", "column": "Access point attached to an Amazon FSx file system",
                   "said": "Supported"}]
    with pytest.raises(ValueError, match="not one column of an access point attached to a bucket"):
        r.access_point_operations(models, access_point_vendored(operations=operations), ACCESS_POINT_OPERATIONS, "s3",
                                  ACCESS_POINT_FORMATS)
    operations = [{"operation": "ListObjects", "column": "Compatible with a bucket", "said": "Supported"}]
    with pytest.raises(ValueError, match="not one of an access point attached to a thing"):
        r.access_point_attached(access_point_vendored(operations=operations), ACCESS_POINT_OPERATIONS, "s3",
                                ACCESS_POINT_FORMATS)
    permit = [{"through": "access point", "underlying": ["Amazon FSx file system"]}]
    with pytest.raises(ValueError, match=r"of which \[\] are types of the namespace, not one"):
        r.access_point_underlying(access_point_vendored(permit=permit), ACCESS_POINT_FORMATS, "s3")


def test_a_resource_through_an_access_point_has_the_access_points_tags(monkeypatch, tmp_path):
    # "covers the underlying access point tags only": an object through an access point continues its path.
    source = tmp_path / "s3-access-points.json"
    source.write_text(json.dumps(access_point_vendored()), encoding="utf-8")
    monkeypatch.setattr(r, "ACCESS_POINT_SOURCES", {"s3": source})
    assert r.access_point_tag_parents("s3", ACCESS_POINT_FORMATS) == ["accesspoint"]
    assert r.access_point_tag_parents("s3tables", ACCESS_POINT_FORMATS) == []
    source.write_text(json.dumps(access_point_vendored(resourceTags=[
        {"key": "aws:ResourceTag", "via": "access point ARN", "covers": "bucket"}])), encoding="utf-8")
    with pytest.raises(ValueError, match="covers the tags of 'bucket'"):
        r.access_point_tag_parents("s3", ACCESS_POINT_FORMATS)


def test_the_generated_table_pairs_s3s_object_and_bucket_reads_with_their_access_point_forms():
    document = json.loads(r.OUTPUT.read_text(encoding="utf-8"))
    points = document["accessPoints"]["s3"]
    assert points["operations"]["s3:GetObject"] == {"object": "accesspointobject"}
    assert points["operations"]["s3:ListObjectsV2"] == {"bucket": "accesspoint"}
    assert points["confined"] == ["VpcConfiguration.VpcId"]
    assert points["underlying"] == ["Amazon FSx file system", "bucket"]
    # Every column of the compatibility table, those Floci serves no access point attached to as well.
    assert set(points["attached"]) == {"S3 bucket", "FSx for ONTAP or FSx for OpenZFS volume",
                                       "Amazon S3 recovery point in AWS Backup"}
    assert "s3:CopyObject" in points["attached"]["FSx for ONTAP or FSx for OpenZFS volume"]
    assert "s3:ListObjectVersions" not in points["attached"]["FSx for ONTAP or FSx for OpenZFS volume"]
    assert "s3:GetObject" in points["attached"]["Amazon S3 recovery point in AWS Backup"]
    assert "s3:PutObject" not in points["attached"]["Amazon S3 recovery point in AWS Backup"]
    assert document["tagParents"]["s3"]["accesspointobject"]["type"] == "accesspoint"



def test_a_vendored_source_is_verified_with_its_pages_in_order_or_by_url(tmp_path):
    # An access point source's fetcher gives its pages in order; the Object Lambda one, written with vendored_sources,
    # by URL, and its source names a `page` and those it `also` reads.
    ordered = tmp_path / "ordered.json"
    ordered.write_text(json.dumps({"_source": {"pages": ["https://a", "https://b"], "fetcher": "fetch_a.py"}}))
    by_url = tmp_path / "by-url.json"
    by_url.write_text(json.dumps({"_source": {"page": "https://c", "also": ["https://d"], "fetcher": "fetch_c.py"}}))
    seen = []
    fetchers = {
        "a": SimpleNamespace(fetch_all=lambda: ["A", "B"], stale=lambda source, *pages: seen.append(pages) or True),
        "c": SimpleNamespace(fetch_all=lambda: {"https://c": "C", "https://d": "D"},
                             stale=lambda source, pages: seen.append(pages) or False)}
    assert r.verify_sources({"a": ordered, "c": by_url}, fetchers) == [
        "https://a and https://b and the pages they link to no longer give what ordered.json holds for a: run "
        "fetch_a.py"]
    assert seen == [("A", "B"), {"https://c": "C", "https://d": "D"}]


def test_every_fetcher_has_what_verify_calls():
    # --verify calls both online, so nothing else fails offline when a fetcher lacks one.
    lacking = [f"{name}: {fetcher.__name__}.{function}"
               for name, fetchers in vars(r).items() if name.endswith("_FETCHERS")
               for fetcher in fetchers.values() for function in ("fetch_all", "stale")
               if not callable(getattr(fetcher, function, None))]
    assert lacking == []


RECORD_STATEMENTS = [
    {"page": "p", "actions": ["fn:Invoke"], "resource": "arn:aws:fn:us-east-1:111122223333:function:Shape:1",
     "calledVia": ["view.amazonaws.com"]},
    {"page": "p", "actions": ["store:Get*"], "resource": "arn:aws:store:us-east-1:111122223333:point/p/*",
     "calledVia": ["view.amazonaws.com"]},
]


def record_models(operations: tuple[str, ...] = ("Get",), function: str = r"arn:aws:fn:[^:]+:\d{12}:function:.*"):
    return {
        "store": {"metadata": {"endpointPrefix": "store"}, "operations": {}, "shapes": {}},
        "control": {"metadata": {"endpointPrefix": "control"},
                    "operations": {"GetViewConfiguration": {"output": {"shape": "Out"}}},
                    "shapes": {"Out": {"type": "structure", "members": {"Configuration": {"shape": "Config"}}},
                               "Config": {"type": "structure", "members": {"Point": {"shape": "PointArn"},
                                                                           "Steps": {"shape": "Steps"}}},
                               "PointArn": {"type": "string", "pattern": r"arn:[^:]+:store:[^:]*:\d{12}:point/.*"},
                               "Steps": {"type": "list", "member": {"shape": "Step"}},
                               "Step": {"type": "structure", "members": {"Operations": {"shape": "Operations"},
                                                                         "Function": {"shape": "FunctionArn"}}},
                               "Operations": {"type": "list", "member": {"shape": "Operation"}},
                               "Operation": {"type": "string", "enum": list(operations)},
                               "FunctionArn": {"type": "string", "pattern": function}}},
    }


def record_documents(invoke: str = "Invoke"):
    return [
        {"Name": "view", "Actions": [{"Name": "Get", "Resources": [{"Name": "viewpoint"}]},
                                     {"Name": "Put", "Resources": [{"Name": "viewpoint"}]}]},
        {"Name": "store", "Actions": [{"Name": "GetViewConfiguration", "Resources": [{"Name": "viewpoint"}]}],
         "Operations": [{"Name": "GetViewConfiguration", "SDK": [{"Name": "control"}],
                         "AuthorizedActions": [{"Name": "GetViewConfiguration", "Service": "store"}]}]},
        {"Name": "fn", "Actions": [{"Name": invoke, "Resources": [{"Name": "function"}]}]},
    ]


# The store's requests a request may make through one of its access points: its `Answer`, which a function makes to
# the view, is none (S3's WriteGetObjectResponse).
RECORD_POINTS = {"store": {"operations": {"store:Get": {}, "store:Put": {}}}}


def record_forwarded(monkeypatch, tmp_path, statements=None, models=None, documents=None, points=None):
    source = tmp_path / "view.json"
    source.write_text(json.dumps({"delegation": [{"page": "p", "sentence": "s"}],
                                  "calledVia": RECORD_STATEMENTS if statements is None else statements}))
    monkeypatch.setattr(r, "RECORD_FORWARDED_SOURCES", {"view": source})
    found = record_models() if models is None else models
    monkeypatch.setattr(r, "load_models", lambda data, clients: {c: found[c] for c in clients if c in found})
    return r.record_forwarded(record_documents() if documents is None else documents,
                              {"view:Get": {}, "view:Put": {}, "view:Answer": {}}, {"view": ["store"]}, tmp_path,
                              RECORD_POINTS if points is None else points)


def test_a_request_asks_what_the_record_of_its_resource_holds_for_it_and_is_delegated_otherwise(monkeypatch, tmp_path):
    asked = {"of": "viewpoint", "record": "control:GetViewConfiguration", "calledVia": "view.amazonaws.com"}
    assert record_forwarded(monkeypatch, tmp_path) == {
        "view:Get": {**asked, "forwarded": [{"action": "fn:Invoke", "type": "function",
                                             "member": "Configuration.Steps[].Function",
                                             "for": "Configuration.Steps[].Operations"}],
                     "delegated": "Configuration.Point"},
        # The steps name Get alone, so a Put is always delegated.
        "view:Put": {**asked, "delegated": "Configuration.Point"},
    }
    # A request the store takes through none of its access points is made to no view.
    assert set(record_forwarded(monkeypatch, tmp_path, points={"store": {"operations": {"store:Get": {}}}})) == {
        "view:Get"}


@pytest.mark.parametrize("changed, refusal", [
    ({"statements": [RECORD_STATEMENTS[0], dict(RECORD_STATEMENTS[1], calledVia=["other.amazonaws.com"])]},
     "not one service"),
    ({"models": record_models(function=r"arn:aws:lambda:.*")}, "not one"),
    ({"statements": [RECORD_STATEMENTS[0], dict(RECORD_STATEMENTS[1], actions=["fn:Get"])]},
     "not one statement of its own service's actions"),
    ({"models": record_models(operations=("Get", "Delete"))}, "is in no one list"),
    ({"documents": record_documents(invoke="Run")}, "no action the Service Reference lists"),
    ({"models": {**record_models(), "store": {"metadata": {"endpointPrefix": "elsewhere"}, "operations": {},
                                               "shapes": {}}}}, r"to \[\], not one service"),
])
def test_a_record_forwarded_request_no_page_or_model_gives_whole_is_refused(monkeypatch, tmp_path, changed, refusal):
    with pytest.raises(ValueError, match=refusal):
        record_forwarded(monkeypatch, tmp_path, **changed)



def test_the_policy_actions_are_each_action_of_a_namespace_read_with_the_types_it_acts_on():
    documents = [{"Name": "svc", "Actions": [
        {"Name": "Put", "Resources": [{"Name": "thing"}, {"Name": "group"}, {"Name": "thing"}]},
        {"Name": "List"}, {"Name": "Get", "Resources": []},
        {"Name": "Tag", "Resources": [{"Name": "thing"}, {"Name": "unformatted"}, {"Name": "unlisted"}]}],
        "Resources": [{"Name": "thing", "ARNFormats": ["arn:thing"]}, {"Name": "group", "ARNFormats": ["arn:group"]},
                      {"Name": "unformatted"}]},
        {"Name": "other", "Actions": [{"Name": "Skipped"}]}]
    # A type the reference gives no ARN format is one no policy can name a resource of.
    assert r.policy_actions(documents, {"svc"}) == {
        "svc": {"Get": [], "List": [], "Put": ["group", "thing"], "Tag": ["thing"]}}


def policy_action_source(monkeypatch, tmp_path, namespace: str = "svc", *actions: str,
                         granted: tuple[str, ...] = ()) -> None:
    path = tmp_path / "svc-policy-actions.json"
    path.write_text(json.dumps({"namespace": namespace, "actions": list(granted),
                                "policyOnly": [{"action": action, "evidence": "Recorded evidence: ..."}
                                               for action in actions]}), encoding="utf-8")
    monkeypatch.setattr(r, "RESOURCE_POLICY_SOURCES", {"svc": path})


def test_an_action_a_namespaces_policies_alone_name_is_added_acting_on_no_type(monkeypatch, tmp_path):
    policy_action_source(monkeypatch, tmp_path, "svc", "Hear")
    documents = [{"Name": "svc", "Resources": [{"Name": "thing", "ARNFormats": ["arn:${Partition}:svc:::thing/${Id}"]}],
                  "Actions": [{"Name": "Put", "Resources": [{"Name": "thing"}]}, {"Name": "List"}]},
                 {"Name": "other", "Actions": [{"Name": "Skipped"}]}]
    actions = r.policy_actions(documents, {"svc", "other"})
    assert actions == {"other": {"Skipped": []}, "svc": {"Hear": [], "List": [], "Put": ["thing"]}}
    assert list(actions["svc"]) == ["Hear", "List", "Put"]
    # A namespace the file does not read takes none of its source's actions.
    assert r.policy_actions(documents, {"other"}) == {"other": {"Skipped": []}}


@pytest.mark.parametrize("namespace, action, refusal", [
    ("svc", "List", "which the Service Reference lists"),
    ("other", "Hear", "gives the actions of other, not of svc"),
])
def test_a_policy_action_source_no_longer_saying_what_the_reference_does_not_is_refused(monkeypatch, tmp_path,
                                                                                        namespace, action, refusal):
    policy_action_source(monkeypatch, tmp_path, namespace, action)
    with pytest.raises(ValueError, match=refusal):
        r.policy_actions([{"Name": "svc", "Actions": [{"Name": "List"}]}], {"svc"})


def test_a_resource_of_an_action_a_resource_policy_grants_another_account_is_read_in_its_account(monkeypatch,
                                                                                                tmp_path):
    policy_action_source(monkeypatch, tmp_path, "svc", granted=("Get", "Tag"))
    by_arn = {"types": ["thing"], "arn": "ThingArn", "apis": ["json/1"]}
    by_members = {"type": "thing", "fill": {"Name": "Name"}, "apis": ["json/1"]}
    by_default = {"type": "thing", "fill": {}, "when": {"ThingArn": [None]}, "default": True}
    of_another_type = {"types": ["group"], "arn": "GroupArn"}
    entry = {"action": "svc:Get", "types": ["thing"],
             "resources": [by_arn, by_members, by_default, of_another_type]}
    granted = r.granted_in_its_account({"svc:Get": entry})
    assert granted == {"svc:Get": {"thing"}, "svc:Tag": {"thing"}}
    assert r.with_in_its_account(entry, granted) == {**entry, "resources": [
        {**by_arn, "inItsAccount": True}, {**by_members, "inItsAccount": True}, by_default, of_another_type]}
    # An operation of an action no source grants, and one with no entry, are as they were.
    other = {"action": "svc:Put", "types": ["thing"], "resources": [by_arn]}
    assert r.with_in_its_account(other, granted) is other
    assert r.with_in_its_account(None, granted) is None
    # A resource marked so passes the file's own checks; one not true, or beside no member, does not.
    formats = {"thing": "arn:${Partition}:svc:${Region}:${Account}:thing/${Name}"}
    assert r._resource_problems("svc:Get", {"types": ["thing"], "arn": "ThingArn", "inItsAccount": True},
                                {"thing"}, formats) == []
    for marked in ({"types": ["thing"], "arn": "ThingArn", "inItsAccount": False},
                   {"type": "thing", "fill": {}, "inItsAccount": True}):
        assert any("in its account" in problem
                   for problem in r._resource_problems("svc:Get", marked, {"thing"}, formats))


def test_a_source_listing_operations_grants_the_action_each_is_authorized_as(monkeypatch, tmp_path):
    path = tmp_path / "svc-policy-operations.json"
    path.write_text(json.dumps({"namespace": "svc", "operations": ["Call", "Read", "Gone"]}), encoding="utf-8")
    monkeypatch.setattr(r, "RESOURCE_POLICY_SOURCES", {"svc": path})
    entries = {"svc:Call": {"action": "svc:CallThing", "types": ["thing"],
                            "resources": [{"type": "thing", "fill": {"Name": "Name"}}]},
               "svc:Read": {"action": "svc:Read", "types": ["thing alias"],
                            "resources": [{"type": "thing alias", "fill": {"Name": "Name", "Alias": "Qualifier"}}]},
               "svc:Write": {"action": "svc:Write", "types": ["group"],
                             "resources": [{"types": ["group"], "arn": "GroupArn"}]}}
    granted = r.granted_in_its_account(entries)
    assert granted == {"svc:CallThing": {"thing", "thing alias"}, "svc:Read": {"thing", "thing alias"}}
    # Another operation authorized as a granted action is read so too, its alias with the thing.
    stream = {"action": "svc:CallThing", "types": ["thing"],
              "resources": [{"type": "thing alias", "fill": {"Name": "Name", "Alias": "Qualifier"}}]}
    assert r.with_in_its_account(stream, granted)["resources"] == [{**stream["resources"][0], "inItsAccount": True}]


def test_a_resource_named_through_a_member_of_an_action_a_policy_grants_is_read_in_its_account(monkeypatch, tmp_path):
    policy_action_source(monkeypatch, tmp_path, "svc", granted=("Describe", "Read"))
    describe = {"action": "svc:Describe", "types": ["stream"],
                "resources": [{"types": ["stream"], "arn": "StreamArn", "apis": ["json/1"]}]}
    through = {"types": ["stream"], "through": "Iterator", "apis": ["json/1"]}
    read = {"action": "svc:Read", "types": ["stream"], "resources": [through]}
    granted = r.granted_in_its_account({"svc:Describe": describe, "svc:Read": read})
    assert r.with_in_its_account(read, granted)["resources"] == [{**through, "inItsAccount": True}]
    formats = {"stream": "arn:${Partition}:svc:${Region}:${Account}:stream/${Name}"}
    assert r._resource_problems("svc:Read", {"types": ["stream"], "through": "Iterator", "inItsAccount": True},
                                {"stream"}, formats) == []


def test_the_dynamodb_rows_of_the_operations_the_guide_gives_cross_account_support_are_read_in_their_account():
    document = json.loads(r.OUTPUT.read_text(encoding="utf-8"))
    source = json.loads(r.RESOURCE_POLICY_SOURCES["dynamodb"].read_text(encoding="utf-8"))
    marked = {operation for operation, entry in document["operations"].items() if operation.startswith("dynamodb:")
              and any(resource.get("inItsAccount") for resource in entry.get("resources") or [])}
    assert marked == {f"dynamodb:{operation}" for operation in source["operations"]}
    assert not marked & {f"dynamodb:{operation}" for operation in source["sameAccountOperations"]}
    # Each is called on another account's table by the test of the handlers acting in that account.
    test = (r.REPO_ROOT / "src/test/java/io/floci/aws/services/dynamodb/"
            "DynamoDbCrossAccountTableIntegrationTest.java").read_text(encoding="utf-8")
    called = set(re.findall(r'(?:ddb|ddbStreams)\("(\w+)"', test))
    assert {operation.split(":")[1] for operation in marked} <= called


def test_an_arn_of_a_resource_a_policy_is_attached_to_or_of_others_is_read_apart_as_each(monkeypatch, tmp_path):
    policy_action_source(monkeypatch, tmp_path, "svc", granted=("Get", "Tag"))
    get = {"action": "svc:Get", "types": ["thing"], "resources": [{"type": "thing", "fill": {"Name": "Name"}}]}
    tag = {"action": "svc:Tag", "types": ["group", "thing"],
           "resources": [{"types": ["group", "thing"], "arn": "Resource", "apis": ["json/1"]}]}
    granted = r.granted_in_its_account({"svc:Get": get, "svc:Tag": tag})
    assert granted["svc:Tag"] == {"thing"}
    read = r.with_in_its_account(tag, granted)
    assert read["resources"] == [
        {"types": ["thing"], "arn": "Resource", "apis": ["json/1"], "inItsAccount": True},
        {"types": ["group"], "arn": "Resource", "apis": ["json/1"]}]
    # The table's own rows, read apart, give the same types.
    assert r.granted_in_its_account({"svc:Get": get, "svc:Tag": read}) == granted


def test_the_sns_topic_rows_of_the_actions_a_topic_policy_grants_are_read_in_their_account():
    source = json.loads(r.RESOURCE_POLICY_SOURCES["sns"].read_text(encoding="utf-8"))
    operations = json.loads(r.OUTPUT.read_text(encoding="utf-8"))["operations"]
    marked = {operation for operation, entry in operations.items() if operation.startswith("sns:")
              and any(resource.get("inItsAccount") for resource in entry.get("resources") or [])}
    assert marked == {operation for operation, entry in operations.items()
                      if entry["action"] in {f"sns:{action}" for action in source["actions"]}}
    # Publish's default topic, which no member names, is the caller's.
    assert [resource.get("inItsAccount", False) for resource in operations["sns:Publish"]["resources"]] == [
        True, True, False]


def test_the_sns_policy_action_source_adds_receive():
    source = json.loads(r.RESOURCE_POLICY_SOURCES["sns"].read_text(encoding="utf-8"))
    assert [each["action"] for each in source["policyOnly"]] == ["Receive"]
    assert json.loads(r.OUTPUT.read_text(encoding="utf-8"))["policyActions"]["sns"]["Receive"] == []


def test_the_policy_condition_keys_hold_a_placeholder_as_the_parts_of_the_name_around_it():
    documents = [{"Name": "svc", "ConditionKeys": [
        {"Name": "svc:Mode"}, {"Name": "aws:ResourceTag/${TagKey}"}, {"Name": "svc:ExistingTag/<key>"},
        {"Name": "svc:env.vars/${name}.value"}, {"Name": "agent.${Domain}.example:sub"}]},
        {"Name": "other", "ConditionKeys": [{"Name": "other:Skipped"}]}]
    assert r.policy_condition_keys(documents, {"svc"}) == {"svc": {
        "keys": ["svc:Mode"],
        "variable": [["agent.", ".example:sub"], ["aws:ResourceTag/", ""], ["svc:ExistingTag/", ""],
                     ["svc:env.vars/", ".value"]]}}
    for spelled in ("svc:Tag/{key}", "svc:Tag/$key", "svc:Tag/<key"):
        with pytest.raises(ValueError, match="another spelling"):
            r.policy_condition_keys([{"Name": "svc", "ConditionKeys": [{"Name": spelled}]}], {"svc"})


def test_the_policy_tables_are_refused_unless_each_namespace_has_its_sorted_actions_and_keys():
    document = good_document()
    assert r._policy_tables_problems(document, document["arnFormats"]) == []
    for broken in (
            {"policyActions": {}},
            {"policyActions": {"svc": {"B": ["group"], "A": ["thing"]}}},
            {"policyActions": {"svc": {"A": ["unknown"]}}},
            {"policyActions": {"svc": {"A": ["thing", "group"]}}},
            {"policyActions": {"svc": {"svc:A": []}}},
            {"policyConditionKeys": {"svc": {"keys": ["svc:Tag/${TagKey}"], "variable": []}}},
            {"policyConditionKeys": {"svc": {"keys": ["Mode"], "variable": []}}},
            {"policyConditionKeys": {"svc": {"keys": ["svc:b", "svc:a"], "variable": []}}},
            {"policyConditionKeys": {"svc": {"keys": [], "variable": [["svc:Tag/"]]}}},
            {"policyConditionKeys": {"svc": {"keys": [], "variable": [["svc:Tag/<key>", ""]]}}},
            {"policyConditionKeys": {"svc": {"keys": []}}},
            {"policyConditionKeys": {}}):
        assert r._policy_tables_problems({**document, **broken}, document["arnFormats"]), broken


def test_the_vendored_table_reads_what_a_bucket_policy_may_name():
    table = json.loads(r.OUTPUT.read_text(encoding="utf-8"))
    assert table["policyActions"]["s3"]["GetObject"] == ["accesspointobject", "object"]
    assert table["policyActions"]["s3"]["ListBucket"] == ["accesspoint", "bucket"]
    assert table["policyActions"]["s3"]["ListAllMyBuckets"] == []
    assert "s3:prefix" in table["policyConditionKeys"]["s3"]["keys"]
    assert ["s3:ExistingObjectTag/", ""] in table["policyConditionKeys"]["s3"]["variable"]


def test_a_member_naming_the_other_secret_of_a_step_names_no_resource_of_the_operation():
    def request(**documented: str) -> dict:
        return {"type": "structure", "members": {member: {"shape": "S", "documentation": f"<p>{said}</p>"}
                                                 for member, said in documented.items()}}

    models = {"m": {"operations": {name: {"input": {"shape": name}} for name in (
        "AssociateCrossAccountReplica", "DisassociateCrossAccountReplica", "CreateSecret", "GetSecretValue")},
        "shapes": {"S": {"type": "string"}, "GetSecretValue": request(SecretId="The ARN or name of the secret."),
                   "AssociateCrossAccountReplica": request(
                       SecretId="The ARN or name of the primary secret in your account to replicate.",
                       CrossAccountReplicaARN="The ARN of the replica secret in the other account."),
                   "DisassociateCrossAccountReplica": request(
                       SecretId="The ARN or name of the primary secret in your account.",
                       CrossAccountReplicaARN="The ARN of the cross-account replica secret to unlink."),
                   "CreateSecret": request(Name="The name of the new secret.",
                                           CrossAccountPrimaryARN="The ARN of a primary secret in another account.")}}}
    assert r.other_step_members(models, "secretsmanager:AssociateCrossAccountReplica") == {"CrossAccountReplicaARN"}
    assert r.other_step_members(models, "secretsmanager:DisassociateCrossAccountReplica") == {"CrossAccountReplicaARN"}
    assert r.other_step_members(models, "secretsmanager:CreateSecret") == {"CrossAccountPrimaryARN"}
    # No step of the guide, and no guide.
    assert r.other_step_members(models, "secretsmanager:GetSecretValue") == set()
    assert r.other_step_members(models, "svc:CreateSecret") == set()


def test_an_operation_of_a_namespace_the_file_does_not_have_is_added_unless_it_says_it_leaves_it_out():
    vendored = {"operations": {}, "namespaces": {"svc": ["svc"]}, "notCovered": {"left": "why"}, "arnFormats": {}}
    upstream = {operation: {"action": operation, "types": [], "clients": []}
                for operation in ("left:Get", "new:Get", "svc:Get")}

    assert r.verify_against(vendored, upstream, {}) == ([], ["new:Get", "svc:Get"])


# Each Lambda operation the generated table reads in the account its function's ARN names (`inItsAccount`), with the
# test showing its handler serves that account: an ARN of another account acts on that account's function, never on the
# caller's of that name. The other operations of the Lambda guide's list are tested as one, each by its name in
# LambdaCrossAccountOperations (`operations_tested_together`).
FOREIGN_ARN_PINS = {
    "lambda:GetFunction":
        "LambdaCrossAccountInvokeIntegrationTest#anUnqualifiedReadOfAnotherAccountsFunctionReadsThatFunction",
    "lambda:Invoke": "LambdaCrossAccountInvokeIntegrationTest#aGrantToTheCallersAccountLetsItInvoke",
    "lambda:InvokeWithResponseStream":
        "LambdaCrossAccountInvokeIntegrationTest#aResponseStreamOfAnotherAccountsFunctionRunsThatFunction",
    "lambda:ListAliases":
        "LambdaCrossAccountInvokeIntegrationTest#aListOfAnotherAccountsAliasesIsThatFunctionsAndNeedsItsGrant",
}


def operations_tested_together():
    """The operations LambdaCrossAccountOperationsIntegrationTest grants another account, each on its own."""
    tests = r.REPO_ROOT / "src/test/java/io/floci/aws/services/lambda"
    assert "LambdaCrossAccountOperations#operations" in (
        tests / "LambdaCrossAccountOperationsIntegrationTest.java").read_text(encoding="utf-8")
    table = (tests / "LambdaCrossAccountOperations.java").read_text(encoding="utf-8")
    return {f"lambda:{name}" for name in re.findall(r'new Operation\("(\w+)"', table)}


def test_each_operation_read_in_its_functions_account_has_a_test_of_its_handler_serving_that_account():
    document = json.loads(r.OUTPUT.read_text(encoding="utf-8"))
    marked = {operation for operation, entry in document["operations"].items() if operation.startswith("lambda:")
              and any(resource.get("inItsAccount") for resource in entry.get("resources") or [])}
    listed = json.loads(r.RESOURCE_POLICY_SOURCES["lambda"].read_text(encoding="utf-8"))["operations"]
    assert not set(FOREIGN_ARN_PINS) & operations_tested_together()
    assert marked == set(FOREIGN_ARN_PINS) | operations_tested_together()
    assert {f"lambda:{operation}" for operation in listed} <= marked
    tests = r.REPO_ROOT / "src/test/java"
    for operation, pin in FOREIGN_ARN_PINS.items():
        name, method = pin.split("#")
        found = sorted(tests.rglob(f"{name}.java"))
        assert len(found) == 1, (operation, found)
        declared = re.compile(rf"@(?:Test|ParameterizedTest)\b[^\n]*\n(?:[ \t]*@[^\n]*\n)*[ \t]*void {method}\(")
        assert declared.search(found[0].read_text(encoding="utf-8")), (operation, pin)


def test_no_two_operations_share_a_foreign_arn_pin():
    assert len(set(FOREIGN_ARN_PINS.values())) == len(FOREIGN_ARN_PINS)


@pytest.mark.parametrize("route, types, expected", [
    ("/backend/{appId}/auth/{environment}/details", ["auth", "backend", "environment"],
     [{"type": "auth", "fill": {"AppId": "AppId"}}]),
    ("/backend/{appId}/job/{environment}/{jobId}", ["backend", "job"], [{"type": "job", "fill": {"AppId": "AppId"}}]),
    ("/backend/{appId}/details", ["backend", "environment"], [{"type": "backend", "fill": {"AppId": "AppId"}}]),
    ("/backend/{jobId}/details", ["backend"], None),
    ("/other/{appId}/auth", ["auth", "backend"], None),
])
def test_an_operation_acts_on_the_type_whose_path_its_route_follows_furthest(route, types, expected):
    formats = {kind: "arn:${Partition}:ab:${Region}:${Account}:/backend/${AppId}/" + path for kind, path in
               {"auth": "auth/*", "backend": "*", "environment": "environments/*", "job": "job/*"}.items()}
    members = {"AppId": {"shape": "S", "location": "uri", "locationName": "appId"},
               "JobId": {"shape": "S", "location": "uri", "locationName": "jobId"}}
    models = {"ab": {"operations": {"Get": {"http": {"requestUri": route}, "input": {"shape": "In"}}},
                     "shapes": {"In": {"type": "structure", "members": members}, "S": {"type": "string"}}}}
    assert r.routed_resource(models, "Get", types, formats) == expected


def test_a_types_record_shape_is_its_botocore_structure_with_the_member_its_id_key_reads(tmp_path):
    service = model({"DescribeThings": {}})
    service["shapes"].update(
        Thing={"type": "structure", "members": {"ThingId": {"shape": "String"}, "Tags": {"shape": "Strings"}}},
        OtherThing={"type": "structure", "members": {"Id": {"shape": "Strings"}}},
        Pair={"type": "structure", "members": {"A": {"shape": "String"}}})
    write_models(tmp_path, {"svc": service})
    formats = {"svc": {"thing": "arn:${Partition}:svc:${Region}:${Account}:thing/${ThingId}",
                       "other-thing": "arn:${Partition}:svc:${Region}:${Account}:other/${OtherThingId}",
                       "pair": "arn:${Partition}:svc:${Region}:${Account}:pair/${A}/${B}",
                       "unshaped": "arn:${Partition}:svc:${Region}:${Account}:unshaped/${UnshapedId}"}}
    keys = {"svc": {"thing": {"svc:ThingId": {"member": "ThingId"}, "svc:Tag": {"member": "Tags"}},
                    # Its id key reads a list, which holds no one id.
                    "other-thing": {"svc:OtherThingId": {"member": "Id"}},
                    # Its format names two ids.
                    "pair": {"svc:A": {"member": "A"}},
                    # botocore has no structure of its name.
                    "unshaped": {"svc:UnshapedId": {"member": "UnshapedId"}}},
            "absent": {"thing": {"absent:ThingId": {"member": "ThingId"}}}}
    shapes = r.record_shapes(formats, tmp_path, {"svc": ["svc"]}, keys)
    assert shapes == {"svc": {"thing": {"shape": "Thing", "id": "ThingId"}}}
    assert r._valid_record_shapes(shapes, keys)
    for broken in ({"svc": {"thing": {"shape": "Other", "id": "ThingId"}}},
                   {"svc": {"thing": {"shape": "Thing", "id": "Tags2"}}},
                   {"svc": {"thing": {"shape": "Thing"}}}, {"svc": {}}):
        assert not r._valid_record_shapes(broken, keys)


def listing_model() -> dict:
    """A query model listing snapshots, instances, automated backups of instances and export tasks, as RDS does."""
    service = model({"DescribeSnapshots": {"SnapshotIdentifier": "String", "InstanceIdentifier": "String"},
                     "DescribeInstances": {"InstanceIdentifier": "String"},
                     "DescribeBackups": {"InstanceBackupsArn": "String"},
                     "DescribeTasks": {"TaskIdentifier": "String"},
                     "DescribeQuotas": {}}, "query")
    service["shapes"].update(
        Snapshot={"type": "structure", "members": {"SnapshotIdentifier": {"shape": "String"},
                                                   "InstanceIdentifier": {"shape": "String"}}},
        Instance={"type": "structure", "members": {"InstanceIdentifier": {"shape": "String"}}},
        InstanceBackup={"type": "structure", "members": {"InstanceBackupsArn": {"shape": "String"}}},
        Task={"type": "structure", "members": {"TaskIdentifier": {"shape": "String"},
                                               "SourceArn": {"shape": "String"}}},
        Quota={"type": "structure", "members": {"Name": {"shape": "String"}}})
    for name, records, shape in (("DescribeSnapshots", "Snapshots", "Snapshot"),
                                 ("DescribeInstances", "Instances", "Instance"),
                                 ("DescribeBackups", "InstanceBackups", "InstanceBackup"),
                                 ("DescribeTasks", "Tasks", "Task"),
                                 ("DescribeQuotas", "Quotas", "Quota")):
        service["shapes"][shape + "List"] = {"type": "list", "member": {"shape": shape}}
        service["shapes"][name + "Out"] = {"type": "structure", "members": {
            records: {"shape": shape + "List"}, "Marker": {"shape": "String"}}}
        service["operations"][name]["output"] = {"shape": name + "Out"}
    return service


LISTING_FORMATS = {"svc": {
    "snapshot": "arn:${Partition}:svc:${Region}:${Account}:snapshot:${SnapshotName}",
    "db": "arn:${Partition}:svc:${Region}:${Account}:db:${DbInstanceName}",
    "auto-backup": "arn:${Partition}:svc:${Region}:${Account}:auto-backup:${InstanceBackupId}",
    "pair": "arn:${Partition}:svc:${Region}:${Account}:pair:${A}/${B}"}}

LISTING_OPERATIONS = {
    # The snapshot by its identifier; the instance it was taken of by another member, the snapshot holding it.
    "svc:DescribeSnapshots": {"resources": [{"type": "snapshot", "fill": {"SnapshotName": "SnapshotIdentifier"}},
                                            {"type": "db", "fill": {"DbInstanceName": "InstanceIdentifier"}}]},
    "svc:DescribeInstances": {"resources": [{"type": "db", "fill": {"DbInstanceName": "InstanceIdentifier"}}]},
    # One ARN member of two types: the backup's record, its own variable named for the shape too.
    "svc:DescribeBackups": {"resources": [{"types": ["auto-backup", "db"], "arn": "InstanceBackupsArn"}]},
    "svc:StartTask": {"resources": [{"types": ["snapshot"], "arn": "SourceArn"},
                                    {"types": ["snapshot"], "through": "TaskIdentifier"}]},
    "svc:DescribeTasks": {"resources": [{"types": ["snapshot"], "arn": "SourceArn"},
                                        {"types": ["snapshot"], "through": "TaskIdentifier"}]},
    "svc:DescribeQuotas": {"resources": []},
}


def listing_reference() -> dict:
    document = reference("svc", {"DescribeSnapshots": ["snapshot", "db"], "DescribeInstances": ["db"],
                                 "DescribeBackups": ["auto-backup", "db"], "DescribeTasks": ["snapshot"],
                                 "StartTask": ["snapshot"], "DescribeQuotas": []},
                         {kind: arn for kind, arn in LISTING_FORMATS["svc"].items()})
    for action in document["Actions"]:
        if action["Name"].startswith("Describe"):
            action["Annotations"] = {"Properties": {"IsList": True}}
    return document


def finding_model() -> dict:
    """An EC2 model listing network interfaces, network ACLs, subnets, launch templates and instance profile
    associations, as EC2 does: a network interface holding its attachment, an ACL its associations with subnets, a
    subnet its IPv6 CIDR associations, and an association its instance."""
    service = model({}, protocol="ec2")
    shapes = service["shapes"]
    def structure(members: dict) -> dict:
        return {"type": "structure", "members": {name: {"shape": shape, "locationName": name[:1].lower() + name[1:]}
                                                 for name, shape in members.items()}}
    def listing(name: str, record: str, element: str, request: dict | None = None) -> None:
        shapes[name + "In"] = {"type": "structure", "members": request or {}}
        shapes[name + "Out"] = {"type": "structure", "members": {record + "s": {
            "shape": record + "List", "locationName": element}}}
        shapes[record + "List"] = {"type": "list", "member": {"shape": record, "locationName": "item"}}
        service["operations"][name] = {"input": {"shape": name + "In"}, "output": {"shape": name + "Out"}}
    shapes["NetworkInterfaceAttachment"] = structure({"AttachmentId": "String", "InstanceId": "String"})
    shapes["NetworkInterface"] = structure({"NetworkInterfaceId": "String",
                                            "Attachment": "NetworkInterfaceAttachment"})
    shapes["NetworkAclAssociation"] = structure({"NetworkAclAssociationId": "String", "SubnetId": "String"})
    shapes["NetworkAclAssociationList"] = {"type": "list", "member": {"shape": "NetworkAclAssociation",
                                                                      "locationName": "item"}}
    shapes["NetworkAcl"] = structure({"NetworkAclId": "String", "Associations": "NetworkAclAssociationList"})
    shapes["NetworkAcl"]["members"]["Associations"]["locationName"] = "associationSet"
    shapes["SubnetAssociation"] = structure({"AssociationId": "String"})
    shapes["SubnetAssociationList"] = {"type": "list", "member": {"shape": "SubnetAssociation", "locationName": "item"}}
    shapes["Subnet"] = structure({"SubnetId": "String", "Ipv6CidrBlockAssociationSet": "SubnetAssociationList"})
    shapes["LaunchTemplate"] = structure({"LaunchTemplateId": "String", "LaunchTemplateName": "String"})
    shapes["IamInstanceProfileAssociation"] = structure({"AssociationId": "String", "InstanceId": "String"})
    shapes["Instance"] = structure({"InstanceId": "String"})
    listing("DescribeNetworkInterfaces", "NetworkInterface", "networkInterfaceSet")
    listing("DescribeNetworkAcls", "NetworkAcl", "networkAclSet")
    listing("DescribeSubnets", "Subnet", "subnetSet")
    listing("DescribeLaunchTemplates", "LaunchTemplate", "launchTemplates",
            {"LaunchTemplateNames": {"shape": "Strings", "locationName": "LaunchTemplateName"}})
    listing("DescribeIamInstanceProfileAssociations", "IamInstanceProfileAssociation",
            "iamInstanceProfileAssociationSet",
            {"AssociationIds": {"shape": "Strings", "locationName": "AssociationId"}})
    listing("DescribeInstances", "Instance", "instancesSet")
    return service


FINDING_VARIABLES = (("instance", "InstanceId"), ("network-interface", "NetworkInterfaceId"),
                     ("network-acl", "NaclId"), ("subnet", "SubnetId"), ("launch-template", "LaunchTemplateId"))
FINDING_FORMATS = {"svc": {kind: f"arn:${{Partition}}:svc:${{Region}}:${{Account}}:{kind}/${{{variable}}}"
                           for kind, variable in FINDING_VARIABLES}}
FINDING_OPERATIONS = {
    "svc:DetachNetworkInterface": {"types": ["instance", "network-interface"], "resources": [
        {"type": "instance", "fill": {}, "find": ["AttachmentId"]},
        {"type": "network-interface", "fill": {}, "find": ["AttachmentId"]}]},
    "svc:ReplaceNetworkAclAssociation": {"types": ["network-acl", "subnet"], "resources": [
        {"type": "network-acl", "fill": {"NaclId": "NetworkAclId"}},
        {"type": "subnet", "fill": {}, "find": ["AssociationId"]}]},
    "svc:DisassociateIamInstanceProfile": {"types": ["instance"], "resources": [
        {"type": "instance", "fill": {}, "find": ["AssociationId"]}]},
    "svc:RunInstances": {"types": ["launch-template"], "resources": [
        {"type": "launch-template", "fill": {}, "find": ["LaunchTemplate.LaunchTemplateName"]}]},
    # A create names the launch template it makes, which no record holds yet.
    "svc:CreateLaunchTemplate": {"types": ["launch-template"], "resources": [
        {"type": "launch-template", "fill": {}, "find": ["LaunchTemplateName"], "made": True}]},
}


def finding_reference() -> dict:
    document = reference("svc", {name.split(":")[1]: entry["types"] for name, entry in FINDING_OPERATIONS.items()}
                         | {name: [] for name in ("DescribeNetworkInterfaces", "DescribeNetworkAcls", "DescribeSubnets",
                                                  "DescribeLaunchTemplates", "DescribeIamInstanceProfileAssociations",
                                                  "DescribeInstances")},
                         FINDING_FORMATS["svc"])
    for action in document["Actions"]:
        if action["Name"].startswith("Describe"):
            action["Annotations"] = {"Properties": {"IsList": True}}
    return document


def test_a_type_found_by_a_member_is_found_in_the_records_holding_what_the_member_names(tmp_path):
    write_models(tmp_path, {"svc": finding_model()})
    found = r.find_records([finding_reference()], FINDING_OPERATIONS, FINDING_FORMATS, {}, {"svc": ["svc"]},
                           tmp_path)
    def where(kind: str, path: str) -> list[tuple]:
        return [(spec["operation"], spec.get("request"), spec["matches"]) for spec in found["svc"][kind][path]]
    # What a record of the type's own names it by: the listing of its records taking a list of it, each its id.
    assert where("launch-template", "LaunchTemplate.LaunchTemplateName") == [
        ("DescribeLaunchTemplates", "LaunchTemplateName.1",
         [{"value": "LaunchTemplateName", "id": "LaunchTemplateId"}])]
    # What another record holds: that of a type the operation acts on, its id in the nearest structure holding it.
    assert where("network-interface", "AttachmentId") == [
        ("DescribeNetworkInterfaces", None, [{"value": "Attachment.AttachmentId", "id": "NetworkInterfaceId"}])]
    assert where("instance", "AttachmentId") == [
        ("DescribeNetworkInterfaces", None, [{"within": "Attachment", "value": "AttachmentId", "id": "InstanceId"}])]
    # A member ending in its name: an ACL's association with a subnet, beside the subnet's own IPv6 associations.
    assert where("subnet", "AssociationId") == [
        ("DescribeNetworkAcls", None,
         [{"within": "Associations", "value": "NetworkAclAssociationId", "id": "SubnetId"}]),
        ("DescribeSubnets", None, [{"value": "Ipv6CidrBlockAssociationSet.AssociationId", "id": "SubnetId"}])]
    # A listing whose request takes a list of it, whatever its records are.
    assert where("instance", "AssociationId") == [
        ("DescribeIamInstanceProfileAssociations", "AssociationId.1", [{"value": "AssociationId", "id": "InstanceId"}])]
    # Each layout reads no more than the matches read.
    assert found["svc"]["subnet"]["AssociationId"][0]["layouts"] == {"svc": {
        "records": {"element": "networkAclSet", "item": "item"},
        "members": {"Associations": {"element": "associationSet", "item": "item", "members": {
            "NetworkAclAssociationId": {"element": "networkAclAssociationId"}, "SubnetId": {"element": "subnetId"}}}}}}
    assert "LaunchTemplateName" not in found["svc"]["launch-template"]
    assert r._valid_find_records(found, FINDING_OPERATIONS)
    assert r._botocore_find_records(found, FINDING_FORMATS, {}, {"svc": ["svc"]}, tmp_path) == []
    for broken in ({"svc": {"subnet": {"NetworkAclId": found["svc"]["subnet"]["AssociationId"]}}},
                   {"svc": {"subnet": {"AssociationId": []}}},
                   {"svc": {"subnet": {"AssociationId": [{**found["svc"]["subnet"]["AssociationId"][0],
                                                          "matches": []}]}}},
                   {"svc": {}}):
        assert not r._valid_find_records(broken, FINDING_OPERATIONS)
    moved = {"svc": {"subnet": {"AssociationId": [{**found["svc"]["subnet"]["AssociationId"][0],
                                                   "matches": [{"value": "SubnetId", "id": "SubnetId"}]}]}}}
    assert r._botocore_find_records(moved, FINDING_FORMATS, {}, {"svc": ["svc"]}, tmp_path)


def test_a_types_records_are_read_from_the_one_listing_operation_naming_it_by_a_member_the_records_are_named_for(
        tmp_path):
    write_models(tmp_path, {"svc": listing_model()})
    sources = r.record_sources([listing_reference()], LISTING_OPERATIONS, LISTING_FORMATS, {"svc": ["svc"]}, tmp_path)
    assert sources == {"svc": {
        "auto-backup": {"operation": "DescribeBackups", "member": "InstanceBackupsArn", "byArn": True,
                        "records": "InstanceBackups", "shape": "InstanceBackup",
                        "layouts": {"svc": {"records": {"item": "member"}, "members": {"InstanceBackupsArn": {}}}}},
        "db": {"operation": "DescribeInstances", "member": "InstanceIdentifier", "byArn": False,
               "records": "Instances", "shape": "Instance",
               "layouts": {"svc": {"records": {"item": "member"}, "members": {"InstanceIdentifier": {}}}}},
        "snapshot": {"operation": "DescribeSnapshots", "member": "SnapshotIdentifier", "byArn": False,
                     "records": "Snapshots", "shape": "Snapshot",
                     "layouts": {"svc": {"records": {"item": "member"},
                                         "members": {"SnapshotIdentifier": {}, "InstanceIdentifier": {}}}}}}}
    assert r._valid_record_sources(sources, LISTING_FORMATS, LISTING_OPERATIONS)
    assert r._botocore_record_sources(sources, {}, {"svc": ["svc"]}, tmp_path) == []
    for broken in ({"svc": {"db": {**sources["svc"]["db"], "member": "SnapshotIdentifier"}}},
                   {"svc": {"db": {**sources["svc"]["db"], "byArn": "no"}}},
                   {"svc": {"pair": sources["svc"]["db"]}},
                   {"svc": {"db": {**sources["svc"]["db"], "layouts": {}}}},
                   {"svc": {"db": {**sources["svc"]["db"], "layouts": {"svc": {"records": {}, "members": {}}}}}},
                   {"svc": {}}):
        assert not r._valid_record_sources(broken, LISTING_FORMATS, LISTING_OPERATIONS)
    moved = {"svc": {"db": {**sources["svc"]["db"], "records": "Snapshots"}}}
    assert r._botocore_record_sources(moved, {}, {"svc": ["svc"]}, tmp_path)



def test_a_records_layout_is_the_element_each_member_its_list_entries_and_the_members_it_holds_are_written_in():
    shapes = {"String": {"type": "string"},
              "Cluster": {"type": "structure", "members": {
                  "ClusterIdentifier": {"shape": "String"},
                  "ClusterMembers": {"shape": "ClusterMemberList"},
                  "vpc": {"shape": "String", "locationName": "vpcId"},
                  "Tags": {"shape": "TagList", "locationName": "tagSet"},
                  "Attributes": {"shape": "AttributeMap"},
                  "Flat": {"shape": "FlatList"},
                  "FlatNamed": {"shape": "FlatList", "locationName": "flatEntry"},
                  "FlatEntries": {"shape": "FlatNamedList"},
                  "Parent": {"shape": "Cluster"}}},
              "ClusterMember": {"type": "structure", "members": {"InstanceIdentifier": {"shape": "String"}}},
              "ClusterMemberList": {"type": "list",
                                    "member": {"shape": "ClusterMember", "locationName": "ClusterMember"}},
              "Tag": {"type": "structure", "members": {"Key": {"shape": "String", "locationName": "key"}}},
              "TagList": {"type": "list", "member": {"shape": "Tag", "locationName": "item"}},
              "AttributeMap": {"type": "map", "key": {"shape": "String"}, "value": {"shape": "String"}},
              "FlatList": {"type": "list", "member": {"shape": "String"}, "flattened": True},
              "FlatNamedList": {"type": "list", "member": {"shape": "String", "locationName": "Entry"},
                                "flattened": True}}
    assert r._record_layout(shapes, "Cluster") == {
        "ClusterIdentifier": {},
        "ClusterMembers": {"item": "ClusterMember", "members": {"InstanceIdentifier": {}}},
        "vpc": {"element": "vpcId"},
        "Tags": {"element": "tagSet", "item": "item", "members": {"Key": {"element": "key"}}},
        "Attributes": {"map": True},
        # A flattened list's entries stand in the record under the entry's name, else the list's own element.
        "Flat": {"item": "Flat", "flattened": True},
        "FlatNamed": {"element": "flatEntry", "item": "flatEntry", "flattened": True},
        "FlatEntries": {"item": "Entry", "flattened": True},
        # A structure holding its own shape is not laid out again where it holds it.
        "Parent": {}}
    assert r._valid_layout(r._record_layout(shapes, "Cluster"))
    assert not r._valid_layout({"Tags": {"item": ""}}) and not r._valid_layout({"Tags": {"flattened": False}})


def test_what_aws_holds_of_a_record_beyond_its_listing_is_each_field_its_emulator_stores_as_the_members_it_is(
        tmp_path, monkeypatch):
    emulator = tmp_path / "rds-emulator-records.json"
    emulator.write_text(json.dumps({"modules": {"state/snapshots.rs": [
        {"name": "DbSnapshotRecord", "fields": [
            {"name": "snapshot_identifier", "type": "String"},
            {"name": "engine", "type": "String"},
            {"name": "db_instance_class", "type": "String",
             "doc": "`DBInstanceClass` of the instance the snapshot was taken from"},
            {"name": "kms_key_id", "type": "Option<String>"}]},
        {"name": "DbClusterSnapshotRecord", "fields": [
            {"name": "db_instance_class", "type": "Option<String>",
             "doc": "`DBClusterInstanceClass` of the cluster the snapshot was taken from, which is the class a DB "
                    "instance restored from this snapshot is provisioned with"}]}]}}))
    monkeypatch.setattr(r, "HELD_RECORD_SOURCES", {"rds": emulator})
    layout = {"records": {"item": "member"}, "members": {}}
    sources = {
        "snapshot": {"shape": "DBSnapshot", "layouts": {"rds": {**layout, "members": {
            "DBSnapshotIdentifier": {}, "Engine": {}, "KmsKeyId": {}}}}},
        "cluster-snapshot": {"shape": "DBClusterSnapshot", "layouts": {"rds": {**layout, "members": {
            "DBClusterSnapshotIdentifier": {}}}}},
        "db": {"shape": "DBInstance", "layouts": {"rds": {**layout, "members": {
            "DBInstanceClass": {}, "DBClusterInstanceClass": {}, "KMSKeyId": {}}}}}}
    # A field the listing reports, case aside (`kms_key_id`), or named for no member of the records, holds nothing
    # more; one the listing does not report is held as each member its name and its documentation give.
    assert r.held_records("rds", sources) == {
        "cluster-snapshot": [["DBClusterInstanceClass", "DBInstanceClass"]],
        "snapshot": [["DBInstanceClass"]]}
    assert r.held_records("ec2", sources) == {}
    assert r._valid_held([["DBInstanceClass"]]) and not r._valid_held([["b", "a"]]) and not r._valid_held([])


def test_what_aws_documents_a_record_holding_beyond_its_listing_and_its_emulator_is_held_as_measured(monkeypatch):
    layout = {"records": {"item": "member"}, "members": {}}
    sources = {
        "auto-backup": {"shape": "DBInstanceAutomatedBackup", "layouts": {"rds": {**layout, "members": {
            "DBInstanceAutomatedBackupsArn": {}, "Engine": {}}}}},
        "snapshot": {"shape": "DBSnapshot", "layouts": {"rds": {**layout, "members": {"DBSnapshotIdentifier": {}}}}},
        "db": {"shape": "DBInstance", "layouts": {"rds": {**layout, "members": {"DBInstanceClass": {}}}}}}
    emulated = {"snapshot": [["DBInstanceClass"]]}
    evidence = "the guide (https://docs.aws.amazon.com/guide.html): 'They also include your DB instance class'"
    monkeypatch.setattr(r, "MEASURED_HELD", {"rds": {"auto-backup": ([["DBInstanceClass"]], evidence)}})
    monkeypatch.setattr(r, "held_records", lambda namespace, given: emulated if namespace == "rds" else {})
    assert r.measured_held("rds", sources, emulated) == {"auto-backup": [["DBInstanceClass"]]}
    # What the emulator gives and what is measured are held together, each type's fields sorted.
    assert r.record_held("rds", sources) == {"auto-backup": [["DBInstanceClass"]], "snapshot": [["DBInstanceClass"]]}
    assert r.record_held("ec2", sources) == {}
    # Refused: a field the listing reports (case aside), one the emulator gives, a member no record reports, a type no
    # listing reports records of, and evidence with no link.
    for entries, refusal in (
            ({"auto-backup": ([["engine"]], evidence)}, "which its listing reports"),
            ({"snapshot": ([["DBInstanceClass"]], evidence)}, "which AWS's emulator gives"),
            ({"auto-backup": ([["DBName"]], evidence)}, "which no record of rds reports"),
            ({"cluster": ([["DBInstanceClass"]], evidence)}, "which no listing reports records of"),
            ({"auto-backup": ([["DBInstanceClass"]], "the guide says so")}, "cites no https:// link")):
        monkeypatch.setattr(r, "MEASURED_HELD", {"rds": entries})
        with pytest.raises(ValueError, match=refusal):
            r.measured_held("rds", sources, emulated)


def test_the_measured_held_fields_cite_aws_documentation_and_are_needed():
    for namespace, entries in r.MEASURED_HELD.items():
        for kind, (groups, evidence) in entries.items():
            assert "https://docs.aws.amazon.com/" in evidence, (namespace, kind)
            assert groups and all(group == sorted(group) for group in groups), (namespace, kind)


def test_a_type_two_listing_operations_name_by_members_their_records_are_named_for_has_no_record_source(tmp_path):
    service = listing_model()
    # A second listing of instances by the same member: which one the records are read from is not told.
    service["operations"]["DescribeInstancesAgain"] = dict(service["operations"]["DescribeInstances"])
    write_models(tmp_path, {"svc": service})
    document = listing_reference()
    document["Actions"].append({**next(action for action in document["Actions"]
                                       if action["Name"] == "DescribeInstances"), "Name": "DescribeInstancesAgain"})
    operations = {**LISTING_OPERATIONS, "svc:DescribeInstancesAgain": LISTING_OPERATIONS["svc:DescribeInstances"]}
    sources = r.record_sources([document], operations, LISTING_FORMATS, {"svc": ["svc"]}, tmp_path)
    assert "db" not in sources["svc"] and "snapshot" in sources["svc"]


def test_a_member_a_type_is_resolved_through_names_the_record_listed_with_it_and_the_arn_its_operations_name(
        tmp_path):
    write_models(tmp_path, {"svc": listing_model()})
    records = r.through_records([listing_reference()], LISTING_OPERATIONS, {"svc": ["svc"]}, tmp_path)
    assert records == {"svc": {"TaskIdentifier": {
        "operation": "DescribeTasks", "records": "Tasks", "shape": "Task", "arn": "SourceArn",
        "layouts": {"svc": {"records": {"item": "member"}, "members": {"TaskIdentifier": {}, "SourceArn": {}}}}}}}
    assert r._valid_through_records(records, LISTING_OPERATIONS)
    assert r._botocore_record_sources({}, records, {"svc": ["svc"]}, tmp_path) == []
    # Its operations name the snapshot's ARN by no member: the record holds nothing the type is read from.
    unnamed = {operation: {"resources": [row for row in entry["resources"] if "arn" not in row]}
               for operation, entry in LISTING_OPERATIONS.items()}
    assert r.through_records([listing_reference()], unnamed, {"svc": ["svc"]}, tmp_path) == {}
    for broken in ({"svc": {"OtherIdentifier": records["svc"]["TaskIdentifier"]}},
                   {"svc": {"TaskIdentifier": {**records["svc"]["TaskIdentifier"], "arn": ""}}}, {"svc": {}}):
        assert not r._valid_through_records(broken, LISTING_OPERATIONS)


def test_an_operation_making_or_using_a_type_is_a_dry_run_where_its_request_has_a_dry_run_flag(tmp_path):
    service = model({"MakeThing": {"DryRun": "Boolean"}, "UseThing": {"DryRun": "String"}, "AllocateThing": {},
                     "ReadThing": {"DryRun": "Boolean"}})
    service["shapes"]["Boolean"] = {"type": "boolean"}
    write_models(tmp_path, {"svc": service})
    operations = {"svc:MakeThing": {"resources": [{"type": "thing", "made": True}]},
                  # Its DryRun is no flag.
                  "svc:UseThing": {"resources": [{"type": "thing", "used": True}]},
                  # Its request has no DryRun: served for its authorization, it would make what it makes.
                  "svc:AllocateThing": {"resources": [{"type": "thing", "made": True}]},
                  # It makes and uses nothing.
                  "svc:ReadThing": {"resources": [{"type": "thing"}]},
                  "unread:MakeThing": {"resources": [{"type": "thing", "made": True}]}}
    assert r.dry_runs(operations, {"svc": ["svc"]}, tmp_path) == ["svc:MakeThing"]
    assert r._valid_dry_runs(["svc:MakeThing"], operations)
    for broken in (["svc:ReadThing"], ["svc:UseThing", "svc:MakeThing"], ["svc:MakeThing", "svc:MakeThing"],
                   {"svc:MakeThing": True}):
        assert not r._valid_dry_runs(broken, operations)


RDS_FORMATS = {
    "cluster": "arn:${Partition}:rds:${Region}:${Account}:cluster:${DbClusterInstanceName}",
    "db": "arn:${Partition}:rds:${Region}:${Account}:db:${DbInstanceName}",
    "global-cluster": "arn:${Partition}:rds::${Account}:global-cluster:${GlobalCluster}",
    "proxy-endpoint": "arn:${Partition}:rds:${Region}:${Account}:db-proxy-endpoint:${DbProxyEndpointId}",
    "data-group": "arn:${Partition}:rds:${Region}:${Account}:data-group:${DataGroupResourceId}",
}
RDS_EXAMPLES = [
    # A member naming no type, an ARN of one type in one example and of another in the next.
    {"operation": "CreateBlueGreenDeployment", "page": "create-blue-green-deployment.rst",
     "request": {"Source": "arn:aws:rds:us-east-1:123456789012:db:my-db-instance"}, "response": None},
    {"operation": "CreateBlueGreenDeployment", "page": "create-blue-green-deployment.rst",
     "request": {"Source": "arn:aws:rds:us-east-1:123456789012:cluster:my-aurora-mysql-cluster"}, "response": None},
    # A field beside the ARN holding its one variable of its own fills it.
    {"operation": "CreateGlobalCluster", "page": "create-global-cluster.rst",
     "request": {"GlobalClusterIdentifier": "myglobalcluster"},
     "response": {"GlobalCluster": {"GlobalClusterIdentifier": "myglobalcluster",
                                    "GlobalClusterArn": "arn:aws:rds::123456789012:global-cluster:myglobalcluster",
                                    "Engine": "aurora-mysql"}}},
    # A member whose value the ARN's object holds in a field of its name, none of the ARN's variables, finds it.
    {"operation": "ModifyDBProxyEndpoint", "page": "modify-db-proxy-endpoint.rst",
     "request": {"DBProxyEndpointName": "proxyEndpoint", "Engine": "aurora-mysql"},
     "response": {"DBProxyEndpoint": {"DBProxyEndpointName": "proxyEndpoint", "Engine": "aurora-mysql",
                                      "DBProxyEndpointArn": "arn:aws:rds:us-east-1:123456789012:db-proxy-endpoint:"
                                                            "prx-endpoint-0123a01b12345c0ab"}}},
    # A member naming a data group reaches the cluster its object identifies.
    {"operation": "DeleteDataGroup", "page": "aurora-data-groups-deleting.html",
     "request": {"DataGroupIdentifier": "dg-1"},
     "response": {"DataGroupIdentifier": "dg-1", "DBClusterIdentifier": "my-cluster",
                  "DataGroupArn": "arn:aws:rds:us-east-1:111122223333:data-group:dg-1"}},
]


@pytest.fixture
def rds_examples(tmp_path, monkeypatch):
    source = tmp_path / "cli-examples.json"
    source.write_text(json.dumps({"namespaces": {"rds": {"client": "rds", "examples": RDS_EXAMPLES}}}),
                      encoding="utf-8")
    monkeypatch.setattr(r, "CLI_EXAMPLE_SOURCES", {"rds": source})
    monkeypatch.setattr(r, "_EXAMPLE_EVIDENCE", {})
    return source


def test_the_examples_show_what_each_member_holds_fills_finds_and_reaches(rds_examples):
    evidence = r.example_evidence("rds", RDS_FORMATS)
    assert evidence.arns["Source"] == {"cluster", "db"}
    assert evidence.arns["GlobalClusterArn"] == {"global-cluster"}
    assert evidence.fills["global-cluster"] == {"GlobalClusterIdentifier": "GlobalCluster"}
    # The `Engine` a create's answer gives back names nothing, so finds nothing.
    assert evidence.finds["proxy-endpoint"] == {"DBProxyEndpointName"}
    assert ("data-group", "cluster") in evidence.throughs["DataGroupIdentifier"]
    # A namespace the examples are not granted for has no evidence.
    assert r.example_evidence("svc", FORMATS) is None


def test_a_member_no_resource_reads_is_read_as_the_examples_show(rds_examples):
    models = {"rds": model({"CreateBlueGreenDeployment": {"Source": "String"},
                            "FailoverGlobalCluster": {"GlobalClusterIdentifier": "String"},
                            "ModifyDBProxyEndpoint": {"DBProxyEndpointName": "String"},
                            "ModifyDataGroup": {"DataGroupIdentifier": "String"}}, protocol="query")}
    assert r.with_examples([], "rds:CreateBlueGreenDeployment", ["cluster", "db"], RDS_FORMATS, models) == [
        {"types": ["cluster", "db"], "arn": "Source"}]
    assert r.with_examples([], "rds:FailoverGlobalCluster", ["global-cluster"], RDS_FORMATS, models) == [
        {"type": "global-cluster", "fill": {"GlobalCluster": "GlobalClusterIdentifier"}}]
    assert r.with_examples([], "rds:ModifyDBProxyEndpoint", ["proxy-endpoint"], RDS_FORMATS, models) == [
        {"type": "proxy-endpoint", "fill": {}, "find": ["DBProxyEndpointName"]}]
    # A data group the action does not act on names the cluster it does.
    assert r.with_examples([], "rds:ModifyDataGroup", ["cluster"], RDS_FORMATS, models) == [
        {"types": ["cluster"], "through": "DataGroupIdentifier"}]
    # A type a resource already names is not named again.
    named = [{"type": "global-cluster", "fill": {"GlobalCluster": "GlobalClusterIdentifier"}}]
    assert r.with_examples(named, "rds:FailoverGlobalCluster", ["global-cluster"], RDS_FORMATS, models) == named


def test_the_examples_are_written_by_their_own_fetcher():
    assert set(r.CLI_EXAMPLE_FETCHERS) == set(r.CLI_EXAMPLE_SOURCES)
    for namespace, path in r.CLI_EXAMPLE_SOURCES.items():
        assert r.CLI_EXAMPLE_FETCHERS[namespace].OUTPUT == path


@pytest.mark.parametrize("documentation,expected", [
    ("<p>The cluster to fail over to. Use the Amazon Resource Name (ARN) for the identifier so that Aurora can "
     "locate the cluster in its Amazon Web Services Region.</p>", True),
    ("<p>The Amazon Resource Name (ARN) to use as the primary cluster of the global database.</p>", True),
    ("<p>The cluster to fail over to. Use the name for the identifier.</p>", False),
    ("<p>The primary cluster. The Amazon Resource Name (ARN) to use as it.</p>", False),
])
def test_an_arn_sentence_on_how_to_name_the_resource_identifies_it(documentation, expected):
    modeled = model({"FailoverGlobalCluster": {"TargetDbClusterIdentifier": "String"}}, protocol="query")
    modeled["shapes"]["FailoverGlobalClusterIn"]["members"]["TargetDbClusterIdentifier"]["documentation"] = (
        documentation)
    result = r.with_documented("svc:FailoverGlobalCluster", ["thing", "pool"], FORMATS, {"svc": modeled}, [])
    assert result == ([{"types": ["thing", "pool"], "arn": "TargetDbClusterIdentifier"}] if expected else [])


def test_the_one_call_a_cloud_control_create_handler_makes_is_the_call_making_the_resource(tmp_path, monkeypatch):
    source = tmp_path / "cloudcontrol-handler-calls.json"
    source.write_text(json.dumps({"types": {
        "AWS::Svc::Thing": {"calls": {"create": ["svc:CreateThing"], "delete": ["svc:DeleteThing"]}},
        # A handler making several calls makes some only for some requests: none is read as the one making it.
        "AWS::Svc::Stream": {"calls": {"create": ["svc:CreateStream", "svc:TagStream"]}},
        # A call the table gives no resources of is not the table's.
        "AWS::Svc::Api": {"calls": {"create": ["svc:POST"]}},
        "AWS::Svc::Other": {"calls": {"delete": ["svc:DeleteOther"]}}}}), encoding="utf-8")
    monkeypatch.setattr(r.fetch_cloudcontrol_handler_calls, "OUTPUT", source)
    operations = {name: {} for name in ("svc:CreateThing", "svc:DeleteThing", "svc:CreateStream", "svc:TagStream")}
    assert r.create_calls(operations) == ["svc:CreateThing"]
    assert r._valid_create_calls(["svc:CreateThing"], operations)
    assert not r._valid_create_calls(["svc:POST"], operations)
    assert not r._valid_create_calls(["svc:DeleteThing", "svc:CreateThing"], operations)


NEW_VERB_TABLE = {"New": {"group": "Common Verbs", "alias": "n", "action": "Creates a resource.",
                          "avoid": ["Create"]}}


def test_a_cmdlet_named_new_makes_what_its_noun_names_in_its_service_s_configuration(tmp_path, monkeypatch):
    service = model({"RunThing": {}, "BundleThing": {}, "DescribeThing": {}})
    service["metadata"]["serviceId"] = "Svc"
    write_models(tmp_path, {"svc": service})
    source = tmp_path / "powershell-service-operations.json"
    source.write_text(json.dumps({"services": {
        "svc.xml": {"ServiceId": "Svc", "operations": {
            "RunThing": {"Verb": "New", "Noun": "Thing"},
            # What a cmdlet named New makes is its noun, not what the operation's name names.
            "BundleThing": {"Verb": "New", "Noun": "ThingBundle"},
            "DescribeThing": {"Verb": "Get", "Noun": "Thing"},
            # An operation the model does not have is none of the namespace's.
            "CreateGone": {"Verb": "New", "Noun": "Gone"}}},
        # The configuration of another service, or of none, says nothing of this one's.
        "other.xml": {"ServiceId": "Other", "operations": {"DescribeThing": {"Verb": "New", "Noun": "Thing"}}},
        "blank.xml": {"operations": {"DescribeThing": {"Verb": "New", "Noun": "Thing"}}}},
        "verbs": NEW_VERB_TABLE}), encoding="utf-8")
    monkeypatch.setattr(r.fetch_powershell_service_operations, "OUTPUT", source)
    assert r.powershell_creates({"svc": ["svc"]}, tmp_path) == {"svc:BundleThing": {"ThingBundle"},
                                                               "svc:RunThing": {"Thing"}}
    # A table of the approved verbs giving no `New` fails the build.
    source.write_text(json.dumps({"services": {}, "verbs": {"Get": NEW_VERB_TABLE["New"]}}), encoding="utf-8")
    with pytest.raises(ValueError, match="give no New"):
        r.powershell_creates({"svc": ["svc"]}, tmp_path)


def test_what_an_operation_makes_is_read_from_each_source_and_a_measured_one_quotes_botocore(tmp_path, monkeypatch):
    service = model({"RunThing": {}, "StartJob": {}, "PutHook": {}})
    service["metadata"]["serviceId"] = "Svc"
    service["operations"]["StartJob"]["documentation"] = "<p>Starts a <code>Job</code>, a new one.</p>"
    service["operations"]["RunThing"]["documentation"] = "<p>Runs a new thing.</p>"
    write_models(tmp_path, {"svc": service})
    powershell = tmp_path / "powershell-service-operations.json"
    powershell.write_text(json.dumps({"services": {"svc.xml": {"ServiceId": "Svc", "operations": {
        "RunThing": {"Verb": "New", "Noun": "Thing"}}}}, "verbs": NEW_VERB_TABLE}), encoding="utf-8")
    handlers = tmp_path / "cloudcontrol-handler-calls.json"
    handlers.write_text(json.dumps({"types": {"AWS::Svc::Hook": {"calls": {"create": ["svc:PutHook"]}}}}),
                        encoding="utf-8")
    monkeypatch.setattr(r.fetch_powershell_service_operations, "OUTPUT", powershell)
    monkeypatch.setattr(r.fetch_cloudcontrol_handler_calls, "OUTPUT", handlers)
    monkeypatch.setattr(r, "MEASURED_CREATES", {"svc:StartJob": "Starts a Job, a new one."})
    assert REAL_CREATIONS({"svc": ["svc"]}, tmp_path) == {
        "svc:PutHook": ("Hook",), "svc:RunThing": ("Thing",), "svc:StartJob": ("Job",)}
    # A sentence botocore does not document is refused, and so is an entry the generated sources give already.
    monkeypatch.setattr(r, "MEASURED_CREATES", {"svc:StartJob": "Starts a new job."})
    with pytest.raises(ValueError, match="quotes svc:StartJob on what botocore does not document"):
        REAL_CREATIONS({"svc": ["svc"]}, tmp_path)
    monkeypatch.setattr(r, "MEASURED_CREATES", {"svc:RunThing": "Runs a new thing."})
    with pytest.raises(ValueError, match="gives svc:RunThing, which the generated sources give"):
        REAL_CREATIONS({"svc": ["svc"]}, tmp_path)


def test_what_an_operation_makes_is_what_the_build_read_for_it(monkeypatch):
    monkeypatch.setattr(r, "_CREATED", {"svc:RunThing": ("Thing", "ThingBundle")})
    assert REAL_MADE_BY("svc:RunThing") == ("Thing", "ThingBundle")
    assert REAL_MADE_BY("svc:DescribeThing") == ()


def test_a_token_a_create_answers_in_the_summary_of_what_it_made_names_the_types_through_the_service():
    shapes = {"String": {"type": "string"}, "LockToken": {"type": "string"},
              "Summary": {"type": "structure", "members": {"Name": {"shape": "String"},
                                                           "LockToken": {"shape": "LockToken"}}},
              "Out": {"type": "structure", "members": {"Summary": {"shape": "Summary"}}},
              "UpdateIn": {"type": "structure", "required": ["LockToken"],
                           "members": {"LockToken": {"shape": "LockToken"}}}}
    created = {"svc": {"metadata": {"apiVersion": "2020-01-01", "protocol": "json"}, "shapes": shapes,
                       "operations": {"CreateAcl": {"output": {"shape": "Out"}},
                                      "UpdateAcl": {"input": {"shape": "UpdateIn"}}}}}
    # WAFV2's CreateWebACL answers its `Summary.LockToken`, which its UpdateWebACL sends.
    assert r.with_answered_token([], "svc:UpdateAcl", ["acl"], created) == [{"types": ["acl"], "through": "LockToken"}]
    # One no create answers, in its summary or at the top, names nothing.
    described = {"svc": {**created["svc"], "operations": {"DescribeAcl": {"output": {"shape": "Out"}},
                                                          "UpdateAcl": {"input": {"shape": "UpdateIn"}}}}}
    assert r.with_answered_token([], "svc:UpdateAcl", ["acl"], described) == []
