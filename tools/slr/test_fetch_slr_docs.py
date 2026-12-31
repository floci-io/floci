"""Unit tests for fetch_slr_docs.py: reading a role's trust statement and policy off its page, finding the pages,
and verifying the vendored file, all without the network.

Run with: python3 -m pytest tools/slr -q
"""
from __future__ import annotations

import json
import urllib.error
import urllib.request

import pytest

import fetch_slr_docs as fetch

POLICIES = fetch.policy_re(["AmazonGuardDutyMalwareProtectionServiceRolePolicy", "AmazonGuardDutyServiceRolePolicy",
                            "AWSWAFLoggingServiceRolePolicy"])

CATALOG = """\
policies:
  - name: "AmazonGuardDutyFullAccess"
    path: "/"
  - name: "AmazonGuardDutyServiceRolePolicy"
    path: "/aws-service-role/"
    attachable: false
"""


def page(body: str) -> str:
    """A documentation page, its body where AWS puts it."""
    return f'<html><body><div id="nav">trusts nothing</div><div id="main-col-body">{body}</div></body></html>'


def arn_page(*rows: tuple[str, str]) -> str:
    cells = "".join(f"<tr><td>{service}</td><td><code>{arn}</code></td></tr>" for service, arn in rows)
    return page(f"<h2>{fetch.ARN_REFERENCE_HEADING}</h2><p>Do not try to guess the service principal.</p>"
                f"<table><tr><th>Service</th><th>ARN</th></tr>{cells}</table>")


GUARDDUTY = page(
    "<h2>Service-linked role permissions for GuardDuty</h2>"
    "<p>The <code>AWSServiceRoleForAmazonGuardDuty</code> service-linked role trusts the "
    "<code>guardduty.amazonaws.com</code> service to assume the role.</p>"
    "<p>The role is configured with the following AWS managed policy, named "
    "<a href='x'>AmazonGuardDutyServiceRolePolicy</a>.</p>"
    "<pre>{\"Principal\": {\"Service\": \"other.amazonaws.com\"}}</pre>")


