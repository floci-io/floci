#!/usr/bin/env python3
"""Tests for fetch_member_roles.py, on pages in the AWS API references' and guides' markup."""
from __future__ import annotations

import io
import json
import urllib.error
import urllib.request

import pytest

import fetch_member_roles as f
import vendored_sources

API = "https://docs.aws.amazon.com/svc/latest/APIReference/"
GUIDE = "https://docs.aws.amazon.com/svc/latest/userguide/"


def entry(anchor: str, member: str, description: str, kind: str = "String") -> str:
    return (f'<dt id="{anchor}"><b><code class="code">{member}</code></b></dt>'
            f'<dd><p>{description}</p><p>Type: {kind}</p><p>Required: No</p></dd>')


def api(*entries: str) -> str:
    return f'<div id="main-col-body"><dl>{"".join(entries)}</dl></div>'


def guide(title: str, content: str) -> str:
    return f'<html><head><title>{title}</title></head><body><div id="main-col-body">{content}</div></body></html>'


TRUST = ('<pre class="programlisting"><div class="code-btn-container"><div class="btn-copy-code" title="Copy">'
         '</div></div><code class="json">{ "Version":"2012-10-17", "Statement": [ { "Effect": "Allow", '
         '"Principal": { "Service": "svc.amazonaws.com" }, "Action": "sts:AssumeRole" } ] }</code></pre>')

# A map's entry listing the keys of its nested description, as Service Catalog's CreateServiceAction does.
DEFINITION = ('<dt id="svc-CreateThing-request-Definition"><b><code class="code">Definition</code></b></dt><dd>'
              '<p>The definition. Can be one of the following:</p><dl><dt>Name</dt><dd><p>The name.</p></dd>'
              '<dt>AssumeRole</dt><dd><p>The Amazon Resource Name (ARN) of the role that runs the action.</p></dd>'
              '</dl><p>Type: String to string map</p><p>Valid Keys: <code class="code">Name | AssumeRole</code></p>'
              '</dd>')

PAGES = {
    API + "API_Action.html": api(
        entry("svc-Type-Action-Roles", "Roles", "A list of roles to be attached.", "Array of strings"),
        entry("svc-Type-Action-PolicyArn", "PolicyArn", "The ARN of the policy to be attached.")),
    API + "API_Target.html": api(entry("svc-Type-Target-ExecutionRoleName", "ExecutionRoleName",
                                       "The execution role. If not specified, the default value is "
                                       "<code class=\"code\">Svc-ExecutionRole</code> .")),
    GUIDE + "targets.html": guide("Targets", "<p>This procedure also describes how to create the Svc-ExecutionRole "
                                             "role. You must create this role in every target account.</p>"),
    API + "API_CreateThing.html": api(DEFINITION, entry("svc-CreateThing-request-roleArn", "roleArn",
                                                        "The ARN of the role for the service to use.")),
    API + "API_UpdateThing.html": api(entry("svc-UpdateThing-request-Definition", "Definition", "A map.<p>Valid Keys: "
                                            "<code class=\"code\">Name | AssumeRole</code></p>", "map")),
    GUIDE + "service-role.html": guide("Create the service role - Svc", f"<p>You must create a service role for "
                                                                        f"your thing.</p>{TRUST}"),
}

DECLARATIONS = {
    "svc": (
        {"type": "Action", "member": "Roles", "reads": "passesNone", "page": API + "API_Action.html",
         "entry": "svc-Type-Action-Roles", "says": r"A list of roles to be attached\.",
         "guide": {"page": API + "API_Action.html", "entry": "svc-Type-Action-PolicyArn",
                   "says": r"The ARN of the policy to be attached\."}},
        {"type": "Target", "member": "ExecutionRoleName", "reads": "passesNone", "page": API + "API_Target.html",
         "entry": "svc-Type-Target-ExecutionRoleName",
         "says": r"If not specified, the default value is (?P<role>[A-Za-z0-9-]+) \.",
         "guide": {"page": GUIDE + "targets.html",
                   "says": r"how to create the {role} role\. You must create this role in every target account\."}},
        {"operation": "CreateThing", "member": "Definition", "key": "AssumeRole", "reads": "namesRole",
         "page": API + "API_CreateThing.html", "entry": "svc-CreateThing-request-Definition",
         "says": r"AssumeRole The Amazon Resource Name \(ARN\) of the role that runs the action\."},
        {"operation": "UpdateThing", "member": "Definition", "key": "AssumeRole", "reads": "namesRole",
         "page": API + "API_CreateThing.html", "entry": "svc-CreateThing-request-Definition",
         "says": r"AssumeRole The Amazon Resource Name \(ARN\) of the role that runs the action\.",
         "keysIn": {"page": API + "API_UpdateThing.html", "entry": "svc-UpdateThing-request-Definition"}},
        {"operation": "CreateThing", "member": "roleArn", "reads": "trustedBy", "page": API + "API_CreateThing.html",
         "entry": "svc-CreateThing-request-roleArn", "says": r"for the service to use",
         "rolePage": GUIDE + "service-role.html", "roleTitle": r"^Create the service role - ",
         "roleSays": r"You must create a service role for your thing\."},
    ),
}


@pytest.fixture
def declared(monkeypatch):
    monkeypatch.setattr(f, "DECLARATIONS", DECLARATIONS)


def test_each_declared_member_is_read_with_the_sentences_saying_what_it_names(declared):
    members = f.build("svc", lambda url: PAGES[url])["members"]
    assert [(m.get("type") or m["operation"], m["member"], m.get("key")) for m in members] == [
        ("Action", "Roles", None), ("Target", "ExecutionRoleName", None), ("CreateThing", "Definition", "AssumeRole"),
        ("UpdateThing", "Definition", "AssumeRole"), ("CreateThing", "roleArn", None)]
    roles, target, create, update, role_arn = members
    assert roles["passesNone"] is True and roles["sentence"] == "A list of roles to be attached."
    assert roles["guideSentence"] == "The ARN of the policy to be attached."
    # The guide's sentence is matched with the role name the description gives.
    assert target["guideSentence"].startswith("how to create the Svc-ExecutionRole role.")
    assert target["guidePage"] == GUIDE + "targets.html"
    # A key of a map, described in the nested list of its own entry or on another page listing it as valid.
    assert create["namesRole"] is True and "keysPage" not in create
    assert create["description"].startswith("The definition. Can be one of the following: Name The name.")
    assert update["keysPage"] == API + "API_UpdateThing.html"
    # The role's page by its title and its sentence, and the services its trust policy names.
    assert role_arn["trustedBy"] == ["svc.amazonaws.com"]
    assert role_arn["title"] == "Create the service role - Svc"
    assert role_arn["roleSentence"] == "You must create a service role for your thing."
    assert "passesNone" not in role_arn and "namesRole" not in role_arn


def test_the_source_lists_every_page_it_read_once(declared):
    assert f.build("svc", lambda url: PAGES[url])["_source"]["pages"] == [
        API + "API_Action.html", API + "API_Target.html", GUIDE + "targets.html", API + "API_CreateThing.html",
        API + "API_UpdateThing.html", GUIDE + "service-role.html"]


@pytest.mark.parametrize("url, change, message", [
    (API + "API_Action.html", lambda page: page.replace("svc-Type-Action-Roles", "svc-Type-Action-Other"),
     "has no entry svc-Type-Action-Roles"),
    (API + "API_Action.html", lambda page: page.replace("to be attached.", "to attach."), "0 times, not once"),
    (API + "API_Action.html", lambda page: page.replace("A list of roles to be attached.",
                                                        "A list of roles to be attached. A list of roles to be "
                                                        "attached."), "2 times, not once"),
    (GUIDE + "targets.html", lambda page: page.replace("Svc-ExecutionRole", "Other-Role"), "0 times, not once"),
    (API + "API_UpdateThing.html", lambda page: page.replace("Name | AssumeRole", "Name"),
     "does not list the key AssumeRole"),
    (API + "API_UpdateThing.html", lambda page: page.replace("Valid Keys:", "Keys:"), "lists no valid keys"),
    (GUIDE + "service-role.html", lambda page: page.replace(TRUST, ""), "gives no trust policy"),
    (GUIDE + "service-role.html", lambda page: page.replace("Create the service role", "Service roles"),
     "its title changed"),
])
def test_a_page_whose_wording_or_layout_changed_is_refused(declared, url, change, message):
    changed = dict(PAGES, **{url: change(PAGES[url])})
    with pytest.raises(ValueError, match=message):
        f.build("svc", lambda u: changed[u])


# An entry carrying no id, listed under its term, as the Redshift API reference's are.
TERMED = ('<div id="main-col-body"><dl><dt><span class="term">\n <b>RemoveRoles.RoleArn.N</b>\n </span></dt>'
          '<dd><p>Zero or more roles to disassociate. </p><p>Type: Array of strings</p></dd></dl></div>')


