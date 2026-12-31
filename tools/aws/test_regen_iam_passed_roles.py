"""Tests for regen_iam_passed_roles.

Run with: pytest tools/aws -q  (or: make iam-passed-roles-test)
"""
from __future__ import annotations

import json

import pytest

import regen_iam_passed_roles as r


def reference(namespace: str, operations: dict[str, list[str] | None], clients: dict[str, list[str]] | None = None) -> dict:
    """A Service Reference document. Each operation maps to the services it passes a role to, or to None
    when it lists no iam:PassRole; `clients` gives an operation's SDK clients, the namespace by default."""
    entries = []
    for name, services in operations.items():
        authorized = [{"Service": namespace, "Name": name}]
        if services is not None:
            authorized.append({"Service": "iam", "Name": "PassRole",
                               "Context": {"iam:PassedToService": [s + ".amazonaws.com" for s in services]}})
        sdk = [{"Name": c, "Method": name, "Package": "Boto3"} for c in (clients or {}).get(name, [namespace])]
        entries.append({"Name": name, "AuthorizedActions": authorized, "SDK": sdk})
    return {"Name": namespace, "Operations": entries}


PASSING = {"action": "iam:PassRole", "serviceKey": "iam:PassedToService"}


def model(operations: dict[str, dict], shapes: dict[str, dict], protocol: str = "json") -> dict:
    """A botocore model whose operations take the input shape each names."""
    return {"metadata": {"protocol": protocol},
            "operations": {name: {"input": {"shape": shape}} for name, shape in operations.items()},
            "shapes": {"String": {"type": "string"}, **shapes}}


def structure(**members) -> dict:
    return {"type": "structure", "members": {name: ({"shape": spec} if isinstance(spec, str) else spec)
                                             for name, spec in members.items()}}


@pytest.fixture
def corrections(monkeypatch):
    """No corrections at all, so a test sees the rule alone and sets what it needs."""
    for name in ("NOT_READ", "ROLE_SOURCES"):
        monkeypatch.setattr(r, name, {})
    r._role_document.cache_clear()
    monkeypatch.setattr(r, "NAMESPACES", ("svc",))
    # No REST models, so each operation is read under the namespace the reference lists it in.
    monkeypatch.setattr(r, "rest_scopes", lambda data: {})
    return monkeypatch


# --------------------------------------------------------------------------- #
# The Service Reference
# --------------------------------------------------------------------------- #
def test_only_operations_listing_pass_role_are_kept_with_their_services_and_clients():
    found = r.passed_role_operations([reference("svc", {"CreateThing": ["svc", "other"], "GetThing": None},
                                                {"CreateThing": ["svc", "svcv2"]})])
    assert found == {"svc:CreateThing": {"passedTo": ["other", "svc"], "clients": ["svc", "svcv2"]}}


def test_a_pass_role_with_no_service_passes_to_none():
    document = reference("svc", {"CreateGroup": []})
    assert r.passed_role_operations([document])["svc:CreateGroup"]["passedTo"] == []


def test_a_passed_to_service_that_is_no_principal_is_a_malformed_response():
    document = reference("svc", {"CreateThing": ["svc"]})
    document["Operations"][0]["AuthorizedActions"][1]["Context"]["iam:PassedToService"] = ["svc"]
    with pytest.raises(ValueError, match="service principal"):
        r.passed_role_operations([document])


def test_an_unusable_namespace_is_rejected():
    with pytest.raises(ValueError, match="not usable"):
        r.passed_role_operations([reference("svc", {"CreateThing": ["svc"]}),
                                  {"Name": "Not A Namespace", "Operations": []}])


def test_the_action_passing_a_role_is_the_one_the_reference_gives_the_key_naming_its_service():
    assert r.role_passing([reference("svc", {"CreateThing": ["svc"], "GetThing": None})]) == PASSING


def test_a_reference_giving_another_context_key_leaves_no_one_action_passing_a_role():
    document = reference("svc", {"CreateThing": ["svc"]})
    document["Operations"][0]["AuthorizedActions"].append({"Service": "svc", "Name": "Tag",
                                                           "Context": {"svc:Other": ["x"]}})
    with pytest.raises(ValueError, match="not one key of one action"):
        r.role_passing([document])
    with pytest.raises(ValueError, match="not one key of one action"):
        r.role_passing([reference("svc", {"GetThing": None})])


def test_an_operation_of_a_rest_client_is_read_under_the_namespace_its_requests_are_authorized_under():
    # OpenSearch Service's CreateDomain: the reference lists the opensearch client's operations in an opensearch
    # document, while the client signs as es, as Floci's route authorizes it.
    found = r.under_route_scopes(r.passed_role_operations([
        reference("opensearch", {"CreateDomain": ["es"], "CreateBoth": ["x"]},
                  {"CreateDomain": ["opensearch"], "CreateBoth": ["opensearch", "other"]}),
        reference("es", {"CreateDomain": ["y"], "CreateOwn": []}, {"CreateDomain": ["es"], "CreateOwn": []})]),
        {"opensearch": "es", "es": "es"})
    assert found == {
        # Joined with the es document's operation of the same name, its services and clients both.
        "es:CreateBoth": {"passedTo": ["x"], "clients": ["opensearch"]},
        "es:CreateDomain": {"passedTo": ["es", "y"], "clients": ["es", "opensearch"]},
        # An operation the reference lists for no client stays where it is listed.
        "es:CreateOwn": {"passedTo": [], "clients": []},
        # A client Floci reads no REST routes for keeps the operation under the namespace it is listed in.
        "opensearch:CreateBoth": {"passedTo": ["x"], "clients": ["other"]},
    }


# --------------------------------------------------------------------------- #
# botocore: the members that name a role
# --------------------------------------------------------------------------- #
def test_a_member_is_a_role_by_its_name_when_it_holds_a_string():
    m = model({"Op": "In"}, {
        "In": structure(Role="String", ServiceRoleArn="String", IamRoleName="String", IamRoles="Roles",
                        RoleARNUpdate="String", serviceRoleOverride="String", RoleSessionName="String",
                        AmbiguousRoleResolution="String", RoleCount="Integer", Name="String"),
        "Roles": {"type": "list", "member": {"shape": "String"}},
        "Integer": {"type": "integer"},
    })
    assert r.role_members(m, "Op") == {"Role": False, "ServiceRoleArn": False, "IamRoleName": True,
                                       "IamRoles[]": False, "RoleARNUpdate": False, "serviceRoleOverride": False}


def test_an_enum_names_no_role():
    m = model({"Op": "In"}, {"In": structure(role="RoleType"), "RoleType": {"type": "string", "enum": ["ADMIN"]}})
    assert r.role_members(m, "Op") == {}


def test_nested_lists_maps_and_named_list_members_are_written_as_steps():
    m = model({"Op": "In"}, {
        "In": structure(Rule="Rule", Roles="RoleMap", Associated="Associated"),
        "Rule": structure(Actions="Actions"),
        "Actions": {"type": "list", "member": {"shape": "Action"}},
        "Action": structure(S3Action="S3Action"),
        "S3Action": structure(IamRoleArn="String"),
        "RoleMap": {"type": "map", "key": {"shape": "String"}, "value": {"shape": "String"}},
        "Associated": {"type": "list", "member": {"shape": "Assoc", "locationName": "AssociatedRole"}},
        "Assoc": structure(RoleArn="String"),
    }, protocol="query")
    assert r.role_members(m, "Op") == {"Rule.Actions[].S3Action.IamRoleArn": False, "Roles{}": False,
                                       "Associated[AssociatedRole].RoleArn": False}


def test_a_member_serialized_under_another_name_is_written_under_it():
    m = model({"Op": "In"}, {"In": structure(RoleArn={"shape": "String", "locationName": "roleArn"})})
    assert r.role_members(m, "Op") == {"roleArn": False}


def test_an_ec2_request_s_members_go_by_their_capitalized_location_or_query_names():
    # EC2's Query protocol capitalizes a member's locationName, and a queryName gives way to nothing.
    m = model({"Op": "In"}, {
        "In": structure(Config={"shape": "Config", "locationName": "spotConfig"},
                        Profile={"shape": "Profile", "locationName": "iamInstanceProfile"}),
        "Config": structure(FleetRoleArn={"shape": "String", "locationName": "fleetRoleArn",
                                          "queryName": "IamFleetRoleArn"}),
        "Profile": structure(Arn={"shape": "String", "locationName": "arn"}),
    }, protocol="ec2")
    assert r.role_members(m, "Op", vendored={("Profile", "Arn"): ("",)}) == {
        "SpotConfig.IamFleetRoleArn": False, "IamInstanceProfile.Arn": False}
    # The vendored role source finds a member by the path it is written under.
    assert r._walk(m, "Op", "IamInstanceProfile.Arn")[:2] == ("Profile", "Arn")


def test_a_member_bound_to_the_uri_a_header_or_the_query_string_is_not_read():
    m = model({"Op": "In"}, {"In": structure(RoleArn={"shape": "String", "location": "uri"},
                                             BodyRoleArn="String")}, protocol="rest-json")
    assert r.role_members(m, "Op") == {"BodyRoleArn": False}


def test_a_payload_member_is_the_body():
    m = model({"Op": "In"}, {"In": {"type": "structure", "payload": "Config",
                                    "members": {"Config": {"shape": "Config"}}},
                             "Config": structure(RoleArn="String")}, protocol="rest-json")
    assert r.role_members(m, "Op") == {"RoleArn": False}


@pytest.mark.parametrize("documentation", [
    "The name or Amazon Resource Name (ARN) of the IAM role associated with this job.",
    "The short name or full Amazon Resource Name (ARN) of the IAM role.",
    "The IAM role or Amazon Resource Name (ARN) of an IAM role used by the new crawler.",
    "The name of a service role for this build.",
])
def test_documentation_saying_a_member_takes_a_name_marks_it_by_name(documentation):
    m = model({"Op": "In"}, {"In": structure(Role={"shape": "String", "documentation": documentation})})
    assert r.role_members(m, "Op") == {"Role": True}


def test_an_amazon_resource_name_alone_takes_no_name():
    m = model({"Op": "In"}, {"In": structure(RoleArn={"shape": "String", "documentation":
                                                      "The Amazon Resource Name of the IAM role assumed."})})
    assert r.role_members(m, "Op") == {"RoleArn": False}


def test_a_pattern_that_only_admits_an_arn_takes_no_name():
    m = model({"Op": "In"}, {"In": structure(ExecutionRoleArn={"shape": "RoleArn", "documentation":
                                                               "The name of the IAM execution role."}),
                             "RoleArn": {"type": "string", "pattern": "arn:.+:iam::[0-9]{12}:role/.+"}})
    assert r.role_members(m, "Op") == {"ExecutionRoleArn": False}


def test_a_model_whose_requests_are_not_read_has_no_members():
    # A protocol botocore might add, which PassedRoles has no reading of.
    m = model({"Op": "In"}, {"In": structure(RoleArn="String")}, protocol="smithy-rpc-v3")
    assert r.role_members(m, "Op") == {}


def test_an_xml_body_is_read_below_its_payload_by_the_names_its_members_are_serialized_under():
    # S3's PutBucketReplication: the Role of the ReplicationConfiguration its body is, not the URI's bucket.
    m = model({"Op": "In"}, {"In": {"type": "structure", "payload": "Configuration", "members": {
                                 "Bucket": {"shape": "String", "location": "uri", "locationName": "Bucket"},
                                 "Configuration": {"shape": "Configuration", "locationName": "Configuration"}}},
                             "Configuration": structure(Role="String", Targets={"shape": "Targets",
                                                                                "locationName": "Target"}),
                             "Targets": {"type": "list", "member": {"shape": "Target"}},
                             "Target": structure(RoleArn="String")}, protocol="rest-xml")
    assert r.role_members(m, "Op") == {"Role": False, "Target[].RoleArn": False}


@pytest.mark.parametrize("nesting", [{"type": "list", "member": {"shape": "Target"}, "flattened": True},
                                     {"type": "map", "key": {"shape": "String"}, "value": {"shape": "Target"}}])
def test_an_xml_role_member_reached_through_a_map_or_a_flattened_list_fails(nesting):
    shapes = {"In": structure(Targets="Targets"), "Targets": nesting, "Target": structure(RoleArn="String")}
    with pytest.raises(ValueError, match="which PassedRoles does not read in an XML body"):
        r.role_members(model({"Op": "In"}, shapes, protocol="rest-xml"), "Op")
    # A JSON body nests them as the paths do.
    assert len(r.role_members(model({"Op": "In"}, shapes), "Op")) == 1


