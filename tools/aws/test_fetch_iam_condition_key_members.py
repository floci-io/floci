#!/usr/bin/env python3
"""Tests for fetch_iam_condition_key_members.py, on pages in the IAM user guide's, the IAM API reference's and the
Service Authorization Reference's markup."""
from __future__ import annotations

import pytest

import fetch_iam_condition_key_members as f


def entry(key: str, *paragraphs: str, operations: list[str]) -> str:
    """A key's entry in the guide's table of IAM condition keys."""
    listed = (f"<p>This condition key is supported by the {operations[0]} API operation.</p>" if len(operations) == 1
              else '<p>This condition key is supported by the following API operations:</p><div class="itemizedlist">'
                   '<ul class="itemizedlist">' + "".join(
                       f'<li class="listitem"><p><code class="code">{operation}</code></p></li>'
                       for operation in operations) + "</ul></div>")
    return (f'<dt><b><span class="term"><div id="ck_{key}"></div>iam:{key}</span></b></dt><dd>'
            '<p>Works with <a href="#">string operators</a>.</p>'
            + "".join(f"<p>{paragraph}</p>" for paragraph in paragraphs) + listed + "</dd>")


GUIDE = "<dl>" + "".join([
    entry("DelegationDuration", "Filters access based on the duration of temporary access requested in a\n delegation "
          "request.", "Product providers can use this condition key. The duration is specified in seconds and lasts.",
          operations=["CreateDelegationRequest"]),
    entry("TemplateArn", "Filters access based on the policy template ARN used to define permissions in a delegation "
          "request.", operations=["CreateDelegationRequest"]),
    entry("ServiceSpecificCredentialAgeDays", "This condition key limits the creation. It allows you to control the "
          "maximum age, in days, of service-specific credentials that can be created. The valid range for days is 1 to "
          "36600 (minimum 1 day).", operations=["CreateServiceSpecificCredential"]),
    entry("ServiceSpecificCredentialServiceName", "Specifies which AWS services can be used when managing "
          "service-specific credentials.", operations=["CreateServiceSpecificCredential",
                                                       "DeleteServiceSpecificCredential"]),
    entry("DelegationRequestOwner", "Filters access based on the AWS identity or principal that owns the delegation "
          "request.", "Customers can use this key. The owner of a delegation request is the AWS identity or principal "
          "in the customer account.", operations=["GetDelegationRequest", "ListDelegationRequests"]),
    entry("PolicyARN", "Filters access by the ARN of an IAM policy.", operations=["AttachRolePolicy"]),
]) + "</dl>"


def api(operation: str, *parameters: tuple[str, str, str]) -> str:
    """An API reference page on `operation`, with each request parameter's name, description and type."""
    return (f'<h1 class="topictitle" id="API_{operation}">{operation}</h1>'
            f'<h2 id="API_{operation}_RequestParameters">Request Parameters</h2><dl>' + "".join(
                f'<dt><span class="term">\n <b>\n {name}\n </b>\n </span></dt><dd><p>{description}</p>'
                f"<p>Type: {kind}</p></dd>" for name, description, kind in parameters)
            + f'</dl><h2 id="API_{operation}_ResponseElements">Response Elements</h2>')


PAGES = {
    f.KEYS_PAGE: GUIDE,
    f.API_PAGE.format("CreateDelegationRequest"): api(
        "CreateDelegationRequest",
        ("Permissions", "The permissions to be delegated in this delegation request.",
         '<a href="./API_DelegationPermission.html">DelegationPermission</a> object'),
        ("SessionDuration", "The duration for which the delegated session should remain active, in seconds. The "
                            "window starts later.", "Integer")),
    f.API_PAGE.format("DelegationPermission"): '<dl><dt><span class="term"><b>PolicyTemplateArn</b></span></dt>'
                                               "<dd><p>This ARN maps to a pre-registered policy.</p></dd></dl>",
    f.API_PAGE.format("CreateServiceSpecificCredential"): api(
        "CreateServiceSpecificCredential",
        ("CredentialAgeDays", "The number of days until the service specific credential expires. When not specified, "
                              "it does not. Type: Integer Valid Range: Minimum value of 1. Maximum value of 36600.",
         "Integer"),
        ("ServiceName", "The name of the AWS service that is to be associated with the credentials. Only it.",
         "String")),
    f.API_PAGE.format("DeleteServiceSpecificCredential"): api(
        "DeleteServiceSpecificCredential", ("ServiceSpecificCredentialId", "The unique identifier.", "String")),
    f.API_PAGE.format("GetDelegationRequest"): api(
        "GetDelegationRequest", ("DelegationRequestId", "The unique identifier of the delegation request.", "String")),
    f.API_PAGE.format("ListDelegationRequests"): api(
        "ListDelegationRequests", ("OwnerId", "The owner ID to filter delegation requests by.", "String")),
    f.REFERENCE_PAGE: "<table>" + "".join(
        f'<tr><td><p><span id="list_iam-{key}"></span><a href="#">{key}</a></p></td><td><p>{row}</p></td>'
        f"<td><p>String</p></td></tr>" for key, row in (
            ("iam:PermissionsBoundary", "Filters access if the specified policy is set as the permissions boundary on "
                                        "the IAM entity (user or role)"),
            ("iam:PolicyARN", "Filters access by the ARN of an IAM policy"),
            ("iam:ResourceTag/${TagKey}", "Filters access by the tags attached to an IAM entity (user or role)"))
    ) + "</table>",
}