def test_an_entry_carrying_no_id_is_found_by_the_term_it_is_listed_under(monkeypatch):
    monkeypatch.setattr(f, "DECLARATIONS", {"svc": (
        {"operation": "ModifyThing", "member": "RemoveRoles", "reads": "passesNone",
         "page": API + "API_ModifyThing.html", "term": "RemoveRoles.RoleArn.N",
         "says": r"Zero or more roles to disassociate\."},)})
    (member,) = f.build("svc", lambda url: {API + "API_ModifyThing.html": TERMED}[url])["members"]
    assert member == {"operation": "ModifyThing", "member": "RemoveRoles", "page": API + "API_ModifyThing.html",
                      "description": "Zero or more roles to disassociate.",
                      "sentence": "Zero or more roles to disassociate.", "passesNone": True}
    renamed = TERMED.replace("RemoveRoles.RoleArn.N", "RemoveRoles.N")
    with pytest.raises(ValueError, match="has no entry RemoveRoles.RoleArn.N"):
        f.build("svc", lambda url: {API + "API_ModifyThing.html": renamed}[url])


def termed(*entries: tuple[str, str]) -> str:
    return ('<div id="main-col-body"><dl>' + "".join(
        f'<dt><span class="term">\n <b>{term}</b>\n </span></dt><dd><p>{text}</p><p>Type: String</p></dd>'
        for term, text in entries) + "</dl></div>")


GROUP_PAGE = API + "API_CreateGroup.html"
SPEC_PAGE = API + "API_TemplateSpecification.html"
POLICY_PAGE_GUIDE = GUIDE + "role.html"
CHECKS_PAGE = GUIDE + "permissions.html"
TEMPLATE_PAGES = {
    GROUP_PAGE: termed(("LaunchTemplate", "The launch template to launch instances with."),
                       ("GroupName", "The name of the group."),
                       ("Desired", "The desired configuration can name a new version of the current launch template."),
                       ("ServiceLinkedRoleARN", "The service-linked role. By default, the service uses a service-linked "
                                                "role named DefaultRole , which it creates."),
                       ("InstanceId", "The configuration derives attributes from the instance."),
                       ("IamInstanceProfile", "The instance profile.")),
    SPEC_PAGE: termed(("TemplateId", "The ID of the launch template."), ("TemplateName", "The name of the template."),
                      ("Version", "The version number.")),
    POLICY_PAGE_GUIDE: guide("Role", '<p>Pass a role to launch with a launch template.</p><pre class="programlisting">'
                                     '{"Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Action": '
                                     '"iam:PassRole", "Resource": "*", "Condition": {"StringEquals": {'
                                     '"iam:PassedToService": ["ec2.amazonaws.com", "ec2.amazonaws.com.cn"]}}}]}</pre>'
                                     "<p>Users who name a custom role need iam:PassRole.</p>"
                                     "<p>You can override the instance profile in the same request.</p>"),
    CHECKS_PAGE: guide("Permissions", "<p>When a user calls the CreateGroup , or StartRefresh APIs, the service checks. "
                                      "This is the iam:PassRole check.</p>"),
}


def template_declarations(**changes) -> dict:
    holder = {"operation": "CreateGroup", "member": "LaunchTemplate", "reads": "namesLaunchTemplate",
              "page": GROUP_PAGE, "term": "LaunchTemplate", "says": r"The launch template to launch instances with\.",
              "guide": {"page": POLICY_PAGE_GUIDE, "says": r"Pass a role to launch with a launch template\."},
              "policyPage": POLICY_PAGE_GUIDE,
              "appliedTo": {"member": "GroupName", "page": GROUP_PAGE, "term": "Desired",
                            "says": r"can name a new version of the current launch template\."}}
    return {"svc": (
        {**holder, **changes},
        {"operation": "CreateGroup", "member": "IamInstanceProfile", "reads": "namesInstanceProfile",
         "page": GROUP_PAGE, "term": "IamInstanceProfile", "says": r"The instance profile\."},
        {"operation": "CreateGroup", "member": "InstanceId", "reads": "namesInstance", "page": GROUP_PAGE,
         "term": "InstanceId", "says": r"The configuration derives attributes from the instance\.",
         "unless": {"member": "IamInstanceProfile", "page": POLICY_PAGE_GUIDE,
                    "says": r"You can override the instance profile in the same request\."}},
        {"operation": "CreateGroup", "member": "ServiceLinkedRoleARN", "reads": "sameRoleAs", "page": GROUP_PAGE,
         "term": "ServiceLinkedRoleARN", "says": r"The service-linked role\.",
         "sameRoleAs": {"operation": "PutGroup", "page": GROUP_PAGE, "term": "ServiceLinkedRoleARN"},
         "except": {"page": GROUP_PAGE, "term": "ServiceLinkedRoleARN",
                    "says": r"a service-linked role named (?P<role>[A-Za-z]+)\s*, which it creates\.",
                    "guide": {"page": POLICY_PAGE_GUIDE, "says": r"Users who name a custom role need iam:PassRole\."}}},
    )}


@pytest.fixture
def templates(monkeypatch):
    monkeypatch.setattr(f, "DECLARATIONS", template_declarations())
    monkeypatch.setattr(f, "LAUNCH_TEMPLATES", {"svc": {"page": SPEC_PAGE, "keys": {
        "id": ("TemplateId", r"The ID of the launch template\."), "name": ("TemplateName", r"The name of the template\."),
        "version": ("Version", r"The version number\.")}}})
    monkeypatch.setattr(f, "CHECKS", {"svc": {
        "page": CHECKS_PAGE, "says": r"When a user calls the (?P<operations>[A-Z][A-Za-z]+(?:\s*,\s*(?:or\s+)?"
                                     r"[A-Z][A-Za-z]+)+) APIs, the service checks\.",
        "also": r"This is the iam:PassRole check\.", "reads": "namesLaunchTemplate"}})
    return monkeypatch


def test_a_launch_template_s_keys_the_operations_checking_it_and_the_service_its_policy_names_are_read(templates):
    built = f.build("svc", TEMPLATE_PAGES.__getitem__)
    holder, _, instance, service_linked = built["members"]
    # The commercial partition's service of the policy's iam:PassedToService, and the member naming the group.
    assert holder["passedToService"] == ["ec2.amazonaws.com"] and holder["appliedTo"] == "GroupName"
    assert holder["namesLaunchTemplate"] is True
    assert [built["launchTemplate"][key] for key in ("id", "name", "version")] == ["TemplateId", "TemplateName",
                                                                                   "Version"]
    assert built["checks"][0]["operations"] == ["CreateGroup", "StartRefresh"]
    assert instance["namesInstance"] is True and instance["unless"] == ["IamInstanceProfile"]
    # A role described as another operation's is that operation's, but for the default the entry names.
    assert service_linked["sameRoleAs"] == {"operation": "PutGroup"}
    assert service_linked["exceptRoles"] == ["DefaultRole"]
    assert all(page in built["_source"]["pages"] for page in TEMPLATE_PAGES)


@pytest.mark.parametrize("changes, refusal", [
    ({"policyPage": CHECKS_PAGE}, "gives no iam:PassRole policy naming a service"),
    ({"appliedTo": {"member": "GroupName", "page": GROUP_PAGE, "term": "Desired", "says": r"the old template\."}},
     "not once"),
])
def test_a_launch_template_whose_policy_or_applied_sentence_is_gone_is_refused(templates, changes, refusal):
    templates.setattr(f, "DECLARATIONS", template_declarations(**changes))
    with pytest.raises(ValueError, match=refusal):
        f.build("svc", TEMPLATE_PAGES.__getitem__)


def test_a_member_yielding_to_one_not_declared_beside_it_is_refused(templates):
    declared = template_declarations()["svc"]
    templates.setattr(f, "DECLARATIONS", {"svc": tuple(d for d in declared if d["member"] != "IamInstanceProfile")})
    with pytest.raises(ValueError, match="no member declared beside it"):
        f.build("svc", TEMPLATE_PAGES.__getitem__)


SET_PAGE = API + "API_UpdateSet.html"
SELF_PAGE = GUIDE + "self-managed.html"
SET_PAGES = {
    SET_PAGE: termed(("AdminRoleArn", "Specify a role only if you use customized administrator roles."),
                     ("PermissionModel", "With service-managed permissions, the service creates the roles. You cannot "
                                         "modify PermissionModel if there are instances. Valid Values: SERVICE | SELF"),
                     ("SetName", "The name of the set.")),
    SELF_PAGE: guide("Self", "<p>Even when you don't specify the AdminRoleArn parameter, the IAM principal calling "
                             "CreateSet or UpdateSet must have iam:PassRole permission for the DefaultAdmin role.</p>"),
}
SET_DEFAULT = {"page": SELF_PAGE,
               "says": r"Even when you don't specify the (?P<member>[A-Za-z]+) parameter, the IAM principal calling "
                       r"(?P<operations>[A-Z][A-Za-z]+(?:,? (?:or )?[A-Z][A-Za-z]+)*) must have iam:PassRole permission "
                       r"for the (?P<role>[A-Za-z]+) role\.",
               "unlessHolds": {"member": "PermissionModel", "value": "SERVICE", "term": "PermissionModel",
                               "says": r"With service-managed permissions, the service creates the roles\."}}
SET_HELD_BY = {"member": "SetName", "page": SET_PAGE, "term": "PermissionModel",
               "says": r"You cannot modify PermissionModel if there are instances\."}


def set_declaration(default: dict, operation: str = "UpdateSet") -> dict:
    return {"svc": ({"operation": operation, "member": "AdminRoleArn", "reads": "namesRole", "page": SET_PAGE,
                     "term": "AdminRoleArn", "says": r"Specify a role only if you use customized administrator roles\.",
                     "default": default, "heldBy": SET_HELD_BY},)}