def test_a_map_of_lists_is_written_one_step_after_another_and_read_back():
    # AppConfig's CreateExtension: the RoleArn of each action of each action point.
    shapes = {"In": structure(Actions="ActionsMap"),
              "ActionsMap": {"type": "map", "key": {"shape": "Point"}, "value": {"shape": "ActionList"}},
              "Point": {"type": "string", "enum": ["ON_DEPLOYMENT_START"]},
              "ActionList": {"type": "list", "member": {"shape": "Action"}},
              "Action": structure(Name="String", RoleArn="String")}
    m = model({"Op": "In"}, shapes)
    assert r.role_members(m, "Op") == {"Actions{}[].RoleArn": False}
    assert r._walk(m, "Op", "Actions{}[].RoleArn") is not None
    assert r._walk(m, "Op", "Actions{ON_DEPLOYMENT_START}[].RoleArn") is not None
    assert r._walk(m, "Op", "Actions{OTHER}[].RoleArn") is None
    assert r._walk(m, "Op", "Actions[]{}.RoleArn") is None
    assert r._walk(m, "Op", "Actions{}[][].RoleArn") is None


def test_an_xml_role_member_reached_through_a_list_of_lists_fails():
    shapes = {"In": structure(Grid="Grid"), "Grid": {"type": "list", "member": {"shape": "Row"}},
              "Row": {"type": "list", "member": {"shape": "Target"}}, "Target": structure(RoleArn="String")}
    with pytest.raises(ValueError, match="a list of lists"):
        r.role_members(model({"Op": "In"}, shapes, protocol="rest-xml"), "Op")
    assert r.role_members(model({"Op": "In"}, shapes), "Op") == {"Grid[][].RoleArn": False}


DEFINITION = model({"Op": "In"}, {"In": structure(Definition="Definition", Holder="Holder"),
                                  "Definition": {"type": "map", "key": {"shape": "Key"}, "value": {"shape": "String"}},
                                  "Key": {"type": "string", "enum": ["Name", "AssumeRole"]},
                                  "Holder": structure(SnsCallerArn="String", Name="String")})


def test_a_member_path_with_a_map_key_exists_only_for_a_key_the_enum_lists():
    assert r._walk(DEFINITION, "Op", "Definition{AssumeRole}") is not None
    assert r._walk(DEFINITION, "Op", "Definition{Missing}") is None
    assert r._walk(DEFINITION, "Op", "Definition[]") is None
    assert r._walk(DEFINITION, "Op", "Other") is None


def test_a_member_a_vendored_source_says_names_a_role_is_read_by_the_structure_holding_it():
    # Service Catalog's "The LAUNCH_ROLE key accepts role ARNs", one key of a map, and Cognito's SnsCallerArn, "the ARN
    # of the IAM role ... that Amazon Cognito will use", a member the rule's names do not reach.
    vendored = {("In", "Definition"): ("AssumeRole",), ("Holder", "SnsCallerArn"): ("",)}
    assert r.role_members(DEFINITION, "Op", vendored=vendored) == {"Definition{AssumeRole}": False,
                                                                   "Holder.SnsCallerArn": False}
    # Held by another structure, the same member is not read.
    assert r.role_members(DEFINITION, "Op", vendored={("Other", "SnsCallerArn"): ("",)}) == {}


@pytest.mark.parametrize("vendored", [{("In", "Definition"): ("Missing",)}, {("In", "Holder"): ("",)},
                                      {("Holder", "Name"): ("AssumeRole",)}])
def test_a_vendored_role_member_that_is_no_string_or_misses_its_key_fails(vendored):
    with pytest.raises(ValueError, match="its vendored role source"):
        r.role_members(DEFINITION, "Op", vendored=vendored)


# --------------------------------------------------------------------------- #
# One operation's entry
# --------------------------------------------------------------------------- #
SIMPLE = {"svc": model({"CreateThing": "In"}, {"In": structure(RoleArn="String", Roles="RoleList"),
                                               "RoleList": {"type": "list", "member": {"shape": "String"}}})}


def test_each_member_goes_to_the_one_service_the_reference_names(corrections):
    assert r.entry_for("svc:CreateThing", ["svc"], SIMPLE) == {
        "passedTo": ["svc"],
        "roles": [{"member": "RoleArn", "passedTo": "svc"}, {"member": "Roles[]", "passedTo": "svc"}]}


def test_a_role_passed_to_no_named_service_carries_none(corrections):
    assert r.entry_for("svc:CreateThing", [], SIMPLE)["roles"][0] == {"member": "RoleArn"}


CLUSTER = {"svc": model({"CreateCluster": "In"}, {"In": structure(roleArn="String", computeConfig="Compute"),
                                                  "Compute": structure(nodeRoleArn="String")})}


def role_source(corrections, tmp_path, members):
    path = tmp_path / "svc-roles.json"
    path.write_text(json.dumps({"members": members}), encoding="utf-8")
    corrections.setattr(r, "ROLE_SOURCES", {"svc": path})
    r._role_document.cache_clear()


def test_a_vendored_role_source_gives_each_member_the_service_its_role_is_for(corrections, tmp_path):
    # The request's own member by its operation, a member of a type it holds by that type, wherever it sits.
    role_source(corrections, tmp_path, [
        {"operation": "CreateCluster", "member": "roleArn", "rolePage": "cluster", "trustedBy": ["svc.amazonaws.com"]},
        {"type": "Compute", "member": "nodeRoleArn", "rolePage": "node", "trustedBy": ["other.amazonaws.com"]}])
    assert r.entry_for("svc:CreateCluster", ["other", "svc"], CLUSTER)["roles"] == [
        {"member": "computeConfig.nodeRoleArn", "passedTo": "other"}, {"member": "roleArn", "passedTo": "svc"}]


def test_a_preview_environment_s_service_takes_no_role_a_request_floci_serves_passes(corrections, tmp_path):
    # RDS's "To create an instance in the Database Preview Environment using the RDS API or the AWS CLI, use the
    # following endpoint. rds-preview.us-east-2.amazonaws.com": the reference lists rds-preview beside rds.
    with pytest.raises(ValueError, match="can go to any of"):
        r.entry_for("svc:CreateThing", ["svc", "svc-preview"], SIMPLE)
    path = tmp_path / "svc-roles.json"
    path.write_text(json.dumps({"members": [], "previews": [
        {"endpoint": "svc-preview.us-east-2.amazonaws.com", "service": "svc-preview"}]}), encoding="utf-8")
    corrections.setattr(r, "ROLE_SOURCES", {"svc": path})
    r._role_document.cache_clear()
    assert r.preview_services("svc") == {"svc-preview"}
    # The operation still lists both, as the reference does.
    assert r.entry_for("svc:CreateThing", ["svc", "svc-preview"], SIMPLE) == {
        "passedTo": ["svc", "svc-preview"],
        "roles": [{"member": "RoleArn", "passedTo": "svc"}, {"member": "Roles[]", "passedTo": "svc"}]}


def test_a_vendored_role_for_a_service_the_reference_does_not_name_fails(corrections, tmp_path):
    role_source(corrections, tmp_path, [
        {"operation": "CreateCluster", "member": "roleArn", "rolePage": "cluster", "trustedBy": ["lambda.amazonaws.com"]},
        {"type": "Compute", "member": "nodeRoleArn", "rolePage": "node", "trustedBy": ["other.amazonaws.com"]}])
    with pytest.raises(ValueError, match="not one of"):
        r.entry_for("svc:CreateCluster", ["other", "svc"], CLUSTER)
    # A member it does not give still needs saying which.
    role_source(corrections, tmp_path, [
        {"type": "Compute", "member": "nodeRoleArn", "rolePage": "node", "trustedBy": ["other.amazonaws.com"]}])
    with pytest.raises(ValueError, match="ROLE_SOURCES"):
        r.entry_for("svc:CreateCluster", ["other", "svc"], CLUSTER)


def test_a_role_given_by_its_type_for_a_service_the_operation_does_not_pass_to_is_not_passed(corrections, tmp_path):
    # ECS's load balancer role trusts ecs.amazonaws.com wherever its type sits, and the reference passes
    # CreateTaskSet's roles to ecs-tasks.amazonaws.com alone.
    role_source(corrections, tmp_path, [
        {"type": "Compute", "member": "nodeRoleArn", "rolePage": "node", "trustedBy": ["other.amazonaws.com"]}])
    assert r.entry_for("svc:CreateCluster", ["svc"], CLUSTER)["roles"] == [{"member": "roleArn", "passedTo": "svc"}]
    role_source(corrections, tmp_path, [
        {"operation": "CreateCluster", "member": "roleArn", "rolePage": "cluster", "trustedBy": ["svc.amazonaws.com"]},
        {"type": "Compute", "member": "nodeRoleArn", "rolePage": "node", "trustedBy": ["other.amazonaws.com"]}])
    assert r.entry_for("svc:CreateCluster", ["lambda", "svc"], CLUSTER)["roles"] == [
        {"member": "roleArn", "passedTo": "svc"}]
    # One the source gives by the operation itself must agree with the reference, one service or several.
    role_source(corrections, tmp_path, [
        {"operation": "CreateCluster", "member": "roleArn", "rolePage": "cluster", "trustedBy": ["other.amazonaws.com"]}])
    with pytest.raises(ValueError, match="not one of"):
        r.entry_for("svc:CreateCluster", ["svc"], CLUSTER)


def test_a_vendored_role_another_operation_takes_goes_where_the_reference_passes_that_ones(corrections, tmp_path):
    # Backup's StartScanJob: the guide says its backup role is "the same role found in ... the BackupSelection API",
    # whose role the reference passes to one service, and its scanner role trusts the other.
    role_source(corrections, tmp_path, [
        {"operation": "CreateCluster", "member": "roleArn", "rolePage": "scan", "sameRoleAs": {"operation": "Select"}},
        {"type": "Compute", "member": "nodeRoleArn", "rolePage": "scan", "trustedBy": ["other.amazonaws.com"]}])
    passed = {"svc:CreateCluster": ["other", "svc"], "svc:Select": ["svc"]}
    assert r.entry_for("svc:CreateCluster", ["other", "svc"], CLUSTER, passed)["roles"] == [
        {"member": "computeConfig.nodeRoleArn", "passedTo": "other"}, {"member": "roleArn", "passedTo": "svc"}]
    # Not where the reference passes that operation's roles to several services, or to none.
    with pytest.raises(ValueError, match="not one service"):
        r.entry_for("svc:CreateCluster", ["other", "svc"], CLUSTER, {**passed, "svc:Select": ["other", "svc"]})
    with pytest.raises(ValueError, match="not one service"):
        r.entry_for("svc:CreateCluster", ["other", "svc"], CLUSTER, {"svc:CreateCluster": ["other", "svc"]})


JOB_FLOW = {"svc": model({"RunJobFlow": "In"}, {"In": structure(ServiceRole="String", JobFlowRole="String",
                                                                StepExecutionRoleArn="String")})}


def test_a_vendored_role_names_an_instance_profile_a_role_by_name_or_one_a_condition_key_controls(corrections,
                                                                                                   tmp_path):
    # The documented service wins over a trust policy, and a runtime role whose access a condition key controls
    # passes none.
    role_source(corrections, tmp_path, [
        {"operation": "RunJobFlow", "member": "ServiceRole", "passedToService": ["svc.amazonaws.com"],
         "trustedBy": ["other.amazonaws.com", "svc.amazonaws.com"], "byName": True},
        {"operation": "RunJobFlow", "member": "JobFlowRole", "passedToService": ["other.amazonaws.com"],
         "instanceProfile": True},
        {"operation": "RunJobFlow", "member": "StepExecutionRoleArn", "accessControlledBy": "svc:ExecutionRoleArn"}])
    entry = r.entry_for("svc:RunJobFlow", ["other", "svc"], JOB_FLOW)
    assert entry["roles"] == [{"member": "JobFlowRole", "passedTo": "other", "instanceProfile": True},
                              {"member": "ServiceRole", "passedTo": "svc", "byName": True}]
    assert r.validate({"_source": {}, "passing": PASSING, "namespaces": {"svc": ["svc"]},
                       "notCovered": {}, "otherNamespaces": [],
                       "operations": {"svc:RunJobFlow": entry}}) == []


