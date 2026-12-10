package io.floci.aws.services.eventbridgev2;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.eventbridgev2.EventBridgeV2Client;
import software.amazon.awssdk.services.eventbridgev2.model.EventBridgeV2Exception;

import java.util.UUID;
import java.util.function.Supplier;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class EventBridgeV2ResourcePolicyIamIntegrationTest {
    private static final String ACCOUNT = "000000000000";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void aBusPolicyGrantsOnlyWhatItAllowsToTheUserItNames() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String user = "v2-policy-user-" + suffix;
        EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(
                cleanup, RestAssured.port, auth(ACCOUNT, "iam"), user);
        try (EventBridgeV2Client root = AwsTestClients.create(EventBridgeV2Client.builder(), ACCOUNT,
                Region.US_EAST_1);
             EventBridgeV2Client limited = AwsTestClients.create(EventBridgeV2Client.builder(),
                     credentials.accessKeyId(), credentials.secretAccessKey(), Region.US_EAST_1)) {
            String bus = createBus(root, "policy-" + suffix);

            assertDenied(() -> put(limited, bus));
            assertDenied(() -> limited.describeEventBus(r -> r.eventBusArn(bus)));

            root.putResourcePolicy(r -> r.resourceArn(bus).policyDocument(policy(bus, user, "Allow",
                    "events:PutEvents")));
            assertNotNull(put(limited, bus));
            assertDenied(() -> limited.describeEventBus(r -> r.eventBusArn(bus)));

            root.putResourcePolicy(r -> r.resourceArn(bus).policyDocument(policy(bus, user, "Allow", "events:*")));
            assertEquals(bus, limited.describeEventBus(r -> r.eventBusArn(bus)).eventBusArn());
        }
    }

    @Test
    void aBusPolicyNamingOnlyTheAccountRootGrantsNothing() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String user = "v2-policy-root-" + suffix;
        EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(
                cleanup, RestAssured.port, auth(ACCOUNT, "iam"), user);
        try (EventBridgeV2Client root = AwsTestClients.create(EventBridgeV2Client.builder(), ACCOUNT,
                Region.US_EAST_1);
             EventBridgeV2Client limited = AwsTestClients.create(EventBridgeV2Client.builder(),
                     credentials.accessKeyId(), credentials.secretAccessKey(), Region.US_EAST_1)) {
            String bus = createBus(root, "policy-root-" + suffix);
            root.putResourcePolicy(r -> r.resourceArn(bus).policyDocument(
                    statement(bus, "\"arn:aws:iam::000000000000:root\"", "Allow", "events:*")));

            assertDenied(() -> put(limited, bus));
            assertDenied(() -> limited.describeEventBus(r -> r.eventBusArn(bus)));
        }
    }

    @Test
    void aDenyInTheBusPolicyBeatsTheIdentityAllow() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String user = "v2-policy-deny-" + suffix;
        EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(
                cleanup, RestAssured.port, auth(ACCOUNT, "iam"), user);
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(ACCOUNT, "iam"), user, "allow", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"events:*","Resource":"*"}]}
                """);
        try (EventBridgeV2Client root = AwsTestClients.create(EventBridgeV2Client.builder(), ACCOUNT,
                Region.US_EAST_1);
             EventBridgeV2Client limited = AwsTestClients.create(EventBridgeV2Client.builder(),
                     credentials.accessKeyId(), credentials.secretAccessKey(), Region.US_EAST_1)) {
            String bus = createBus(root, "policy-deny-" + suffix);
            assertNotNull(put(limited, bus));

            root.putResourcePolicy(r -> r.resourceArn(bus).policyDocument(policy(bus, user, "Deny",
                    "events:PutEvents")));

            assertDenied(() -> put(limited, bus));
            assertEquals(bus, limited.describeEventBus(r -> r.eventBusArn(bus)).eventBusArn());
        }
    }

    private String createBus(EventBridgeV2Client root, String name) {
        String bus = root.createEventBus(r -> r.name(name)).eventBusArn();
        cleanup.register(() -> {
            try (EventBridgeV2Client client = AwsTestClients.create(EventBridgeV2Client.builder(), ACCOUNT,
                    Region.US_EAST_1)) {
                client.deleteEventBus(r -> r.eventBusArn(bus));
            }
        });
        return bus;
    }

    private static Object put(EventBridgeV2Client client, String bus) {
        return client.putEvents(r -> r.eventBusArn(bus).entries(entry -> entry.source("test.policy")
                .detailType("t").detail("{}")));
    }

    private static String policy(String bus, String user, String effect, String action) {
        return statement(bus, "\"arn:aws:iam::" + ACCOUNT + ":user/" + user + "\"", effect, action);
    }

    private static String statement(String bus, String principal, String effect, String action) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"" + effect + "\",\"Principal\":{\"AWS\":"
                + principal + "},\"Action\":\"" + action + "\",\"Resource\":\"" + bus + "\"}]}";
    }

    private static void assertDenied(Supplier<?> call) {
        EventBridgeV2Exception exception = assertThrows(EventBridgeV2Exception.class, call::get);
        assertEquals("AccessDeniedException", exception.awsErrorDetails().errorCode());
    }
}