def test_a_default_role_the_guide_names_is_read_with_the_value_that_stops_it_and_the_resource_holding_it(monkeypatch):
    monkeypatch.setattr(f, "DECLARATIONS", set_declaration(SET_DEFAULT))
    built = f.build("svc", SET_PAGES.__getitem__)
    (member,) = built["members"]
    assert (member["absentRole"], member["absentUnless"], member["heldBy"]) == (
        "DefaultAdmin", {"PermissionModel": ["SERVICE"]}, "SetName")
    assert SELF_PAGE in built["_source"]["pages"] and "(absentRole)" in built["_source"]["note"]


@pytest.mark.parametrize("declaration, refusal", [
    (set_declaration(SET_DEFAULT, "PutSet"), "does not name PutSet's AdminRoleArn"),
    (set_declaration({**SET_DEFAULT, "unlessHolds": {**SET_DEFAULT["unlessHolds"], "value": "ORG"}}), "does not list ORG"),
])
def test_a_default_role_for_another_operation_or_an_unlisted_value_is_refused(monkeypatch, declaration, refusal):
    monkeypatch.setattr(f, "DECLARATIONS", declaration)
    with pytest.raises(ValueError, match=refusal):
        f.build("svc", SET_PAGES.__getitem__)


PREVIEW_PAGE = GUIDE + "preview.html"


def preview(endpoint: str) -> dict[str, str]:
    return {PREVIEW_PAGE: guide("Creating a thing in the preview environment", (
        '<p>To create a thing in the Preview Environment using the API, use the following endpoint.</p>'
        f'<pre class="programlisting"><code class="nohighlight">{endpoint}</code></pre>'))}


def test_a_preview_environment_s_service_is_the_name_its_endpoint_gives_before_the_region(monkeypatch):
    monkeypatch.setattr(f, "DECLARATIONS", {"svc": ()})
    monkeypatch.setattr(f, "PREVIEWS", {"svc": {
        "page": PREVIEW_PAGE, "says": r"To create a thing in the Preview Environment using the API, use the following "
                                      r"endpoint\. (?P<endpoint>\S+)"}})
    pages = preview("svc-preview.us-east-2.amazonaws.com")
    built = f.build("svc", pages.__getitem__)
    assert built["previews"] == [{
        "page": PREVIEW_PAGE, "endpoint": "svc-preview.us-east-2.amazonaws.com", "service": "svc-preview",
        "sentence": "To create a thing in the Preview Environment using the API, use the following endpoint. "
                    "svc-preview.us-east-2.amazonaws.com"}]
    assert built["members"] == [] and built["_source"]["pages"] == [PREVIEW_PAGE]
    assert not f.stale(built, pages)
    assert f.stale(built, preview("svc-beta.us-east-2.amazonaws.com"))
    with pytest.raises(ValueError, match="not a service's endpoint in a Region"):
        f.build("svc", preview("preview.example.com").__getitem__)


def test_a_namespace_without_a_preview_environment_writes_none(declared):
    assert "previews" not in f.build("svc", lambda url: PAGES[url])


# The EC2 API reference lists a member under the request's name and the response's.
PAIRED = ('<div id="main-col-body"><dl><dt><span class="term">\n <b>\n Arn\n </b> (request), <b>\n arn\n </b> '
          '(response)\n </span></dt><dd><p>The Amazon Resource Name (ARN) of the instance profile.</p>'
          '<p>Type: String</p></dd></dl></div>')


def test_a_member_naming_an_instance_profile_is_read_under_the_request_s_name(monkeypatch):
    profiles = GUIDE + "profiles.html"
    pages = {API + "API_Profile.html": PAIRED,
             profiles: guide("Use instance profiles", "<p>Use an instance profile to pass a role to a thing.</p>")}
    monkeypatch.setattr(f, "DECLARATIONS", {"svc": (
        {"type": "Profile", "member": "Arn", "reads": "namesInstanceProfile", "page": API + "API_Profile.html",
         "term": "Arn", "says": r"The Amazon Resource Name \(ARN\) of the instance profile\.",
         "guide": {"page": profiles, "says": r"Use an instance profile to pass a role to a thing\."}},)})
    built = f.build("svc", pages.__getitem__)
    (member,) = built["members"]
    assert member["namesInstanceProfile"] is True
    assert member["guideSentence"] == "Use an instance profile to pass a role to a thing."
    assert "namesInstanceProfile" in built["_source"]["note"]


def test_a_member_naming_a_task_definition_takes_its_roles_services_from_their_page(monkeypatch):
    running = GUIDE + "running.html"
    pages = {API + "API_RunThing.html": api(entry("svc-RunThing-request-definition", "definition",
                                                  "The family and revision of the definition to run.")),
             running: guide("Running", "<p>You must add iam:PassRole permissions for each role of the definition.</p>"),
             GUIDE + "service-role.html": PAGES[GUIDE + "service-role.html"]}
    monkeypatch.setattr(f, "DECLARATIONS", {"svc": (
        {"operation": "RunThing", "member": "definition", "reads": "namesTaskDefinition",
         "page": API + "API_RunThing.html", "entry": "svc-RunThing-request-definition",
         "says": r"The family and revision of the definition to run\.",
         "guide": {"page": running, "says": r"You must add iam:PassRole permissions for each role of the definition\."},
         "rolePage": GUIDE + "service-role.html", "roleTitle": r"^Create the service role - "},)})
    built = f.build("svc", pages.__getitem__)
    (member,) = built["members"]
    # The kind of definition is the resource the member's name gives, which its sentence names.
    assert member["namesTaskDefinition"] == "definition"
    assert member["trustedBy"] == ["svc.amazonaws.com"]
    assert member["guideSentence"] == "You must add iam:PassRole permissions for each role of the definition."
    assert "namesTaskDefinition" in built["_source"]["note"]
    # A daemon's daemonTaskDefinitionArn names a daemon-task-definition; a sentence not naming one fails.
    pages[API + "API_RunThing.html"] = api(entry("svc-RunThing-request-definition", "daemonDefinitionArn",
                                                 "The family and revision of the definition to run."))
    monkeypatch.setattr(f, "DECLARATIONS", {"svc": (
        {"operation": "RunThing", "member": "daemonDefinitionArn", "reads": "namesTaskDefinition",
         "page": API + "API_RunThing.html", "entry": "svc-RunThing-request-definition",
         "says": r"The family and revision of the definition to run\.",
         "rolePage": GUIDE + "service-role.html", "roleTitle": r"^Create the service role - "},)})
    with pytest.raises(ValueError, match="does not name a daemon definition"):
        f.build("svc", pages.__getitem__)


def sns_like(name: str, items: str) -> str:
    """An entry with no id, listing each name a map or a member takes with a dash, as SNS's API reference does."""
    return (f'<div id="main-col-body"><dl><dt><span class="term"><b>{name}</b></span></dt>'
            f'<dt><span class="term">{name}.entry.N.key (key)</span></dt><dd><p>The attributes:</p><ul>{items}</ul>'
            '<p>Type: String to string map</p></dd></dl></div>')


ROLE_ITEM = "<li><p><code class=\"code\">RoleArn</code> – The ARN of the IAM role that writes the logs.</p></li>"
OTHER_ITEM = "<li><p><code class=\"code\">DisplayName</code> – The display name.</p></li>"


def test_a_key_or_a_value_an_entry_lists_with_a_dash_is_read(monkeypatch):
    pages = {API + "API_CreateThing.html": sns_like("Attributes", OTHER_ITEM + ROLE_ITEM),
             API + "API_SetThing.html": sns_like("AttributeName", OTHER_ITEM + ROLE_ITEM)}
    says = r"RoleArn – The ARN of the IAM role that writes the logs\."
    monkeypatch.setattr(f, "DECLARATIONS", {"svc": (
        {"operation": "CreateThing", "member": "Attributes", "key": "RoleArn", "keyListed": True, "reads": "namesRole",
         "page": API + "API_CreateThing.html", "term": "Attributes", "says": says},
        {"operation": "SetThing", "member": "AttributeValue", "when": {"member": "AttributeName", "value": "RoleArn"},
         "reads": "namesRole", "page": API + "API_SetThing.html", "term": "AttributeName", "says": says})})
    built = f.build("svc", pages.__getitem__)
    keyed, beside = built["members"]
    assert keyed["key"] == "RoleArn" and keyed["sentence"] == "RoleArn – The ARN of the IAM role that writes the logs."
    assert beside["when"] == {"AttributeName": "RoleArn"}
    assert "(when)" in built["_source"]["note"]
    # A name the entry does not list fails, as a page whose layout changed does.
    monkeypatch.setattr(f, "DECLARATIONS", {"svc": (
        {"operation": "SetThing", "member": "AttributeValue", "when": {"member": "AttributeName", "value": "Missing"},
         "reads": "namesRole", "page": API + "API_SetThing.html", "term": "AttributeName", "says": says},)})
    with pytest.raises(ValueError, match="does not list Missing"):
        f.build("svc", pages.__getitem__)


POLICY_PAGE = API + "API_PutPolicy.html"
POLICY = api(
    entry("svc-PutPolicy-request-policyDocument", "policyDocument",
          "A subscription filter policy can include: RoleArn The ARN of an IAM role that delivers the events."),
    '<dt id="svc-PutPolicy-request-policyType"><b><code class="code">policyType</code></b></dt><dd><p>The type.</p>'
    "<p>Type: String</p><p>Valid Values: DATA_PROTECTION_POLICY | SUBSCRIPTION_FILTER_POLICY</p></dd>")


