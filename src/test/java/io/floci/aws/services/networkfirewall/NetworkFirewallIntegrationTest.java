package io.floci.aws.services.networkfirewall;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.aMapWithSize;
import static org.hamcrest.Matchers.anEmptyMap;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.emptyOrNullString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasItems;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class NetworkFirewallIntegrationTest {

    private static final String CONTENT_TYPE = "application/x-amz-json-1.0";
    private static final String AWS_NOT_FOUND =
        "No object with the provided name or resource identifier was found";
    private static final String TARGET_PREFIX = "NetworkFirewall_20201112.";
    private static final String AUTH_HEADER =
            "AWS4-HMAC-SHA256 Credential=723679240095/20260101/us-east-1/network-firewall/aws4_request";
    private static final String FIREWALL_ARN =
            "arn:aws:network-firewall:us-east-1:723679240095:firewall/AWSAccelerator-us-east-1-nfw";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void createListAndDescribeFirewall_returnsPersistentReadyResource() {
        given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", TARGET_PREFIX + "CreateFirewall")
            .header("Authorization", AUTH_HEADER)
            .body("{\"FirewallName\":\"AWSAccelerator-us-east-1-nfw\","
                    + "\"FirewallPolicyArn\":\"arn:aws:network-firewall:us-east-1:723679240095:"
                    + "firewall-policy/AWSAccelerator-us-east-1-nfw-policy\","
                    + "\"VpcId\":\"vpc-1234567890abcdef0\","
                    + "\"SubnetMappings\":[{\"SubnetId\":\"subnet-11111111111111111\"}]}" )
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Firewall.FirewallArn", equalTo(FIREWALL_ARN));

        given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", TARGET_PREFIX + "ListFirewalls")
            .header("Authorization", AUTH_HEADER)
            .body("{}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Firewalls.FirewallArn", hasItem(FIREWALL_ARN));

        given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", TARGET_PREFIX + "DescribeFirewall")
            .header("Authorization", AUTH_HEADER)
            .body("{\"FirewallArn\":\"" + FIREWALL_ARN + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Firewall.FirewallArn", equalTo(FIREWALL_ARN))
            .body("FirewallStatus.Status", equalTo("READY"))
            .body("FirewallStatus.SyncStates.us-east-1a.Attachment.Status", equalTo("READY"))
            .body("FirewallStatus.SyncStates.us-east-1a.Attachment.SubnetId",
                    equalTo("subnet-11111111111111111"))
            .body("FirewallStatus.SyncStates.us-east-1a.Attachment.EndpointId",
                    matchesPattern("vpce-[0-9a-f]{17}"));
    }

    @Test
    void createFirewall_withoutProtectionFlags_defaultsToProtected() {
        // botocore 2020-11-12: CreateFirewall initializes DeleteProtection,
        // SubnetChangeProtection and FirewallPolicyChangeProtection to TRUE when the
        // caller omits them. AvailabilityZoneChangeProtection is the lone exception,
        // documented as defaulting to FALSE.
        String name = "DefaultProtectionFirewall";
        call("CreateFirewall", "{\"FirewallName\":\"" + name + "\","
                + "\"FirewallPolicyArn\":\"arn:aws:network-firewall:us-east-1:723679240095:"
                + "firewall-policy/" + name + "-policy\","
                + "\"VpcId\":\"vpc-0123456789abcdef0\","
                + "\"SubnetMappings\":[{\"SubnetId\":\"subnet-def00000000000001\"}]}")
            .statusCode(200);

        call("DescribeFirewall", "{\"FirewallArn\":\"" + firewallArn(name) + "\"}")
            .statusCode(200)
            .body("Firewall.DeleteProtection", equalTo(true))
            .body("Firewall.SubnetChangeProtection", equalTo(true))
            .body("Firewall.FirewallPolicyChangeProtection", equalTo(true))
            .body("Firewall.AvailabilityZoneChangeProtection", equalTo(false));
    }

    @Test
    void describeFirewall_withoutIdentifier_returnsAwsError() {
        given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", TARGET_PREFIX + "DescribeFirewall")
            .header("Authorization", AUTH_HEADER)
            .body("{}")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("InvalidRequestException"));
    }

    @Test
    void createAndListRuleGroup_returnsAwsMetadataShape() {
        String arn = "arn:aws:network-firewall:us-east-1:723679240095:"
                + "stateful-rulegroup/vellum-domain-allow-list";
        given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", TARGET_PREFIX + "CreateRuleGroup")
            .header("Authorization", AUTH_HEADER)
            .body("{\"RuleGroupName\":\"vellum-domain-allow-list\",\"Type\":\"STATEFUL\","
                    + "\"Capacity\":100,\"RuleGroup\":{\"RulesSource\":{\"RulesString\":\"pass ip any any\"}}}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("RuleGroupResponse.RuleGroupArn", equalTo(arn));

        given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", TARGET_PREFIX + "ListRuleGroups")
            .header("Authorization", AUTH_HEADER)
            .body("{\"Type\":\"STATEFUL\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("RuleGroups.Arn", hasItem(arn))
            .body("RuleGroups.find { it.Arn == '" + arn + "' }.Name",
                    equalTo("vellum-domain-allow-list"));
    }

    @Test
    void associateFirewallPolicy_thenDescribeFirewall_showsNewPolicyArn() {
        String firewallArn = "arn:aws:network-firewall:us-east-1:723679240095:firewall/AssocTestFirewall";
        String initialPolicyArn = "arn:aws:network-firewall:us-east-1:723679240095:"
                + "firewall-policy/AssocTestFirewall-initial-policy";
        String newPolicyArn = "arn:aws:network-firewall:us-east-1:723679240095:"
                + "firewall-policy/AssocTestFirewall-new-policy";

        given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", TARGET_PREFIX + "CreateFirewall")
            .header("Authorization", AUTH_HEADER)
            .body("{\"FirewallName\":\"AssocTestFirewall\","
                    + "\"FirewallPolicyArn\":\"" + initialPolicyArn + "\","
                    + "\"VpcId\":\"vpc-assoctest0000000000\","
                    + "\"FirewallPolicyChangeProtection\":false,"
                    + "\"SubnetMappings\":[{\"SubnetId\":\"subnet-22222222222222222\"}]}")
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", TARGET_PREFIX + "CreateFirewallPolicy")
            .header("Authorization", AUTH_HEADER)
            .body("{\"FirewallPolicyName\":\"AssocTestFirewall-new-policy\","
                    + "\"FirewallPolicy\":{\"StatelessDefaultActions\":[\"aws:pass\"],"
                    + "\"StatelessFragmentDefaultActions\":[\"aws:pass\"]}}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("FirewallPolicyResponse.FirewallPolicyArn", equalTo(newPolicyArn));

        given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", TARGET_PREFIX + "AssociateFirewallPolicy")
            .header("Authorization", AUTH_HEADER)
            .body("{\"FirewallArn\":\"" + firewallArn + "\","
                    + "\"FirewallPolicyArn\":\"" + newPolicyArn + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("FirewallPolicyArn", equalTo(newPolicyArn));

        given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", TARGET_PREFIX + "DescribeFirewall")
            .header("Authorization", AUTH_HEADER)
            .body("{\"FirewallArn\":\"" + firewallArn + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Firewall.FirewallPolicyArn", equalTo(newPolicyArn));
    }

    @Test
    void deleteFirewall_withDeleteProtection_isRejectedAndLeavesTheFirewall() {
        String name = "DeleteProtectedFirewall";
        createFirewall(name, "\"DeleteProtection\":true,", "subnet-33333333333333333");

        call("DeleteFirewall", "{\"FirewallArn\":\"" + firewallArn(name) + "\"}")
            .statusCode(400)
            .body("__type", equalTo("InvalidOperationException"));

        call("DescribeFirewall", "{\"FirewallArn\":\"" + firewallArn(name) + "\"}")
            .statusCode(200)
            .body("Firewall.FirewallArn", equalTo(firewallArn(name)));
    }

    @Test
    void associateSubnets_addsToTheExistingMappingsWithoutDuplicating() {
        String name = "AssociateSubnetsFirewall";
        createFirewall(name, "", "subnet-44444444444444444");

        call("AssociateSubnets", "{\"FirewallArn\":\"" + firewallArn(name) + "\","
                + "\"SubnetMappings\":[{\"SubnetId\":\"subnet-55555555555555555\"},"
                + "{\"SubnetId\":\"subnet-44444444444444444\"}]}")
            .statusCode(200)
            .body("SubnetMappings.SubnetId", hasItems(
                    "subnet-44444444444444444", "subnet-55555555555555555"))
            .body("SubnetMappings", hasSize(2));

        call("DescribeFirewall", "{\"FirewallArn\":\"" + firewallArn(name) + "\"}")
            .statusCode(200)
            .body("Firewall.SubnetMappings.SubnetId", hasItems(
                    "subnet-44444444444444444", "subnet-55555555555555555"))
            .body("Firewall.SubnetMappings", hasSize(2));
    }

    @Test
    void associateSubnets_partiallyInvalidRequest_leavesStoredMappingsUntouched() {
        // A valid mapping followed by one missing its required SubnetId must reject
        // the WHOLE request without mutating stored state: validate-then-commit,
        // never commit-then-validate.
        String name = "PartialInvalidAssociateFirewall";
        createFirewall(name, "", "subnet-11111111111111111");

        call("AssociateSubnets", "{\"FirewallArn\":\"" + firewallArn(name) + "\","
                + "\"SubnetMappings\":[{\"SubnetId\":\"subnet-22222222222222222\"},"
                + "{\"IPAddressType\":\"IPV4\"}]}")
            .statusCode(400);

        call("DescribeFirewall", "{\"FirewallArn\":\"" + firewallArn(name) + "\"}")
            .statusCode(200)
            .body("Firewall.SubnetMappings.SubnetId", not(hasItem("subnet-22222222222222222")))
            .body("Firewall.SubnetMappings", hasSize(1));
    }

    @Test
    void associateSubnets_withSubnetChangeProtection_isRejected() {
        String name = "SubnetProtectedAssociateFirewall";
        createFirewall(name, "\"SubnetChangeProtection\":true,", "subnet-66666666666666666");

        call("AssociateSubnets", "{\"FirewallArn\":\"" + firewallArn(name) + "\","
                + "\"SubnetMappings\":[{\"SubnetId\":\"subnet-77777777777777777\"}]}")
            .statusCode(400)
            .body("__type", equalTo("InvalidOperationException"));

        call("DescribeFirewall", "{\"FirewallArn\":\"" + firewallArn(name) + "\"}")
            .statusCode(200)
            .body("Firewall.SubnetMappings.SubnetId", not(hasItem("subnet-77777777777777777")));
    }

    @Test
    void updateFirewallDescription_cannotSmuggleProtectedMappingsPastChangeProtection() {
        // The UpdateFirewall* ops each model a specific mutable field. Extra fields in the
        // raw request (SubnetMappings here) must not be persisted, otherwise a plain
        // UpdateFirewallDescription bypasses SubnetChangeProtection entirely.
        String name = "SmuggledMappingsFirewall";
        createFirewall(name, "\"SubnetChangeProtection\":true,", "subnet-88888888888888888");

        call("UpdateFirewallDescription", "{\"FirewallArn\":\"" + firewallArn(name) + "\","
                + "\"Description\":\"updated\","
                + "\"SubnetMappings\":[{\"SubnetId\":\"subnet-99999999999999999\"}]}")
            .statusCode(200);

        call("DescribeFirewall", "{\"FirewallArn\":\"" + firewallArn(name) + "\"}")
            .statusCode(200)
            .body("Firewall.Description", equalTo("updated"))
            .body("Firewall.SubnetMappings.SubnetId", not(hasItem("subnet-99999999999999999")))
            .body("Firewall.SubnetMappings", hasSize(1));
    }

    @Test
    void updateFirewallDescription_cannotSmuggleAnotherOperationsProtectionField() {
        // Each UpdateFirewall* operation models exactly one mutable field (botocore
        // 2020-11-12). A raw UpdateFirewallDescription request that also carries
        // DeleteProtection (only modeled on UpdateFirewallDeleteProtection) must not
        // persist it, otherwise DeleteProtection can be flipped without ever calling
        // UpdateFirewallDeleteProtection, and DescribeFirewall reports a change that op
        // never made.
        String name = "SmuggledDeleteProtectionFirewall";
        createFirewall(name, "", "subnet-11122233344455566");

        call("UpdateFirewallDescription", "{\"FirewallArn\":\"" + firewallArn(name) + "\","
                + "\"Description\":\"updated\","
                + "\"DeleteProtection\":true}")
            .statusCode(200);

        call("DescribeFirewall", "{\"FirewallArn\":\"" + firewallArn(name) + "\"}")
            .statusCode(200)
            .body("Firewall.Description", equalTo("updated"))
            .body("Firewall.DeleteProtection", equalTo(false));
    }

    @Test
    void updateFirewallDeleteProtection_returnsTheFlatModelledShape() {
        // botocore 2020-11-12: UpdateFirewallDeleteProtectionResponse is
        // {FirewallArn, FirewallName, DeleteProtection, UpdateToken} at the top
        // level -- NOT nested under Firewall/FirewallStatus. Every UpdateFirewall*
        // op shares this flat shape with its own field substituted for
        // DeleteProtection, so a typed SDK client can read it back.
        String name = "UpdateShapeFirewall";
        createFirewall(name, "", "subnet-ee000000000000001");

        call("UpdateFirewallDeleteProtection", "{\"FirewallArn\":\"" + firewallArn(name) + "\","
                + "\"DeleteProtection\":true}")
            .statusCode(200)
            .body("FirewallArn", equalTo(firewallArn(name)))
            .body("FirewallName", equalTo(name))
            .body("DeleteProtection", equalTo(true))
            .body("UpdateToken", not(nullValue()))
            .body("Firewall", nullValue())
            .body("FirewallStatus", nullValue());
    }

    @Test
    void disassociateSubnets_removesOnlyTheNamedSubnets() {
        String name = "DisassociateSubnetsFirewall";
        createFirewall(name, "", "subnet-88888888888888888", "subnet-99999999999999999");

        call("DisassociateSubnets", "{\"FirewallArn\":\"" + firewallArn(name) + "\","
                + "\"SubnetIds\":[\"subnet-88888888888888888\"]}")
            .statusCode(200)
            .body("SubnetMappings.SubnetId", contains("subnet-99999999999999999"));

        call("DescribeFirewall", "{\"FirewallArn\":\"" + firewallArn(name) + "\"}")
            .statusCode(200)
            .body("Firewall.SubnetMappings.SubnetId", contains("subnet-99999999999999999"));
    }

    @Test
    void disassociateSubnets_removingTheLastSubnet_leavesNoSyncStates() {
        String name = "DrainedSubnetsFirewall";
        createFirewall(name, "", "subnet-aaaaaaaaaaaaaaaaa");

        call("DisassociateSubnets", "{\"FirewallArn\":\"" + firewallArn(name) + "\","
                + "\"SubnetIds\":[\"subnet-aaaaaaaaaaaaaaaaa\"]}")
            .statusCode(200)
            .body("SubnetMappings", empty());

        call("DescribeFirewall", "{\"FirewallArn\":\"" + firewallArn(name) + "\"}")
            .statusCode(200)
            .body("Firewall.SubnetMappings", empty())
            .body("FirewallStatus.SyncStates", anEmptyMap());
    }

    @Test
    void disassociateSubnets_withSubnetChangeProtection_isRejected() {
        String name = "SubnetProtectedDisassociateFirewall";
        createFirewall(name, "\"SubnetChangeProtection\":true,", "subnet-bbbbbbbbbbbbbbbbb");

        call("DisassociateSubnets", "{\"FirewallArn\":\"" + firewallArn(name) + "\","
                + "\"SubnetIds\":[\"subnet-bbbbbbbbbbbbbbbbb\"]}")
            .statusCode(400)
            .body("__type", equalTo("InvalidOperationException"));

        call("DescribeFirewall", "{\"FirewallArn\":\"" + firewallArn(name) + "\"}")
            .statusCode(200)
            .body("Firewall.SubnetMappings.SubnetId", hasItem("subnet-bbbbbbbbbbbbbbbbb"));
    }

    @Test
    void associateAvailabilityZones_addsToTheExistingMappingsWithoutDuplicating() {
        String name = "AssociateZonesFirewall";
        createFirewall(name, "", "subnet-ccccccccccccccccc");

        call("AssociateAvailabilityZones", "{\"FirewallArn\":\"" + firewallArn(name) + "\","
                + "\"AvailabilityZoneMappings\":[{\"AvailabilityZone\":\"us-east-1a\"}]}")
            .statusCode(200)
            .body("AvailabilityZoneMappings.AvailabilityZone", contains("us-east-1a"));

        call("AssociateAvailabilityZones", "{\"FirewallArn\":\"" + firewallArn(name) + "\","
                + "\"AvailabilityZoneMappings\":[{\"AvailabilityZone\":\"us-east-1a\"},"
                + "{\"AvailabilityZone\":\"us-east-1b\"}]}")
            .statusCode(200)
            .body("AvailabilityZoneMappings.AvailabilityZone", contains("us-east-1a", "us-east-1b"));

        call("DescribeFirewall", "{\"FirewallArn\":\"" + firewallArn(name) + "\"}")
            .statusCode(200)
            .body("Firewall.AvailabilityZoneMappings.AvailabilityZone",
                    contains("us-east-1a", "us-east-1b"));
    }

    @Test
    void associateAvailabilityZones_withAvailabilityZoneChangeProtection_isRejected() {
        String name = "ZoneProtectedAssociateFirewall";
        createFirewall(name, "\"AvailabilityZoneChangeProtection\":true,", "subnet-ddddddddddddddddd");

        call("AssociateAvailabilityZones", "{\"FirewallArn\":\"" + firewallArn(name) + "\","
                + "\"AvailabilityZoneMappings\":[{\"AvailabilityZone\":\"us-east-1c\"}]}")
            .statusCode(400)
            .body("__type", equalTo("InvalidOperationException"));

        call("DescribeFirewall", "{\"FirewallArn\":\"" + firewallArn(name) + "\"}")
            .statusCode(200)
            .body("Firewall.AvailabilityZoneMappings", nullValue());
    }

    @Test
    void disassociateAvailabilityZones_removesOnlyTheNamedZones() {
        String name = "DisassociateZonesFirewall";
        createFirewall(name, "", "subnet-eeeeeeeeeeeeeeeee");

        call("AssociateAvailabilityZones", "{\"FirewallArn\":\"" + firewallArn(name) + "\","
                + "\"AvailabilityZoneMappings\":[{\"AvailabilityZone\":\"us-east-1a\"},"
                + "{\"AvailabilityZone\":\"us-east-1b\"}]}")
            .statusCode(200);

        call("DisassociateAvailabilityZones", "{\"FirewallArn\":\"" + firewallArn(name) + "\","
                + "\"AvailabilityZoneMappings\":[{\"AvailabilityZone\":\"us-east-1a\"}]}")
            .statusCode(200)
            .body("AvailabilityZoneMappings.AvailabilityZone", contains("us-east-1b"));

        call("DescribeFirewall", "{\"FirewallArn\":\"" + firewallArn(name) + "\"}")
            .statusCode(200)
            .body("Firewall.AvailabilityZoneMappings.AvailabilityZone", contains("us-east-1b"));
    }

    @Test
    void disassociateAvailabilityZones_withAvailabilityZoneChangeProtection_isRejected() {
        String name = "ZoneProtectedDisassociateFirewall";
        createFirewall(name, "\"AvailabilityZoneChangeProtection\":true,", "subnet-fffffffffffffffff");

        call("DisassociateAvailabilityZones", "{\"FirewallArn\":\"" + firewallArn(name) + "\","
                + "\"AvailabilityZoneMappings\":[{\"AvailabilityZone\":\"us-east-1a\"}]}")
            .statusCode(400)
            .body("__type", equalTo("InvalidOperationException"));
    }

    @Test
    void disassociateSubnets_withoutSubnetIds_leavesTheFirewallUntouched() {
        String name = "FallbackSubnetsFirewall";
        call("CreateFirewall", "{\"FirewallName\":\"" + name + "\","
                + "\"FirewallPolicyArn\":\"arn:aws:network-firewall:us-east-1:723679240095:"
                + "firewall-policy/" + name + "-policy\","
                + "\"VpcId\":\"vpc-0123456789abcdef0\","
                + "\"SubnetChangeProtection\":false}")
            .statusCode(200);

        call("DisassociateSubnets", "{\"FirewallArn\":\"" + firewallArn(name) + "\"}")
            .statusCode(400)
            .body("__type", equalTo("InvalidRequestException"));

        call("DescribeFirewall", "{\"FirewallArn\":\"" + firewallArn(name) + "\"}")
            .statusCode(200)
            .body("Firewall.SubnetMappings", nullValue())
            .body("FirewallStatus.SyncStates", aMapWithSize(6));
    }

    @Test
    void createFirewall_whenAlreadyPresent_isRejectedAsAnInvalidRequest() {
        String name = "DuplicateNameFirewall";
        createFirewall(name, "", "subnet-11111111111111121");

        call("CreateFirewall", "{\"FirewallName\":\"" + name + "\","
                + "\"FirewallPolicyArn\":\"arn:aws:network-firewall:us-east-1:723679240095:"
                + "firewall-policy/" + name + "-other-policy\","
                + "\"VpcId\":\"vpc-0123456789abcdef1\","
                + "\"SubnetMappings\":[{\"SubnetId\":\"subnet-11111111111111122\"}]}")
            .statusCode(400)
            .body("__type", equalTo("InvalidRequestException"))
            .body("message", equalTo("Firewall already exists: " + name));
    }

    @Test
    void createRuleGroup_whenAlreadyPresent_namesTheResourceKindInTheError() {
        String body = "{\"RuleGroupName\":\"duplicate-rule-group\",\"Type\":\"STATEFUL\","
                + "\"Capacity\":100,\"RuleGroup\":{\"RulesSource\":{\"RulesString\":\"pass ip any any\"}}}";
        call("CreateRuleGroup", body).statusCode(200);

        call("CreateRuleGroup", body)
            .statusCode(400)
            .body("__type", equalTo("InvalidRequestException"))
            .body("message", equalTo("RuleGroup already exists: duplicate-rule-group"));
    }

    @Test
    void dryRunRuleGroupCreateAndUpdate_validateButDoNotPersist() {
        String name = "dry-run-rule-group";
        String create = "{\"RuleGroupName\":\"" + name + "\",\"Type\":\"STATEFUL\","
                + "\"Capacity\":100,\"RuleGroup\":{\"RulesSource\":{\"RulesString\":\"pass ip any any\"}}}";
        call("CreateRuleGroup", create.substring(0, create.length() - 1) + ",\"DryRun\":true}")
            .statusCode(200)
            .body("RuleGroupResponse.RuleGroupName", equalTo(name))
            .body("RuleGroupResponse.DryRun", nullValue());
        call("DescribeRuleGroup", "{\"RuleGroupName\":\"" + name + "\"}")
            .statusCode(400)
            .body("__type", equalTo("ResourceNotFoundException"));

        String token = call("CreateRuleGroup", create).statusCode(200).extract().path("UpdateToken");
        String arn = "arn:aws:network-firewall:us-east-1:723679240095:stateful-rulegroup/" + name;
        String update = "{\"RuleGroupArn\":\"" + arn + "\",\"UpdateToken\":\"" + token + "\","
                + "\"RuleGroup\":{\"RulesSource\":{\"RulesString\":\"drop ip any any\"}},\"DryRun\":true}";
        call("UpdateRuleGroup", update).statusCode(200)
            .body("RuleGroup.RulesSource.RulesString", equalTo("drop ip any any"))
            .body("UpdateToken", equalTo(token));
        call("DescribeRuleGroup", "{\"RuleGroupArn\":\"" + arn + "\"}").statusCode(200)
            .body("RuleGroup.RulesSource.RulesString", equalTo("pass ip any any"))
            .body("UpdateToken", equalTo(token));
        call("UpdateRuleGroup", update.replace(token, "stale-token"))
            .statusCode(400)
            .body("__type", equalTo("InvalidTokenException"));
    }

    @Test
    void dryRunFirewallPolicyCreateAndUpdate_validateButDoNotPersist() {
        String name = "dry-run-firewall-policy";
        String create = "{\"FirewallPolicyName\":\"" + name + "\",\"FirewallPolicy\":{"
                + "\"StatelessDefaultActions\":[\"aws:pass\"],"
                + "\"StatelessFragmentDefaultActions\":[\"aws:pass\"]}}";
        call("CreateFirewallPolicy", create.substring(0, create.length() - 1) + ",\"DryRun\":true}")
            .statusCode(200)
            .body("FirewallPolicyResponse.FirewallPolicyName", equalTo(name))
            .body("FirewallPolicyResponse.DryRun", nullValue());
        call("DescribeFirewallPolicy", "{\"FirewallPolicyName\":\"" + name + "\"}")
            .statusCode(400)
            .body("__type", equalTo("ResourceNotFoundException"));

        String token = call("CreateFirewallPolicy", create).statusCode(200).extract().path("UpdateToken");
        String arn = "arn:aws:network-firewall:us-east-1:723679240095:firewall-policy/" + name;
        String update = "{\"FirewallPolicyArn\":\"" + arn + "\",\"UpdateToken\":\"" + token + "\","
                + "\"FirewallPolicy\":{\"StatelessDefaultActions\":[\"aws:drop\"],"
                + "\"StatelessFragmentDefaultActions\":[\"aws:drop\"]},\"DryRun\":true}";
        call("UpdateFirewallPolicy", update).statusCode(200)
            .body("FirewallPolicy.StatelessDefaultActions[0]", equalTo("aws:drop"))
            .body("UpdateToken", equalTo(token));
        call("DescribeFirewallPolicy", "{\"FirewallPolicyArn\":\"" + arn + "\"}").statusCode(200)
            .body("FirewallPolicy.StatelessDefaultActions[0]", equalTo("aws:pass"))
            .body("UpdateToken", equalTo(token));
        call("UpdateFirewallPolicy", update.replace(token, "stale-token"))
            .statusCode(400)
            .body("__type", equalTo("InvalidTokenException"));
    }

    @Test
    void deleteFirewall_returnsTheDeletedFirewallAndItsStatus() {
        String name = "DeletableFirewall";
        createFirewall(name, "", "subnet-11111111111111112");

        call("DeleteFirewall", "{\"FirewallArn\":\"" + firewallArn(name) + "\"}")
            .statusCode(200)
            .body("Firewall.FirewallArn", equalTo(firewallArn(name)))
            .body("Firewall.FirewallName", equalTo(name))
            .body("FirewallStatus.Status", equalTo("READY"));

        call("DescribeFirewall", "{\"FirewallArn\":\"" + firewallArn(name) + "\"}")
            .statusCode(400)
            .body("__type", equalTo("ResourceNotFoundException"));
    }

    @Test
    void describeRuleGroup_whenMissing_namesTheResourceKindInTheError() {
        call("DescribeRuleGroup", "{\"RuleGroupName\":\"no-such-rule-group\"}")
            .statusCode(400)
            .body("__type", equalTo("ResourceNotFoundException"))
            .body("message", equalTo(AWS_NOT_FOUND));
    }

    @Test
    void createRuleGroup_withUnmodelledType_isRejectedAndStoresNothing() {
        call("CreateRuleGroup", "{\"RuleGroupName\":\"bogus-type-rule-group\",\"Type\":\"FOO\","
                + "\"Capacity\":100,\"RuleGroup\":{\"RulesSource\":{\"RulesString\":\"pass ip any any\"}}}")
            .statusCode(400)
            .body("__type", equalTo("InvalidRequestException"));

        call("DescribeRuleGroup", "{\"RuleGroupName\":\"bogus-type-rule-group\"}")
            .statusCode(400)
            .body("__type", equalTo("ResourceNotFoundException"));
    }

    @Test
    void updateRuleGroup_withUnmodelledType_isRejected() {
        call("UpdateRuleGroup", "{\"RuleGroupName\":\"bogus-update-rule-group\",\"Type\":\"stateful\","
                + "\"Capacity\":100,\"RuleGroup\":{\"RulesSource\":{\"RulesString\":\"pass ip any any\"}}}")
            .statusCode(400)
            .body("__type", equalTo("InvalidRequestException"));
    }

    @Test
    void updateRuleGroup_whenReplacementIsRejected_keepsTheOriginal() {
        String tokenA = call("CreateRuleGroup", "{\"RuleGroupName\":\"atomic-keep-a\",\"Type\":\"STATEFUL\","
                + "\"Capacity\":100,\"RuleGroup\":{\"RulesSource\":{\"RulesString\":\"pass ip any any\"}}}")
            .statusCode(200)
            .extract().path("UpdateToken");
        call("CreateRuleGroup", "{\"RuleGroupName\":\"atomic-keep-b\",\"Type\":\"STATEFUL\","
                + "\"Capacity\":100,\"RuleGroup\":{\"RulesSource\":{\"RulesString\":\"drop ip any any\"}}}")
            .statusCode(200);

        String arnA = "arn:aws:network-firewall:us-east-1:723679240095:stateful-rulegroup/atomic-keep-a";

        call("UpdateRuleGroup", "{\"RuleGroupArn\":\"" + arnA + "\","
                + "\"RuleGroupName\":\"atomic-keep-b\",\"Type\":\"STATEFUL\",\"UpdateToken\":\"" + tokenA + "\","
                + "\"RuleGroup\":{\"RulesSource\":{\"RulesString\":\"drop tcp any any\"}}}")
            .statusCode(400)
            .body("__type", equalTo("InvalidRequestException"));

        call("DescribeRuleGroup", "{\"RuleGroupName\":\"atomic-keep-a\"}")
            .statusCode(200)
            .body("RuleGroup.RulesSource.RulesString", equalTo("pass ip any any"))
            .body("RuleGroupResponse.RuleGroupArn", equalTo(arnA));
    }

    @Test
    void updateRuleGroup_replacesTheStoredDefinitionAtomically() {
        String name = "atomic-replace-rule-group";
        String arn = "arn:aws:network-firewall:us-east-1:723679240095:stateful-rulegroup/" + name;
        String token = call("CreateRuleGroup", "{\"RuleGroupName\":\"" + name + "\",\"Type\":\"STATEFUL\","
                + "\"Capacity\":100,\"RuleGroup\":{\"RulesSource\":{\"RulesString\":\"pass ip any any\"}}}")
            .statusCode(200)
            .extract().path("UpdateToken");

        String newToken = call("UpdateRuleGroup", "{\"RuleGroupArn\":\"" + arn + "\","
                + "\"RuleGroupName\":\"" + name + "\",\"Type\":\"STATEFUL\",\"UpdateToken\":\"" + token + "\","
                + "\"RuleGroup\":{\"RulesSource\":{\"RulesString\":\"drop ip any any\"}}}")
            .statusCode(200)
            .body("UpdateToken", not(equalTo(token)))
            .extract().path("UpdateToken");

        call("DescribeRuleGroup", "{\"RuleGroupName\":\"" + name + "\"}")
            .statusCode(200)
            .body("RuleGroup.RulesSource.RulesString", equalTo("drop ip any any"))
            .body("RuleGroupResponse.Capacity", equalTo(100))
            .body("RuleGroupResponse.RuleGroupArn", equalTo(arn))
            .body("UpdateToken", equalTo(newToken));
    }

    @Test
    void updateRuleGroup_withAStaleOrMissingToken_isRejectedAndLeavesTheRuleGroupUntouched() {
        String name = "stale-token-rule-group";
        String arn = "arn:aws:network-firewall:us-east-1:723679240095:stateful-rulegroup/" + name;
        call("CreateRuleGroup", "{\"RuleGroupName\":\"" + name + "\",\"Type\":\"STATEFUL\","
                + "\"Capacity\":100,\"RuleGroup\":{\"RulesSource\":{\"RulesString\":\"pass ip any any\"}}}")
            .statusCode(200);

        call("UpdateRuleGroup", "{\"RuleGroupArn\":\"" + arn + "\","
                + "\"UpdateToken\":\"00000000-0000-0000-0000-000000000000\","
                + "\"RuleGroup\":{\"RulesSource\":{\"RulesString\":\"drop ip any any\"}}}")
            .statusCode(400)
            .body("__type", equalTo("InvalidTokenException"));

        call("UpdateRuleGroup", "{\"RuleGroupArn\":\"" + arn + "\","
                + "\"RuleGroup\":{\"RulesSource\":{\"RulesString\":\"drop ip any any\"}}}")
            .statusCode(400)
            .body("__type", equalTo("InvalidRequestException"));

        call("DescribeRuleGroup", "{\"RuleGroupArn\":\"" + arn + "\"}")
            .statusCode(200)
            .body("RuleGroup.RulesSource.RulesString", equalTo("pass ip any any"));
    }

    @Test
    void updateRuleGroup_changingTheType_isRejectedAndKeepsTheOriginal() {
        String name = "type-change-rule-group";
        String arn = "arn:aws:network-firewall:us-east-1:723679240095:stateful-rulegroup/" + name;
        String token = call("CreateRuleGroup", "{\"RuleGroupName\":\"" + name + "\",\"Type\":\"STATEFUL\","
                + "\"Capacity\":100,\"RuleGroup\":{\"RulesSource\":{\"RulesString\":\"pass ip any any\"}}}")
            .statusCode(200)
            .extract().path("UpdateToken");

        call("UpdateRuleGroup", "{\"RuleGroupArn\":\"" + arn + "\",\"Type\":\"STATELESS\","
                + "\"UpdateToken\":\"" + token + "\","
                + "\"RuleGroup\":{\"RulesSource\":{\"RulesString\":\"drop ip any any\"}}}")
            .statusCode(400)
            .body("__type", equalTo("InvalidRequestException"));

        call("DescribeRuleGroup", "{\"RuleGroupArn\":\"" + arn + "\"}")
            .statusCode(200)
            .body("RuleGroupResponse.Type", equalTo("STATEFUL"))
            .body("RuleGroup.RulesSource.RulesString", equalTo("pass ip any any"));
    }

    @Test
    void updateRuleGroup_withoutExactlyOneOfRuleGroupOrRules_isRejectedAndKeepsTheDefinition() {
        String name = "bodyless-update-rule-group";
        String arn = "arn:aws:network-firewall:us-east-1:723679240095:stateful-rulegroup/" + name;
        String token = call("CreateRuleGroup", "{\"RuleGroupName\":\"" + name + "\",\"Type\":\"STATEFUL\","
                + "\"Capacity\":100,\"RuleGroup\":{\"RulesSource\":{\"RulesString\":\"pass ip any any\"}}}")
            .statusCode(200)
            .extract().path("UpdateToken");

        call("UpdateRuleGroup", "{\"RuleGroupArn\":\"" + arn + "\",\"UpdateToken\":\"" + token + "\"}")
            .statusCode(400)
            .body("__type", equalTo("InvalidRequestException"));

        call("UpdateRuleGroup", "{\"RuleGroupArn\":\"" + arn + "\",\"UpdateToken\":\"" + token + "\","
                + "\"Rules\":\"drop ip any any\","
                + "\"RuleGroup\":{\"RulesSource\":{\"RulesString\":\"drop ip any any\"}}}")
            .statusCode(400)
            .body("__type", equalTo("InvalidRequestException"));

        call("DescribeRuleGroup", "{\"RuleGroupArn\":\"" + arn + "\"}")
            .statusCode(200)
            .body("RuleGroup.RulesSource.RulesString", equalTo("pass ip any any"))
            .body("UpdateToken", equalTo(token));
    }

    @Test
    void updateFirewallPolicy_whenReplacementIsRejected_keepsTheOriginal() {
        String arnA = "arn:aws:network-firewall:us-east-1:723679240095:firewall-policy/atomic-policy-a";
        String tokenA = call("CreateFirewallPolicy", "{\"FirewallPolicyName\":\"atomic-policy-a\","
                + "\"FirewallPolicy\":{\"StatelessDefaultActions\":[\"aws:pass\"],"
                + "\"StatelessFragmentDefaultActions\":[\"aws:pass\"]}}")
            .statusCode(200)
            .extract().path("UpdateToken");
        call("CreateFirewallPolicy", "{\"FirewallPolicyName\":\"atomic-policy-b\","
                + "\"FirewallPolicy\":{\"StatelessDefaultActions\":[\"aws:drop\"],"
                + "\"StatelessFragmentDefaultActions\":[\"aws:drop\"]}}")
            .statusCode(200);

        call("UpdateFirewallPolicy", "{\"FirewallPolicyArn\":\"" + arnA + "\","
                + "\"FirewallPolicyName\":\"atomic-policy-b\",\"UpdateToken\":\"" + tokenA + "\","
                + "\"FirewallPolicy\":{\"StatelessDefaultActions\":[\"aws:drop\"],"
                + "\"StatelessFragmentDefaultActions\":[\"aws:drop\"]}}")
            .statusCode(400)
            .body("__type", equalTo("InvalidRequestException"));

        call("DescribeFirewallPolicy", "{\"FirewallPolicyName\":\"atomic-policy-a\"}")
            .statusCode(200)
            .body("FirewallPolicy.StatelessDefaultActions[0]", equalTo("aws:pass"))
            .body("FirewallPolicyResponse.FirewallPolicyArn", equalTo(arnA));
    }

    @Test
    void updateFirewallPolicy_byArnAlone_replacesTheStoredDefinition() {
        String name = "arn-only-policy";
        String arn = "arn:aws:network-firewall:us-east-1:723679240095:firewall-policy/" + name;
        String token = call("CreateFirewallPolicy", "{\"FirewallPolicyName\":\"" + name + "\","
                + "\"Description\":\"original\",\"Tags\":[{\"Key\":\"team\",\"Value\":\"network\"}],"
                + "\"FirewallPolicy\":{\"StatelessDefaultActions\":[\"aws:pass\"],"
                + "\"StatelessFragmentDefaultActions\":[\"aws:pass\"]}}")
            .statusCode(200)
            .extract().path("UpdateToken");

        call("UpdateFirewallPolicy", "{\"FirewallPolicyArn\":\"" + arn + "\",\"UpdateToken\":\"" + token + "\","
                + "\"FirewallPolicy\":{\"StatelessDefaultActions\":[\"aws:drop\"],"
                + "\"StatelessFragmentDefaultActions\":[\"aws:drop\"]}}")
            .statusCode(200);

        call("DescribeFirewallPolicy", "{\"FirewallPolicyArn\":\"" + arn + "\"}")
            .statusCode(200)
            .body("FirewallPolicy.StatelessDefaultActions[0]", equalTo("aws:drop"))
            .body("FirewallPolicyResponse.FirewallPolicyName", equalTo(name))
            .body("FirewallPolicyResponse.Description", equalTo("original"))
            .body("FirewallPolicyResponse.Tags[0].Key", equalTo("team"));
    }

    @Test
    void updateFirewallPolicy_withAStaleToken_isRejectedAndLeavesThePolicyUntouched() {
        String name = "stale-token-policy";
        String arn = "arn:aws:network-firewall:us-east-1:723679240095:firewall-policy/" + name;
        call("CreateFirewallPolicy", "{\"FirewallPolicyName\":\"" + name + "\","
                + "\"FirewallPolicy\":{\"StatelessDefaultActions\":[\"aws:pass\"],"
                + "\"StatelessFragmentDefaultActions\":[\"aws:pass\"]}}")
            .statusCode(200);

        call("UpdateFirewallPolicy", "{\"FirewallPolicyArn\":\"" + arn + "\","
                + "\"UpdateToken\":\"00000000-0000-0000-0000-000000000000\","
                + "\"FirewallPolicy\":{\"StatelessDefaultActions\":[\"aws:drop\"],"
                + "\"StatelessFragmentDefaultActions\":[\"aws:drop\"]}}")
            .statusCode(400)
            .body("__type", equalTo("InvalidTokenException"));

        call("DescribeFirewallPolicy", "{\"FirewallPolicyArn\":\"" + arn + "\"}")
            .statusCode(200)
            .body("FirewallPolicy.StatelessDefaultActions[0]", equalTo("aws:pass"));
    }

    @Test
    void updateFirewallPolicy_withoutAPolicy_isRejectedAndKeepsTheDefinition() {
        String name = "bodyless-update-policy";
        String arn = "arn:aws:network-firewall:us-east-1:723679240095:firewall-policy/" + name;
        String token = call("CreateFirewallPolicy", "{\"FirewallPolicyName\":\"" + name + "\","
                + "\"FirewallPolicy\":{\"StatelessDefaultActions\":[\"aws:pass\"],"
                + "\"StatelessFragmentDefaultActions\":[\"aws:pass\"]}}")
            .statusCode(200)
            .extract().path("UpdateToken");

        call("UpdateFirewallPolicy", "{\"FirewallPolicyArn\":\"" + arn + "\",\"UpdateToken\":\"" + token + "\"}")
            .statusCode(400)
            .body("__type", equalTo("InvalidRequestException"));

        call("DescribeFirewallPolicy", "{\"FirewallPolicyArn\":\"" + arn + "\"}")
            .statusCode(200)
            .body("FirewallPolicy.StatelessDefaultActions[0]", equalTo("aws:pass"))
            .body("UpdateToken", equalTo(token));
    }

    @Test
    void updateRuleGroup_byArnAlone_keepsTheStoredNameTypeCapacityAndTags() {
        String name = "arn-only-rule-group";
        String arn = "arn:aws:network-firewall:us-east-1:723679240095:stateful-rulegroup/" + name;
        String token = call("CreateRuleGroup", "{\"RuleGroupName\":\"" + name + "\",\"Type\":\"STATEFUL\","
                + "\"Capacity\":100,\"Tags\":[{\"Key\":\"team\",\"Value\":\"network\"}],"
                + "\"RuleGroup\":{\"RulesSource\":{\"RulesString\":\"pass ip any any\"}}}")
            .statusCode(200)
            .extract().path("UpdateToken");

        call("UpdateRuleGroup", "{\"RuleGroupArn\":\"" + arn + "\",\"UpdateToken\":\"" + token + "\","
                + "\"RuleGroup\":{\"RulesSource\":{\"RulesString\":\"drop ip any any\"}}}")
            .statusCode(200);

        call("DescribeRuleGroup", "{\"RuleGroupArn\":\"" + arn + "\"}")
            .statusCode(200)
            .body("RuleGroup.RulesSource.RulesString", equalTo("drop ip any any"))
            .body("RuleGroupResponse.Capacity", equalTo(100))
            .body("RuleGroupResponse.Tags[0].Key", equalTo("team"))
            .body("RuleGroupResponse.RuleGroupName", equalTo(name))
            .body("RuleGroupResponse.Type", equalTo("STATEFUL"))
            .body("RuleGroupResponse.RuleGroupArn", equalTo(arn));
    }

    @Test
    void createRuleGroup_withStatefulDomainType_usesTheStatefulArnPrefix() {
        call("CreateRuleGroup", "{\"RuleGroupName\":\"domain-list-rule-group\",\"Type\":\"STATEFUL_DOMAIN\","
                + "\"Capacity\":100,\"RuleGroup\":{\"RulesSource\":{\"RulesString\":\"pass ip any any\"}}}")
            .statusCode(200)
            .body("RuleGroupResponse.RuleGroupArn", equalTo(
                    "arn:aws:network-firewall:us-east-1:723679240095:"
                            + "stateful-rulegroup/domain-list-rule-group"));
    }

    @Test
    void updateLoggingConfiguration_withUnmodelledLogTypeOrDestinationType_isRejected() {
        String name = "LoggingEnumFirewall";
        createFirewall(name, "", "subnet-11111111111111113");

        call("UpdateLoggingConfiguration", "{\"FirewallArn\":\"" + firewallArn(name) + "\","
                + "\"LoggingConfiguration\":{\"LogDestinationConfigs\":[{\"LogType\":\"AUDIT\","
                + "\"LogDestinationType\":\"S3\",\"LogDestination\":{\"bucketName\":\"b\"}}]}}")
            .statusCode(400)
            .body("__type", equalTo("InvalidRequestException"));

        call("UpdateLoggingConfiguration", "{\"FirewallArn\":\"" + firewallArn(name) + "\","
                + "\"LoggingConfiguration\":{\"LogDestinationConfigs\":[{\"LogType\":\"ALERT\","
                + "\"LogDestinationType\":\"s3\",\"LogDestination\":{\"bucketName\":\"b\"}}]}}")
            .statusCode(400)
            .body("__type", equalTo("InvalidRequestException"));

        call("DescribeLoggingConfiguration", "{\"FirewallArn\":\"" + firewallArn(name) + "\"}")
            .statusCode(200)
            .body("LoggingConfiguration.LogDestinationConfigs", empty());
    }

    @Test
    void updateLoggingConfiguration_withModelledEnumValues_isStored() {
        String name = "LoggingValidFirewall";
        createFirewall(name, "", "subnet-11111111111111114");

        call("UpdateLoggingConfiguration", "{\"FirewallArn\":\"" + firewallArn(name) + "\","
                + "\"LoggingConfiguration\":{\"LogDestinationConfigs\":[{\"LogType\":\"FLOW\","
                + "\"LogDestinationType\":\"CloudWatchLogs\","
                + "\"LogDestination\":{\"logGroup\":\"/aws/nfw\"}}]}}")
            .statusCode(200)
            .body("LoggingConfiguration.LogDestinationConfigs[0].LogDestinationType",
                    equalTo("CloudWatchLogs"));
    }

    @Test
    void updateFirewallDescription_whenNeverSet_omitsTheFieldFromTheResponse() {
        String name = "NoDescriptionFirewall";
        createFirewall(name, "", "subnet-11111111111111115");

        call("UpdateFirewallDescription", "{\"FirewallArn\":\"" + firewallArn(name) + "\"}")
            .statusCode(200)
            .body("FirewallArn", equalTo(firewallArn(name)))
            .body("FirewallName", equalTo(name))
            .body("UpdateToken", not(emptyOrNullString()))
            .body("$", not(hasKey("Description")));
    }

    @Test
    void updateFirewallAnalysisSettings_whenNeverSet_omitsTheFieldFromTheResponse() {
        String name = "NoAnalysisSettingsFirewall";
        createFirewall(name, "", "subnet-11111111111111116");

        call("UpdateFirewallAnalysisSettings", "{\"FirewallArn\":\"" + firewallArn(name) + "\"}")
            .statusCode(200)
            .body("FirewallArn", equalTo(firewallArn(name)))
            .body("FirewallName", equalTo(name))
            .body("UpdateToken", not(emptyOrNullString()))
            .body("$", not(hasKey("EnabledAnalysisTypes")));
    }

    @Test
    void updateFirewallDescription_whenProvided_storesAndEchoesTheValue() {
        String name = "DescribedFirewall";
        createFirewall(name, "", "subnet-11111111111111117");

        call("UpdateFirewallDescription", "{\"FirewallArn\":\"" + firewallArn(name) + "\","
                + "\"Description\":\"managed by the accelerator\"}")
            .statusCode(200)
            .body("Description", equalTo("managed by the accelerator"));

        call("DescribeFirewall", "{\"FirewallArn\":\"" + firewallArn(name) + "\"}")
            .statusCode(200)
            .body("Firewall.Description", equalTo("managed by the accelerator"));
    }

    @Test
    void associateFirewallPolicy_withPolicyChangeProtection_isRejected() {
        String name = "PolicyProtectedFirewall";
        String initialPolicyArn = "arn:aws:network-firewall:us-east-1:723679240095:"
                + "firewall-policy/" + name + "-policy";
        createFirewall(name, "\"FirewallPolicyChangeProtection\":true,", "subnet-11111111111111118");

        call("CreateFirewallPolicy", "{\"FirewallPolicyName\":\"" + name + "-replacement\","
                + "\"FirewallPolicy\":{\"StatelessDefaultActions\":[\"aws:pass\"],"
                + "\"StatelessFragmentDefaultActions\":[\"aws:pass\"]}}")
            .statusCode(200);

        call("AssociateFirewallPolicy", "{\"FirewallArn\":\"" + firewallArn(name) + "\","
                + "\"FirewallPolicyArn\":\"arn:aws:network-firewall:us-east-1:723679240095:"
                + "firewall-policy/" + name + "-replacement\"}")
            .statusCode(400)
            .body("__type", equalTo("InvalidOperationException"));

        call("DescribeFirewall", "{\"FirewallArn\":\"" + firewallArn(name) + "\"}")
            .statusCode(200)
            .body("Firewall.FirewallPolicyArn", equalTo(initialPolicyArn));
    }

    @Test
    void updateFirewallDescription_omittingDescription_clearsTheStoredValue() {
        String name = "ClearDescriptionFirewall";
        createFirewall(name, "", "subnet-11111111111111119");

        call("UpdateFirewallDescription", "{\"FirewallArn\":\"" + firewallArn(name) + "\","
                + "\"Description\":\"initial description\"}")
            .statusCode(200)
            .body("Description", equalTo("initial description"));

        call("UpdateFirewallDescription", "{\"FirewallArn\":\"" + firewallArn(name) + "\"}")
            .statusCode(200)
            .body("$", not(hasKey("Description")));

        call("DescribeFirewall", "{\"FirewallArn\":\"" + firewallArn(name) + "\"}")
            .statusCode(200)
            .body("Firewall.Description", nullValue());
    }

    @Test
    void updateFirewallAnalysisSettings_omittingTypes_preservesTheStoredValue() {
        // Deliberate asymmetry with Description: botocore documents omission as removal for
        // UpdateFirewallDescription only. EnabledAnalysisTypes carries no such statement, so
        // the stored value is preserved rather than inferring AWS behaviour the model omits.
        String name = "PreserveAnalysisFirewall";
        createFirewall(name, "", "subnet-1111111111111111a");

        call("UpdateFirewallAnalysisSettings", "{\"FirewallArn\":\"" + firewallArn(name) + "\","
                + "\"EnabledAnalysisTypes\":[\"TLS_SNI\"]}")
            .statusCode(200)
            .body("EnabledAnalysisTypes", contains("TLS_SNI"));

        call("UpdateFirewallAnalysisSettings", "{\"FirewallArn\":\"" + firewallArn(name) + "\"}")
            .statusCode(200)
            .body("EnabledAnalysisTypes", contains("TLS_SNI"));
    }

    @Test
    void describeFirewall_exposesTheCurrentUpdateTokenAtTheTopLevel() {
        String name = "TokenExposedFirewall";
        createFirewall(name, "", "subnet-11111111111111123");

        call("DescribeFirewall", "{\"FirewallArn\":\"" + firewallArn(name) + "\"}")
            .statusCode(200)
            .body("UpdateToken", not(emptyOrNullString()))
            .body("Firewall", not(hasKey("UpdateToken")));
    }

    @Test
    void updateFirewallDescription_withTheCurrentToken_succeedsAndRotatesTheToken() {
        String name = "CurrentTokenFirewall";
        createFirewall(name, "", "subnet-11111111111111124");
        String currentToken = currentUpdateToken(name);

        String newToken = call("UpdateFirewallDescription", "{\"FirewallArn\":\"" + firewallArn(name) + "\","
                + "\"UpdateToken\":\"" + currentToken + "\",\"Description\":\"checked in\"}")
            .statusCode(200)
            .body("Description", equalTo("checked in"))
            .body("UpdateToken", not(equalTo(currentToken)))
            .extract().path("UpdateToken");

        call("DescribeFirewall", "{\"FirewallArn\":\"" + firewallArn(name) + "\"}")
            .statusCode(200)
            .body("UpdateToken", equalTo(newToken));
    }

    @Test
    void updateFirewallDescription_withAStaleToken_isRejectedAndLeavesTheFirewallUntouched() {
        String name = "StaleTokenFirewall";
        createFirewall(name, "", "subnet-11111111111111125");

        call("UpdateFirewallDescription", "{\"FirewallArn\":\"" + firewallArn(name) + "\","
                + "\"UpdateToken\":\"00000000-0000-0000-0000-000000000000\","
                + "\"Description\":\"should not stick\"}")
            .statusCode(400)
            .body("__type", equalTo("InvalidTokenException"));

        call("DescribeFirewall", "{\"FirewallArn\":\"" + firewallArn(name) + "\"}")
            .statusCode(200)
            .body("Firewall.Description", nullValue());
    }

    @Test
    void updateFirewallDescription_withoutAToken_appliesUnconditionally() {
        String name = "UnconditionalUpdateFirewall";
        createFirewall(name, "", "subnet-11111111111111126");

        call("UpdateFirewallDescription", "{\"FirewallArn\":\"" + firewallArn(name) + "\","
                + "\"Description\":\"no token needed\"}")
            .statusCode(200)
            .body("Description", equalTo("no token needed"));
    }

    @Test
    void associateSubnets_withAStaleToken_isRejectedAndLeavesTheMappingsUntouched() {
        String name = "StaleTokenAssociateFirewall";
        createFirewall(name, "", "subnet-11111111111111127");

        call("AssociateSubnets", "{\"FirewallArn\":\"" + firewallArn(name) + "\","
                + "\"UpdateToken\":\"00000000-0000-0000-0000-000000000000\","
                + "\"SubnetMappings\":[{\"SubnetId\":\"subnet-11111111111111128\"}]}")
            .statusCode(400)
            .body("__type", equalTo("InvalidTokenException"));

        call("DescribeFirewall", "{\"FirewallArn\":\"" + firewallArn(name) + "\"}")
            .statusCode(200)
            .body("Firewall.SubnetMappings", hasSize(1));
    }

    @Test
    void associateSubnets_withTheCurrentToken_succeedsAndReturnsANewToken() {
        String name = "CurrentTokenAssociateFirewall";
        createFirewall(name, "", "subnet-11111111111111129");
        String currentToken = currentUpdateToken(name);

        call("AssociateSubnets", "{\"FirewallArn\":\"" + firewallArn(name) + "\","
                + "\"UpdateToken\":\"" + currentToken + "\","
                + "\"SubnetMappings\":[{\"SubnetId\":\"subnet-1111111111111112a\"}]}")
            .statusCode(200)
            .body("UpdateToken", not(equalTo(currentToken)));
    }

    @Test
    void associateFirewallPolicy_withAStaleToken_isRejectedAndLeavesThePolicyUntouched() {
        String name = "StaleTokenPolicyFirewall";
        String initialPolicyArn = "arn:aws:network-firewall:us-east-1:723679240095:"
                + "firewall-policy/" + name + "-policy";
        createFirewall(name, "", "subnet-1111111111111112b");

        call("CreateFirewallPolicy", "{\"FirewallPolicyName\":\"" + name + "-new-policy\","
                + "\"FirewallPolicy\":{\"StatelessDefaultActions\":[\"aws:pass\"],"
                + "\"StatelessFragmentDefaultActions\":[\"aws:pass\"]}}")
            .statusCode(200);

        call("AssociateFirewallPolicy", "{\"FirewallArn\":\"" + firewallArn(name) + "\","
                + "\"UpdateToken\":\"00000000-0000-0000-0000-000000000000\","
                + "\"FirewallPolicyArn\":\"arn:aws:network-firewall:us-east-1:723679240095:"
                + "firewall-policy/" + name + "-new-policy\"}")
            .statusCode(400)
            .body("__type", equalTo("InvalidTokenException"));

        call("DescribeFirewall", "{\"FirewallArn\":\"" + firewallArn(name) + "\"}")
            .statusCode(200)
            .body("Firewall.FirewallPolicyArn", equalTo(initialPolicyArn));
    }

    @Test
    void associateFirewallPolicy_returnsTheRotatedUpdateToken() {
        String name = "PolicyResponseTokenFirewall";
        createFirewall(name, "", "subnet-1111111111111112c");

        call("CreateFirewallPolicy", "{\"FirewallPolicyName\":\"" + name + "-new-policy\","
                + "\"FirewallPolicy\":{\"StatelessDefaultActions\":[\"aws:pass\"],"
                + "\"StatelessFragmentDefaultActions\":[\"aws:pass\"]}}")
            .statusCode(200);

        call("AssociateFirewallPolicy", "{\"FirewallArn\":\"" + firewallArn(name) + "\","
                + "\"FirewallPolicyArn\":\"arn:aws:network-firewall:us-east-1:723679240095:"
                + "firewall-policy/" + name + "-new-policy\"}")
            .statusCode(200)
            .body("UpdateToken", not(emptyOrNullString()));
    }

    private static String currentUpdateToken(String firewallName) {
        return call("DescribeFirewall", "{\"FirewallArn\":\"" + firewallArn(firewallName) + "\"}")
            .statusCode(200)
            .extract().path("UpdateToken");
    }

    private static String createRuleGroupArn(String name) {
        call("CreateRuleGroup", "{\"RuleGroupName\":\"" + name + "\",\"Type\":\"STATEFUL\","
                + "\"Capacity\":100,\"RuleGroup\":{\"RulesSource\":{\"RulesString\":\"pass ip any any\"}}}")
            .statusCode(200);
        return "arn:aws:network-firewall:us-east-1:723679240095:stateful-rulegroup/" + name;
    }

    private static String firewallArn(String name) {
        return "arn:aws:network-firewall:us-east-1:723679240095:firewall/" + name;
    }

    @Test
    void tagResource_onRuleGroup_isVisibleToListAndDescribe_andUntagRemovesIt() {
        String name = "tagged-rule-group";
        String arn = "arn:aws:network-firewall:us-east-1:723679240095:stateful-rulegroup/" + name;
        call("CreateRuleGroup", "{\"RuleGroupName\":\"" + name + "\",\"Type\":\"STATEFUL\","
                + "\"Capacity\":100,\"Tags\":[{\"Key\":\"a\",\"Value\":\"1\"}],"
                + "\"RuleGroup\":{\"RulesSource\":{\"RulesString\":\"pass ip any any\"}}}")
            .statusCode(200);

        call("TagResource", "{\"ResourceArn\":\"" + arn + "\",\"Tags\":["
                + "{\"Key\":\"a\",\"Value\":\"2\"},{\"Key\":\"b\",\"Value\":\"3\"}]}")
            .statusCode(200);
        call("ListTagsForResource", "{\"ResourceArn\":\"" + arn + "\"}")
            .statusCode(200)
            .body("Tags.size()", equalTo(2))
            .body("Tags.find { it.Key == 'a' }.Value", equalTo("2"))
            .body("Tags.find { it.Key == 'b' }.Value", equalTo("3"));
        call("DescribeRuleGroup", "{\"RuleGroupArn\":\"" + arn + "\"}")
            .body("RuleGroupResponse.Tags.size()", equalTo(2));

        call("UntagResource", "{\"ResourceArn\":\"" + arn + "\",\"TagKeys\":[\"a\"]}")
            .statusCode(200);
        call("ListTagsForResource", "{\"ResourceArn\":\"" + arn + "\"}")
            .statusCode(200)
            .body("Tags.size()", equalTo(1))
            .body("Tags[0].Key", equalTo("b"));
    }

    @Test
    void listTagsResources_withMaxResults_pagesThenResumesOnTheToken() {
        String arn = ruleGroupWithTags("paged-tags-rg", 5);
        JsonPath first = tagPage(arn, 2, null);
        JsonPath second = tagPage(arn, 2, first.getString("NextToken"));
        JsonPath third = tagPage(arn, 2, second.getString("NextToken"));

        assertAll(
            () -> assertEquals(List.of("k0", "k1"), first.getList("Tags.Key", String.class)),
            () -> assertEquals(List.of("k2", "k3"), second.getList("Tags.Key", String.class)),
            () -> assertEquals(List.of("k4"), third.getList("Tags.Key", String.class)),
            () -> assertTrue(first.getMap("$").containsKey("NextToken")),
            () -> assertTrue(second.getMap("$").containsKey("NextToken")),
            () -> assertFalse(third.getMap("$").containsKey("NextToken")));
    }

    @Test
    void listTagsResources_withoutMaxResultsOrWithZeroAnswersEveryTagOnOnePage() {
        String arn = ruleGroupWithTags("unpaged-tags-rg", 5);
        JsonPath omitted = tagPage(arn, null, null);
        JsonPath zero = tagPage(arn, 0, null);

        assertAll(
            () -> assertEquals(5, omitted.getList("Tags").size()),
            () -> assertEquals(5, zero.getList("Tags").size()),
            () -> assertFalse(omitted.getMap("$").containsKey("NextToken")),
            () -> assertFalse(zero.getMap("$").containsKey("NextToken")));
    }

    @Test
    void listTagsResources_withMaxResultsOutsideTheModeledRange_isAValidationError() {
        String arn = ruleGroupWithTags("tag-page-size-rg", 5);
        call("ListTagsForResource", "{\"ResourceArn\":\"" + arn + "\",\"MaxResults\":101}")
            .statusCode(400)
            .body("__type", equalTo("com.amazon.coral.validate#ValidationException"))
            .body("message", equalTo("1 validation error detected: Value at 'maxResults' failed to "
                    + "satisfy constraint: Member must have value less than or equal to 100"));
        call("ListTagsForResource", "{\"ResourceArn\":\"" + arn + "\",\"MaxResults\":-1}")
            .statusCode(400)
            .body("__type", equalTo("com.amazon.coral.validate#ValidationException"))
            .body("message", equalTo("1 validation error detected: Value at 'maxResults' failed to "
                    + "satisfy constraint: Member must have value greater than or equal to 0"));
        call("ListTagsForResource", "{\"ResourceArn\":\"" + arn + "\",\"MaxResults\":100}")
            .statusCode(200).body("Tags.size()", equalTo(5));
    }

    @Test
    void listTagsResources_withMaxResultsOutsideTheModeledRangeOnAnUnknownArn_isStillAValidationError() {
        // AWS validates the request before the operation runs, so the page size is refused even for an
        // ARN whose tags the service could never find.
        call("ListTagsForResource", "{\"ResourceArn\":\"arn:aws:network-firewall:us-east-1:"
                + "723679240095:stateful-rulegroup/no-such-rg\",\"MaxResults\":101}")
            .statusCode(400)
            .body("__type", equalTo("com.amazon.coral.validate#ValidationException"));
        call("ListTagsForResource", "{\"ResourceArn\":\"arn:aws:network-firewall:us-east-1:"
                + "723679240095:stateful-rulegroup/no-such-rg\"}")
            .statusCode(400).body("__type", equalTo("ResourceNotFoundException"));
    }

    @Test
    void listTagsResources_withAnotherListingsToken_isRefused() {
        String arn = ruleGroupWithTags("tag-token-rg", 5);
        String other = ruleGroupWithTags("tag-token-other-rg", 5);
        String token = tagPage(arn, 2, null).getString("NextToken");

        call("ListTagsForResource", "{\"ResourceArn\":\"" + other + "\",\"MaxResults\":2,"
                + "\"NextToken\":\"" + token + "\"}")
            .statusCode(400).body("__type", equalTo("InvalidRequestException"));
        // AWS's PaginationToken alphabet excludes the '-' and '_' this listing's base64url cursors use,
        // so the shape only carries its lengths and a well-sized junk token reaches the pager.
        call("ListTagsForResource", "{\"ResourceArn\":\"" + arn + "\",\"MaxResults\":2,"
                + "\"NextToken\":\"not-a-token\"}")
            .statusCode(400).body("__type", equalTo("InvalidRequestException"));
        call("ListTagsForResource", "{\"ResourceArn\":\"" + arn + "\"}")
            .statusCode(200).body("Tags.size()", equalTo(5));
    }

    @Test
    void listTagsResources_withARepeatedTagKey_pagesEveryEntry() {
        String name = "repeated-key-tags-rg";
        call("CreateRuleGroup", "{\"RuleGroupName\":\"" + name + "\",\"Type\":\"STATEFUL\","
                + "\"Capacity\":100,\"RuleGroup\":{\"RulesSource\":{\"RulesString\":\"pass ip any any\"}},"
                + "\"Tags\":[{\"Key\":\"k0\",\"Value\":\"first\"},{\"Key\":\"k0\",\"Value\":\"second\"},"
                + "{\"Key\":\"k1\",\"Value\":\"third\"}]}")
            .statusCode(200);
        String arn = "arn:aws:network-firewall:us-east-1:723679240095:stateful-rulegroup/" + name;
        JsonPath first = tagPage(arn, 1, null);
        JsonPath second = tagPage(arn, 1, first.getString("NextToken"));
        JsonPath third = tagPage(arn, 1, second.getString("NextToken"));

        assertAll(
            () -> assertEquals(List.of("k0", "k0", "k1"),
                    List.of(first.getString("Tags[0].Key"), second.getString("Tags[0].Key"),
                            third.getString("Tags[0].Key"))),
            () -> assertEquals(List.of("first", "second", "third"),
                    List.of(first.getString("Tags[0].Value"), second.getString("Tags[0].Value"),
                            third.getString("Tags[0].Value"))),
            () -> assertTrue(first.getMap("$").containsKey("NextToken")),
            () -> assertTrue(second.getMap("$").containsKey("NextToken")),
            () -> assertFalse(third.getMap("$").containsKey("NextToken")));
    }

    @Test
    void listTagsResources_withAnEmptyOrOverlongToken_isAValidationError() {
        String arn = ruleGroupWithTags("tag-token-length-rg", 5);
        call("ListTagsForResource", "{\"ResourceArn\":\"" + arn + "\",\"NextToken\":\"\"}")
            .statusCode(400)
            .body("__type", equalTo("com.amazon.coral.validate#ValidationException"))
            .body("message", equalTo("1 validation error detected: Value at 'nextToken' failed to "
                    + "satisfy constraint: Member must have length greater than or equal to 1"));
        call("ListTagsForResource", "{\"ResourceArn\":\"" + arn + "\",\"NextToken\":\""
                + "t".repeat(4097) + "\"}")
            .statusCode(400)
            .body("__type", equalTo("com.amazon.coral.validate#ValidationException"))
            .body("message", equalTo("1 validation error detected: Value at 'nextToken' failed to "
                    + "satisfy constraint: Member must have length less than or equal to 4096"));
        // A token inside the modeled lengths but not one this listing minted is the operation's own
        // refusal, which is the code this action documents for an unsupported value.
        call("ListTagsForResource", "{\"ResourceArn\":\"" + arn + "\",\"NextToken\":\""
                + "t".repeat(4096) + "\"}")
            .statusCode(400).body("__type", equalTo("InvalidRequestException"));
        call("ListTagsForResource", "{\"ResourceArn\":\"" + arn + "\"}")
            .statusCode(200).body("Tags.size()", equalTo(5));
    }

    private static String ruleGroupWithTags(String name, int tagCount) {
        String arn = createRuleGroupArn(name);
        call("TagResource", "{\"ResourceArn\":\"" + arn + "\",\"Tags\":" + manyTags(tagCount) + "}")
            .statusCode(200);
        return arn;
    }

    private static JsonPath tagPage(String arn, Integer maxResults, String token) {
        String body = "{\"ResourceArn\":\"" + arn + "\""
                + (maxResults == null ? "" : ",\"MaxResults\":" + maxResults)
                + (token == null ? "" : ",\"NextToken\":\"" + token + "\"") + "}";
        return call("ListTagsForResource", body).statusCode(200).extract().jsonPath();
    }

    @Test
    void tagResource_onPolicyAndFirewall_updatesWhatDescribeReturns() {
        String policyArn = "arn:aws:network-firewall:us-east-1:723679240095:firewall-policy/tag-policy";
        call("CreateFirewallPolicy", "{\"FirewallPolicyName\":\"tag-policy\","
                + "\"FirewallPolicy\":{\"StatelessDefaultActions\":[\"aws:pass\"],"
                + "\"StatelessFragmentDefaultActions\":[\"aws:pass\"]}}").statusCode(200);
        call("TagResource", "{\"ResourceArn\":\"" + policyArn + "\",\"Tags\":[{\"Key\":\"k\",\"Value\":\"v\"}]}")
            .statusCode(200);
        call("DescribeFirewallPolicy", "{\"FirewallPolicyArn\":\"" + policyArn + "\"}")
            .body("FirewallPolicyResponse.Tags[0].Key", equalTo("k"));

        String fwArn = "arn:aws:network-firewall:us-east-1:723679240095:firewall/tag-fw";
        call("CreateFirewall", "{\"FirewallName\":\"tag-fw\",\"FirewallPolicyArn\":\"" + policyArn + "\","
                + "\"VpcId\":\"vpc-0123456789abcdef0\","
                + "\"SubnetMappings\":[{\"SubnetId\":\"subnet-def00000000000002\"}]}").statusCode(200);
        call("TagResource", "{\"ResourceArn\":\"" + fwArn + "\",\"Tags\":[{\"Key\":\"k\",\"Value\":\"v\"}]}")
            .statusCode(200);
        call("DescribeFirewall", "{\"FirewallArn\":\"" + fwArn + "\"}")
            .body("Firewall.Tags[0].Value", equalTo("v"));
        call("UntagResource", "{\"ResourceArn\":\"" + fwArn + "\",\"TagKeys\":[\"k\"]}").statusCode(200);
        call("ListTagsForResource", "{\"ResourceArn\":\"" + fwArn + "\"}")
            .body("Tags.size()", equalTo(0));
    }

    @Test
    void tagOperations_onUnknownArn_returnResourceNotFound() {
        String arn = "arn:aws:network-firewall:us-east-1:723679240095:firewall/nope";
        call("TagResource", "{\"ResourceArn\":\"" + arn + "\",\"Tags\":[{\"Key\":\"k\",\"Value\":\"v\"}]}")
            .statusCode(400).body("__type", equalTo("ResourceNotFoundException"))
            .body("message", equalTo(AWS_NOT_FOUND));
        call("UntagResource", "{\"ResourceArn\":\"" + arn + "\",\"TagKeys\":[\"k\"]}")
            .statusCode(400).body("__type", equalTo("ResourceNotFoundException"))
            .body("message", equalTo(AWS_NOT_FOUND));
        call("ListTagsForResource", "{\"ResourceArn\":\"" + arn + "\"}")
            .statusCode(400).body("__type", equalTo("ResourceNotFoundException"))
            .body("message", equalTo(AWS_NOT_FOUND));
    }

    @Test
    void createWithMalformedTags_isRefusedAndCreatesNothing() {
        String bad = "\"Tags\":[{\"Key\":\"\",\"Value\":\"v\"}]";
        String lineBreak = "\"Tags\":[{\"Key\":\"k\",\"Value\":\"a\\nb\"}]";
        for (String tags : new String[] {bad, lineBreak}) {
            call("CreateRuleGroup", "{\"RuleGroupName\":\"badtag-rg\",\"Type\":\"STATEFUL\",\"Capacity\":100," + tags
                    + ",\"RuleGroup\":{\"RulesSource\":{\"RulesString\":\"pass ip any any\"}}}")
                .statusCode(400).body("__type", equalTo("InvalidRequestException"));
            call("CreateFirewallPolicy", "{\"FirewallPolicyName\":\"badtag-fp\"," + tags + ",\"FirewallPolicy\":{}}")
                .statusCode(400).body("__type", equalTo("InvalidRequestException"));
            call("CreateFirewall", "{\"FirewallName\":\"badtag-fw\"," + tags + "}")
                .statusCode(400).body("__type", equalTo("InvalidRequestException"));
        }
        call("DescribeRuleGroup", "{\"RuleGroupName\":\"badtag-rg\",\"Type\":\"STATEFUL\"}")
            .statusCode(400).body("__type", equalTo("ResourceNotFoundException"));
        call("DescribeFirewallPolicy", "{\"FirewallPolicyName\":\"badtag-fp\"}")
            .statusCode(400).body("__type", equalTo("ResourceNotFoundException"));
        call("DescribeFirewall", "{\"FirewallName\":\"badtag-fw\"}")
            .statusCode(400).body("__type", equalTo("ResourceNotFoundException"));
    }

    @Test
    void createWithNullTags_isTreatedAsNoTags_andTagResourceRefusesALineBreak() {
        String arn = call("CreateFirewallPolicy", "{\"FirewallPolicyName\":\"nulltags-fp\",\"Tags\":null,\"FirewallPolicy\":{}}")
            .statusCode(200).extract().path("FirewallPolicyResponse.FirewallPolicyArn");
        call("TagResource", "{\"ResourceArn\":\"" + arn + "\",\"Tags\":[{\"Key\":\"k\",\"Value\":\"a\\nb\"}]}")
            .statusCode(400).body("__type", equalTo("InvalidRequestException"));
        call("TagResource", "{\"ResourceArn\":\"" + arn + "\",\"Tags\":[{\"Key\":\"k\",\"Value\":\"v\"}]}")
            .statusCode(200);
        call("ListTagsForResource", "{\"ResourceArn\":\"" + arn + "\"}")
            .statusCode(200).body("Tags.Key", hasItem("k"));
        call("DeleteFirewallPolicy", "{\"FirewallPolicyName\":\"nulltags-fp\"}").statusCode(200);
    }

    @Test
    void tagOperations_onArnOfUntaggableKind_areInvalidRequests() {
        String arn = "arn:aws:network-firewall:us-east-1:723679240095:widget/nope";
        call("TagResource", "{\"ResourceArn\":\"" + arn + "\",\"Tags\":[{\"Key\":\"k\",\"Value\":\"v\"}]}")
            .statusCode(400).body("__type", equalTo("InvalidRequestException"));
        call("UntagResource", "{\"ResourceArn\":\"" + arn + "\",\"TagKeys\":[\"k\"]}")
            .statusCode(400).body("__type", equalTo("InvalidRequestException"));
        call("ListTagsForResource", "{\"ResourceArn\":\"" + arn + "\"}")
            .statusCode(400).body("__type", equalTo("InvalidRequestException"));
    }

    @Test
    void describeAndDeleteFirewallPolicy_whenMissing_useTheAwsMessage() {
        call("DescribeFirewallPolicy", "{\"FirewallPolicyName\":\"no-such-policy\"}")
            .statusCode(400).body("message", equalTo(AWS_NOT_FOUND));
        call("DeleteFirewall", "{\"FirewallName\":\"no-such-firewall\"}")
            .statusCode(400).body("message", equalTo(AWS_NOT_FOUND));
    }

    @Test
    void tagResource_pastFiftyTags_isRefusedAndLeavesTagsUnchanged() {
        String arn = createRuleGroupArn("tag-limit-rg");
        StringBuilder tags = new StringBuilder();
        for (int i = 0; i < 51; i++) {
            tags.append(i == 0 ? "" : ",").append("{\"Key\":\"k").append(i).append("\",\"Value\":\"v\"}");
        }
        call("TagResource", "{\"ResourceArn\":\"" + arn + "\",\"Tags\":[" + tags + "]}")
            .statusCode(400).body("__type", equalTo("InvalidRequestException"));
        call("ListTagsForResource", "{\"ResourceArn\":\"" + arn + "\"}")
            .statusCode(200).body("Tags.size()", equalTo(0));
    }

    @Test
    void create_withMoreThanFiftyTags_isRefusedAndFiftyIsAccepted() {
        String[][] creates = {
            {"CreateRuleGroup", "\"RuleGroupName\":\"create-limit-rg\",\"Type\":\"STATEFUL\",\"Capacity\":100,"
                + "\"RuleGroup\":{\"RulesSource\":{\"RulesString\":\"pass ip any any\"}}"},
            {"CreateFirewallPolicy", "\"FirewallPolicyName\":\"create-limit-policy\","
                + "\"FirewallPolicy\":{\"StatelessDefaultActions\":[\"aws:pass\"],"
                + "\"StatelessFragmentDefaultActions\":[\"aws:pass\"]}"}};
        for (String[] create : creates) {
            call(create[0], "{" + create[1] + ",\"Tags\":" + manyTags(51) + "}")
                .statusCode(400).body("__type", equalTo("InvalidRequestException"));
            call(create[0], "{" + create[1] + ",\"Tags\":" + manyTags(50) + "}").statusCode(200);
        }
    }

    @Test
    void tagOperations_withMalformedTagsOrKeys_areRefusedAndLeaveTagsUnchanged() {
        String arn = createRuleGroupArn("tag-shape-rg");
        String[] badTags = {
            "[{\"Key\":\"k\",\"Value\":{}}]", "[{\"Key\":{},\"Value\":\"v\"}]",
            "[{\"Key\":\"k\"}]", "[]", manyTags(201)};
        for (String tags : badTags) {
            call("TagResource", "{\"ResourceArn\":\"" + arn + "\",\"Tags\":" + tags + "}")
                .statusCode(400).body("__type", equalTo("InvalidRequestException"));
        }
        call("TagResource", "{\"ResourceArn\":\"" + arn + "\",\"Tags\":[{\"Key\":\"k\",\"Value\":\"\"}]}")
            .statusCode(200);
        String[] badKeys = {"[]", "[{}]", "[\"\"]", "[\"" + "x".repeat(129) + "\"]"};
        for (String keys : badKeys) {
            call("UntagResource", "{\"ResourceArn\":\"" + arn + "\",\"TagKeys\":" + keys + "}")
                .statusCode(400).body("__type", equalTo("InvalidRequestException"));
        }
        call("ListTagsForResource", "{\"ResourceArn\":\"" + arn + "\"}")
            .statusCode(200).body("Tags.size()", equalTo(1)).body("Tags[0].Value", equalTo(""));
    }

    private static String manyTags(int n) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < n; i++) {
            sb.append(i == 0 ? "" : ",").append("{\"Key\":\"k").append(i).append("\",\"Value\":\"v\"}");
        }
        return sb.append(']').toString();
    }

    @Test
    void tagOperations_withoutResourceArn_areInvalidRequests() {
        call("TagResource", "{\"Tags\":[{\"Key\":\"k\",\"Value\":\"v\"}]}")
            .statusCode(400).body("__type", equalTo("InvalidRequestException"));
        call("UntagResource", "{\"TagKeys\":[\"k\"]}")
            .statusCode(400).body("__type", equalTo("InvalidRequestException"));
        call("ListTagsForResource", "{}")
            .statusCode(400).body("__type", equalTo("InvalidRequestException"));
    }

    private static ValidatableResponse call(String action, String body) {
        return given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", TARGET_PREFIX + action)
            .header("Authorization", AUTH_HEADER)
            .body(body)
        .when()
            .post("/")
        .then();
    }

    private static void createFirewall(String name, String extraFields, String... subnetIds) {
        StringBuilder mappings = new StringBuilder();
        for (String subnetId : subnetIds) {
            if (!mappings.isEmpty()) {
                mappings.append(',');
            }
            mappings.append("{\"SubnetId\":\"").append(subnetId).append("\"}");
        }
        call("CreateFirewall", "{\"FirewallName\":\"" + name + "\","
                + "\"FirewallPolicyArn\":\"arn:aws:network-firewall:us-east-1:723679240095:"
                + "firewall-policy/" + name + "-policy\","
                + "\"VpcId\":\"vpc-0123456789abcdef0\","
                + "\"DeleteProtection\":false,\"SubnetChangeProtection\":false,"
                + "\"FirewallPolicyChangeProtection\":false,"
                + extraFields
                + "\"SubnetMappings\":[" + mappings + "]}")
            .statusCode(200);
    }
}
