package io.floci.aws.services.wafv2;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class WafV2ListPaginationIntegrationTest {

    private static final String CT = "application/x-amz-json-1.1";
    private static final String PREFIX = "AWSWAF_20190729.";
    private static final String VISIBILITY = "\"VisibilityConfig\":{\"SampledRequestsEnabled\":true,"
            + "\"CloudWatchMetricsEnabled\":true,\"MetricName\":\"m\"}";
    private static final int PAGE_SIZE = 2;
    private static final int MAX_PAGES = 1000;

    private final List<Runnable> cleanups = new ArrayList<>();
    private final String prefix = "page-" + UUID.randomUUID().toString().substring(0, 8) + "-";

    @BeforeAll
    static void configure() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    private static JsonPath call(String action, String body, int status) {
        return given().contentType(CT).header("X-Amz-Target", PREFIX + action)
                .body(body).when().post("/").then().statusCode(status).extract().jsonPath();
    }

    private void createFive(String action, String extra) {
        String deleteAction = "Delete" + action.substring("Create".length());
        for (int i = 0; i < 5; i++) {
            String name = prefix + i;
            JsonPath summary = call(action,
                    "{\"Name\":\"" + name + "\",\"Scope\":\"REGIONAL\"," + extra + "}", 200);
            cleanups.add(() -> call(deleteAction, "{\"Name\":\"" + name + "\",\"Scope\":\"REGIONAL\",\"Id\":\""
                    + summary.getString("Summary.Id") + "\",\"LockToken\":\""
                    + summary.getString("Summary.LockToken") + "\"}", 200));
        }
    }

    @AfterEach
    void deleteCreated() {
        cleanups.forEach(Runnable::run);
    }

    private List<String> pageThrough(String action, String listKey) {
        List<String> names = new ArrayList<>();
        String marker = null;
        for (int page = 0; page < MAX_PAGES; page++) {
            String body = "{\"Scope\":\"REGIONAL\",\"Limit\":" + PAGE_SIZE
                    + (marker == null ? "" : ",\"NextMarker\":\"" + marker + "\"") + "}";
            JsonPath response = call(action, body, 200);
            List<String> pageNames = response.getList(listKey + ".Name");
            assertTrue(pageNames.size() <= PAGE_SIZE, action + " returned " + pageNames.size() + " items");
            names.addAll(pageNames);
            marker = response.getString("NextMarker");
            if (marker == null) {
                return names;
            }
        }
        throw new AssertionError(action + " never reached its last page");
    }

    private void assertPaged(String action, String listKey) {
        List<String> names = pageThrough(action, listKey);
        List<String> mine = names.stream().filter(n -> n.startsWith(prefix)).toList();
        assertEquals(5, mine.size(), mine.toString());
        assertEquals(names.size(), names.stream().distinct().count());
    }

    @Test
    void listIpSetsPagesByLimitAndNextMarker() {
        createFive("CreateIPSet", "\"IPAddressVersion\":\"IPV4\",\"Addresses\":[\"10.0.0.0/24\"]");
        assertPaged("ListIPSets", "IPSets");
    }

    @Test
    void listRegexPatternSetsPagesByLimitAndNextMarker() {
        createFive("CreateRegexPatternSet", "\"RegularExpressionList\":[{\"RegexString\":\"a\"}]");
        assertPaged("ListRegexPatternSets", "RegexPatternSets");
    }

    @Test
    void listRuleGroupsPagesByLimitAndNextMarker() {
        createFive("CreateRuleGroup", "\"Capacity\":10," + VISIBILITY);
        assertPaged("ListRuleGroups", "RuleGroups");
    }

    @Test
    void listWebAclsPagesByLimitAndNextMarker() {
        createFive("CreateWebACL", "\"DefaultAction\":{\"Allow\":{}}," + VISIBILITY);
        assertPaged("ListWebACLs", "WebACLs");
    }

    @Test
    void listLoggingConfigurationsPagesByLimitAndNextMarker() {
        Set<String> expected = new HashSet<>();
        for (int i = 0; i < 5; i++) {
            String name = prefix + i;
            JsonPath summary = call("CreateWebACL", "{\"Name\":\"" + name + "\",\"Scope\":\"REGIONAL\","
                    + "\"DefaultAction\":{\"Allow\":{}}," + VISIBILITY + "}", 200);
            String arn = summary.getString("Summary.ARN");
            cleanups.add(() -> {
                call("DeleteLoggingConfiguration", "{\"ResourceArn\":\"" + arn + "\"}", 200);
                call("DeleteWebACL", "{\"Name\":\"" + name + "\",\"Scope\":\"REGIONAL\",\"Id\":\""
                        + summary.getString("Summary.Id") + "\",\"LockToken\":\""
                        + summary.getString("Summary.LockToken") + "\"}", 200);
            });
            call("PutLoggingConfiguration", "{\"LoggingConfiguration\":{\"ResourceArn\":\"" + arn
                    + "\",\"LogDestinationConfigs\":[\"arn:aws:firehose:us-east-1:000000000000:"
                    + "deliverystream/aws-waf-logs-" + i + "\"]}}", 200);
            expected.add(arn);
        }
        List<String> arns = new ArrayList<>();
        String marker = null;
        boolean reachedLastPage = false;
        for (int page = 0; page < MAX_PAGES && !reachedLastPage; page++) {
            JsonPath response = call("ListLoggingConfigurations", "{\"Scope\":\"REGIONAL\",\"Limit\":" + PAGE_SIZE
                    + (marker == null ? "" : ",\"NextMarker\":\"" + marker + "\"") + "}", 200);
            List<String> pageArns = response.getList("LoggingConfigurations.ResourceArn");
            assertTrue(pageArns.size() <= PAGE_SIZE, "returned " + pageArns.size() + " items");
            arns.addAll(pageArns);
            marker = response.getString("NextMarker");
            reachedLastPage = marker == null;
        }
        assertTrue(reachedLastPage, "ListLoggingConfigurations never reached its last page");
        assertEquals(expected, arns.stream().filter(expected::contains).collect(Collectors.toSet()));
        assertEquals(arns.size(), arns.stream().distinct().count());
    }

    @Test
    void listLoggingConfigurationsRejectsLimitOutOfRangeAndForeignMarker() {
        for (String limit : new String[] {"0", "101"}) {
            assertEquals("WAFInvalidParameterException", call("ListLoggingConfigurations",
                    "{\"Scope\":\"REGIONAL\",\"Limit\":" + limit + "}", 400).getString("__type"));
        }
        assertEquals("WAFInvalidParameterException", call("ListLoggingConfigurations",
                "{\"Scope\":\"REGIONAL\",\"NextMarker\":\"not-a-marker\"}", 400).getString("__type"));
    }

    @Test
    void listLoggingConfigurationsRejectsMarkerIssuedForAnotherOperation() {
        createFive("CreateIPSet", "\"IPAddressVersion\":\"IPV4\",\"Addresses\":[\"10.0.0.0/24\"]");
        String marker = call("ListIPSets", "{\"Scope\":\"REGIONAL\",\"Limit\":1}", 200).getString("NextMarker");
        assertEquals("WAFInvalidParameterException", call("ListLoggingConfigurations",
                "{\"Scope\":\"REGIONAL\",\"NextMarker\":\"" + marker + "\"}", 400).getString("__type"));
    }

    @Test
    void listRejectsLimitOutOfRange() {
        for (String limit : new String[] {"0", "101"}) {
            assertEquals("WAFInvalidParameterException",
                    call("ListIPSets", "{\"Scope\":\"REGIONAL\",\"Limit\":" + limit + "}", 400).getString("__type"));
        }
    }

    @Test
    void listRejectsForeignNextMarker() {
        assertEquals("WAFInvalidParameterException",
                call("ListIPSets", "{\"Scope\":\"REGIONAL\",\"NextMarker\":\"not-a-marker\"}", 400)
                        .getString("__type"));
    }

    @Test
    void listRejectsWellFormedMarkerThatWasNeverIssued() {
        String forged = Base64.getUrlEncoder().withoutPadding()
                .encodeToString("waf-IPSets:zzzz-never-issued".getBytes(StandardCharsets.UTF_8));
        assertEquals("WAFInvalidParameterException",
                call("ListIPSets", "{\"Scope\":\"REGIONAL\",\"NextMarker\":\"" + forged + "\"}", 400)
                        .getString("__type"));
    }

    @Test
    void listRejectsMarkerIssuedForAnotherOperation() {
        createFive("CreateIPSet", "\"IPAddressVersion\":\"IPV4\",\"Addresses\":[\"10.0.0.0/24\"]");
        String marker = call("ListIPSets", "{\"Scope\":\"REGIONAL\",\"Limit\":1}", 200).getString("NextMarker");
        assertEquals("WAFInvalidParameterException",
                call("ListRuleGroups", "{\"Scope\":\"REGIONAL\",\"NextMarker\":\"" + marker + "\"}", 400)
                        .getString("__type"));
    }

    @Test
    void listRejectsNextMarkerLongerThan256Characters() {
        assertEquals("WAFInvalidParameterException",
                call("ListIPSets", "{\"Scope\":\"REGIONAL\",\"NextMarker\":\"" + "a".repeat(257) + "\"}", 400)
                        .getString("__type"));
    }
}
