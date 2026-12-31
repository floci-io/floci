#!/usr/bin/env python3
"""Tests for fetch_resource_policy_requirements.py, on pages laid out as the KMS developer guide's, the IAM User
Guide's table of services, the Systems Manager and Amazon Redshift IAM pages, the Organizations delegation page,
Amazon Managed Service for Prometheus's PutResourcePolicy and Prometheus-compatible APIs pages, the S3 user guide's
ACL overview and the Aurora DSQL user guide's resource-based policies page are."""

from __future__ import annotations

import json

import pytest

import fetch_resource_policy_requirements as f
import regen_aps_prometheus_apis

PAGE = '''<h1 class="topictitle" id="key-policies">Key policies in AWS KMS</h1>
<p>A key policy is a resource policy for an AWS KMS key.</p>
<p>Unless the key policy explicitly allows it, you cannot use IAM policies to <em>allow</em> access to a KMS key. Without
    permission from the key policy,
    IAM policies that allow permissions have no effect. (You can use an IAM policy to <em>deny</em> a permission.)</p>
<p>Unlike IAM policies, which are global, key policies are Regional.</p>'''

DEFAULT_POLICY_PAGE = '''<h1 class="topictitle" id="key-policy-default">Default key policy</h1>
<p>The key policy statement shown above gives the AWS account that owns the key
    permission to use IAM policies, as well as key policies, to allow all actions
    (<code class="code">kms:*</code>) on the KMS key. </p>
<p>The principal in this key policy statement is the account principal.</p>'''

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

ACL_PAGE = '''<h1 class="topictitle" id="acl-overview">Access control list (ACL) overview</h1>
<p>Amazon S3 access control lists (ACLs) enable you to manage access to buckets and objects. Each bucket and object has
    an ACL attached to it as a subresource. It defines which AWS accounts or groups are granted access and the type of
    access. When a request is received against a resource, Amazon S3 checks the corresponding ACL to verify that the
    requester has the necessary access permissions.</p>
<p>An ACL can have up to 100 grants.</p>'''

YES = '<span class="conversion-dbhtml"><awsui-icon name="status-positive" variant="success"></awsui-icon> Yes</span>'
NO = '<span class="conversion-dbhtml"><awsui-icon name="status-negative" variant="warning"></awsui-icon> No</span>'


def service_row(name: str, policies: str = NO) -> str:
    return (f'<tr><td><a href="https://docs.aws.amazon.com/{name}.html">{name}</a></td><td>{YES}</td><td>{YES}</td>'
            f'<td>{policies}</td><td>{YES}</td></tr>')


SERVICES_PAGE = ('<h1>AWS services that work with IAM</h1><table><thead><tr><th>Service</th><th>Actions</th>'
                 '<th>Resource-level permissions</th><th>Resource-based policies</th><th>ABAC</th></tr></thead>'
                 + service_row("AWS Resource Access Manager (AWS RAM)") + service_row("AWS Resource Explorer")
                 + service_row("AWS Signer") + service_row("IAM Identity Center Identity Store")
                 + service_row("Amazon S3", YES) + '</table>')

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

DSQL_PAGE = '''<p>For more information about the differences between identity-based and resource-based policies, see
    <a href="https://docs.aws.amazon.com/IAM/latest/UserGuide/access_policies_identity-vs-resource.html">Identity-based
    policies and resource-based policies</a> in the <em>IAM User Guide</em>.</p><div class="awsdocs-note
    awsdocs-warning"><div class="awsdocs-note-title"><div class="awsdocs-block-title">Warning</div></div><div
    class="awsdocs-note-text"><p>The AWS account root user of the account that owns the cluster always retains full
    access to its own resources, regardless of resource-based policy conditions, including
    VPC source restrictions. Resource-based policies don't restrict access for the root
    user. To limit root user access to your clusters, use IAM identity-based policies or
    avoid using root credentials for database connections.</p></div></div>'''

DELEGATION_PAGE = '''<h6>Supported delegation policy actions</h6><p>The following actions are supported for
    delegation policy:
    </p> <div class="itemizedlist"> <ul class="itemizedlist" type="disc"><li class="listitem"><p><code class="code">
    DescribeHandshake</code></p></li><li class="listitem"><p><code class="code">ListAccounts</code></p></li></ul></div>
<h6>Supported condition keys</h6><ul><li>organizations:PolicyType</li></ul>'''

