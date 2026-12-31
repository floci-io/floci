package io.floci.aws.services.memorydb;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.util.ArrayList;
import java.util.List;

import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItems;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class MemoryDbDescribePaginationIntegrationTest {

    private static final String AUTH_HEADER =
            "AWS4-HMAC-SHA256 Credential=test/20260412/us-east-1/memorydb/aws4_request";
    private static final List<String> USERS = List.of("pg-user-a", "pg-user-b", "pg-user-c");
    private static final List<String> ACLS = List.of("pg-acl-a", "pg-acl-b", "pg-acl-c");

    @BeforeAll
    static void configure() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    @Order(1)
    void createUsersAndAcls() {
        for (String user : USERS) {
            memorydb("CreateUser", "{\"UserName\":\"" + user + "\",\"AccessString\":\"on ~* +@all\","
                    + "\"AuthenticationMode\":{\"Type\":\"password\",\"Passwords\":[\"pg-password-1234\"]}}").then().statusCode(200);
        }
        for (String acl : ACLS) {
            memorydb("CreateACL", "{\"ACLName\":\"" + acl + "\",\"UserNames\":[\"default\"]}")
                    .then().statusCode(200);
        }
    }

    @Test
    @Order(99)
    void deleteUsersAndAcls() {
        for (String acl : ACLS) {
            memorydb("DeleteACL", "{\"ACLName\":\"" + acl + "\"}");
        }
        for (String user : USERS) {
            memorydb("DeleteUser", "{\"UserName\":\"" + user + "\"}");
        }
    }

    @Test
    @Order(2)
    void describeUsersWalksEveryUserByNextToken() {
        List<String> seen = walk("DescribeUsers", "Users");

        assertThat(seen, hasItems(USERS.toArray(String[]::new)));
        assertEquals(seen.stream().distinct().count(), seen.size());
    }

    @Test
    @Order(2)
    void describeAclsWalksEveryAclByNextToken() {
        List<String> seen = walk("DescribeACLs", "ACLs");

        assertThat(seen, hasItems(ACLS.toArray(String[]::new)));
        assertEquals(seen.stream().distinct().count(), seen.size());
    }

    @Test
    @Order(2)
    void describeUsersPagesBySingleUserAtATime() {
        Response first = memorydb("DescribeUsers", "{\"MaxResults\":1}");

        first.then().statusCode(200).body("Users.size()", equalTo(1));
        assertNotNull(first.jsonPath().getString("NextToken"));
    }

    @Test
    @Order(2)
    void describeUsersByNameCarriesNoNextToken() {
        memorydb("DescribeUsers", "{\"UserName\":\"" + USERS.get(0) + "\",\"MaxResults\":1}")
            .then()
                .statusCode(200)
                .body("Users.size()", equalTo(1))
                .body("NextToken", nullValue());
    }

    @Test
    @Order(2)
    void describeUsersRefusesAMalformedNextToken() {
        memorydb("DescribeUsers", "{\"NextToken\":\"not-a-valid-token\"}")
            .then()
                .statusCode(400)
                .body("__type", equalTo("InvalidParameterValueException"));
    }

    private static List<String> walk(String action, String member) {
        List<String> names = new ArrayList<>();
        String token = null;
        do {
            String body = token == null ? "{\"MaxResults\":2}"
                    : "{\"MaxResults\":2,\"NextToken\":\"" + token + "\"}";
            Response page = memorydb(action, body);
            page.then().statusCode(200);
            List<String> pageNames = page.jsonPath().getList(member + ".Name");
            assertTrue(pageNames.size() <= 2);
            names.addAll(pageNames);
            token = page.jsonPath().getString("NextToken");
        } while (token != null);
        return names;
    }

    private static Response memorydb(String action, String body) {
        return given()
                .header("X-Amz-Target", "AmazonMemoryDB." + action)
                .header("Authorization", AUTH_HEADER)
                .contentType("application/x-amz-json-1.1")
                .body(body)
                .post("/");
    }
}
