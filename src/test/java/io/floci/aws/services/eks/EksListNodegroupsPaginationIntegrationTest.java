package io.floci.aws.services.eks;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.EksRequests.eks;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * {@code ListNodegroups} serves the page {@code maxResults} asks for and continues from the
 * {@code nextToken} it returned, as the EKS API reference describes. The page size lives in the
 * action's 1-100 range, so a request outside it is a parameter error rather than a full listing.
 */
@QuarkusTest
class EksListNodegroupsPaginationIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "123456789012";
    private static final List<String> GROUPS = List.of("workers-a", "workers-b", "workers-c");

    @Test
    void listNodeGroupsServesTheRequestedPageAndFollowsTheToken() {
        String clusterName = "ng-page-" + UUID.randomUUID().toString().substring(0, 8);
        createCluster(clusterName);
        for (String group : GROUPS) {
            createNodeGroup(clusterName, group);
        }

        List<String> names = new ArrayList<>();
        Map<String, Object> lastPage = Map.of();
        String nextToken = null;
        int pages = 0;
        do {
            Response response = eks(ACCOUNT, REGION)
                    .queryParam("maxResults", 1)
                    .queryParam("nextToken", nextToken == null ? null : nextToken)
                    .get("/clusters/" + clusterName + "/node-groups")
                    .then().statusCode(200)
                    .body("nodegroups", hasSize(1))
                    .extract().response();
            names.addAll(response.jsonPath().getList("nodegroups", String.class));
            lastPage = response.jsonPath().getMap("");
            nextToken = response.jsonPath().getString("nextToken");
            pages++;
        } while (nextToken != null && pages < GROUPS.size());

        // One group per page, and the last page carries no token at all, so a client stops.
        assertEquals(GROUPS.size(), pages);
        assertEquals(GROUPS.stream().sorted().toList(), names);
        assertEquals(null, nextToken);
        assertFalse(lastPage.containsKey("nextToken"));
    }

    @Test
    void listNodeGroupsWithoutAPageSizeListsEveryGroup() {
        String clusterName = "ng-all-" + UUID.randomUUID().toString().substring(0, 8);
        createCluster(clusterName);
        for (String group : GROUPS) {
            createNodeGroup(clusterName, group);
        }

        eks(ACCOUNT, REGION).get("/clusters/" + clusterName + "/node-groups").then()
                .statusCode(200)
                .body("nodegroups", hasSize(GROUPS.size()))
                .body("nextToken", equalTo(null));
    }

    @Test
    void listNodeGroupsRejectsAPageSizeOutsideTheRange() {
        String clusterName = "ng-bad-" + UUID.randomUUID().toString().substring(0, 8);
        createCluster(clusterName);

        eks(ACCOUNT, REGION).queryParam("maxResults", 0)
                .get("/clusters/" + clusterName + "/node-groups").then()
                .statusCode(400)
                .body("message", containsString("maxResults must be between 1 and 100"));
        eks(ACCOUNT, REGION).queryParam("maxResults", 101)
                .get("/clusters/" + clusterName + "/node-groups").then()
                .statusCode(400)
                .body("message", containsString("maxResults must be between 1 and 100"));
    }

    private static void createCluster(String clusterName) {
        eks(ACCOUNT, REGION)
                .body(Map.of("name", clusterName, "roleArn", "arn:aws:iam::" + ACCOUNT + ":role/cluster"))
                .post("/clusters").then().statusCode(200).body("cluster.name", notNullValue());
    }

    private static void createNodeGroup(String clusterName, String groupName) {
        eks(ACCOUNT, REGION)
                .body(Map.of("nodegroupName", groupName,
                        "nodeRole", "arn:aws:iam::" + ACCOUNT + ":role/node",
                        "subnets", List.of("subnet-abc")))
                .post("/clusters/" + clusterName + "/node-groups").then().statusCode(200);
    }
}
