package io.floci.aws.services.codedeploy;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class CodeDeployListPaginationIntegrationTest {

    private static final String ACCOUNT = "741666200003";
    private static final String REGION = "ap-south-2";
    private static final String APP = "paging-app";
    private final List<String> configs = new ArrayList<>();
    private final List<String> groups = new ArrayList<>();
    private boolean appCreated;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @AfterEach
    void cleanUp() {
        configs.forEach(name -> call("DeleteDeploymentConfig", "{\"deploymentConfigName\":\"" + name + "\"}", 200));
        groups.forEach(name -> call("DeleteDeploymentGroup",
                "{\"applicationName\":\"" + APP + "\",\"deploymentGroupName\":\"" + name + "\"}", 200));
        if (appCreated) {
            call("DeleteApplication", "{\"applicationName\":\"" + APP + "\"}", 200);
            appCreated = false;
        }
        configs.clear();
        groups.clear();
    }

    @ParameterizedTest
    @CsvSource({
        "ListDeploymentConfigs,{}",
        "ListDeployments,{}",
        "ListOnPremisesInstances,{}",
        "ListDeploymentGroups,'{\"applicationName\":\"paging-app\"}'"
    })
    void malformedTokenIsRefused(String action, String base) {
        createApp();
        String body = base.substring(0, base.length() - 1) + (base.length() > 2 ? "," : "")
                + "\"nextToken\":\"not-a-valid-token\"}";
        assertEquals("InvalidNextTokenException", call(action, body, 400).get("__type"));
    }

    @Test
    void listDeploymentConfigsWalksEveryPage() {
        for (int i = 0; i < 101; i++) {
            String name = "paging-config-" + String.format("%03d", i);
            call("CreateDeploymentConfig", "{\"deploymentConfigName\":\"" + name + "\","
                    + "\"minimumHealthyHosts\":{\"type\":\"FLEET_PERCENT\",\"value\":50}}", 200);
            configs.add(name);
        }
        List<String> seen = walk("ListDeploymentConfigs", "{", "deploymentConfigsList");
        assertEquals(seen.size(), seen.stream().distinct().count());
        assertTrue(seen.containsAll(configs));
    }

    @Test
    void listDeploymentGroupsWalksEveryPage() {
        createApp();
        for (int i = 0; i < 101; i++) {
            String name = "paging-group-" + String.format("%03d", i);
            call("CreateDeploymentGroup", "{\"applicationName\":\"" + APP + "\",\"deploymentGroupName\":\""
                    + name + "\",\"serviceRoleArn\":\"arn:aws:iam::" + ACCOUNT + ":role/codedeploy\"}", 200);
            groups.add(name);
        }
        List<String> seen = walk("ListDeploymentGroups", "{\"applicationName\":\"" + APP + "\"", "deploymentGroups");
        assertEquals(groups, seen);
    }

    private void createApp() {
        call("CreateApplication", "{\"applicationName\":\"" + APP + "\"}", 200);
        appCreated = true;
    }

    @SuppressWarnings("unchecked")
    private List<String> walk(String action, String bodyStart, String listKey) {
        List<String> all = new ArrayList<>();
        String token = null;
        for (int page = 0; page < 10; page++) {
            String body = bodyStart + (token == null ? "}"
                    : (bodyStart.length() > 1 ? "," : "") + "\"nextToken\":\"" + token + "\"}");
            Map<String, Object> response = call(action, body, 200);
            List<String> items = (List<String>) response.get(listKey);
            assertTrue(items.size() <= 100, action + " returned " + items.size() + " items");
            all.addAll(items);
            token = (String) response.get("nextToken");
            if (token == null) {
                return all;
            }
        }
        assertNotNull(token, action + " never reached its last page");
        throw new AssertionError(action + " never reached its last page");
    }

    private Map<String, Object> call(String action, String body, int status) {
        return given().contentType("application/x-amz-json-1.1")
                .header("X-Amz-Target", "CodeDeploy_20141006." + action)
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=" + ACCOUNT + "/20260101/" + REGION
                        + "/codedeploy/aws4_request")
                .body(body).when().post("/").then().statusCode(status).extract().jsonPath().getMap("");
    }
}