class TestStatements:
    def test_a_statement_names_its_role_principal_and_the_policy_of_its_section(self):
        [read] = fetch.statements(GUARDDUTY, POLICIES)
        assert read == {
            "sentence": "The AWSServiceRoleForAmazonGuardDuty service-linked role trusts the guardduty.amazonaws.com "
                        "service to assume the role",
            "roles": ["AWSServiceRoleForAmazonGuardDuty"],
            "principals": ["guardduty.amazonaws.com"],
            "policies": [{"policy": "AmazonGuardDutyServiceRolePolicy",
                          "sentence": "The role is configured with the following AWS managed policy, named "
                                      "AmazonGuardDutyServiceRolePolicy."}],
        }

    def test_the_following_services_wording_reads_every_principal(self):
        [read] = fetch.statements(page(
            "<p>The AWSServiceRoleForODB service-linked role trusts the following services to assume the role:</p>"
            "<ul><li><code>odb.amazonaws.com</code></li><li><code>vpc-lattice.amazonaws.com</code></li></ul>"),
            POLICIES)
        assert read["roles"] == ["AWSServiceRoleForODB"]
        assert read["principals"] == ["odb.amazonaws.com", "vpc-lattice.amazonaws.com"]

    def test_a_respectively_statement_is_marked(self):
        [read] = fetch.statements(page(
            "<p>The AWSServiceRoleForWAFLogging and AWSServiceRoleForWAFRegionalLogging service-linked roles trust "
            "the following services (respectively) to assume the role:</p>"
            "<ul><li>waf.amazonaws.com</li><li>waf-regional.amazonaws.com</li></ul>"), POLICIES)
        assert read["roles"] == ["AWSServiceRoleForWAFLogging", "AWSServiceRoleForWAFRegionalLogging"]
        assert read["principals"] == ["waf.amazonaws.com", "waf-regional.amazonaws.com"]
        assert read["respectively"] is True

    @pytest.mark.parametrize("body, role, principal", [
        ("<p>The AWSServiceRoleForECRPullThroughCache service-linked role trusts the following service to assume "
         "the role.</p><ul><li>pullthroughcache.ecr.amazonaws.com</li></ul>",
         "AWSServiceRoleForECRPullThroughCache", "pullthroughcache.ecr.amazonaws.com"),
        ("<p>The AWSServiceRoleForVPCTransitGateway role trusts the following services to assume the role:</p>"
         "<ul><li>transitgateway.amazonaws.com</li></ul>",
         "AWSServiceRoleForVPCTransitGateway", "transitgateway.amazonaws.com"),
        ("<p>The AWSServiceRoleForCertificateManager SLR trusts the following services to assume the role:</p>"
         "<ul><li>acm.amazonaws.com</li></ul>", "AWSServiceRoleForCertificateManager", "acm.amazonaws.com"),
        ("<p>The AWSServiceRoleForX service-linked role trusts the following entity to assume the role:</p>"
         "<ul><li>x.amazonaws.com</li></ul>", "AWSServiceRoleForX", "x.amazonaws.com"),
        ("<p>The AWSServiceRoleForMarketplaceLicenseManagement service-linked role trusts the following service to "
         "perform actions in License Manager on your behalf:</p><ul><li>license-management.marketplace.amazonaws.com"
         "</li></ul>", "AWSServiceRoleForMarketplaceLicenseManagement", "license-management.marketplace.amazonaws.com"),
        ("<p>The AWSServiceRoleForFMS service-linked role trusts the service to assume the role "
         "<code>fms.amazonaws.com</code>.</p>", "AWSServiceRoleForFMS", "fms.amazonaws.com"),
        ("<p>AWS Cloud9 uses the service-linked role named AWSServiceRoleForAWSCloud9. This service-linked role "
         "trusts the service cloud9.amazonaws.com to assume the role.</p>",
         "AWSServiceRoleForAWSCloud9", "cloud9.amazonaws.com"),
    ])
    def test_each_wording_aws_uses_is_read(self, body, role, principal):
        [read] = fetch.statements(page(body), POLICIES)
        assert (read["roles"], read["principals"]) == ([role], [principal])

    def test_a_principal_only_in_a_code_block_is_not_read(self):
        assert fetch.statements(page("<pre>The AWSServiceRoleForX service-linked role trusts the following "
                                     "services to assume the role: x.amazonaws.com</pre>"), POLICIES) == []

    def test_a_replaceable_part_keeps_a_name_from_being_read(self):
        """AWS Outposts' role is AWSServiceRoleForOutposts_<OutpostID>, one per Outpost."""
        assert fetch.statements(page(
            '<p>The AWSServiceRoleForOutposts_<code class="replaceable">OutpostID</code> service-linked role trusts '
            "the following services to assume the role:</p><ul><li>outposts.amazonaws.com</li></ul>"), POLICIES) == []

    def test_a_section_is_the_part_of_the_page_under_the_statements_heading(self):
        """Network Flow Monitor states each role under a heading of its own, its policy named before its statement,
        so a statement reads neither the next role's policy nor one the page names under another heading."""
        read = fetch.statements(page(
            "<h2>Permissions</h2>"
            "<h3>Permissions for AWSServiceRoleForAmazonGuardDuty</h3>"
            "<p>This service-linked role uses the managed policy AmazonGuardDutyServiceRolePolicy.</p>"
            "<p>The AWSServiceRoleForAmazonGuardDuty service-linked role trusts the following service to assume "
            "the role:</p><ul><li>guardduty.amazonaws.com</li></ul>"
            "<h3>Permissions for AWSServiceRoleForAmazonGuardDutyMalwareProtection</h3>"
            "<p>This service-linked role uses the managed policy AmazonGuardDutyMalwareProtectionServiceRolePolicy."
            "</p><p>The AWSServiceRoleForAmazonGuardDutyMalwareProtection service-linked role trusts the following "
            "service to assume the role:</p><ul><li>malware-protection.guardduty.amazonaws.com</li></ul>"
            "<h2>Updates</h2><p>For updates to AmazonGuardDutyServiceRolePolicy or "
            "AmazonGuardDutyMalwareProtectionServiceRolePolicy, see the history.</p>"), POLICIES)
        assert [[policy["policy"] for policy in statement["policies"]] for statement in read] == [
            ["AmazonGuardDutyServiceRolePolicy"], ["AmazonGuardDutyMalwareProtectionServiceRolePolicy"]]

    def test_a_section_runs_through_the_headings_below_its_own(self):
        """AWS Support states its role in the page's introduction and names the policy under a heading below."""
        [read] = fetch.statements(page(
            "<h1>Using service-linked roles</h1><p>The AWSServiceRoleForNetworkFirewall service-linked role trusts "
            "the network-firewall.amazonaws.com service principal to assume the role.</p>"
            "<h2>Service-linked role permissions</h2><p>This role uses the AWSWAFLoggingServiceRolePolicy AWS "
            "managed policy.</p>"), POLICIES)
        assert [policy["policy"] for policy in read["policies"]] == ["AWSWAFLoggingServiceRolePolicy"]

    def test_a_policy_under_a_sibling_heading_is_not_read(self):
        """Compute Optimizer names its automation role's policy under a heading beside the one stating its role."""
        [read] = fetch.statements(page(
            "<h2>Service-linked role permissions for Compute Optimizer</h2><p>The AWSServiceRoleForAmazonGuardDuty "
            "service-linked role trusts the following services to assume the role:</p>"
            "<ul><li>guardduty.amazonaws.com</li></ul>"
            "<h2>Service-linked role permissions</h2><p>The other role uses "
            "AmazonGuardDutyMalwareProtectionServiceRolePolicy.</p>"), POLICIES)
        assert read["policies"] == []

    def test_statements_sharing_a_heading_each_run_to_the_next(self):
        """AWS Health states its roles in one list, each item naming its policy after its statement."""
        read = fetch.statements(page(
            "<h2>Service-linked role permissions</h2><p>The service has two roles:</p><ul>"
            "<li>AWSServiceRoleForTagsHealth \u2013 This role trusts the AWS Health service principal "
            "(tags.health.amazonaws.com) to assume the role for you. Attached to this role is the "
            "AmazonGuardDutyServiceRolePolicy AWS managed policy.</li>"
            "<li>AWSServiceRoleForHealth_EventProcessor \u2013 This role trusts the AWS Health service principal "
            "(event-processor.health.amazonaws.com) to assume the role for you. Attached to this role is the "
            "AmazonGuardDutyMalwareProtectionServiceRolePolicy AWS managed policy.</li></ul>"
            "<h2>Updates</h2><p>See AWSWAFLoggingServiceRolePolicy.</p>"), POLICIES)
        assert [[policy["policy"] for policy in statement["policies"]] for statement in read] == [
            ["AmazonGuardDutyServiceRolePolicy"], ["AmazonGuardDutyMalwareProtectionServiceRolePolicy"]]

    @pytest.mark.parametrize("body, role, principal", [
        ("<p>The AWSServiceRoleForRedshift service-linked role trusts only redshift.amazonaws.com to assume the "
         "role.</p>", "AWSServiceRoleForRedshift", "redshift.amazonaws.com"),
        ("<p>The AWSServiceRoleForNetworkFirewall service-linked role trusts the network-firewall.amazonaws.com "
         "service principal to assume the role.</p>", "AWSServiceRoleForNetworkFirewall",
         "network-firewall.amazonaws.com"),
        ("<p>AWSServiceRoleForElasticLoadBalancing trusts the elasticloadbalancing.amazonaws.com service to assume "
         "the role.</p>", "AWSServiceRoleForElasticLoadBalancing", "elasticloadbalancing.amazonaws.com"),
        ("<p>The AWSServiceRoleForAmazonSSM service-linked role trusts only ssm.amazonaws.com to assume this "
         "role.</p>", "AWSServiceRoleForAmazonSSM", "ssm.amazonaws.com"),
        ("<p>Because the AWSServiceRoleForKeyManagementServiceMultiRegionKeys service-linked role trusts only "
         "mrk.kms.amazonaws.com, only AWS KMS can assume this service-linked role.</p>",
         "AWSServiceRoleForKeyManagementServiceMultiRegionKeys", "mrk.kms.amazonaws.com"),
        ("<p>AWSServiceRoleForTagsHealth \u2013 This role trusts the AWS Health service principal "
         "(tags.health.amazonaws.com) to assume the role for you.</p>", "AWSServiceRoleForTagsHealth",
         "tags.health.amazonaws.com"),
        ("<p>The AWSServiceRoleForAppStudio service-linked role uses the following trust policy, which only trusts "
         "the appstudio-service.amazonaws.com service:</p>", "AWSServiceRoleForAppStudio",
         "appstudio-service.amazonaws.com"),
        ("<p>Amazon Macie uses the service-linked role named <code>AWSServiceRoleForAmazonMacie</code>. This "
         "service-linked role trusts the macie.amazonaws.com service to assume the role.</p>",
         "AWSServiceRoleForAmazonMacie", "macie.amazonaws.com"),
        ("<p>Image Builder uses the AWSServiceRoleForImageBuilder service-linked role to allow EC2 Image Builder to "
         "access AWS resources on your behalf. The service-linked role trusts the imagebuilder.amazonaws.com "
         "service to assume the role.</p>", "AWSServiceRoleForImageBuilder", "imagebuilder.amazonaws.com"),
        ("<p>The AWSServiceRoleForLexV2Replication role gives permission to replicate bots in a second region. This "
         "role includes a trust policy to allow the replication.lexv2.amazonaws.com service to assume the role.</p>",
         "AWSServiceRoleForLexV2Replication", "replication.lexv2.amazonaws.com"),
    ])
    def test_each_further_wording_aws_uses_is_read(self, body, role, principal):
        [read] = fetch.statements(page(body), POLICIES)
        assert (read["roles"], read["principals"]) == ([role], [principal])
        assert role in read["sentence"] and principal in read["sentence"]

    def test_the_prefix_of_a_role_name_is_not_read_as_a_name(self):
        """Amazon Lex V2's bot roles are AWSServiceRoleForLexV2Bots_ followed by each bot's own suffix."""
        assert fetch.statements(page(
            "<p>The AWSServiceRoleForLexV2Bots_ role gives permissions to connect your bot to other required "
            "services. This role includes a trust policy to allow the lexv2.amazonaws.com service to assume the "
            "role.</p>"), POLICIES) == []

    def test_a_sentence_before_naming_two_roles_names_none(self):
        assert fetch.statements(page(
            "<p>The service uses AWSServiceRoleForOne and AWSServiceRoleForTwo. This service-linked role trusts the "
            "one.amazonaws.com service to assume the role.</p>"), POLICIES) == []

    def test_a_name_holding_a_catalog_policy_is_not_read_as_it(self):
        assert fetch.statements(page(
            "<p>The AWSServiceRoleForAmazonGuardDuty service-linked role trusts the following services to assume the "
            "role:</p><ul><li>guardduty.amazonaws.com</li></ul><p>See AmazonGuardDutyServiceRolePolicyV2.</p>"),
            POLICIES)[0]["policies"] == []

    def test_only_the_catalogs_service_role_policies_are_matched(self):
        assert fetch.service_role_policies(CATALOG) == ["AmazonGuardDutyServiceRolePolicy"]