def policy_declaration(**changes) -> dict:
    return {"operation": "PutPolicy", "member": "policyDocument", "document": "RoleArn", "reads": "namesRole",
            "when": {"member": "policyType", "value": "SUBSCRIPTION_FILTER_POLICY",
                     "entry": "svc-PutPolicy-request-policyType"},
            "page": POLICY_PAGE, "entry": "svc-PutPolicy-request-policyDocument",
            "says": r"RoleArn The ARN of an IAM role that delivers the events\.", **changes}


def test_a_key_of_a_document_is_read_beside_a_value_another_entry_lists(monkeypatch):
    # A subscription filter policy's document names its role by RoleArn, for the policy type the policyType entry lists.
    monkeypatch.setattr(f, "DECLARATIONS", {"svc": (policy_declaration(),)})
    built = f.build("svc", {POLICY_PAGE: POLICY}.__getitem__)
    (member,) = built["members"]
    assert member["document"] == "RoleArn" and member["when"] == {"policyType": "SUBSCRIPTION_FILTER_POLICY"}
    assert "(document)" in built["_source"]["note"]


@pytest.mark.parametrize("changes, refusal", [
    ({"document": "DestinationArn"}, "does not name the key DestinationArn"),
    ({"when": {"member": "policyType", "value": "FIELD_INDEX_POLICY", "entry": "svc-PutPolicy-request-policyType"}},
     "does not list FIELD_INDEX_POLICY"),
])
def test_a_document_key_its_sentence_does_not_name_or_a_value_not_listed_is_refused(monkeypatch, changes, refusal):
    monkeypatch.setattr(f, "DECLARATIONS", {"svc": (policy_declaration(**changes),)})
    with pytest.raises(ValueError, match=refusal):
        f.build("svc", {POLICY_PAGE: POLICY}.__getitem__)


CHANGE_PAGE = API + "API_Change.html"
PRODUCTS_PAGE = API + "products.html"
EXAMPLE = """{
  "ChangeSet": [
    {"ChangeType": "AddDeliveryOptions",
     "DetailsDocument": {"DeliveryOptions": [{"Details": {"AmiSource": {
       "AccessRoleArn": "arn:aws:iam::123456789012:role/Ingestion", //Optional
       "UserName": "ec2-user"}}}]}},
    {"ChangeType": "RestrictRegions", "DetailsDocument": {"Regions": ["us-east-1"]}}
  ]
}"""
CHANGE_PAGES = {
    CHANGE_PAGE: api(entry("svc-Type-Change-DetailsDocument", "DetailsDocument",
                           "A JSON value holding the change type's details.")),
    PRODUCTS_PAGE: guide("Products", f"<pre class=\"programlisting\"><code>{EXAMPLE}</code></pre>"
                                     "<p>AccessRoleArn (string) – IAM role used to access the provided AMI.</p>")}


def change_declaration(document="DeliveryOptions[].Details.AmiSource.AccessRoleArn", value="AddDeliveryOptions"):
    return {"type": "Change", "member": "DetailsDocument", "reads": "namesRole", "page": CHANGE_PAGE,
            "entry": "svc-Type-Change-DetailsDocument", "says": r"A JSON value holding the change type's details\.",
            "document": document,
            "documentIn": {"page": PRODUCTS_PAGE, "says": r"AccessRoleArn \(string\) – IAM role used to access the "
                                                          r"provided AMI\."},
            "when": {"member": "ChangeType", "value": value,
                     "example": {"page": PRODUCTS_PAGE, "document": "DetailsDocument"}}}


def test_a_document_key_a_page_of_its_own_describes_is_read_where_a_request_example_holds_it(monkeypatch):
    # A change's details document names an AMI's role where the products page's request example for the change type
    # holds AccessRoleArn, the page's own entry for the key saying what it names; the example's comment is left out.
    monkeypatch.setattr(f, "DECLARATIONS", {"svc": (change_declaration(),)})
    built = f.build("svc", CHANGE_PAGES.__getitem__)
    (member,) = built["members"]
    assert member["document"] == "DeliveryOptions[].Details.AmiSource.AccessRoleArn"
    assert member["when"] == {"ChangeType": "AddDeliveryOptions"}
    assert member["documentSentence"] == "AccessRoleArn (string) – IAM role used to access the provided AMI."
    assert member["whenExample"] == "DetailsDocument" and member["whenPage"] == PRODUCTS_PAGE
    assert PRODUCTS_PAGE in built["_source"]["pages"]
    assert "(documentPage, documentSentence)" in built["_source"]["note"]
    assert "(whenExample)" in built["_source"]["note"]


@pytest.mark.parametrize("changes", [{"value": "RestrictRegions"},
                                     {"document": "DeliveryOptions[].AmiSource.AccessRoleArn"}])
def test_a_document_key_no_request_example_holds_for_the_value_is_refused(monkeypatch, changes):
    monkeypatch.setattr(f, "DECLARATIONS", {"svc": (change_declaration(**changes),)})
    with pytest.raises(ValueError, match="request examples give no ChangeType"):
        f.build("svc", CHANGE_PAGES.__getitem__)


CREATE_DOC_PAGE = API + "API_CreateDoc.html"
DOC_VARIABLES_PAGE = GUIDE + "doc-variables.html"
DOC_PAGES = {
    CREATE_DOC_PAGE: api(entry("svc-CreateDoc-request-Content", "Content", "The content, in JSON or YAML format."),
                         '<dt id="svc-CreateDoc-request-DocumentType"><b><code class="code">DocumentType</code></b>'
                         '</dt><dd><p>The type.</p><p>Type: String</p><p>Valid Values: Command | Automation</p></dd>',
                         '<dt id="svc-CreateDoc-request-DocumentFormat"><b><code class="code">DocumentFormat</code></b>'
                         '</dt><dd><p>The format can be JSON or YAML. JSON is the default.</p><p>Type: String</p>'
                         '<p>Valid Values: YAML | JSON</p></dd>'),
    DOC_VARIABLES_PAGE: guide("Variables", "<p>Constant ARN assumeRole at creation. The caller must be able to pass "
                                           "the given assumeRole.</p>"),
    GUIDE + "service-role.html": PAGES[GUIDE + "service-role.html"]}


def doc_declaration(**changes) -> dict:
    return {"operation": "CreateDoc", "member": "Content", "reads": "namesRole", "page": CREATE_DOC_PAGE,
            "entry": "svc-CreateDoc-request-Content", "says": r"The content, in JSON or YAML format\.",
            "document": "assumeRole",
            "documentIn": {"page": DOC_VARIABLES_PAGE,
                           "says": r"Constant ARN assumeRole at creation\. The caller must be able to pass the given "
                                   r"assumeRole\."},
            "when": {"member": "DocumentType", "value": "Automation", "entry": "svc-CreateDoc-request-DocumentType"},
            "documentYamlWhen": {"member": "DocumentFormat", "value": "YAML",
                                 "entry": "svc-CreateDoc-request-DocumentFormat",
                                 "says": r"The format can be JSON or YAML\. JSON is the default\."},
            "rolePage": GUIDE + "service-role.html", "roleSays": r"You must create a service role for your thing\.",
            **changes}


def test_a_document_is_yaml_where_its_format_member_says_so_and_its_role_goes_where_its_page_trusts(monkeypatch):
    # A runbook's content is in the format another member names, JSON by default, and names its role by assumeRole for
    # an Automation document, a role going to the service its page's trust policy is for, though the rule reads no
    # member named for a role.
    monkeypatch.setattr(f, "DECLARATIONS", {"svc": (doc_declaration(),)})
    built = f.build("svc", DOC_PAGES.__getitem__)
    (member,) = built["members"]
    assert member["document"] == "assumeRole" and member["when"] == {"DocumentType": "Automation"}
    assert member["documentYamlWhen"] == {"DocumentFormat": "YAML"}
    assert member["documentYamlWhenSentence"] == "The format can be JSON or YAML. JSON is the default."
    assert member["namesRole"] is True and member["trustedBy"] == ["svc.amazonaws.com"]
    assert member["roleSentence"] == "You must create a service role for your thing."
    assert "(documentYamlWhen, documentYamlWhenSentence)" in built["_source"]["note"]
    assert "(namesRole, trustedBy)" in built["_source"]["note"]
    # With no role page its role goes where the reference says, and with no format member it is JSON alone.
    declared = doc_declaration()
    del declared["rolePage"], declared["roleSays"], declared["documentYamlWhen"]
    monkeypatch.setattr(f, "DECLARATIONS", {"svc": (declared,)})
    (member,) = f.build("svc", DOC_PAGES.__getitem__)["members"]
    assert "documentYamlWhen" not in member and "trustedBy" not in member


@pytest.mark.parametrize("changes, refusal", [
    ({"says": r"The content, in JSON or YAML format\.", "documentYamlWhen": {
        "member": "DocumentFormat", "value": "TEXT", "entry": "svc-CreateDoc-request-DocumentFormat",
        "says": r"The format can be JSON or YAML\. JSON is the default\."}}, "does not list TEXT"),
    ({"says": r"The content, in JSON or YAML format\.", "documentYamlWhen": {
        "member": "DocumentFormat", "value": "YAML", "entry": "svc-CreateDoc-request-DocumentFormat",
        "says": r"YAML is the default\."}}, "YAML is the default"),
])
def test_a_yaml_format_its_entry_does_not_list_or_say_is_refused(monkeypatch, changes, refusal):
    monkeypatch.setattr(f, "DECLARATIONS", {"svc": (doc_declaration(**changes),)})
    with pytest.raises(ValueError, match=refusal):
        f.build("svc", DOC_PAGES.__getitem__)


