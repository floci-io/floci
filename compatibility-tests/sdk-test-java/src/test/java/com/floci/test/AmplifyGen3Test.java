package com.floci.test;

import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.amplifygen3.AmplifyGen3Client;
import software.amazon.awssdk.services.amplifygen3.model.AppEnvironmentType;
import software.amazon.awssdk.services.amplifygen3.model.DefaultEnvironmentConfiguration;
import software.amazon.awssdk.services.amplifygen3.model.EnvironmentSummary;
import software.amazon.awssdk.services.amplifygen3.model.EnvironmentVariableType;
import software.amazon.awssdk.services.amplifygen3.model.GetEnvironmentResponse;
import software.amazon.awssdk.services.amplifygen3.model.ResourceNotFoundException;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class AmplifyGen3Test {

    private static final String ROLE = "arn:aws:iam::000000000000:role/site";

    @Test
    void appWithItsEnvironments() {
        String app = "sdk-" + System.nanoTime();
        try (AmplifyGen3Client client = TestFixtures.amplifyGen3Client()) {
            String arn = client.createApp(r -> r.appName(app).defaultEnvironmentsConfiguration(
                    first(AppEnvironmentType.PRODUCTION), first(AppEnvironmentType.PREVIEW))).appArn();
            try {
                assertEquals(arn, client.getApp(r -> r.appName(app)).appArn());
                assertEquals(List.of("preview", "production"), client.listEnvironments(r -> r.appName(app))
                        .environments().stream().map(EnvironmentSummary::environmentName).toList());
                GetEnvironmentResponse production = client.getEnvironment(r -> r.appName(app)
                        .environmentName("production"));
                assertEquals(5, production.web().accessLogConfig().cloudWatchLogsConfig().samplingRate());

                client.putEnvironmentVariables(r -> r.appName(app).environmentName("preview")
                        .environmentVariables(v -> v.key("TOKEN").value("x").type(EnvironmentVariableType.SENSITIVE)));
                assertNull(client.listEnvironmentVariables(r -> r.appName(app).environmentName("preview"))
                        .environmentVariables().get(0).value());
            } finally {
                client.deleteApp(r -> r.appName(app));
            }
            assertEquals("App with name '" + app + "' not found", assertThrows(ResourceNotFoundException.class,
                    () -> client.getApp(r -> r.appName(app))).awsErrorDetails().errorMessage());
        }
    }

    private static DefaultEnvironmentConfiguration first(AppEnvironmentType type) {
        return DefaultEnvironmentConfiguration.builder().environmentType(type)
                .environmentPermissionsConfig(p -> p.executionRoleArn(ROLE)).build();
    }
}
