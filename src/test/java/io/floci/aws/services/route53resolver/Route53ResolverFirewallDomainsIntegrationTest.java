package io.floci.aws.services.route53resolver;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.Route53ResolverRequests;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;

/** UpdateFirewallDomains and ListFirewallDomains on a custom firewall domain list. */
@QuarkusTest
class Route53ResolverFirewallDomainsIntegrationTest {

    private static final String AUTH =
            "AWS4-HMAC-SHA256 Credential=AKID/20260101/us-east-1/route53resolver/aws4_request";
    private static final String OTHER_ACCOUNT_AUTH =
            "AWS4-HMAC-SHA256 Credential=000000000077/20260101/us-east-1/route53resolver/aws4_request";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    private static String newList(String name) {
        return Route53ResolverRequests.call("CreateFirewallDomainList", "{\"Name\":\"" + name + "\"}", AUTH)
                .statusCode(200).extract().path("FirewallDomainList.Id");
    }

    private static void update(String id, String operation, String domains) {
        Route53ResolverRequests.call("UpdateFirewallDomains", "{\"FirewallDomainListId\":\"" + id
                + "\",\"Operation\":\"" + operation + "\",\"Domains\":" + domains + "}", AUTH)
                .statusCode(200)
                .body("Id", equalTo(id))
                .body("Status", equalTo("UPDATING"));
    }

    private static void listsExactly(String id, String... domains) {
        Route53ResolverRequests.call("ListFirewallDomains", "{\"FirewallDomainListId\":\"" + id + "\"}", AUTH)
                .statusCode(200).body("Domains", containsInAnyOrder(domains));
        Route53ResolverRequests.call("GetFirewallDomainList", "{\"FirewallDomainListId\":\"" + id + "\"}", AUTH)
                .statusCode(200)
                .body("FirewallDomainList.DomainCount", equalTo(domains.length))
                .body("FirewallDomainList.Status", equalTo("COMPLETE"))
                .body("FirewallDomainList.Domains", nullValue());
    }

    @Test
    void addRemoveReplace() {
        String id = newList("fdl-ops");
        update(id, "ADD", "[\"example.com\",\"*.test.example.com\"]");
        listsExactly(id, "example.com.", "*.test.example.com.");

        update(id, "ADD", "[\"EXAMPLE.com.\",\"b.com\"]");
        listsExactly(id, "example.com.", "*.test.example.com.", "b.com.");

        update(id, "REMOVE", "[\"example.COM\"]");
        listsExactly(id, "*.test.example.com.", "b.com.");

        update(id, "REPLACE", "[\"c.com\"]");
        listsExactly(id, "c.com.");
    }

    @Test
    void domainsAreStoredLowercase() {
        String id = newList("fdl-case");
        update(id, "ADD", "[\"ExAmple-MiXeD.TEST.\"]");
        listsExactly(id, "example-mixed.test.");
        update(id, "ADD", "[\"example-mixed.test\"]");
        listsExactly(id, "example-mixed.test.");
    }

    @Test
    void listPaginates() {
        String id = newList("fdl-page");
        update(id, "ADD", "[\"c.com\",\"a.com\",\"b.com\"]");
        String token = Route53ResolverRequests.call("ListFirewallDomains",
                "{\"FirewallDomainListId\":\"" + id + "\",\"MaxResults\":2}", AUTH)
                .statusCode(200).body("Domains", equalTo(List.of("a.com.", "b.com."))).extract().path("NextToken");
        Route53ResolverRequests.call("ListFirewallDomains", "{\"FirewallDomainListId\":\"" + id
                + "\",\"MaxResults\":2,\"NextToken\":\"" + token + "\"}", AUTH)
                .statusCode(200).body("Domains", equalTo(List.of("c.com.")))
                .body("NextToken", nullValue());
    }

    @Test
    void missingListIsNotFound() {
        for (String action : new String[] {"UpdateFirewallDomains", "ListFirewallDomains"}) {
            Route53ResolverRequests.call(action, "{\"FirewallDomainListId\":\"rslvr-fdl-0000\","
                    + "\"Operation\":\"ADD\",\"Domains\":[\"a.com\"]}", AUTH)
                    .statusCode(400).body("__type", equalTo("ResourceNotFoundException"))
                    .body("ResourceType", equalTo("FirewallDomainList"))
                    .body("message", equalTo("[RSLVR-02025] Can\u2019t find the resource with ID "
                            + "\"rslvr-fdl-0000\"."));
        }
    }

    @Test
    void anotherAccountsListIsNotFound() {
        String id = newList("fdl-other-account");
        update(id, "ADD", "[\"a.com\"]");
        for (String action : new String[] {"UpdateFirewallDomains", "ListFirewallDomains"}) {
            Route53ResolverRequests.call(action, "{\"FirewallDomainListId\":\"" + id
                    + "\",\"Operation\":\"ADD\",\"Domains\":[\"b.com\"]}", OTHER_ACCOUNT_AUTH)
                    .statusCode(400).body("__type", equalTo("ResourceNotFoundException"));
        }
        listsExactly(id, "a.com.");
    }