def test_a_document_its_own_sentence_does_not_say_may_be_yaml_is_never_read_as_yaml(monkeypatch):
    pages = {**DOC_PAGES, CREATE_DOC_PAGE: DOC_PAGES[CREATE_DOC_PAGE].replace("JSON or YAML format", "JSON format")}
    monkeypatch.setattr(f, "DECLARATIONS", {"svc": (doc_declaration(says=r"The content, in JSON format\."),)})
    with pytest.raises(ValueError, match="does not say the document may be YAML"):
        f.build("svc", pages.__getitem__)


START_PAGE = API + "API_StartThing.html"
VALUES_PAGE = API + "API_StaticValue.html"
RUNBOOK_PAGE = GUIDE + "variables.html"
CHECK_PAGE = GUIDE + "troubleshooting.html"
RUNBOOK_PAGES = {
    START_PAGE: api(entry("svc-StartThing-request-DocumentName", "DocumentName", "The name of the runbook to run."),
                    entry("svc-StartThing-request-DocumentVersion", "DocumentVersion", "The version of the runbook."),
                    entry("svc-StartThing-request-Parameters", "Parameters", "The runbook's parameters.")),
    VALUES_PAGE: api(entry("svc-Type-StaticValue-Values", "Values", "A list of values, the ARN of the assumed role.")),
    RUNBOOK_PAGE: guide("Variables", "<p>A constant ARN at creation.</p><p>A runbook parameter must be declared.</p>"),
    CHECK_PAGE: guide("Troubleshooting", "<p>The user starting it may not pass the assume role.</p>")}


def runbook_declaration(**changes) -> dict:
    return {"operation": "StartThing", "member": "DocumentName", "reads": "namesRunbook", "page": START_PAGE,
            "entry": "svc-StartThing-request-DocumentName", "says": r"The name of the runbook to run\.",
            "runbook": {"version": ("DocumentVersion", r"The version of the runbook\."),
                        "parameters": ("Parameters", r"The runbook's parameters\."),
                        "values": {"path": "StaticValue.Values", "page": VALUES_PAGE,
                                   "entry": "svc-Type-StaticValue-Values",
                                   "says": r"A list of values, the ARN of the assumed role\."}}, **changes}


def test_a_member_naming_a_runbook_takes_the_members_beside_it_by_their_entries(monkeypatch):
    # An automation names its runbook, whose version and parameters the members beside it give, whose assumeRole takes
    # the forms the guide's variables page names, and which its troubleshooting page says the caller must pass.
    monkeypatch.setattr(f, "RUNBOOK", {"page": RUNBOOK_PAGE, "constant": r"A constant ARN at creation\.",
                                       "parameter": r"A runbook parameter must be declared\.",
                                       "check": {"page": CHECK_PAGE,
                                                 "says": r"The user starting it may not pass the assume role\."}})
    monkeypatch.setattr(f, "DECLARATIONS", {"svc": (runbook_declaration(),)})
    built = f.build("svc", RUNBOOK_PAGES.__getitem__)
    (member,) = built["members"]
    assert member["namesRunbook"] is True
    assert member["runbook"] == {
        "version": "DocumentVersion", "versionSentence": "The version of the runbook.",
        "parameters": "Parameters", "parametersSentence": "The runbook's parameters.",
        "values": "StaticValue.Values", "valuesPage": VALUES_PAGE,
        "valuesSentence": "A list of values, the ARN of the assumed role.", "page": RUNBOOK_PAGE,
        "constantSentence": "A constant ARN at creation.", "parameterSentence": "A runbook parameter must be declared.",
        "checkPage": CHECK_PAGE, "checkSentence": "The user starting it may not pass the assume role."}
    assert {VALUES_PAGE, RUNBOOK_PAGE, CHECK_PAGE} <= set(built["_source"]["pages"])
    assert "(namesRunbook, runbook)" in built["_source"]["note"]
    # A runbook's members without a member naming one, or a version entry saying something else, fails.
    for changes, refusal in (({"reads": "namesRole"}, "names a runbook without"),
                             ({"runbook": {**runbook_declaration()["runbook"],
                                           "version": ("DocumentVersion", r"The runbook's version\.")}},
                              "DocumentVersion")):
        monkeypatch.setattr(f, "DECLARATIONS", {"svc": (runbook_declaration(**changes),)})
        with pytest.raises(ValueError, match=refusal):
            f.build("svc", RUNBOOK_PAGES.__getitem__)


REFERENCE = "https://docs.aws.amazon.com/svc-runbooks/latest/userguide/"
CONTENTS = REFERENCE + "toc-contents.json"
INTRO_PAGE = REFERENCE + "reference.html"
ROLE_EXAMPLE = ("<pre class=\"programlisting\"><code class=\"yaml\">schemaVersion: '0.3'\nassumeRole: "
                "'<span>{</span><span>{</span>AutomationAssumeRole}}'\nparameters:\n  AutomationAssumeRole:\n"
                "    type: String\n    description: &gt;-\n      (Required) The ARN of the role that allows\n"
                "      Automation to act for you.\n  InstanceId:\n    type: String\n    description: The instance."
                "</code></pre>")
LISTED = ("<p><b>Parameters</b></p><ul class=\"itemizedlist\"><li class=\"listitem\"><p>AutomationAssumeRole</p>"
          "<p>Type: String</p><p>Description: (Optional) The Amazon Resource Name (ARN) of the AWS Identity and Access "
          "Management (IAM) role that allows Systems Manager Automation to perform the actions on your behalf. If no "
          "role is specified, Systems Manager Automation uses the permissions of the user that starts this runbook."
          "</p></li><li class=\"listitem\"><p>InstanceId</p><p>Description: (Required) The instances.</p></li></ul>")


VARIABLES = ("<h6>System variables</h6><table><thead><tr><th>Variable</th><th>Details</th></tr></thead>"
             "<tr><td><p><code class=\"code\">global:ACCOUNT_ID</code></p></td><td><p>The AWS account ID of the user "
             "or role in which Automation\n    runs.</p></td></tr>"
             "<tr><td><p><code class=\"code\">global:DATE</code></p></td><td><p>The date (at run time).</p></td></tr>"
             "<tr><td><p><code class=\"code\">global:AWS_PARTITION</code></p></td><td><p>The partition that the "
             "resource is in. For standard AWS Regions, the partition is <code class=\"code\">aws</code>.</p></td>"
             "</tr></table>")


def runbook_page(name: str, content: str) -> str:
    return guide(name, f'<h1 class="topictitle"><code class="code">{name}</code></h1>{content}')


OWNED_PAGES = {
    CONTENTS: json.dumps({"contents": [
        {"title": "Reference", "href": "reference.html"},
        {"title": "Amazon EC2", "href": "ec2.html", "contents": [
            {"title": "AWS-RestartThing", "href": "restart.html"}, {"title": "AWSSupport-FixThing", "href": "fix.html"},
            {"title": "AWSPremiumSupport-CollectThing", "href": "collect.html"},
            {"title": "AWS-BackUpThing", "href": "back-up.html"}]},
        # A runbook listed under two services is read once.
        {"title": "Amazon S3", "href": "s3.html", "contents": [{"title": "AWS-RestartThing", "href": "restart.html"}]}]}),
    INTRO_PAGE: guide("Reference", "<p>This reference describes each of the runbooks owned by AWS.</p>"),
    RUNBOOK_PAGE: guide("Variables", "<p>A constant ARN at creation.</p><p>A runbook parameter must be declared.</p>"
                        + ROLE_EXAMPLE + VARIABLES),
    REFERENCE + "ec2.html": guide("Amazon EC2", "<h1>Amazon EC2</h1><p>The runbooks for Amazon EC2.</p>"),
    REFERENCE + "s3.html": guide("Amazon S3", "<h1>Amazon S3</h1><p>The runbooks for Amazon S3.</p>"),
    # Its parameter list.
    REFERENCE + "restart.html": runbook_page("AWS-RestartThing", LISTED),
    # Its instructions, the description in a list below the parameter's own item.
    REFERENCE + "fix.html": runbook_page("AWSSupport-FixThing", (
        "<ol><li><p>For the input parameters, enter the following:</p><ul class=\"itemizedlist\">"
        "<li class=\"listitem\"><p><b>AutomationAssumeRole (Optional):</b></p><ul><li><p>Description: (Optional) The "
        "Amazon Resource Name (ARN) of the IAM role that allows SSM Automation to perform the actions on your behalf."
        "</p></li></ul></li></ul></li></ol>")),
    # A definition list, naming the parameter as the runbook's schema does.
    REFERENCE + "collect.html": runbook_page("AWSPremiumSupport-CollectThing", (
        "<dl><dt><span class=\"term\"><code class=\"code\">assumeRole</code></span></dt><dd><p><b>Description:</b> "
        "(Optional) The ARN of the role that allows the Automation runbook to perform the actions on your behalf.</p>"
        "</dd></dl>")),
    # The role of a function the runbook creates is not the one it runs with.
    REFERENCE + "back-up.html": runbook_page("AWS-BackUpThing", (
        "<ul><li><p>LambdaAssumeRole</p><p>Description: (Optional) The ARN of the role that allows Lambda created by "
        "Automation to perform the actions on your behalf.</p></li></ul>")),
}