def test_a_vendored_role_no_operation_reads_is_reported(corrections, tmp_path):
    corrections.setattr(r, "load_models", lambda data, clients: CLUSTER)
    covered = {"svc:CreateCluster": {"passedTo": ["other", "svc"], "clients": ["svc"]}}
    role_source(corrections, tmp_path, [
        {"operation": "CreateCluster", "member": "roleArn", "rolePage": "cluster", "trustedBy": ["svc.amazonaws.com"]},
        {"type": "Compute", "member": "nodeRoleArn", "rolePage": "node", "trustedBy": ["other.amazonaws.com"]}])
    assert r._unmatched_corrections(covered, {"svc": ["svc"]}, tmp_path) == []
    role_source(corrections, tmp_path, [
        {"type": "Compute", "member": "goneRoleArn", "rolePage": "node", "trustedBy": ["other.amazonaws.com"]}])
    assert r._unmatched_corrections(covered, {"svc": ["svc"]}, tmp_path) == [
        "ROLE_SOURCES gives svc's Compute.goneRoleArn, which no operation there reads a role from"]


PROVIDER = {"svc": model({"CreateProvider": "In"}, {
    "In": structure(permissions="Permissions", launch="Launch"),
    "Permissions": structure(operatorRoleArn="String"), "Launch": structure(instanceProfileArn="String")})}


def test_an_instance_profile_member_the_source_names_is_read_and_counts_as_read(corrections, tmp_path):
    # AgentCore's CreateCapacityProvider: the rule reads the operator role by its name, the source names the instance
    # profile member it does not, and each goes to the service its role trusts.
    corrections.setattr(r, "load_models", lambda data, clients: PROVIDER)
    role_document(corrections, tmp_path, {
        "members": [
            {"type": "Permissions", "member": "operatorRoleArn", "trustedBy": ["svc.amazonaws.com"]},
            {"type": "Launch", "member": "instanceProfileArn", "trustedBy": ["other.amazonaws.com"],
             "instanceProfile": True}],
        "roleMembers": [{"model": "svc", "type": "Launch", "member": "instanceProfileArn"}]})
    assert r.entry_for("svc:CreateProvider", ["other", "svc"], PROVIDER)["roles"] == [
        {"member": "launch.instanceProfileArn", "passedTo": "other", "instanceProfile": True},
        {"member": "permissions.operatorRoleArn", "passedTo": "svc"}]
    covered = {"svc:CreateProvider": {"passedTo": ["other", "svc"], "clients": ["svc"]}}
    assert r._unmatched_corrections(covered, {"svc": ["svc"]}, tmp_path) == []


def test_a_member_naming_a_task_definition_goes_to_the_service_its_roles_trust(corrections, tmp_path):
    # ECS's RunTask: the request names a task definition, whose roles are the ones passed, to the service its roles'
    # trust policies name among those the reference gives.
    m = model({"RunThing": "RunIn"}, {"RunIn": structure(definition="String", cluster="String")})
    corrections.setattr(r, "load_models", lambda data, clients: {"svc": m})
    role_document(corrections, tmp_path, {"members": [
        {"operation": "RunThing", "member": "definition", "trustedBy": ["tasks.amazonaws.com"],
         "namesTaskDefinition": "definition"}]})
    entry = r.entry_for("svc:RunThing", ["svc", "tasks"], {"svc": m})
    assert entry["roles"] == [{"member": "definition", "passedTo": "tasks", "taskDefinition": "definition"}]
    # The kind of definition is one the namespace's reference lists a resource of.
    assert r._unlisted_task_definitions({"svc:RunThing": entry},
                                        [{"Name": "svc", "Resources": [{"Name": "definition"}]}]) == []
    assert r._unlisted_task_definitions({"svc:RunThing": entry}, [{"Name": "svc", "Resources": []}]) == [
        "svc:RunThing: definition names a definition, which the reference lists no resource of"]


def runbook_model(parameter_value: dict) -> dict:
    """A model whose StartThing request names a runbook, its version and the parameters it runs with, each of which
    has `parameter_value` for its value, beside a list of runs naming one each."""
    return model({"StartThing": "StartIn"}, {
        "StartIn": structure(DocumentName="String", DocumentVersion="String", Parameters="Params", Runs="RunList"),
        "RunList": {"type": "list", "member": {"shape": "Run"}},
        "Run": structure(TargetId="String", TargetVersion="String", Parameters="Params"),
        "Params": {"type": "map", "key": {"shape": "String"}, "value": {"shape": "Value"}},
        "Value": parameter_value,
        "Strings": {"type": "list", "member": {"shape": "String"}},
        "Static": structure(Values="Strings")})


def test_a_member_naming_a_runbook_passes_the_role_its_assume_role_gives(corrections, tmp_path):
    # An automation's DocumentName, read beside its DocumentVersion and the Parameters it runs with.
    m = runbook_model({"type": "list", "member": {"shape": "String"}})
    corrections.setattr(r, "load_models", lambda data, clients: {"svc": m})
    role_document(corrections, tmp_path, {"members": [
        {"operation": "StartThing", "member": "DocumentName", "namesRunbook": True,
         "runbook": {"version": "DocumentVersion", "parameters": "Parameters", "versionSentence": "v"}}]})
    assert r.entry_for("svc:StartThing", ["svc"], {"svc": m})["roles"] == [
        {"member": "DocumentName", "passedTo": "svc", "runbook": {"version": "DocumentVersion",
                                                                 "parameters": "Parameters"}}]


RUNBOOK_ROLE = {"member": "DocumentName", "passedTo": "svc",
                "runbook": {"version": "DocumentVersion", "parameters": "Parameters"}}


def owned(*runbooks: tuple[str, str]) -> dict:
    """A role source's runbooks AWS owns, each by its name and role parameter."""
    return {"ownedRunbooks": {"runbooks": [{"runbook": name, "page": "p", "parameter": parameter, "sentence": "s"}
                                           for name, parameter in runbooks]}}


def variables(*given: tuple[str, str]) -> dict:
    """A role source's system variables a runbook names the account and the partition by, each by what it stands for
    and its name."""
    return {"runbookVariables": {"page": "p", "variables": [{"variable": variable, "value": value, "sentence": "s"}
                                                            for value, variable in given]}}


def test_the_runbook_variables_are_given_where_an_operation_reads_a_runbook(corrections, tmp_path):
    role_document(corrections, tmp_path, variables(("partition", "global:AWS_PARTITION"),
                                                   ("account", "global:ACCOUNT_ID")))
    reading = {"svc:StartThing": {"passedTo": ["svc"], "roles": [RUNBOOK_ROLE]}}
    assert r.runbook_variables(reading) == {"account": "global:ACCOUNT_ID", "partition": "global:AWS_PARTITION"}
    assert r.runbook_variables({"svc:CreateThing": {"passedTo": ["svc"], "roles": [{"member": "RoleArn"}]}}) == {}
    role_document(corrections, tmp_path, variables(("account", "global:ACCOUNT_ID"), ("account", "global:ACCOUNT")))
    with pytest.raises(ValueError, match="global:ACCOUNT_ID and global:ACCOUNT as the account"):
        r.runbook_variables(reading)


def test_the_runbooks_aws_owns_are_given_where_an_operation_reads_a_runbook(corrections, tmp_path):
    role_document(corrections, tmp_path, owned(("AWS-RestartThing", "AutomationAssumeRole"),
                                               ("AWS-ExportThing", "assumeRole")))
    reading = {"svc:StartThing": {"passedTo": ["svc"], "roles": [RUNBOOK_ROLE]}}
    assert r.owned_runbooks(reading) == {"AWS-ExportThing": "assumeRole", "AWS-RestartThing": "AutomationAssumeRole"}
    # Where no operation reads a runbook, none is given.
    assert r.owned_runbooks({"svc:CreateThing": {"passedTo": ["svc"], "roles": [{"member": "RoleArn"}]}}) == {}
    # One runbook named with two role parameters is refused.
    role_document(corrections, tmp_path, owned(("AWS-RestartThing", "AutomationAssumeRole"),
                                               ("AWS-RestartThing", "assumeRole")))
    with pytest.raises(ValueError, match="AWS-RestartThing's role"):
        r.owned_runbooks(reading)


def test_the_runbooks_aws_owns_render_one_to_a_line_and_derive_from_the_role_sources(corrections, tmp_path):
    role_document(corrections, tmp_path, owned(("AWS-RestartThing", "AutomationAssumeRole"))
                  | variables(("account", "global:ACCOUNT_ID")))
    document = {"_source": {}, "passing": PASSING, "namespaces": {"svc": ["svc"]},
                "notCovered": {}, "otherNamespaces": [],
                "ownedRunbooks": {"AWS-RestartThing": "AutomationAssumeRole"},
                "runbookVariables": {"account": "global:ACCOUNT_ID"},
                "operations": {"svc:StartThing": {"passedTo": ["svc"], "roles": [RUNBOOK_ROLE]}}}
    rendered = r.render(document)
    assert '\n    "AWS-RestartThing": "AutomationAssumeRole"\n' in rendered
    assert '\n  "runbookVariables": {"account": "global:ACCOUNT_ID"},\n' in rendered
    assert json.loads(rendered) == document
    assert r.validate(document) == []
    corrections.setattr(r, "entry_for", lambda operation, passed_to, models, passed: document["operations"][operation])
    corrections.setattr(r, "load_models", lambda data, clients: {})
    corrections.setattr(r, "signing_siblings", lambda data, clients, operations: set())
    assert r.derive(document, tmp_path) == []
    role_document(corrections, tmp_path, owned(("AWS-RestartThing", "assumeRole"))
                  | variables(("account", "global:ACCOUNT_ID")))
    assert r.derive(document, tmp_path) == ["ownedRunbooks is not what the vendored role sources give; regenerate it"]
    role_document(corrections, tmp_path, owned(("AWS-RestartThing", "AutomationAssumeRole")))
    assert r.derive(document, tmp_path) == [
        "runbookVariables is not what the vendored role sources give; regenerate it"]


def test_a_runbook_s_parameter_values_are_where_its_values_path_walks_to(corrections, tmp_path):
    # A remediation's parameter value is a structure, whose StaticValue.Values gives the strings.
    m = runbook_model(structure(StaticValue="Static"))
    keys = {"version": "TargetVersion", "parameters": "Parameters", "values": "StaticValue.Values"}
    assert r.runbook_keys("svc:StartThing", "Runs[].TargetId", {"svc": m}, keys) == keys
    with pytest.raises(ValueError, match="no Parameters map whose values give strings"):
        r.runbook_keys("svc:StartThing", "Runs[].TargetId", {"svc": m}, {**keys, "values": "StaticValue"})
    with pytest.raises(ValueError, match="no Version string beside it"):
        r.runbook_keys("svc:StartThing", "Runs[].TargetId", {"svc": m}, {**keys, "version": "Version"})


def test_a_member_read_beside_another_takes_every_value_its_entries_give(corrections, tmp_path):
    # SNS's SetTopicAttributes: AttributeValue names a role when AttributeName is one of the delivery status roles, and
    # CreateTopic's attributes map names one under each of those keys.
    m = model({"SetThing": "SetIn", "CreateThing": "CreateIn"}, {
        "SetIn": structure(AttributeName="String", AttributeValue="String"),
        "CreateIn": structure(Attributes="Map"),
        "Map": {"type": "map", "key": {"shape": "String"}, "value": {"shape": "String"}}}, protocol="query")
    corrections.setattr(r, "load_models", lambda data, clients: {"svc": m})
    role_document(corrections, tmp_path, {"members": [
        *({"operation": "SetThing", "member": "AttributeValue", "when": {"AttributeName": name}, "namesRole": True}
          for name in ("SuccessRoleArn", "FailureRoleArn")),
        *({"operation": "CreateThing", "member": "Attributes", "key": name, "namesRole": True}
          for name in ("SuccessRoleArn", "FailureRoleArn"))]})
    assert r.entry_for("svc:SetThing", ["svc"], {"svc": m})["roles"] == [
        {"member": "AttributeValue", "passedTo": "svc", "when": {"AttributeName": ["FailureRoleArn", "SuccessRoleArn"]}}]
    assert r.entry_for("svc:CreateThing", ["svc"], {"svc": m})["roles"] == [
        {"member": "Attributes{FailureRoleArn}", "passedTo": "svc"}, {"member": "Attributes{SuccessRoleArn}", "passedTo": "svc"}]