GLOBAL_TABLES = (
    "<h2>Replication service-linked role</h2>"
    "<p>Amazon DynamoDB automatically creates the <code>AWSServiceRoleForDynamoDBReplication</code> service-linked "
    "role (SLR) when you create your first global table.</p>"
    "<h2>Example IAM policies for creating global tables</h2>"
    '<pre>{"Effect": "Allow", "Action": ["iam:CreateServiceLinkedRole"], "Resource": ["arn:aws:iam::'
    '<span class="replaceable">123456789012</span>:role/aws-service-role/replication.dynamodb.amazonaws.com/'
    'AWSServiceRoleForDynamoDBReplication"]}</pre>')


class TestCreatedRoles:
    def test_a_role_its_service_creates_takes_the_principal_its_arn_on_the_page_gives(self):
        assert fetch.statements(page(GLOBAL_TABLES), POLICIES) == [{
            "sentence": "Amazon DynamoDB automatically creates the AWSServiceRoleForDynamoDBReplication service-linked "
                        "role (SLR) when you create your first global table.",
            "roles": ["AWSServiceRoleForDynamoDBReplication"],
            "principals": ["replication.dynamodb.amazonaws.com"],
            "rolePath": "role/aws-service-role/replication.dynamodb.amazonaws.com/AWSServiceRoleForDynamoDBReplication",
            "policies": [],
        }]

    def test_a_role_named_as_created_is_read_too(self):
        [read] = fetch.statements(page(
            "<p>The Application Auto Scaling service creates a service-linked role (SLR) named "
            "AWSServiceRoleForApplicationAutoScaling_DynamoDBTable.</p><pre>arn:aws:iam::111122223333:role/"
            "aws-service-role/dynamodb.application-autoscaling.amazonaws.com/"
            "AWSServiceRoleForApplicationAutoScaling_DynamoDBTable</pre>"), POLICIES)
        assert (read["roles"], read["principals"]) == (["AWSServiceRoleForApplicationAutoScaling_DynamoDBTable"],
                                                       ["dynamodb.application-autoscaling.amazonaws.com"])

    def test_a_created_role_whose_arn_the_page_does_not_give_is_not_read(self):
        """The multi-account global tables page names AWSServiceRoleForDynamoDBGlobalTableSettingsManagement as
        created and gives no ARN of it."""
        assert fetch.statements(page(
            "<p>Amazon DynamoDB automatically creates the AWSServiceRoleForDynamoDBGlobalTableSettingsManagement "
            "service-linked role (SLR) when you create your first multi-account global table replica.</p>"),
            POLICIES) == []

    def test_a_created_role_whose_arns_give_two_principals_is_not_read(self):
        assert fetch.statements(page(
            GLOBAL_TABLES + "<pre>arn:aws:iam::111122223333:role/aws-service-role/other.amazonaws.com/"
            "AWSServiceRoleForDynamoDBReplication</pre>"), POLICIES) == []

    def test_a_replaceable_role_name_in_an_arn_gives_no_principal(self):
        assert fetch.statements(page(GLOBAL_TABLES.replace(
            "/AWSServiceRoleForDynamoDBReplication\"]",
            '/<span class="replaceable">AWSServiceRoleForDynamoDBReplication</span>"]')), POLICIES) == []

    def test_an_arn_alone_states_no_role(self):
        """Only a role the page says its service creates is read, not every role an example policy names."""
        assert fetch.statements(page(GLOBAL_TABLES.split("<h2>Example", 1)[0].replace("creates", "uses")
                                     + "<pre>role/aws-service-role/replication.dynamodb.amazonaws.com/"
                                     "AWSServiceRoleForDynamoDBReplication</pre>"), POLICIES) == []

    def test_a_role_with_a_trust_statement_is_read_once(self):
        [read] = fetch.statements(page(
            "<p>The AWSServiceRoleForDynamoDBReplication service-linked role trusts the following services to assume "
            "the role: replication.dynamodb.amazonaws.com</p>" + GLOBAL_TABLES), POLICIES)
        assert "rolePath" not in read


