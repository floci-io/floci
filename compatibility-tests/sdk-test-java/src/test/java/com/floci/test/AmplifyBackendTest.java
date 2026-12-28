package com.floci.test;

import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.amplify.AmplifyClient;
import software.amazon.awssdk.services.amplifybackend.AmplifyBackendClient;
import software.amazon.awssdk.services.amplifybackend.model.AmplifyBackendException;
import software.amazon.awssdk.services.amplifybackend.model.CreateBackendResponse;
import software.amazon.awssdk.services.amplifybackend.model.CreateTokenResponse;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class AmplifyBackendTest {

    @Test
    void backendOfAnApp() {
        try (AmplifyClient hosting = TestFixtures.amplifyClient();
                AmplifyBackendClient client = TestFixtures.amplifyBackendClient()) {
            String appId = hosting.createApp(r -> r.name("shop")).app().appId();
            try {
                CreateBackendResponse created = client.createBackend(r -> r.appId(appId).appName("shop")
                        .backendEnvironmentName("dev"));
                assertEquals("COMPLETED", client.getBackendJob(r -> r.appId(appId).backendEnvironmentName("dev")
                        .jobId(created.jobId())).status());
                assertEquals(List.of("dev"), client.getBackend(r -> r.appId(appId)).backendEnvironmentList());

                CreateTokenResponse token = client.createToken(r -> r.appId(appId));
                assertEquals(token.challengeCode(), client.getToken(r -> r.appId(appId)
                        .sessionId(token.sessionId())).challengeCode());

                AmplifyBackendException refusal = assertThrows(AmplifyBackendException.class,
                        () -> client.cloneBackend(r -> r.appId(appId).backendEnvironmentName("dev")
                                .targetEnvironmentName("prod")));
                assertEquals("ValidationException", refusal.awsErrorDetails().errorCode());
                assertEquals(400, refusal.statusCode());
            } finally {
                hosting.deleteApp(r -> r.appId(appId));
            }
        }
    }
}
