package io.floci.aws.services.route53resolver;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.Route53ResolverRequests;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ListResolverEndpoints, ListResolverRules and ListResolverRuleAssociations model {@code Filters}, {@code MaxResults}
 * and {@code NextToken} as their sibling listings do, so a filter narrows the records to those
 * matching every one of them, and a page size ends the list with a token.
 */
@QuarkusTest
class Route53ResolverListingIntegrationTest {

    /** Its own region, so only what this class creates and deletes is ever in it. */
    private static final String REGION = "eu-central-1";
    private static final String ENDPOINTS = "ResolverEndpoints";
    private static final String ASSOCIATIONS = "ResolverRuleAssociations";
    private static final String RULES = "ResolverRules";
    private static final String AUTH_HEADER = "AWS4-HMAC-SHA256 Credential=AKID/20260101/" + REGION
            + "/route53resolver/aws4_request";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void listResolverEndpointsAppliesFilters() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String inbound = createEndpoint("in-" + suffix, "INBOUND", 2);
        String outbound = createEndpoint("out-" + suffix, "OUTBOUND", 3);
        try {
            assertEquals(List.of(inbound), endpointIds(filter("Name", "in-" + suffix)));
            assertEquals(List.of(outbound), endpointIds(filter("Direction", "OUTBOUND")));
            // An address count is stored as a number and the filter's value is a string: they must agree.
            assertEquals(List.of(outbound), endpointIds(filter("IpAddressCount", "3")));
            assertEquals(List.of(inbound), endpointIds(filter("CreatorRequestId", "in-" + suffix)));
            assertEquals(List.of(), endpointIds(filter("HostVPCId", "vpc-absent")));
            assertEquals(List.of(outbound), endpointIds(filter("HOST_VPC_ID", hostVpcOf(outbound))));
            // Every filter has to hold, so two that no single record answers leave nothing.
            assertEquals(List.of(), endpointIds(filter("Direction", "INBOUND"), filter("IpAddressCount", "3")));
            assertEquals(Set.of(inbound, outbound),
                    Set.copyOf(endpointIds(filter("Name", "in-" + suffix, "out-" + suffix))));
            // A name the operation does not list filters nothing, which leaves the region whole.
            assertEquals(endpointIds(), endpointIds(filter("UnhandledName", suffix)));
        } finally {
            deleteEndpoint(inbound);
            deleteEndpoint(outbound);
        }
    }

    @Test
    void listResolverEndpointsFiltersBySecurityGroup() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String both = createEndpoint("grp-a-" + suffix, "INBOUND", 2,
                "sg-" + suffix + "-one", "sg-" + suffix + "-two");
        String single = createEndpoint("grp-b-" + suffix, "INBOUND", 2, "sg-" + suffix + "-three");
        try {
            // AWS matches an endpoint that has the group among its several, not one whose list equals the value.
            assertEquals(List.of(both), endpointIds(filter("SecurityGroupIds", "sg-" + suffix + "-two")));
            assertEquals(Set.of(both, single), Set.copyOf(endpointIds(filter("SecurityGroupIds",
                    "sg-" + suffix + "-one", "sg-" + suffix + "-three"))));
            assertEquals(List.of(), endpointIds(filter("SecurityGroupIds", "sg-" + suffix + "-absent")));
        } finally {
            deleteEndpoint(both);
            deleteEndpoint(single);
        }
    }

    @Test
    void listResolverEndpointsPagesWithMaxResultsAndNextToken() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        List<String> created = List.of(createEndpoint("page-a-" + suffix, "INBOUND", 2),
                createEndpoint("page-b-" + suffix, "INBOUND", 2), createEndpoint("page-c-" + suffix, "INBOUND", 2));
        String[] threeNames = {"page-a-" + suffix, "page-b-" + suffix, "page-c-" + suffix};
        try {
            JsonPath firstPage = page("ListResolverEndpoints", maxResults(2), filter("Name", threeNames));
            List<String> first = firstPage.getList(ENDPOINTS + ".Id", String.class);
            assertEquals(2, first.size(), "MaxResults did not end the page: " + first);
            String token = firstPage.getString("NextToken");
            assertTrue(token != null && !token.isBlank(), "a second page was there, but no token named it");

            JsonPath secondPage = page("ListResolverEndpoints", nextToken(token), filter("Name", threeNames));
            List<String> rest = secondPage.getList(ENDPOINTS + ".Id", String.class);
            assertEquals(1, rest.size(), "the last page did not hold the record left over: " + rest);
            assertNull(secondPage.getString("NextToken"), "the last page still asked to be continued");

            Set<String> seen = new HashSet<>(first);
            seen.addAll(rest);
            assertEquals(Set.copyOf(created), seen, "the pages did not cover the three endpoints");
        } finally {
            created.forEach(Route53ResolverListingIntegrationTest::deleteEndpoint);
        }
    }

    @Test
    void listResolverEndpointsRefusesMalformedFiltersAndPageKnobs() {
        for (String filters : new String[] {"\"Name\"", "[\"Name\"]", "[{\"Name\":\"Name\",\"Values\":\"x\"}]",
                "[{\"Name\":\"Name\",\"Values\":[1]}]", "[{\"Name\":\"\",\"Values\":[\"x\"]}]",
                "[{\"Name\":\"" + "n".repeat(65) + "\",\"Values\":[\"x\"]}]"}) {
            raw("ListResolverEndpoints", "{\"Filters\":" + filters + "}").statusCode(400)
                    .body("__type", equalTo("InvalidParameterException"));
        }
        for (String maxResults : new String[] {"0", "101", "1.5", "true", "\"1\""}) {
            raw("ListResolverEndpoints", "{\"MaxResults\":" + maxResults + "}").statusCode(400)
                    .body("__type", equalTo("InvalidParameterException"))
                    .body("message", equalTo("MaxResults must be an integer between 1 and 100"));
        }
        raw("ListResolverEndpoints", "{\"NextToken\":\"no-such-token\"}").statusCode(400)
                .body("__type", equalTo("InvalidNextTokenException"))
                // AWS names the token it could not read and says its version is invalid.
                .body("message", equalTo("[RSLVR-00302] Invalid next token: \"no-such-token\", invalid version."));
    }

    @Test
    void listResolverRulesPagesWithMaxResultsAndNextToken() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        List<String> created = List.of(createRule("rule-a-" + suffix, "a-" + suffix + ".example.com"),
                createRule("rule-b-" + suffix, "b-" + suffix + ".example.com"),
                createRule("rule-c-" + suffix, "c-" + suffix + ".example.com"));
        String threeNames = filter("Name", "rule-a-" + suffix, "rule-b-" + suffix, "rule-c-" + suffix);
        try {
            JsonPath firstPage = page("ListResolverRules", maxResults(2), threeNames);
            List<String> first = firstPage.getList(RULES + ".Id", String.class);
            assertEquals(2, first.size(), "MaxResults did not end the page: " + first);
            String token = firstPage.getString("NextToken");
            assertTrue(token != null && !token.isBlank(), "a second page was there, but no token named it");

            JsonPath secondPage = page("ListResolverRules", nextToken(token), threeNames);
            List<String> rest = secondPage.getList(RULES + ".Id", String.class);
            assertEquals(1, rest.size(), "the last page did not hold the record left over: " + rest);
            assertNull(secondPage.getString("NextToken"), "the last page still asked to be continued");

            Set<String> seen = new HashSet<>(first);
            seen.addAll(rest);
            assertEquals(Set.copyOf(created), seen, "the pages did not cover the three rules");
        } finally {
            created.forEach(Route53ResolverListingIntegrationTest::deleteRule);
        }
    }

    @Test
    void listResolverRulesRefusesMalformedPageKnobs() {
        for (String maxResults : new String[] {"0", "101", "1.5", "true", "\"1\""}) {
            raw("ListResolverRules", "{\"MaxResults\":" + maxResults + "}").statusCode(400)
                    .body("__type", equalTo("InvalidParameterException"))
                    .body("message", equalTo("MaxResults must be an integer between 1 and 100"));
        }
        raw("ListResolverRules", "{\"NextToken\":\"no-such-token\"}").statusCode(400)
                .body("__type", equalTo("InvalidNextTokenException"))
                .body("message", equalTo("[RSLVR-00302] Invalid next token: \"no-such-token\", invalid version."));
    }

    @Test
    void listResolverRuleAssociationsAppliesFilters() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String ruleA = createRule("rule-a-" + suffix, "a-" + suffix + ".example.com");
        String ruleB = createRule("rule-b-" + suffix, "b-" + suffix + ".example.com");
        String onA = associate(ruleA, "assoc-a-" + suffix, "vpc-a-" + suffix);
        String onB = associate(ruleB, "assoc-b-" + suffix, "vpc-b-" + suffix);
        try {
            assertEquals(List.of(onA), associationIds(filter("ResolverRuleId", ruleA)));
            assertEquals(List.of(onB), associationIds(filter("VPC_ID", "vpc-b-" + suffix)));
            assertEquals(List.of(onA), associationIds(filter("Name", "assoc-a-" + suffix)));
            // Every association is COMPLETE here, and the listing orders its records by id, not by creation.
            assertEquals(Set.of(onA, onB), Set.copyOf(associationIds(filter("Status", "COMPLETE"))));
            assertEquals(List.of(), associationIds(filter("Status", "CREATING")));
            // HostVPCId names an endpoint's VPC, not one of the four association names, so it filters nothing.
            assertEquals(associationIds(), associationIds(filter("HostVPCId", "vpc-a-" + suffix)));
            assertEquals(associationIds(), associationIds(filter("UnhandledName", suffix)));
        } finally {
            disassociate(ruleA, "vpc-a-" + suffix);
            disassociate(ruleB, "vpc-b-" + suffix);
            deleteRule(ruleA);
            deleteRule(ruleB);
        }
    }

    @Test
    void listResolverRuleAssociationsPagesAndRefusesMalformedPageKnobs() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String rule = createRule("paged-" + suffix, "paged-" + suffix + ".example.com");
        String first = associate(rule, "page-one-" + suffix, "vpc-1-" + suffix);
        String second = associate(rule, "page-two-" + suffix, "vpc-2-" + suffix);
        String byRule = filter("ResolverRuleId", rule);
        try {
            JsonPath only = page("ListResolverRuleAssociations", maxResults(1), byRule);
            List<String> head = only.getList(ASSOCIATIONS + ".Id", String.class);
            assertEquals(1, head.size(), "MaxResults did not end the page: " + head);
            String token = only.getString("NextToken");
            assertTrue(token != null && !token.isBlank(), "a second page was there, but no token named it");

            JsonPath rest = page("ListResolverRuleAssociations", nextToken(token), byRule);
            assertEquals(1, rest.getList(ASSOCIATIONS + ".Id", String.class).size());
            assertNull(rest.getString("NextToken"), "the last page still asked to be continued");

            Set<String> seen = new HashSet<>(head);
            seen.addAll(rest.getList(ASSOCIATIONS + ".Id", String.class));
            assertEquals(Set.of(first, second), seen, "the pages did not cover both associations");
        } finally {
            disassociate(rule, "vpc-1-" + suffix);
            disassociate(rule, "vpc-2-" + suffix);
            deleteRule(rule);
        }

        raw("ListResolverRuleAssociations", "{\"MaxResults\":0}").statusCode(400)
                .body("__type", equalTo("InvalidParameterException"));
        raw("ListResolverRuleAssociations", "{\"NextToken\":\"no-such-token\"}").statusCode(400)
                .body("__type", equalTo("InvalidNextTokenException"));
    }

    // Each listing cursors its own records, so a token the other one minted names no place here.
    @Test
    void eachListingRefusesTheOtherListingsToken() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String rule = createRule("token-" + suffix, "token-" + suffix + ".example.com");
        List<String> vpcs = List.of("vpc-a-" + suffix, "vpc-b-" + suffix);
        List<String> endpoints = List.of(createEndpoint("token-c-" + suffix, "INBOUND", 2),
                createEndpoint("token-d-" + suffix, "INBOUND", 2));
        try {
            vpcs.forEach(vpc -> associate(rule, "assoc-" + vpc, vpc));
            String associationToken = page("ListResolverRuleAssociations", maxResults(1)).getString("NextToken");
            String endpointToken = page("ListResolverEndpoints", maxResults(1)).getString("NextToken");
            assertTrue(associationToken != null && endpointToken != null, "a listing had no second page to mint a token");

            raw("ListResolverEndpoints", "{\"NextToken\":\"" + associationToken + "\"}").statusCode(400)
                    .body("__type", equalTo("InvalidNextTokenException"));
            raw("ListResolverRuleAssociations", "{\"NextToken\":\"" + endpointToken + "\"}").statusCode(400)
                    .body("__type", equalTo("InvalidNextTokenException"));
        } finally {
            vpcs.forEach(vpc -> disassociate(rule, vpc));
            deleteRule(rule);
            endpoints.forEach(Route53ResolverListingIntegrationTest::deleteEndpoint);
        }
    }

    private static String createEndpoint(String name, String direction, int ipCount) {
        return createEndpoint(name, direction, ipCount, "sg-abc123");
    }

    private static String createEndpoint(String name, String direction, int ipCount, String... securityGroups) {
        StringBuilder addresses = new StringBuilder();
        for (int i = 0; i < ipCount; i++) {
            if (i > 0) {
                addresses.append(",");
            }
            addresses.append("{\"SubnetId\":\"subnet-").append(i).append("\"}");
        }
        return raw("CreateResolverEndpoint", "{\"Name\":\"" + name + "\",\"Direction\":\"" + direction
                + "\",\"CreatorRequestId\":\"" + name + "\",\"SecurityGroupIds\":[" + quoted(securityGroups)
                + "],\"IpAddresses\":[" + addresses + "]}").statusCode(200).extract().path("ResolverEndpoint.Id");
    }

    private static String hostVpcOf(String endpointId) {
        return raw("GetResolverEndpoint", "{\"ResolverEndpointId\":\"" + endpointId + "\"}")
                .statusCode(200).extract().path("ResolverEndpoint.HostVPCId");
    }

    private static String createRule(String name, String domain) {
        return Route53ResolverRequests.createRule(name, "SYSTEM", domain, AUTH_HEADER);
    }

    private static String associate(String ruleId, String name, String vpcId) {
        return raw("AssociateResolverRule", "{\"ResolverRuleId\":\"" + ruleId + "\",\"Name\":\"" + name
                + "\",\"VPCId\":\"" + vpcId + "\"}").statusCode(200).extract().path("ResolverRuleAssociation.Id");
    }

    private static void disassociate(String ruleId, String vpcId) {
        raw("DisassociateResolverRule", "{\"ResolverRuleId\":\"" + ruleId + "\",\"VPCId\":\"" + vpcId + "\"}");
    }

    private static void deleteRule(String ruleId) {
        raw("DeleteResolverRule", "{\"ResolverRuleId\":\"" + ruleId + "\"}");
    }

    private static void deleteEndpoint(String endpointId) {
        raw("DeleteResolverEndpoint", "{\"ResolverEndpointId\":\"" + endpointId + "\"}");
    }

    /** One filter, in the shape AWS models it: a name and the values any of which matches. */
    private static String filter(String name, String... values) {
        return "{\"Name\":\"" + name + "\",\"Values\":[" + quoted(values) + "]}";
    }

    /** {@code values} as the inside of a JSON array: each one quoted, joined by commas. */
    private static String quoted(String... values) {
        StringBuilder json = new StringBuilder();
        for (String value : values) {
            json.append(json.length() == 0 ? "" : ",").append('"').append(value).append('"');
        }
        return json.toString();
    }

    private static String maxResults(int value) {
        return "\"MaxResults\":" + value;
    }

    private static String nextToken(String token) {
        return "\"NextToken\":\"" + token + "\"";
    }

    private static List<String> endpointIds(String... filters) {
        return ids("ListResolverEndpoints", ENDPOINTS, listBody("", filters));
    }

    private static List<String> associationIds(String... filters) {
        return ids("ListResolverRuleAssociations", ASSOCIATIONS, listBody("", filters));
    }

    /** A listing request: {@code knobs}, which may be none, beside a {@code Filters} array. */
    private static String listBody(String knobs, String... filters) {
        String filterPart = filters.length == 0 ? "" : "\"Filters\":[" + String.join(",", filters) + "]";
        String knobPart = knobs.isEmpty() ? "" : knobs + (filterPart.isEmpty() ? "" : ",");
        return "{" + knobPart + filterPart + "}";
    }

    private static List<String> ids(String action, String member, String body) {
        return body(action, body).getList(member + ".Id", String.class);
    }

    /** One page of {@code action}: {@code knobs}, a page size or a token, beside the {@code filters}. */
    private static JsonPath page(String action, String knobs, String... filters) {
        return body(action, listBody(knobs, filters));
    }

    private static JsonPath body(String action, String body) {
        return JsonPath.from(raw(action, body).statusCode(200).extract().body().asString());
    }

    private static ValidatableResponse raw(String action, String body) {
        return Route53ResolverRequests.call(action, body, AUTH_HEADER);
    }
}