class TestArnReference:
    def test_each_row_names_its_principal_and_role(self):
        rows = fetch.arn_reference(arn_page(
            ("Amazon ECS", "arn:aws:iam::{012345678910}:role/aws-service-role/ecs.application-autoscaling.amazonaws.com"
                           "/AWSServiceRoleForApplicationAutoScaling_ECSService")))
        assert [(row["principal"], row["role"]) for row in rows] == [
            ("ecs.application-autoscaling.amazonaws.com", "AWSServiceRoleForApplicationAutoScaling_ECSService")]

    def test_the_replaceable_account_is_read(self):
        rows = fetch.arn_reference(arn_page(("Amazon ECS", "arn:aws:iam::<span class=\"replaceable\">012345678910"
                                                           "</span>:role/aws-service-role/ecs.application-autoscaling."
                                                           "amazonaws.com/AWSServiceRoleForApplicationAutoScaling_"
                                                           "ECSService")))
        assert rows[0]["role"] == "AWSServiceRoleForApplicationAutoScaling_ECSService"

    def test_an_arn_that_is_not_a_service_linked_roles_fails(self):
        with pytest.raises(ValueError, match="is not a service-linked role's"):
            fetch.arn_reference(arn_page(("Amazon ECS", "arn:aws:iam::012345678910:role/SomeRole")))

    def test_a_page_without_the_section_fails(self):
        with pytest.raises(ValueError, match="has no"):
            fetch.arn_reference(page("<h2>Something else</h2>"))