def test_a_member_read_beside_another_names_it_as_the_wire_does_and_reads_it_only_one_way(corrections, tmp_path):
    m = model({"SetThing": "SetIn"}, {"SetIn": structure(AttributeName="String", AttributeValue="String")},
              protocol="query")
    m["shapes"]["SetIn"]["members"]["AttributeName"]["locationName"] = "Name"
    corrections.setattr(r, "load_models", lambda data, clients: {"svc": m})
    when = {"operation": "SetThing", "member": "AttributeValue", "when": {"AttributeName": "RoleArn"}, "namesRole": True}
    role_document(corrections, tmp_path, {"members": [when]})
    assert r.entry_for("svc:SetThing", ["svc"], {"svc": m})["roles"] == [
        {"member": "AttributeValue", "passedTo": "svc", "when": {"Name": ["RoleArn"]}}]
    # Read whatever the request holds by one entry and beside another member by the next, or beside two members by
    # two entries, it is not read as only the narrower of them.
    for other in ({"operation": "SetThing", "member": "AttributeValue", "namesRole": True},
                  {**when, "when": {"AttributeValue": "RoleArn"}}):
        role_document(corrections, tmp_path, {"members": [when, other]})
        with pytest.raises(ValueError, match="whatever the request holds|any of"):
            r.entry_for("svc:SetThing", ["svc"], {"svc": m})


def test_a_member_of_a_type_is_read_beside_the_type_s_own_members(corrections, tmp_path):
    # RDS's ModifyOptionGroup: an option setting's Value names a role where the setting's Name is IAM_ROLE_ARN.
    m = model({"ModifyGroup": "ModifyIn"}, {
        "ModifyIn": structure(Options="Options", Name="String"),
        "Options": {"type": "list", "member": {"shape": "Option", "locationName": "Option"}},
        "Option": structure(Settings="Settings", Nested="Nested"),
        "Settings": {"type": "list", "member": {"shape": "Setting", "locationName": "Setting"}},
        "Setting": structure(Name="String", Value="String", Values="Values", Count="Integer"),
        "Values": {"type": "list", "member": {"shape": "String"}}, "Integer": {"type": "integer"},
        "Nested": structure(Inner="String")}, protocol="query")
    m["shapes"]["Setting"]["members"]["Name"]["locationName"] = "SettingName"
    corrections.setattr(r, "load_models", lambda data, clients: {"svc": m})
    setting = {"type": "Setting", "member": "Value", "namesRole": True, "when": {"Name": "IAM_ROLE_ARN"}}
    role_document(corrections, tmp_path, {"members": [setting]})
    # The other member goes by its name on the wire, the setting's own, not the request's Name.
    assert r.entry_for("svc:ModifyGroup", ["svc"], {"svc": m})["roles"] == [
        {"member": "Options[Option].Settings[Setting].Value", "passedTo": "svc", "when": {"SettingName": ["IAM_ROLE_ARN"]}}]
    # Only a string member of the type is read so, beside a member of its own.
    for changed in ({"when": {"Count": "1"}}, {"when": {"Missing": "x"}}, {"member": "Values"}):
        role_document(corrections, tmp_path, {"members": [{**setting, **changed}]})
        with pytest.raises(ValueError, match="only a string member of the structure holding"):
            r.entry_for("svc:ModifyGroup", ["svc"], {"svc": m})


def test_a_member_read_beside_the_resource_another_names_takes_its_member_by_the_api_s_name(corrections, tmp_path):
    # Service Catalog's UpdateConstraint names no type, so its parameters go by the constraint's, which its Id names.
    m = model({"UpdateThing": "UpdateIn"}, {"UpdateIn": structure(Id="String", Parameters="String", Nested="Nested"),
                                            "Nested": structure(Inner="String")}, protocol="query")
    m["shapes"]["UpdateIn"]["members"]["Id"]["locationName"] = "ThingId"
    corrections.setattr(r, "load_models", lambda data, clients: {"svc": m})
    held = {"operation": "UpdateThing", "member": "Parameters", "document": "RoleArn", "namesRole": True,
            "when": {"Type": "LAUNCH"}, "heldBy": "Id"}
    role_document(corrections, tmp_path, {"members": [held, {**held, "document": "LocalRoleName"}]})
    assert r.entry_for("svc:UpdateThing", ["svc"], {"svc": m})["roles"] == [
        {"member": "Parameters", "passedTo": "svc", "when": {"Type": ["LAUNCH"]}, "heldBy": "ThingId",
         "document": {"LocalRoleName": True, "RoleArn": False}}]
    # The resource is named by a string member of the request itself, for a member read when another holds a value,
    # and every entry names the same one.
    for changed, both, refusal in (({"heldBy": "Nested"}, False, "only a string member"),
                                   ({"heldBy": "Missing"}, False, "only a string member"),
                                   ({"when": None}, True, "only a string member"),
                                   ({"heldBy": "Parameters"}, False, "not one")):
        entry = {key: value for key, value in {**held, **changed}.items() if value is not None}
        first = entry if both else held
        role_document(corrections, tmp_path, {"members": [first, {**entry, "document": "LocalRoleName"}]})
        with pytest.raises(ValueError, match=refusal):
            r.entry_for("svc:UpdateThing", ["svc"], {"svc": m})


def test_a_member_holding_a_document_takes_each_key_its_entries_give(corrections, tmp_path):
    # Service Catalog's constraint Parameters: RoleArn by ARN, LocalRoleName by name.
    m = model({"PutThing": "PutIn"}, {"PutIn": structure(Parameters="String", Type="String", Nested="Nested"),
                                      "Nested": structure(Inner="String")})
    corrections.setattr(r, "load_models", lambda data, clients: {"svc": m})
    role_document(corrections, tmp_path, {"members": [
        {"operation": "PutThing", "member": "Parameters", "document": key, "namesRole": True}
        for key in ("RoleArn", "LocalRoleName")]})
    assert r.entry_for("svc:PutThing", ["svc"], {"svc": m})["roles"] == [
        {"member": "Parameters", "passedTo": "svc", "document": {"LocalRoleName": True, "RoleArn": False}}]
    # A structure is no string to hold one, and a key is read by a member path.
    role_document(corrections, tmp_path, {"members": [
        {"operation": "PutThing", "member": "Nested", "document": "RoleArn", "namesRole": True}]})
    with pytest.raises(ValueError, match="is not the string"):
        r.entry_for("svc:PutThing", ["svc"], {"svc": m})
    role_document(corrections, tmp_path, {"members": [
        {"operation": "PutThing", "member": "Parameters", "document": "Role Arn", "namesRole": True}]})
    with pytest.raises(ValueError, match="read by a member path"):
        r.entry_for("svc:PutThing", ["svc"], {"svc": m})


def test_a_document_read_as_yaml_by_its_format_member_goes_to_the_service_its_role_s_page_trusts(corrections,
                                                                                                    tmp_path):
    # An SSM document's content, in the format its DocumentFormat names, names an Automation runbook's role by
    # assumeRole, which goes to the one of the reference's services the role's trust policy is for.
    m = model({"CreateThing": "CreateIn"}, {"CreateIn": structure(Content="String", DocumentType="String",
                                                                  DocumentFormat="String", Nested="Nested"),
                                            "Nested": structure(Inner="String")})
    m["shapes"]["CreateIn"]["members"]["DocumentFormat"]["locationName"] = "Format"
    corrections.setattr(r, "load_models", lambda data, clients: {"svc": m})
    entry = {"operation": "CreateThing", "member": "Content", "document": "assumeRole", "namesRole": True,
             "when": {"DocumentType": "Automation"}, "documentYamlWhen": {"DocumentFormat": "YAML"},
             "trustedBy": ["svc.amazonaws.com"]}
    role_document(corrections, tmp_path, {"members": [entry]})
    assert r.entry_for("svc:CreateThing", ["other", "svc"], {"svc": m})["roles"] == [
        {"member": "Content", "passedTo": "svc", "when": {"DocumentType": ["Automation"]},
         "document": {"assumeRole": False}, "documentYamlWhen": {"Format": ["YAML"]}}]
    # The format is a string member of the request itself.
    for other in ("Nested", "Missing"):
        role_document(corrections, tmp_path, {"members": [{**entry, "documentYamlWhen": {other: "YAML"}}]})
        with pytest.raises(ValueError, match="only a string member of the request itself"):
            r.entry_for("svc:CreateThing", ["other", "svc"], {"svc": m})
    # Without the trust policy, the role could go to either service the reference names.
    role_document(corrections, tmp_path, {"members": [{key: value for key, value in entry.items()
                                                       if key != "trustedBy"}]})
    with pytest.raises(ValueError, match="can go to any of"):
        r.entry_for("svc:CreateThing", ["other", "svc"], {"svc": m})


def test_a_type_s_member_holding_a_json_value_takes_each_key_its_entries_give_by_a_nested_path(corrections, tmp_path):
    # A Marketplace change's details, as a string or as a JSON value, name an AMI's role deep in the document, for the
    # change type adding delivery options.
    key = "DeliveryOptions[].Details.AmiSource.AccessRoleArn"
    m = model({"StartThing": "StartIn"}, {
        "StartIn": structure(ChangeSet="Changes"), "Changes": {"type": "list", "member": {"shape": "Change"}},
        "Change": structure(ChangeType="String", Details="String", DetailsDocument="Json"),
        "Json": {"type": "structure", "members": {}, "document": True}})
    corrections.setattr(r, "load_models", lambda data, clients: {"svc": m})
    role_document(corrections, tmp_path, {"members": [
        {"type": "Change", "member": member, "document": key, "namesRole": True,
         "when": {"ChangeType": "AddDeliveryOptions"}} for member in ("Details", "DetailsDocument")]})
    assert r.entry_for("svc:StartThing", ["svc"], {"svc": m})["roles"] == [
        {"member": f"ChangeSet[].{member}", "passedTo": "svc", "when": {"ChangeType": ["AddDeliveryOptions"]},
         "document": {key: False}} for member in ("Details", "DetailsDocument")]
    # A step of the path that is no member's fails.
    role_document(corrections, tmp_path, {"members": [
        {"type": "Change", "member": "DetailsDocument", "document": "DeliveryOptions[].Ami Source", "namesRole": True,
         "when": {"ChangeType": "AddDeliveryOptions"}}]})
    with pytest.raises(ValueError, match="read by a member path"):
        r.entry_for("svc:StartThing", ["svc"], {"svc": m})


TEMPLATE_KEYS = {"id": "LaunchTemplateId", "name": "LaunchTemplateName", "version": "Version"}


def template_model() -> dict:
    """An Auto Scaling like model: a group naming a launch template itself and in each override of a policy, a refresh
    naming one beside its group, and a launch configuration made from an instance unless it names a profile."""
    return model({"CreateGroup": "GroupIn", "StartRefresh": "RefreshIn", "CreateConfiguration": "ConfigurationIn"}, {
        "GroupIn": structure(LaunchTemplate="Spec", Policy="Policy", ServiceLinkedRoleARN="String"),
        "Policy": structure(Overrides="Overrides"),
        "Overrides": {"type": "list", "member": {"shape": "Override"}},
        "Override": structure(LaunchTemplateSpecification="Spec"),
        "RefreshIn": structure(GroupName="String", Desired="Desired"),
        "Desired": structure(LaunchTemplate="Spec"),
        "ConfigurationIn": structure(IamInstanceProfile="String", InstanceId="String"),
        "Spec": structure(LaunchTemplateId="String", LaunchTemplateName="String", Version="String")}, "query")


def template_source(members, checks=()) -> dict:
    return {"members": members, "launchTemplate": dict(TEMPLATE_KEYS), "checks": list(checks)}


def test_a_member_naming_a_launch_template_is_read_by_the_keys_of_its_structure(corrections, tmp_path):
    # Each structure the source says names a launch template, at every path the request holds it at, what a refresh
    # leaves out taken from the group it names.
    m = template_model()
    corrections.setattr(r, "load_models", lambda data, clients: {"svc": m})
    role_document(corrections, tmp_path, template_source([
        {"operation": "CreateGroup", "member": "LaunchTemplate", "namesLaunchTemplate": True},
        {"type": "Override", "member": "LaunchTemplateSpecification", "namesLaunchTemplate": True},
        {"type": "Desired", "member": "LaunchTemplate", "namesLaunchTemplate": True, "appliedTo": "GroupName"}]))
    assert r.entry_for("svc:CreateGroup", ["svc"], {"svc": m})["roles"] == [
        {"member": "LaunchTemplate", "passedTo": "svc", "launchTemplate": TEMPLATE_KEYS},
        {"member": "Policy.Overrides[].LaunchTemplateSpecification", "passedTo": "svc", "launchTemplate": TEMPLATE_KEYS},
        {"member": "ServiceLinkedRoleARN", "passedTo": "svc"}]
    assert r.entry_for("svc:StartRefresh", ["svc"], {"svc": m})["roles"] == [
        {"member": "Desired.LaunchTemplate", "passedTo": "svc",
         "launchTemplate": {**TEMPLATE_KEYS, "appliedTo": "GroupName"}}]


