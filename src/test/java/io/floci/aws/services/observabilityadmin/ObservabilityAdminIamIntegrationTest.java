package io.floci.aws.services.observabilityadmin;

import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.floci.aws.testing.SignedRestRequests;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import org.junit.jupiter.api.Test;

import java.net.URI;

import static io.floci.aws.testing.IamTestPolicies.allow;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

/**
 * The resource tags for telemetry actions are checked against the caller's policies on {@code *}, as they act on no
 * resource type.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class ObservabilityAdminIamIntegrationTest {

    @TestHTTPResource("/")
    URI endpoint;

    @Test
    void eachActionIsRefusedWithoutItsPermissionAndAllowedWithIt() throws Exception {
        try (SignedIamUsers.User refused = SignedIamUsers.createUser(endpoint, "oa-iam-");
             SignedIamUsers.User allowed = SignedIamUsers.createUser(endpoint, "oa-iam-", "access",
                     allow("[\"observabilityadmin:StartTelemetryEnrichment\","
                             + "\"observabilityadmin:StopTelemetryEnrichment\","
                             + "\"observabilityadmin:GetTelemetryEnrichmentStatus\"]", "*"))) {
            denied(send(refused, "/StartTelemetryEnrichment"), "observabilityadmin:StartTelemetryEnrichment");
            denied(send(refused, "/GetTelemetryEnrichmentStatus"), "observabilityadmin:GetTelemetryEnrichmentStatus");
            denied(send(refused, "/StopTelemetryEnrichment"), "observabilityadmin:StopTelemetryEnrichment");

            send(allowed, "/StartTelemetryEnrichment").then().statusCode(202).body("Status", equalTo("Running"));
            send(allowed, "/GetTelemetryEnrichmentStatus").then().statusCode(200).body("Status", equalTo("Running"));
            send(allowed, "/StopTelemetryEnrichment").then().statusCode(202).body("Status", equalTo("Stopped"));
        }
    }

    /** IAM refused the request with the 400 ObservabilityAdmin's model declares for {@code AccessDeniedException}. */
    private static void denied(Response response, String action) {
        response.then().statusCode(400)
                .body("__type", equalTo("AccessDeniedException"))
                .body(containsString("not authorized to perform: " + action));
    }

    private Response send(SignedIamUsers.User user, String path) throws Exception {
        return SignedRestRequests.send(endpoint, user.signer("observabilityadmin"), "POST", path, "{}",
                "application/json");
    }
}