class TestDiscovery:
    TABLE = page(
        "<table><tr><th>Service</th><th>Actions</th><th>Service-linked roles</th></tr>"
        '<tr><td><a href="https://docs.aws.amazon.com/guardduty/latest/ug/what-is.html">GuardDuty</a></td><td>Yes</td>'
        '<td><a href="https://docs.aws.amazon.com/guardduty/latest/ug/slr-permissions.html#x">Yes</a></td></tr>'
        '<tr><td><a href="/detective/latest/adminguide/what-is.html">Detective</a></td><td>Yes</td><td>No</td></tr>'
        '<tr><td><a href="https://example.com/elsewhere.html">Elsewhere</a></td><td>Yes</td><td>No</td></tr>'
        "</table>")

    def test_every_documentation_link_of_the_table_is_read_its_column_first(self):
        assert fetch.linked_pages(self.TABLE) == [
            "https://docs.aws.amazon.com/guardduty/latest/ug/slr-permissions.html",
            "https://docs.aws.amazon.com/guardduty/latest/ug/what-is.html",
            "https://docs.aws.amazon.com/detective/latest/adminguide/what-is.html"]

    def test_a_page_without_the_column_fails(self):
        with pytest.raises(ValueError, match="Service-linked roles"):
            fetch.linked_pages(page("<table><tr><th>Service</th></tr></table>"))

    def test_the_table_of_contents_gives_the_pages_named_after_roles_or_security(self):
        contents = json.dumps({"contents": [
            {"title": "What is it?", "href": "what-is.html"},
            {"title": "Security", "href": "security.html", "contents": [
                {"title": "Using service-linked roles", "href": "using-slr.html#top"},
                {"title": "Elsewhere", "href": "https://example.com/roles.html"}]},
            {"title": "Getting started", "href": "id-roles-start.html"}]})
        assert fetch.candidate_pages("https://docs.aws.amazon.com/g/", contents) == [
            "https://docs.aws.amazon.com/g/security.html", "https://docs.aws.amazon.com/g/using-slr.html",
            "https://docs.aws.amazon.com/g/id-roles-start.html"]

    def test_a_guide_serving_no_json_table_of_contents_gives_none(self):
        assert fetch.candidate_pages("https://docs.aws.amazon.com/g/", "<html>not json</html>") == []

    def test_a_page_aws_does_not_serve_is_none(self):
        def fetch_page(url):
            if url.endswith("missing.html"):
                raise urllib.error.HTTPError(url, 404, "Not Found", {}, None)
            return "page"
        assert fetch.fetch_many(["a/found.html", "a/missing.html"], fetch_page) == {
            "a/found.html": "page", "a/missing.html": None}

    def test_a_page_redirecting_off_aws_documentation_is_none(self):
        def fetch_page(url):
            if url.endswith("retired.html"):
                raise fetch.LeftDocumentation(f"{url} redirects off AWS's documentation")
            return "page"
        assert fetch.fetch_many(["a/found.html", "a/retired.html"], fetch_page) == {
            "a/found.html": "page", "a/retired.html": None}

    def test_any_other_failure_is_raised(self):
        def fetch_page(url):
            raise urllib.error.HTTPError(url, 500, "Server Error", {}, None)
        with pytest.raises(urllib.error.HTTPError):
            fetch.fetch_many(["a/page.html"], fetch_page)


