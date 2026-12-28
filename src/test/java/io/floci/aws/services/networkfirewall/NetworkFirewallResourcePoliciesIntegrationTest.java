package io.floci.aws.services.networkfirewall;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Resource policies, metadata, rule summaries and a firewall's encryption, over HTTP. */
@QuarkusTest
class NetworkFirewallResourcePoliciesIntegrationTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String ACCOUNT = "723679240095";
    private static final String ARN = "arn:aws:network-firewall:us-east-1:" + ACCOUNT + ":";
    private static final String RULES = """
            # alert tcp any any -> any any (msg:"commented"; sid:9;)
            alert http any any -> any any (msg:"a; quoted\\; semicolon"; metadata:severity Low, group x; sid:1;)
            drop tcp any any -> any any (sid:2; rev:1;)
            """;

    private String name;
    private String group;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void create() {
        name = "nfw-" + UUID.randomUUID();
        group = ARN + "stateful-rulegroup/" + name;
        call("CreateRuleGroup", Map.of("RuleGroupName", name, "Type", "STATEFUL", "Capacity", 20,
                "Description", "rules", "Rules", RULES)).statusCode(200);
    }

    @AfterEach
    void delete() {
        call("DeleteRuleGroup", Map.of("RuleGroupArn", group));
    }

    @Test
    void aResourcePolicyLivesWithItsRuleGroup() {
        absent("DescribeResourcePolicy", group);
        absent("DeleteResourcePolicy", group);
        call("PutResourcePolicy", Map.of("ResourceArn", group, "Policy", policy(ACCOUNT))).statusCode(200);
        call("DescribeResourcePolicy", Map.of("ResourceArn", group)).statusCode(200)
                .body("Policy", equalTo(policy("arn:aws:iam::" + ACCOUNT + ":root")));

        call("PutResourcePolicy", Map.of("ResourceArn", group, "Policy", "not json")).statusCode(400)
                .body("__type", containsString("InvalidResourcePolicyException"));
        for (String statement : List.of("{\"Effect\":\"Allow\"}",
                "{\"Effect\":\"Permit\",\"Principal\":\"*\",\"Action\":\"a:B\",\"Resource\":\"*\"}",
                "{\"Effect\":\"Allow\",\"Principal\":\"*\",\"Resource\":\"*\"}",
                "{\"Effect\":\"Allow\",\"Principal\":\"*\",\"Action\":[],\"Resource\":\"*\"}",
                "{\"Effect\":\"Allow\",\"Principal\":\"*\",\"Action\":\"a:B\"}",
                "{\"Effect\":\"Allow\",\"Action\":\"a:B\",\"Resource\":\"*\"}",
                "{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":[1]},\"Action\":\"a:B\",\"Resource\":\"*\"}")) {
            call("PutResourcePolicy", Map.of("ResourceArn", group, "Policy", "{\"Statement\":" + statement + "}"))
                    .statusCode(400).body("__type", containsString("InvalidResourcePolicyException"));
        }
        call("DescribeResourcePolicy", Map.of("ResourceArn", group)).statusCode(200)
                .body("Policy", equalTo(policy("arn:aws:iam::" + ACCOUNT + ":root")));
        call("PutResourcePolicy", Map.of("ResourceArn", group)).statusCode(400)
                .body("__type", containsString("ValidationException"));
        call("PutResourcePolicy", Map.of("ResourceArn", group + "-absent", "Policy", policy(ACCOUNT)))
                .statusCode(400).body("__type", containsString("ResourceNotFoundException"));

        call("DeleteResourcePolicy", Map.of("ResourceArn", group)).statusCode(200);
        absent("DescribeResourcePolicy", group);

        call("PutResourcePolicy", Map.of("ResourceArn", group, "Policy", policy(ACCOUNT))).statusCode(200);
        call("DeleteRuleGroup", Map.of("RuleGroupArn", group)).statusCode(200);
        create(name);
        absent("DescribeResourcePolicy", group);
    }

    @Test
    void aRuleGroupsMetadataLeavesItsRulesOut() {
        call("DescribeRuleGroupMetadata", Map.of("RuleGroupArn", group)).statusCode(200)
                .body("RuleGroupArn", equalTo(group)).body("RuleGroupName", equalTo(name))
                .body("Type", equalTo("STATEFUL")).body("Capacity", equalTo(20))
                .body("Description", equalTo("rules")).body("$", not(hasKey("Rules")));
        double created = modified();
        String token = call("DescribeRuleGroup", Map.of("RuleGroupArn", group)).extract().path("UpdateToken");
        call("UpdateRuleGroup", Map.of("RuleGroupArn", group, "UpdateToken", token, "Rules", RULES, "DryRun", true))
                .statusCode(200);
        assertEquals(created, modified());
        call("UpdateRuleGroup", Map.of("RuleGroupArn", group, "UpdateToken", token, "Rules", RULES)).statusCode(200);
        assertTrue(modified() > created);
        absentGroup("DescribeRuleGroupMetadata");
    }

    @Test
    void aSummaryGivesTheOptionsTheConfigurationSelects() {
        call("DescribeRuleGroupSummary", Map.of("RuleGroupName", name, "Type", "STATEFUL")).statusCode(200)
                .body("RuleGroupName", equalTo(name))
                .body("Summary.RuleSummaries", hasSize(0));

        summarize(List.of("SID", "MSG", "METADATA"), RULES);
        call("DescribeRuleGroupSummary", Map.of("RuleGroupArn", group)).statusCode(200)
                .body("Summary.RuleSummaries", hasSize(2))
                .body("Summary.RuleSummaries[0].SID", equalTo("1"))
                .body("Summary.RuleSummaries[0].Msg", equalTo("a; quoted\\; semicolon"))
                .body("Summary.RuleSummaries[0].Metadata", equalTo("severity Low, group x"))
                .body("Summary.RuleSummaries[1]", equalTo(Map.of("SID", "2")));
        summarize(List.of("SID"), "drop tcp any any -> any any \\\r\n (msg:\"continued\"; \\\n sid:3;)\r\n");
        call("DescribeRuleGroupSummary", Map.of("RuleGroupArn", group)).statusCode(200)
                .body("Summary.RuleSummaries", equalTo(List.of(Map.of("SID", "3"))));
        summarize(List.of(), RULES);
        call("DescribeRuleGroupSummary", Map.of("RuleGroupArn", group)).statusCode(200)
                .body("Summary.RuleSummaries", hasSize(0));

        String token = call("DescribeRuleGroup", Map.of("RuleGroupArn", group)).extract().path("UpdateToken");
        call("UpdateRuleGroup", Map.of("RuleGroupArn", group, "UpdateToken", token,
                "SummaryConfiguration", Map.of("RuleOptions", List.of("MSG")),
                "RuleGroup", Map.of("RulesSource", Map.of("StatefulRules", List.of(Map.of("Action", "PASS",
                        "Header", Map.of("Protocol", "TCP", "Source", "ANY", "SourcePort", "ANY",
                                "Direction", "FORWARD", "Destination", "ANY", "DestinationPort", "ANY"),
                        "RuleOptions", List.of(Map.of("Keyword", "sid", "Settings", List.of("7")),
                                Map.of("Keyword", "msg", "Settings", List.of("\"seven\""))))))))).statusCode(200);
        call("DescribeRuleGroupSummary", Map.of("RuleGroupArn", group)).statusCode(200)
                .body("Summary.RuleSummaries", equalTo(List.of(Map.of("Msg", "seven"))));

        call("DescribeRuleGroupSummary", Map.of("RuleGroupArn", group, "Type", "STATELESS")).statusCode(400)
                .body("__type", containsString("InvalidRequestException"));
        absentGroup("DescribeRuleGroupSummary");
    }

    private void summarize(List<String> options, String rules) {
        String token = call("DescribeRuleGroup", Map.of("RuleGroupArn", group)).extract().path("UpdateToken");
        call("UpdateRuleGroup", Map.of("RuleGroupArn", group, "UpdateToken", token, "Rules", rules,
                "SummaryConfiguration", Map.of("RuleOptions", options))).statusCode(200);
    }

    private double modified() {
        String metadata = call("DescribeRuleGroupMetadata", Map.of("RuleGroupArn", group)).statusCode(200)
                .extract().asString();
        return MAPPER.readTree(metadata).path("LastModifiedTime").doubleValue();
    }

    @Test
    void aFirewallAnswersItsMetadataAndTakesAnEncryptionKey() {
        String firewall = ARN + "firewall/" + name;
        call("CreateFirewall", Map.of("FirewallName", name, "VpcId", "vpc-1234567890abcdef0", "Description", "edge",
                "FirewallPolicyArn", ARN + "firewall-policy/p", "DeleteProtection", false, "SubnetMappings",
                List.of(Map.of("SubnetId", "subnet-1"), Map.of("SubnetId", "subnet-2", "IPAddressType", "DUALSTACK"))))
                .statusCode(200);
        try {
            call("DescribeFirewallMetadata", Map.of("FirewallArn", firewall)).statusCode(200)
                    .body("FirewallArn", equalTo(firewall)).body("Description", equalTo("edge"))
                    .body("FirewallPolicyArn", equalTo(ARN + "firewall-policy/p")).body("Status", equalTo("READY"))
                    .body("SupportedAvailabilityZones", equalTo(Map.of(
                            "us-east-1a", Map.of("IPAddressType", "IPV4"),
                            "us-east-1b", Map.of("IPAddressType", "DUALSTACK"))));

            Map<String, String> key = Map.of("Type", "CUSTOMER_KMS", "KeyId", "alias/firewall");
            String token = call("UpdateFirewallEncryptionConfiguration", Map.of("FirewallArn", firewall,
                    "EncryptionConfiguration", key)).statusCode(200)
                    .body("EncryptionConfiguration", equalTo(key)).body("UpdateToken", notNullValue())
                    .extract().path("UpdateToken");
            call("UpdateFirewallEncryptionConfiguration", Map.of("FirewallArn", firewall,
                    "EncryptionConfiguration", Map.of("Type", "OTHER"))).statusCode(400)
                    .body("__type", containsString("ValidationException"));
            call("UpdateFirewallEncryptionConfiguration", Map.of("FirewallArn", firewall, "UpdateToken",
                    UUID.randomUUID().toString())).statusCode(400)
                    .body("__type", containsString("InvalidTokenException"));
            call("DescribeFirewall", Map.of("FirewallArn", firewall)).statusCode(200)
                    .body("Firewall.EncryptionConfiguration", equalTo(key)).body("UpdateToken", equalTo(token));
        } finally {
            call("DeleteFirewall", Map.of("FirewallArn", firewall)).statusCode(200);
        }
    }

    private static void create(String name) {
        call("CreateRuleGroup", Map.of("RuleGroupName", name, "Type", "STATEFUL", "Capacity", 20, "Rules", RULES))
                .statusCode(200);
    }

    private static void absent(String action, String arn) {
        call(action, Map.of("ResourceArn", arn)).statusCode(400)
                .body("__type", containsString("ResourceNotFoundException"))
                .body("message", equalTo("No object with the provided name or resource identifier was found"));
    }

    private void absentGroup(String action) {
        call(action, Map.of("RuleGroupArn", group + "-absent")).statusCode(400)
                .body("__type", containsString("ResourceNotFoundException"));
    }

    private String policy(String principal) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":\""
                + principal + "\"},\"Action\":[\"network-firewall:ListRuleGroups\"],\"Resource\":\"" + group + "\"}]}";
    }

    private static ValidatableResponse call(String action, Map<String, ?> request) {
        return given().contentType("application/x-amz-json-1.0")
                .header("X-Amz-Target", "NetworkFirewall_20201112." + action)
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=" + ACCOUNT
                        + "/20260101/us-east-1/network-firewall/aws4_request")
                .body(MAPPER.writeValueAsString(request)).when().post("/").then();
    }
}