def fetch(pages: dict[str, str] = PAGES):
    return pages.__getitem__


def changed(url: str, old: str, new: str) -> dict[str, str]:
    assert old in PAGES[url]
    return {**PAGES, url: PAGES[url].replace(old, new)}


def test_each_key_the_guide_describes_in_a_request_parameters_words_is_read_from_that_parameter():
    members = {entry["key"]: (entry["operation"], entry["member"]) for entry in f.build(fetch())["members"]}
    assert members == {
        "iam:DelegationDuration": ("CreateDelegationRequest", "SessionDuration"),
        "iam:TemplateArn": ("CreateDelegationRequest", "Permissions.PolicyTemplateArn"),
        "iam:ServiceSpecificCredentialAgeDays": ("CreateServiceSpecificCredential", "CredentialAgeDays"),
        "iam:ServiceSpecificCredentialServiceName": ("CreateServiceSpecificCredential", "ServiceName"),
        "iam:DelegationRequestOwner": ("ListDelegationRequests", "OwnerId")}


def test_each_entry_keeps_both_sentences_as_they_stand():
    owner = {entry["key"]: entry for entry in f.build(fetch())["members"]}["iam:DelegationRequestOwner"]
    assert owner["keySentence"].startswith("Filters access based on the AWS identity or principal that owns")
    assert owner["parameterSentence"] == "The owner ID to filter delegation requests by."


def test_a_key_the_reference_describes_as_an_iam_entitys_is_read_with_its_types():
    assert f.build(fetch())["entities"] == [{
        "key": "iam:PermissionsBoundary", "types": ["role", "user"],
        "row": "Filters access if the specified policy is set as the permissions boundary on the IAM entity (user or "
               "role)"}]


@pytest.mark.parametrize("words, member", [("policy template ARN", "PolicyTemplateArn"),
                                           ("owner", "Owner"), ("service name", "ServiceName")])
def test_words_name_a_member_as_botocore_spells_it(words, member):
    assert f.member_name(words) == member


def test_a_guide_whose_wording_changed_is_refused():
    with pytest.raises(ValueError, match="describes 0 keys"):
        f.build(fetch(changed(f.KEYS_PAGE, "used to define permissions", "used to grant permissions")))


def test_an_api_reference_whose_wording_changed_is_refused():
    with pytest.raises(ValueError, match="describes 0 request parameters"):
        f.build(fetch(changed(f.API_PAGE.format("ListDelegationRequests"), "The owner ID", "The ID")))


def test_words_the_guide_captures_must_be_the_words_of_the_parameter():
    with pytest.raises(ValueError, match="iam:ServiceSpecificCredentialAgeDays"):
        f.build(fetch(changed(f.API_PAGE.format("CreateServiceSpecificCredential"), "Maximum value of 36600",
                              "Maximum value of 3660")))


def test_a_field_the_guide_names_must_be_on_the_parameters_type():
    with pytest.raises(ValueError, match="has no field PolicyTemplateArn"):
        f.build(fetch(changed(f.API_PAGE.format("DelegationPermission"), "PolicyTemplateArn", "TemplateArn")))


def test_a_page_about_another_operation_is_refused():
    with pytest.raises(ValueError, match="is about GetDelegation, not GetDelegationRequest"):
        f.build(fetch(changed(f.API_PAGE.format("GetDelegationRequest"), "GetDelegationRequest", "GetDelegation")))


def test_a_reference_describing_no_entity_key_is_refused():
    with pytest.raises(ValueError, match="describes no key as an IAM entity's"):
        f.build(fetch(changed(f.REFERENCE_PAGE, "on the IAM entity", "on the entity")))


def test_the_file_is_stale_when_a_page_says_something_else():
    vendored = f.build(fetch())
    assert not f.stale(vendored, fetch())
    assert f.stale(vendored, fetch(changed(f.REFERENCE_PAGE, "(user or role)</p></td><td><p>String",
                                           "(user or group)</p></td><td><p>String")))


def test_each_page_is_read_once():
    reads = []

    def counting(url: str) -> str:
        reads.append(url)
        return PAGES[url]

    f.build(f.cached(counting))
    assert len(reads) == len(set(reads))