AMP_GUIDE = regen_aps_prometheus_apis.GUIDE
PUT_POLICY_PAGE = ('<p>Updates a resource policy.</p><p>Only Prometheus-compatible APIs can be used for workspace '
                   'sharing. You can add\n            non-Prometheus-compatible APIs to the policy, but they will be '
                   'ignored. For more\n            information, see <a href="' + regen_aps_prometheus_apis.INDEX_PAGE
                   + '">Prometheus-compatible APIs</a> in the <em>Amazon Managed Service for Prometheus User\n'
                   '            Guide</em>.</p>')


def amp_index(*links: tuple[str, str]) -> str:
    """The guide's Prometheus-compatible APIs page, listing each API's page under its Topics."""
    items = "".join(f'<li><p><a href="./{page}">{name}</a></p></li>' for name, page in links)
    return ('<div id="main-col-body"><h1 class="topictitle">Prometheus-compatible APIs</h1><p>Amazon Managed Service '
            'for Prometheus supports the following Prometheus-compatible APIs.</p><div class="highlights"><h2 '
            f'class="awsdocs-topiclist-title">Topics</h2><ul>{items}</ul></div></div>')


AMP_INDEX = amp_index(("DeleteAlertManagerSilence", "AMP-APIReference-DeleteSilence.html"),
                      ("QueryMetrics", "AMP-APIReference-QueryMetrics.html"))
# What the routed sources give the APIs: each page with the action it is authorized as, the silence's measured.
ROUTED = {"aps-prometheus": {"authorized": {"apis": [
    {"name": "QueryMetrics", "page": AMP_GUIDE + "AMP-APIReference-QueryMetrics.html", "action": "aps:QueryMetrics"},
    {"name": "PreviewAnomalyDetector", "page": AMP_GUIDE + "anomaly-detection-api.html",
     "action": "aps:PreviewAnomalyDetector"},
    {"name": "DeleteAlertManagerSilence", "page": AMP_GUIDE + "AMP-APIReference-DeleteSilence.html",
     "action": "aps:DeleteAlertManagerSilence"}]}}}

FORMATS = {
    "arnFormats": {
        "aps": {"workspace": "arn:${Partition}:aps:${Region}:${Account}:workspace/${WorkspaceId}"},
        "dsql": {"Cluster": "arn:${Partition}:dsql:${Region}:${Account}:cluster/${Identifier}"},
        "identitystore": {"Identitystore": "arn:${Partition}:identitystore::${Account}:identitystore/${IdentityStoreId}"},
        "kms": {"key": "arn:${Partition}:kms:${Region}:${Account}:key/${KeyId}"},
        "organizations": {"handshake": "arn:${Partition}:organizations::${Account}:handshake/${HandshakeId}"},
        "s3": {"bucket": "arn:${Partition}:s3:::${BucketName}",
               "object": "arn:${Partition}:s3:::${BucketName}/${ObjectName}"},
        "ram": {
            "resource-share-invitation": "arn:${Partition}:ram:${Region}:${Account}:resource-share-invitation/${Id}"},
        "redshift": {"snapshot": "arn:${Partition}:redshift:${Region}:${Account}:snapshot:${Cluster}/${Snapshot}"},
        "ssm": {"document": "arn:${Partition}:ssm:${Region}:${Account}:document/${DocumentName}"},
    },
    "operations": {
        "kms:RetireGrant": {"action": "kms:RetireGrant", "types": ["key"]},
        "organizations:DescribeHandshake": {"action": "organizations:DescribeHandshake", "types": ["handshake"]},
        "organizations:ListAccounts": {"action": "organizations:ListAccounts", "types": []},
        "aps:QueryMetrics": {"action": "aps:QueryMetrics", "types": ["workspace"]},
        "aps:DeleteAlertManagerSilence": {"action": "aps:DeleteAlertManagerSilence", "types": ["workspace"]},
    },
}


def built(page: str = PAGE, formats: dict = FORMATS, grants: str = GRANTS_PAGE, retiring: str = RETIRING_PAGE,
          services: str = SERVICES_PAGE, ssm: str = SSM_PAGE, redshift: str = REDSHIFT_PAGE,
          delegation: str = DELEGATION_PAGE, put_policy: str = PUT_POLICY_PAGE, amp_apis: str = AMP_INDEX,
          routed: dict = ROUTED, acl: str = ACL_PAGE, dsql: str = DSQL_PAGE,
          default_policy: str = DEFAULT_POLICY_PAGE) -> dict:
    return f.build({f.KEY_POLICIES: page, f.GRANTS: grants, f.RETIRING: retiring, f.SERVICES_TABLE: services,
                    f.SSM_IAM: ssm, f.REDSHIFT_IAM: redshift, f.DELEGATION: delegation, f.ACL_OVERVIEW: acl,
                    f.PUT_RESOURCE_POLICY: put_policy, regen_aps_prometheus_apis.INDEX_PAGE: amp_apis,
                    f.DSQL_POLICIES: dsql, f.DEFAULT_KEY_POLICY: default_policy}.__getitem__, formats, routed)


