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

import java.util.UUID;

import static io.floci.aws.services.eventbridgev2.EventBridgeV2SdkFixture.assertDenied;
import static io.floci.aws.services.eventbridgev2.EventBridgeV2SdkFixture.createBus;
import static io.floci.aws.services.eventbridgev2.EventBridgeV2SdkFixture.rootClient;
import static io.floci.aws.testing.EnforcementFixtures.auth;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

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
        try (EventBridgeV2Client root = rootClient();
             EventBridgeV2Client limited = AwsTestClients.create(EventBridgeV2Client.builder(),
                     credentials.accessKeyId(), credentials.secretAccessKey(), Region.US_EAST_1)) {
            String bus = createBus(cleanup, root, "policy-" + suffix);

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
        try (EventBridgeV2Client root = rootClient();
             EventBridgeV2Client limited = AwsTestClients.create(EventBridgeV2Client.builder(),
                     credentials.accessKeyId(), credentials.secretAccessKey(), Region.US_EAST_1)) {
            String bus = createBus(cleanup, root, "policy-root-" + suffix);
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
        try (EventBridgeV2Client root = rootClient();
             EventBridgeV2Client limited = AwsTestClients.create(EventBridgeV2Client.builder(),
                     credentials.accessKeyId(), credentials.secretAccessKey(), Region.US_EAST_1)) {
            String bus = createBus(cleanup, root, "policy-deny-" + suffix);
            assertNotNull(put(limited, bus));

            root.putResourcePolicy(r -> r.resourceArn(bus).policyDocument(policy(bus, user, "Deny",
                    "events:PutEvents")));

            assertDenied(() -> put(limited, bus));
            assertEquals(bus, limited.describeEventBus(r -> r.eventBusArn(bus)).eventBusArn());
        }
    }

    /**
     * A bus policy allowing a publish only for some sources and detail types, as the user guide's example policy for a
     * custom bus does, is checked with the source and detail type of each entry. The CBOR request is read the same way
     * as a JSON one, and each entry is checked on its own, so a plain {@code StringEquals} holds for every entry.
     */
    @Test
    void aBusPolicyAllowingSomeSourcesAndDetailTypesGrantsOnlyThose() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String user = "v2-policy-source-" + suffix;
        EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(
                cleanup, RestAssured.port, auth(ACCOUNT, "iam"), user);
        try (EventBridgeV2Client root = rootClient();
             EventBridgeV2Client limited = AwsTestClients.create(EventBridgeV2Client.builder(),
                     credentials.accessKeyId(), credentials.secretAccessKey(), Region.US_EAST_1)) {
            String bus = createBus(cleanup, root, "policy-source-" + suffix);
            root.putResourcePolicy(r -> r.resourceArn(bus).policyDocument("{\"Version\":\"2012-10-17\",\"Statement\":[{"
                    + "\"Effect\":\"Allow\",\"Principal\":{\"AWS\":\"arn:aws:iam::" + ACCOUNT + ":user/" + user + "\"},"
                    + "\"Action\":\"events:PutEvents\",\"Resource\":\"" + bus + "\",\"Condition\":{"
                    + "\"ForAllValues:StringEquals\":{\"events:source\":\"com.example.store\","
                    + "\"events:detail-type\":\"orderCreated\"}}}]}"));

            assertNotNull(put(limited, bus, "com.example.store", "orderCreated"));
            assertDenied(() -> put(limited, bus, "com.example.other", "orderCreated"));
            assertDenied(() -> put(limited, bus, "com.example.store", "orderShipped"));

            root.putResourcePolicy(r -> r.resourceArn(bus).policyDocument("{\"Version\":\"2012-10-17\",\"Statement\":[{"
                    + "\"Effect\":\"Allow\",\"Principal\":{\"AWS\":\"arn:aws:iam::" + ACCOUNT + ":user/" + user + "\"},"
                    + "\"Action\":\"events:PutEvents\",\"Resource\":\"" + bus + "\",\"Condition\":{"
                    + "\"StringEquals\":{\"events:source\":\"com.example.store\"}}}]}"));
            assertNotNull(limited.putEvents(r -> r.eventBusArn(bus).entries(
                    entry -> entry.source("com.example.store").detailType("a").detail("{}"),
                    entry -> entry.source("com.example.store").detailType("b").detail("{}"))));
            assertDenied(() -> limited.putEvents(r -> r.eventBusArn(bus).entries(
                    entry -> entry.source("com.example.store").detailType("a").detail("{}"),
                    entry -> entry.source("com.example.other").detailType("a").detail("{}"))));
        }
    }

    private static Object put(EventBridgeV2Client client, String bus) {
        return put(client, bus, "test.policy", "t");
    }

    private static Object put(EventBridgeV2Client client, String bus, String source, String detailType) {
        return client.putEvents(r -> r.eventBusArn(bus).entries(entry -> entry.source(source)
                .detailType(detailType).detail("{}")));
    }

    private static String policy(String bus, String user, String effect, String action) {
        return statement(bus, "\"arn:aws:iam::" + ACCOUNT + ":user/" + user + "\"", effect, action);
    }

    private static String statement(String bus, String principal, String effect, String action) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"" + effect + "\",\"Principal\":{\"AWS\":"
                + principal + "},\"Action\":\"" + action + "\",\"Resource\":\"" + bus + "\"}]}";
    }
}
