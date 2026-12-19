#!/usr/bin/env python3
"""Tests for fetch_resource_policy_requirements.py, on pages laid out as the KMS developer guide's, the IAM User
Guide's table of services, the Systems Manager and Amazon Redshift IAM pages and the Organizations delegation page
are."""

from __future__ import annotations

import json

import pytest

import fetch_resource_policy_requirements as f

PAGE = '''<h1 class="topictitle" id="key-policies">Key policies in AWS KMS</h1>
<p>A key policy is a resource policy for an AWS KMS key.</p>
<p>Unless the key policy explicitly allows it, you cannot use IAM policies to <em>allow</em> access to a KMS key. Without
    permission from the key policy,
    IAM policies that allow permissions have no effect. (You can use an IAM policy to <em>deny</em> a permission.)</p>
<p>Unlike IAM policies, which are global, key policies are Regional.</p>'''

GRANTS_PAGE = '''<h1 class="topictitle" id="grants">Grants in AWS KMS</h1>
<p>Grants are a very flexible and useful access control mechanism. When you create a grant for a KMS key, the grant
    allows the grantee principal to call the specified grant operations on the KMS key provided that all
    conditions specified in the grant are met.</p>
<p>A grant can allow access to a KMS key, but not deny access.</p>'''

RETIRING_PAGE = '''<h1 class="topictitle" id="grant-delete">Retiring and revoking grants</h1>
<p>A grant can be retired by any of the following:</p>
<p>There is a <code class="code">kms:RetireGrant</code> permission that can be used in IAM policies, but it has
    limited utility. Principals specified in the grant can retire a grant without the
    <code class="code">kms:RetireGrant</code> permission. The <code class="code">kms:RetireGrant</code> permission alone
    does not allow principals to retire a grant. The <code class="code">kms:RetireGrant</code> permission is not
    effective in a key policy or resource control policy.</p>'''

YES = '<span class="conversion-dbhtml"><awsui-icon name="status-positive" variant="success"></awsui-icon> Yes</span>'
NO = '<span class="conversion-dbhtml"><awsui-icon name="status-negative" variant="warning"></awsui-icon> No</span>'


def service_row(name: str, policies: str = NO) -> str:
    return (f'<tr><td><a href="https://docs.aws.amazon.com/{name}.html">{name}</a></td><td>{YES}</td><td>{YES}</td>'
            f'<td>{policies}</td><td>{YES}</td></tr>')


SERVICES_PAGE = ('<h1>AWS services that work with IAM</h1><table><thead><tr><th>Service</th><th>Actions</th>'
                 '<th>Resource-level permissions</th><th>Resource-based policies</th><th>ABAC</th></tr></thead>'
                 + service_row("AWS Resource Access Manager (AWS RAM)") + service_row("AWS Resource Explorer")
                 + service_row("AWS Signer") + service_row("Amazon S3", YES) + '</table>')

SSM_PAGE = '''<h2 id="security_iam_service-with-iam-resource-based-policies">Systems Manager resource-based
    policies</h2>
<p>Other AWS services, such as Amazon Simple Storage Service (Amazon S3), support resource-based permissions
    policies.</p>
<p>Systems Manager doesn't support resource-based policies.</p>'''

REDSHIFT_PAGE = '''<h2 id="redshift-policy-resources.resource-permissions">Resource-based policies</h2>
<p>Other services, such as Amazon S3, also support resource-based permissions policies. For example, you can attach a
    policy to an S3 bucket to manage access permissions to that bucket. Amazon Redshift doesn't support resource-based
    policies.</p>
<p><b>Principal</b> – Amazon Redshift doesn't support resource-based policies.</p>'''

DELEGATION_PAGE = '''<h6>Supported delegation policy actions</h6><p>The following actions are supported for
    delegation policy:
    </p> <div class="itemizedlist"> <ul class="itemizedlist" type="disc"><li class="listitem"><p><code class="code">
    DescribeHandshake</code></p></li><li class="listitem"><p><code class="code">ListAccounts</code></p></li></ul></div>
<h6>Supported condition keys</h6><ul><li>organizations:PolicyType</li></ul>'''

