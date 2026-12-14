package io.floci.aws.services.codedeploy;

import io.restassured.response.Response;
import org.hamcrest.Matcher;

import java.time.Duration;

import static io.floci.aws.testing.RestAssuredJsonUtils.awsAction;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.oneOf;

final class CodeDeployTestWaits {

    private static final Matcher<String> TERMINAL_STATUS = oneOf("Succeeded", "Failed", "Stopped");

    private CodeDeployTestWaits() {
    }

    static Response awaitTerminal(String deploymentId, Duration timeout) {
        String request = "{\"deploymentId\":\"%s\"}".formatted(deploymentId);
        return await("CodeDeploy deployment " + deploymentId)
                .pollDelay(Duration.ZERO)
                .pollInterval(Duration.ofMillis(25))
                .atMost(timeout)
                .until(() -> awsAction("CodeDeploy_20141006", "GetDeployment", request)
                                .then().statusCode(200).extract().response(),
                        response -> TERMINAL_STATUS.matches(response.jsonPath().getString("deploymentInfo.status")));
    }
}