@pytest.mark.parametrize("entry, message", [
    ({"operation": "CreateGroup", "member": "ServiceLinkedRoleARN", "namesLaunchTemplate": True}, "is not the structure"),
    ({"type": "Desired", "member": "LaunchTemplate", "namesLaunchTemplate": True, "appliedTo": "Missing"},
     "no string member of the request"),
])
def test_a_launch_template_that_is_no_structure_or_applied_to_no_member_fails(corrections, tmp_path, entry, message):
    m = template_model()
    corrections.setattr(r, "load_models", lambda data, clients: {"svc": m})
    role_document(corrections, tmp_path, template_source([entry]))
    operation = "svc:StartRefresh" if entry.get("type") == "Desired" else "svc:CreateGroup"
    with pytest.raises(ValueError, match=message):
        r.entry_for(operation, ["svc"], {"svc": m})


def test_an_instance_member_names_nothing_beside_the_profile_it_yields_to_and_a_default_role_is_excepted(corrections,
                                                                                                        tmp_path):
    m = template_model()
    corrections.setattr(r, "load_models", lambda data, clients: {"svc": m})
    role_document(corrections, tmp_path, template_source([
        {"operation": "CreateConfiguration", "member": "IamInstanceProfile", "namesInstanceProfile": True},
        {"operation": "CreateConfiguration", "member": "InstanceId", "namesInstance": True,
         "unless": ["IamInstanceProfile"]},
        {"operation": "CreateGroup", "member": "ServiceLinkedRoleARN", "trustedBy": ["svc.amazonaws.com"],
         "exceptRoles": ["DefaultRole"]}]))
    assert r.entry_for("svc:CreateConfiguration", ["svc"], {"svc": m})["roles"] == [
        {"member": "IamInstanceProfile", "passedTo": "svc", "instanceProfile": True},
        {"member": "InstanceId", "passedTo": "svc", "instance": True, "unless": ["IamInstanceProfile"]}]
    assert {"member": "ServiceLinkedRoleARN", "passedTo": "svc", "exceptRoles": ["DefaultRole"]} in r.entry_for(
        "svc:CreateGroup", ["svc"], {"svc": m})["roles"]


def test_the_members_a_role_is_read_beside_go_by_their_names_on_the_wire(corrections, tmp_path):
    m = template_model()
    m["shapes"]["ConfigurationIn"]["members"]["IamInstanceProfile"]["locationName"] = "Profile"
    m["shapes"]["RefreshIn"]["members"]["GroupName"]["locationName"] = "Group"
    corrections.setattr(r, "load_models", lambda data, clients: {"svc": m})
    role_document(corrections, tmp_path, template_source([
        {"operation": "CreateConfiguration", "member": "InstanceId", "namesInstance": True,
         "unless": ["IamInstanceProfile"]},
        {"type": "Desired", "member": "LaunchTemplate", "namesLaunchTemplate": True, "appliedTo": "GroupName"}]))
    assert r.entry_for("svc:CreateConfiguration", ["svc"], {"svc": m})["roles"] == [
        {"member": "InstanceId", "passedTo": "svc", "instance": True, "unless": ["Profile"]}]
    assert r.entry_for("svc:StartRefresh", ["svc"], {"svc": m})["roles"] == [
        {"member": "Desired.LaunchTemplate", "passedTo": "svc", "launchTemplate": {**TEMPLATE_KEYS, "appliedTo": "Group"}}]


def test_a_member_s_default_role_is_passed_unless_another_member_holds_a_value_read_from_the_resource_on_an_update(
        corrections, tmp_path):
    # CloudFormation's StackSets: "Even when you don't specify the AdministrationRoleARN parameter, ... must have
    # iam:PassRole permission for the AWSCloudFormationStackSetAdministrationRole role", but not with service-managed
    # permissions, and an update goes by the StackSet's own.
    m = model({"CreateSet": "CreateIn", "UpdateSet": "UpdateIn"}, {
        "CreateIn": structure(AdminRoleArn="String", Model="String", Nested="Nested"),
        "UpdateIn": structure(AdminRoleArn="String", Model="String", SetName="String"),
        "Nested": structure(Inner="String")}, protocol="query")
    m["shapes"]["CreateIn"]["members"]["Model"]["locationName"] = "PermissionModel"
    corrections.setattr(r, "load_models", lambda data, clients: {"svc": m})
    default = {"member": "AdminRoleArn", "namesRole": True, "absentRole": "DefaultAdmin",
               "absentUnless": {"Model": ["SERVICE"]}}
    role_document(corrections, tmp_path, {"members": [
        {"operation": "CreateSet", **default}, {"operation": "UpdateSet", **default, "heldBy": "SetName"}]})
    assert r.entry_for("svc:CreateSet", ["svc"], {"svc": m})["roles"] == [
        {"member": "AdminRoleArn", "passedTo": "svc",
         "default": {"role": "DefaultAdmin", "unlessHolds": {"PermissionModel": ["SERVICE"]}}}]
    # An update reads the value from the resource, by the name its API gives the member.
    assert r.entry_for("svc:UpdateSet", ["svc"], {"svc": m})["roles"] == [
        {"member": "AdminRoleArn", "passedTo": "svc", "heldBy": "SetName",
         "default": {"role": "DefaultAdmin", "unlessHolds": {"Model": ["SERVICE"]}}}]
    # Only a string member of the request itself is read beside it.
    for changed in ({"absentUnless": {"Nested": ["SERVICE"]}}, {"absentUnless": {"Missing": ["SERVICE"]}}):
        role_document(corrections, tmp_path, {"members": [{"operation": "CreateSet", **default, **changed}]})
        with pytest.raises(ValueError, match="only string members of the request itself"):
            r.entry_for("svc:CreateSet", ["svc"], {"svc": m})


def test_operations_a_source_says_check_pass_role_are_listed_with_its_members_service(corrections, tmp_path):
    # The guide's sentence lists an operation the reference does not, and a service it does not for another.
    role_document(corrections, tmp_path, template_source(
        [{"operation": "CreateGroup", "member": "LaunchTemplate", "namesLaunchTemplate": True,
          "passedToService": ["ec2.amazonaws.com"]}],
        [{"operations": ["CreateGroup", "StartRefresh"], "reads": "namesLaunchTemplate"}]))
    upstream = {"svc:CreateGroup": {"passedTo": ["svc"], "clients": ["svc"]},
                "svc:PutHook": {"passedTo": ["svc"], "clients": ["svc"]}}
    assert r.checked_operations(upstream) == {
        "svc:CreateGroup": {"passedTo": ["ec2", "svc"], "clients": ["svc"]},
        "svc:PutHook": {"passedTo": ["svc"], "clients": ["svc"]},
        "svc:StartRefresh": {"passedTo": ["ec2"], "clients": ["svc"]}}
    assert upstream["svc:CreateGroup"]["passedTo"] == ["svc"]
    role_document(corrections, tmp_path, template_source(
        [{"operation": "CreateGroup", "member": "LaunchTemplate", "namesLaunchTemplate": True}],
        [{"operations": ["StartRefresh"], "reads": "namesLaunchTemplate"}]))
    with pytest.raises(ValueError, match="gives those members no service"):
        r.checked_operations(upstream)


def test_a_query_map_a_key_step_cannot_match_is_not_read_by_its_key():
    # A flattened map, or one naming its key otherwise, is sent in pairs PassedRoles does not match by the key.
    for spec in ({"flattened": True}, {"key": {"shape": "String", "locationName": "Name"}}):
        m = model({"Op": "In"}, {"In": structure(Attributes="Map"),
                                 "Map": {"type": "map", "key": {"shape": "String"}, "value": {"shape": "String"},
                                         **spec}}, protocol="query")
        with pytest.raises(ValueError, match="its vendored role source"):
            r.role_members(m, "Op", vendored={("In", "Attributes"): ("RoleArn",)})


def role_document(corrections, tmp_path, document):
    path = tmp_path / "svc-roles.json"
    path.write_text(json.dumps(document), encoding="utf-8")
    corrections.setattr(r, "ROLE_SOURCES", {"svc": path})
    r._role_document.cache_clear()


def api_model() -> dict:
    """An API Gateway like model: a put taking credentials, an update by patch operations, and an import whose body is
    its payload."""
    m = model({"PutThing": "PutIn", "UpdateThing": "UpdateIn", "ImportThing": "ImportIn"}, {
        "PutIn": structure(credentials="String", name="String"),
        "UpdateIn": structure(patchOperations="Patches"),
        "Patches": {"type": "list", "member": {"shape": "Patch"}},
        "Patch": structure(op="String", path="String", value="String"),
        "ImportIn": {"type": "structure", "payload": "body", "members": {"body": {"shape": "Blob"}}},
        "Blob": {"type": "blob"},
        "Thing": structure(credentials="String", cloudwatchRoleArn="String", name="String")})
    m["operations"]["PutThing"]["output"] = {"shape": "Thing"}
    m["operations"]["UpdateThing"]["output"] = {"shape": "Thing"}
    return {"svc": m}


API_SOURCE = {"roleMembers": [{"model": "svc", "type": "Thing", "member": "credentials"}],
              "patchPath": {"model": "svc"},
              "documents": [{"model": "svc", "operation": "ImportThing", "member": "body"}],
              "extensions": [{"extension": "x-integration", "on": "operation", "member": "credentials"},
                             {"extension": "x-authorizer", "on": "securityScheme", "member": "authorizerCredentials"}],
              "anyMethod": {"extension": "x-any-method"}}


def test_a_vendored_role_member_name_is_read_where_the_rule_does_not_reach(corrections, tmp_path):
    role_document(corrections, tmp_path, API_SOURCE)
    assert r.entry_for("svc:PutThing", ["svc"], api_model())["roles"] == [{"member": "credentials", "passedTo": "svc"}]


def test_an_older_api_version_reads_its_clients_vendored_members_patch_paths_and_documents(corrections, tmp_path):
    # The vendored source names the client; an older version (`<client>@<apiVersion>`) is that client's.
    role_document(corrections, tmp_path, API_SOURCE)
    older = {"svc@2014-01-01": api_model()["svc"]}
    assert r.entry_for("svc:PutThing", ["svc"], older)["roles"] == [{"member": "credentials", "passedTo": "svc"}]
    assert [role["member"] for role in r.entry_for("svc:UpdateThing", ["svc"], older)["roles"]] == [
        "patchOperations[path=/cloudwatchRoleArn].value", "patchOperations[path=/credentials].value"]
    assert r.entry_for("svc:ImportThing", ["svc"], older)["roles"][0]["openApi"]["anyMethod"] == "x-any-method"


def test_an_update_by_patch_operations_reads_the_value_of_each_role_members_path(corrections, tmp_path):
    # The updated resource's role members, by the rule's names and the vendored ones, by the path naming each.
    role_document(corrections, tmp_path, API_SOURCE)
    assert r.entry_for("svc:UpdateThing", ["svc"], api_model())["roles"] == [
        {"member": "patchOperations[path=/cloudwatchRoleArn].value", "passedTo": "svc"},
        {"member": "patchOperations[path=/credentials].value", "passedTo": "svc"}]
    # Without the vendored patch path, an update's patch operations may still name a role, so it is not given a reason
    # it is not read.
    role_document(corrections, tmp_path, {key: value for key, value in API_SOURCE.items() if key != "patchPath"})
    with pytest.raises(ValueError, match=r"svc:UpdateThing: .* has patchOperations\[\]; say what each names"):
        r.entry_for("svc:UpdateThing", ["svc"], api_model())


def test_an_import_whose_body_is_an_openapi_definition_reads_its_extensions(corrections, tmp_path):
    role_document(corrections, tmp_path, API_SOURCE)
    entry = r.entry_for("svc:ImportThing", ["svc"], api_model())
    assert entry["roles"] == [{"member": "body", "passedTo": "svc", "payload": True, "openApi": {
        "operation": {"x-integration": "credentials"}, "securityScheme": {"x-authorizer": "authorizerCredentials"},
        "anyMethod": "x-any-method"}}]
    assert r.validate({"_source": {}, "passing": PASSING, "namespaces": {"svc": ["svc"]},
                       "notCovered": {}, "otherNamespaces": [],
                       "operations": {"svc:ImportThing": entry}}) == []


def pipeline_model() -> dict:
    """An Observability Admin like model: a pipeline's create and update, each carrying its configuration in the body
    of a type."""
    return {"svc": model({"CreatePipeline": "CreateIn", "UpdatePipeline": "UpdateIn"}, {
        "CreateIn": structure(Name="String", Configuration="PipelineConfiguration"),
        "UpdateIn": structure(Configuration="PipelineConfiguration"),
        "PipelineConfiguration": structure(Body="String")}, protocol="rest-json")}