FORMATS = {
    "arnFormats": {
        "kms": {"key": "arn:${Partition}:kms:${Region}:${Account}:key/${KeyId}"},
        "organizations": {"handshake": "arn:${Partition}:organizations::${Account}:handshake/${HandshakeId}"},
        "ram": {
            "resource-share-invitation": "arn:${Partition}:ram:${Region}:${Account}:resource-share-invitation/${Id}"},
        "redshift": {"snapshot": "arn:${Partition}:redshift:${Region}:${Account}:snapshot:${Cluster}/${Snapshot}"},
        "ssm": {"document": "arn:${Partition}:ssm:${Region}:${Account}:document/${DocumentName}"},
    },
    "operations": {
        "kms:RetireGrant": {"action": "kms:RetireGrant", "types": ["key"]},
        "organizations:DescribeHandshake": {"action": "organizations:DescribeHandshake", "types": ["handshake"]},
        "organizations:ListAccounts": {"action": "organizations:ListAccounts", "types": []},
    },
}


def built(page: str = PAGE, formats: dict = FORMATS, grants: str = GRANTS_PAGE, retiring: str = RETIRING_PAGE,
          services: str = SERVICES_PAGE, ssm: str = SSM_PAGE, redshift: str = REDSHIFT_PAGE,
          delegation: str = DELEGATION_PAGE) -> dict:
    return f.build({f.KEY_POLICIES: page, f.GRANTS: grants, f.RETIRING: retiring, f.SERVICES_TABLE: services,
                    f.SSM_IAM: ssm, f.REDSHIFT_IAM: redshift, f.DELEGATION: delegation}.__getitem__, formats)


def test_the_paragraph_saying_both_sentences_grants_its_type():
    (requirement,) = built()["requirements"]
    assert (requirement["namespace"], requirement["resourceType"], requirement["page"]) == ("kms", "key",
                                                                                           f.KEY_POLICIES)
    assert requirement["paragraph"].startswith("Unless the key policy explicitly allows it, you cannot use IAM "
                                               "policies to allow access to a KMS key. Without permission")
    assert requirement["says"] == list(f.PAGES[f.KEY_POLICIES]["says"])


def test_the_grants_page_lets_the_grants_of_its_type_allow_their_grantees():
    (grants,) = built()["grants"]
    assert (grants["namespace"], grants["resourceType"], grants["page"]) == ("kms", "key", f.GRANTS)
    assert grants["paragraph"].startswith("Grants are a very flexible and useful access control mechanism. When you "
                                          "create a grant for a KMS key, the grant allows the grantee principal")


def test_the_retiring_page_names_the_permission_the_key_policy_does_not_give():
    (permission,) = built()["notEffective"]
    assert (permission["namespace"], permission["resourceType"], permission["action"]) == ("kms", "key",
                                                                                           "kms:RetireGrant")
    assert permission["paragraph"].endswith("The kms:RetireGrant permission is not effective in a key policy or "
                                            "resource control policy.")


def test_a_permission_no_operation_of_the_type_asks_for_is_refused():
    formats = {**FORMATS, "operations": {"kms:RetireGrant": {"action": "kms:RetireGrant", "types": ["alias"]}}}
    with pytest.raises(ValueError, match="which no operation the IAM request resources table has asks"):
        built(formats=formats)


def test_a_page_no_longer_saying_a_sentence_is_refused():
    with pytest.raises(ValueError, match="in 0 paragraphs"):
        built(PAGE.replace("have no effect", "still apply"))
    with pytest.raises(ValueError, match="in 0 paragraphs"):
        built(grants=GRANTS_PAGE.replace("provided that all", "whether or not the"))
    with pytest.raises(ValueError, match="in 0 paragraphs"):
        built(retiring=RETIRING_PAGE.replace("is not\n    effective", "is effective"))


def test_a_page_saying_it_twice_is_refused():
    paragraph = PAGE.split("\n", 2)[2].rsplit("\n", 1)[0]
    with pytest.raises(ValueError, match="in 2 paragraphs"):
        built(PAGE + "\n" + paragraph)


def test_a_type_the_service_reference_gives_no_arn_format_is_refused():
    with pytest.raises(ValueError, match="gives no ARN format"):
        built(formats={**FORMATS, "arnFormats": {**FORMATS["arnFormats"], "kms": {
            "alias": "arn:${Partition}:kms:${Region}:${Account}:alias/${Alias}"}}})