ECS_ARN = ("arn:aws:iam::012345678910:role/aws-service-role/ecs.application-autoscaling.amazonaws.com/"
           "AWSServiceRoleForApplicationAutoScaling_ECSService")
GUARDDUTY_URL = "https://docs.aws.amazon.com/guardduty/latest/ug/slr-permissions.html"


def site(**overrides: str | None):
    """The documentation as a fetch function: the services table linking GuardDuty's page, the ARN reference, and
    no table of contents."""
    pages = {fetch.SERVICES_TABLE: TestDiscovery.TABLE, GUARDDUTY_URL: GUARDDUTY,
             fetch.ARN_REFERENCE: arn_page(("Amazon ECS", ECS_ARN)), **overrides}

    def fetch_page(url):
        if pages.get(url) is None:
            raise urllib.error.HTTPError(url, 404, "Not Found", {}, None)
        return pages[url]
    return fetch_page


@pytest.fixture
def catalog(monkeypatch, tmp_path):
    path = tmp_path / "managed-policies.yaml"
    path.write_text(CATALOG, encoding="utf-8")
    monkeypatch.setattr(fetch, "CATALOG", path)


class TestMain:
    def test_a_fetch_vendors_each_page_stating_a_role_and_the_arn_reference(self, tmp_path, catalog):
        output = tmp_path / "docs.json"
        assert fetch.main(["--output", str(output)], fetch=site()) == 0
        vendored = json.loads(output.read_text(encoding="utf-8"))
        assert list(vendored["pages"]) == [GUARDDUTY_URL]
        assert vendored["pages"][GUARDDUTY_URL][0]["policies"][0]["policy"] == "AmazonGuardDutyServiceRolePolicy"
        assert vendored["arnReference"]["rows"][0]["arn"] == ECS_ARN
        assert vendored["_source"]["table"] == fetch.SERVICES_TABLE

    def test_verify_passes_while_the_pages_say_the_same(self, tmp_path, catalog):
        output = tmp_path / "docs.json"
        fetch.main(["--output", str(output)], fetch=site())
        assert fetch.main(["--verify", "--output", str(output)], fetch=site()) == 0

    def test_verify_fails_when_a_page_says_something_else(self, tmp_path, catalog, capsys):
        output = tmp_path / "docs.json"
        fetch.main(["--output", str(output)], fetch=site())
        reworded = GUARDDUTY.replace("guardduty.amazonaws.com", "guardduty-v2.amazonaws.com")
        assert fetch.main(["--verify", "--output", str(output)], fetch=site(**{GUARDDUTY_URL: reworded})) == 1
        assert GUARDDUTY_URL in capsys.readouterr().err

    def test_verify_fails_when_a_page_is_gone(self, tmp_path, catalog, capsys):
        output = tmp_path / "docs.json"
        fetch.main(["--output", str(output)], fetch=site())
        assert fetch.main(["--verify", "--output", str(output)], fetch=site(**{GUARDDUTY_URL: None})) == 1
        assert GUARDDUTY_URL in capsys.readouterr().err

    def test_verify_fails_when_the_arn_reference_changes(self, tmp_path, catalog, capsys):
        output = tmp_path / "docs.json"
        fetch.main(["--output", str(output)], fetch=site())
        changed = arn_page(("Amazon ECS", ECS_ARN.replace("ECSService", "ECSServiceV2")))
        assert fetch.main(["--verify", "--output", str(output)], fetch=site(**{fetch.ARN_REFERENCE: changed})) == 1
        assert fetch.ARN_REFERENCE in capsys.readouterr().err

    def test_an_unreadable_services_table_fails_without_writing(self, tmp_path, catalog):
        output = tmp_path / "docs.json"
        assert fetch.main(["--output", str(output)], fetch=site(**{fetch.SERVICES_TABLE: None})) == 2
        assert not output.exists()

    def test_a_fetch_refuses_to_drop_a_page_the_file_holds(self, tmp_path, catalog, capsys):
        """A page AWS stops serving is dropped only when the rerun says to."""
        output = tmp_path / "docs.json"
        fetch.main(["--output", str(output)], fetch=site())
        held = output.read_text(encoding="utf-8")
        assert fetch.main(["--output", str(output)], fetch=site(**{GUARDDUTY_URL: None})) == 1
        assert GUARDDUTY_URL in capsys.readouterr().err
        assert output.read_text(encoding="utf-8") == held
        assert fetch.main(["--allow-dropped", "--output", str(output)], fetch=site(**{GUARDDUTY_URL: None})) == 0
        assert json.loads(output.read_text(encoding="utf-8"))["pages"] == {}

    def test_a_fetch_refuses_to_drop_a_role_a_page_it_keeps_no_longer_states(self, tmp_path, catalog, capsys):
        output = tmp_path / "docs.json"
        both = page("<p>The AWSServiceRoleForAmazonGuardDuty service-linked role trusts the following service to "
                    "assume the role: guardduty.amazonaws.com</p><p>The "
                    "AWSServiceRoleForAmazonGuardDutyMalwareProtection service-linked role trusts the following "
                    "service to assume the role: malware-protection.guardduty.amazonaws.com</p>")
        fetch.main(["--output", str(output)], fetch=site(**{GUARDDUTY_URL: both}))
        assert fetch.main(["--output", str(output)], fetch=site()) == 1
        assert f"{GUARDDUTY_URL}: AWSServiceRoleForAmazonGuardDutyMalwareProtection" in capsys.readouterr().err

    def test_a_staged_fetch_is_checked_against_the_file_it_replaces(self, tmp_path, catalog, capsys):
        vendored = tmp_path / "docs.json"
        fetch.main(["--output", str(vendored)], fetch=site())
        staged = tmp_path / "docs.json.fetched"
        args = ["--previous", str(vendored), "--output", str(staged)]
        assert fetch.main(args, fetch=site(**{GUARDDUTY_URL: None})) == 1
        assert GUARDDUTY_URL in capsys.readouterr().err
        assert not staged.exists()
        assert fetch.main(args, fetch=site()) == 0
        assert json.loads(staged.read_text(encoding="utf-8"))["pages"] == json.loads(
            vendored.read_text(encoding="utf-8"))["pages"]

    def test_a_fetch_reads_again_a_page_the_table_no_longer_links(self, tmp_path, catalog):
        output = tmp_path / "docs.json"
        fetch.main(["--output", str(output)], fetch=site())
        unlinked = TestDiscovery.TABLE.replace("guardduty/latest/ug/slr-permissions.html#x", "guardduty/x.html")
        assert fetch.main(["--output", str(output)], fetch=site(**{fetch.SERVICES_TABLE: unlinked})) == 0
        assert list(json.loads(output.read_text(encoding="utf-8"))["pages"]) == [GUARDDUTY_URL]


