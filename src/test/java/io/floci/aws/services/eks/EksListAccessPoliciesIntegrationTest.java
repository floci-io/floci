package io.floci.aws.services.eks;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static io.floci.aws.testing.EksRequests.eks;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * {@code ListAccessPolicies} answers {@code GET /access-policies} with the access policies EKS offers, as a
 * recorded us-west-2 answer lists them: 39 in code-point order, each ARN in the request's partition.
 */
@QuarkusTest
class EksListAccessPoliciesIntegrationTest {

    private static final String ACCOUNT = "000000000000";

    @Test
    void listsEveryAccessPolicyInOnePageByDefault() {
        JsonPath page = eks(ACCOUNT, "us-west-2").get("/access-policies").then().statusCode(200)
                .body("$", not(hasKey("nextToken"))).extract().jsonPath();

        List<String> names = page.getList("accessPolicies.name");
        assertEquals(39, names.size());
        assertEquals("AIDevOpsAgentAccessPolicy", names.get(0));
        assertEquals("AmazonSagemakerHyperpodUserClusterPolicy", names.get(38));
        assertEquals(names.stream().sorted().toList(), names);
        assertEquals("arn:aws:eks::aws:cluster-access-policy/AmazonEKSClusterAdminPolicy",
                page.getString("accessPolicies.find { it.name == 'AmazonEKSClusterAdminPolicy' }.arn"));
    }

    @Test
    void pagesFollowEachOtherAndEndWithoutAToken() {
        List<String> all = eks(ACCOUNT, "us-east-1").get("/access-policies").then().statusCode(200)
                .extract().jsonPath().getList("accessPolicies.name");

        List<String> paged = new ArrayList<>();
        JsonPath first = eks(ACCOUNT, "us-east-1").queryParam("maxResults", 20).get("/access-policies")
                .then().statusCode(200).extract().jsonPath();
        paged.addAll(first.getList("accessPolicies.name"));
        String token = first.getString("nextToken");
        assertNotNull(token);
        JsonPath second = eks(ACCOUNT, "us-east-1").queryParam("maxResults", 20).queryParam("nextToken", token)
                .get("/access-policies").then().statusCode(200).extract().jsonPath();
        paged.addAll(second.getList("accessPolicies.name"));

        assertEquals(20, first.getList("accessPolicies").size());
        assertNull(second.getString("nextToken"));
        assertEquals(all, paged);
    }

    @Test
    void eachArnIsInTheRequestsPartition() {
        eks(ACCOUNT, "cn-north-1").queryParam("maxResults", 1).get("/access-policies").then().statusCode(200)
                .body("accessPolicies[0].arn",
                        equalTo("arn:aws-cn:eks::aws:cluster-access-policy/AIDevOpsAgentAccessPolicy"));
    }

    @Test
    void refusesAPageSizeOutsideOneToAHundredAndATokenItDidNotIssue() {
        for (String maxResults : new String[] {"0", "101"}) {
            eks(ACCOUNT, "us-east-1").queryParam("maxResults", maxResults).get("/access-policies").then()
                    .statusCode(400).body("__type", equalTo("InvalidParameterException"));
        }
        eks(ACCOUNT, "us-east-1").queryParam("nextToken", "not-a-token").get("/access-policies").then()
                .statusCode(400).body("__type", equalTo("InvalidParameterException"));
    }
}