PIPELINE_SOURCE = {
    "pipelines": [{"operation": "CreatePipeline", "member": "Configuration"}],
    "configuration": {"type": "PipelineConfiguration", "member": "Body"},
    "roleParameters": [
        {"page": "logs", "under": "source", "parameter": "aws.sts_role_arn"},
        {"page": "s3", "under": "source", "parameter": "aws.sts_role_arn"},
        {"page": "extensions", "under": "extension", "parameter": "aws.secrets.<secret-name>.sts_role_arn"}],
    "sources": [
        {"useCase": "API pull", "sourceTypes": ["okta_sso"], "andSoOn": True, "trustedBy": ["pipes.svc.amazonaws.com"]},
        {"useCase": "S3 delivery", "sourceTypes": ["s3"], "trustedBy": ["pipes.svc.amazonaws.com"]},
        {"useCase": "Logs", "sourceTypes": ["cloudwatch_logs"], "trustedBy": ["logs.amazonaws.com"]},
        {"useCase": "Metrics", "sourceTypes": ["cloudwatch_metrics"]}],
    "also": {"text": "also allow logs.amazonaws.com", "passedToService": ["logs.amazonaws.com"],
             "processor": "lookup", "routeKey": "when"}}
PIPELINE = {"sourceRoles": ["aws.sts_role_arn"], "extensionRoles": ["aws.secrets{}.sts_role_arn"],
            "sources": {"cloudwatch_logs": "logs", "okta_sso": "pipes.svc", "s3": "pipes.svc"},
            "otherSources": "pipes.svc", "withoutRole": ["cloudwatch_metrics"],
            "also": {"passedTo": "logs", "processor": "lookup", "routeKey": "when"}}


def pipeline_file(entry: dict) -> dict:
    return {"_source": {}, "passing": PASSING, "namespaces": {"svc": ["svc"]}, "notCovered": {}, "otherNamespaces": [],
            "operations": {"svc:CreatePipeline": entry}}


def test_a_request_carrying_a_pipeline_configuration_reads_its_roles_by_its_source(corrections, tmp_path):
    # Each parameter once, a step standing for any name read as each value of a map, and each source type's service
    # with the one for the source types a use case stands for without naming them.
    role_document(corrections, tmp_path, PIPELINE_SOURCE)
    entry = r.entry_for("svc:CreatePipeline", ["logs", "pipes.svc"], pipeline_model())
    assert entry == {"passedTo": ["logs", "pipes.svc"],
                     "roles": [{"member": "Configuration.Body", "pipeline": PIPELINE}]}
    assert r.validate(pipeline_file(entry)) == []
    # An operation the source names no configuration for is read as any other, and here names no role.
    assert r.entry_for("svc:UpdatePipeline", ["logs", "pipes.svc"], pipeline_model()) == {
        "passedTo": ["logs", "pipes.svc"], "notRead": r.NO_ROLE_MEMBER}


@pytest.mark.parametrize("change, message", [
    (lambda source: source["configuration"].update(member="Missing"), "does not have as the string"),
    (lambda source: source["configuration"].update(type="Other"), "does not have as the string"),
    (lambda source: source["roleParameters"].append({"page": "p", "under": "processor", "parameter": "role_arn"}),
     "does not read"),
    (lambda source: source["roleParameters"].append({"page": "p", "under": "source", "parameter": "aws.<name>"}),
     "does not read"),
    (lambda source: source["sources"][1].update(trustedBy=["lambda.amazonaws.com"]), "not one of"),
    (lambda source: source["sources"].append({"useCase": "Custom", "sourceTypes": ["s3"],
                                              "trustedBy": ["logs.amazonaws.com"]}), "is for pipes.svc and logs"),
    (lambda source: source["sources"].append({"useCase": "Other", "sourceTypes": ["s3"]}),
     "a source role in one use case and none in another"),
    (lambda source: source["also"].update(passedToService=["lambda.amazonaws.com"]), "not one of"),
])
def test_a_pipeline_source_saying_what_the_request_or_the_reference_does_not_fails(corrections, tmp_path, change,
                                                                                   message):
    source = json.loads(json.dumps(PIPELINE_SOURCE))
    change(source)
    role_document(corrections, tmp_path, source)
    with pytest.raises(ValueError, match=message):
        r.entry_for("svc:CreatePipeline", ["logs", "pipes.svc"], pipeline_model())


def test_a_vendored_pipeline_configuration_of_an_operation_passing_no_role_is_reported(corrections, tmp_path):
    role_document(corrections, tmp_path, {**PIPELINE_SOURCE, "pipelines": [
        {"operation": "CreatePipeline", "member": "Configuration"},
        {"operation": "GonePipeline", "member": "Configuration"}]})
    covered = {"svc:CreatePipeline": {"passedTo": ["logs", "pipes.svc"], "clients": ["svc"]}}
    corrections.setattr(r, "load_models", lambda data, clients: pipeline_model())
    assert r._unmatched_corrections(covered, {"svc": ["svc"]}, tmp_path) == [
        "ROLE_SOURCES gives svc's GonePipeline a pipeline configuration, but the reference does not list it with "
        "iam:PassRole"]


def test_a_pipeline_configuration_naming_a_service_the_reference_does_not_or_one_service_is_malformed():
    role = {"member": "Configuration.Body", "pipeline": json.loads(json.dumps(PIPELINE))}
    role["pipeline"]["also"]["passedTo"] = "lambda"
    assert r.validate(pipeline_file({"passedTo": ["logs", "pipes.svc"], "roles": [role]})) == [
        "svc:CreatePipeline: its pipeline configuration passes a role to lambda, which the reference does not name"]
    role = {"member": "Configuration.Body", "passedTo": "logs", "pipeline": PIPELINE}
    assert r.validate(pipeline_file({"passedTo": ["logs", "pipes.svc"], "roles": [role]})) == [
        "svc:CreatePipeline: the pipeline configuration at Configuration.Body goes to one service"]
    role = {"member": "Configuration.Body", "pipeline": {**PIPELINE, "extensionRoles": ["aws.<name>"]}}
    assert r.validate(pipeline_file({"passedTo": ["logs", "pipes.svc"], "roles": [role]})) == [
        "svc:CreatePipeline: its pipeline configuration's extensionRoles are not member paths"]


def test_several_services_need_a_vendored_role_source_saying_which(corrections, tmp_path):
    with pytest.raises(ValueError, match="ROLE_SOURCES"):
        r.entry_for("svc:CreateThing", ["svc", "other"], SIMPLE)
    role_source(corrections, tmp_path, [
        {"operation": "CreateThing", "member": "RoleArn", "rolePage": "role", "trustedBy": ["other.amazonaws.com"]},
        {"operation": "CreateThing", "member": "Roles", "rolePage": "role", "trustedBy": ["svc.amazonaws.com"]}])
    assert r.entry_for("svc:CreateThing", ["svc", "other"], SIMPLE)["roles"] == [
        {"member": "RoleArn", "passedTo": "other"}, {"member": "Roles[]", "passedTo": "svc"}]


def test_unread_operations_carry_their_reason_and_no_members(corrections):
    corrections.setattr(r, "NOT_READ", {"svc:CreateThing": "no member of the request names a role"})
    assert r.entry_for("svc:CreateThing", ["svc"], SIMPLE)["notRead"] == "no member of the request names a role"


ACTION = {"svc": model({"CreateThing": "In"}, {"In": structure(Action="Action", Caller="Caller"),
                                               "Action": structure(Roles="RoleList", PolicyArn="String"),
                                               "Caller": structure(SnsCallerArn="String"),
                                               "RoleList": {"type": "list", "member": {"shape": "String"}}})}


def test_a_vendored_source_drops_a_member_naming_no_passed_role_and_adds_one_the_rule_does_not_read(corrections,
                                                                                                    tmp_path):
    # Budgets' "A list of roles to be attached", the roles its policy is attached to, and Cognito's SMS caller.
    role_source(corrections, tmp_path, [
        {"type": "Action", "member": "Roles", "passesNone": True},
        {"type": "Caller", "member": "SnsCallerArn", "namesRole": True}])
    assert r.entry_for("svc:CreateThing", ["svc"], ACTION)["roles"] == [
        {"member": "Caller.SnsCallerArn", "passedTo": "svc"}]
    covered = {"svc:CreateThing": {"passedTo": ["svc"], "clients": ["svc"]}}
    corrections.setattr(r, "load_models", lambda data, clients: ACTION)
    assert r._unmatched_corrections(covered, {"svc": ["svc"]}, tmp_path) == []


def test_a_vendored_key_of_the_requests_own_map_is_read_for_its_operation_alone(corrections, tmp_path):
    # Service Catalog's UpdateProvisionedProductProperties: "The LAUNCH_ROLE key accepts role ARNs".
    models = {"svc": model({"CreateThing": "In", "UpdateThing": "In"}, DEFINITION["shapes"])}
    role_source(corrections, tmp_path, [
        {"operation": "CreateThing", "member": "Definition", "key": "AssumeRole", "namesRole": True}])
    assert r.entry_for("svc:CreateThing", ["svc"], models)["roles"] == [
        {"member": "Definition{AssumeRole}", "passedTo": "svc"}]
    assert r.entry_for("svc:UpdateThing", ["svc"], models) == {"passedTo": ["svc"], "notRead": r.NO_ROLE_MEMBER}


def test_a_vendored_role_member_the_request_does_not_have_is_reported(corrections, tmp_path):
    corrections.setattr(r, "load_models", lambda data, clients: ACTION)
    covered = {"svc:CreateThing": {"passedTo": ["svc"], "clients": ["svc"]}}
    role_source(corrections, tmp_path, [{"type": "Caller", "member": "EumsCallerArn", "namesRole": True},
                                        {"type": "Gone", "member": "Roles", "passesNone": True}])
    assert r._unmatched_corrections(covered, {"svc": ["svc"]}, tmp_path) == [
        "ROLE_SOURCES gives svc's Caller.EumsCallerArn, which no operation there reads a role from",
        "ROLE_SOURCES gives svc's Gone.Roles, which no operation there reads a role from"]


def test_an_operation_naming_no_role_is_not_read_for_that_reason(corrections):
    empty = {"svc": model({"CreateThing": "In"}, {"In": structure(Name="String")})}
    assert r.entry_for("svc:CreateThing", ["svc"], empty) == {"passedTo": ["svc"], "notRead": r.NO_ROLE_MEMBER}


IDENTITY = {"svc": model({"CreateThing": "In"}, {"In": structure(Options="Options"),
                                                  "Options": structure(iamRoleForThingArn="String")})}


def test_an_operation_reading_no_role_fails_while_a_member_named_for_one_says_nothing(corrections, tmp_path):
    # OpenSearch's CreateApplication: iamRoleForIdentityCenterApplicationArn is named for a role the rule does not read.
    with pytest.raises(ValueError, match=r"svc:CreateThing: .* has Options\.iamRoleForThingArn; say what each names"):
        r.entry_for("svc:CreateThing", ["svc"], IDENTITY)
    # Its vendored source says it names one, or that it passes none.
    role_source(corrections, tmp_path, [{"type": "Options", "member": "iamRoleForThingArn", "namesRole": True}])
    assert r.entry_for("svc:CreateThing", ["svc"], IDENTITY)["roles"] == [
        {"member": "Options.iamRoleForThingArn", "passedTo": "svc"}]
    role_source(corrections, tmp_path, [{"type": "Options", "member": "iamRoleForThingArn", "passesNone": True}])
    assert r.entry_for("svc:CreateThing", ["svc"], IDENTITY) == {"passedTo": ["svc"], "notRead": r.PASSES_NONE}
    covered = {"svc:CreateThing": {"passedTo": ["svc"], "clients": ["svc"]}}
    corrections.setattr(r, "load_models", lambda data, clients: IDENTITY)
    assert r._unmatched_corrections(covered, {"svc": ["svc"]}, tmp_path) == []


def test_an_operation_reading_no_role_fails_while_a_member_documented_as_a_roles_arn_says_nothing(corrections):
    # CloudWatch Logs' CreateImportTask: "The ARN of the IAM role that grants CloudWatch Logs permission to import".
    documented = {"svc": model({"CreateThing": "In"}, {"In": structure(
        importer={"shape": "String", "documentation": "<p>The ARN of the IAM role that grants the service access.</p>"},
        kmsKey={"shape": "String", "documentation": "<p>The key policy must grant the IAM role access.</p>"})})}
    with pytest.raises(ValueError, match=r"svc:CreateThing: .* has importer; say what each names"):
        r.entry_for("svc:CreateThing", ["svc"], documented)