    @Test
    void invalidInputIsRefused() {
        String id = newList("fdl-invalid");
        Route53ResolverRequests.call("UpdateFirewallDomains", "{\"FirewallDomainListId\":\"" + id
                + "\",\"Operation\":\"ADD\",\"Domains\":[\"bad domain!\"]}", AUTH)
                .statusCode(400).body("__type", equalTo("ValidationException"));
        Route53ResolverRequests.call("UpdateFirewallDomains", "{\"FirewallDomainListId\":\"" + id
                + "\",\"Operation\":\"ADD\",\"Domains\":[\"foo_bar.com\"]}", AUTH)
                .statusCode(400).body("__type", equalTo("ValidationException"));
        Route53ResolverRequests.call("UpdateFirewallDomains", "{\"FirewallDomainListId\":\"" + id
                + "\",\"Operation\":\"MERGE\",\"Domains\":[\"a.com\"]}", AUTH)
                .statusCode(400).body("__type", equalTo("ValidationException"));
        StringBuilder many = new StringBuilder("[");
        for (int i = 0; i < 1001; i++) {
            many.append(i > 0 ? "," : "").append("\"d").append(i).append(".com\"");
        }
        Route53ResolverRequests.call("UpdateFirewallDomains", "{\"FirewallDomainListId\":\"" + id
                + "\",\"Operation\":\"ADD\",\"Domains\":" + many + "]}", AUTH)
                .statusCode(400).body("__type", equalTo("LimitExceededException"))
                .body("ResourceType", equalTo("FirewallDomainList"));
        Route53ResolverRequests.call("UpdateFirewallDomains", "{\"FirewallDomainListId\":\"" + id
                + "\",\"Operation\":\"ADD\",\"Domains\":[\".example.com\"]}", AUTH)
                .statusCode(400).body("__type", equalTo("ValidationException"));
        listsExactly(id);
    }

    @Test
    void managedListDomainsAreNotReadableAndNotWritable() {
        String managed = Route53ResolverRequests.call("ListFirewallDomainLists", "{}", AUTH)
                .statusCode(200).extract().path("FirewallDomainLists[0].Id");
        Route53ResolverRequests.call("ListFirewallDomains", "{\"FirewallDomainListId\":\"" + managed + "\"}", AUTH)
                .statusCode(400).body("__type", equalTo("AccessDeniedException"))
                .body("message", equalTo("You don't have a permission to list the domains inside a Route 53 "
                        + "Resolver DNS Firewall managed list."));
        Route53ResolverRequests.call("UpdateFirewallDomains", "{\"FirewallDomainListId\":\"" + managed
                + "\",\"Operation\":\"ADD\",\"Domains\":[\"a.com\"]}", AUTH)
                .statusCode(400).body("__type", equalTo("ResourceNotFoundException"));
    }

    @Test
    void deleteOfManagedOrMissingListIsNotFound() {
        String managed = Route53ResolverRequests.call("ListFirewallDomainLists", "{}", AUTH)
                .statusCode(200).extract().path("FirewallDomainLists[0].Id");
        for (String id : new String[] {managed, "rslvr-fdl-0000"}) {
            Route53ResolverRequests.call("DeleteFirewallDomainList",
                    "{\"FirewallDomainListId\":\"" + id + "\"}", AUTH)
                    .statusCode(400).body("__type", equalTo("ResourceNotFoundException"))
                    .body("message", equalTo("[RSLVR-02025] Can\u2019t find the resource with ID \"" + id + "\"."));
        }
    }

    @Test
    void foreignNextTokenIsValidationException() {
        String id = newList("fdl-token");
        update(id, "ADD", "[\"a.com\",\"b.com\"]");
        Route53ResolverRequests.call("ListFirewallDomains", "{\"FirewallDomainListId\":\"" + id
                + "\",\"MaxResults\":1,\"NextToken\":\"bogus\"}", AUTH)
                .statusCode(400).body("__type", equalTo("ValidationException"));
    }

    @Test
    void listIsRegional() {
        String id = newList("fdl-region");
        String euAuth = AUTH.replace("us-east-1", "eu-west-1");
        for (String action : new String[] {"UpdateFirewallDomains", "ListFirewallDomains"}) {
            Route53ResolverRequests.call(action, "{\"FirewallDomainListId\":\"" + id
                    + "\",\"Operation\":\"ADD\",\"Domains\":[\"a.com\"]}", euAuth)
                    .statusCode(400).body("__type", equalTo("ResourceNotFoundException"));
        }
    }

    @Test
    void bareAsteriskIsAcceptedAndListedAsIs() {
        String id = newList("fdl-star");
        update(id, "ADD", "[\"*\",\"a.com\"]");
        listsExactly(id, "*", "a.com.");
    }

    @Test
    void nonTextDomainsAreRefused() {
        String id = newList("fdl-nontext");
        for (String operation : new String[] {"ADD", "REPLACE"}) {
            for (String domains : new String[] {"[null]", "[1]", "[true]", "[[\"a.com\"]]"}) {
                Route53ResolverRequests.call("UpdateFirewallDomains", "{\"FirewallDomainListId\":\"" + id
                        + "\",\"Operation\":\"" + operation + "\",\"Domains\":" + domains + "}", AUTH)
                        .statusCode(400).body("__type", equalTo("ValidationException"));
            }
        }
        listsExactly(id);
    }

    @Test
    void maxResultsOutsideIntRangeIsRefused() {
        String id = newList("fdl-max");
        for (String max : new String[] {"4294967297", "0", "5001"}) {
            Route53ResolverRequests.call("ListFirewallDomains", "{\"FirewallDomainListId\":\"" + id
                    + "\",\"MaxResults\":" + max + "}", AUTH)
                    .statusCode(400).body("__type", equalTo("ValidationException"));
        }
    }

    @Test
    void emptyNextTokenIsValidationException() {
        String id = newList("fdl-empty-token");
        Route53ResolverRequests.call("ListFirewallDomains", "{\"FirewallDomainListId\":\"" + id
                + "\",\"NextToken\":\"\"}", AUTH)
                .statusCode(400).body("__type", equalTo("ValidationException"));
    }
}