class TestDocumentationOnly:
    def test_a_page_of_aws_documentation_is_read(self):
        assert fetch.documentation(GUARDDUTY_URL) == GUARDDUTY_URL

    @pytest.mark.parametrize("url", ["https://example.com/guardduty/slr.html",
                                     "http://docs.aws.amazon.com/guardduty/latest/ug/slr-permissions.html",
                                     "https://docs.aws.amazon.com.example.com/slr.html"])
    def test_any_other_url_is_refused(self, url):
        with pytest.raises(ValueError):
            fetch.documentation(url)

    def test_a_redirect_within_aws_documentation_is_followed(self):
        request = urllib.request.Request(GUARDDUTY_URL)
        moved = fetch.DocumentationRedirects().redirect_request(request, None, 301, "Moved", {},
                                                                GUARDDUTY_URL.replace("slr-", "service-linked-"))
        assert moved.full_url.startswith(fetch.DOCS)

    def test_a_redirect_to_aws_documentation_over_http_is_followed_over_https(self):
        guide = "docs.aws.amazon.com/detective/latest/userguide"
        request = urllib.request.Request("https://" + guide)
        moved = fetch.DocumentationRedirects().redirect_request(request, None, 302, "Found", {}, f"http://{guide}/")
        assert moved.full_url == f"https://{guide}/"

    @pytest.mark.parametrize("target", ["https://example.com/x", "http://example.com/x",
                                        "https://aws.amazon.com/snowball/"])
    def test_a_redirect_off_aws_documentation_leaves_it(self, target):
        request = urllib.request.Request(GUARDDUTY_URL)
        with pytest.raises(fetch.LeftDocumentation):
            fetch.DocumentationRedirects().redirect_request(request, None, 301, "Moved", {}, target)


def test_the_vendored_file_is_what_the_fetcher_writes():
    """Every statement the vendored file holds is one the fetcher's reading gives: roles and principals named in its
    sentence, and each policy named in its own sentence."""
    vendored = json.loads(fetch.OUTPUT.read_text(encoding="utf-8"))
    assert vendored["_source"]["table"] == fetch.SERVICES_TABLE
    for url, read in vendored["pages"].items():
        assert url.startswith(fetch.DOCS), url
        for statement in read:
            assert statement["roles"] and statement["principals"], url
            named = statement["roles"] if "rolePath" in statement else statement["roles"] + statement["principals"]
            for name in named:
                assert name in statement["sentence"], (url, name)
            if "rolePath" in statement:
                assert statement["rolePath"] == (f"role/aws-service-role/{statement['principals'][0]}/"
                                                 f"{statement['roles'][0]}"), url
            for policy in statement["policies"]:
                assert policy["policy"] in policy["sentence"], (url, policy)
    for row in vendored["arnReference"]["rows"]:
        assert row["arn"].endswith(f"/aws-service-role/{row['principal']}/{row['role']}"), row