ALTERNATES = {"svc": model({"CreateSource": "In"}, {
    "In": structure(Parameters="Parameters", Credentials="Credentials"),
    "Credentials": structure(Alternates="ParametersList"),
    "ParametersList": {"type": "list", "member": {"shape": "Parameters"}},
    "Parameters": structure(RoleArn="String")})}


def test_a_vendored_member_holding_no_passed_role_leaves_out_every_role_it_holds(corrections, tmp_path):
    # QuickSight's AlternateDataSourceParameters: "The API operation compares the DataSourceParameters structure that's
    # in the request with the structures in the AlternateDataSourceParameters allow list."
    assert [role["member"] for role in r.entry_for("svc:CreateSource", ["svc"], ALTERNATES)["roles"]] == [
        "Credentials.Alternates[].RoleArn", "Parameters.RoleArn"]
    role_source(corrections, tmp_path, [{"type": "Credentials", "member": "Alternates", "passesNone": True}])
    assert r.entry_for("svc:CreateSource", ["svc"], ALTERNATES)["roles"] == [
        {"member": "Parameters.RoleArn", "passedTo": "svc"}]
    covered = {"svc:CreateSource": {"passedTo": ["svc"], "clients": ["svc"]}}
    corrections.setattr(r, "load_models", lambda data, clients: ALTERNATES)
    assert r._unmatched_corrections(covered, {"svc": ["svc"]}, tmp_path) == []


def test_an_operation_passing_none_of_the_roles_it_names_is_not_read_for_that_reason(corrections, tmp_path):
    # Budgets' "A list of roles to be attached" is the request's only role, and the vendored source says it passes
    # none.
    role_source(corrections, tmp_path, [{"type": "Action", "member": "Roles", "passesNone": True}])
    assert r.entry_for("svc:CreateThing", ["svc"], ACTION) == {"passedTo": ["svc"], "notRead": r.PASSES_NONE}


def test_an_operation_botocore_does_not_have_yet_is_not_read_until_a_bump_brings_it(corrections):
    before = {"svc": model({"CreateOther": "In"}, {"In": structure(Name="String")})}
    assert r.entry_for("svc:CreateThing", ["svc"], before) == {"passedTo": ["svc"],
                                                               "notRead": r.NOT_IN_BOTOCORE}
    bumped = {"svc": model({"CreateThing": "In"}, {"In": structure(RoleArn="String")})}
    assert r.entry_for("svc:CreateThing", ["svc"], bumped) == {"passedTo": ["svc"],
                                                               "roles": [{"member": "RoleArn", "passedTo": "svc"}]}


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
    document = r.build([reference("svc", {"CreateThing": ["svc"]}), reference("elsewhere", {"Op": ["x"]})],
                       "test", tmp_path, "botocore test")
    assert r.validate(document) == []
    assert r.derive(document, tmp_path) == []
    assert document["namespaces"] == {"svc": ["svc"]}
    assert document["otherNamespaces"] == ["elsewhere"]
    assert json.loads(r.render(document)) == document


def test_a_built_document_reads_a_rest_clients_operation_under_the_namespace_its_route_is_authorized_under(
        corrections, tmp_path):
    # OpenSearch Service's CreateDomain, listed in an opensearch document for the opensearch client, signing as es.
    write_models(tmp_path, SIMPLE)
    corrections.setattr(r, "rest_scopes", lambda data: {"svc": "svc"})
    document = r.build([reference("svcdoc", {"CreateThing": ["svc"]}, {"CreateThing": ["svc"]})],
                       "test", tmp_path, "botocore test")
    assert list(document["operations"]) == ["svc:CreateThing"]
    assert document["otherNamespaces"] == []
    assert r.derive(document, tmp_path) == []


def test_a_hand_edited_member_does_not_match_botocore(corrections, tmp_path):
    write_models(tmp_path, SIMPLE)
    document = r.build([reference("svc", {"CreateThing": ["svc"]})], "test", tmp_path, "botocore test")
    document["operations"]["svc:CreateThing"]["roles"].append({"member": "Other", "passedTo": "svc"})
    assert r.validate(document) == []
    assert len(r.derive(document, tmp_path)) == 1


def test_a_correction_naming_an_operation_the_reference_does_not_list_fails(corrections, tmp_path):
    write_models(tmp_path, SIMPLE)
    corrections.setattr(r, "NOT_READ", {"svc:Gone": "no member of the request names a role"})
    with pytest.raises(ValueError, match="svc:Gone"):
        r.build([reference("svc", {"CreateThing": ["svc"]})], "test", tmp_path, "botocore test")


def test_a_vendored_exclusion_no_operation_has_fails(corrections, tmp_path):
    write_models(tmp_path, SIMPLE)
    role_source(corrections, tmp_path, [{"operation": "CreateThing", "member": "Missing", "passesNone": True}])
    with pytest.raises(ValueError, match="no operation there reads a role from"):
        r.build([reference("svc", {"CreateThing": ["svc"]})], "test", tmp_path, "botocore test")


def signed(m: dict, name: str) -> dict:
    return {**m, "metadata": {**m["metadata"], "signingName": name}}


SIBLINGS = {"svc": signed(model({"CreateThing": "In"}, {"In": structure(Name="String")}), "svc"),
            "svcnext": signed(model({"CreateThing": "In", "Other": "In"},
                                    {"In": structure(Config="Config"), "Config": structure(KeyRoleArn="String")}),
                              "svc"),
            "unrelated": signed(model({"CreateThing": "In"}, {"In": structure(RoleArn="String")}), "elsewhere")}


def test_a_namespace_is_also_read_from_a_client_signing_as_its_listed_one(corrections, tmp_path):
    # OpenSearch's AssociatePackage: the reference lists the es client, whose request names no role, while the
    # opensearch client, which signs as es too, names the role its AssociationConfiguration passes.
    write_models(tmp_path, SIBLINGS)
    r._client_operations.cache_clear()
    document = r.build([reference("svc", {"CreateThing": ["svc"]})], "test", tmp_path, "botocore test")
    assert document["namespaces"] == {"svc": ["svc", "svcnext"]}
    assert document["operations"]["svc:CreateThing"]["roles"] == [{"member": "Config.KeyRoleArn", "passedTo": "svc"}]
    assert r.derive(document, tmp_path) == []
    # A file read from the listed client alone leaves out the one signing as it.
    document["namespaces"]["svc"] = ["svc"]
    assert r.derive(document, tmp_path)[0] == ("svc is read from ['svc'], but ['svcnext'] signs as one of them and "
                                               "models one of its operations; regenerate it")


def test_a_client_signing_by_its_endpoint_prefix_alone_is_a_sibling_too(tmp_path):
    prefixed = model({"CreateThing": "In"}, {"In": structure(Name="String")})
    prefixed["metadata"]["endpointPrefix"] = "svc"
    write_models(tmp_path, {"svc": signed(model({"CreateThing": "In"}, {"In": structure(Name="String")}), "svc"),
                            "prefixed": prefixed})
    r._client_operations.cache_clear()
    assert r.signing_siblings(tmp_path, ["svc"], ["CreateThing"]) == {"prefixed"}
    # One modelling none of the namespace's operations is not.
    assert r.signing_siblings(tmp_path, ["svc"], ["Other"]) == set()


def good_document() -> dict:
    return {"passing": PASSING, "namespaces": {"svc": ["svc"]}, "operations": {
        "svc:A": {"passedTo": ["svc"], "roles": [{"member": "Rule.Actions[].RoleArn", "passedTo": "svc"}]},
        "svc:B": {"passedTo": ["svc"], "roles": [{"member": "RoleArn", "passedTo": "svc"}]},
        "svc:C": {"passedTo": [], "notRead": "no member of the request names a role"}}}


def test_a_well_formed_document_validates():
    assert r.validate(good_document()) == []


@pytest.mark.parametrize("change, problem", [
    (lambda d: d["operations"]["svc:A"].update(notRead="x"), "exactly one"),
    (lambda d: d["operations"]["svc:C"].pop("notRead"), "exactly one"),
    # A member of a structure the request holds is read beside that structure's members as a member of its own, and a
    # resource is named by the request itself.
    (lambda d: d["operations"]["svc:A"]["roles"][0].update(member="Rule.Actions[]", when={"Name": ["a"]}),
     "unknown field"),
    (lambda d: d["operations"]["svc:A"]["roles"][0].update(when={"Name": ["a"]}, heldBy="Id"), "unknown field"),
    (lambda d: d["operations"]["svc:A"]["roles"][0].update(member="Rule..RoleArn"), "no member path"),
    (lambda d: d["operations"]["svc:A"]["roles"][0].update(passedTo="other"), "does not name"),
    (lambda d: d["operations"]["svc:A"]["roles"][0].pop("passedTo"), "goes to no service"),
    (lambda d: d["operations"]["svc:A"]["roles"][0].update(byName=False), "unknown field"),
    (lambda d: d["operations"]["svc:A"]["roles"][0].update(instanceProfile=True, taskDefinition=True), "unknown field"),
    (lambda d: d["operations"]["svc:A"]["roles"][0].update(when={"Name": ["b", "a"]}), "unknown field"),
    (lambda d: d["operations"]["svc:A"]["roles"][0].update(default={"role": "r"}), "unknown field"),
    (lambda d: d["operations"]["svc:A"]["roles"][0].update(default={"role": "a role", "unlessHolds": {"M": ["v"]}}),
     "unknown field"),
    (lambda d: d["operations"]["svc:A"]["roles"][0].update(
        default={"role": "r", "unlessHolds": {"M": ["v"]}, "heldBy": "a.b"}), "unknown field"),
    (lambda d: d["operations"]["svc:A"]["roles"][0].update(
        default={"role": "r", "unlessHolds": {"M": ["v"]}, "other": True}), "unknown field"),
    (lambda d: d["operations"]["svc:A"]["roles"][0].update(when={}), "unknown field"),
    (lambda d: d["operations"]["svc:A"]["roles"][0].update(heldBy="Id"), "unknown field"),
    (lambda d: d["operations"]["svc:A"]["roles"][0].update(when={"Type": ["LAUNCH"]}, heldBy="a.b"), "unknown field"),
    (lambda d: d["operations"]["svc:A"]["roles"][0].update(when={"Type": ["LAUNCH"]}, heldBy=1), "unknown field"),
    (lambda d: d["operations"]["svc:A"]["roles"][0].update(document={"Role Arn": False}), "unknown field"),
    (lambda d: d["operations"]["svc:A"]["roles"][0].update(document={"RoleArn": "no"}), "unknown field"),
    # The runbooks AWS owns are sorted runbook names, each with a parameter, beside an operation reading a runbook.
    (lambda d: d.update(ownedRunbooks={"B-Runbook": "Role", "A-Runbook": "Role"}), "not sorted"),
    (lambda d: d.update(ownedRunbooks={}), "empty"),
    (lambda d: d.update(ownedRunbooks={"A Runbook": "Role"}), "no runbook"),
    (lambda d: d.update(ownedRunbooks={"A-Runbook": "{{ Role }}"}), "no runbook parameter"),
    (lambda d: d.update(ownedRunbooks={"A-Runbook": "Role"}), "no operation reads a runbook"),
    # The runbook variables are the account's and the partition's, sorted, beside an operation reading a runbook.
    (lambda d: d.update(runbookVariables={"partition": "global:AWS_PARTITION", "account": "global:ACCOUNT_ID"}),
     "not sorted"),
    (lambda d: d.update(runbookVariables={}), "empty"),
    (lambda d: d.update(runbookVariables={"region": "global:REGION"}), "no account or partition"),
    (lambda d: d.update(runbookVariables={"account": "ACCOUNT_ID"}), "no account or partition"),
    (lambda d: d.update(runbookVariables={"account": "global:ACCOUNT_ID"}),
     "runbookVariables is given, but no operation reads a runbook"),
    # Only a document is read as YAML, while a member holds one of the values given.
    (lambda d: d["operations"]["svc:A"]["roles"][0].update(documentYamlWhen={"Format": ["YAML"]}), "unknown field"),
    (lambda d: d["operations"]["svc:A"]["roles"][0].update(document={"RoleArn": False}, documentYamlWhen={}),
     "unknown field"),
    (lambda d: d["operations"]["svc:A"]["roles"][0].update(document={"RoleArn": False},
                                                           documentYamlWhen={"Format": ["b", "a"]}), "unknown field"),
    (lambda d: d["operations"]["svc:A"]["roles"][0].update(instance=True, instanceProfile=True), "unknown field"),
    (lambda d: d["operations"]["svc:A"]["roles"][0].update(unless=["b", "a"]), "unknown field"),
    (lambda d: d["operations"]["svc:A"]["roles"][0].update(exceptRoles=[]), "unknown field"),
    (lambda d: d["operations"]["svc:A"]["roles"][0].update(launchTemplate={"id": "LaunchTemplateId"}), "unknown field"),
    (lambda d: d["operations"]["svc:A"]["roles"][0].update(
        launchTemplate={**TEMPLATE_KEYS, "group": "GroupName"}), "unknown field"),
    (lambda d: d["operations"].update({"other:D": {"passedTo": [], "notRead": "x"}}), "namespace the file reads"),
])
def test_a_malformed_document_is_rejected(change, problem):
    document = good_document()
    change(document)
    assert any(problem in p for p in r.validate(document)), r.validate(document)


