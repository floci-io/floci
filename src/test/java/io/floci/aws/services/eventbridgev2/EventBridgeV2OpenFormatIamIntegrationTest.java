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
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.eventbridge.EventBridgeClient;
import software.amazon.awssdk.services.eventbridge.model.ConnectionAuthorizationType;
import software.amazon.awssdk.services.eventbridgev2.EventBridgeV2Client;
import software.amazon.awssdk.services.eventbridgev2.model.InternalException;
import software.amazon.awssdk.services.eventbridgev2.model.PutRawEventsResponse;
import software.amazon.awssdk.services.glue.GlueClient;
import software.amazon.awssdk.services.glue.model.Compatibility;
import software.amazon.awssdk.services.glue.model.DataFormat;
import software.amazon.awssdk.services.glue.model.RegistryId;
import software.amazon.awssdk.services.glue.model.SchemaId;

import java.nio.ByteBuffer;
import java.util.UUID;

import static io.floci.aws.services.eventbridgev2.EventBridgeV2SdkFixture.createBus;
import static io.floci.aws.services.eventbridgev2.EventBridgeV2SdkFixture.rootClient;
import static io.floci.aws.testing.EnforcementFixtures.auth;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class EventBridgeV2OpenFormatIamIntegrationTest {
    private static final String ACCOUNT = "000000000000";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void theCallerNeedsGetSchemaVersionOnTheRegistryAndTheSchema() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String registryName = "v2-iam-registry-" + suffix;
        String full = "v2-iam-full-" + suffix;
        String registryOnly = "v2-iam-registry-only-" + suffix;
        String anyResource = "v2-iam-any-" + suffix;
        EnforcementFixtures.UserCredentials fullCredentials = user(full);
        EnforcementFixtures.UserCredentials registryOnlyCredentials = user(registryOnly);
        EnforcementFixtures.UserCredentials anyCredentials = user(anyResource);
        try (EventBridgeV2Client root = rootClient();
             GlueClient glue = AwsTestClients.create(GlueClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            String registryArn = glue.createRegistry(request -> request.registryName(registryName)).registryArn();
            cleanup.register(() -> {
                try (GlueClient client = AwsTestClients.create(GlueClient.builder(), ACCOUNT, Region.US_EAST_1)) {
                    client.deleteSchema(request -> request.schemaId(SchemaId.builder().registryName(registryName)
                            .schemaName("text").build()));
                    client.deleteRegistry(request -> request.registryId(RegistryId.builder()
                            .registryName(registryName).build()));
                }
            });
            String versionId = glue.createSchema(request -> request.registryId(RegistryId.builder()
                    .registryName(registryName).build()).schemaName("text").dataFormat(DataFormat.AVRO)
                    .compatibility(Compatibility.NONE).schemaDefinition("\"string\"")).schemaVersionId();
            String schemaPattern = "arn:aws:glue:us-east-1:" + ACCOUNT + ":schema/" + registryName + "/*";
            allow(full, "\"" + registryArn + "\",\"" + schemaPattern + "\"");
            allow(registryOnly, "\"" + registryArn + "\"");
            allow(anyResource, "\"*\"");
            String bus = createBus(cleanup, root, "open-iam-" + suffix);
            String unknownId = UUID.randomUUID().toString();

            try (EventBridgeV2Client fullClient = client(fullCredentials);
                 EventBridgeV2Client registryOnlyClient = client(registryOnlyCredentials);
                 EventBridgeV2Client anyClient = client(anyCredentials)) {
                assertNull(put(fullClient, bus, registryArn, versionId).entries().getFirst().errorMessage());
                assertEquals("Access denied to schema registry for schema: " + versionId,
                        put(registryOnlyClient, bus, registryArn, versionId).entries().getFirst().errorMessage());
                assertEquals("Access denied to schema registry for schema: " + unknownId,
                        put(fullClient, bus, registryArn, unknownId).entries().getFirst().errorMessage());
                assertEquals("Schema not found in registry: " + unknownId,
                        put(anyClient, bus, registryArn, unknownId).entries().getFirst().errorMessage());
            }
        }
    }

    /**
     * A caller allowed to read the connection but not its secret is refused; one with the user guide's policy, which
     * reads the secret where {@code aws:ViaAWSService} is true, gets as far as the registry, which nothing serves.
     */
    @Test
    void theCallerNeedsToReadTheSecretOfAConfluentConnection() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String name = "v2-iam-confluent-" + suffix;
        EnforcementFixtures.UserCredentials full = user("v2-iam-secret-" + suffix);
        EnforcementFixtures.UserCredentials connectionOnly = user("v2-iam-no-secret-" + suffix);
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(ACCOUNT, "iam"), "v2-iam-secret-" + suffix, "confluent", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"events:*","Resource":"*"},
                {"Effect":"Allow","Action":["secretsmanager:GetSecretValue","secretsmanager:DescribeSecret"],
                 "Resource":"*","Condition":{"Bool":{"aws:ViaAWSService":"true"}}}]}
                """);
        allow("v2-iam-no-secret-" + suffix, "\"*\"");
        try (EventBridgeV2Client root = rootClient();
             EventBridgeClient classic = AwsTestClients.create(EventBridgeClient.builder(), ACCOUNT,
                     Region.US_EAST_1);
             EventBridgeV2Client fullClient = client(full);
             EventBridgeV2Client connectionOnlyClient = client(connectionOnly)) {
            String connection = classic.createConnection(request -> request.name(name)
                    .authorizationType(ConnectionAuthorizationType.API_KEY)
                    .authParameters(parameters -> parameters.apiKeyAuthParameters(key -> key.apiKeyName("x-api-key")
                            .apiKeyValue("secret")))).connectionArn();
            cleanup.register(() -> {
                try (EventBridgeClient deleter = AwsTestClients.create(EventBridgeClient.builder(), ACCOUNT,
                        Region.US_EAST_1)) {
                    deleter.deleteConnection(request -> request.name(name));
                }
            });
            String bus = createBus(cleanup, root, "confluent-iam-" + suffix);

            assertEquals("Access denied to schema registry for schema: 1",
                    putConfluent(connectionOnlyClient, bus, connection).entries().getFirst().errorMessage());
            assertThrows(InternalException.class, () -> putConfluent(fullClient, bus, connection));
        }
    }

    private static PutRawEventsResponse putConfluent(EventBridgeV2Client client, String bus, String connectionArn) {
        return client.putRawEvents(request -> request.eventBusArn(bus)
                .schemaRegistryConfiguration(registry -> registry.registryUri("https://localhost:9")
                        .confluentPublicRegistryConfiguration(confluent -> confluent.connectionArn(connectionArn)))
                .entries(entry -> entry.data(SdkBytes.fromByteArray(new byte[] {0, 0, 0, 0, 1, 2, 'a'}))
                        .systemMetadata(system -> system.contentType("application/avro"))));
    }

    private EnforcementFixtures.UserCredentials user(String name) {
        return EnforcementFixtures.createUser(cleanup, RestAssured.port, auth(ACCOUNT, "iam"), name);
    }

    private static void allow(String user, String glueResources) {
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(ACCOUNT, "iam"), user, "open-format", """
                {"Version":"2012-10-17","Statement":[
                {"Effect":"Allow","Action":"events:*","Resource":"*"},
                {"Effect":"Allow","Action":"glue:GetSchemaVersion","Resource":[%s]}]}
                """.formatted(glueResources));
    }

    private static EventBridgeV2Client client(EnforcementFixtures.UserCredentials credentials) {
        return AwsTestClients.create(EventBridgeV2Client.builder(), credentials.accessKeyId(),
                credentials.secretAccessKey(), Region.US_EAST_1);
    }

    private static PutRawEventsResponse put(EventBridgeV2Client client, String bus, String registryArn,
                                            String versionId) {
        UUID id = UUID.fromString(versionId);
        byte[] data = ByteBuffer.allocate(20).put((byte) 3).put((byte) 0).putLong(id.getMostSignificantBits())
                .putLong(id.getLeastSignificantBits()).put((byte) 2).put((byte) 'a').array();
        return client.putRawEvents(request -> request.eventBusArn(bus)
                .schemaRegistryConfiguration(registry -> registry.registryUri(registryArn))
                .entries(entry -> entry.data(SdkBytes.fromByteArray(data))
                        .systemMetadata(system -> system.contentType("application/avro"))));
    }
}