def test_each_service_whose_page_or_row_says_it_takes_no_resource_based_policy_is_unsupported():
    unsupported = {entry["namespace"]: entry for entry in built()["unsupported"]}
    assert list(unsupported) == ["ram", "redshift", "ssm"]
    assert unsupported["ram"] == {"namespace": "ram", "page": f.SERVICES_TABLE,
                                  "row": "AWS Resource Access Manager (AWS RAM)", "column": "Resource-based policies",
                                  "value": "No"}
    assert unsupported["ssm"]["paragraph"] == "Systems Manager doesn't support resource-based policies."
    assert unsupported["redshift"]["paragraph"].startswith("Other services, such as Amazon S3, also support")
    assert unsupported["redshift"]["paragraph"].endswith("Amazon Redshift doesn't support resource-based policies.")


def test_a_row_no_longer_saying_no_or_named_twice_or_gone_is_refused():
    ram = "AWS Resource Access Manager (AWS RAM)"
    with pytest.raises(ValueError, match=r"'Yes' Resource-based policies, not No"):
        built(services=SERVICES_PAGE.replace(service_row(ram), service_row(ram, YES)))
    with pytest.raises(ValueError, match=r"2 rows for AWS Resource Access Manager \(AWS RAM\)"):
        built(services=SERVICES_PAGE.replace("</table>", service_row(ram) + "</table>"))
    with pytest.raises(ValueError, match=r"0 rows for AWS Resource Access Manager \(AWS RAM\)"):
        built(services=SERVICES_PAGE.replace(service_row(ram), ""))
    with pytest.raises(ValueError, match="0 tables with a Resource-based policies column"):
        built(services=SERVICES_PAGE.replace("<th>Resource-based policies</th>", "<th>Policies</th>"))


def test_a_service_page_no_longer_saying_it_is_refused():
    with pytest.raises(ValueError, match="in 0 paragraphs"):
        built(ssm=SSM_PAGE.replace("doesn't support", "supports"))


def test_a_service_the_request_resources_table_gives_no_arn_format_of_is_refused():
    formats = {**FORMATS, "arnFormats": {key: value for key, value in FORMATS["arnFormats"].items() if key != "ssm"}}
    with pytest.raises(ValueError, match="read for ssm, which the IAM request resources table gives no ARN format"):
        built(formats=formats)


def test_the_delegation_page_lists_the_only_actions_an_organizations_policy_gives():
    (given,) = built()["givenOnly"]
    assert given == {"namespace": "organizations", "page": f.DELEGATION,
                     "paragraph": "The following actions are supported for delegation policy:",
                     "actions": ["organizations:DescribeHandshake", "organizations:ListAccounts"]}


def test_a_listed_operation_the_request_resources_table_does_not_have_is_refused():
    with pytest.raises(ValueError, match="lists AcceptHandshake, which the IAM request resources table has no"):
        built(delegation=DELEGATION_PAGE.replace("ListAccounts", "AcceptHandshake"))


def test_a_delegation_list_no_longer_following_its_sentence_is_refused():
    with pytest.raises(ValueError, match="in 0 paragraphs"):
        built(delegation=DELEGATION_PAGE.replace("are supported", "are allowed"))
    with pytest.raises(ValueError, match="with no list of its own"):
        built(delegation=DELEGATION_PAGE.replace('<div class="itemizedlist"> <ul', '<p>See below.</p><ul'))


def test_the_vendored_file_grants_what_the_fetcher_does():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    for section in (f.REQUIREMENTS, f.GRANTED, f.NOT_EFFECTIVE):
        assert [(entry["namespace"], entry["resourceType"], entry["page"]) for entry in vendored[section]] == [
            (grant["namespace"], grant["resourceType"], url) for url, grant in f.PAGES.items()
            if grant["section"] == section], section
    assert [entry["action"] for entry in vendored[f.NOT_EFFECTIVE]] == ["kms:RetireGrant"]
    assert [(entry["namespace"], entry["page"]) for entry in vendored[f.UNSUPPORTED]] == [
        (namespace, source["page"]) for namespace, source in f.UNSUPPORTING.items()]
    assert [(entry["namespace"], entry["page"]) for entry in vendored[f.GIVEN_ONLY]] == [
        (namespace, source["page"]) for namespace, source in f.GIVING_ONLY.items()]
    (organizations,) = vendored[f.GIVEN_ONLY]
    assert "organizations:DescribeHandshake" in organizations["actions"]
    assert "organizations:AcceptHandshake" not in organizations["actions"]