def test_verify_fails_on_a_claim_aws_does_not_make_and_reports_an_added_operation():
    vendored = good_document()
    upstream = {"svc:A": {"passedTo": ["svc"], "clients": ["svc"]},
                "svc:B": {"passedTo": ["other"], "clients": ["svc"]},
                "svc:D": {"passedTo": ["svc"], "clients": ["svc"]},
                "elsewhere:E": {"passedTo": ["x"], "clients": ["elsewhere"]}}
    untrue, added = r.verify_against(vendored, upstream)
    assert len(untrue) == 2 and any("svc:B" in u for u in untrue) and any("svc:C" in u for u in untrue)
    assert added == ["elsewhere:E", "svc:D"]


def test_verify_fails_when_aws_lists_an_operation_for_a_client_the_file_does_not_read():
    untrue, _ = r.verify_against(good_document(), {
        "svc:A": {"passedTo": ["svc"], "clients": ["svc", "svcv2"]},
        "svc:B": {"passedTo": ["svc"], "clients": ["svc"]},
        "svc:C": {"passedTo": [], "clients": ["svc"]}})
    assert untrue == ["AWS lists svc:A for ['svc', 'svcv2'], which the file does not read"]


def test_the_vendored_file_is_well_formed():
    document = json.loads(r.OUTPUT.read_text(encoding="utf-8"))
    assert r.validate(document) == []
    assert r.stale_namespaces(document) == []
    assert document["operations"]["athena:CreateWorkGroup"]["roles"] == [
        {"member": "Configuration.ExecutionRole", "passedTo": "athena"}]
    assert document["operations"]["budgets:CreateBudgetAction"]["roles"] == [
        {"member": "ExecutionRoleArn", "passedTo": "budgets"}]
    # "Use an instance profile to pass an IAM role to an EC2 instance": the profile's ARN and name, by EC2's names.
    assert document["operations"]["ec2:RunInstances"]["roles"] == [
        {"member": "IamInstanceProfile.Arn", "passedTo": "ec2", "instanceProfile": True},
        {"member": "IamInstanceProfile.Name", "passedTo": "ec2", "instanceProfile": True}]
    # An option setting's Value names a role where its Name is IAM_ROLE_ARN, by the SQL Server Audit page's table.
    assert document["operations"]["rds:ModifyOptionGroup"]["roles"] == [
        {"member": "OptionsToInclude[OptionConfiguration].OptionSettings[OptionSetting].Value", "passedTo": "rds",
         "when": {"Name": ["IAM_ROLE_ARN"]}}]
    assert not any("byHand" in entry for entry in document["operations"].values())
    # Auto Scaling's guide names StartInstanceRefresh among the calls checking iam:PassRole for a launch template's
    # instance profile, which the reference does not list; a refresh's desired template is applied to its group.
    assert document["operations"]["autoscaling:StartInstanceRefresh"]["roles"][0] == {
        "member": "DesiredConfiguration.LaunchTemplate", "passedTo": "ec2",
        "launchTemplate": {**TEMPLATE_KEYS, "appliedTo": "AutoScalingGroupName"}}
    assert {"member": "ServiceLinkedRoleARN", "passedTo": "autoscaling", "exceptRoles": ["AWSServiceRoleForAutoScaling"]} \
        in document["operations"]["autoscaling:UpdateAutoScalingGroup"]["roles"]
    assert {"member": "InstanceId", "passedTo": "ec2", "instance": True, "unless": ["IamInstanceProfile"]} in document[
        "operations"]["autoscaling:CreateLaunchConfiguration"]["roles"]
    # A launch constraint's parameters document names its launch role by ARN or by name, by the type a create names
    # or, for an update, the constraint's own.
    assert document["operations"]["servicecatalog:CreateConstraint"]["roles"] == [
        {"member": "Parameters", "passedTo": "servicecatalog", "when": {"Type": ["LAUNCH"]},
         "document": {"LocalRoleName": True, "RoleArn": False}}]
    assert document["operations"]["servicecatalog:UpdateConstraint"]["roles"] == [
        {"member": "Parameters", "passedTo": "servicecatalog", "when": {"Type": ["LAUNCH"]}, "heldBy": "Id",
         "document": {"LocalRoleName": True, "RoleArn": False}}]
    # SNS names a delivery status role as one key of its attributes map, or as the value beside the attribute's name.
    assert {"member": "Attributes{SQSFailureFeedbackRoleArn}", "passedTo": "sns"} in document["operations"][
        "sns:CreateTopic"]["roles"]
    assert document["operations"]["sns:SetSubscriptionAttributes"]["roles"] == [
        {"member": "AttributeValue", "passedTo": "sns", "when": {"AttributeName": ["SubscriptionRoleArn"]}}]
    # An EKS access entry's principal is passed for the node types alone.
    assert document["operations"]["eks:CreateAccessEntry"]["roles"] == [
        {"member": "principalArn", "passedTo": "ec2", "when": {"type": ["EC2_LINUX", "EC2_WINDOWS"]}}]
    # A task's definition passes its roles to the service they trust.
    assert {"member": "taskDefinition", "passedTo": "ecs-tasks", "taskDefinition": "task-definition"} in document[
        "operations"]["ecs:RunTask"]["roles"]
    # An automation, a change request's runbooks and a remediation pass the role each runbook they run assumes.
    assert document["operations"]["ssm:StartAutomationExecution"]["roles"] == [
        {"member": "DocumentName", "passedTo": "ssm", "runbook": {"version": "DocumentVersion",
                                                                 "parameters": "Parameters"}}]
    assert document["operations"]["config:PutRemediationConfigurations"]["roles"] == [
        {"member": "RemediationConfigurations[].TargetId", "passedTo": "ssm",
         "runbook": {"version": "TargetVersion", "parameters": "Parameters", "values": "StaticValue.Values"}}]
    # A daemon's daemon task definition passes its roles as a task definition does.
    assert document["operations"]["ecs:CreateDaemon"]["roles"] == [
        {"member": "daemonTaskDefinitionArn", "passedTo": "ecs-tasks", "taskDefinition": "daemon-task-definition"}]
    # A dataset integration's role goes to the service its trust policy names; a pipeline's are read from its
    # configuration.
    assert document["operations"]["observabilityadmin:CreateDatasetIntegration"]["roles"] == [
        {"member": "RoleArn", "passedTo": "logs"}]
    assert document["operations"]["observabilityadmin:CreateTelemetryPipeline"]["roles"][0]["pipeline"]["sources"][
        "cloudwatch_logs"] == "logs"


# --------------------------------------------------------------------------- #
# The file against its generator's namespaces
# --------------------------------------------------------------------------- #
def namespaced(namespaces: list[str], operations: list[str], not_covered: dict[str, str],
               others: tuple[str, ...] = ()) -> dict:
    return {"passing": PASSING, "namespaces": {namespace: [namespace] for namespace in namespaces},
            "notCovered": dict(not_covered),
            "otherNamespaces": list(others), "operations": {operation: {} for operation in operations}}


def reads_svc(operation: str) -> bool:
    return r.namespace_of(operation) == "svc"


def test_a_file_holding_its_generators_namespaces_has_no_namespace_problem():
    document = namespaced(["svc"], ["svc:A"], {"gone": "not read yet"}, ("elsewhere",))
    assert r.namespace_problems(document, reads_svc, ["svc"], {"gone": "not read yet"}) == []


def test_a_namespace_taken_out_of_the_generator_but_left_in_the_file_is_a_problem():
    document = namespaced(["svc", "old"], ["svc:A", "old:B"], {})
    assert r.namespace_problems(document, reads_svc, ["svc"], {"old": "not read yet"}) == [
        "old:B is in the file, but its generator does not read it",
        "the file's namespaces are not its generator's: the file alone has ['old'], the generator alone reads []; "
        "regenerate it",
        "the file's reasons for the namespaces it does not read are not its generator's, for ['old']; regenerate it"]


def test_a_namespace_the_generator_reads_that_the_file_leaves_out_is_a_problem():
    assert r.namespace_problems(namespaced([], [], {}), reads_svc, ["svc"], {}) == [
        "the file's namespaces are not its generator's: the file alone has [], the generator alone reads ['svc']; "
        "regenerate it"]


def test_a_reason_changed_in_the_generator_alone_is_a_problem():
    document = namespaced(["svc"], [], {"x": "the old reason"})
    assert r.namespace_problems(document, reads_svc, ["svc"], {"x": "the new reason"}) == [
        "the file's reasons for the namespaces it does not read are not its generator's, for ['x']; regenerate it"]


def test_another_namespace_the_generator_reads_or_names_as_not_read_is_a_problem():
    document = namespaced(["svc"], [], {"x": "not read yet"}, ("svc", "x", "y"))
    assert r.namespace_problems(document, reads_svc, ["svc"], {"x": "not read yet"}) == [
        "the file's other namespaces include ['svc', 'x'], which its generator reads or names as not read"]


def test_verify_without_botocore_says_so_rather_than_reporting_drift(corrections, tmp_path, capsys):
    def missing(data):
        raise SystemExit("no botocore data directory found")
    corrections.setattr(r, "resolve_botocore_data", missing)
    output = tmp_path / "iam-passed-roles.json"
    output.write_text(json.dumps({**good_document(), "notCovered": {}, "otherNamespaces": []}), encoding="utf-8")
    assert r.main(["--verify", "--output", str(output)]) == 3
    assert "no botocore data directory found" in capsys.readouterr().err


def test_check_fails_a_file_its_generators_namespaces_no_longer_match(corrections, tmp_path, capsys):
    corrections.setattr(r, "derive", lambda document, data: [])
    corrections.setattr(r, "resolve_botocore_data", lambda data: (tmp_path, "botocore test"))
    output = tmp_path / "iam-passed-roles.json"
    output.write_text(json.dumps({**good_document(), "notCovered": {}, "otherNamespaces": []}), encoding="utf-8")
    corrections.setattr(r, "NOT_COVERED", {})
    assert r.main(["--check", "--output", str(output)]) == 0
    corrections.setattr(r, "NOT_COVERED", {"gone": "not read yet"})
    assert r.main(["--check", "--output", str(output)]) == 1
    assert "for ['gone']; regenerate it" in capsys.readouterr().err


def test_a_role_a_rest_request_carries_outside_its_body_is_read_from_there(corrections):
    m = model({"Op": "In"}, {"In": structure(roleArn={"shape": "String", "location": "uri", "locationName": "role"},
                                             QueryRoleArn={"shape": "String", "location": "querystring"},
                                             HeadRoleArn={"shape": "String", "location": "header",
                                                          "locationName": "x-role-arn"},
                                             Token={"shape": "String", "location": "header"})}, protocol="rest-json")
    assert r.entry_for("svc:Op", ["svc"], {"svc": m})["roles"] == [
        {"member": "HeadRoleArn", "passedTo": "svc", "in": "^x-role-arn"},
        {"member": "QueryRoleArn", "passedTo": "svc", "in": "?QueryRoleArn"},
        {"member": "roleArn", "passedTo": "svc", "in": "{role}"}]


def test_a_role_another_client_carries_in_its_body_is_read_from_the_body(corrections):
    old = model({"Op": "In"}, {"In": structure(Role={"shape": "String", "location": "querystring"})},
                protocol="rest-json")
    new = model({"Op": "In"}, {"In": structure(Role="String")}, protocol="rest-json")
    assert r.entry_for("svc:Op", ["svc"], {"svc": new, "svc@2014-11-11": old})["roles"] == [
        {"member": "Role", "passedTo": "svc"}]


def test_an_operation_of_a_namespace_the_file_does_not_have_is_added_unless_it_says_it_leaves_it_out():
    vendored = {"operations": {}, "namespaces": {"svc": ["svc"]}, "notCovered": {"left": "why"}}
    upstream = {operation: {"passedTo": [], "clients": []} for operation in ("left:Get", "new:Get", "svc:Get")}
    assert r.verify_against(vendored, upstream) == ([], ["new:Get", "svc:Get"])