def owned_declaration(**changes) -> dict:
    return {**f.OWNED_RUNBOOKS["ssm"], "contents": CONTENTS, "page": INTRO_PAGE,
            "says": r"This reference describes each of the runbooks owned by AWS\.", "rolePage": RUNBOOK_PAGE,
            "roleSays": r"The ARN of the role that allows Automation to act for you\.", **changes}


@pytest.fixture
def owned(monkeypatch):
    monkeypatch.setattr(f, "RUNBOOK", {"page": RUNBOOK_PAGE, "constant": r"A constant ARN at creation\.",
                                       "parameter": r"A runbook parameter must be declared\.",
                                       "check": {"page": CHECK_PAGE,
                                                 "says": r"The user starting it may not pass the assume role\."}})
    monkeypatch.setattr(f, "DECLARATIONS", {"svc": (runbook_declaration(),)})
    monkeypatch.setattr(f, "OWNED_RUNBOOKS", {"svc": owned_declaration()})
    return {**RUNBOOK_PAGES, **OWNED_PAGES}


def test_the_runbooks_aws_owns_are_read_with_the_parameter_their_pages_describe_as_their_role(owned):
    # Each runbook page the reference's contents list names its role parameter in its parameter list, its instructions
    # or a definition list, in the words of the example runbook whose assumeRole names such a parameter.
    built = f.build("svc", owned.__getitem__)
    runbooks = built["ownedRunbooks"]
    assert {key: value for key, value in runbooks.items() if key != "runbooks"} == {
        "page": INTRO_PAGE, "sentence": "This reference describes each of the runbooks owned by AWS.",
        "contents": CONTENTS, "rolePage": RUNBOOK_PAGE, "roleExample": "assumeRole: '{{AutomationAssumeRole}}'",
        "roleSentence": "The ARN of the role that allows Automation to act for you."}
    assert runbooks["runbooks"] == [
        {"runbook": "AWS-RestartThing", "page": REFERENCE + "restart.html", "parameter": "AutomationAssumeRole",
         "sentence": "The Amazon Resource Name (ARN) of the AWS Identity and Access Management (IAM) role that allows "
                     "Systems Manager Automation to perform the actions on your behalf."},
        {"runbook": "AWSPremiumSupport-CollectThing", "page": REFERENCE + "collect.html", "parameter": "assumeRole",
         "sentence": "The ARN of the role that allows the Automation runbook to perform the actions on your behalf."},
        {"runbook": "AWSSupport-FixThing", "page": REFERENCE + "fix.html", "parameter": "AutomationAssumeRole",
         "sentence": "The Amazon Resource Name (ARN) of the IAM role that allows SSM Automation to perform the actions "
                     "on your behalf."}]
    assert {CONTENTS, INTRO_PAGE, RUNBOOK_PAGE} <= set(built["_source"]["pages"])
    assert "(ownedRunbooks)" in built["_source"]["note"]
    # The variables page's table gives the system variables a runbook names its account and partition by.
    assert built["runbookVariables"] == {"page": RUNBOOK_PAGE, "variables": [
        {"variable": "global:ACCOUNT_ID", "value": "account",
         "sentence": "The AWS account ID of the user or role in which Automation runs."},
        {"variable": "global:AWS_PARTITION", "value": "partition", "sentence": "The partition that the resource is in."}]}
    assert "(runbookVariables)" in built["_source"]["note"]
    assert not f.stale(built, owned)
    # A runbook page AWS rewords is a source to fetch again, and so is a variable AWS renames.
    reworded = {**owned, REFERENCE + "restart.html": owned[REFERENCE + "restart.html"].replace(
        "Systems Manager Automation to perform", "SSM Automation to perform")}
    assert f.stale(built, reworded)
    assert f.stale(built, {**owned, RUNBOOK_PAGE: owned[RUNBOOK_PAGE].replace("global:ACCOUNT_ID", "global:ACCOUNT")})


@pytest.mark.parametrize("change, refusal", [
    # A page naming two parameters as its role.
    (lambda pages: pages.update({REFERENCE + "restart.html": runbook_page("AWS-RestartThing", LISTED.replace(
        "<p>InstanceId</p><p>Description: (Required) The instances.</p>", "<p>OtherRole</p><p>Description: The "
        "ARN of the role that allows Automation to perform actions on your behalf.</p>"))}), "not one runbook's one"),
    # An example whose assumeRole names a parameter it does not describe so.
    (lambda pages: pages.update({RUNBOOK_PAGE: pages[RUNBOOK_PAGE].replace("{</span>AutomationAssumeRole}}",
                                                                            "{</span>InstanceId}}")}),
     "has no example runbook"),
    (lambda pages: pages.update({INTRO_PAGE: guide("Reference", "<p>Runbooks.</p>")}), "0 times"),
    (lambda pages: pages.update({CONTENTS: json.dumps({"contents": [{"href": "ec2.html"}]})}), "lists no runbook"),
    # A page listing a parameter other pages describe as a runbook's role, in other words.
    (lambda pages: pages.update({REFERENCE + "fix.html": pages[REFERENCE + "fix.html"].replace(
        "allows SSM Automation to perform the actions on your behalf", "Automation runs with")}), "in other words"),
    # A table of contents that does not parse, or lists a page outside the reference.
    (lambda pages: pages.update({CONTENTS: "<html>Service Unavailable</html>"}), "is no table of contents"),
    (lambda pages: pages.update({CONTENTS: json.dumps({"contents": [
        {"href": "restart.html"}, {"href": "https://elsewhere.example/restart.html"}]})}), "which is no page of"),
    (lambda pages: pages.update({CONTENTS: json.dumps({"contents": [{"href": "../../other/restart.html"}]})}),
     "which is no page of"),
    # A variables table describing the account in other words.
    (lambda pages: pages.update({RUNBOOK_PAGE: pages[RUNBOOK_PAGE].replace("in which Automation", "Automation")}),
     "describes 0 system variables"),
])
def test_runbook_pages_whose_wording_changed_are_refused(owned, change, refusal):
    change(owned)
    with pytest.raises(ValueError, match=refusal):
        f.build("svc", owned.__getitem__)


def with_runbook(pages: dict, name: str, href: str, content: str) -> dict:
    """The pages, the reference's contents also listing the runbook `name` on the page `href` holding `content`."""
    contents = json.loads(pages[CONTENTS])
    contents["contents"][1]["contents"].append({"title": name, "href": href})
    return {**pages, CONTENTS: json.dumps(contents), REFERENCE + href: runbook_page(name, content)}


PERMISSIONS = ("<h2>Required IAM permissions</h2><p>The {parameter} parameter requires the following actions to "
               "successfully use the runbook.</p><ul><li><p>ec2:DescribeInstances</p></li></ul>")


def test_a_runbook_page_naming_its_role_only_in_its_required_permissions_is_read_by_them(owned):
    # AWSEC2-SQLServerDBRestore's page lists no role parameter, but its required permissions open with "The
    # AutomationAssumeRole parameter requires the following actions to successfully use the runbook.", a parameter
    # other pages describe as their role.
    pages = with_runbook(owned, "AWSEC2-RestoreThing", "restore.html", (
        "<p><b>Parameters</b></p><ul><li><p>DatabaseNames</p><p>Description: (Optional) The databases.</p></li></ul>"
        + PERMISSIONS.format(parameter="AutomationAssumeRole")))
    # The role a function the runbook makes needs is not the one it runs with, though its page words it alike.
    pages = with_runbook(pages, "AWSSupport-TroubleshootThing", "troubleshoot.html",
                         PERMISSIONS.format(parameter="LambdaExecutionRole"))
    built = f.build("svc", pages.__getitem__)["ownedRunbooks"]["runbooks"]
    runbooks = {runbook["runbook"]: runbook for runbook in built}
    assert runbooks["AWSEC2-RestoreThing"] == {
        "runbook": "AWSEC2-RestoreThing", "page": REFERENCE + "restore.html", "parameter": "AutomationAssumeRole",
        "sentence": "The AutomationAssumeRole parameter requires the following actions to successfully use the "
                    "runbook."}
    assert "AWSSupport-TroubleshootThing" not in runbooks
    # The sentence read is the one opening the required permissions, right after their heading: the same words
    # elsewhere on a page name no role.
    elsewhere = with_runbook(owned, "AWSEC2-ElsewhereThing", "elsewhere.html", (
        "<p>The AutomationAssumeRole parameter requires the following actions to successfully use the runbook.</p>"
        "<h2>Required IAM permissions</h2><p>See the policy below.</p>"))
    assert "AWSEC2-ElsewhereThing" not in {runbook["runbook"] for runbook in f.build(
        "svc", elsewhere.__getitem__)["ownedRunbooks"]["runbooks"]}
    # A page describing its role in its parameter list and giving it the actions as well reads as before.
    agreeing = {**pages, REFERENCE + "restart.html": runbook_page("AWS-RestartThing", LISTED + PERMISSIONS.format(
        parameter="AutomationAssumeRole"))}
    assert {runbook["runbook"]: runbook for runbook in f.build("svc", agreeing.__getitem__)["ownedRunbooks"][
        "runbooks"]}["AWS-RestartThing"]["sentence"].startswith("The Amazon Resource Name (ARN) of the AWS Identity")


