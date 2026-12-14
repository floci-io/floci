package io.floci.aws.services.codedeploy;

import io.restassured.response.Response;
import org.hamcrest.FeatureMatcher;
import org.hamcrest.Matcher;

import java.time.Duration;

import static io.floci.aws.testing.RestAssuredJsonUtils.awsAction;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.oneOf;

final class CodeDeployTestWaits {

    private static final Matcher<Response> TERMINAL_DEPLOYMENT =
            new FeatureMatcher<>(oneOf("Succeeded", "Failed", "Stopped"), "a deployment with status", "status") {
                @Override
                protected String featureValueOf(Response response) {
                    return response.jsonPath().getString("deploymentInfo.status");
                }
            };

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
                        TERMINAL_DEPLOYMENT);
    }
}