def test_the_paragraph_saying_both_sentences_grants_its_type():
    (requirement,) = built()["requirements"]
    assert (requirement["namespace"], requirement["resourceType"], requirement["page"]) == ("kms", "key",
                                                                                           f.KEY_POLICIES)
    assert requirement["paragraph"].startswith("Unless the key policy explicitly allows it, you cannot use IAM "
                                               "policies to allow access to a KMS key. Without permission")
    assert requirement["says"] == list(f.PAGES[f.KEY_POLICIES]["says"])


def test_the_default_key_policy_page_gives_the_actions_the_policy_must_allow(monkeypatch):
    (requirement,) = built()["requirements"]
    assert (requirement["actions"], requirement["actionsPage"]) == ("kms:*", f.DEFAULT_KEY_POLICY)
    assert requirement["actionsParagraph"].endswith("to allow all actions (kms:*) on the KMS key.")
    with pytest.raises(ValueError, match="in 0 paragraphs"):
        built(default_policy=DEFAULT_POLICY_PAGE.replace("all actions", "some actions"))
    other = {**f.PAGES[f.KEY_POLICIES], "actionsSay": f.PAGES[f.KEY_POLICIES]["actionsSay"].replace("kms:", "s3:")}
    monkeypatch.setitem(f.PAGES, f.KEY_POLICIES, other)
    with pytest.raises(ValueError, match="read for the actions of kms, and says"):
        built(default_policy=DEFAULT_POLICY_PAGE.replace("kms:", "s3:"))


def test_the_grants_page_lets_the_grants_of_its_type_allow_their_grantees():
    grants = built()["grants"][0]
    assert (grants["namespace"], grants["resourceType"], grants["page"]) == ("kms", "key", f.GRANTS)
    assert grants["paragraph"].startswith("Grants are a very flexible and useful access control mechanism. When you "
                                          "create a grant for a KMS key, the grant allows the grantee principal")


def test_the_acl_overview_lets_the_acl_of_a_bucket_and_of_an_object_allow_its_grantees():
    bucket, an_object = built()["grants"][1:]
    assert [(entry["namespace"], entry["resourceType"], entry["page"]) for entry in (bucket, an_object)] == [
        ("s3", "bucket", f.ACL_OVERVIEW), ("s3", "object", f.ACL_OVERVIEW)]
    assert bucket["paragraph"] == an_object["paragraph"]
    assert bucket["paragraph"].startswith("Amazon S3 access control lists (ACLs) enable you to manage access to "
                                          "buckets and objects. Each bucket and object has an ACL attached")
    with pytest.raises(ValueError, match="in 0 paragraphs"):
        built(acl=ACL_PAGE.replace("accounts or groups", "accounts"))
    with pytest.raises(ValueError, match="s3's object, which the IAM request resources table gives no ARN format"):
        built(formats={**FORMATS, "arnFormats": {**FORMATS["arnFormats"], "s3": {
            "bucket": "arn:${Partition}:s3:::${BucketName}"}}})


def test_the_retiring_page_names_the_permission_the_key_policy_does_not_give():
    (permission,) = built()["notEffective"]
    assert (permission["namespace"], permission["resourceType"], permission["action"]) == ("kms", "key",
                                                                                           "kms:RetireGrant")
    assert permission["paragraph"].endswith("The kms:RetireGrant permission is not effective in a key policy or "
                                            "resource control policy.")


def test_the_retiring_page_gives_the_permission_to_those_the_grant_names():
    assert built()["notEffective"][0]["givenByGrant"] is True
    said = ("Principals specified in the grant can retire a grant without the kms:RetireGrant permission.",)
    assert f.given_by_grant(f.RETIRING, said, "kms:RetireGrant")
    assert not f.given_by_grant(f.RETIRING, ("Another sentence.",), "kms:RetireGrant")
    with pytest.raises(ValueError, match="not kms:RevokeGrant, which no policy gives"):
        f.given_by_grant(f.RETIRING, said, "kms:RevokeGrant")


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
    assert list(unsupported) == ["identitystore", "ram", "redshift", "ssm"]
    assert unsupported["identitystore"]["row"] == "IAM Identity Center Identity Store"
    assert unsupported["identitystore"]["value"] == "No"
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