@pytest.mark.parametrize("page, refusal", [
    # A page describing one role parameter and giving the actions to another runbooks describe as theirs.
    (runbook_page("AWS-RestartThing", LISTED + PERMISSIONS.format(parameter="assumeRole")), "gives the actions to"),
    # A page giving the actions to two such parameters, one in the sentence listing them after a colon.
    (runbook_page("AWS-RestartThing", PERMISSIONS.format(parameter="AutomationAssumeRole")
                  + "<p><b>Required IAM Permissions</b></p><p>The assumeRole parameter requires the following actions: "
                    "ec2:DescribeImages</p>"), "not one runbook's one parameter"),
])
def test_runbook_pages_whose_required_permissions_disagree_with_their_role_are_refused(owned, page, refusal):
    with pytest.raises(ValueError, match=refusal):
        f.build("svc", {**owned, REFERENCE + "restart.html": page}.__getitem__)


def test_the_runbooks_aws_owns_are_read_only_beside_a_member_naming_a_runbook(owned, monkeypatch):
    monkeypatch.setattr(f, "DECLARATIONS", {"svc": ({key: value for key, value in runbook_declaration().items()
                                                      if key != "runbook"} | {"reads": "namesRole"},)})
    with pytest.raises(ValueError, match="declares no member naming a runbook"):
        f.build("svc", owned.__getitem__)


def test_a_runbook_already_vendored_is_dropped_only_where_aws_retired_it_or_its_role(owned, monkeypatch, tmp_path):
    # The vendored file holds AWS-RestartThing, and AWS-GoneThing, whose page the contents no longer list.
    monkeypatch.setattr(f, "SOURCES", tmp_path)
    (tmp_path / "svc-roles.json").write_text(json.dumps({"ownedRunbooks": {"runbooks": [
        {"runbook": "AWS-GoneThing", "page": REFERENCE + "gone.html", "parameter": "AutomationAssumeRole",
         "sentence": "s"},
        {"runbook": "AWS-RestartThing", "page": REFERENCE + "restart.html", "parameter": "AutomationAssumeRole",
         "sentence": "s"}]}}), encoding="utf-8")
    names = [runbook["runbook"] for runbook in f.build("svc", owned.__getitem__)["ownedRunbooks"]["runbooks"]]
    assert "AWS-GoneThing" not in names and "AWS-RestartThing" in names
    # A page laid out anew, which still names the parameter but no longer as a role the script reads, fails it.
    relaid = {**owned, REFERENCE + "restart.html": runbook_page("AWS-RestartThing", (
        "<table><tr><td>AutomationAssumeRole</td><td>The role Automation takes.</td></tr></table>"))}
    with pytest.raises(ValueError, match="still names AutomationAssumeRole, the role of AWS-RestartThing"):
        f.build("svc", relaid.__getitem__)
    # A page no longer naming it is a runbook that no longer takes that role.
    retired = {**owned, REFERENCE + "restart.html": runbook_page("AWS-RestartThing", "<p>It takes no role.</p>")}
    names = [runbook["runbook"] for runbook in f.build("svc", retired.__getitem__)["ownedRunbooks"]["runbooks"]]
    assert "AWS-RestartThing" not in names


def test_documentation_the_script_cannot_read_as_it_expects_fails_it_plainly(owned, capsys):
    owned[CONTENTS] = "<html>Service Unavailable</html>"
    assert f.main([], fetch=owned.__getitem__) == 2
    assert "is no table of contents" in capsys.readouterr().err


def test_a_redirect_is_followed_only_within_the_site_asked():
    redirects = f._SameSiteRedirects()
    asked = urllib.request.Request(INTRO_PAGE)
    assert redirects.redirect_request(asked, None, 301, "Moved", {}, REFERENCE + "moved.html").full_url == (
        REFERENCE + "moved.html")
    for elsewhere in ("https://elsewhere.example/reference.html", "http://docs.aws.amazon.com/reference.html"):
        with pytest.raises(urllib.error.HTTPError, match="redirects off its site"):
            redirects.redirect_request(asked, None, 301, "Moved", {}, elsewhere)


def test_a_page_failing_now_and_then_is_asked_for_again(monkeypatch):
    answers = iter([OSError("HTTP Error 404"), OSError("timed out"), io.BytesIO(b"<html/>")])
    slept: list[int] = []

    class Answers:
        def open(self, request, timeout):
            answer = next(answers)
            if isinstance(answer, Exception):
                raise answer
            return answer

    monkeypatch.setattr(f, "_OPENER", Answers())
    monkeypatch.setattr(vendored_sources.time, "sleep", slept.append)
    assert f.fetch_url(INTRO_PAGE) == "<html/>"
    assert slept == [2, 4]
    # A page failing every time fails the script.
    class Refused:
        def open(self, request, timeout):
            raise OSError("HTTP Error 404")

    monkeypatch.setattr(f, "_OPENER", Refused())
    with pytest.raises(OSError, match="404"):
        f.fetch_url(INTRO_PAGE)


SETTING_PAGE = API + "API_UpdateSetting.html"
SETTING = api(
    entry("svc-UpdateSetting-request-SettingValue", "SettingValue",
          "The new value. For <code class=\"code\">/svc/managed/default-role</code> , enter the name of an IAM role."),
    '<dt id="svc-UpdateSetting-request-SettingId"><b><code class="code">SettingId</code></b></dt><dd><p>The id.</p>'
    '<ul class="itemizedlist"><li class="listitem"><p><code class="code">/svc/managed/activation-tier</code></p></li>'
    '<li class="listitem"><p><code class="code">/svc/managed/default-role</code></p></li></ul>'
    "<p>Type: String</p></dd>")


@pytest.mark.parametrize("value, refusal", [("/svc/managed/default-role", None),
                                            ("/svc/managed/other-role", "does not list /svc/managed/other-role")])
def test_a_setting_id_an_entry_lists_as_a_path_is_a_value_it_lists(monkeypatch, value, refusal):
    # SSM's UpdateServiceSetting SettingId entry lists each setting's id, a path, as an item of its own.
    monkeypatch.setattr(f, "DECLARATIONS", {"svc": (
        {"operation": "UpdateSetting", "member": "SettingValue", "reads": "namesRole", "page": SETTING_PAGE,
         "entry": "svc-UpdateSetting-request-SettingValue",
         "says": r"For /svc/managed/default-role ?, enter the name of an IAM role\.",
         "when": {"member": "SettingId", "value": value, "entry": "svc-UpdateSetting-request-SettingId"}},)})
    if refusal is not None:
        with pytest.raises(ValueError, match=refusal):
            f.build("svc", {SETTING_PAGE: SETTING}.__getitem__)
        return
    (member,) = f.build("svc", {SETTING_PAGE: SETTING}.__getitem__)["members"]
    assert member["when"] == {"SettingId": "/svc/managed/default-role"}


CREATE_PAGE = API + "API_CreateThing.html"
UPDATE_PAGE = API + "API_UpdateThing.html"
THING_PAGES = {
    CREATE_PAGE: api('<dt id="svc-CreateThing-request-Type"><b><code class="code">Type</code></b></dt><dd><p>The type.'
                     '</p><ul class="itemizedlist"><li class="listitem"><p><code class="code">LAUNCH</code></p></li>'
                     '<li class="listitem"><p><code class="code">NOTIFICATION</code></p></li></ul>'
                     '<p>Type: String</p></dd>'),
    UPDATE_PAGE: api(entry("svc-UpdateThing-request-Id", "Id", "The identifier of the thing."),
                     entry("svc-UpdateThing-request-Parameters", "Parameters",
                           "LAUNCH Specify the RoleArn property as follows: RoleArn")),
}


def thing_declaration(**changes) -> dict:
    return {"operation": "UpdateThing", "member": "Parameters", "document": "RoleArn", "reads": "namesRole",
            "page": UPDATE_PAGE, "entry": "svc-UpdateThing-request-Parameters",
            "says": r"Specify the RoleArn property as follows: RoleArn",
            "when": {"member": "Type", "value": "LAUNCH", "page": CREATE_PAGE, "entry": "svc-CreateThing-request-Type"},
            "heldBy": {"member": "Id", "page": UPDATE_PAGE, "entry": "svc-UpdateThing-request-Id",
                       "says": r"The identifier of the thing\."}, **changes}


def test_an_update_naming_no_type_is_read_by_its_resource_s_a_value_another_operation_s_entry_lists(monkeypatch):
    # Service Catalog's UpdateConstraint goes by the type of the constraint its Id names, which CreateConstraint's Type
    # entry lists as list items.
    monkeypatch.setattr(f, "DECLARATIONS", {"svc": (thing_declaration(),)})
    built = f.build("svc", THING_PAGES.__getitem__)
    (member,) = built["members"]
    assert (member["when"], member["whenPage"], member["heldBy"], member["heldBySentence"]) == (
        {"Type": "LAUNCH"}, CREATE_PAGE, "Id", "The identifier of the thing.")
    assert CREATE_PAGE in built["_source"]["pages"] and "(heldBy)" in built["_source"]["note"]


