#!/usr/bin/env python3
"""Tests for fetch_member_roles.py, on pages in the AWS API references' and guides' markup."""
from __future__ import annotations

import json

import pytest

import fetch_member_roles as f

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
    assert member["namesTaskDefinition"] is True
    assert member["trustedBy"] == ["svc.amazonaws.com"]
    assert member["guideSentence"] == "You must add iam:PassRole permissions for each role of the definition."
    assert "namesTaskDefinition" in built["_source"]["note"]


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
            assert (member.get(kind) is True) if kind != "trustedBy" else member["trustedBy"]
            assert member["page"] in vendored["_source"]["pages"]
    # RDS's preview environment, "rds-preview.us-east-2.amazonaws.com", is the service rds-preview's.
    vendored = json.loads(f.output("rds").read_text(encoding="utf-8"))
    assert [(item["endpoint"], item["service"]) for item in vendored["previews"]] == [
        ("rds-preview.us-east-2.amazonaws.com", "rds-preview")]