def test_a_service_whose_guide_says_its_policies_do_not_restrict_the_owners_root_is_root_unrestricted():
    (dsql,) = built()["rootUnrestricted"]
    assert dsql["namespace"] == "dsql" and dsql["page"] == f.DSQL_POLICIES
    assert dsql["paragraph"].startswith("The AWS account root user of the account that owns the cluster always "
                                        "retains full access to its own resources")
    assert "Resource-based policies don't restrict access for the root user." in dsql["paragraph"]
    assert dsql["says"] == list(f.UNRESTRICTING["dsql"]["says"])


def test_a_root_page_no_longer_saying_it_or_of_a_namespace_with_no_arn_format_is_refused():
    with pytest.raises(ValueError, match="in 0 paragraphs"):
        built(dsql=DSQL_PAGE.replace("don't restrict", "restrict"))
    formats = {**FORMATS, "arnFormats": {key: value for key, value in FORMATS["arnFormats"].items() if key != "dsql"}}
    with pytest.raises(ValueError, match="read for dsql, which the IAM request resources table gives no ARN format"):
        built(formats=formats)


def test_the_delegation_page_lists_the_only_actions_an_organizations_policy_gives():
    given, _ = built()["givenOnly"]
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


def test_a_workspace_policy_gives_only_the_actions_of_the_apis_the_page_its_sentence_links_lists():
    _, given = built()["givenOnly"]

    # Each listed API as the action its page is authorized as; the preview, which the page does not list, is not.
    assert given == {"namespace": "aps", "page": f.PUT_RESOURCE_POLICY,
                     "paragraph": "Only Prometheus-compatible APIs can be used for workspace sharing. You can add "
                                  "non-Prometheus-compatible APIs to the policy, but they will be ignored. For more "
                                  "information, see Prometheus-compatible APIs in the Amazon Managed Service for "
                                  "Prometheus User Guide.",
                     "listedOn": regen_aps_prometheus_apis.INDEX_PAGE,
                     "actions": ["aps:DeleteAlertManagerSilence", "aps:QueryMetrics"]}


@pytest.mark.parametrize(("changed", "message"), [
    ({"put_policy": PUT_POLICY_PAGE.replace("Only Prometheus-compatible", "Prometheus-compatible")}, "in 0 paragraphs"),
    ({"put_policy": PUT_POLICY_PAGE.replace(regen_aps_prometheus_apis.INDEX_PAGE, AMP_GUIDE + "other.html")},
     "links .*other.html.* not .*Prometheus-Compatible-Apis.html"),
    # A listed API whose page no routed endpoint authorizes, or whose action the request resources table lacks.
    ({"amp_apis": amp_index(("GetLabels", "AMP-APIReference-GetLabels.html"))},
     "lists GetLabels, whose page no endpoint's vendored routes authorize"),
    ({"formats": {**FORMATS, "operations": {key: value for key, value in FORMATS["operations"].items()
                                            if key != "aps:QueryMetrics"}}}, "lists QueryMetrics, whose page"),
])
def test_a_workspace_policy_page_or_list_the_sources_do_not_bear_out_is_refused(changed, message):
    with pytest.raises(ValueError, match=message):
        built(**changed)


def test_the_vendored_file_grants_what_the_fetcher_does():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    for section in (f.REQUIREMENTS, f.GRANTED, f.NOT_EFFECTIVE):
        assert [(entry["namespace"], entry["resourceType"], entry["page"]) for entry in vendored[section]] == [
            (grant["namespace"], resource_type, url) for url, grant in f.PAGES.items()
            for resource_type in grant["resourceTypes"] if grant["section"] == section], section
    assert [(entry["action"], entry["givenByGrant"]) for entry in vendored[f.NOT_EFFECTIVE]] == [
        ("kms:RetireGrant", True)]
    assert [(entry["namespace"], entry["page"]) for entry in vendored[f.UNSUPPORTED]] == [
        (namespace, source["page"]) for namespace, source in f.UNSUPPORTING.items()]
    assert [(entry["namespace"], entry["page"]) for entry in vendored[f.GIVEN_ONLY]] == [
        (namespace, source["page"]) for namespace, source in f.GIVING_ONLY.items()]
    assert [(entry["namespace"], entry["page"]) for entry in vendored[f.ROOT_UNRESTRICTED]] == [
        (namespace, source["page"]) for namespace, source in f.UNRESTRICTING.items()]
    organizations, aps = vendored[f.GIVEN_ONLY]
    assert "organizations:DescribeHandshake" in organizations["actions"]
    assert "organizations:AcceptHandshake" not in organizations["actions"]
    # The sixteen APIs the guide lists, not the preview it documents with anomaly detection.
    assert len(aps["actions"]) == 16
    assert "aps:QueryMetrics" in aps["actions"] and "aps:DeleteAlertManagerSilence" in aps["actions"]
    assert "aps:PreviewAnomalyDetector" not in aps["actions"]