@pytest.mark.parametrize("changes, refusal", [
    ({"when": {"member": "Type", "value": "STACKSET", "page": CREATE_PAGE, "entry": "svc-CreateThing-request-Type"}},
     "does not list STACKSET"),
    ({"heldBy": {"member": "Id", "page": UPDATE_PAGE, "entry": "svc-UpdateThing-request-Id", "says": r"The name\."}},
     "not once"),
])
def test_a_value_another_operation_s_entry_does_not_list_or_a_resource_its_entry_does_not_name_is_refused(
        monkeypatch, changes, refusal):
    monkeypatch.setattr(f, "DECLARATIONS", {"svc": (thing_declaration(**changes),)})
    with pytest.raises(ValueError, match=refusal):
        f.build("svc", THING_PAGES.__getitem__)


def test_a_declaration_reading_an_unknown_kind_is_refused(monkeypatch):
    monkeypatch.setattr(f, "DECLARATIONS", {"svc": ({**DECLARATIONS["svc"][0], "reads": "excluded"},)})
    with pytest.raises(ValueError, match="none of"):
        f.build("svc", lambda url: PAGES[url])


def test_stale_compares_the_members_of_the_namespace_the_file_names(declared):
    built = f.build("svc", lambda url: PAGES[url])
    assert built["_source"]["namespace"] == "svc"
    assert not f.stale(built, PAGES)
    changed = dict(PAGES, **{GUIDE + "service-role.html": PAGES[GUIDE + "service-role.html"].replace(
        "svc.amazonaws.com", "other.amazonaws.com")})
    assert f.stale(built, changed)


def test_main_writes_and_verifies_each_namespace(declared, monkeypatch, tmp_path, capsys):
    monkeypatch.setattr(f, "SOURCES", tmp_path)
    assert f.main([], fetch=lambda url: PAGES[url]) == 0
    assert json.loads((tmp_path / "svc-roles.json").read_text())["members"][0]["member"] == "Roles"
    assert f.main(["--verify"], fetch=lambda url: PAGES[url]) == 0
    assert "match their pages" in capsys.readouterr().out
    changed = dict(PAGES, **{GUIDE + "service-role.html": PAGES[GUIDE + "service-role.html"].replace(
        "svc.amazonaws.com", "other.amazonaws.com")})
    assert f.main(["--verify"], fetch=lambda url: changed[url]) == 1
    assert "svc-roles.json no longer says what its pages do" in capsys.readouterr().err


def test_the_vendored_sources_hold_exactly_the_declared_members():
    # Each namespace's file, as the script last wrote it, holds the members it declares, what each says, and the pages
    # it read.
    for namespace, declared in f.DECLARATIONS.items():
        vendored = json.loads(f.output(namespace).read_text(encoding="utf-8"))
        assert vendored["_source"]["namespace"] == namespace
        assert [(m.get("type") or m["operation"], m["member"], m.get("key")) for m in vendored["members"]] == [
            (d.get("type") or d["operation"], d["member"], d.get("key")) for d in declared]
        for member, declaration in zip(vendored["members"], declared):
            kind = declaration["reads"]
            assert {"trustedBy": lambda: member["trustedBy"], "sameRoleAs": lambda: member["sameRoleAs"]["operation"],
                    "namesTaskDefinition": lambda: member["namesTaskDefinition"] in ("task-definition",
                                                                                     "daemon-task-definition")}.get(
                kind, lambda: member.get(kind) is True)()
            assert member["page"] in vendored["_source"]["pages"]
    # Auto Scaling's guide names the operations checking iam:PassRole for the launch templates they name, whose
    # instance profile's roles go to ec2, and its LaunchTemplateSpecification the keys naming one.
    vendored = json.loads(f.output("autoscaling").read_text(encoding="utf-8"))
    assert vendored["checks"][0]["operations"] == ["CreateAutoScalingGroup", "UpdateAutoScalingGroup",
                                                   "StartInstanceRefresh"]
    assert [vendored["launchTemplate"][key] for key in ("id", "name", "version")] == [
        "LaunchTemplateId", "LaunchTemplateName", "Version"]
    assert {member["passedToService"][0] for member in vendored["members"]
            if member.get("namesLaunchTemplate")} == {"ec2.amazonaws.com"}
    # RDS's preview environment, "rds-preview.us-east-2.amazonaws.com", is the service rds-preview's.
    vendored = json.loads(f.output("rds").read_text(encoding="utf-8"))
    assert [(item["endpoint"], item["service"]) for item in vendored["previews"]] == [
        ("rds-preview.us-east-2.amazonaws.com", "rds-preview")]
    # An RDS option setting's Value names a role where its Name is IAM_ROLE_ARN, by the SQL Server Audit page's table.
    assert [(item["type"], item["member"], item["when"]) for item in vendored["members"]] == [
        ("OptionSetting", "Value", {"Name": "IAM_ROLE_ARN"})]


SETTING_PAGE = API + "API_Setting.html"
AUDIT_PAGE = GUIDE + "audit.html"
SETTING_PAGES = {
    SETTING_PAGE: api(entry("svc-Type-Setting-Name", "Name", "The name of the setting."),
                      entry("svc-Type-Setting-Value", "Value", "The current value of the setting.")),
    AUDIT_PAGE: guide("Audit", '<div class="table-container" id="audit-settings"><div class="table-contents"><table>'
                               '<thead><tr><th>Option setting</th><th>Valid values</th><th>Description</th></tr></thead>'
                               '<tr><td tabindex="-1"><code class="code">IAM_ROLE_ARN</code></td><td>An ARN.</td>'
                               '<td tabindex="-1">The ARN of the IAM role that grants access to the bucket. For more '
                               'information, see <a href="arns.html">ARNs</a>.</td></tr>'
                               '<tr><td tabindex="-1"><code class="code">S3_BUCKET_ARN</code></td><td>An ARN.</td>'
                               '<td tabindex="-1">The ARN of the bucket.</td></tr></table></div></div>'),
}


def setting_declaration(**changes) -> dict:
    return {"type": "Setting", "member": "Value", "reads": "namesRole", "page": SETTING_PAGE,
            "entry": "svc-Type-Setting-Value", "says": r"The current value of the setting\.",
            "when": {"member": "Name", "value": "IAM_ROLE_ARN", "page": AUDIT_PAGE, "table": "audit-settings",
                     "says": r"The ARN of the IAM role that grants access to the bucket\.", **changes}}


def test_a_value_a_guide_s_table_describes_is_read_with_its_row_s_sentence(monkeypatch):
    monkeypatch.setattr(f, "DECLARATIONS", {"svc": (setting_declaration(),)})
    built = f.build("svc", SETTING_PAGES.__getitem__)
    (member,) = built["members"]
    assert (member["type"], member["when"], member["whenPage"], member["whenSentence"]) == (
        "Setting", {"Name": "IAM_ROLE_ARN"}, AUDIT_PAGE, "The ARN of the IAM role that grants access to the bucket.")
    assert AUDIT_PAGE in built["_source"]["pages"] and "(whenSentence)" in built["_source"]["note"]


@pytest.mark.parametrize("changes, refusal", [
    ({"value": "ROLE_ARN"}, "0 rows for ROLE_ARN, not one"),
    ({"table": "other-settings"}, "has no table other-settings"),
    # A row whose description does not say what the member names is not read.
    ({"value": "S3_BUCKET_ARN"}, "not once"),
])
def test_a_value_a_guide_s_table_does_not_give_or_describe_so_is_refused(monkeypatch, changes, refusal):
    monkeypatch.setattr(f, "DECLARATIONS", {"svc": (setting_declaration(**changes),)})
    with pytest.raises(ValueError, match=refusal):
        f.build("svc", SETTING_PAGES.__getitem__)


@pytest.mark.parametrize("anchor, says, services", [
    ("data-role", None, ["data.amazonaws.com"]), ("copy-role", None, ["copy.amazonaws.com"]),
    ("update-role", r"for an updater AWS (?P<service>[A-Z][a-z]+) function", ["lambda.amazonaws.com"])])
def test_a_role_of_a_page_describing_several_goes_where_its_own_section_says(monkeypatch, anchor, says, services):
    page = guide("Roles", "".join(f'<h2 id="{name}">{name}</h2>{said}' for name, said in (
        ("data-role", TRUST.replace("svc.amazonaws.com", "data.amazonaws.com")),
        ("copy-role", TRUST.replace("svc.amazonaws.com", "copy.amazonaws.com")),
        ("update-role", "<p>It grants permissions for an updater AWS Lambda function.</p>"))))
    declared = {"operation": "CreateThing", "member": "roleArn", "reads": "trustedBy",
                "page": API + "API_CreateThing.html", "entry": "svc-CreateThing-request-roleArn",
                "says": r"for the service to use", "rolePage": GUIDE + "roles.html", "roleSection": anchor,
                **({"roleSays": says} if says else {})}
    monkeypatch.setattr(f, "DECLARATIONS", {"svc": (declared,)})
    member = f.build("svc", lambda url: page if url == GUIDE + "roles.html" else PAGES[url])["members"][0]
    assert member["trustedBy"] == services and member["roleSection"] == anchor


def test_a_role_section_a_page_no_longer_has_is_refused(monkeypatch):
    declared = {**DECLARATIONS["svc"][-1], "roleSection": "gone"}
    monkeypatch.setattr(f, "DECLARATIONS", {"svc": (declared,)})
    with pytest.raises(ValueError, match="no section gone"):
        f.build("svc", lambda url: PAGES[url])
